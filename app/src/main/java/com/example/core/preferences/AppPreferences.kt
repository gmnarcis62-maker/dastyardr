package com.example.core.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.backup.BackupSettingsPayload
import com.example.core.backup.LastBackupMetadata
import com.example.core.security.SecretVault
import com.example.speech.SpeechEngineType
import com.example.speech.SpeechSelectionMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.doctorAssistantDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "doctor_assistant_local_prefs"
)

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK
}

data class UserPreferences(
    val isOnboardingCompleted: Boolean = false,
    val doctorName: String = "",
    val clinicName: String = "",
    val medicalCouncilCode: String = "",
    val themeMode: ThemeMode = ThemeMode.LIGHT, // ← پیش‌فرض روشن (قبلاً SYSTEM بود)
    val selectedSpeechEngine: SpeechEngineType = SpeechEngineType.ANDROID_SPEECH,
    val speechSelectionMode: SpeechSelectionMode = SpeechSelectionMode.AUTO,
    val preferAndroidSpeechPrimary: Boolean = true,
    val fallbackToVoskOnPrimaryFailure: Boolean = true,
    val allowDitfaOnlineFallback: Boolean = false,
    val autoFallbackToOffline: Boolean = true,
    val onlineAudioConsentGranted: Boolean = false,
    val hasDitfaTokenSaved: Boolean = false,
    val ditfaMonthlyQuotaLimit: Int = 500,
    val ditfaMonthlyQuotaUsed: Int = 0,
    val ditfaLastWalletBalance: String? = null,
    val ditfaLastChargeMode: String? = null,
    val ditfaLastAudioSeconds: String? = null,
    val lastBackup: LastBackupMetadata = LastBackupMetadata()
)

