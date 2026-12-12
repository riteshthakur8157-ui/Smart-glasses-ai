package com.example.vision

import android.content.Context
import android.os.StatFs
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class ModelDownloadPhase {
    NOT_INSTALLED,
    CHECKING_METADATA,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    INSTALLED,
    FAILED
}

data class VisionPsyArtifactSpec(
    val fileName: String,
    val downloadUrl: String,
    val expectedSizeBytes: Long,
    val expectedSha256: String? = null
)

data class VisionPsyDownloadState(
    val phase: ModelDownloadPhase = ModelDownloadPhase.NOT_INSTALLED,
    val modelName: String = "VisionPsy-Nano-460M-Flash",
    val quantization: String = "Q4_0 GGUF + Q8 MMProj (Apache 2.0)",
    val totalBytes: Long = DEFAULT_TOTAL_BYTES,
    val downloadedBytes: Long = 0L,
    val currentFileName: String = "",
    val availableStorageBytes: Long = 0L,
    val verificationStatus: String = "Not downloaded",
    val nativeRuntimeStatus: String = "Checking runtime...",
    val isNativeMtmdAvailable: Boolean = false,
    val errorMessage: String? = null,
    val modelVersion: String = MODEL_REPO_ID,
    val weightsPath: String? = null,
    val mmprojPath: String? = null
) {
    val progressFraction: Float
        get() = if (totalBytes <= 0L) 0f else (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)

    val sizeLabelMb: String
        get() = String.format(Locale.US, "%.0f MB", totalBytes / (1024.0 * 1024.0))

    val downloadedLabelMb: String
        get() = String.format(Locale.US, "%.1f MB", downloadedBytes / (1024.0 * 1024.0))

    val isWeightsInstalled: Boolean
        get() = phase == ModelDownloadPhase.INSTALLED && !weightsPath.isNullOrBlank() && !mmprojPath.isNullOrBlank()

    companion object {
        const val MODEL_REPO_ID = "qvac/VisionPsy-Nano-460M-Flash-GGUFs"
        const val DEFAULT_WEIGHTS_BYTES = 268_435_456L // ~256 MB fallback before HF API fetch
        const val DEFAULT_MMPROJ_BYTES = 114_294_784L  // ~109 MB fallback before HF API fetch
        const val DEFAULT_TOTAL_BYTES = DEFAULT_WEIGHTS_BYTES + DEFAULT_MMPROJ_BYTES
    }
}

/**
 * Real resumable GGUF weight download manager for VisionPsy-Nano-460M-Flash.
 * - Queries live Hugging Face tree API for actual file sizes and LFS SHA-256 digests.
 * - Uses HTTP Range resumption into `.part` temporary files with atomic rename on completion.
 * - Verifies GGUF binary header magic ("GGUF") and SHA-256 checksum (when available).
 * - Checks free storage before downloading.
 * - Supports Pause, Resume, Cancel, Retry, and Delete.
 * - Strictly downloads model data files only (never `.so`, `.dex`, or `.jar` executables).
 */
