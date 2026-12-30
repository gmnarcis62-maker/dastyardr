package com.example.ui.dashboard

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.calendar.JalaliDate
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.preferences.AppPreferencesRepository
import com.example.core.preferences.UserPreferences
import com.example.core.security.SecretVault
import com.example.data.repository.AccountingRepository
import com.example.data.repository.AppointmentRepository
import com.example.data.repository.ClinicalRepository
import com.example.data.repository.PatientRepository
import com.example.data.repository.VoiceSessionRepository
import com.example.speech.EngineDiagnostic
import com.example.speech.SpeechEngineManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class DashboardUiState(
    val todayJalaliFormatted: String = JalaliDate.todayFormattedWithWeekday(),
    val doctorName: String = "",
    val clinicName: String = "",
    val patientCount: Int = 0,
    val todayAppointmentCount: Int = 0,
    val prescriptionCount: Int = 0,
    val voiceSessionCount: Int = 0,
    val todayIncomeToman: Long = 0L,
    val networkStatus: NetworkStatus = NetworkStatus(),
    val activeEngineDiagnostic: EngineDiagnostic? = null,
    val preferences: UserPreferences = UserPreferences(),
    val isKeystoreAvailable: Boolean = false
)

class DashboardViewModel(
    private val preferencesRepository: AppPreferencesRepository,
    private val patientRepository: PatientRepository,
    private val appointmentRepository: AppointmentRepository,
    private val clinicalRepository: ClinicalRepository,
    private val accountingRepository: AccountingRepository,
    private val voiceSessionRepository: VoiceSessionRepository,
    private val networkMonitor: NetworkMonitor,
    private val speechEngineManager: SpeechEngineManager,
    private val secretVault: SecretVault
) : ViewModel() {

    // Re-checked every minute so "today" stats stay correct when the app is open past midnight.
    private val todayFlow = flow {
        while (true) {
            emit(JalaliDate.today().toCompactIso())
            delay(60_000L)
        }
    }.distinctUntilChanged()
    private val _activeEngineDiagnostic = MutableStateFlow<EngineDiagnostic?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val statsFlow = todayFlow.flatMapLatest { today ->
        combine(
            patientRepository.patientCount,
            appointmentRepository.observeActiveCountForDate(today),
            clinicalRepository.prescriptionCount,
            voiceSessionRepository.sessionCount,
            accountingRepository.observeIncomeForDate(today)
        ) { patients, appointments, prescriptions, voiceSessions, income ->
            DashboardStats(patients, appointments, prescriptions, voiceSessions, income)
        }
    }

    val uiState: StateFlow<DashboardUiState> = combine(
        preferencesRepository.preferences,
        networkMonitor.status,
        statsFlow,
        _activeEngineDiagnostic
    ) { prefs, netStatus, stats, engineDiag ->
        DashboardUiState(
            todayJalaliFormatted = JalaliDate.todayFormattedWithWeekday(),
            doctorName = prefs.doctorName,
            clinicName = prefs.clinicName,
            patientCount = stats.patients,
            todayAppointmentCount = stats.appointments,
            prescriptionCount = stats.prescriptions,
            voiceSessionCount = stats.voiceSessions,
            todayIncomeToman = stats.income,
            networkStatus = netStatus,
            activeEngineDiagnostic = engineDiag,
            preferences = prefs,
            isKeystoreAvailable = secretVault.isHardwareBackedAvailable()
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = DashboardUiState(
            isKeystoreAvailable = secretVault.isHardwareBackedAvailable()
        )
    )

    init {
        refreshDiagnostics()
    }

    fun refreshDiagnostics() {
        viewModelScope.launch {
            _activeEngineDiagnostic.value = speechEngineManager.inspectActiveEngine()
        }
    }

    private data class DashboardStats(
        val patients: Int,
        val appointments: Int,
        val prescriptions: Int,
        val voiceSessions: Int,
        val income: Long
    )

    class Factory(
        private val preferencesRepository: AppPreferencesRepository,
        private val patientRepository: PatientRepository,
        private val appointmentRepository: AppointmentRepository,
        private val clinicalRepository: ClinicalRepository,
        private val accountingRepository: AccountingRepository,
        private val voiceSessionRepository: VoiceSessionRepository,
        private val networkMonitor: NetworkMonitor,
        private val speechEngineManager: SpeechEngineManager,
        private val secretVault: SecretVault
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            DashboardViewModel(
                preferencesRepository,
                patientRepository,
                appointmentRepository,
                clinicalRepository,
                accountingRepository,
                voiceSessionRepository,
                networkMonitor,
                speechEngineManager,
                secretVault
            ) as T
    }
}
