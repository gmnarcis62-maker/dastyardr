package com.example.speech

import com.example.core.network.NetworkMonitor
import com.example.core.preferences.AppPreferencesRepository
import com.example.speech.android.AndroidSpeechEngine
import com.example.speech.ditfa.DitfaOnlineSpeechEngine
import com.example.speech.vosk.VoskModelManager
import com.example.speech.vosk.VoskOfflineSpeechEngine
import kotlinx.coroutines.flow.first

data class ResolvedEnginePlan(
    val engineType: SpeechEngineType,
    val wasFallback: Boolean,
    val reasonFa: String?,
    val privacyStatus: SpeechPrivacyStatus = SpeechPrivacyStatus.LOCAL_ONLY,
    val persianSupportStatus: PersianSupportStatus = PersianSupportStatus.UNKNOWN,
    val offlineSupportStatus: OfflineSupportStatus = OfflineSupportStatus.UNKNOWN,
    val providerLabel: String? = null
)

/**
 * Coordinates the 3-tier Persian speech recognition hierarchy:
 *   1. Android SpeechRecognizer (primary when available, Persian-supported, and privacy-permitted)
 *   2. Vosk Offline (local privacy-preserving fallback)
 *   3. Ditfa Online (strictly opt-in with explicit doctor consent, token, connectivity, and quota)
 *
 * Also handles Persian voice command parsing, duplicate-free cross-engine transcript merging,
 * and exposes SmartAssistantHook for future expansion.
 */
