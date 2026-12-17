package app.hermes.hands.recorder

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

data class ModelDownloadProgress(
    val activePackId: String? = null,
    val currentFile: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String? = null,
)

/**
 * Manages on-device Sherpa-ONNX ASR, VAD, and diarization model files under
 * `filesDir/recorder/models/<packId>/` with atomic `.tmp` staging.
 */
class OnDeviceModelManager(
    context: Context,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build(),
) {
    private val modelsRoot = File(context.applicationContext.filesDir, "recorder/models")
    private val _progress = MutableStateFlow(ModelDownloadProgress())
    val progress: StateFlow<ModelDownloadProgress> = _progress

    fun packDir(packId: String): File = File(modelsRoot, packId)

    fun isAsrReady(pack: AsrModelPack): Boolean =
        pack.files.all { file -> File(packDir(pack.id), file.relativeName).let { it.isFile && it.length() > 0L } }

    fun isAuxReady(pack: AuxiliaryModelPack): Boolean =
        pack.files.all { file -> File(packDir(pack.id), file.relativeName).let { it.isFile && it.length() > 0L } }

    fun installedBytes(packId: String): Long =
        packDir(packId).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun totalModelsBytes(): Long =
        if (!modelsRoot.exists()) 0L else modelsRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun deletePack(packId: String): Boolean = packDir(packId).deleteRecursively()

    suspend fun downloadAsrPack(pack: AsrModelPack): Result<File> =
        downloadFiles(pack.id, pack.files)

    suspend fun downloadAuxPack(pack: AuxiliaryModelPack): Result<File> =
        downloadFiles(pack.id, pack.files)

    private suspend fun downloadFiles(packId: String, files: List<ModelFileSpec>): Result<File> =
        withContext(Dispatchers.IO) {
            val dir = packDir(packId).apply { mkdirs() }
            val totalExpected = files.sumOf { it.approxBytes }.coerceAtLeast(1L)
            var cumulative = 0L
            try {
                for (spec in files) {
                    val dest = File(dir, spec.relativeName)
                    if (dest.isFile && dest.length() > 0L) {
                        cumulative += dest.length()
                        continue
                    }
                    val tmp = File(dir, "${spec.relativeName}.tmp")
                    if (tmp.exists()) tmp.delete()
                    val request = Request.Builder().url(spec.url).build()
                    http.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            throw IllegalStateException("HTTP ${response.code} downloading ${spec.relativeName}")
                        }
                        val body = response.body ?: throw IllegalStateException("Empty body for ${spec.relativeName}")
                        val buf = ByteArray(64 * 1024)
                        body.byteStream().use { input ->
                            tmp.outputStream().use { output ->
                                while (true) {
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    output.write(buf, 0, read)
                                    cumulative += read
                                    _progress.value = ModelDownloadProgress(
                                        activePackId = packId,
                                        currentFile = spec.relativeName,
                                        downloadedBytes = cumulative,
                                        totalBytes = maxOf(totalExpected, cumulative),
                                    )
                                }
                            }
                        }
                    }
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true)
                        tmp.delete()
                    }
                }
                _progress.value = ModelDownloadProgress()
                Result.success(dir)
            } catch (t: Throwable) {
                _progress.value = ModelDownloadProgress(error = t.message ?: "Download failed")
                Result.failure(t)
            }
        }
}
