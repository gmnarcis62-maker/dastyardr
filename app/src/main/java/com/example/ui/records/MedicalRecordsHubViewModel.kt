package com.example.ui.records

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.validation.PatientValidators
import com.example.data.local.entity.MedicalRecordEntity
import com.example.data.local.entity.PatientEntity
import com.example.data.repository.ClinicalRepository
import com.example.data.repository.PatientRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class RecordWithPatient(
    val record: MedicalRecordEntity,
    val patient: PatientEntity
)

data class MedicalRecordsHubUiState(
    val recentVisits: List<RecordWithPatient> = emptyList(),
    val patients: List<PatientEntity> = emptyList(),
    val searchQuery: String = ""
)

class MedicalRecordsHubViewModel(
    patientRepository: PatientRepository,
    clinicalRepository: ClinicalRepository
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")

    val uiState: StateFlow<MedicalRecordsHubUiState> = combine(
        patientRepository.allPatients,
        clinicalRepository.allRecords,
        _searchQuery
    ) { patients, records, query ->
        val patientMap = patients.associateBy { it.id }
        val normalizedQuery = PatientValidators.normalizePersianText(query)

        val joined = records.mapNotNull { rec ->
            val patient = patientMap[rec.patientId] ?: return@mapNotNull null
            RecordWithPatient(rec, patient)
        }.filter { item ->
            if (normalizedQuery.isBlank()) {
                true
            } else {
                PatientValidators.normalizePersianText(item.patient.fullName)
                    .contains(normalizedQuery, ignoreCase = true) ||
                    PatientValidators.normalizePersianText(item.record.chiefComplaint)
                        .contains(normalizedQuery, ignoreCase = true) ||
                    PatientValidators.normalizePersianText(item.record.diagnosis)
                        .contains(normalizedQuery, ignoreCase = true)
            }
        }

        MedicalRecordsHubUiState(
            recentVisits = joined,
            patients = patients,
            searchQuery = query
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = MedicalRecordsHubUiState()
    )

    fun onSearchQueryChanged(query: String) {
        _searchQuery.value = query
    }

    class Factory(
        private val patientRepository: PatientRepository,
        private val clinicalRepository: ClinicalRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            MedicalRecordsHubViewModel(patientRepository, clinicalRepository) as T
    }
}
