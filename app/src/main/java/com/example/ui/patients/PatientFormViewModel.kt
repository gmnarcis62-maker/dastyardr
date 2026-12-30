package com.example.ui.patients

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.validation.PatientValidators
import com.example.data.local.entity.BiologicalSex
import com.example.data.local.entity.PatientEntity
import com.example.data.repository.DuplicateCheckResult
import com.example.data.repository.PatientRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PatientFormUiState(
    val editingPatientId: Long? = null,
    val fileCode: String = "",
    val fullName: String = "",
    val sex: BiologicalSex = BiologicalSex.UNSPECIFIED,
    val birthDateJalali: String = "",
    val phoneNumber: String = "",
    val nationalId: String = "",
    val address: String = "",
    val bloodType: String = "",
    val allergies: String = "",
    val chronicConditions: String = "",
    val emergencyContact: String = "",
    val notes: String = "",
    val fullNameError: String? = null,
    val phoneError: String? = null,
    val nationalIdError: String? = null,
    val birthDateError: String? = null,
    val fileCodeError: String? = null,
    val duplicateConflictPatientId: Long? = null,
    val duplicateConflictMessage: String? = null,
    val isLoading: Boolean = true,
    val isSaving: Boolean = false
) {
    val isEditMode: Boolean get() = editingPatientId != null
}

