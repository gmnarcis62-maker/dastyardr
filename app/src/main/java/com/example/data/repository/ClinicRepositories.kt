package com.example.data.repository

import com.example.data.local.dao.AccountingDao
import com.example.data.local.dao.AppointmentDao
import com.example.data.local.dao.DiagnosticItemDao
import com.example.data.local.dao.MedicalRecordDao
import com.example.data.local.dao.PatientDao
import com.example.data.local.dao.PrescriptionDao
import com.example.data.local.dao.VoiceSessionDao
import com.example.data.local.entity.AccountingEntryEntity
import com.example.data.local.entity.AppointmentEntity
import com.example.data.local.entity.DiagnosticItemEntity
import com.example.data.local.entity.MedicalRecordEntity
import com.example.data.local.entity.PatientEntity
import com.example.data.local.entity.PrescriptionEntity
import com.example.data.local.entity.VoiceSessionEntity
import kotlinx.coroutines.flow.Flow

sealed interface DuplicateCheckResult {
    data object Unique : DuplicateCheckResult
    data class DuplicateNationalId(val existing: PatientEntity) : DuplicateCheckResult
    data class DuplicateFileCode(val existing: PatientEntity) : DuplicateCheckResult
    data class DuplicateNameAndPhone(val existing: PatientEntity) : DuplicateCheckResult
}

class PatientRepository(private val patientDao: PatientDao) {
    val allPatients: Flow<List<PatientEntity>> = patientDao.observeAll()
    val patientCount: Flow<Int> = patientDao.observeCount()

    fun observePatient(id: Long): Flow<PatientEntity?> = patientDao.observeById(id)
    suspend fun getPatient(id: Long): PatientEntity? = patientDao.getById(id)
    fun searchPatients(query: String): Flow<List<PatientEntity>> = patientDao.search(query)

    suspend fun generateNextFileCode(): String {
        var nextNum = patientDao.getMaxId() + 1L
        val year = com.example.core.calendar.JalaliDate.today().year
        var code = "P-$year-%04d".format(java.util.Locale.US, nextNum)
        // A doctor may have typed this code by hand earlier; skip to the next free one.
        while (patientDao.findDuplicateByFileCode(code) != null) {
            nextNum++
            code = "P-$year-%04d".format(java.util.Locale.US, nextNum)
        }
        return code
    }

    suspend fun checkDuplicate(
        fileCode: String,
        fullName: String,
        phoneNumber: String,
        nationalId: String,
        excludeId: Long = 0L
    ): DuplicateCheckResult {
        val cleanFileCode = fileCode.trim()
        if (cleanFileCode.isNotEmpty()) {
            patientDao.findDuplicateByFileCode(cleanFileCode, excludeId)?.let {
                return DuplicateCheckResult.DuplicateFileCode(it)
            }
        }
        val cleanNationalId = nationalId.trim()
        if (cleanNationalId.isNotEmpty()) {
            patientDao.findDuplicateByNationalId(cleanNationalId, excludeId)?.let {
                return DuplicateCheckResult.DuplicateNationalId(it)
            }
        }
        val cleanName = fullName.trim()
        val cleanPhone = phoneNumber.trim()
        if (cleanName.isNotEmpty() && cleanPhone.isNotEmpty()) {
            patientDao.findDuplicateByNameAndPhone(cleanName, cleanPhone, excludeId)?.let {
                return DuplicateCheckResult.DuplicateNameAndPhone(it)
            }
        }
        return DuplicateCheckResult.Unique
    }

    suspend fun addPatient(patient: PatientEntity): Long = patientDao.insert(patient)
    suspend fun updatePatient(patient: PatientEntity) = patientDao.update(patient)
    suspend fun deletePatient(patient: PatientEntity) = patientDao.delete(patient)
}