class VisionPsyModelManager(
    context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
) {
    private val appContext = context.applicationContext
    private val modelDir = File(appContext.filesDir, "models/visionpsy")
    private val manifestFile = File(modelDir, "manifest.json")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var activeJob: Job? = null
    @Volatile
    private var activeCall: Call? = null
    @Volatile
    private var pauseRequested = false
    @Volatile
    private var cancelRequested = false

    private var resolvedSpecs: List<VisionPsyArtifactSpec> = defaultArtifactSpecs()

    private val _state = MutableStateFlow(buildInitialState())
    val state: StateFlow<VisionPsyDownloadState> = _state.asStateFlow()

    init {
        refreshLocalStatus()
    }

    fun refreshLocalStatus() {
        modelDir.mkdirs()
        val availBytes = queryAvailableStorageBytes(modelDir)
        val nativeOk = LocalVisionEngine.isNativeLibMtmdAvailable()
        val nativeStatus = if (nativeOk) {
            "Native libmtmd_jni ready (GGUF VLM active)"
        } else {
            "GGUF weights verified; native libmtmd_jni unavailable in NDK-free build — ML Kit + Local Scene Engine active offline"
        }

        val weightsFile = File(modelDir, WEIGHTS_FILE_NAME)
        val mmprojFile = File(modelDir, MMPROJ_FILE_NAME)

        if (weightsFile.exists() && mmprojFile.exists() &&
            verifyGgufMagicHeader(weightsFile) && verifyGgufMagicHeader(mmprojFile)
        ) {
            val total = weightsFile.length() + mmprojFile.length()
            _state.value = _state.value.copy(
                phase = ModelDownloadPhase.INSTALLED,
                totalBytes = total,
                downloadedBytes = total,
                availableStorageBytes = availBytes,
                verificationStatus = "GGUF header & files verified (${formatMb(total)})",
                nativeRuntimeStatus = nativeStatus,
                isNativeMtmdAvailable = nativeOk,
                errorMessage = null,
                weightsPath = weightsFile.absolutePath,
                mmprojPath = mmprojFile.absolutePath
            )
            return
        }

        val partialBytes = computeCurrentBytesOnDisk()
        val hasPartial = partialBytes > 0L
        val currentPhase = _state.value.phase
        if (currentPhase != ModelDownloadPhase.DOWNLOADING && currentPhase != ModelDownloadPhase.VERIFYING) {
            _state.value = _state.value.copy(
                phase = if (hasPartial) ModelDownloadPhase.PAUSED else ModelDownloadPhase.NOT_INSTALLED,
                downloadedBytes = partialBytes,
                availableStorageBytes = availBytes,
                verificationStatus = if (hasPartial) "Paused (${formatMb(partialBytes)} saved)" else "Not downloaded",
                nativeRuntimeStatus = nativeStatus,
                isNativeMtmdAvailable = nativeOk,
                weightsPath = null,
                mmprojPath = null
            )
        }
    }

    fun startOrResumeDownload() {
        val current = _state.value.phase
        if (current == ModelDownloadPhase.DOWNLOADING || current == ModelDownloadPhase.VERIFYING) return

        pauseRequested = false
        cancelRequested = false
        activeJob?.cancel()
        activeJob = scope.launch {
            runDownloadPipeline()
        }
    }

    fun pauseDownload() {
        pauseRequested = true
        activeCall?.cancel()
        activeJob?.cancel()
        val savedBytes = computeCurrentBytesOnDisk()
        _state.value = _state.value.copy(
            phase = ModelDownloadPhase.PAUSED,
            downloadedBytes = savedBytes,
            verificationStatus = "Paused at ${formatMb(savedBytes)} — tap Resume anytime",
            errorMessage = null
        )
    }

    fun cancelDownload() {
        cancelRequested = true
        pauseRequested = false
        activeCall?.cancel()
        activeJob?.cancel()
        deletePartialFiles()
        _state.value = _state.value.copy(
            phase = ModelDownloadPhase.NOT_INSTALLED,
            downloadedBytes = 0L,
            currentFileName = "",
            verificationStatus = "Download canceled",
            errorMessage = null
        )
    }

    fun deleteInstalledWeights() {
        cancelDownload()
        runCatching {
            File(modelDir, WEIGHTS_FILE_NAME).delete()
            File(modelDir, MMPROJ_FILE_NAME).delete()
            manifestFile.delete()
        }
        refreshLocalStatus()
    }

    private suspend fun runDownloadPipeline() {
        modelDir.mkdirs()
        _state.value = _state.value.copy(
            phase = ModelDownloadPhase.CHECKING_METADATA,
            verificationStatus = "Fetching Hugging Face metadata...",
            errorMessage = null
        )

        val fetchedSpecs = fetchHuggingFaceArtifactSpecs()
        if (fetchedSpecs != null) {
            resolvedSpecs = fetchedSpecs
        }

        val totalRequired = resolvedSpecs.sumOf { it.expectedSizeBytes }
        val availBytes = queryAvailableStorageBytes(modelDir)
        val alreadyOnDisk = computeCurrentBytesOnDisk()
        val remainingNeeded = (totalRequired - alreadyOnDisk).coerceAtLeast(0L) + STORAGE_HEADROOM_BYTES

        _state.value = _state.value.copy(
            totalBytes = totalRequired,
            downloadedBytes = alreadyOnDisk,
            availableStorageBytes = availBytes
        )

        if (availBytes > 0L && availBytes < remainingNeeded) {
            _state.value = _state.value.copy(
                phase = ModelDownloadPhase.FAILED,
                verificationStatus = "Insufficient storage",
                errorMessage = "Need ${formatMb(remainingNeeded)} free, only ${formatMb(availBytes)} available."
            )
            return
        }

        try {
            var completedPreviousFilesBytes = 0L

            for (spec in resolvedSpecs) {
                val finalFile = File(modelDir, spec.fileName)
                val partFile = File(modelDir, "${spec.fileName}.part")

                if (finalFile.exists() && verifyArtifactIntegrity(finalFile, spec.expectedSha256)) {
                    completedPreviousFilesBytes += finalFile.length()
                    _state.value = _state.value.copy(
                        downloadedBytes = completedPreviousFilesBytes
                    )
                    continue
                }

                _state.value = _state.value.copy(
                    phase = ModelDownloadPhase.DOWNLOADING,
                    currentFileName = spec.fileName,
                    verificationStatus = "Downloading ${spec.fileName}...",
                    errorMessage = null
                )

                downloadSingleArtifactResumable(
                    spec = spec,
                    partFile = partFile,
                    baseBytesBeforeFile = completedPreviousFilesBytes
                )

                if (pauseRequested || cancelRequested) return

                _state.value = _state.value.copy(
                    phase = ModelDownloadPhase.VERIFYING,
                    currentFileName = spec.fileName,
                    verificationStatus = "Verifying GGUF header & SHA-256 for ${spec.fileName}..."
                )

                if (!verifyGgufMagicHeader(partFile)) {
                    partFile.delete()
                    throw IllegalStateException("Corrupt GGUF header in ${spec.fileName}. Deleted partial file.")
                }

                if (!spec.expectedSha256.isNullOrBlank()) {
                    val actualHash = computeSha256(partFile)
                    if (!actualHash.equals(spec.expectedSha256, ignoreCase = true)) {
                        partFile.delete()
                        throw IllegalStateException("SHA-256 checksum mismatch for ${spec.fileName}.")
                    }
                }

                if (finalFile.exists()) finalFile.delete()
                val renamed = partFile.renameTo(finalFile)
                if (!renamed) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }
                completedPreviousFilesBytes += finalFile.length()
            }

            writeManifest(resolvedSpecs)
            refreshLocalStatus()
            EvaLogger.info("MODEL_DL", "visionpsy_verified_installed")
        } catch (ce: CancellationException) {
            if (!pauseRequested && !cancelRequested) {
                _state.value = _state.value.copy(
                    phase = ModelDownloadPhase.PAUSED,
                    verificationStatus = "Download interrupted — tap Resume"
                )
            }
        } catch (err: Throwable) {
            if (pauseRequested || cancelRequested) return
            EvaLogger.warn("MODEL_DL", "visionpsy_download_failed", throwable = err)
            _state.value = _state.value.copy(
                phase = ModelDownloadPhase.FAILED,
                verificationStatus = "Download failed — tap Retry",
                errorMessage = err.message?.take(120) ?: err::class.java.simpleName
            )
        } finally {
            activeCall = null
        }
    }

    private fun downloadSingleArtifactResumable(
        spec: VisionPsyArtifactSpec,
        partFile: File,
        baseBytesBeforeFile: Long
    ) {
        val existingBytes = if (partFile.exists()) partFile.length() else 0L
        val reqBuilder = Request.Builder()
            .url(spec.downloadUrl)
            .header("User-Agent", "EvaSmartGlasses-Android/1.0")
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        val call = httpClient.newCall(reqBuilder.build())
        activeCall = call

        call.execute().use { response ->
            if (!response.isSuccessful && response.code != 206) {
                throw IllegalStateException("HTTP ${response.code} downloading ${spec.fileName}")
            }

            val body = response.body ?: throw IllegalStateException("Empty response body for ${spec.fileName}")
            val isResumed = response.code == 206 && existingBytes > 0L
            val startOffset = if (isResumed) existingBytes else 0L

            if (!isResumed && partFile.exists()) {
                partFile.delete()
            }

            var writtenForFile = startOffset
            val buffer = ByteArray(64 * 1024)
            var lastUiUpdateMs = 0L

            FileOutputStream(partFile, isResumed).use { fos ->
                body.byteStream().use { input ->
                    while (true) {
                        if (pauseRequested || cancelRequested) return
                        val read = input.read(buffer)
                        if (read == -1) break
                        fos.write(buffer, 0, read)
                        writtenForFile += read

                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdateMs >= 200L) {
                            lastUiUpdateMs = now
                            _state.value = _state.value.copy(
                                downloadedBytes = baseBytesBeforeFile + writtenForFile
                            )
                        }
                    }
                    fos.flush()
                }
            }
            _state.value = _state.value.copy(
                downloadedBytes = baseBytesBeforeFile + writtenForFile
            )
        }
    }

    private suspend fun fetchHuggingFaceArtifactSpecs(): List<VisionPsyArtifactSpec>? =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url(HF_TREE_API_URL)
                    .header("Accept", "application/json")
                    .header("User-Agent", "EvaSmartGlasses-Android/1.0")
                    .build()
                httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val raw = resp.body?.string().orEmpty()
                    val array = JSONArray(raw)
                    val found = HashMap<String, Pair<Long, String?>>()
                    for (i in 0 until array.length()) {
                        val obj = array.optJSONObject(i) ?: continue
                        val path = obj.optString("path", "")
                        if (path == WEIGHTS_FILE_NAME || path == MMPROJ_FILE_NAME) {
                            val lfs = obj.optJSONObject("lfs")
                            val size = lfs?.optLong("size", 0L)?.takeIf { it > 0L }
                                ?: obj.optLong("size", 0L)
                            val sha256 = lfs?.optString("oid", "")?.takeIf { it.length == 64 }
                            found[path] = size to sha256
                        }
                    }
                    defaultArtifactSpecs().map { base ->
                        val remote = found[base.fileName]
                        if (remote != null && remote.first > 0L) {
                            base.copy(
                                expectedSizeBytes = remote.first,
                                expectedSha256 = remote.second
                            )
                        } else {
                            base
                        }
                    }
                }
            }.getOrNull()
        }

    private fun computeCurrentBytesOnDisk(): Long {
        var sum = 0L
        for (spec in resolvedSpecs) {
            val finalFile = File(modelDir, spec.fileName)
            val partFile = File(modelDir, "${spec.fileName}.part")
            sum += when {
                finalFile.exists() -> finalFile.length()
                partFile.exists() -> partFile.length()
                else -> 0L
            }
        }
        return sum
    }

    private fun deletePartialFiles() {
        for (spec in resolvedSpecs) {
            runCatching { File(modelDir, "${spec.fileName}.part").delete() }
        }
    }

    private fun writeManifest(specs: List<VisionPsyArtifactSpec>) {
        runCatching {
            val root = JSONObject().apply {
                put("repo", VisionPsyDownloadState.MODEL_REPO_ID)
                put("installedAtMs", System.currentTimeMillis())
                put("files", JSONArray().apply {
                    specs.forEach { spec ->
                        put(JSONObject().apply {
                            put("fileName", spec.fileName)
                            put("expectedSizeBytes", spec.expectedSizeBytes)
                            put("sha256", spec.expectedSha256 ?: "")
                        })
                    }
                })
            }
            manifestFile.writeText(root.toString(2))
        }
    }

    private fun buildInitialState(): VisionPsyDownloadState {
        modelDir.mkdirs()
        return VisionPsyDownloadState(
            availableStorageBytes = queryAvailableStorageBytes(modelDir)
        )
    }

    private fun queryAvailableStorageBytes(dir: File): Long {
        return runCatching {
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes
        }.getOrDefault(0L)
    }

    companion object {
        const val WEIGHTS_FILE_NAME = "visionpsy-nano-460m-flash-q4_0.gguf"
        const val MMPROJ_FILE_NAME = "mmproj-visionpsy-nano-460m-flash-q8.gguf"
        private const val HF_BASE_RESOLVE =
            "https://huggingface.co/qvac/VisionPsy-Nano-460M-Flash-GGUFs/resolve/main/"
        private const val HF_TREE_API_URL =
            "https://huggingface.co/api/models/qvac/VisionPsy-Nano-460M-Flash-GGUFs/tree/main"
        private const val STORAGE_HEADROOM_BYTES = 150L * 1024L * 1024L

        fun defaultArtifactSpecs(): List<VisionPsyArtifactSpec> = listOf(
            VisionPsyArtifactSpec(
                fileName = WEIGHTS_FILE_NAME,
                downloadUrl = "$HF_BASE_RESOLVE$WEIGHTS_FILE_NAME",
                expectedSizeBytes = VisionPsyDownloadState.DEFAULT_WEIGHTS_BYTES
            ),
            VisionPsyArtifactSpec(
                fileName = MMPROJ_FILE_NAME,
                downloadUrl = "$HF_BASE_RESOLVE$MMPROJ_FILE_NAME",
                expectedSizeBytes = VisionPsyDownloadState.DEFAULT_MMPROJ_BYTES
            )
        )

        /**
         * Verifies that a file begins with the 4-byte GGUF binary magic signature ("GGUF").
         */
        fun verifyGgufMagicHeader(file: File): Boolean {
            if (!file.exists() || file.length() < 8L) return false
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val magic = ByteArray(4)
                    val read = raf.read(magic)
                    read == 4 &&
                        magic[0] == 'G'.code.toByte() &&
                        magic[1] == 'G'.code.toByte() &&
                        magic[2] == 'U'.code.toByte() &&
                        magic[3] == 'F'.code.toByte()
                }
            }.getOrDefault(false)
        }

        fun computeSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            FileInputStream(file).use { fis ->
                while (true) {
                    val read = fis.read(buffer)
                    if (read == -1) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun verifyArtifactIntegrity(file: File, expectedSha256: String?): Boolean {
            if (!verifyGgufMagicHeader(file)) return false
            if (!expectedSha256.isNullOrBlank()) {
                val actual = runCatching { computeSha256(file) }.getOrNull() ?: return false
                return actual.equals(expectedSha256, ignoreCase = true)
            }
            return true
        }

        fun formatMb(bytes: Long): String =
            String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
