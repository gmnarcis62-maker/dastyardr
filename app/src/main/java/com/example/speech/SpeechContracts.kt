package com.example.speech

import kotlinx.coroutines.flow.StateFlow

enum class SpeechEngineType(
    val modelId: String,
    val titleFa: String,
    val isOfflineCapable: Boolean
) {
    ANDROID_SPEECH(
        modelId = "android-speech-recognizer (fa-IR)",
        titleFa = "تشخیص گفتار داخلی اندروید",
        isOfflineCapable = true
    ),
    VOSK_OFFLINE(
        modelId = "vosk-model-small-fa-0.42",
        titleFa = "موتور آفلاین Vosk",
        isOfflineCapable = true
    ),
    DITFA_ONLINE(
        modelId = "ditfa/fa-stt-v1",
        titleFa = "موتور آنلاین Ditfa",
        isOfflineCapable = false
    )
}

enum class SpeechSelectionMode(val labelFa: String) {
    AUTO("خودکار"),
    MANUAL_ANDROID("داخلی اندروید"),
    MANUAL_OFFLINE("آفلاین (Vosk)"),
    MANUAL_ONLINE("آنلاین (Ditfa)")
}

enum class SpeechInputMode {
    FREE_DICTATION,
    VOICE_COMMAND,
    SMART_ASSISTANT
}

enum class SpeechAvailability {
    READY,
    MODEL_NOT_INSTALLED,
    NO_INTERNET,
    CONSENT_REQUIRED,
    TOKEN_MISSING,
    QUOTA_EXCEEDED,
    ENGINE_LIBRARY_MISSING,
    SERVICE_UNAVAILABLE,
    LANGUAGE_NOT_SUPPORTED,
    PRIVACY_REVIEW_REQUIRED,
    ERROR
}

enum class PersianSupportStatus(val labelFa: String) {
    SUPPORTED_ON_DEVICE("پشتیبانی آفلاین فارسی تأییدشده"),
    SUPPORTED("پشتیبانی فارسی تأییدشده"),
    PENDING_DOWNLOAD("نیازمند دانلود بسته فارسی روی دستگاه"),
    NOT_SUPPORTED("زبان فارسی پشتیبانی نمی‌شود"),
    UNKNOWN("نیازمند بررسی روی گوشی واقعی")
}

enum class OfflineSupportStatus(val labelFa: String) {
    VERIFIED_ON_DEVICE("آفلاین تأییدشده روی دستگاه"),
    PREFER_OFFLINE_ONLY("درخواست آفلاین (تضمینی نیست)"),
    ONLINE_ONLY("فقط آنلاین / سرویس خارجی"),
    UNKNOWN("وضعیت آفلاین نامشخص")
}

enum class SpeechPrivacyStatus(val labelFa: String) {
    LOCAL_ONLY("پردازش محلی روی دستگاه"),
    EXTERNAL_CONSENT_GRANTED("احتمال ارسال آنلاین (با رضایت پزشک)"),
    EXTERNAL_CONSENT_REQUIRED("احتمال ارسال آنلاین — نیازمند رضایت"),
    UNKNOWN_POLICY_BLOCKED("سیاست حریم خصوصی نامشخص — مسدودشده در حالت خودکار")
}

data class QuotaInfo(
    val usedRequests: Int,
    val monthlyLimit: Int,
    val walletBalanceDisplay: String? = null,
    val lastChargeMode: String? = null,
    val lastAudioSeconds: String? = null
) {
    val remaining: Int get() = (monthlyLimit - usedRequests).coerceAtLeast(0)
    val isExceeded: Boolean get() = usedRequests >= monthlyLimit
}

data class EngineDiagnostic(
    val engineType: SpeechEngineType,
    val availability: SpeechAvailability,
    val detailMessageFa: String,
    val quotaInfo: QuotaInfo? = null,
    val localModelSizeBytes: Long? = null,
    val localModelSha256: String? = null,
    val serviceProviderPackage: String? = null,
    val serviceProviderLabel: String? = null,
    val persianSupportStatus: PersianSupportStatus = PersianSupportStatus.UNKNOWN,
    val offlineSupportStatus: OfflineSupportStatus = OfflineSupportStatus.UNKNOWN,
    val privacyStatus: SpeechPrivacyStatus = SpeechPrivacyStatus.LOCAL_ONLY
)