class PatientFormViewModel(
    private val patientRepository: PatientRepository,
    private val patientId: Long?
) : ViewModel() {

    private val _uiState = MutableStateFlow(PatientFormUiState(editingPatientId = patientId))
    val uiState: StateFlow<PatientFormUiState> = _uiState.asStateFlow()

    private var originalCreatedAt: Long = System.currentTimeMillis()

    init {
        viewModelScope.launch {
            if (patientId != null && patientId > 0L) {
                val existing = patientRepository.getPatient(patientId)
                if (existing != null) {
                    originalCreatedAt = existing.createdAt
                    _uiState.update {
                        it.copy(
                            editingPatientId = existing.id,
                            fileCode = existing.fileCode,
                            fullName = existing.fullName,
                            sex = existing.sex,
                            birthDateJalali = existing.birthDateJalali.replace('-', '/'),
                            phoneNumber = existing.phoneNumber,
                            nationalId = existing.nationalId,
                            address = existing.address,
                            bloodType = existing.bloodType,
                            allergies = existing.allergies,
                            chronicConditions = existing.chronicConditions,
                            emergencyContact = existing.emergencyContact,
                            notes = existing.notes,
                            isLoading = false
                        )
                    }
                } else {
                    _uiState.update { it.copy(isLoading = false) }
                }
            } else {
                val generated = patientRepository.generateNextFileCode()
                _uiState.update {
                    it.copy(
                        fileCode = generated,
                        isLoading = false
                    )
                }
            }
        }
    }

    fun onFullNameChanged(v: String) = _uiState.update {
        it.copy(fullName = v, fullNameError = null, duplicateConflictMessage = null, duplicateConflictPatientId = null)
    }

    fun onFileCodeChanged(v: String) = _uiState.update {
        it.copy(fileCode = v, fileCodeError = null, duplicateConflictMessage = null, duplicateConflictPatientId = null)
    }

    fun onSexChanged(v: BiologicalSex) = _uiState.update { it.copy(sex = v) }

    fun onBirthDateChanged(v: String) = _uiState.update {
        it.copy(birthDateJalali = v, birthDateError = null)
    }

    fun onPhoneChanged(v: String) = _uiState.update {
        it.copy(phoneNumber = v, phoneError = null, duplicateConflictMessage = null, duplicateConflictPatientId = null)
    }

    fun onNationalIdChanged(v: String) = _uiState.update {
        it.copy(nationalId = v, nationalIdError = null, duplicateConflictMessage = null, duplicateConflictPatientId = null)
    }

    fun onAddressChanged(v: String) = _uiState.update { it.copy(address = v) }
    fun onBloodTypeChanged(v: String) = _uiState.update { it.copy(bloodType = v) }
    fun onAllergiesChanged(v: String) = _uiState.update { it.copy(allergies = v) }
    fun onChronicConditionsChanged(v: String) = _uiState.update { it.copy(chronicConditions = v) }
    fun onEmergencyContactChanged(v: String) = _uiState.update { it.copy(emergencyContact = v) }
    fun onNotesChanged(v: String) = _uiState.update { it.copy(notes = v) }

    fun savePatient(onSaved: (Long) -> Unit) {
        val s = _uiState.value
        if (s.isSaving || s.isLoading) return
        val cleanName = PatientValidators.normalizePersianText(s.fullName)
        val cleanFileCode = PatientValidators.normalizeDigits(s.fileCode).trim()
        val cleanPhone = PatientValidators.normalizePhoneNumber(s.phoneNumber)
        val cleanNationalId = PatientValidators.normalizeDigits(s.nationalId).filter { it.isDigit() }
        val cleanBirthDate = PatientValidators.normalizeJalaliDate(s.birthDateJalali)

        var hasError = false
        var nameErr: String? = null
        var fileCodeErr: String? = null
        var phoneErr: String? = null
        var nationalIdErr: String? = null
        var birthErr: String? = null

        if (cleanName.length < 2) {
            nameErr = "نام و نام خانوادگی بیمار الزامی است."
            hasError = true
        }
        if (cleanFileCode.isEmpty()) {
            fileCodeErr = "شماره پرونده نمی‌تواند خالی باشد."
            hasError = true
        }
        if (!PatientValidators.isValidPhoneNumber(s.phoneNumber)) {
            phoneErr = "شماره تماس معتبر وارد کنید (مثلاً 09123456789)."
            hasError = true
        }
        if ((s.nationalId.isNotBlank() && cleanNationalId.isEmpty()) ||
            !PatientValidators.isValidIranianNationalId(cleanNationalId)
        ) {
            nationalIdErr = "کد ملی ۱۰ رقمی معتبر نیست."
            hasError = true
        }
        if (!PatientValidators.isValidJalaliBirthDate(s.birthDateJalali)) {
            birthErr = "تاریخ تولد شمسی نامعتبر است (مثال: 1368/05/12)."
            hasError = true
        }

        if (hasError) {
            _uiState.update {
                it.copy(
                    fullNameError = nameErr,
                    fileCodeError = fileCodeErr,
                    phoneError = phoneErr,
                    nationalIdError = nationalIdErr,
                    birthDateError = birthErr
                )
            }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, duplicateConflictMessage = null, duplicateConflictPatientId = null) }
            val excludeId = s.editingPatientId ?: 0L
            when (
                val duplicate = patientRepository.checkDuplicate(
                    fileCode = cleanFileCode,
                    fullName = cleanName,
                    phoneNumber = cleanPhone,
                    nationalId = cleanNationalId,
                    excludeId = excludeId
                )
            ) {
                is DuplicateCheckResult.DuplicateFileCode -> {
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            fileCodeError = "این شماره پرونده قبلاً ثبت شده است.",
                            duplicateConflictPatientId = duplicate.existing.id,
                            duplicateConflictMessage = "پرونده «${duplicate.existing.fullName}» با همین شماره پرونده وجود دارد."
                        )
                    }
                    return@launch
                }
                is DuplicateCheckResult.DuplicateNationalId -> {
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            nationalIdError = "کد ملی تکراری است.",
                            duplicateConflictPatientId = duplicate.existing.id,
                            duplicateConflictMessage = "بیمار «${duplicate.existing.fullName}» قبلاً با همین کد ملی ثبت شده است."
                        )
                    }
                    return@launch
                }
                is DuplicateCheckResult.DuplicateNameAndPhone -> {
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            duplicateConflictPatientId = duplicate.existing.id,
                            duplicateConflictMessage = "بیمار «${duplicate.existing.fullName}» با همین نام و شماره تماس قبلاً ثبت شده است."
                        )
                    }
                    return@launch
                }
                DuplicateCheckResult.Unique -> Unit
            }

            val now = System.currentTimeMillis()
            val entity = PatientEntity(
                id = excludeId,
                fileCode = cleanFileCode,
                fullName = cleanName,
                nationalId = cleanNationalId,
                phoneNumber = cleanPhone,
                birthDateJalali = cleanBirthDate,
                sex = s.sex,
                address = s.address.trim(),
                bloodType = s.bloodType.trim(),
                allergies = s.allergies.trim(),
                chronicConditions = s.chronicConditions.trim(),
                emergencyContact = PatientValidators.normalizeDigits(s.emergencyContact).trim(),
                notes = s.notes.trim(),
                createdAt = if (s.isEditMode) originalCreatedAt else now,
                updatedAt = now
            )

            val savedId = if (s.isEditMode) {
                patientRepository.updatePatient(entity)
                entity.id
            } else {
                patientRepository.addPatient(entity)
            }
            _uiState.update { it.copy(isSaving = false) }
            onSaved(savedId)
        }
    }

    class Factory(
        private val patientRepository: PatientRepository,
        private val patientId: Long?
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            PatientFormViewModel(patientRepository, patientId) as T
    }
}
