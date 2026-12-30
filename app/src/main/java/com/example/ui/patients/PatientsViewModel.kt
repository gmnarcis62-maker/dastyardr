package com.example.ui.patients

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.validation.PatientValidators
import com.example.data.local.entity.BiologicalSex
import com.example.data.local.entity.PatientEntity
import com.example.data.repository.PatientRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class PatientFilter(val labelFa: String) {
    ALL("همه"),
    FEMALE("زن"),
    MALE("مرد"),
    WITH_ALLERGY("دارای حساسیت"),
    WITH_CHRONIC("بیماری زمینه‌ای")
}

enum class PatientSortOption(val labelFa: String) {
    NEWEST("جدیدترین"),
    OLDEST("قدیمی‌ترین"),
    NAME_ASC("نام (الفبا)"),
    FILE_CODE("شماره پرونده")
}

data class PatientsUiState(
    val patients: List<PatientEntity> = emptyList(),
    val totalCount: Int = 0,
    val searchQuery: String = "",
    val activeFilter: PatientFilter = PatientFilter.ALL,
    val sortOption: PatientSortOption = PatientSortOption.NEWEST,
    val pendingDeletePatient: PatientEntity? = null,
    val feedbackMessage: String? = null
)

class PatientsViewModel(
    private val patientRepository: PatientRepository
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    private val _filter = MutableStateFlow(PatientFilter.ALL)
    private val _sortOption = MutableStateFlow(PatientSortOption.NEWEST)
    private val _pendingDelete = MutableStateFlow<PatientEntity?>(null)
    private val _feedback = MutableStateFlow<String?>(null)

    private val filterParams = combine(
        _searchQuery,
        _filter,
        _sortOption,
        _pendingDelete,
        _feedback
    ) { query, filter, sort, pendingDelete, feedback ->
        FilterParams(query, filter, sort, pendingDelete, feedback)
    }

    val uiState: StateFlow<PatientsUiState> = combine(
        patientRepository.allPatients,
        filterParams
    ) { allPatients, params ->
        val filtered = applySearchFilterSort(
            source = allPatients,
            query = params.query,
            filter = params.filter,
            sort = params.sort
        )
        PatientsUiState(
            patients = filtered,
            totalCount = allPatients.size,
            searchQuery = params.query,
            activeFilter = params.filter,
            sortOption = params.sort,
            pendingDeletePatient = params.pendingDelete,
            feedbackMessage = params.feedback
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = PatientsUiState()
    )

    fun onSearchQueryChanged(query: String) {
        _searchQuery.value = query
    }

    fun onFilterSelected(filter: PatientFilter) {
        _filter.value = filter
    }

    fun onSortOptionSelected(sort: PatientSortOption) {
        _sortOption.value = sort
    }

    fun requestDelete(patient: PatientEntity) {
        _pendingDelete.value = patient
    }

    fun dismissDeleteDialog() {
        _pendingDelete.value = null
    }

    fun confirmDelete() {
        val target = _pendingDelete.value ?: return
        _pendingDelete.value = null
        viewModelScope.launch {
            patientRepository.deletePatient(target)
            _feedback.value = "پرونده «${target.fullName}» و سوابق مرتبط حذف شد."
        }
    }

    fun clearFeedback() {
        _feedback.value = null
    }

    private fun applySearchFilterSort(
        source: List<PatientEntity>,
        query: String,
        filter: PatientFilter,
        sort: PatientSortOption
    ): List<PatientEntity> {
        val normalizedQueryText = PatientValidators.normalizePersianText(query)
        val normalizedQueryDigits = PatientValidators.normalizeDigits(query).filter { it.isDigit() }

        val byFilter = source.filter { patient ->
            when (filter) {
                PatientFilter.ALL -> true
                PatientFilter.FEMALE -> patient.sex == BiologicalSex.FEMALE
                PatientFilter.MALE -> patient.sex == BiologicalSex.MALE
                PatientFilter.WITH_ALLERGY -> patient.allergies.isNotBlank()
                PatientFilter.WITH_CHRONIC -> patient.chronicConditions.isNotBlank()
            }
        }

        val bySearch = if (query.isBlank()) {
            byFilter
        } else {
            byFilter.filter { patient ->
                val normName = PatientValidators.normalizePersianText(patient.fullName)
                val normCode = patient.fileCode.lowercase()
                val matchesName = normalizedQueryText.isNotEmpty() &&
                    normName.contains(normalizedQueryText, ignoreCase = true)
                val matchesCode = normCode.contains(PatientValidators.normalizeDigits(query).trim().lowercase())
                val matchesDigits = normalizedQueryDigits.isNotEmpty() && (
                    patient.phoneNumber.contains(normalizedQueryDigits) ||
                        patient.nationalId.contains(normalizedQueryDigits) ||
                        patient.fileCode.contains(normalizedQueryDigits)
                    )
                matchesName || matchesCode || matchesDigits
            }
        }

        return when (sort) {
            PatientSortOption.NEWEST -> bySearch.sortedByDescending { it.updatedAt }
            PatientSortOption.OLDEST -> bySearch.sortedBy { it.createdAt }
            PatientSortOption.NAME_ASC -> bySearch.sortedBy {
                PatientValidators.normalizePersianText(it.fullName)
            }
            PatientSortOption.FILE_CODE -> bySearch.sortedBy { it.fileCode }
        }
    }

    private data class FilterParams(
        val query: String,
        val filter: PatientFilter,
        val sort: PatientSortOption,
        val pendingDelete: PatientEntity?,
        val feedback: String?
    )

    class Factory(
        private val patientRepository: PatientRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            PatientsViewModel(patientRepository) as T
    }
}