class ClinicalRepository(
    private val medicalRecordDao: MedicalRecordDao,
    private val prescriptionDao: PrescriptionDao,
    private val diagnosticItemDao: DiagnosticItemDao
) {
    val allRecords: Flow<List<MedicalRecordEntity>> = medicalRecordDao.observeAll()
    val recordCount: Flow<Int> = medicalRecordDao.observeCount()
    val prescriptionCount: Flow<Int> = prescriptionDao.observeCount()
    val diagnosticCount: Flow<Int> = diagnosticItemDao.observeCount()

    fun observeRecordsForPatient(patientId: Long): Flow<List<MedicalRecordEntity>> =
        medicalRecordDao.observeForPatient(patientId)

    fun observeRecordCountForPatient(patientId: Long): Flow<Int> =
        medicalRecordDao.observeCountForPatient(patientId)

    suspend fun getRecord(recordId: Long): MedicalRecordEntity? = medicalRecordDao.getById(recordId)
    suspend fun findRecordByVoiceSessionId(sessionId: Long): MedicalRecordEntity? =
        medicalRecordDao.findBySourceVoiceSessionId(sessionId)
    suspend fun addRecord(record: MedicalRecordEntity): Long = medicalRecordDao.insert(record)
    suspend fun updateRecord(record: MedicalRecordEntity) = medicalRecordDao.update(record)
    suspend fun deleteRecord(record: MedicalRecordEntity) = medicalRecordDao.delete(record)

    val allPrescriptions: Flow<List<PrescriptionEntity>> get() = prescriptionDao.observeAll()
    val allDiagnostics: Flow<List<DiagnosticItemEntity>> get() = diagnosticItemDao.observeAll()
    suspend fun deletePrescription(item: PrescriptionEntity) = prescriptionDao.delete(item)
    suspend fun deleteDiagnostic(item: DiagnosticItemEntity) = diagnosticItemDao.delete(item)

    fun observePrescriptionsForPatient(patientId: Long): Flow<List<PrescriptionEntity>> =
        prescriptionDao.observeForPatient(patientId)

    suspend fun addPrescription(prescription: PrescriptionEntity): Long =
        prescriptionDao.insert(prescription)

    fun observeDiagnosticsForPatient(patientId: Long): Flow<List<DiagnosticItemEntity>> =
        diagnosticItemDao.observeForPatient(patientId)

    suspend fun addDiagnostic(item: DiagnosticItemEntity): Long = diagnosticItemDao.insert(item)
}

class AppointmentRepository(private val appointmentDao: AppointmentDao) {
    val totalCount: Flow<Int> = appointmentDao.observeTotalCount()

    fun observeByDate(dateJalali: String): Flow<List<AppointmentEntity>> =
        appointmentDao.observeByDate(dateJalali)

    fun observeActiveCountForDate(dateJalali: String): Flow<Int> =
        appointmentDao.observeActiveCountForDate(dateJalali)

    suspend fun addAppointment(appointment: AppointmentEntity): Long =
        appointmentDao.insert(appointment)

    suspend fun updateAppointment(appointment: AppointmentEntity) =
        appointmentDao.update(appointment)

    suspend fun deleteAppointment(appointment: AppointmentEntity) =
        appointmentDao.delete(appointment)
}

class AccountingRepository(private val accountingDao: AccountingDao) {
    val allEntries: Flow<List<AccountingEntryEntity>> = accountingDao.observeAll()
    val entryCount: Flow<Int> = accountingDao.observeCount()

    fun observeIncomeForDate(dateJalali: String): Flow<Long> =
        accountingDao.observeIncomeForDate(dateJalali)

    fun observeExpenseForDate(dateJalali: String): Flow<Long> =
        accountingDao.observeExpenseForDate(dateJalali)

    suspend fun addEntry(entry: AccountingEntryEntity): Long = accountingDao.insert(entry)
    suspend fun deleteEntry(entry: AccountingEntryEntity) = accountingDao.delete(entry)
}

class VoiceSessionRepository(private val voiceSessionDao: VoiceSessionDao) {
    val allSessions: Flow<List<VoiceSessionEntity>> = voiceSessionDao.observeAll()
    val sessionCount: Flow<Int> = voiceSessionDao.observeCount()

    suspend fun addSession(session: VoiceSessionEntity): Long = voiceSessionDao.insert(session)
    suspend fun updateSession(session: VoiceSessionEntity) = voiceSessionDao.update(session)
    suspend fun deleteSession(session: VoiceSessionEntity) = voiceSessionDao.delete(session)
}
