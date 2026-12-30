package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.network.ConnectivityState
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.preferences.AppPreferencesRepository
import com.example.core.security.SecretVault
import com.example.data.local.DoctorAssistantDatabase
import com.example.data.local.entity.BiologicalSex
import com.example.data.local.entity.MedicalRecordEntity
import com.example.data.local.entity.PatientEntity
import com.example.data.repository.ClinicalRepository
import com.example.data.repository.DuplicateCheckResult
import com.example.data.repository.PatientRepository
import com.example.speech.SpeechAvailability
import com.example.speech.SpeechEngineManager
import com.example.speech.VoiceCommand
import com.example.speech.ditfa.DitfaOnlineSpeechEngine
import com.example.speech.vosk.VoskModelInstallState
import com.example.speech.vosk.VoskModelManager
import com.example.speech.vosk.VoskOfflineSpeechEngine
import com.example.ui.navigation.AppRoute
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DoctorAssistantRobolectricTest {

    private lateinit var context: Context
    private lateinit var database: DoctorAssistantDatabase
    private lateinit var patientRepo: PatientRepository
    private lateinit var clinicalRepo: ClinicalRepository

    private val fakeVault = object : SecretVault {
        override fun encrypt(plainText: String): String = "enc:$plainText"
        override fun decrypt(encodedCipherText: String): String? =
            encodedCipherText.removePrefix("enc:")
        override fun isHardwareBackedAvailable(): Boolean = true
        override fun hasMasterKey(): Boolean = true
    }

    private val offlineMonitor = object : NetworkMonitor {
        override val status: Flow<NetworkStatus> = flowOf(NetworkStatus(ConnectivityState.OFFLINE))
        override fun currentStatus(): NetworkStatus = NetworkStatus(ConnectivityState.OFFLINE)
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, DoctorAssistantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        patientRepo = PatientRepository(database.patientDao())
        clinicalRepo = ClinicalRepository(
            database.medicalRecordDao(),
            database.prescriptionDao(),
            database.diagnosticItemDao()
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun appName_isDoctorAssistant() {
        assertEquals("Doctor Assistant", context.getString(R.string.app_name))
    }

    @Test
    fun appRoutes_containsAll12PlannedModules() {
        assertEquals(12, AppRoute.entries.size)
    }

    @Test
    fun patientRepository_preventsDuplicates_persistsAddress_andSearchesByPhone() = runTest {
        val id = patientRepo.addPatient(
            PatientEntity(
                fileCode = "P-1405-0001",
                fullName = "زهرا رضایی",
                nationalId = "0012345679",
                phoneNumber = "09123456789",
                birthDateJalali = "1368-05-12",
                sex = BiologicalSex.FEMALE,
                address = "تهران، خیابان ولیعصر"
            )
        )

        val fetched = patientRepo.getPatient(id)!!
        assertEquals("تهران، خیابان ولیعصر", fetched.address)

        // Duplicate checks for new record
        assertTrue(
            patientRepo.checkDuplicate("P-1405-0001", "فرد دیگر", "09120000000", "")
                is DuplicateCheckResult.DuplicateFileCode
        )
        assertTrue(
            patientRepo.checkDuplicate("P-1405-0002", "فرد دیگر", "09120000000", "0012345679")
                is DuplicateCheckResult.DuplicateNationalId
        )
        assertTrue(
            patientRepo.checkDuplicate("P-1405-0002", "زهرا رضایی", "09123456789", "")
                is DuplicateCheckResult.DuplicateNameAndPhone
        )
        // Editing same patient should NOT flag as duplicate
        assertEquals(
            DuplicateCheckResult.Unique,
            patientRepo.checkDuplicate("P-1405-0001", "زهرا رضایی", "09123456789", "0012345679", excludeId = id)
        )

        // Search by phone
        assertEquals(1, patientRepo.searchPatients("3456789").first().size)
    }

    @Test
    fun roomDatabase_medicalRecordCrud_andCascadesDelete() = runTest {
        val patientId = patientRepo.addPatient(
            PatientEntity(
                fileCode = "P-1405-001",
                fullName = "بیمار آزمایشی",
                sex = BiologicalSex.FEMALE
            )
        )

        val recordId = clinicalRepo.addRecord(
            MedicalRecordEntity(
                patientId = patientId,
                visitDateJalali = "1405-10-08",
                chiefComplaint = "سردرد"
            )
        )
        assertEquals(1, clinicalRepo.observeRecordsForPatient(patientId).first().size)

        // Update record
        clinicalRepo.updateRecord(
            MedicalRecordEntity(
                id = recordId,
                patientId = patientId,
                visitDateJalali = "1405-10-08",
                chiefComplaint = "سردرد تنشی",
                diagnosis = "Tension Headache"
            )
        )
        assertEquals("سردرد تنشی", clinicalRepo.getRecord(recordId)?.chiefComplaint)

        // Cascade delete on patient delete
        val inserted = patientRepo.getPatient(patientId)!!
        patientRepo.deletePatient(inserted)

        assertEquals(0, patientRepo.patientCount.first())
        assertEquals(0, clinicalRepo.recordCount.first())
    }

    @Test
    fun speechEngines_reportHonestInitialAvailability() = runTest {
        val voskModelManager = VoskModelManager(context)
        val voskEngine = VoskOfflineSpeechEngine(voskModelManager)
        val prefs = AppPreferencesRepository(context, fakeVault)
        prefs.setOnlineAudioConsent(false)
        prefs.clearDitfaToken()
        val ditfaEngine = DitfaOnlineSpeechEngine(offlineMonitor, prefs)

        assertEquals(VoskModelInstallState.NotInstalled, voskModelManager.refreshState())
        assertEquals(SpeechAvailability.MODEL_NOT_INSTALLED, voskEngine.inspectAvailability().availability)
        assertEquals(SpeechAvailability.CONSENT_REQUIRED, ditfaEngine.inspectAvailability().availability)
    }

    @Test
    fun voiceCommandParser_recognizesPersianCommands() {
        val voskModelManager = VoskModelManager(context)
        val prefs = AppPreferencesRepository(context, fakeVault)
        val manager = SpeechEngineManager(
            voskModelManager = voskModelManager,
            voskEngine = VoskOfflineSpeechEngine(voskModelManager),
            ditfaEngine = DitfaOnlineSpeechEngine(offlineMonitor, prefs),
            preferencesRepository = prefs,
            networkMonitor = offlineMonitor
        )

        assertEquals(VoiceCommand.OpenPatients, manager.parseVoiceCommand("لیست بیماران"))
        assertEquals(VoiceCommand.OpenAppointments, manager.parseVoiceCommand("نوبت‌ها"))
        assertEquals(VoiceCommand.NewPrescription, manager.parseVoiceCommand("ثبت نسخه"))
        assertEquals(
            VoiceCommand.SearchPatient("رضایی"),
            manager.parseVoiceCommand("جستجوی بیمار رضایی")
        )
        assertTrue(manager.parseVoiceCommand("متن نامشخص") is VoiceCommand.Unknown)
    }
}
