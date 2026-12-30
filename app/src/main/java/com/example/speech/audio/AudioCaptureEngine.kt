package com.example.speech.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.example.core.security.SecureFileUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.sqrt

enum class RecordingStatus {
    IDLE,
    RECORDING,
    PAUSED,
    STOPPED,
    ERROR
}

data class AudioCaptureState(
    val status: RecordingStatus = RecordingStatus.IDLE,
    val elapsedMs: Long = 0L,
    val audioLevel: Float = 0f,
    val totalBytesRecorded: Long = 0L,
    val outputWavPath: String? = null,
    val errorMessageFa: String? = null
)

/**
 * Pure Kotlin helper for 16 kHz / 16-bit / mono RIFF WAVE headers and PCM signal utilities.
 */
object WavFileHelper {
    const val SAMPLE_RATE = 16_000
    const val CHANNELS = 1
    const val BITS_PER_SAMPLE = 16
    const val BYTES_PER_SAMPLE = CHANNELS * (BITS_PER_SAMPLE / 8) // 2 bytes
    const val HEADER_SIZE = 44
    const val BYTES_PER_SECOND = SAMPLE_RATE * BYTES_PER_SAMPLE // 32,000 bytes/sec
    const val MAX_DITFA_DURATION_SECONDS = 120
    const val MAX_DITFA_FILE_BYTES = 25L * 1024L * 1024L
    const val MAX_SESSION_FILE_BYTES = 60L * 1024L * 1024L // ~31 min cap to guard low-end storage

    fun writePlaceholderHeader(raf: RandomAccessFile) {
        raf.seek(0)
        raf.write(buildHeader(0L))
    }

    fun finalizeHeader(file: File) {
        if (!file.exists()) return
        val totalLen = file.length()
        if (totalLen < HEADER_SIZE) return
        val rawDataLen = totalLen - HEADER_SIZE
        // Enforce 2-byte PCM frame alignment
        val alignedDataLen = rawDataLen - (rawDataLen % BYTES_PER_SAMPLE)
        RandomAccessFile(file, "rw").use { raf ->
            if (alignedDataLen != rawDataLen) {
                raf.setLength(HEADER_SIZE + alignedDataLen)
            }
            raf.seek(0)
            raf.write(buildHeader(alignedDataLen))
        }
    }

    fun durationSecondsOf(file: File): Double {
        if (!file.exists() || file.length() <= HEADER_SIZE) return 0.0
        return (file.length() - HEADER_SIZE).toDouble() / BYTES_PER_SECOND.toDouble()
    }

    fun buildHeader(pcmDataLength: Long): ByteArray {
        val totalDataLen = pcmDataLength + 36L
        val byteRate = BYTES_PER_SECOND.toLong()
        val header = ByteArray(HEADER_SIZE)

        header[0] = 'R'.code.toByte()
        header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte()
        header[3] = 'F'.code.toByte()
        writeIntLE(header, 4, totalDataLen.toInt())
        header[8] = 'W'.code.toByte()
        header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte()
        header[11] = 'E'.code.toByte()

        header[12] = 'f'.code.toByte()
        header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte()
        header[15] = ' '.code.toByte()
        writeIntLE(header, 16, 16)
        writeShortLE(header, 20, 1) // PCM
        writeShortLE(header, 22, CHANNELS.toShort())
        writeIntLE(header, 24, SAMPLE_RATE)
        writeIntLE(header, 28, byteRate.toInt())
        writeShortLE(header, 32, BYTES_PER_SAMPLE.toShort())
        writeShortLE(header, 34, BITS_PER_SAMPLE.toShort())

        header[36] = 'd'.code.toByte()
        header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte()
        header[39] = 'a'.code.toByte()
        writeIntLE(header, 40, pcmDataLength.toInt())

        return header
    }

    fun calculateNormalizedRms(pcmBuffer: ByteArray, bytesRead: Int): Float {
        if (bytesRead < 2) return 0f
        var sumSquares = 0.0
        val sampleCount = bytesRead / 2
        var i = 0
        while (i + 1 < bytesRead) {
            val low = pcmBuffer[i].toInt() and 0xFF
            val high = pcmBuffer[i + 1].toInt()
            val sample = (high shl 8) or low
            val normalized = sample / 32768.0
            sumSquares += normalized * normalized
            i += 2
        }
        val rms = sqrt(sumSquares / sampleCount)
        return (rms * 3.8).toFloat().coerceIn(0f, 1f)
    }