class SpeechEngineManager(
    val voskModelManager: VoskModelManager,
    val voskEngine: VoskOfflineSpeechEngine,
    val ditfaEngine: DitfaOnlineSpeechEngine,
    private val preferencesRepository: AppPreferencesRepository,
    private val networkMonitor: NetworkMonitor,
    private var smartAssistantHook: SmartAssistantHook? = null,
    val androidSpeechEngine: AndroidSpeechEngine? = null
) {

    fun registerSmartAssistantHook(hook: SmartAssistantHook?) {
        smartAssistantHook = hook
    }

    fun engineFor(type: SpeechEngineType): SpeechRecognitionEngine = when (type) {
        SpeechEngineType.ANDROID_SPEECH -> androidSpeechEngine
            ?: throw IllegalStateException("موتور تشخیص گفتار داخلی اندروید راه‌اندازی نشده است.")
        SpeechEngineType.VOSK_OFFLINE -> voskEngine
        SpeechEngineType.DITFA_ONLINE -> ditfaEngine
    }

    /**
     * Resolves which engine should run right now based on priority:
     *   1. Android SpeechRecognizer (only if available, Persian-supported, and privacy-permitted)
     *   2. Vosk Offline (if Persian model is installed)
     *   3. Ditfa Online (ONLY if explicit consent + allowed fallback + token + internet + quota)
     */
    suspend fun resolveActiveEnginePlan(
        overrideMode: SpeechSelectionMode? = null
    ): ResolvedEnginePlan {
        val prefs = preferencesRepository.preferences.first()
        val mode = overrideMode ?: prefs.speechSelectionMode
        val networkConnected = networkMonitor.currentStatus().isConnected
        val voskInstalled = voskModelManager.isModelInstalled()
        val ditfaReady = prefs.onlineAudioConsentGranted &&
            prefs.hasDitfaTokenSaved &&
            networkConnected &&
            prefs.ditfaMonthlyQuotaUsed < prefs.ditfaMonthlyQuotaLimit
        val ditfaAutoAllowed = prefs.allowDitfaOnlineFallback && ditfaReady
        val androidDiag = androidSpeechEngine?.inspectAvailability()

        return when (mode) {
            SpeechSelectionMode.MANUAL_ANDROID -> {
                if (androidDiag == null) {
                    if (voskInstalled && prefs.fallbackToVoskOnPrimaryFailure) {
                        ResolvedEnginePlan(
                            engineType = SpeechEngineType.VOSK_OFFLINE,
                            wasFallback = true,
                            reasonFa = "موتور داخلی اندروید در دسترس نیست؛ به Vosk آفلاین منتقل شد."
                        )
                    } else {
                        ResolvedEnginePlan(
                            engineType = SpeechEngineType.VOSK_OFFLINE,
                            wasFallback = true,
                            reasonFa = "موتور داخلی اندروید در دسترس نیست."
                        )
                    }
                } else {
                    ResolvedEnginePlan(
                        engineType = SpeechEngineType.ANDROID_SPEECH,
                        wasFallback = false,
                        reasonFa = androidDiag.detailMessageFa,
                        privacyStatus = androidDiag.privacyStatus,
                        persianSupportStatus = androidDiag.persianSupportStatus,
                        offlineSupportStatus = androidDiag.offlineSupportStatus,
                        providerLabel = androidDiag.serviceProviderLabel ?: androidDiag.serviceProviderPackage
                    )
                }
            }
            SpeechSelectionMode.MANUAL_OFFLINE -> ResolvedEnginePlan(
                engineType = SpeechEngineType.VOSK_OFFLINE,
                wasFallback = false,
                reasonFa = if (voskInstalled) {
                    "حالت دستی آفلاین: Vosk (پردازش کاملاً محلی روی دستگاه)."
                } else {
                    "مدل آفلاین فارسی Vosk هنوز نصب نشده است."
                },
                privacyStatus = SpeechPrivacyStatus.LOCAL_ONLY,
                persianSupportStatus = if (voskInstalled) {
                    PersianSupportStatus.SUPPORTED_ON_DEVICE
                } else {
                    PersianSupportStatus.PENDING_DOWNLOAD
                },
                offlineSupportStatus = if (voskInstalled) {
                    OfflineSupportStatus.VERIFIED_ON_DEVICE
                } else {
                    OfflineSupportStatus.UNKNOWN
                }
            )
            SpeechSelectionMode.MANUAL_ONLINE -> {
                if (!prefs.onlineAudioConsentGranted && prefs.autoFallbackToOffline && voskInstalled) {
                    ResolvedEnginePlan(
                        engineType = SpeechEngineType.VOSK_OFFLINE,
                        wasFallback = true,
                        reasonFa = "ارسال صوت به Ditfa نیازمند رضایت صریح است؛ روی Vosk آفلاین ماند.",
                        privacyStatus = SpeechPrivacyStatus.LOCAL_ONLY
                    )
                } else if (prefs.autoFallbackToOffline && !networkConnected && voskInstalled) {
                    ResolvedEnginePlan(
                        engineType = SpeechEngineType.VOSK_OFFLINE,
                        wasFallback = true,
                        reasonFa = "اینترنت قطع است؛ به‌طور خودکار به موتور آفلاین Vosk منتقل شد.",
                        privacyStatus = SpeechPrivacyStatus.LOCAL_ONLY
                    )
                } else {
                    ResolvedEnginePlan(
                        engineType = SpeechEngineType.DITFA_ONLINE,
                        wasFallback = false,
                        reasonFa = if (prefs.onlineAudioConsentGranted) {
                            "حالت دستی آنلاین: ارسال صوت به Ditfa با رضایت صریح پزشک."
                        } else {
                            "ارسال صوت به Ditfa بدون رضایت صریح پزشک مجاز نیست."
                        },
                        privacyStatus = if (prefs.onlineAudioConsentGranted) {
                            SpeechPrivacyStatus.EXTERNAL_CONSENT_GRANTED
                        } else {
                            SpeechPrivacyStatus.EXTERNAL_CONSENT_REQUIRED
                        },
                        offlineSupportStatus = OfflineSupportStatus.ONLINE_ONLY
                    )
                }
            }
            SpeechSelectionMode.AUTO -> {
                // Priority 1: Android SpeechRecognizer (only if available, Persian-capable, and privacy-safe)
                if (prefs.preferAndroidSpeechPrimary && androidDiag?.availability == SpeechAvailability.READY) {
                    return ResolvedEnginePlan(
                        engineType = SpeechEngineType.ANDROID_SPEECH,
                        wasFallback = false,
                        reasonFa = androidDiag.detailMessageFa,
                        privacyStatus = androidDiag.privacyStatus,
                        persianSupportStatus = androidDiag.persianSupportStatus,
                        offlineSupportStatus = androidDiag.offlineSupportStatus,
                        providerLabel = androidDiag.serviceProviderLabel ?: androidDiag.serviceProviderPackage
                    )
                }

                // Priority 2: Vosk Offline (local, privacy-first fallback)
                val primaryReason = when {
                    !prefs.preferAndroidSpeechPrimary -> "اولویت موتور داخلی غیرفعال است"
                    androidDiag == null -> "موتور داخلی اندروید موجود نیست"
                    androidDiag.availability == SpeechAvailability.SERVICE_UNAVAILABLE ->
                        "سرویس تشخیص گفتار گوشی در دسترس نیست"
                    androidDiag.availability == SpeechAvailability.LANGUAGE_NOT_SUPPORTED ->
                        "زبان فارسی روی سرویس گوشی پشتیبانی نمی‌شود"
                    androidDiag.availability == SpeechAvailability.PRIVACY_REVIEW_REQUIRED ->
                        "سیاست آفلاین/حریم خصوصی سرویس گوشی نامشخص است یا رضایت آنلاین داده نشده"
                    else -> "موتور داخلی در دسترس نیست"
                }

                if (voskInstalled && (prefs.fallbackToVoskOnPrimaryFailure || !prefs.preferAndroidSpeechPrimary)) {
                    return ResolvedEnginePlan(
                        engineType = SpeechEngineType.VOSK_OFFLINE,
                        wasFallback = prefs.preferAndroidSpeechPrimary,
                        reasonFa = "حالت خودکار ($primaryReason) — فعال روی Vosk آفلاین.",
                        privacyStatus = SpeechPrivacyStatus.LOCAL_ONLY,
                        persianSupportStatus = PersianSupportStatus.SUPPORTED_ON_DEVICE,
                        offlineSupportStatus = OfflineSupportStatus.VERIFIED_ON_DEVICE
                    )
                }

                // Priority 3: Ditfa Online (STRICTLY requires explicit consent AND opt-in toggle)
                if (ditfaAutoAllowed) {
                    return ResolvedEnginePlan(
                        engineType = SpeechEngineType.DITFA_ONLINE,
                        wasFallback = true,
                        reasonFa = "حالت خودکار ($primaryReason و Vosk در دسترس نیست) — انتقال به Ditfa با رضایت صریح پزشک.",
                        privacyStatus = SpeechPrivacyStatus.EXTERNAL_CONSENT_GRANTED,
                        persianSupportStatus = PersianSupportStatus.SUPPORTED,
                        offlineSupportStatus = OfflineSupportStatus.ONLINE_ONLY
                    )
                }

                // Safe non-transmitting default when nothing is ready
                val hint = when {
                    !voskInstalled && !prefs.onlineAudioConsentGranted ->
                        "$primaryReason. برای تشخیص گفتار آفلاین، مدل فارسی Vosk را نصب کنید (Ditfa بدون رضایت فعال نمی‌شود)."
                    !voskInstalled && prefs.onlineAudioConsentGranted && !prefs.allowDitfaOnlineFallback ->
                        "$primaryReason. برای استفاده خودکار از Ditfa، گزینه «اجازه استفاده از Ditfa آنلاین» را در تنظیمات فعال کنید."
                    else ->
                        "$primaryReason. لطفاً مدل فارسی Vosk را نصب کنید یا کلید و رضایت Ditfa را فعال نمایید."
                }
                ResolvedEnginePlan(
                    engineType = SpeechEngineType.VOSK_OFFLINE,
                    wasFallback = prefs.preferAndroidSpeechPrimary,
                    reasonFa = hint,
                    privacyStatus = SpeechPrivacyStatus.LOCAL_ONLY,
                    persianSupportStatus = PersianSupportStatus.PENDING_DOWNLOAD,
                    offlineSupportStatus = OfflineSupportStatus.UNKNOWN
                )
            }
        }
    }

    /**
     * Determines the next permitted fallback engine after a runtime failure.
     * Enforces:
     * - Never auto-switches to Ditfa without explicit `onlineAudioConsentGranted` AND `allowDitfaOnlineFallback`.
     */
    suspend fun resolveFallbackEngineAfterFailure(
        failedEngine: SpeechEngineType,
        error: SpeechEngineError
    ): ResolvedEnginePlan? {
        if (!error.recoverable) return null
        val prefs = preferencesRepository.preferences.first()
        val networkConnected = networkMonitor.currentStatus().isConnected
        val voskInstalled = voskModelManager.isModelInstalled()
        val ditfaAutoAllowed = prefs.allowDitfaOnlineFallback &&
            prefs.onlineAudioConsentGranted &&
            prefs.hasDitfaTokenSaved &&
            networkConnected &&
            prefs.ditfaMonthlyQuotaUsed < prefs.ditfaMonthlyQuotaLimit

        return when (failedEngine) {
            SpeechEngineType.ANDROID_SPEECH -> {
                when {
                    prefs.fallbackToVoskOnPrimaryFailure && voskInstalled -> ResolvedEnginePlan(
                        engineType = SpeechEngineType.VOSK_OFFLINE,
                        wasFallback = true,
                        reasonFa = "خطا در موتور داخلی (${error.messageFa}) — انتقال خودکار به Vosk آفلاین.",
                        privacyStatus = SpeechPrivacyStatus.LOCAL_ONLY,
                        persianSupportStatus = PersianSupportStatus.SUPPORTED_ON_DEVICE,
                        offlineSupportStatus = OfflineSupportStatus.VERIFIED_ON_DEVICE
                    )
                    ditfaAutoAllowed -> ResolvedEnginePlan(
                        engineType = SpeechEngineType.DITFA_ONLINE,
                        wasFallback = true,
                        reasonFa = "موتور داخلی و Vosk در دسترس نیستند — انتقال به Ditfa با رضایت صریح پزشک.",
                        privacyStatus = SpeechPrivacyStatus.EXTERNAL_CONSENT_GRANTED,
                        persianSupportStatus = PersianSupportStatus.SUPPORTED,
                        offlineSupportStatus = OfflineSupportStatus.ONLINE_ONLY
                    )
                    else -> null
                }
            }
            SpeechEngineType.VOSK_OFFLINE -> {
                if (ditfaAutoAllowed) {
                    ResolvedEnginePlan(
                        engineType = SpeechEngineType.DITFA_ONLINE,
                        wasFallback = true,
                        reasonFa = "خطا در Vosk (${error.messageFa}) — انتقال به Ditfa با رضایت صریح پزشک.",
                        privacyStatus = SpeechPrivacyStatus.EXTERNAL_CONSENT_GRANTED,
                        persianSupportStatus = PersianSupportStatus.SUPPORTED,
                        offlineSupportStatus = OfflineSupportStatus.ONLINE_ONLY
                    )
                } else {
                    null
                }
            }
            SpeechEngineType.DITFA_ONLINE -> {
                if (prefs.autoFallbackToOffline && voskInstalled) {
                    ResolvedEnginePlan(
                        engineType = SpeechEngineType.VOSK_OFFLINE,
                        wasFallback = true,
                        reasonFa = "خطا در Ditfa (${error.messageFa}) — بازیابی با Vosk آفلاین.",
                        privacyStatus = SpeechPrivacyStatus.LOCAL_ONLY,
                        persianSupportStatus = PersianSupportStatus.SUPPORTED_ON_DEVICE,
                        offlineSupportStatus = OfflineSupportStatus.VERIFIED_ON_DEVICE
                    )
                } else {
                    null
                }
            }
        }
    }

    suspend fun activeEngine(): SpeechRecognitionEngine =
        engineFor(resolveActiveEnginePlan().engineType)

    suspend fun inspectAllEngines(): List<EngineDiagnostic> = buildList {
        androidSpeechEngine?.let { add(it.inspectAvailability()) }
        add(voskEngine.inspectAvailability())
        add(ditfaEngine.inspectAvailability())
    }

    suspend fun inspectActiveEngine(): EngineDiagnostic =
        activeEngine().inspectAvailability()

    fun parseVoiceCommand(rawText: String): VoiceCommand {
        val normalized = rawText
            .replace('ي', 'ی')
            .replace('ك', 'ک')
            .trim()

        return when {
            normalized.contains("داشبورد") || normalized.contains("صفحه اصلی") ->
                VoiceCommand.OpenDashboard
            normalized.contains("لیست بیمار") || normalized.contains("بیماران") ->
                VoiceCommand.OpenPatients
            normalized.contains("نوبت") ->
                VoiceCommand.OpenAppointments
            normalized.contains("نسخه جدید") || normalized.contains("ثبت نسخه") ->
                VoiceCommand.NewPrescription
            normalized.contains("ذخیره") || normalized.contains("ثبت یادداشت") ->
                VoiceCommand.SaveDictation
            normalized.contains("لغو") || normalized.contains("انصراف") ->
                VoiceCommand.CancelSession
            normalized.startsWith("جستجوی بیمار ") ->
                VoiceCommand.SearchPatient(normalized.removePrefix("جستجوی بیمار ").trim())
            normalized.startsWith("پیدا کن ") ->
                VoiceCommand.SearchPatient(normalized.removePrefix("پیدا کن ").trim())
            else ->
                VoiceCommand.Unknown(normalized)
        }
    }

    suspend fun dispatchRecognizedText(rawText: String, mode: SpeechInputMode): VoiceCommand? {
        if (mode == SpeechInputMode.FREE_DICTATION) {
            smartAssistantHook?.onDictationCompleted(rawText)
            return null
        }
        val command = parseVoiceCommand(rawText)
        smartAssistantHook?.onCommandRecognized(command)
        return command
    }

    companion object {
        /**
         * Appends recognized speech from any engine into a single draft note without
         * losing existing text or duplicating identical/overlapping trailing segments.
         */
        fun appendTranscriptSegment(existingText: String, newSegment: String): String {
            val base = existingText.trim()
            val cleanNew = newSegment.trim()
            if (cleanNew.isEmpty()) return base
            if (base.isEmpty()) return cleanNew

            val normBase = normalizeForComparison(base)
            val normNew = normalizeForComparison(cleanNew)

            // Exact tail duplicate (e.g., partial promoted to final or repeated callback)
            if (normBase == normNew || normBase.endsWith(normNew)) {
                return base
            }

            // New segment contains the full previous line/base text (common on SpeechRecognizer finals)
            if (normNew.startsWith(normBase)) {
                return cleanNew
            }

            // Detect word-level suffix/prefix overlap across engine handoff
            val baseWords = base.split(Regex("\\s+")).filter { it.isNotBlank() }
            val newWords = cleanNew.split(Regex("\\s+")).filter { it.isNotBlank() }
            val maxOverlap = minOf(baseWords.size, newWords.size)
            var overlapCount = 0
            for (k in maxOverlap downTo 1) {
                val baseTail = baseWords.subList(baseWords.size - k, baseWords.size)
                    .map(::normalizeForComparison)
                val newHead = newWords.subList(0, k).map(::normalizeForComparison)
                if (baseTail == newHead) {
                    overlapCount = k
                    break
                }
            }
            if (overlapCount > 0) {
                val remaining = newWords.subList(overlapCount, newWords.size)
                return if (remaining.isEmpty()) {
                    base
                } else {
                    "$base ${remaining.joinToString(" ")}"
                }
            }

            return "$base\n$cleanNew"
        }

        private fun normalizeForComparison(text: String): String =
            text
                .replace('ي', 'ی')
                .replace('ك', 'ک')
                .replace(Regex("[\\u200C\\s]+"), " ")
                .trim()
    }
}
