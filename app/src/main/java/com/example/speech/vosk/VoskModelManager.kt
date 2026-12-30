package com.example.speech.vosk

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

sealed interface VoskModelInstallState {
    data object NotInstalled : VoskModelInstallState
    data class Downloading(val progressPercent: Int, val downloadedMb: Float, val totalMb: Float) : VoskModelInstallState
    data object Verifying : VoskModelInstallState
    data class Installed(
        val modelDirPath: String,
        val sizeBytes: Long,
        val sha256Hex: String?
    ) : VoskModelInstallState
    data class Failed(val reasonFa: String) : VoskModelInstallState
}

/**
 * Manages the full lifecycle of the offline Persian model `vosk-model-small-fa-0.42`:
 * - Direct streaming download from Alpha Cephei official host via OkHttp (progress + cancelable)
 * - Offline import from local ZIP selected via Android SAF (zero storage permissions needed)
 * - Zip-Slip protected extraction handling both root-level and single-folder archives
 * - Structural integrity verification (`am/`, `conf/`) + local SHA-256 checksum calculation
 *   (Note: Alpha Cephei does not publish an official upstream SHA-256 manifest file.)
 */
class VoskModelManager(
    private val context: Context,
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
) {
    private val _installState = MutableStateFlow<VoskModelInstallState>(detectCurrentState())
    val installState: StateFlow<VoskModelInstallState> = _installState.asStateFlow()

    @Volatile
    private var activeCall: Call? = null

    val modelDirectory: File
        get() = File(context.filesDir, "speech_models/$MODEL_ID")

    private val sha256MarkerFile: File
        get() = File(context.filesDir, "speech_models/$MODEL_ID.sha256")

    fun refreshState(): VoskModelInstallState {
        val current = detectCurrentState()
        _installState.value = current
        return current
    }

    fun isModelInstalled(): Boolean = hasValidModelStructure(modelDirectory)

    fun getInstalledSizeBytes(): Long {
        val dir = modelDirectory
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun getStoredSha256(): String? =
        if (sha256MarkerFile.exists()) runCatching { sha256MarkerFile.readText().trim() }.getOrNull()
        else null

    suspend fun downloadAndInstallModel(): Result<Unit> = withContext(Dispatchers.IO) {
        val tempZip = File(context.cacheDir, "$MODEL_ID.download.zip")
        try {
            _installState.value = VoskModelInstallState.Downloading(0, 0f, ESTIMATED_DOWNLOAD_MB)
            val request = Request.Builder().url(OFFICIAL_MODEL_SOURCE_URL).build()
            val call = okHttpClient.newCall(request)
            activeCall = call

            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val msg = "خطا در دانلود مدل (کد HTTP ${response.code})."
                    _installState.value = VoskModelInstallState.Failed(msg)
                    return@withContext Result.failure(IllegalStateException(msg))
                }
                val body = response.body ?: run {
                    val msg = "پاسخ خالی از سرور دریافت شد."
                    _installState.value = VoskModelInstallState.Failed(msg)
                    return@withContext Result.failure(IllegalStateException(msg))
                }

                val totalBytes = body.contentLength().takeIf { it > 0L } ?: EXPECTED_ZIP_BYTES
                val digest = MessageDigest.getInstance("SHA-256")
                var downloadedBytes = 0L
                var lastReportedPercent = -1

                body.byteStream().use { input ->
                    FileOutputStream(tempZip).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloadedBytes += read
                            val pct = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
                            if (pct != lastReportedPercent) {
                                lastReportedPercent = pct
                                _installState.value = VoskModelInstallState.Downloading(
                                    progressPercent = pct,
                                    downloadedMb = downloadedBytes / (1024f * 1024f),
                                    totalMb = totalBytes / (1024f * 1024f)
                                )
                            }
                        }
                    }
                }

                val sha256Hex = digest.digest().joinToString("") { "%02x".format(it) }
                _installState.value = VoskModelInstallState.Verifying
                installFromVerifiedZipFile(tempZip, sha256Hex)
            }
        } catch (t: Throwable) {
            val msg = if (activeCall?.isCanceled() == true) {
                "دانلود مدل لغو شد."
            } else {
                "خطا در دانلود یا نصب مدل: ${t.localizedMessage ?: "نامشخص"}"
            }
            _installState.value = VoskModelInstallState.Failed(msg)
            Result.failure(t)
        } finally {
            activeCall = null
            if (tempZip.exists()) runCatching { tempZip.delete() }
        }
    }

    suspend fun importModelFromZipUri(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        val tempZip = File(context.cacheDir, "$MODEL_ID.import.zip")
        try {
            _installState.value = VoskModelInstallState.Verifying
            val input = context.contentResolver.openInputStream(uri)
                ?: return@withContext Result.failure(
                    IllegalStateException("فایل ZIP انتخاب‌شده قابل خواندن نیست.")
                )
            val sha256Hex = copyAndHash(input, tempZip)
            installFromVerifiedZipFile(tempZip, sha256Hex)
        } catch (t: Throwable) {
            val msg = "خطا در نصب مدل از فایل محلی: ${t.localizedMessage ?: "نامشخص"}"
            _installState.value = VoskModelInstallState.Failed(msg)
            Result.failure(t)
        } finally {
            if (tempZip.exists()) runCatching { tempZip.delete() }
        }
    }

    fun cancelDownload() {
        runCatching { activeCall?.cancel() }
    }

    fun removeInstalledModel(): Boolean {
        val dir = modelDirectory
        val deleted = if (dir.exists()) dir.deleteRecursively() else true
        if (sha256MarkerFile.exists()) runCatching { sha256MarkerFile.delete() }
        refreshState()
        return deleted
    }

    private fun installFromVerifiedZipFile(zipFile: File, sha256Hex: String): Result<Unit> {
        if (!zipFile.exists() || zipFile.length() < 1024L) {
            val msg = "فایل ZIP مدل خالی یا ناقص است."
            _installState.value = VoskModelInstallState.Failed(msg)
            return Result.failure(IllegalArgumentException(msg))
        }

        val stagingDir = File(context.cacheDir, "vosk_extract_staging").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        return try {
            unzipSafely(zipFile, stagingDir)
            val extractedRoot = locateModelRoot(stagingDir)
                ?: throw IllegalStateException(
                    "ساختار فایل ZIP معتبر نیست. فایل‌های am/final.mdl، پوشه conf و یکی از پوشه‌های graph یا ivector یافت نشدند."
                )

            val targetDir = modelDirectory
            targetDir.parentFile?.mkdirs()
            if (targetDir.exists()) targetDir.deleteRecursively()
            if (!extractedRoot.renameTo(targetDir)) {
                extractedRoot.copyRecursively(targetDir, overwrite = true)
            }

            if (!hasValidModelStructure(targetDir)) {
                targetDir.deleteRecursively()
                throw IllegalStateException("بررسی سلامت فایل‌های مدل ناموفق بود.")
            }

            sha256MarkerFile.parentFile?.mkdirs()
            sha256MarkerFile.writeText(sha256Hex)
            _installState.value = VoskModelInstallState.Installed(
                modelDirPath = targetDir.absolutePath,
                sizeBytes = getInstalledSizeBytes(),
                sha256Hex = sha256Hex
            )
            Result.success(Unit)
        } finally {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    private fun detectCurrentState(): VoskModelInstallState {
        return if (isModelInstalled()) {
            VoskModelInstallState.Installed(
                modelDirPath = modelDirectory.absolutePath,
                sizeBytes = getInstalledSizeBytes(),
                sha256Hex = getStoredSha256()
            )
        } else {
            VoskModelInstallState.NotInstalled
        }
    }

    companion object {
        const val MODEL_ID = "vosk-model-small-fa-0.42"
        const val EXPECTED_ZIP_BYTES = 55_992_320L
        const val ESTIMATED_DOWNLOAD_MB = 53.4f
        const val OFFICIAL_MODEL_SOURCE_URL =
            "https://alphacephei.com/vosk/models/vosk-model-small-fa-0.42.zip"

        fun hasValidModelStructure(dir: File): Boolean {
            if (!dir.exists() || !dir.isDirectory) return false
            val amDir = File(dir, "am")
            val finalMdl = File(amDir, "final.mdl")
            val confDir = File(dir, "conf")
            val graphDir = File(dir, "graph")
            val ivectorDir = File(dir, "ivector")

            val hasAmModel = amDir.isDirectory && finalMdl.isFile && finalMdl.length() > 0L
            val hasConf = confDir.isDirectory && (confDir.listFiles()?.isNotEmpty() == true)
            val hasGraphOrIvector =
                (graphDir.isDirectory && (graphDir.listFiles()?.isNotEmpty() == true)) ||
                    (ivectorDir.isDirectory && (ivectorDir.listFiles()?.isNotEmpty() == true))

            return hasAmModel && hasConf && hasGraphOrIvector
        }

        fun locateModelRoot(extractDir: File): File? {
            if (hasValidModelStructure(extractDir)) return extractDir
            val children = extractDir.listFiles()?.filter { it.isDirectory }.orEmpty()
            return children.firstOrNull { hasValidModelStructure(it) }
        }

        /**
         * Zip-Slip safe extractor: rejects any entry resolving outside targetDir.
         */
        fun unzipSafely(zipFile: File, targetDir: File) {
            val canonicalTarget = targetDir.canonicalPath + File.separator
            ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val outFile = File(targetDir, entry.name)
                    val canonicalOut = outFile.canonicalPath
                    if (!canonicalOut.startsWith(canonicalTarget) && canonicalOut != targetDir.canonicalPath) {
                        throw SecurityException("مسیر ناامن در فایل ZIP شناسایی شد: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val read = zis.read(buf)
                                if (read == -1) break
                                fos.write(buf, 0, read)
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }

        private fun copyAndHash(input: InputStream, targetFile: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            input.use { src ->
                FileOutputStream(targetFile).use { dst ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = src.read(buf)
                        if (read == -1) break
                        dst.write(buf, 0, read)
                        digest.update(buf, 0, read)
                    }
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
