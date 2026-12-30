package com.example.speech.ditfa

import com.example.core.network.NetworkMonitor
import com.example.core.preferences.AppPreferencesRepository
import com.example.core.security.EncryptedAudioStore
import com.example.core.security.SecureFileUtils
import com.example.speech.EngineDiagnostic
import com.example.speech.QuotaInfo
import com.example.speech.SpeechAvailability
import com.example.speech.SpeechEngineError
import com.example.speech.SpeechEngineType
import com.example.speech.SpeechInputMode
import com.example.speech.SpeechRecognitionEngine
import com.example.speech.SpeechRecognitionState
import com.example.speech.SpeechResult
import com.example.speech.audio.WavAudioChunker
import com.example.speech.audio.WavFileHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class DitfaTranscriptionMeta(
    val text: String,
    val detectedLanguage: String?,
    val durationSeconds: Double?,
    val chargeMode: String?,
    val audioSecondsHeader: String?
)

sealed interface ChunkedTranscriptionResult {
    data class Completed(
        val text: String,
        val totalChunks: Int,
        val totalDurationSeconds: Double
    ) : ChunkedTranscriptionResult

    data class PartialFailure(
        val accumulatedText: String,
        val completedChunkCount: Int,
        val totalChunks: Int,
        val remainingChunkPaths: List<String>,
        val errorMessageFa: String
    ) : ChunkedTranscriptionResult
}

/**
 * Real Ditfa Platform Speech-to-Text engine using verified official documentation:
 * - Transcription endpoint: POST https://gateway.ditfa.com/v1/audio/transcriptions
 * - Credits/Balance endpoint: GET https://gateway.ditfa.com/v1/credits
 * - Model: `ditfa/fa-stt-v1`
 * - Auth: Bearer token (`sk-dp-...`) retrieved exclusively from Android Keystore (never hardcoded).
 *
 * Strict privacy:
 * - Refuses to transmit ANY audio unless `onlineAudioConsentGranted == true`.
 * - Transmits ONLY the audio recording, `model`, `response_format`, and `language=fa`.
 *   NEVER transmits patient name, national ID, phone number, or medical record data.
 */
