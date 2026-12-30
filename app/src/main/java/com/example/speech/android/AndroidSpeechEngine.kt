package com.example.speech.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.example.core.network.NetworkMonitor
import com.example.core.preferences.AppPreferencesRepository
import com.example.speech.EngineDiagnostic
import com.example.speech.OfflineSupportStatus
import com.example.speech.PersianSupportStatus
import com.example.speech.SpeechAvailability
import com.example.speech.SpeechEngineError
import com.example.speech.SpeechEngineType
import com.example.speech.SpeechInputMode
import com.example.speech.SpeechPrivacyStatus
import com.example.speech.SpeechRecognitionEngine
import com.example.speech.SpeechRecognitionState
import com.example.speech.SpeechResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Snapshot of the device's system `RecognitionService` capabilities and privacy posture.
 */
data class AndroidSpeechCapabilities(
    val isServiceAvailable: Boolean,
    val isOnDeviceApiAvailable: Boolean = false,
    val providerPackage: String? = null,
    val providerLabel: String? = null,
    val persianSupport: PersianSupportStatus = PersianSupportStatus.UNKNOWN,
    val offlineSupport: OfflineSupportStatus = OfflineSupportStatus.UNKNOWN,
    val installedLocales: List<String> = emptyList()
)

interface AndroidSpeechCallbacks {
    fun onReadyForSpeech()
    fun onRmsChanged(normalizedLevel: Float)
    fun onPartialText(text: String)
    fun onFinalText(text: String)
    fun onError(errorCode: Int, mappedError: SpeechEngineError)
    fun onEndOfSpeech()
}

/**
 * Abstraction over Android's main-thread `SpeechRecognizer` API so business logic,
 * privacy gates, timeout handling, and fallback transitions are fully testable on JVM/Robolectric.
 */
interface AndroidSpeechBackend {
    suspend fun inspectCapabilities(localeTag: String): AndroidSpeechCapabilities
    fun startListening(
        intentExtras: AndroidSpeechRequestConfig,
        preferOnDevice: Boolean,
        callbacks: AndroidSpeechCallbacks
    ): Result<Unit>
    fun stopListening()
    fun cancel()
    fun destroy()
}

/**
 * Privacy-minimal request configuration passed to `SpeechRecognizer`.
 * NEVER carries patient name, national ID, phone number, file code, or clinical notes.
 */
data class AndroidSpeechRequestConfig(
    val localeTag: String = AndroidSpeechEngine.PERSIAN_LOCALE_TAG,
    val callingPackage: String,
    val preferOfflineHint: Boolean = true,
    val partialResults: Boolean = true
)

/**
 * Real Android `SpeechRecognizer` implementation executing all binder/service calls strictly
 * on the Main Thread, enforcing single-instance lifecycle safety, and honestly inspecting
 * `RecognitionService` + API 33+ `checkRecognitionSupport`.
 */