sealed interface SpeechRecognitionState {
    data object Idle : SpeechRecognitionState
    data object Initializing : SpeechRecognitionState
    data class Listening(val engine: SpeechEngineType, val mode: SpeechInputMode) : SpeechRecognitionState
    data class Processing(val engine: SpeechEngineType) : SpeechRecognitionState
    data class ResultReady(val result: SpeechResult) : SpeechRecognitionState
    data class Error(val error: SpeechEngineError) : SpeechRecognitionState
}

data class SpeechResult(
    val engine: SpeechEngineType,
    val mode: SpeechInputMode,
    val transcript: String,
    val isFinal: Boolean,
    val durationSeconds: Double? = null,
    val detectedLanguage: String? = null,
    val parsedCommand: VoiceCommand? = null
)

sealed class SpeechEngineError(val messageFa: String, val recoverable: Boolean) {
    data object PermissionDenied :
        SpeechEngineError("مجوز دسترسی به میکروفون داده نشده است.", true)

    data object NetworkUnavailable :
        SpeechEngineError("اتصال اینترنت برقرار نیست. می‌توانید از موتور آفلاین Vosk استفاده کنید.", true)

    data object ConsentRequired :
        SpeechEngineError("برای ارسال صدا به سرویس آنلاین، رضایت صریح پزشک و بیمار لازم است.", true)

    data object TokenMissing :
        SpeechEngineError("کلید دسترسی Ditfa (sk-dp-...) ثبت نشده است. هیچ کلیدی داخل کد برنامه ذخیره نمی‌شود.", true)

    data object AuthFailed :
        SpeechEngineError("کلید API نامعتبر است یا دسترسی آن لغو شده است.", true)

    data object QuotaExceeded :
        SpeechEngineError("اعتبار یا سهمیه سرویس آنلاین به پایان رسیده است.", true)

    data object RateLimited :
        SpeechEngineError("تعداد درخواست‌ها در دقیقه بیش از حد مجاز است. کمی صبر کنید.", true)

    data object AudioTooLong :
        SpeechEngineError("طول فایل صوتی بیش از سقف مجاز Ditfa (حداکثر ۲ دقیقه / ۲۵ مگابایت) است.", true)

    data object ServiceUnavailable :
        SpeechEngineError("سرویس تشخیص گفتار داخلی اندروید (RecognitionService) روی این دستگاه در دسترس نیست.", true)

    data class LanguageNotSupported(val localeTag: String) :
        SpeechEngineError("زبان فارسی ($localeTag) توسط سرویس تشخیص گفتار دستگاه پشتیبانی نمی‌شود.", true)

    data object RecognitionTimeout :
        SpeechEngineError("زمان انتظار تشخیص گفتار به پایان رسید یا صدایی دریافت نشد.", true)

    data class PrivacyConsentRequired(val providerName: String) :
        SpeechEngineError(
            "سرویس تشخیص گفتار دستگاه ($providerName) ممکن است صدا را به سرور خارجی ارسال کند؛ بدون رضایت صریح پزشک از آن استفاده نمی‌شود.",
            true
        )

    data class ModelNotInstalled(val modelId: String) :
        SpeechEngineError("مدل آفلاین $modelId هنوز دانلود و نصب نشده است.", true)

    data class SdkNotBundled(val engineTitle: String) :
        SpeechEngineError("کتابخانه اجرایی $engineTitle در دسترس نیست.", false)

    data class ConnectionFailed(val reason: String) :
        SpeechEngineError("خطا در ارتباط با موتور گفتار: $reason", true)
}

sealed interface VoiceCommand {
    data object OpenDashboard : VoiceCommand
    data object OpenPatients : VoiceCommand
    data object OpenAppointments : VoiceCommand
    data object NewPrescription : VoiceCommand
    data object SaveDictation : VoiceCommand
    data object CancelSession : VoiceCommand
    data class SearchPatient(val query: String) : VoiceCommand
    data class Unknown(val rawText: String) : VoiceCommand
}

interface SmartAssistantHook {
    suspend fun onCommandRecognized(command: VoiceCommand): Boolean
    suspend fun onDictationCompleted(transcript: String): Boolean
}

interface SpeechRecognitionEngine {
    val engineType: SpeechEngineType
    val state: StateFlow<SpeechRecognitionState>

    suspend fun inspectAvailability(): EngineDiagnostic
    suspend fun startListening(mode: SpeechInputMode): Result<Unit>
    suspend fun stopListening()
    suspend fun cancel()
}
