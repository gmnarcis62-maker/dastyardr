package com.example.ui.patients

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.calendar.JalaliDate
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class VisitEditorState(
    val editingRecordId: Long? = null,
    val visitDateJalali: String = JalaliDate.today().toCompactIso().replace('-', '/'),
    val chiefComplaint: String = "",
    val historyNotes: String = "",
    val physicalExam: String = "",
    val vitalsSummary: String = "",
    val diagnosis: String = "",
    val treatmentPlan: String = "",
    val chiefComplaintError: String? = null,
    val visitDateError: String? = null
)

data class PatientDetailUiState(
    val patient: PatientEntity? = null,
    val records: List<MedicalRecordEntity> = emptyList(),
    val prescriptionCount: Int = 0,
    val diagnosticCount: Int = 0,
    val visitEditor: VisitEditorState? = null,
    val showDeletePatientDialog: Boolean = false,
    val pendingDeleteRecord: MedicalRecordEntity? = null,
    val feedbackMessage: String? = null,
    val isLoading: Boolean = true
)

class PatientDetailViewModel(
    private val patientId: Long,
    private val patientRepository: PatientRepository,
    private val clinicalRepository: ClinicalRepository
) : ViewModel() {

    private val _visitEditor = MutableStateFlow<VisitEditorState?>(null)
    private val _showDeletePatient = MutableStateFlow(false)
    private val _pendingDeleteRecord = MutableStateFlow<MedicalRecordEntity?>(null)
    private val _feedback = MutableStateFlow<String?>(null)

    private val uiControls = combine(
        _visitEditor,
        _showDeletePatient,
        _pendingDeleteRecord,
        _feedback
    ) { editor, deletePatient, deleteRecord, feedback ->
        UiControls(editor, deletePatient, deleteRecord, feedback)
    }

    private val countsFlow = combine(
        clinicalRepository.observePrescriptionsForPatient(patientId),
        clinicalRepository.observeDiagnosticsForPatient(patientId)
    ) { rx, diag -> rx.size to diag.size }

    val uiState: StateFlow<PatientDetailUiState> = combine(
        patientRepository.observePatient(patientId),
        clinicalRepository.observeRecordsForPatient(patientId),
        countsFlow,
        uiControls
    ) { patient, records, counts, controls ->
        PatientDetailUiState(
            patient = patient,
            records = records,
            prescriptionCount = counts.first,
            diagnosticCount = counts.second,
            visitEditor = controls.editor,
            showDeletePatientDialog = controls.deletePatient,
            pendingDeleteRecord = controls.deleteRecord,
            feedbackMessage = controls.feedback,
            isLoading = false
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = PatientDetailUiState()
    )

    fun openNewVisitEditor() {
        _visitEditor.value = VisitEditorState()
    }

    fun openEditVisitEditor(record: MedicalRecordEntity) {
        _visitEditor.value = VisitEditorState(
            editingRecordId = record.id,
            visitDateJalali = record.visitDateJalali.replace('-', '/'),
            chiefComplaint = record.chiefComplaint,
            historyNotes = record.historyNotes,
            physicalExam = record.physicalExam,
            vitalsSummary = record.vitalsSummary,
            diagnosis = record.diagnosis,
            treatmentPlan = record.treatmentPlan
        )
    }

    fun closeVisitEditor() {
        _visitEditor.value = null
    }

    fun updateVisitEditor(transform: (VisitEditorState) -> VisitEditorState) {
        _visitEditor.update { current -> current?.let(transform) }
    }

    private var isSavingVisit = false

    fun saveVisitRecord() {
        if (isSavingVisit) return
        val editor = _visitEditor.value ?: return
        val complaint = editor.chiefComplaint.trim()
        val dateErr = if (
            editor.visitDateJalali.isBlank() ||
            !PatientValidators.isValidJalaliBirthDate(editor.visitDateJalali)
        ) {
            "تاریخ ویزیت شمسی معتبر وارد کنید (مثال: 1405/10/08)."
        } else {
            null
        }
        val complaintErr = if (complaint.length < 2) {
            "شکایت اصلی بیمار الزامی است."
        } else {
            null
        }

        if (dateErr != null || complaintErr != null) {
            _visitEditor.update {
                it?.copy(chiefComplaintError = complaintErr, visitDateError = dateErr)
            }
            return
        }

        val normalizedDate = PatientValidators.normalizeJalaliDate(editor.visitDateJalali)
        isSavingVisit = true
        viewModelScope.launch {
          try {
            val now = System.currentTimeMillis()
            // Editing must keep the original timestamps and the link to the voice session.
            val original = editor.editingRecordId?.let { clinicalRepository.getRecord(it) }
            val entity = MedicalRecordEntity(
                id = editor.editingRecordId ?: 0L,
                patientId = patientId,
                visitDateJalali = normalizedDate,
                visitTimestamp = original?.visitTimestamp ?: now,
                chiefComplaint = complaint,
                historyNotes = editor.historyNotes.trim(),
                physicalExam = editor.physicalExam.trim(),
                diagnosis = editor.diagnosis.trim(),
                treatmentPlan = editor.treatmentPlan.trim(),
                vitalsSummary = editor.vitalsSummary.trim(),
                sourceVoiceSessionId = original?.sourceVoiceSessionId,
                createdAt = original?.createdAt ?: now
            )
            if (editor.editingRecordId != null) {
                clinicalRepository.updateRecord(entity)
                _feedback.value = "سابقه ویزیت ویرایش شد."
            } else {
                clinicalRepository.addRecord(entity)
                _feedback.value = "ویزیت جدید در پرونده ثبت شد."
            }
            _visitEditor.value = null
          } finally {
            isSavingVisit = false
          }
        }
    }

    fun requestDeleteRecord(record: MedicalRecordEntity) {
        _pendingDeleteRecord.value = record
    }

    fun dismissDeleteRecord() {
        _pendingDeleteRecord.value = null
    }

    fun confirmDeleteRecord() {
        val target = _pendingDeleteRecord.value ?: return
        _pendingDeleteRecord.value = null
        viewModelScope.launch {
            clinicalRepository.deleteRecord(target)
            _feedback.value = "سابقه ویزیت حذف شد."
        }
    }

    fun requestDeletePatient() {
        _showDeletePatient.value = true
    }

    fun dismissDeletePatient() {
        _showDeletePatient.value = false
    }

    fun confirmDeletePatient(onDeleted: () -> Unit) {
        val patient = uiState.value.patient ?: return
        _showDeletePatient.value = false
        viewModelScope.launch {
            patientRepository.deletePatient(patient)
            onDeleted()
        }
    }

    fun clearFeedback() {
        _feedback.value = null
    }

    private data class UiControls(
        val editor: VisitEditorState?,
        val deletePatient: Boolean,
        val deleteRecord: MedicalRecordEntity?,
        val feedback: String?
    )

    class Factory(
        private val patientId: Long,
        private val patientRepository: PatientRepository,
        private val clinicalRepository: ClinicalRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            PatientDetailViewModel(patientId, patientRepository, clinicalRepository) as T
    }
}