class SystemAndroidSpeechBackend(
    appContext: Context
) : AndroidSpeechBackend {

    private val context = appContext.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var activeSessionId: Long = 0L

    override suspend fun inspectCapabilities(localeTag: String): AndroidSpeechCapabilities {
        val isServiceAvailable = runCatching {
            SpeechRecognizer.isRecognitionAvailable(context)
        }.getOrDefault(false)

        val resolvedProvider = resolveActiveRecognitionService()
        val isOnDeviceAvailable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            }.getOrDefault(false)
        } else {
            false
        }

        if (!isServiceAvailable && !isOnDeviceAvailable) {
            return AndroidSpeechCapabilities(
                isServiceAvailable = false,
                isOnDeviceApiAvailable = false,
                providerPackage = resolvedProvider?.first,
                providerLabel = resolvedProvider?.second,
                persianSupport = PersianSupportStatus.UNKNOWN,
                offlineSupport = OfflineSupportStatus.UNKNOWN
            )
        }

        // API 33+ lets us query real installed/pending/supported on-device languages honestly.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && isOnDeviceAvailable) {
            val support = queryOnDeviceSupportApi33(localeTag)
            if (support != null) {
                return AndroidSpeechCapabilities(
                    isServiceAvailable = true,
                    isOnDeviceApiAvailable = true,
                    providerPackage = resolvedProvider?.first,
                    providerLabel = resolvedProvider?.second,
                    persianSupport = support.persianSupport,
                    offlineSupport = support.offlineSupport,
                    installedLocales = support.installedLocales
                )
            }
        }

        // API 24–32 (or if checkRecognitionSupport did not reply): we cannot verify offline Persian.
        // EXTRA_PREFER_OFFLINE is strictly a hint, NOT a guarantee!
        return AndroidSpeechCapabilities(
            isServiceAvailable = isServiceAvailable || isOnDeviceAvailable,
            isOnDeviceApiAvailable = isOnDeviceAvailable,
            providerPackage = resolvedProvider?.first,
            providerLabel = resolvedProvider?.second,
            persianSupport = PersianSupportStatus.UNKNOWN,
            offlineSupport = OfflineSupportStatus.PREFER_OFFLINE_ONLY
        )
    }

    private fun resolveActiveRecognitionService(): Pair<String, String>? {
        return runCatching {
            val pm = context.packageManager
            val configuredRaw = runCatching {
                Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
            }.getOrNull()
            val configuredComponent = configuredRaw
                ?.takeIf { it.isNotBlank() }
                ?.let { ComponentName.unflattenFromString(it) }

            val intent = Intent(RecognitionService.SERVICE_INTERFACE)
            val resolvedList = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(intent, 0)
            }

            val preferredMatch = if (configuredComponent != null) {
                resolvedList.firstOrNull {
                    it.serviceInfo?.packageName == configuredComponent.packageName
                }
            } else {
                null
            }
            val chosen = preferredMatch ?: resolvedList.firstOrNull()
            val pkg = chosen?.serviceInfo?.packageName ?: configuredComponent?.packageName
                ?: return@runCatching null
            val label = chosen?.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
            pkg to label
        }.getOrNull()
    }

    private suspend fun queryOnDeviceSupportApi33(localeTag: String): SupportQueryOutcome? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val deferred = CompletableDeferred<SupportQueryOutcome?>()
        var tempRecognizer: SpeechRecognizer? = null

        val executed = runOnMainSyncOrPost {
            runCatching {
                val rec = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                tempRecognizer = rec
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                }
                rec.checkRecognitionSupport(
                    intent,
                    ContextCompat.getMainExecutor(context),
                    object : RecognitionSupportCallback {
                        override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                            val installed = recognitionSupport.installedOnDeviceLanguages
                            val pending = recognitionSupport.pendingOnDeviceLanguages
                            val supported = recognitionSupport.supportedOnDeviceLanguages
                            val online = recognitionSupport.onlineLanguages

                            val outcome = when {
                                installed.any(::matchesPersianLocale) -> SupportQueryOutcome(
                                    persianSupport = PersianSupportStatus.SUPPORTED_ON_DEVICE,
                                    offlineSupport = OfflineSupportStatus.VERIFIED_ON_DEVICE,
                                    installedLocales = installed
                                )
                                pending.any(::matchesPersianLocale) -> SupportQueryOutcome(
                                    persianSupport = PersianSupportStatus.PENDING_DOWNLOAD,
                                    offlineSupport = OfflineSupportStatus.PREFER_OFFLINE_ONLY,
                                    installedLocales = installed
                                )
                                supported.any(::matchesPersianLocale) -> SupportQueryOutcome(
                                    persianSupport = PersianSupportStatus.PENDING_DOWNLOAD,
                                    offlineSupport = OfflineSupportStatus.PREFER_OFFLINE_ONLY,
                                    installedLocales = installed
                                )
                                online.any(::matchesPersianLocale) -> SupportQueryOutcome(
                                    persianSupport = PersianSupportStatus.SUPPORTED,
                                    offlineSupport = OfflineSupportStatus.ONLINE_ONLY,
                                    installedLocales = installed
                                )
                                else -> SupportQueryOutcome(
                                    persianSupport = PersianSupportStatus.NOT_SUPPORTED,
                                    offlineSupport = OfflineSupportStatus.UNKNOWN,
                                    installedLocales = installed
                                )
                            }
                            if (!deferred.isCompleted) deferred.complete(outcome)
                        }

                        override fun onError(error: Int) {
                            if (!deferred.isCompleted) deferred.complete(null)
                        }
                    }
                )
            }.onFailure {
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }
        if (!executed) return null

        val result = withTimeoutOrNull(2500L) { deferred.await() }
        mainHandler.post {
            runCatching { tempRecognizer?.destroy() }
        }
        return result
    }

    override fun startListening(
        intentExtras: AndroidSpeechRequestConfig,
        preferOnDevice: Boolean,
        callbacks: AndroidSpeechCallbacks
    ): Result<Unit> {
        val sessionId = ++activeSessionId
        return runCatching {
            runOnMain {
                if (sessionId != activeSessionId) return@runOnMain
                destroyRecognizerOnMain()

                val rec = if (preferOnDevice &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
                ) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }

                rec.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        if (sessionId == activeSessionId) callbacks.onReadyForSpeech()
                    }

                    override fun onBeginningOfSpeech() = Unit

                    override fun onRmsChanged(rmsdB: Float) {
                        if (sessionId != activeSessionId) return
                        // Normalize typical [-2 dB .. 10 dB] SpeechRecognizer RMS into [0f .. 1f]
                        val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        callbacks.onRmsChanged(normalized)
                    }

                    override fun onBufferReceived(buffer: ByteArray?) = Unit

                    override fun onEndOfSpeech() {
                        if (sessionId == activeSessionId) callbacks.onEndOfSpeech()
                    }

                    override fun onError(error: Int) {
                        if (sessionId != activeSessionId) return
                        callbacks.onError(error, AndroidSpeechEngine.mapRecognizerError(error))
                    }

                    override fun onResults(results: Bundle?) {
                        if (sessionId != activeSessionId) return
                        val matches = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            .orEmpty()
                        val best = matches.firstOrNull { it.isNotBlank() }.orEmpty().trim()
                        callbacks.onFinalText(best)
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        if (sessionId != activeSessionId) return
                        val matches = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            .orEmpty()
                        val best = matches.firstOrNull { it.isNotBlank() }.orEmpty().trim()
                        if (best.isNotEmpty()) callbacks.onPartialText(best)
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, intentExtras.localeTag)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, intentExtras.localeTag)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, intentExtras.partialResults)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, intentExtras.callingPackage)
                    // Hint only — does NOT guarantee offline processing on all devices/services!
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, intentExtras.preferOfflineHint)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
                    putExtra(
                        RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                        1500L
                    )
                }

                recognizer = rec
                rec.startListening(intent)
            }
        }
    }

    override fun stopListening() {
        runOnMain {
            runCatching { recognizer?.stopListening() }
        }
    }

    override fun cancel() {
        activeSessionId++
        runOnMain {
            runCatching { recognizer?.cancel() }
            destroyRecognizerOnMain()
        }
    }

    override fun destroy() {
        activeSessionId++
        runOnMain {
            destroyRecognizerOnMain()
        }
    }

    private fun destroyRecognizerOnMain() {
        val current = recognizer
        recognizer = null
        runCatching { current?.cancel() }
        runCatching { current?.destroy() }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun runOnMainSyncOrPost(block: () -> Unit): Boolean {
        return try {
            runOnMain(block)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private data class SupportQueryOutcome(
        val persianSupport: PersianSupportStatus,
        val offlineSupport: OfflineSupportStatus,
        val installedLocales: List<String>
    )

    private fun matchesPersianLocale(tag: String): Boolean {
        val lower = tag.lowercase().replace('_', '-')
        return lower == "fa" || lower.startsWith("fa-")
    }
}

/**
 * Primary Persian speech recognition engine backed by Android's built-in `SpeechRecognizer`.
 *
 * Strict privacy & engineering invariants:
 * - Never assumes `EXTRA_PREFER_OFFLINE` guarantees offline processing.
 * - Verifies `RecognitionService` provider and API 33+ on-device Persian support.
 * - Blocks automatic external/unknown-policy recognition unless doctor explicitly consented.
 * - Never passes any patient PII in `RecognizerIntent`.
 * - Enforces single-instance Main-Thread execution, timeout protection, and leak-free `release()`.
 */
class AndroidSpeechEngine(
    private val context: Context,
    private val preferencesRepository: AppPreferencesRepository,
    private val networkMonitor: NetworkMonitor,
    private val backend: AndroidSpeechBackend = SystemAndroidSpeechBackend(context),
    private val recognitionTimeoutMs: Long = DEFAULT_RECOGNITION_TIMEOUT_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
) : SpeechRecognitionEngine {

    override val engineType: SpeechEngineType = SpeechEngineType.ANDROID_SPEECH

    private val _state = MutableStateFlow<SpeechRecognitionState>(SpeechRecognitionState.Idle)
    override val state: StateFlow<SpeechRecognitionState> = _state.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private var activeMode: SpeechInputMode = SpeechInputMode.FREE_DICTATION
    private var timeoutJob: Job? = null
    @Volatile private var sessionToken: Long = 0L
    @Volatile private var isReleased: Boolean = false
    @Volatile private var lastCapabilities: AndroidSpeechCapabilities? = null
    @Volatile private var lastPartialText: String = ""

    fun getLastPartialText(): String = lastPartialText

    override suspend fun inspectAvailability(): EngineDiagnostic {
        val prefs = preferencesRepository.preferences.first()
        val networkConnected = networkMonitor.currentStatus().isConnected
        val caps = backend.inspectCapabilities(PERSIAN_LOCALE_TAG)
        lastCapabilities = caps

        val providerDisplay = caps.providerLabel ?: caps.providerPackage ?: "نامشخص"
        val privacyStatus = evaluatePrivacyStatus(
            caps = caps,
            onlineConsentGranted = prefs.onlineAudioConsentGranted
        )

        if (!caps.isServiceAvailable) {
            return EngineDiagnostic(
                engineType = engineType,
                availability = SpeechAvailability.SERVICE_UNAVAILABLE,
                detailMessageFa = "سرویس تشخیص گفتار اندروید (RecognitionService) یافت نشد یا غیرفعال است؛ از Vosk استفاده کنید.",
                serviceProviderPackage = caps.providerPackage,
                serviceProviderLabel = caps.providerLabel,
                persianSupportStatus = caps.persianSupport,
                offlineSupportStatus = caps.offlineSupport,
                privacyStatus = SpeechPrivacyStatus.UNKNOWN_POLICY_BLOCKED
            )
        }

        if (caps.persianSupport == PersianSupportStatus.NOT_SUPPORTED) {
            return EngineDiagnostic(
                engineType = engineType,
                availability = SpeechAvailability.LANGUAGE_NOT_SUPPORTED,
                detailMessageFa = "زبان فارسی ($PERSIAN_LOCALE_TAG) روی سرویس «$providerDisplay» پشتیبانی نمی‌شود؛ از Vosk آفلاین استفاده کنید.",
                serviceProviderPackage = caps.providerPackage,
                serviceProviderLabel = caps.providerLabel,
                persianSupportStatus = caps.persianSupport,
                offlineSupportStatus = caps.offlineSupport,
                privacyStatus = privacyStatus
            )
        }

        // Strict privacy gate: never auto-route to an unverified/cloud-capable RecognitionService
        // without explicit doctor consent!
        if (privacyStatus == SpeechPrivacyStatus.EXTERNAL_CONSENT_REQUIRED ||
            privacyStatus == SpeechPrivacyStatus.UNKNOWN_POLICY_BLOCKED
        ) {
            val detail = when {
                caps.offlineSupport == OfflineSupportStatus.ONLINE_ONLY && !networkConnected ->
                    "سرویس «$providerDisplay» برای فارسی آنلاین است و اینترنت قطع است. از Vosk آفلاین استفاده کنید."
                caps.persianSupport == PersianSupportStatus.PENDING_DOWNLOAD ->
                    "بسته آفلاین فارسی برای «$providerDisplay» هنوز روی دستگاه دانلود نشده است؛ تا آن زمان از Vosk استفاده کنید یا رضایت آنلاین بدهید."
                else ->
                    "سیاست پردازش آفلاین سرویس «$providerDisplay» قطعی نیست (EXTRA_PREFER_OFFLINE تضمین آفلاین نیست). بدون رضایت صریح پزشک، Vosk آفلاین پیشنهاد می‌شود."
            }
            return EngineDiagnostic(
                engineType = engineType,
                availability = SpeechAvailability.PRIVACY_REVIEW_REQUIRED,
                detailMessageFa = detail,
                serviceProviderPackage = caps.providerPackage,
                serviceProviderLabel = caps.providerLabel,
                persianSupportStatus = caps.persianSupport,
                offlineSupportStatus = caps.offlineSupport,
                privacyStatus = privacyStatus
            )
        }

        if (caps.offlineSupport == OfflineSupportStatus.ONLINE_ONLY && !networkConnected) {
            return EngineDiagnostic(
                engineType = engineType,
                availability = SpeechAvailability.NO_INTERNET,
                detailMessageFa = "سرویس «$providerDisplay» نیازمند اینترنت است و اتصال برقرار نیست.",
                serviceProviderPackage = caps.providerPackage,
                serviceProviderLabel = caps.providerLabel,
                persianSupportStatus = caps.persianSupport,
                offlineSupportStatus = caps.offlineSupport,
                privacyStatus = privacyStatus
            )
        }

        val readyMsg = when (privacyStatus) {
            SpeechPrivacyStatus.LOCAL_ONLY ->
                "آماده روی «$providerDisplay» با پشتیبانی آفلاین تأییدشده فارسی ($PERSIAN_LOCALE_TAG)."
            SpeechPrivacyStatus.EXTERNAL_CONSENT_GRANTED ->
                "آماده روی «$providerDisplay» (احتمال پردازش آنلاین؛ با رضایت صریح پزشک مجاز شده است)."
        }

        return EngineDiagnostic(
            engineType = engineType,
            availability = SpeechAvailability.READY,
            detailMessageFa = readyMsg,
            serviceProviderPackage = caps.providerPackage,
            serviceProviderLabel = caps.providerLabel,
            persianSupportStatus = caps.persianSupport,
            offlineSupportStatus = caps.offlineSupport,
            privacyStatus = privacyStatus
        )
    }

    override suspend fun startListening(mode: SpeechInputMode): Result<Unit> {
        isReleased = false
        lastPartialText = ""
        activeMode = mode
        _state.value = SpeechRecognitionState.Initializing

        val diagnostic = inspectAvailability()
        when (diagnostic.availability) {
            SpeechAvailability.READY -> Unit
            SpeechAvailability.SERVICE_UNAVAILABLE ->
                return failWith(SpeechEngineError.ServiceUnavailable)
            SpeechAvailability.LANGUAGE_NOT_SUPPORTED ->
                return failWith(SpeechEngineError.LanguageNotSupported(PERSIAN_LOCALE_TAG))
            SpeechAvailability.NO_INTERNET ->
                return failWith(SpeechEngineError.NetworkUnavailable)
            SpeechAvailability.PRIVACY_REVIEW_REQUIRED ->
                return failWith(
                    SpeechEngineError.PrivacyConsentRequired(
                        diagnostic.serviceProviderLabel
                            ?: diagnostic.serviceProviderPackage
                            ?: "نامشخص"
                    )
                )
            else ->
                return failWith(SpeechEngineError.ConnectionFailed(diagnostic.detailMessageFa))
        }

        val token = ++sessionToken
        val preferOnDevice = lastCapabilities?.offlineSupport == OfflineSupportStatus.VERIFIED_ON_DEVICE
        val requestConfig = AndroidSpeechRequestConfig(
            localeTag = PERSIAN_LOCALE_TAG,
            callingPackage = context.packageName,
            preferOfflineHint = true,
            partialResults = true
        )

        val callbacks = object : AndroidSpeechCallbacks {
            override fun onReadyForSpeech() {
                if (isReleased || token != sessionToken) return
                _state.value = SpeechRecognitionState.Listening(engineType, activeMode)
                restartTimeoutWatchdog(token)
            }

            override fun onRmsChanged(normalizedLevel: Float) {
                if (isReleased || token != sessionToken) return
                _rmsLevel.value = normalizedLevel
            }

            override fun onPartialText(text: String) {
                if (isReleased || token != sessionToken) return
                lastPartialText = text
                restartTimeoutWatchdog(token)
                _state.value = SpeechRecognitionState.ResultReady(
                    SpeechResult(
                        engine = engineType,
                        mode = activeMode,
                        transcript = text,
                        isFinal = false,
                        detectedLanguage = PERSIAN_LOCALE_TAG
                    )
                )
            }

            override fun onFinalText(text: String) {
                if (isReleased || token != sessionToken) return
                cancelTimeoutWatchdog()
                _rmsLevel.value = 0f
                val resolved = text.ifBlank { lastPartialText }.trim()
                lastPartialText = ""
                if (resolved.isNotEmpty()) {
                    _state.value = SpeechRecognitionState.ResultReady(
                        SpeechResult(
                            engine = engineType,
                            mode = activeMode,
                            transcript = resolved,
                            isFinal = true,
                            detectedLanguage = PERSIAN_LOCALE_TAG
                        )
                    )
                } else {
                    _state.value = SpeechRecognitionState.Idle
                }
            }

            override fun onError(errorCode: Int, mappedError: SpeechEngineError) {
                if (isReleased || token != sessionToken) return
                cancelTimeoutWatchdog()
                _rmsLevel.value = 0f
                _state.value = SpeechRecognitionState.Error(mappedError)
            }

            override fun onEndOfSpeech() {
                if (isReleased || token != sessionToken) return
                _rmsLevel.value = 0f
                _state.value = SpeechRecognitionState.Processing(engineType)
                restartTimeoutWatchdog(token)
            }
        }

        val startRes = backend.startListening(
            intentExtras = requestConfig,
            preferOnDevice = preferOnDevice,
            callbacks = callbacks
        )
        return if (startRes.isSuccess) {
            if (_state.value !is SpeechRecognitionState.Listening &&
                _state.value !is SpeechRecognitionState.ResultReady &&
                _state.value !is SpeechRecognitionState.Error
            ) {
                _state.value = SpeechRecognitionState.Listening(engineType, mode)
            }
            restartTimeoutWatchdog(token)
            Result.success(Unit)
        } else {
            cancelTimeoutWatchdog()
            val reason = startRes.exceptionOrNull()?.localizedMessage ?: "خطا در شروع سرویس تشخیص گفتار"
            failWith(SpeechEngineError.ConnectionFailed(reason))
        }
    }

    override suspend fun stopListening() {
        cancelTimeoutWatchdog()
        _rmsLevel.value = 0f
        backend.stopListening()
        if (_state.value is SpeechRecognitionState.Listening) {
            _state.value = SpeechRecognitionState.Processing(engineType)
        }
    }

    override suspend fun cancel() {
        sessionToken++
        cancelTimeoutWatchdog()
        lastPartialText = ""
        _rmsLevel.value = 0f
        backend.cancel()
        _state.value = SpeechRecognitionState.Idle
    }

    /**
     * Releases the underlying `SpeechRecognizer` and invalidates any pending callbacks
     * so destroyed screens/ViewModels never receive late events.
     */
    fun release() {
        isReleased = true
        sessionToken++
        cancelTimeoutWatchdog()
        lastPartialText = ""
        _rmsLevel.value = 0f
        backend.destroy()
        _state.value = SpeechRecognitionState.Idle
    }

    private fun restartTimeoutWatchdog(token: Long) {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(recognitionTimeoutMs)
            if (!isReleased && token == sessionToken) {
                sessionToken++
                _rmsLevel.value = 0f
                backend.cancel()
                _state.value = SpeechRecognitionState.Error(SpeechEngineError.RecognitionTimeout)
            }
        }
    }

    private fun cancelTimeoutWatchdog() {
        timeoutJob?.cancel()
        timeoutJob = null
    }

    private fun <T> failWith(error: SpeechEngineError): Result<T> {
        _rmsLevel.value = 0f
        _state.value = SpeechRecognitionState.Error(error)
        return Result.failure(IllegalStateException(error.messageFa))
    }

    companion object {
        const val PERSIAN_LOCALE_TAG = "fa-IR"
        const val DEFAULT_RECOGNITION_TIMEOUT_MS = 18_000L

        fun evaluatePrivacyStatus(
            caps: AndroidSpeechCapabilities,
            onlineConsentGranted: Boolean
        ): SpeechPrivacyStatus {
            if (!caps.isServiceAvailable) {
                return SpeechPrivacyStatus.UNKNOWN_POLICY_BLOCKED
            }
            // Only verified API 33+ on-device Persian installation guarantees local-only execution.
            if (caps.offlineSupport == OfflineSupportStatus.VERIFIED_ON_DEVICE &&
                caps.persianSupport == PersianSupportStatus.SUPPORTED_ON_DEVICE
            ) {
                return SpeechPrivacyStatus.LOCAL_ONLY
            }
            // Never assume EXTRA_PREFER_OFFLINE keeps audio local on cloud-capable or unknown services.
            return if (onlineConsentGranted) {
                SpeechPrivacyStatus.EXTERNAL_CONSENT_GRANTED
            } else {
                SpeechPrivacyStatus.EXTERNAL_CONSENT_REQUIRED
            }
        }

        fun mapRecognizerError(errorCode: Int): SpeechEngineError = when (errorCode) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                SpeechEngineError.PermissionDenied
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
                SpeechEngineError.NetworkUnavailable
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
            SpeechRecognizer.ERROR_NO_MATCH ->
                SpeechEngineError.RecognitionTimeout
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                SpeechEngineError.LanguageNotSupported(PERSIAN_LOCALE_TAG)
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS ->
                SpeechEngineError.RateLimited
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                SpeechEngineError.ConnectionFailed("سرویس تشخیص گفتار مشغول است.")
            SpeechRecognizer.ERROR_AUDIO ->
                SpeechEngineError.ConnectionFailed("خطا در دریافت صدای میکروفون.")
            SpeechRecognizer.ERROR_SERVER ->
                SpeechEngineError.ConnectionFailed("خطا از سمت سرویس تشخیص گفتار.")
            SpeechRecognizer.ERROR_CLIENT ->
                SpeechEngineError.ConnectionFailed("خطای داخلی کلاینت تشخیص گفتار.")
            else ->
                SpeechEngineError.ConnectionFailed("خطای ناشناخته تشخیص گفتار (کد $errorCode).")
        }
    }
}
