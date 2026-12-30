package com.example.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.preferences.AppPreferencesRepository
import com.example.core.preferences.ThemeMode
import com.example.speech.SpeechEngineType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class OnboardingUiState(
    val doctorName: String = "",
    val clinicName: String = "",
    val medicalCouncilCode: String = "",
    val selectedEngine: SpeechEngineType = SpeechEngineType.VOSK_OFFLINE,
    val selectedTheme: ThemeMode = ThemeMode.SYSTEM,
    val privacyAccepted: Boolean = false,
    val isSaving: Boolean = false,
    val errorMessage: String? = null
)

class OnboardingViewModel(
    private val preferencesRepository: AppPreferencesRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(OnboardingUiState())
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    fun onDoctorNameChanged(value: String) =
        _uiState.update { it.copy(doctorName = value, errorMessage = null) }

    fun onClinicNameChanged(value: String) =
        _uiState.update { it.copy(clinicName = value) }

    fun onMedicalCouncilCodeChanged(value: String) =
        _uiState.update { it.copy(medicalCouncilCode = value) }

    fun onEngineSelected(engine: SpeechEngineType) =
        _uiState.update { it.copy(selectedEngine = engine) }

    fun onThemeSelected(mode: ThemeMode) {
        _uiState.update { it.copy(selectedTheme = mode) }
        viewModelScope.launch {
            preferencesRepository.setThemeMode(mode)
        }
    }

    fun onPrivacyAcceptedChanged(accepted: Boolean) =
        _uiState.update { it.copy(privacyAccepted = accepted, errorMessage = null) }

    fun completeSetup(onSuccess: () -> Unit) {
        val state = _uiState.value
        if (!state.privacyAccepted) {
            _uiState.update {
                it.copy(errorMessage = "لطفاً تعهد نگهداری محلی اطلاعات بیماران را تایید کنید.")
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true) }
            preferencesRepository.completeOnboarding(
                doctorName = state.doctorName,
                clinicName = state.clinicName,
                medicalCouncilCode = state.medicalCouncilCode,
                preferredEngine = state.selectedEngine,
                themeMode = state.selectedTheme
            )
            _uiState.update { it.copy(isSaving = false) }
            onSuccess()
        }
    }

    class Factory(
        private val preferencesRepository: AppPreferencesRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            OnboardingViewModel(preferencesRepository) as T
    }
}
