package com.yuu18id.mangatranslator.data.ml.local

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.yuu18id.mangatranslator.di.ApplicationScope
import com.yuu18id.mangatranslator.service.ModelDownloadService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

/**
 * Downloads GGUF models from Hugging Face into app-private storage and tracks
 * their progress. Models are never bundled in the APK.
 *
 * Downloads are resumable (HTTP Range + kept .part file), retry automatically on
 * connection loss or stalls, and run under a foreground service so they keep going
 * when the user leaves the app.
 */
@Singleton
class LocalModelManager @Inject constructor(
    @ApplicationContext private val context: Context,
    @ApplicationScope private val applicationScope: CoroutineScope
) {
    companion object {
        private const val TAG = "MangaTranslator"
        private const val USER_AGENT = "MangaTranslatorAndroid/1.1.6"
        private const val MIN_FREE_SPACE = 128L * 1024L * 1024L
        private const val MAX_RETRIES = 30
        private const val STALL_TIMEOUT_SECONDS = 45L
    }

    private val modelDir: File = File(context.filesDir, "local_models").apply { mkdirs() }

    /**
     * Client for multi-gigabyte downloads: no overall call timeout, but a 45s read
     * timeout so a dead connection fails fast and the download resumes.
     */
    private val downloadClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(STALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _states = MutableStateFlow<Map<String, LocalModelState>>(emptyMap())
    val states: StateFlow<Map<String, LocalModelState>> = _states.asStateFlow()

    private val activeDownloads: MutableSet<String> = ConcurrentHashMap.newKeySet<String>()

    init {
        refresh()
    }

    fun fileFor(model: LocalModelInfo): File = File(modelDir, model.fileName)

    fun isDownloaded(model: LocalModelInfo): Boolean {
        val file = fileFor(model)
        return file.isFile && file.length() == model.sizeBytes
    }

    fun refresh() {
        _states.value = LocalModelCatalog.models.associate { model ->
            val state: LocalModelState = when {
                isDownloaded(model) -> LocalModelState.Downloaded(fileFor(model).length())
                model.id in activeDownloads ->
                    _states.value[model.id] ?: LocalModelState.NotDownloaded
                else -> {
                    val partial = partFile(model).let { if (it.isFile) it.length() else 0L }
                    if (partial > 0L) {
                        LocalModelState.Failed(
                            "Unduhan terputus di ${formatBytes(partial)} dari ${formatBytes(model.sizeBytes)}. Ketuk Coba Lagi untuk melanjutkan."
                        )
                    } else {
                        LocalModelState.NotDownloaded
                    }
                }
            }
            model.id to state
        }
    }

    fun startDownload(modelId: String) {
        val model = LocalModelCatalog.findOrNull(modelId) ?: return
        if (!activeDownloads.add(modelId)) return
        ModelDownloadService.start(context)
        applicationScope.launch {
            try {
                downloadInternal(model)
            } finally {
                activeDownloads.remove(modelId)
                if (activeDownloads.isEmpty()) {
                    ModelDownloadService.stop(context)
                }
            }
        }
    }

    fun delete(modelId: String) {
        val model = LocalModelCatalog.findOrNull(modelId) ?: return
        applicationScope.launch(Dispatchers.IO) {
            fileFor(model).delete()
            partFile(model).delete()
            setState(modelId, LocalModelState.NotDownloaded)
        }
    }

    private suspend fun downloadInternal(model: LocalModelInfo) = withContext(Dispatchers.IO) {
        val target = fileFor(model)
        val part = partFile(model)

        if (isDownloaded(model)) {
            setState(model.id, LocalModelState.Downloaded(target.length()))
            return@withContext
        }

        try {
            val existing = if (part.isFile) part.length() else 0L
            val free = StatFs(modelDir.absolutePath).availableBytes
            val needed = (model.sizeBytes - existing).coerceAtLeast(0L) + MIN_FREE_SPACE
            if (free < needed) {
                throw IOException(
                    "Storage tidak cukup. Butuh sekitar ${formatBytes(needed)}, tersedia ${formatBytes(free)}."
                )
            }

            setState(model.id, LocalModelState.Downloading(existing, model.sizeBytes))
            Log.i(TAG, "Downloading local model ${model.id} from ${model.downloadUrl} (resume at $existing)")

            var failures = 0
            while (true) {
                coroutineContext.ensureActive()
                val before = if (part.isFile) part.length() else 0L
                if (before >= model.sizeBytes) break

                var error: IOException? = null
                try {
                    downloadChunk(model, part)
                } catch (e: IOException) {
                    error = e
                }

                val after = if (part.isFile) part.length() else 0L
                if (after >= model.sizeBytes) break

                if (after > before) failures = 0 else failures++

                if (error != null || after <= before) {
                    if (failures > MAX_RETRIES) {
                        throw error ?: IOException("Unduhan terhenti")
                    }
                    Log.w(
                        TAG,
                        "Download of ${model.id} interrupted at $after (${error?.message}); retrying ($failures)"
                    )
                    setState(model.id, LocalModelState.Downloading(after, model.sizeBytes))
                    delay((2_000L * (failures + 1)).coerceAtMost(15_000L))
                }
            }

            val actual = part.length()
            if (actual != model.sizeBytes) {
                part.delete()
                throw IOException(
                    "Ukuran model tidak sesuai: ${formatBytes(actual)} dari ${formatBytes(model.sizeBytes)}"
                )
            }

            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                throw IOException("Gagal menyimpan model ke ${target.absolutePath}")
            }

            setState(model.id, LocalModelState.Downloaded(actual))
            Log.i(TAG, "Local model ${model.id} ready (${formatBytes(actual)})")
            ModelDownloadService.notifyResult(
                context,
                "Model AI siap dipakai",
                model.displayName
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Keep the .part file so the next attempt resumes instead of starting over.
            Log.e(TAG, "Local model download failed: ${e.message}", e)
            setState(
                model.id,
                LocalModelState.Failed(
                    "${e.message ?: "Unduhan gagal"}. Ketuk Coba Lagi untuk melanjutkan."
                )
            )
            ModelDownloadService.notifyResult(
                context,
                "Unduhan model AI terhenti",
                "${model.displayName}: buka aplikasi lalu ketuk Coba Lagi"
            )
        }
    }

    /**
     * One HTTP attempt. Continues from the current size of [part] using a Range
     * request; if the server ignores Range it restarts from zero.
     */
    private suspend fun downloadChunk(model: LocalModelInfo, part: File) {
        val existing = if (part.isFile) part.length() else 0L
        val builder = Request.Builder()
            .url(model.downloadUrl)
            .header("User-Agent", USER_AGENT)
        if (existing > 0L) {
            builder.header("Range", "bytes=$existing-")
        }

        downloadClient.newCall(builder.build()).execute().use { response ->
            val resuming: Boolean
            when (response.code) {
                206 -> resuming = true
                200 -> resuming = false
                416 -> {
                    part.delete()
                    throw IOException("Server menolak melanjutkan unduhan, mengulang dari awal")
                }
                else -> throw IOException("HTTP ${response.code} saat mengunduh ${model.displayName}")
            }
            val body = response.body ?: throw IOException("Respons unduhan kosong")

            var downloaded = if (resuming) existing else 0L
            var lastReported = downloaded
            var lastNotify = 0L

            FileOutputStream(part, resuming).use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (downloaded - lastReported >= 1_000_000L) {
                            lastReported = downloaded
                            setState(
                                model.id,
                                LocalModelState.Downloading(downloaded, model.sizeBytes)
                            )
                            val now = System.currentTimeMillis()
                            if (now - lastNotify >= 1_000L) {
                                lastNotify = now
                                val percent = ((downloaded * 100L) / model.sizeBytes).toInt()
                                ModelDownloadService.updateProgress(
                                    context,
                                    "Mengunduh ${model.displayName}",
                                    "$percent% (${formatBytes(downloaded)} dari ${formatBytes(model.sizeBytes)})",
                                    percent
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun partFile(model: LocalModelInfo): File =
        File(modelDir, "${model.fileName}.part")

    private fun setState(modelId: String, state: LocalModelState) {
        _states.update { current -> current + (modelId to state) }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> String.format(
            java.util.Locale.US,
            "%.1f GB",
            bytes / (1024.0 * 1024.0 * 1024.0)
        )
        bytes >= 1024L * 1024L -> String.format(
            java.util.Locale.US,
            "%.0f MB",
            bytes / (1024.0 * 1024.0)
        )
        else -> "${bytes / 1024L} KB"
    }
}
