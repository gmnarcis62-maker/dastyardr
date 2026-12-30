package com.example.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.backup.LastBackupMetadata
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.preferences.AppPreferencesRepository
import com.example.core.preferences.ThemeMode
import com.example.core.security.SecretVault
import com.example.speech.EngineDiagnostic
import com.example.speech.SpeechEngineManager
import com.example.speech.SpeechEngineType
import com.example.speech.vosk.VoskModelInstallState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SettingsUiState(
    val doctorName: String = "",
    val clinicName: String = "",
    val medicalCouncilCode: String = "",
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val selectedEngine: SpeechEngineType = SpeechEngineType.ANDROID_SPEECH,
    val preferAndroidSpeechPrimary: Boolean = true,
    val fallbackToVoskOnPrimaryFailure: Boolean = true,
    val allowDitfaOnlineFallback: Boolean = false,
    val autoFallbackToOffline: Boolean = true,
    val onlineAudioConsentGranted: Boolean = false,
    val hasDitfaTokenSaved: Boolean = false,
    val ditfaQuotaUsed: Int = 0,
    val ditfaQuotaLimit: Int = 500,
    val ditfaWalletBalance: String? = null,
    val networkStatus: NetworkStatus = NetworkStatus(),
    val voskInstallState: VoskModelInstallState = VoskModelInstallState.NotInstalled,
    val diagnostics: List<EngineDiagnostic> = emptyList(),
    val keystoreAvailable: Boolean = false,
    val lastBackup: LastBackupMetadata = LastBackupMetadata(),
    val statusFeedback: String? = null
) {
    val androidSpeechDiagnostic: EngineDiagnostic?
        get() = diagnostics.firstOrNull { it.engineType == SpeechEngineType.ANDROID_SPEECH }
}