class AppPreferencesRepository(
    private val context: Context,
    private val secretVault: SecretVault
) {
    val preferences: Flow<UserPreferences> = context.doctorAssistantDataStore.data.map { prefs ->
        UserPreferences(
            isOnboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false,
            doctorName = prefs[Keys.DOCTOR_NAME].orEmpty(),
            clinicName = prefs[Keys.CLINIC_NAME].orEmpty(),
            medicalCouncilCode = prefs[Keys.MEDICAL_COUNCIL_CODE].orEmpty(),
            themeMode = prefs[Keys.THEME_MODE]
                ?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() }
                ?: ThemeMode.LIGHT, // ← پیش‌فرض روشن (قبلاً SYSTEM بود)
            selectedSpeechEngine = prefs[Keys.SELECTED_SPEECH_ENGINE]
                ?.let { runCatching { SpeechEngineType.valueOf(it) }.getOrNull() }
                ?: SpeechEngineType.ANDROID_SPEECH,
            speechSelectionMode = prefs[Keys.SPEECH_SELECTION_MODE]
                ?.let { runCatching { SpeechSelectionMode.valueOf(it) }.getOrNull() }
                ?: SpeechSelectionMode.AUTO,
            preferAndroidSpeechPrimary = prefs[Keys.PREFER_ANDROID_SPEECH_PRIMARY] ?: true,
            fallbackToVoskOnPrimaryFailure = prefs[Keys.FALLBACK_VOSK_ON_PRIMARY_FAILURE] ?: true,
            allowDitfaOnlineFallback = prefs[Keys.ALLOW_DITFA_ONLINE_FALLBACK] ?: false,
            autoFallbackToOffline = prefs[Keys.AUTO_FALLBACK_OFFLINE] ?: true,
            onlineAudioConsentGranted = prefs[Keys.ONLINE_AUDIO_CONSENT] ?: false,
            hasDitfaTokenSaved = !prefs[Keys.ENCRYPTED_DITFA_TOKEN].isNullOrBlank(),
            ditfaMonthlyQuotaLimit = prefs[Keys.DITFA_QUOTA_LIMIT] ?: 500,
            ditfaMonthlyQuotaUsed = prefs[Keys.DITFA_QUOTA_USED] ?: 0,
            ditfaLastWalletBalance = prefs[Keys.DITFA_LAST_WALLET_BALANCE],
            ditfaLastChargeMode = prefs[Keys.DITFA_LAST_CHARGE_MODE],
            ditfaLastAudioSeconds = prefs[Keys.DITFA_LAST_AUDIO_SECONDS],
            lastBackup = LastBackupMetadata(
                createdAtEpochMs = prefs[Keys.LAST_BACKUP_EPOCH_MS]?.toLongOrNull() ?: 0L,
                createdDateJalali = prefs[Keys.LAST_BACKUP_DATE_JALALI].orEmpty(),
                sizeBytes = prefs[Keys.LAST_BACKUP_SIZE_BYTES]?.toLongOrNull() ?: 0L,
                fileName = prefs[Keys.LAST_BACKUP_FILE_NAME].orEmpty()
            )
        )
    }

    suspend fun completeOnboarding(
        doctorName: String,
        clinicName: String,
        medicalCouncilCode: String,
        preferredEngine: SpeechEngineType,
        themeMode: ThemeMode
    ) {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.DOCTOR_NAME] = doctorName.trim()
            prefs[Keys.CLINIC_NAME] = clinicName.trim()
            prefs[Keys.MEDICAL_COUNCIL_CODE] = medicalCouncilCode.trim()
            prefs[Keys.SELECTED_SPEECH_ENGINE] = preferredEngine.name
            prefs[Keys.SPEECH_SELECTION_MODE] = when (preferredEngine) {
                SpeechEngineType.ANDROID_SPEECH -> SpeechSelectionMode.AUTO.name
                SpeechEngineType.VOSK_OFFLINE -> SpeechSelectionMode.MANUAL_OFFLINE.name
                SpeechEngineType.DITFA_ONLINE -> SpeechSelectionMode.AUTO.name
            }
            prefs[Keys.THEME_MODE] = themeMode.name
            prefs[Keys.ONBOARDING_COMPLETED] = true
        }
    }

    suspend fun updateDoctorProfile(
        doctorName: String,
        clinicName: String,
        medicalCouncilCode: String
    ) {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.DOCTOR_NAME] = doctorName.trim()
            prefs[Keys.CLINIC_NAME] = clinicName.trim()
            prefs[Keys.MEDICAL_COUNCIL_CODE] = medicalCouncilCode.trim()
        }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = mode.name
        }
    }

    suspend fun setSelectedSpeechEngine(engine: SpeechEngineType) {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.SELECTED_SPEECH_ENGINE] = engine.name
            prefs[Keys.SPEECH_SELECTION_MODE] = when (engine) {
                SpeechEngineType.ANDROID_SPEECH -> SpeechSelectionMode.MANUAL_ANDROID.name
                SpeechEngineType.VOSK_OFFLINE -> SpeechSelectionMode.MANUAL_OFFLINE.name
                SpeechEngineType.DITFA_ONLINE -> SpeechSelectionMode.MANUAL_ONLINE.name
            }
        }
    }

    suspend fun setSpeechSelectionMode(mode: SpeechSelectionMode) {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.SPEECH_SELECTION_MODE] = mode.name
            when (mode) {
                SpeechSelectionMode.MANUAL_ANDROID ->
                    prefs[Keys.SELECTED_SPEECH_ENGINE] = SpeechEngineType.ANDROID_SPEECH.name
                SpeechSelectionMode.MANUAL_OFFLINE ->
                    prefs[Keys.SELECTED_SPEECH_ENGINE] = SpeechEngineType.VOSK_OFFLINE.name
                SpeechSelectionMode.MANUAL_ONLINE ->
                    prefs[Keys.SELECTED_SPEECH_ENGINE] = SpeechEngineType.DITFA_ONLINE.name
                SpeechSelectionMode.AUTO -> Unit
            }
        }
    }

    suspend fun setPreferAndroidSpeechPrimary(enabled: Boolean) {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.PREFER_ANDROID_SPEECH_PRIMARY] = enabled
        }
    }

    suspend fun setFallbackToVoskOnPrimaryFailure(enabled: Boolean) {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.FALLBACK_VOSK_ON_PRIMARY_FAILURE] = enabled
        }
    }

    suspend fun setAllowDitfaOnlineFallback(enabled: Boolean) {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.ALLOW_DITFA_ONLINE_FALLBACK] = enabled
        }
    }

    suspend fun setAutoFallbackToOffline(enabled: Boolean) {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.AUTO_FALLBACK_OFFLINE] = enabled
        }
    }

    suspend fun setOnlineAudioConsent(granted: Boolean) {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.ONLINE_AUDIO_CONSENT] = granted
        }
    }

    /**
     * Encrypts and stores an optional user-supplied Ditfa API token via Android Keystore.
     * No token is ever hardcoded in code or APK.
     */
    suspend fun saveDitfaToken(rawToken: String) {
        val trimmed = rawToken.trim()
        if (trimmed.isEmpty()) {
            clearDitfaToken()
            return
        }
        val encrypted = secretVault.encrypt(trimmed)
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.ENCRYPTED_DITFA_TOKEN] = encrypted
        }
    }

    suspend fun getDecryptedDitfaToken(): String? {
        val encrypted = context.doctorAssistantDataStore.data.first()[Keys.ENCRYPTED_DITFA_TOKEN]
            ?: return null
        return secretVault.decrypt(encrypted)
    }

    suspend fun clearDitfaToken() {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs.remove(Keys.ENCRYPTED_DITFA_TOKEN)
            prefs.remove(Keys.DITFA_LAST_WALLET_BALANCE)
        }
    }

    suspend fun incrementDitfaQuotaUsed(
        chargeMode: String? = null,
        audioSeconds: String? = null
    ) {
        context.doctorAssistantDataStore.edit { prefs ->
            val current = prefs[Keys.DITFA_QUOTA_USED] ?: 0
            prefs[Keys.DITFA_QUOTA_USED] = current + 1
            if (!chargeMode.isNullOrBlank()) prefs[Keys.DITFA_LAST_CHARGE_MODE] = chargeMode
            if (!audioSeconds.isNullOrBlank()) prefs[Keys.DITFA_LAST_AUDIO_SECONDS] = audioSeconds
        }
    }

    suspend fun updateDitfaWalletBalance(displayValue: String?) {
        context.doctorAssistantDataStore.edit { prefs ->
            if (displayValue.isNullOrBlank()) {
                prefs.remove(Keys.DITFA_LAST_WALLET_BALANCE)
            } else {
                prefs[Keys.DITFA_LAST_WALLET_BALANCE] = displayValue
            }
        }
    }

    suspend fun exportPortableSettings(): BackupSettingsPayload {
        val current = preferences.first()
        return BackupSettingsPayload(
            doctorName = current.doctorName,
            clinicName = current.clinicName,
            medicalCouncilCode = current.medicalCouncilCode,
            themeMode = current.themeMode.name,
            selectedSpeechEngine = current.selectedSpeechEngine.name,
            speechSelectionMode = current.speechSelectionMode.name,
            autoFallbackToOffline = current.autoFallbackToOffline,
            onlineAudioConsentGranted = current.onlineAudioConsentGranted,
            ditfaMonthlyQuotaLimit = current.ditfaMonthlyQuotaLimit,
            ditfaMonthlyQuotaUsed = current.ditfaMonthlyQuotaUsed
        )
    }

    /**
     * Restores portable user/clinic settings from an authenticated backup.
     * Device-bound secrets (like optional Ditfa API token) are intentionally NEVER imported.
     */
    suspend fun importPortableSettings(payload: BackupSettingsPayload) {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.ONBOARDING_COMPLETED] = true
            prefs[Keys.DOCTOR_NAME] = payload.doctorName.trim()
            prefs[Keys.CLINIC_NAME] = payload.clinicName.trim()
            prefs[Keys.MEDICAL_COUNCIL_CODE] = payload.medicalCouncilCode.trim()
            val safeTheme = runCatching { ThemeMode.valueOf(payload.themeMode) }
                .getOrDefault(ThemeMode.LIGHT) // ← پیش‌فرض روشن (قبلاً SYSTEM بود)
            prefs[Keys.THEME_MODE] = safeTheme.name
            val safeEngine = runCatching { SpeechEngineType.valueOf(payload.selectedSpeechEngine) }
                .getOrDefault(SpeechEngineType.VOSK_OFFLINE)
            prefs[Keys.SELECTED_SPEECH_ENGINE] = safeEngine.name
            val safeMode = runCatching { SpeechSelectionMode.valueOf(payload.speechSelectionMode) }
                .getOrDefault(SpeechSelectionMode.AUTO)
            prefs[Keys.SPEECH_SELECTION_MODE] = safeMode.name
            prefs[Keys.AUTO_FALLBACK_OFFLINE] = payload.autoFallbackToOffline
            prefs[Keys.ONLINE_AUDIO_CONSENT] = payload.onlineAudioConsentGranted
            prefs[Keys.DITFA_QUOTA_LIMIT] = payload.ditfaMonthlyQuotaLimit.coerceAtLeast(1)
            prefs[Keys.DITFA_QUOTA_USED] = payload.ditfaMonthlyQuotaUsed.coerceAtLeast(0)
        }
    }

    suspend fun recordLastBackup(metadata: LastBackupMetadata) {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.LAST_BACKUP_EPOCH_MS] = metadata.createdAtEpochMs.toString()
            prefs[Keys.LAST_BACKUP_DATE_JALALI] = metadata.createdDateJalali
            prefs[Keys.LAST_BACKUP_SIZE_BYTES] = metadata.sizeBytes.toString()
            prefs[Keys.LAST_BACKUP_FILE_NAME] = metadata.fileName
        }
    }

    suspend fun resetOnboardingForDebug() {
        context.doctorAssistantDataStore.edit { prefs ->
            prefs[Keys.ONBOARDING_COMPLETED] = false
        }
    }

    private object Keys {
        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val DOCTOR_NAME = stringPreferencesKey("doctor_name")
        val CLINIC_NAME = stringPreferencesKey("clinic_name")
        val MEDICAL_COUNCIL_CODE = stringPreferencesKey("medical_council_code")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val SELECTED_SPEECH_ENGINE = stringPreferencesKey("selected_speech_engine")
        val SPEECH_SELECTION_MODE = stringPreferencesKey("speech_selection_mode")
        val PREFER_ANDROID_SPEECH_PRIMARY = booleanPreferencesKey("prefer_android_speech_primary")
        val FALLBACK_VOSK_ON_PRIMARY_FAILURE = booleanPreferencesKey("fallback_vosk_on_primary_failure")
        val ALLOW_DITFA_ONLINE_FALLBACK = booleanPreferencesKey("allow_ditfa_online_fallback")
        val AUTO_FALLBACK_OFFLINE = booleanPreferencesKey("auto_fallback_offline")
        val ONLINE_AUDIO_CONSENT = booleanPreferencesKey("online_audio_consent")
        val ENCRYPTED_DITFA_TOKEN = stringPreferencesKey("encrypted_ditfa_token")
        val DITFA_QUOTA_LIMIT = intPreferencesKey("ditfa_quota_limit")
        val DITFA_QUOTA_USED = intPreferencesKey("ditfa_quota_used")
        val DITFA_LAST_WALLET_BALANCE = stringPreferencesKey("ditfa_last_wallet_balance")
        val DITFA_LAST_CHARGE_MODE = stringPreferencesKey("ditfa_last_charge_mode")
        val DITFA_LAST_AUDIO_SECONDS = stringPreferencesKey("ditfa_last_audio_seconds")
        val LAST_BACKUP_EPOCH_MS = stringPreferencesKey("last_backup_epoch_ms")
        val LAST_BACKUP_DATE_JALALI = stringPreferencesKey("last_backup_date_jalali")
        val LAST_BACKUP_SIZE_BYTES = stringPreferencesKey("last_backup_size_bytes")
        val LAST_BACKUP_FILE_NAME = stringPreferencesKey("last_backup_file_name")
    }
}