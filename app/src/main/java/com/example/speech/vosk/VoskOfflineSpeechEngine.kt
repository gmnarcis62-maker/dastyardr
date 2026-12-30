package com.example.speech.vosk

import com.example.core.security.SecureFileUtils
import com.example.speech.EngineDiagnostic
import com.example.speech.SpeechAvailability
import com.example.speech.SpeechEngineError
import com.example.speech.SpeechEngineType
import com.example.speech.SpeechInputMode
import com.example.speech.SpeechRecognitionEngine
import com.example.speech.SpeechRecognitionState
import com.example.speech.SpeechResult
import com.example.speech.audio.WavFileHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileInputStream

/**
 * Real offline Persian speech recognition engine backed by `com.alphacephei:vosk-android:0.3.75`
 * and model `vosk-model-small-fa-0.42`.
 *
 * Guarantees:
 * - Zero internet required during recognition.
 * - Zero patient audio or metadata leaves the device.
 * - Streams live PCM chunks into native Recognizer with partial & final JSON parsing.
 * - Deterministically closes native Recognizer and Model handles to prevent native memory leaks.
 */
class VoskOfflineSpeechEngine(
    private val modelManager: VoskModelManager
) : SpeechRecognitionEngine {

    override val engineType: SpeechEngineType = SpeechEngineType.VOSK_OFFLINE

    private val _state = MutableStateFlow<SpeechRecognitionState>(SpeechRecognitionState.Idle)
    override val state: StateFlow<SpeechRecognitionState> = _state.asStateFlow()

    private val engineLock = Any()

    @Volatile
    private var loadedModel: Model? = null

    @Volatile
    private var activeRecognizer: Recognizer? = null

    private var activeMode: SpeechInputMode = SpeechInputMode.FREE_DICTATION
    private val finalizedSegments = StringBuilder()

    override suspend fun inspectAvailability(): EngineDiagnostic {
        modelManager.refreshState()
        return if (!modelManager.isModelInstalled()) {
            EngineDiagnostic(
                engineType = engineType,
                availability = SpeechAvailability.MODEL_NOT_INSTALLED,
                detailMessageFa = "مدل آفلاین ${engineType.modelId} نصب نیست یا ناقص است (حدود ۵۳.۴ مگابایت). می‌توانید دانلود کنید یا فایل ZIP محلی را انتخاب نمایید.",
                localModelSizeBytes = 0L
            )
        } else {
            EngineDiagnostic(
                engineType = engineType,
                availability = SpeechAvailability.READY,
                detailMessageFa = "مدل آفلاین فارسی نصب و آماده تشخیص گفتار بدون اینترنت است.",
                localModelSizeBytes = modelManager.getInstalledSizeBytes(),
                localModelSha256 = modelManager.getStoredSha256()
            )
        }
    }

    override suspend fun startListening(mode: SpeechInputMode): Result<Unit> = withContext(Dispatchers.IO) {
        if (!modelManager.isModelInstalled()) {
            val err = SpeechEngineError.ModelNotInstalled(engineType.modelId)
            _state.value = SpeechRecognitionState.Error(err)
            return@withContext Result.failure(IllegalStateException(err.messageFa))
        }

        _state.value = SpeechRecognitionState.Initializing

        return@withContext try {
            synchronized(engineLock) {
                activeMode = mode
                finalizedSegments.setLength(0)
                val model = loadedModel ?: Model(modelManager.modelDirectory.absolutePath).also {
                    loadedModel = it
                }
                closeRecognizerLocked()
                activeRecognizer = Recognizer(model, WavFileHelper.SAMPLE_RATE.toFloat())
            }
            _state.value = SpeechRecognitionState.Listening(engineType, mode)
            Result.success(Unit)
        } catch (t: Throwable) {
            val err = SpeechEngineError.ConnectionFailed(
                t.localizedMessage ?: "خطا در بارگذاری مدل آفلاین Vosk"
            )
            _state.value = SpeechRecognitionState.Error(err)
            Result.failure(t)
        }
    }

    /**
     * Feeds live 16 kHz / 16-bit / mono PCM bytes from AudioRecord directly into Vosk Recognizer.
     * Emits partial or finalized Persian text immediately. Thread-safe against concurrent stop/cancel/release.
     */
    fun acceptPcmChunk(pcmBytes: ByteArray, length: Int) {
        val alignedLen = length - (length % WavFileHelper.BYTES_PER_SAMPLE)
        if (alignedLen <= 0 || alignedLen > pcmBytes.size) return

        val emittedState: SpeechRecognitionState.ResultReady? = synchronized(engineLock) {
            val recognizer = activeRecognizer ?: return
            val copiedChunk = if (alignedLen == pcmBytes.size) null else pcmBytes.copyOf(alignedLen)
            val chunk = copiedChunk ?: pcmBytes
            val isFinalChunk = try {
                runCatching {
                    recognizer.acceptWaveForm(chunk, alignedLen)
                }.getOrDefault(false)
            } finally {
                SecureFileUtils.wipeBytes(copiedChunk)
            }

            if (isFinalChunk) {
                val segment = parseTextField(runCatching { recognizer.result }.getOrNull(), "text")
                if (segment.isNotBlank()) {
                    if (finalizedSegments.isNotEmpty()) finalizedSegments.append(' ')
                    finalizedSegments.append(segment)
                    SpeechRecognitionState.ResultReady(
                        SpeechResult(
                            engine = engineType,
                            mode = activeMode,
                            transcript = finalizedSegments.toString(),
                            isFinal = false
                        )
                    )
                } else {
                    null
                }
            } else {
                val partial = parseTextField(runCatching { recognizer.partialResult }.getOrNull(), "partial")
                if (partial.isNotBlank()) {
                    val combined = if (finalizedSegments.isNotEmpty()) {
                        "${finalizedSegments} $partial"
                    } else {
                        partial
                    }
                    SpeechRecognitionState.ResultReady(
                        SpeechResult(
                            engine = engineType,
                            mode = activeMode,
                            transcript = combined,
                            isFinal = false
                        )
                    )
                } else {
                    null
                }
            }
        }
        if (emittedState != null) {
            _state.value = emittedState
        }
    }

    /**
     * Finalizes the active streaming session and returns the complete transcript.
     */
    suspend fun finishAndGetTranscript(): String = withContext(Dispatchers.IO) {
        val (text, mode) = synchronized(engineLock) {
            val recognizer = activeRecognizer
            if (recognizer != null) {
                val tail = parseTextField(runCatching { recognizer.finalResult }.getOrNull(), "text")
                if (tail.isNotBlank()) {
                    if (finalizedSegments.isNotEmpty()) finalizedSegments.append(' ')
                    finalizedSegments.append(tail)
                }
            }
            closeRecognizerLocked()
            val result = finalizedSegments.toString().trim()
            finalizedSegments.setLength(0)
            result to activeMode
        }

        if (text.isNotEmpty()) {
            _state.value = SpeechRecognitionState.ResultReady(
                SpeechResult(
                    engine = engineType,
                    mode = mode,
                    transcript = text,
                    isFinal = true
                )
            )
        } else {
            _state.value = SpeechRecognitionState.Idle
        }
        text
    }

    /**
     * Offline transcription of an already-recorded WAV file (used during fallback from Ditfa!).
     */
    suspend fun transcribeWavFile(wavFile: File): Result<String> = withContext(Dispatchers.IO) {
        if (!modelManager.isModelInstalled()) {
            val err = SpeechEngineError.ModelNotInstalled(engineType.modelId)
            _state.value = SpeechRecognitionState.Error(err)
            return@withContext Result.failure(IllegalStateException(err.messageFa))
        }
        if (!wavFile.exists() || wavFile.length() <= WavFileHelper.HEADER_SIZE) {
            return@withContext Result.failure(IllegalArgumentException("فایل صوتی خالی است."))
        }

        _state.value = SpeechRecognitionState.Processing(engineType)
        return@withContext try {
            val (finalText, mode) = synchronized(engineLock) {
                val model = loadedModel ?: Model(modelManager.modelDirectory.absolutePath).also {
                    loadedModel = it
                }
                val recognizer = Recognizer(model, WavFileHelper.SAMPLE_RATE.toFloat())
                try {
                    val sb = StringBuilder()
                    FileInputStream(wavFile).use { fis ->
                        skipFully(fis, WavFileHelper.HEADER_SIZE.toLong())
                        val buf = ByteArray(8192)
                        try {
                            while (true) {
                                val read = fis.read(buf)
                                if (read == -1) break
                                val alignedRead = read - (read % WavFileHelper.BYTES_PER_SAMPLE)
                                if (alignedRead <= 0) continue
                                val copiedChunk = if (alignedRead == buf.size) null else buf.copyOf(alignedRead)
                                val chunk = copiedChunk ?: buf
                                val accepted = try {
                                    recognizer.acceptWaveForm(chunk, alignedRead)
                                } finally {
                                    SecureFileUtils.wipeBytes(copiedChunk)
                                }
                                if (accepted) {
                                    val part = parseTextField(recognizer.result, "text")
                                    if (part.isNotBlank()) {
                                        if (sb.isNotEmpty()) sb.append(' ')
                                        sb.append(part)
                                    }
                                }
                            }
                        } finally {
                            SecureFileUtils.wipeBytes(buf)
                        }
                    }
                    val tail = parseTextField(recognizer.finalResult, "text")
                    if (tail.isNotBlank()) {
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(tail)
                    }
                    sb.toString().trim() to activeMode
                } finally {
                    runCatching { recognizer.close() }
                }
            }

            _state.value = SpeechRecognitionState.ResultReady(
                SpeechResult(
                    engine = engineType,
                    mode = mode,
                    transcript = finalText,
                    isFinal = true
                )
            )
            Result.success(finalText)
        } catch (t: Throwable) {
            val err = SpeechEngineError.ConnectionFailed(
                t.localizedMessage ?: "خطا در پردازش فایل صوتی با Vosk"
            )
            _state.value = SpeechRecognitionState.Error(err)
            Result.failure(t)
        }
    }

    override suspend fun stopListening() {
        finishAndGetTranscript()
    }

    override suspend fun cancel() {
        synchronized(engineLock) {
            closeRecognizerLocked()
            finalizedSegments.setLength(0)
        }
        _state.value = SpeechRecognitionState.Idle
    }

    fun releaseResources() {
        synchronized(engineLock) {
            closeRecognizerLocked()
            finalizedSegments.setLength(0)
            val model = loadedModel
            loadedModel = null
            runCatching { model?.close() }
        }
        _state.value = SpeechRecognitionState.Idle
    }

    private fun closeRecognizerLocked() {
        val recognizer = activeRecognizer
        activeRecognizer = null
        runCatching { recognizer?.close() }
    }

    private fun skipFully(input: FileInputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val discard = ByteArray(64)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(discard, 0, minOf(remaining.toInt(), discard.size))
                if (read == -1) break
                remaining -= read
            }
        }
    }

    companion object {
        fun parseTextField(jsonRaw: String?, fieldName: String): String {
            if (jsonRaw.isNullOrBlank()) return ""
            return runCatching {
                JSONObject(jsonRaw).optString(fieldName, "").trim()
            }.getOrDefault("")
        }
    }
}