class SettingsViewModel(
    private val preferencesRepository: AppPreferencesRepository,
    private val speechEngineManager: SpeechEngineManager,
    private val networkMonitor: NetworkMonitor,
    private val secretVault: SecretVault
) : ViewModel() {

    private val _diagnostics = MutableStateFlow<List<EngineDiagnostic>>(emptyList())
    private val _feedback = MutableStateFlow<String?>(null)

    val uiState: StateFlow<SettingsUiState> = combine(
        preferencesRepository.preferences,
        networkMonitor.status,
        speechEngineManager.voskModelManager.installState,
        _diagnostics,
        _feedback
    ) { prefs, network, voskState, diags, feedback ->
        SettingsUiState(
            doctorName = prefs.doctorName,
            clinicName = prefs.clinicName,
            medicalCouncilCode = prefs.medicalCouncilCode,
            themeMode = prefs.themeMode,
            selectedEngine = prefs.selectedSpeechEngine,
            preferAndroidSpeechPrimary = prefs.preferAndroidSpeechPrimary,
            fallbackToVoskOnPrimaryFailure = prefs.fallbackToVoskOnPrimaryFailure,
            allowDitfaOnlineFallback = prefs.allowDitfaOnlineFallback,
            autoFallbackToOffline = prefs.autoFallbackToOffline,
            onlineAudioConsentGranted = prefs.onlineAudioConsentGranted,
            hasDitfaTokenSaved = prefs.hasDitfaTokenSaved,
            ditfaQuotaUsed = prefs.ditfaMonthlyQuotaUsed,
            ditfaQuotaLimit = prefs.ditfaMonthlyQuotaLimit,
            ditfaWalletBalance = prefs.ditfaLastWalletBalance,
            networkStatus = network,
            voskInstallState = voskState,
            diagnostics = diags,
            keystoreAvailable = secretVault.isHardwareBackedAvailable(),
            lastBackup = prefs.lastBackup,
            statusFeedback = feedback
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = SettingsUiState(keystoreAvailable = secretVault.isHardwareBackedAvailable())
    )

    init {
        refreshDiagnostics()
    }

    fun refreshDiagnostics() {
        viewModelScope.launch {
            _diagnostics.value = speechEngineManager.inspectAllEngines()
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            preferencesRepository.setThemeMode(mode)
        }
    }

    fun selectSpeechEngine(engine: SpeechEngineType) {
        viewModelScope.launch {
            preferencesRepository.setSelectedSpeechEngine(engine)
            refreshDiagnostics()
            _feedback.value = "موتور پیش‌فرض روی «${engine.titleFa}» تنظیم شد."
        }
    }

    fun setPreferAndroidSpeechPrimary(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setPreferAndroidSpeechPrimary(enabled)
            refreshDiagnostics()
            _feedback.value = if (enabled) {
                "Android SpeechRecognizer به‌عنوان اولویت اول تنظیم شد."
            } else {
                "اولویت موتور داخلی غیرفعال شد؛ Vosk اولویت اول است."
            }
        }
    }

    fun setFallbackToVoskOnPrimaryFailure(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setFallbackToVoskOnPrimaryFailure(enabled)
            refreshDiagnostics()
        }
    }

    fun setAllowDitfaOnlineFallback(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setAllowDitfaOnlineFallback(enabled)
            refreshDiagnostics()
            _feedback.value = if (enabled) {
                "استفاده از Ditfa آنلاین در صورت نیاز مجاز شد (همچنان نیازمند رضایت صریح ارسال صوت است)."
            } else {
                "استفاده خودکار از Ditfa آنلاین غیرفعال شد."
            }
        }
    }

    fun setAutoFallbackToOffline(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setAutoFallbackToOffline(enabled)
        }
    }

    fun setOnlineAudioConsent(granted: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setOnlineAudioConsent(granted)
            refreshDiagnostics()
            _feedback.value = if (granted) {
                "رضایت ارسال صوت به موتور آنلاین ثبت شد. بدون رضایت بیمار استفاده نکنید."
            } else {
                "ارسال صوت به سرویس آنلاین کاملاً غیرفعال شد."
            }
        }
    }

    fun saveDitfaToken(rawToken: String) {
        viewModelScope.launch {
            runCatching {
                preferencesRepository.saveDitfaToken(rawToken)
            }.onSuccess {
                refreshDiagnostics()
                _feedback.value = if (rawToken.isBlank()) {
                    "توکن Ditfa پاک شد."
                } else {
                    "توکن به‌صورت رمزنگاری‌شده در Android Keystore ذخیره شد."
                }
            }.onFailure { err ->
                _feedback.value = "خطا در رمزنگاری توکن: ${err.localizedMessage ?: "نامشخص"}"
            }
        }
    }

    fun clearDitfaToken() {
        viewModelScope.launch {
            preferencesRepository.clearDitfaToken()
            refreshDiagnostics()
            _feedback.value = "توکن ذخیره شده با موفقیت حذف شد."
        }
    }

    fun requestVoskDownload() {
        viewModelScope.launch {
            val result = speechEngineManager.voskModelManager.downloadAndInstallModel()
            refreshDiagnostics()
            _feedback.value = if (result.isSuccess) {
                "مدل فارسی Vosk دانلود، بررسی و نصب شد."
            } else {
                result.exceptionOrNull()?.message ?: "خطا در دانلود مدل Vosk."
            }
        }
    }

    fun cancelVoskDownload() {
        speechEngineManager.voskModelManager.cancelDownload()
        _feedback.value = "دانلود مدل لغو شد."
    }

    fun importVoskZip(uri: android.net.Uri) {
        viewModelScope.launch {
            val result = speechEngineManager.voskModelManager.importModelFromZipUri(uri)
            refreshDiagnostics()
            _feedback.value = if (result.isSuccess) {
                "مدل آفلاین فارسی از فایل ZIP محلی نصب شد."
            } else {
                result.exceptionOrNull()?.message ?: "خطا در نصب فایل ZIP."
            }
        }
    }

    fun removeVoskModel() {
        val removed = speechEngineManager.voskModelManager.removeInstalledModel()
        refreshDiagnostics()
        _feedback.value = if (removed) "مدل آفلاین Vosk حذف شد." else "خطا در حذف مدل."
    }

    fun refreshDitfaCredits() {
        viewModelScope.launch {
            val result = speechEngineManager.ditfaEngine.fetchCredits()
            refreshDiagnostics()
            _feedback.value = if (result.isSuccess) {
                "اعتبار Ditfa به‌روزرسانی شد: ${result.getOrNull()}"
            } else {
                result.exceptionOrNull()?.message ?: "خطا در استعلام اعتبار Ditfa."
            }
        }
    }

    fun saveDoctorProfile(name: String, clinic: String, councilCode: String) {
        viewModelScope.launch {
            preferencesRepository.updateDoctorProfile(name, clinic, councilCode)
            _feedback.value = "اطلاعات پزشک به‌صورت محلی ذخیره شد."
        }
    }

    fun clearFeedback() {
        _feedback.value = null
    }

    class Factory(
        private val preferencesRepository: AppPreferencesRepository,
        private val speechEngineManager: SpeechEngineManager,
        private val networkMonitor: NetworkMonitor,
        private val secretVault: SecretVault
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            SettingsViewModel(
                preferencesRepository,
                speechEngineManager,
                networkMonitor,
                secretVault
            ) as T
    }
}