    private fun writeIntLE(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
        target[offset + 2] = ((value shr 16) and 0xFF).toByte()
        target[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun writeShortLE(target: ByteArray, offset: Int, value: Short) {
        val v = value.toInt()
        target[offset] = (v and 0xFF).toByte()
        target[offset + 1] = ((v shr 8) and 0xFF).toByte()
    }
}

/**
 * Hardened Android AudioRecord live capture engine (16 kHz / mono / 16-bit PCM -> WAV).
 *
 * Phase 4 fixes:
 * - True hardware pause/resume (`recorder.stop()` on pause, `recorder.startRecording()` on resume)
 *   so no stale ring-buffer audio is captured or replayed across pause boundaries.
 * - Guaranteed `join()` on `stopRecordingAwait()` before finalizing WAV header (eliminates race condition).
 * - Strict 2-byte PCM frame alignment on every chunk write and WAV header finalization.
 * - Synchronized hardware release preventing concurrent `release()` / `read()` crashes.
 * - Automatic cleanup of orphaned temporary WAV files.
 */
class AudioCaptureEngine(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val _state = MutableStateFlow(AudioCaptureState())
    val state: StateFlow<AudioCaptureState> = _state.asStateFlow()

    @Volatile private var isPausedFlag = false
    @Volatile private var isStoppedFlag = false
    @Volatile private var isCancelledFlag = false
    @Volatile private var recordJob: Job? = null
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var activeFile: File? = null
    @Volatile private var onPcmChunkListener: ((ByteArray, Int) -> Unit)? = null

    private val recordingsDir: File
        get() = File(context.noBackupFilesDir, "voice_recordings_tmp").apply {
            mkdirs()
            restrictOwnerOnly(this, isDirectory = true)
        }

    fun getChunksDirectory(): File =
        File(context.noBackupFilesDir, "voice_chunks_tmp").apply {
            mkdirs()
            restrictOwnerOnly(this, isDirectory = true)
        }

    @SuppressLint("MissingPermission")
    fun startRecording(
        onPcmChunk: ((ByteArray, Int) -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ): Result<File> {
        synchronized(stateLock) {
            if (_state.value.status == RecordingStatus.RECORDING ||
                _state.value.status == RecordingStatus.PAUSED
            ) {
                isStoppedFlag = true
                recordJob?.cancel()
                releaseRecorderLocked()
            }
            onPcmChunkListener = onPcmChunk
            isPausedFlag = false
            isStoppedFlag = false
            isCancelledFlag = false
        }

        val minBufSize = AudioRecord.getMinBufferSize(
            WavFileHelper.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufSize <= 0) {
            val msg = "میکروفون یا فرمت صوتی توسط دستگاه پشتیبانی نمی‌شود."
            _state.value = AudioCaptureState(status = RecordingStatus.ERROR, errorMessageFa = msg)
            onError?.invoke(msg)
            return Result.failure(IllegalStateException(msg))
        }

        // Ensure even buffer size aligned to 2-byte PCM frames
        val rawBufSize = (minBufSize * 2).coerceAtLeast(4096)
        val bufferSize = rawBufSize - (rawBufSize % WavFileHelper.BYTES_PER_SAMPLE)

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                WavFileHelper.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (se: SecurityException) {
            val msg = "مجوز ضبط صدا (RECORD_AUDIO) داده نشده است."
            _state.value = AudioCaptureState(status = RecordingStatus.ERROR, errorMessageFa = msg)
            onError?.invoke(msg)
            return Result.failure(se)
        } catch (t: Throwable) {
            val msg = "خطا در راه‌اندازی میکروفون: ${t.localizedMessage ?: "نامشخص"}"
            _state.value = AudioCaptureState(status = RecordingStatus.ERROR, errorMessageFa = msg)
            onError?.invoke(msg)
            return Result.failure(t)
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            val msg = "میکروفون در دسترس نیست (ممکن است توسط برنامه دیگری اشغال باشد)."
            _state.value = AudioCaptureState(status = RecordingStatus.ERROR, errorMessageFa = msg)
            onError?.invoke(msg)
            return Result.failure(IllegalStateException(msg))
        }

        val freeSpace = recordingsDir.usableSpace
        if (freeSpace in 1L until MIN_REQUIRED_FREE_BYTES) {
            val msg = "فضای ذخیره‌سازی گوشی برای ضبط امن کافی نیست (حداقل ۱۰ مگابایت لازم است)."
            _state.value = AudioCaptureState(status = RecordingStatus.ERROR, errorMessageFa = msg)
            onError?.invoke(msg)
            return Result.failure(IllegalStateException(msg))
        }

        val outFile = File(recordingsDir, "dictation_${System.currentTimeMillis()}.wav")
        synchronized(stateLock) {
            activeFile = outFile
            audioRecord = recorder
        }

        try {
            recorder.startRecording()
        } catch (t: Throwable) {
            synchronized(stateLock) {
                releaseRecorderLocked()
                activeFile = null
            }
            securelyDeleteFile(outFile)
            val msg = "شروع ضبط صدا ناموفق بود: ${t.localizedMessage ?: "نامشخص"}"
            _state.value = AudioCaptureState(status = RecordingStatus.ERROR, errorMessageFa = msg)
            onError?.invoke(msg)
            return Result.failure(t)
        }

        _state.value = AudioCaptureState(
            status = RecordingStatus.RECORDING,
            elapsedMs = 0L,
            audioLevel = 0f,
            totalBytesRecorded = 0L,
            outputWavPath = outFile.absolutePath
        )

        recordJob = scope.launch {
            val buffer = ByteArray(bufferSize)
            var totalBytes = 0L
            var elapsedMs = 0L
            var hardwarePaused = false
            var raf: RandomAccessFile? = null

            try {
                raf = RandomAccessFile(outFile, "rw")
                restrictOwnerOnly(outFile, isDirectory = false)
                WavFileHelper.writePlaceholderHeader(raf)
                var nextStorageCheckBytes = STORAGE_CHECK_INTERVAL_BYTES

                while (isActive && !isStoppedFlag) {
                    if (isPausedFlag) {
                        if (!hardwarePaused) {
                            synchronized(stateLock) {
                                runCatching {
                                    if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                        audioRecord?.stop()
                                    }
                                }
                            }
                            hardwarePaused = true
                            _state.value = _state.value.copy(
                                status = RecordingStatus.PAUSED,
                                audioLevel = 0f
                            )
                        }
                        Thread.sleep(60)
                        continue
                    }

                    if (hardwarePaused) {
                        val resumed = synchronized(stateLock) {
                            runCatching {
                                audioRecord?.startRecording()
                                true
                            }.getOrDefault(false)
                        }
                        if (!resumed) {
                            val errMsg = "ادامه ضبط پس از مکث ممکن نشد (میکروفون اشغال یا قطع شده است)."
                            _state.value = _state.value.copy(
                                status = RecordingStatus.ERROR,
                                audioLevel = 0f,
                                errorMessageFa = errMsg
                            )
                            onError?.invoke(errMsg)
                            break
                        }
                        hardwarePaused = false
                    }

                    val activeRecorder = audioRecord ?: break
                    val read = try {
                        activeRecorder.read(buffer, 0, buffer.size)
                    } catch (_: Throwable) {
                        if (isStoppedFlag) break
                        val errMsg = "قطع ناگهانی دسترسی به میکروفون."
                        _state.value = _state.value.copy(
                            status = RecordingStatus.ERROR,
                            audioLevel = 0f,
                            errorMessageFa = errMsg
                        )
                        onError?.invoke(errMsg)
                        break
                    }

                    if (read > 0) {
                        val alignedRead = read - (read % WavFileHelper.BYTES_PER_SAMPLE)
                        if (alignedRead > 0) {
                            raf.write(buffer, 0, alignedRead)
                            totalBytes += alignedRead
                            elapsedMs = (totalBytes * 1000L) / WavFileHelper.BYTES_PER_SECOND
                            val level = WavFileHelper.calculateNormalizedRms(buffer, alignedRead)

                            onPcmChunkListener?.invoke(buffer, alignedRead)

                            _state.value = AudioCaptureState(
                                status = RecordingStatus.RECORDING,
                                elapsedMs = elapsedMs,
                                audioLevel = level,
                                totalBytesRecorded = totalBytes,
                                outputWavPath = outFile.absolutePath
                            )

                            if (totalBytes >= nextStorageCheckBytes) {
                                nextStorageCheckBytes = totalBytes + STORAGE_CHECK_INTERVAL_BYTES
                                val usable = recordingsDir.usableSpace
                                if (usable in 1L until MIN_REQUIRED_FREE_BYTES) {
                                    val errMsg = "ضبط به دلیل کاهش شدید فضای ذخیره‌سازی متوقف شد؛ فایل تا این لحظه حفظ گردید."
                                    _state.value = _state.value.copy(
                                        status = RecordingStatus.ERROR,
                                        audioLevel = 0f,
                                        errorMessageFa = errMsg
                                    )
                                    onError?.invoke(errMsg)
                                    break
                                }
                            }

                            if (totalBytes >= WavFileHelper.MAX_SESSION_FILE_BYTES) {
                                break
                            }
                        }
                    } else if (read < 0 && !isStoppedFlag && !isPausedFlag) {
                        val errMsg = "خطا در خواندن جریان صوتی میکروفون (کد $read)."
                        _state.value = _state.value.copy(
                            status = RecordingStatus.ERROR,
                            audioLevel = 0f,
                            errorMessageFa = errMsg
                        )
                        onError?.invoke(errMsg)
                        break
                    }
                }
            } catch (_: CancellationException) {
                // Normal cancellation
            } catch (t: Throwable) {
                val errMsg = "خطا هنگام ضبط صدا: ${t.localizedMessage ?: "نامشخص"}"
                _state.value = _state.value.copy(
                    status = RecordingStatus.ERROR,
                    audioLevel = 0f,
                    errorMessageFa = errMsg
                )
                onError?.invoke(errMsg)
            } finally {
                SecureFileUtils.wipeBytes(buffer)
                runCatching { raf?.fd?.sync() }
                runCatching { raf?.close() }
                synchronized(stateLock) { releaseRecorderLocked() }
                if (isCancelledFlag) {
                    securelyDeleteFile(outFile)
                } else {
                    runCatching { WavFileHelper.finalizeHeader(outFile) }
                    if (_state.value.status != RecordingStatus.ERROR) {
                        _state.value = _state.value.copy(
                            status = RecordingStatus.STOPPED,
                            audioLevel = 0f,
                            outputWavPath = outFile.absolutePath
                        )
                    }
                }
            }
        }

        return Result.success(outFile)
    }

    fun pauseRecording() {
        if (_state.value.status == RecordingStatus.RECORDING) {
            isPausedFlag = true
            _state.value = _state.value.copy(status = RecordingStatus.PAUSED, audioLevel = 0f)
        }
    }

    fun resumeRecording() {
        if (_state.value.status == RecordingStatus.PAUSED) {
            isPausedFlag = false
            _state.value = _state.value.copy(status = RecordingStatus.RECORDING)
        }
    }

    /**
     * Deterministically stops capture, waits for the IO writer coroutine to flush & close
     * RandomAccessFile, then finalizes the 44-byte RIFF/WAVE header without any race condition.
     */
    suspend fun stopRecordingAwait(): File? = withContext(Dispatchers.IO) {
        val jobToJoin: Job?
        val file: File?
        synchronized(stateLock) {
            isStoppedFlag = true
            isPausedFlag = false
            jobToJoin = recordJob
            recordJob = null
            file = activeFile
        }
        jobToJoin?.join()
        synchronized(stateLock) { releaseRecorderLocked() }
        if (file != null && file.exists()) {
            WavFileHelper.finalizeHeader(file)
        }
        _state.value = _state.value.copy(
            status = RecordingStatus.STOPPED,
            audioLevel = 0f,
            outputWavPath = file?.absolutePath
        )
        file
    }

    fun cancelRecording() {
        val fileToDelete: File?
        synchronized(stateLock) {
            isStoppedFlag = true
            isCancelledFlag = true
            isPausedFlag = false
            recordJob?.cancel()
            recordJob = null
            releaseRecorderLocked()
            fileToDelete = activeFile
            activeFile = null
            onPcmChunkListener = null
        }
        fileToDelete?.let { securelyDeleteFile(it) }
        _state.value = AudioCaptureState(status = RecordingStatus.IDLE)
    }

    fun securelyDeleteFile(file: File?) {
        SecureFileUtils.secureDelete(file)
    }

    fun clearCachedRecordings() {
        SecureFileUtils.wipeDirectoryContents(File(context.noBackupFilesDir, "voice_recordings_tmp"))
        SecureFileUtils.wipeDirectoryContents(File(context.noBackupFilesDir, "voice_chunks_tmp"))
        // Also purge any legacy temporary directories from older versions
        SecureFileUtils.wipeDirectoryContents(File(context.cacheDir, "voice_recordings"))
        SecureFileUtils.wipeDirectoryContents(File(context.cacheDir, "voice_chunks"))
    }

    fun release() {
        cancelRecording()
    }

    private fun releaseRecorderLocked() {
        val recorder = audioRecord ?: return
        audioRecord = null
        runCatching {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                recorder.stop()
            }
        }
        runCatching { recorder.release() }
    }

    private fun restrictOwnerOnly(file: File, isDirectory: Boolean) {
        runCatching {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
            if (isDirectory) {
                file.setExecutable(false, false)
                file.setExecutable(true, true)
            }
        }
    }

    companion object {
        const val MIN_REQUIRED_FREE_BYTES = 10L * 1024L * 1024L // 10 MB safety margin
        private const val STORAGE_CHECK_INTERVAL_BYTES = 64L * 1024L // ~2 sec at 32 KB/s
    }
}