class DitfaOnlineSpeechEngine(
    private val networkMonitor: NetworkMonitor,
    private val preferencesRepository: AppPreferencesRepository,
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
) : SpeechRecognitionEngine {

    override val engineType: SpeechEngineType = SpeechEngineType.DITFA_ONLINE

    private val _state = MutableStateFlow<SpeechRecognitionState>(SpeechRecognitionState.Idle)
    override val state: StateFlow<SpeechRecognitionState> = _state.asStateFlow()

    @Volatile
    private var activeCall: Call? = null

    override suspend fun inspectAvailability(): EngineDiagnostic {
        val prefs = preferencesRepository.preferences.first()
        val quota = QuotaInfo(
            usedRequests = prefs.ditfaMonthlyQuotaUsed,
            monthlyLimit = prefs.ditfaMonthlyQuotaLimit,
            walletBalanceDisplay = prefs.ditfaLastWalletBalance,
            lastChargeMode = prefs.ditfaLastChargeMode,
            lastAudioSeconds = prefs.ditfaLastAudioSeconds
        )
        val network = networkMonitor.currentStatus()

        return when {
            !prefs.onlineAudioConsentGranted -> EngineDiagnostic(
                engineType = engineType,
                availability = SpeechAvailability.CONSENT_REQUIRED,
                detailMessageFa = "ارسال صوت به سرویس آنلاین غیرفعال است. نیازمند رضایت صریح پزشک و بیمار.",
                quotaInfo = quota
            )
            !prefs.hasDitfaTokenSaved -> EngineDiagnostic(
                engineType = engineType,
                availability = SpeechAvailability.TOKEN_MISSING,
                detailMessageFa = "کلید API Ditfa (sk-dp-...) ثبت نشده است. کلید به‌صورت رمزنگاری‌شده در Android Keystore نگهداری می‌شود.",
                quotaInfo = quota
            )
            !network.isConnected -> EngineDiagnostic(
                engineType = engineType,
                availability = SpeechAvailability.NO_INTERNET,
                detailMessageFa = "اتصال اینترنت برقرار نیست؛ از موتور آفلاین Vosk استفاده خواهد شد.",
                quotaInfo = quota
            )
            quota.isExceeded -> EngineDiagnostic(
                engineType = engineType,
                availability = SpeechAvailability.QUOTA_EXCEEDED,
                detailMessageFa = "سقف مصرف ماهانه محلی تنظیم‌شده به پایان رسیده است.",
                quotaInfo = quota
            )
            else -> EngineDiagnostic(
                engineType = engineType,
                availability = SpeechAvailability.READY,
                detailMessageFa = "متصل و آماده ارسال صوت به ditfa/fa-stt-v1 (حداکثر ۲ دقیقه / ۲۵ مگابایت).",
                quotaInfo = quota
            )
        }
    }

    override suspend fun startListening(mode: SpeechInputMode): Result<Unit> {
        val diagnostic = inspectAvailability()
        return when (diagnostic.availability) {
            SpeechAvailability.READY -> {
                _state.value = SpeechRecognitionState.Listening(engineType, mode)
                Result.success(Unit)
            }
            SpeechAvailability.CONSENT_REQUIRED -> failWith(SpeechEngineError.ConsentRequired)
            SpeechAvailability.TOKEN_MISSING -> failWith(SpeechEngineError.TokenMissing)
            SpeechAvailability.NO_INTERNET -> failWith(SpeechEngineError.NetworkUnavailable)
            SpeechAvailability.QUOTA_EXCEEDED -> failWith(SpeechEngineError.QuotaExceeded)
            else -> failWith(SpeechEngineError.ConnectionFailed(diagnostic.detailMessageFa))
        }
    }

    /**
     * Uploads ONLY the recorded WAV file (no patient PII!) to Ditfa Platform API.
     */
    suspend fun transcribeWavFile(
        wavFile: File,
        mode: SpeechInputMode = SpeechInputMode.FREE_DICTATION
    ): Result<DitfaTranscriptionMeta> = withContext(Dispatchers.IO) {
        val prefs = preferencesRepository.preferences.first()
        if (!prefs.onlineAudioConsentGranted) {
            return@withContext failWith(SpeechEngineError.ConsentRequired)
        }
        if (!networkMonitor.currentStatus().isConnected) {
            return@withContext failWith(SpeechEngineError.NetworkUnavailable)
        }
        if (prefs.ditfaMonthlyQuotaUsed >= prefs.ditfaMonthlyQuotaLimit) {
            return@withContext failWith(SpeechEngineError.QuotaExceeded)
        }
        val apiKey = preferencesRepository.getDecryptedDitfaToken()
        if (apiKey.isNullOrBlank()) {
            return@withContext failWith(SpeechEngineError.TokenMissing)
        }
        if (!wavFile.exists() || wavFile.length() <= WavFileHelper.HEADER_SIZE) {
            return@withContext failWith(SpeechEngineError.ConnectionFailed("فایل صوتی خالی است."))
        }
        if (wavFile.length() > WavFileHelper.MAX_DITFA_FILE_BYTES) {
            return@withContext failWith(SpeechEngineError.AudioTooLong)
        }
        val exactDurationSec = WavFileHelper.durationSecondsOf(wavFile)
        if (exactDurationSec > WavFileHelper.MAX_DITFA_DURATION_SECONDS.toDouble()) {
            return@withContext failWith(SpeechEngineError.AudioTooLong)
        }

        return@withContext executeTranscriptionUpload(
            audioBody = wavFile.asRequestBody("audio/wav".toMediaType()),
            mode = mode,
            apiKey = apiKey
        )
    }

    /**
     * Uploads in-memory WAV bytes (e.g., decrypted from an encrypted pending retry chunk)
     * without ever writing plaintext WAV back to disk.
     * Callers must wipe `wavBytes` via `SecureFileUtils.wipeBytes` in a `finally` block.
     */
    suspend fun transcribeWavBytes(
        wavBytes: ByteArray,
        mode: SpeechInputMode = SpeechInputMode.FREE_DICTATION
    ): Result<DitfaTranscriptionMeta> = withContext(Dispatchers.IO) {
        val prefs = preferencesRepository.preferences.first()
        if (!prefs.onlineAudioConsentGranted) {
            return@withContext failWith(SpeechEngineError.ConsentRequired)
        }
        if (!networkMonitor.currentStatus().isConnected) {
            return@withContext failWith(SpeechEngineError.NetworkUnavailable)
        }
        if (prefs.ditfaMonthlyQuotaUsed >= prefs.ditfaMonthlyQuotaLimit) {
            return@withContext failWith(SpeechEngineError.QuotaExceeded)
        }
        val apiKey = preferencesRepository.getDecryptedDitfaToken()
        if (apiKey.isNullOrBlank()) {
            return@withContext failWith(SpeechEngineError.TokenMissing)
        }
        if (wavBytes.size <= WavFileHelper.HEADER_SIZE) {
            return@withContext failWith(SpeechEngineError.ConnectionFailed("فایل صوتی خالی است."))
        }
        if (wavBytes.size.toLong() > WavFileHelper.MAX_DITFA_FILE_BYTES) {
            return@withContext failWith(SpeechEngineError.AudioTooLong)
        }
        val exactDurationSec = (wavBytes.size - WavFileHelper.HEADER_SIZE).toDouble() /
            WavFileHelper.BYTES_PER_SECOND.toDouble()
        if (exactDurationSec > WavFileHelper.MAX_DITFA_DURATION_SECONDS.toDouble()) {
            return@withContext failWith(SpeechEngineError.AudioTooLong)
        }

        return@withContext executeTranscriptionUpload(
            audioBody = wavBytes.toRequestBody("audio/wav".toMediaType()),
            mode = mode,
            apiKey = apiKey
        )
    }

    private suspend fun executeTranscriptionUpload(
        audioBody: RequestBody,
        mode: SpeechInputMode,
        apiKey: String
    ): Result<DitfaTranscriptionMeta> {
        _state.value = SpeechRecognitionState.Processing(engineType)

        var call: Call? = null
        return try {
            val multipartBody = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", MODEL_ID)
                .addFormDataPart("language", "fa")
                .addFormDataPart("response_format", "verbose_json")
                // Neutral generic filename prevents leaking local timestamps or device paths
                .addFormDataPart("file", NEUTRAL_UPLOAD_FILENAME, audioBody)
                .build()

            val request = Request.Builder()
                .url(TRANSCRIPTIONS_URL)
                .addHeader("Authorization", "Bearer $apiKey")
                .post(multipartBody)
                .build()

            coroutineContext.ensureActive()
            call = okHttpClient.newCall(request)
            activeCall = call
            call.execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val chargeMode = response.header("x-ditfa-charge-mode")
                val audioSecondsHeader = response.header("x-ditfa-audio-seconds")

                if (!response.isSuccessful) {
                    val mapped = mapHttpError(response.code, rawBody)
                    _state.value = SpeechRecognitionState.Error(mapped)
                    return Result.failure(IllegalStateException(mapped.messageFa))
                }

                val parsed = parseVerboseJsonResponse(rawBody, chargeMode, audioSecondsHeader)
                preferencesRepository.incrementDitfaQuotaUsed(
                    chargeMode = chargeMode,
                    audioSeconds = audioSecondsHeader
                )
                _state.value = SpeechRecognitionState.ResultReady(
                    SpeechResult(
                        engine = engineType,
                        mode = mode,
                        transcript = parsed.text,
                        isFinal = true,
                        durationSeconds = parsed.durationSeconds,
                        detectedLanguage = parsed.detectedLanguage
                    )
                )
                Result.success(parsed)
            }
        } catch (ce: CancellationException) {
            _state.value = SpeechRecognitionState.Idle
            throw ce
        } catch (_: IOException) {
            if (call?.isCanceled() == true) {
                _state.value = SpeechRecognitionState.Idle
                Result.failure(CancellationException("ارسال صوت لغو شد."))
            } else {
                failWith(SpeechEngineError.NetworkUnavailable)
            }
        } catch (t: Throwable) {
            failWith(
                SpeechEngineError.ConnectionFailed(
                    redactSecrets(t.localizedMessage ?: "خطای ناشناخته")
                )
            )
        } finally {
            if (activeCall === call) {
                activeCall = null
            }
        }
    }

    /**
     * Transcribes arbitrarily long WAV recordings sequentially via silence-aware chunks
     * strictly below Ditfa's 2-minute limit. Each chunk is deleted immediately upon success.
     * On partial failure, already-transcribed text and remaining chunk paths are preserved for resume.
     */
    suspend fun transcribeWavFileChunked(
        wavFile: File,
        chunksOutputDir: File,
        mode: SpeechInputMode = SpeechInputMode.FREE_DICTATION,
        onChunkProgress: ((completed: Int, total: Int) -> Unit)? = null
    ): ChunkedTranscriptionResult = withContext(Dispatchers.IO) {
        if (!wavFile.exists() || wavFile.length() <= WavFileHelper.HEADER_SIZE) {
            return@withContext ChunkedTranscriptionResult.PartialFailure(
                accumulatedText = "",
                completedChunkCount = 0,
                totalChunks = 0,
                remainingChunkPaths = emptyList(),
                errorMessageFa = "فایل صوتی خالی است."
            )
        }

        val chunks = try {
            WavAudioChunker.splitIntoChunks(
                sourceWav = wavFile,
                outputDir = chunksOutputDir,
                targetChunkSeconds = WavAudioChunker.DEFAULT_TARGET_CHUNK_SECONDS
            )
        } catch (t: Throwable) {
            return@withContext ChunkedTranscriptionResult.PartialFailure(
                accumulatedText = "",
                completedChunkCount = 0,
                totalChunks = 0,
                remainingChunkPaths = listOf(wavFile.absolutePath),
                errorMessageFa = redactSecrets(t.localizedMessage ?: "خطا در قطعه‌بندی فایل صوتی.")
            )
        }

        val sourcePath = wavFile.absolutePath
        val paths = chunks.map { it.file.absolutePath }
        val result = processSequentialChunkPaths(
            chunkPaths = paths,
            sourceWavPathToKeep = sourcePath,
            initialText = "",
            initialCompletedCount = 0,
            totalChunks = chunks.size,
            mode = mode,
            onChunkProgress = onChunkProgress
        )
        result
    }

    /**
     * Resumes a partially completed chunked upload from the first failed chunk without duplicating words.
     */
    suspend fun resumeChunkedTranscription(
        remainingChunkPaths: List<String>,
        priorAccumulatedText: String,
        priorCompletedCount: Int,
        totalChunks: Int,
        mode: SpeechInputMode = SpeechInputMode.FREE_DICTATION,
        encryptedAudioStore: EncryptedAudioStore? = null,
        onChunkProgress: ((completed: Int, total: Int) -> Unit)? = null
    ): ChunkedTranscriptionResult = withContext(Dispatchers.IO) {
        processSequentialChunkPaths(
            chunkPaths = remainingChunkPaths,
            sourceWavPathToKeep = null,
            initialText = priorAccumulatedText,
            initialCompletedCount = priorCompletedCount,
            totalChunks = totalChunks,
            mode = mode,
            encryptedAudioStore = encryptedAudioStore,
            onChunkProgress = onChunkProgress
        )
    }

    private suspend fun processSequentialChunkPaths(
        chunkPaths: List<String>,
        sourceWavPathToKeep: String?,
        initialText: String,
        initialCompletedCount: Int,
        totalChunks: Int,
        mode: SpeechInputMode,
        encryptedAudioStore: EncryptedAudioStore? = null,
        onChunkProgress: ((completed: Int, total: Int) -> Unit)?
    ): ChunkedTranscriptionResult {
        val sb = StringBuilder(initialText.trim())
        var completed = initialCompletedCount
        var totalDuration = 0.0

        for (idx in chunkPaths.indices) {
            coroutineContext.ensureActive()
            val path = chunkPaths[idx]
            val chunkFile = File(path)
            if (!chunkFile.exists()) {
                return ChunkedTranscriptionResult.PartialFailure(
                    accumulatedText = sb.toString().trim(),
                    completedChunkCount = completed,
                    totalChunks = totalChunks,
                    remainingChunkPaths = chunkPaths.subList(idx, chunkPaths.size),
                    errorMessageFa = "یکی از قطعات صوتی موقت یافت نشد."
                )
            }
            val isEncrypted = encryptedAudioStore != null &&
                encryptedAudioStore.isEncryptedAudioFile(chunkFile)

            var chunkDuration = 0.0
            val res = if (isEncrypted) {
                val decryptRes = encryptedAudioStore.decryptToByteArray(chunkFile)
                if (decryptRes.isFailure) {
                    return ChunkedTranscriptionResult.PartialFailure(
                        accumulatedText = sb.toString().trim(),
                        completedChunkCount = completed,
                        totalChunks = totalChunks,
                        remainingChunkPaths = chunkPaths.subList(idx, chunkPaths.size),
                        errorMessageFa = "رمزگشایی قطعه صوتی موقت ناموفق بود."
                    )
                }
                val plainBytes = decryptRes.getOrThrow()
                try {
                    chunkDuration = (plainBytes.size - WavFileHelper.HEADER_SIZE)
                        .coerceAtLeast(0).toDouble() / WavFileHelper.BYTES_PER_SECOND.toDouble()
                    transcribeWavBytes(plainBytes, mode)
                } finally {
                    SecureFileUtils.wipeBytes(plainBytes)
                }
            } else {
                chunkDuration = WavFileHelper.durationSecondsOf(chunkFile)
                transcribeWavFile(chunkFile, mode)
            }

            if (res.isSuccess) {
                val segment = res.getOrNull()?.text.orEmpty().trim()
                if (segment.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(segment)
                }
                completed++
                totalDuration += chunkDuration
                onChunkProgress?.invoke(completed, totalChunks)
                // Clean up synthetic chunk immediately with best-effort secure overwrite
                if (sourceWavPathToKeep == null || path != sourceWavPathToKeep) {
                    SecureFileUtils.secureDelete(chunkFile)
                }
            } else {
                val failure = res.exceptionOrNull()
                if (failure is CancellationException) {
                    throw failure
                }
                val errMsg = redactSecrets(failure?.message ?: "خطا در ارسال قطعه صوتی")
                return ChunkedTranscriptionResult.PartialFailure(
                    accumulatedText = sb.toString().trim(),
                    completedChunkCount = completed,
                    totalChunks = totalChunks,
                    remainingChunkPaths = chunkPaths.subList(idx, chunkPaths.size),
                    errorMessageFa = errMsg
                )
            }
        }

        return ChunkedTranscriptionResult.Completed(
            text = sb.toString().trim(),
            totalChunks = totalChunks,
            totalDurationSeconds = totalDuration
        )
    }

    /**
     * Queries verified `GET https://gateway.ditfa.com/v1/credits` endpoint for prepaid balance.
     */
    suspend fun fetchCredits(): Result<String> = withContext(Dispatchers.IO) {
        val prefs = preferencesRepository.preferences.first()
        if (!networkMonitor.currentStatus().isConnected) {
            return@withContext Result.failure(IllegalStateException("اتصال اینترنت برقرار نیست."))
        }
        val apiKey = preferencesRepository.getDecryptedDitfaToken()
        if (apiKey.isNullOrBlank()) {
            return@withContext Result.failure(IllegalStateException("کلید API Ditfa ثبت نشده است."))
        }
        try {
            val request = Request.Builder()
                .url(CREDITS_URL)
                .addHeader("Authorization", "Bearer $apiKey")
                .get()
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val err = mapHttpError(response.code, rawBody)
                    return@withContext Result.failure(IllegalStateException(err.messageFa))
                }
                val formatted = formatCreditsResponse(rawBody)
                preferencesRepository.updateDitfaWalletBalance(formatted)
                Result.success(formatted)
            }
        } catch (_: IOException) {
            Result.failure(IllegalStateException("قطع ارتباط هنگام استعلام اعتبار Ditfa."))
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(redactSecrets(t.localizedMessage ?: "خطا در استعلام اعتبار")))
        }
    }

    override suspend fun stopListening() {
        if (_state.value is SpeechRecognitionState.Listening) {
            _state.value = SpeechRecognitionState.Idle
        }
    }

    override suspend fun cancel() {
        val callToCancel = activeCall
        activeCall = null
        runCatching { callToCancel?.cancel() }
        _state.value = SpeechRecognitionState.Idle
    }

    private fun <T> failWith(error: SpeechEngineError): Result<T> {
        _state.value = SpeechRecognitionState.Error(error)
        return Result.failure(IllegalStateException(error.messageFa))
    }

    companion object {
        const val MODEL_ID = "ditfa/fa-stt-v1"
        const val BASE_URL = "https://gateway.ditfa.com/v1"
        const val TRANSCRIPTIONS_URL = "$BASE_URL/audio/transcriptions"
        const val CREDITS_URL = "$BASE_URL/credits"
        const val NEUTRAL_UPLOAD_FILENAME = "audio.wav"

        private val DITFA_KEY_PATTERN = Regex("sk-dp-[A-Za-z0-9_-]+")

        /**
         * Ensures no API key token can ever leak into UI messages, logs, or exceptions.
         */
        fun redactSecrets(input: String): String {
            return DITFA_KEY_PATTERN.replace(input, "[کلید مخفی]")
        }

        fun parseVerboseJsonResponse(
            rawBody: String,
            chargeMode: String?,
            audioSecondsHeader: String?
        ): DitfaTranscriptionMeta {
            val json = JSONObject(rawBody)
            val text = json.optString("text", "").trim()
            val language = json.optString("language").takeIf { it.isNotBlank() }
            val duration = if (json.has("duration") && !json.isNull("duration")) {
                json.optDouble("duration")
            } else {
                audioSecondsHeader?.toDoubleOrNull()
            }
            return DitfaTranscriptionMeta(
                text = text,
                detectedLanguage = language,
                durationSeconds = duration,
                chargeMode = chargeMode,
                audioSecondsHeader = audioSecondsHeader
            )
        }

        fun mapHttpError(httpCode: Int, rawBody: String): SpeechEngineError {
            val lower = rawBody.lowercase()
            return when {
                httpCode == 401 || httpCode == 403 -> SpeechEngineError.AuthFailed
                httpCode == 402 -> SpeechEngineError.QuotaExceeded
                httpCode == 429 || lower.contains("rate_limited") -> SpeechEngineError.RateLimited
                httpCode == 400 && lower.contains("too_long") -> SpeechEngineError.AudioTooLong
                httpCode == 400 && lower.contains("unreadable_audio") ->
                    SpeechEngineError.ConnectionFailed("فایل صوتی قابل خواندن نیست یا آسیب دیده است.")
                httpCode == 400 && lower.contains("unsupported_format") ->
                    SpeechEngineError.ConnectionFailed("فرمت صوتی یا خروجی پشتیبانی نمی‌شود.")
                httpCode == 400 && lower.contains("unsupported_language") ->
                    SpeechEngineError.ConnectionFailed("زبان درخواستی پشتیبانی نمی‌شود.")
                httpCode == 503 || lower.contains("busy") ->
                    SpeechEngineError.ConnectionFailed("سرور Ditfa موقتاً شلوغ است. چند ثانیه بعد تلاش کنید.")
                else -> SpeechEngineError.ConnectionFailed("خطای سرور (کد $httpCode)")
            }
        }

        fun formatCreditsResponse(rawBody: String): String {
            return runCatching {
                val json = JSONObject(rawBody)
                val balanceKey = listOf("balance", "credits", "remaining", "balance_usd", "credit_usd")
                    .firstOrNull { json.has(it) && !json.isNull(it) }
                if (balanceKey != null) {
                    redactSecrets("$balanceKey: ${json.opt(balanceKey)}")
                } else {
                    redactSecrets(rawBody.take(120))
                }
            }.getOrElse { redactSecrets(rawBody.take(120)) }
        }
    }
}
