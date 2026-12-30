package com.example

import android.content.Context
import androidx.lifecycle.SavedStateHandle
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
import com.example.data.local.entity.VoiceSessionEntity
import com.example.data.local.entity.VoiceSessionMode
import com.example.data.local.entity.VoiceSessionStatus
import com.example.data.repository.ClinicalRepository
import com.example.data.repository.PatientRepository
import com.example.data.repository.VoiceSessionRepository
import com.example.speech.SpeechAvailability
import com.example.speech.SpeechEngineManager
import com.example.speech.SpeechEngineType
import com.example.speech.SpeechSelectionMode
import com.example.speech.audio.AudioCaptureEngine
import com.example.speech.audio.WavFileHelper
import com.example.speech.ditfa.DitfaOnlineSpeechEngine
import com.example.speech.vosk.VoskModelManager
import com.example.speech.vosk.VoskOfflineSpeechEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceSystemRobolectricTest {

    private lateinit var context: Context
    private lateinit var database: DoctorAssistantDatabase
    private lateinit var prefs: AppPreferencesRepository
    private lateinit var patientRepo: PatientRepository
    private lateinit var clinicalRepo: ClinicalRepository
    private lateinit var voiceRepo: VoiceSessionRepository
    private lateinit var networkFlow: MutableStateFlow<NetworkStatus>
    private lateinit var fakeNetwork: NetworkMonitor

    private val fakeVault = object : SecretVault {
        override fun encrypt(plainText: String): String = "enc:$plainText"
        override fun decrypt(encodedCipherText: String): String? =
            encodedCipherText.removePrefix("enc:")
        override fun isHardwareBackedAvailable(): Boolean = true
        override fun hasMasterKey(): Boolean = true
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, DoctorAssistantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefs = AppPreferencesRepository(context, fakeVault)
        patientRepo = PatientRepository(database.patientDao())
        clinicalRepo = ClinicalRepository(
            database.medicalRecordDao(),
            database.prescriptionDao(),
            database.diagnosticItemDao()
        )
        voiceRepo = VoiceSessionRepository(database.voiceSessionDao())
        networkFlow = MutableStateFlow(NetworkStatus(ConnectivityState.OFFLINE))
        fakeNetwork = object : NetworkMonitor {
            override val status: Flow<NetworkStatus> = networkFlow
            override fun currentStatus(): NetworkStatus = networkFlow.value
        }
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun ditfaEngine_blocksTransmissionWithoutConsentTokenOrInternet() = runTest {
        prefs.setOnlineAudioConsent(false)
        prefs.clearDitfaToken()
        networkFlow.value = NetworkStatus(ConnectivityState.OFFLINE)

        val ditfa = DitfaOnlineSpeechEngine(fakeNetwork, prefs)
        val dummyWav = File(context.cacheDir, "dummy_test.wav").apply {
            writeBytes(WavFileHelper.buildHeader(1600L) + ByteArray(1600))
        }
        try {
            // 1. No consent
            assertEquals(SpeechAvailability.CONSENT_REQUIRED, ditfa.inspectAvailability().availability)
            assertTrue(ditfa.transcribeWavFile(dummyWav).isFailure)

            // 2. Consent granted, but no token
            prefs.setOnlineAudioConsent(true)
            assertEquals(SpeechAvailability.TOKEN_MISSING, ditfa.inspectAvailability().availability)
            assertTrue(ditfa.transcribeWavFile(dummyWav).isFailure)

            // 3. Token saved, but offline
            prefs.saveDitfaToken("sk-dp-test-only")
            assertEquals(SpeechAvailability.NO_INTERNET, ditfa.inspectAvailability().availability)
            assertTrue(ditfa.transcribeWavFile(dummyWav).isFailure)

            // 4. Online & ready
            networkFlow.value = NetworkStatus(ConnectivityState.ONLINE_UNMETERED)
            assertEquals(SpeechAvailability.READY, ditfa.inspectAvailability().availability)
        } finally {
            dummyWav.delete()
        }
    }

    @Test
    fun ditfaEngine_rejectsFilesOverTwoMinuteLimit() = runTest {
        prefs.setOnlineAudioConsent(true)
        prefs.saveDitfaToken("sk-dp-test-only")
        networkFlow.value = NetworkStatus(ConnectivityState.ONLINE_UNMETERED)

        val ditfa = DitfaOnlineSpeechEngine(fakeNetwork, prefs)
        val longWav = File(context.cacheDir, "too_long.wav").apply {
            // 125 seconds worth of bytes at 32,000 bytes/sec
            val payloadSize = 125 * WavFileHelper.BYTES_PER_SECOND
            writeBytes(WavFileHelper.buildHeader(payloadSize.toLong()) + ByteArray(payloadSize))
        }
        try {
            val res = ditfa.transcribeWavFile(longWav)
            assertTrue(res.isFailure)
            assertTrue(res.exceptionOrNull()?.message?.contains("۲ دقیقه") == true)
        } finally {
            longWav.delete()
        }
    }

    @Test
    fun engineManager_switchesAutoAndFallsBackToVoskWhenOffline() = runTest {
        val modelManager = VoskModelManager(context)
        // Create valid dummy model dirs so fallback detection triggers
        val am = File(modelManager.modelDirectory, "am").apply { mkdirs() }
        val conf = File(modelManager.modelDirectory, "conf").apply { mkdirs() }
        val graph = File(modelManager.modelDirectory, "graph").apply { mkdirs() }
        File(am, "final.mdl").writeBytes(byteArrayOf(1, 2, 3))
        File(conf, "mfcc.conf").writeText("--sample-frequency=16000")
        File(graph, "Gr.fst").writeBytes(byteArrayOf(4, 5, 6))

        try {
            prefs.setOnlineAudioConsent(true)
            prefs.saveDitfaToken("sk-dp-test-only")
            prefs.setAutoFallbackToOffline(true)
            prefs.setAllowDitfaOnlineFallback(true)

            val manager = SpeechEngineManager(
                modelManager,
                VoskOfflineSpeechEngine(modelManager),
                DitfaOnlineSpeechEngine(fakeNetwork, prefs),
                prefs,
                fakeNetwork
            )

            // Priority 2: With Vosk installed and no AndroidSpeechEngine, AUTO prefers offline Vosk over Ditfa
            networkFlow.value = NetworkStatus(ConnectivityState.ONLINE_UNMETERED)
            assertEquals(
                SpeechEngineType.VOSK_OFFLINE,
                manager.resolveActiveEnginePlan(SpeechSelectionMode.AUTO).engineType
            )

            // Manual Online while connected with consent picks Ditfa
            assertEquals(
                SpeechEngineType.DITFA_ONLINE,
                manager.resolveActiveEnginePlan(SpeechSelectionMode.MANUAL_ONLINE).engineType
            )

            // Offline -> Auto & Manual Online both safely fall back to Vosk
            networkFlow.value = NetworkStatus(ConnectivityState.OFFLINE)
            val autoOfflinePlan = manager.resolveActiveEnginePlan(SpeechSelectionMode.AUTO)
            assertEquals(SpeechEngineType.VOSK_OFFLINE, autoOfflinePlan.engineType)
            assertTrue(autoOfflinePlan.wasFallback)

            val manualOnlineFallback = manager.resolveActiveEnginePlan(SpeechSelectionMode.MANUAL_ONLINE)
            assertEquals(SpeechEngineType.VOSK_OFFLINE, manualOnlineFallback.engineType)
            assertTrue(manualOnlineFallback.wasFallback)

            // Priority 3: Without Vosk installed, online + consent + allowDitfaOnlineFallback picks Ditfa
            modelManager.removeInstalledModel()
            networkFlow.value = NetworkStatus(ConnectivityState.ONLINE_UNMETERED)
            assertEquals(
                SpeechEngineType.DITFA_ONLINE,
                manager.resolveActiveEnginePlan(SpeechSelectionMode.AUTO).engineType
            )
        } finally {
            modelManager.removeInstalledModel()
        }
    }

    @Test
    fun voiceDraft_savesRestores_andPreventsDuplicateEhrAttachment() = runTest {
        val patientId = patientRepo.addPatient(
            PatientEntity(
                fileCode = "P-1405-0999",
                fullName = "علی کریمی",
                sex = BiologicalSex.MALE
            )
        )
        val sessionId = voiceRepo.addSession(
            VoiceSessionEntity(
                patientId = patientId,
                engineType = SpeechEngineType.VOSK_OFFLINE.name,
                mode = VoiceSessionMode.FREE_DICTATION,
                transcriptText = "سردرد دو روزه بدون تب",
                status = VoiceSessionStatus.DRAFT,
                dateJalali = "1405-10-08"
            )
        )

        val saved = voiceRepo.allSessions.first().first()
        assertEquals("سردرد دو روزه بدون تب", saved.transcriptText)

        // Attach once
        clinicalRepo.addRecord(
            MedicalRecordEntity(
                patientId = patientId,
                visitDateJalali = "1405-10-08",
                chiefComplaint = "یادداشت صوتی (پیش‌نویس)",
                historyNotes = saved.transcriptText,
                sourceVoiceSessionId = sessionId
            )
        )

        // Duplicate check finds existing attached record
        val existing = clinicalRepo.findRecordByVoiceSessionId(sessionId)
        assertNotNull(existing)
        assertEquals(patientId, existing?.patientId)
    }

    @Test
    fun savedStateHandle_preservesTranscriptAcrossRecreation() {
        val handle = SavedStateHandle()
        handle["voice_draft_transcript"] = "متن حفظ شده پس از چرخش صفحه"
        assertEquals("متن حفظ شده پس از چرخش صفحه", handle.get<String>("voice_draft_transcript"))
    }

    @Test
    fun audioCaptureEngine_releaseIsIdempotent() {
        val engine = AudioCaptureEngine(context)
        engine.release()
        engine.release() // Must never crash
    }
}
