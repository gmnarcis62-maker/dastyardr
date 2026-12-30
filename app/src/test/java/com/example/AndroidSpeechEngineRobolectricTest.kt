package com.example

import android.content.Context
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import com.example.core.network.ConnectivityState
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.preferences.AppPreferencesRepository
import com.example.core.security.SecretVault
import com.example.speech.OfflineSupportStatus
import com.example.speech.PersianSupportStatus
import com.example.speech.SpeechAvailability
import com.example.speech.SpeechEngineError
import com.example.speech.SpeechEngineManager
import com.example.speech.SpeechEngineType
import com.example.speech.SpeechInputMode
import com.example.speech.SpeechPrivacyStatus
import com.example.speech.SpeechRecognitionState
import com.example.speech.SpeechSelectionMode
import com.example.speech.android.AndroidSpeechBackend
import com.example.speech.android.AndroidSpeechCallbacks
import com.example.speech.android.AndroidSpeechCapabilities
import com.example.speech.android.AndroidSpeechEngine
import com.example.speech.android.AndroidSpeechRequestConfig
import com.example.speech.ditfa.DitfaOnlineSpeechEngine
import com.example.speech.vosk.VoskModelManager
import com.example.speech.vosk.VoskOfflineSpeechEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Comprehensive Phase 9 tests for AndroidSpeechEngine + 3-tier SpeechEngineManager hierarchy:
 * 1. Android SpeechRecognizer (primary)
 * 2. Vosk Offline (local fallback)
 * 3. Ditfa Online (strictly opt-in with explicit consent)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AndroidSpeechEngineRobolectricTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPreferencesRepository
    private lateinit var networkFlow: MutableStateFlow<NetworkStatus>
    private lateinit var fakeNetwork: NetworkMonitor
    private lateinit var voskModelManager: VoskModelManager
    private lateinit var fakeBackend: FakeAndroidSpeechBackend

    private val fakeVault = object : SecretVault {
        override fun encrypt(plainText: String): String = "enc:$plainText"
        override fun decrypt(encodedCipherText: String): String? =
            encodedCipherText.removePrefix("enc:")
        override fun isHardwareBackedAvailable(): Boolean = true
        override fun hasMasterKey(): Boolean = true
    }

    private class FakeAndroidSpeechBackend(
        var capabilities: AndroidSpeechCapabilities = AndroidSpeechCapabilities(
            isServiceAvailable = true,
            isOnDeviceApiAvailable = true,
            providerPackage = "com.google.android.tts",
            providerLabel = "Speech Services",
            persianSupport = PersianSupportStatus.SUPPORTED_ON_DEVICE,
            offlineSupport = OfflineSupportStatus.VERIFIED_ON_DEVICE,
            installedLocales = listOf("fa-IR")
        )
    ) : AndroidSpeechBackend {
        var startResult: Result<Unit> = Result.success(Unit)
        var startCount = 0
        var stopCount = 0
        var cancelCount = 0
        var destroyCount = 0
        var lastConfig: AndroidSpeechRequestConfig? = null
        var lastCallbacks: AndroidSpeechCallbacks? = null

        override suspend fun inspectCapabilities(localeTag: String): AndroidSpeechCapabilities = capabilities

        override fun startListening(
            intentExtras: AndroidSpeechRequestConfig,
            preferOnDevice: Boolean,
            callbacks: AndroidSpeechCallbacks
        ): Result<Unit> {
            startCount++
            lastConfig = intentExtras
            lastCallbacks = callbacks
            return startResult
        }

        override fun stopListening() {
            stopCount++
        }

        override fun cancel() {
            cancelCount++
        }

        override fun destroy() {
            destroyCount++
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefs = AppPreferencesRepository(context, fakeVault)
        networkFlow = MutableStateFlow(NetworkStatus(ConnectivityState.OFFLINE))
        fakeNetwork = object : NetworkMonitor {
            override val status: Flow<NetworkStatus> = networkFlow
            override fun currentStatus(): NetworkStatus = networkFlow.value
        }
        voskModelManager = VoskModelManager(context)
        fakeBackend = FakeAndroidSpeechBackend()
    }

    private fun installFakeVoskModel() {
        val modelDir = voskModelManager.modelDirectory
        val am = File(modelDir, "am").apply { mkdirs() }
        val conf = File(modelDir, "conf").apply { mkdirs() }
        val graph = File(modelDir, "graph").apply { mkdirs() }
        File(am, "final.mdl").writeBytes(byteArrayOf(1, 2, 3))
        File(conf, "mfcc.conf").writeText("--sample-frequency=16000")
        File(graph, "Gr.fst").writeBytes(byteArrayOf(4, 5, 6))
    }

    private fun buildManager(
        engine: AndroidSpeechEngine = AndroidSpeechEngine(
            context = context,
            preferencesRepository = prefs,
            networkMonitor = fakeNetwork,
            backend = fakeBackend
        )
    ): Pair<SpeechEngineManager, AndroidSpeechEngine> {
        val manager = SpeechEngineManager(
            voskModelManager = voskModelManager,
            voskEngine = VoskOfflineSpeechEngine(voskModelManager),
            ditfaEngine = DitfaOnlineSpeechEngine(fakeNetwork, prefs),
            preferencesRepository = prefs,
            networkMonitor = fakeNetwork,
            androidSpeechEngine = engine
        )
        return manager to engine
    }

    @Test
    fun missingRecognitionService_reportsUnavailableAndFallsBackToVosk() = runTest {
        installFakeVoskModel()
        try {
            fakeBackend.capabilities = AndroidSpeechCapabilities(isServiceAvailable = false)
            val (manager, engine) = buildManager()

            val diag = engine.inspectAvailability()
            assertEquals(SpeechAvailability.SERVICE_UNAVAILABLE, diag.availability)
            assertTrue(engine.startListening(SpeechInputMode.FREE_DICTATION).isFailure)

            val plan = manager.resolveActiveEnginePlan(SpeechSelectionMode.AUTO)
            assertEquals(SpeechEngineType.VOSK_OFFLINE, plan.engineType)
            assertTrue(plan.wasFallback)
        } finally {
            voskModelManager.removeInstalledModel()
        }
    }

    @Test
    fun missingPersianSupport_reportsLanguageNotSupportedAndFallsBackToVosk() = runTest {
        installFakeVoskModel()
        try {
            fakeBackend.capabilities = AndroidSpeechCapabilities(
                isServiceAvailable = true,
                providerPackage = "com.example.speech",
                persianSupport = PersianSupportStatus.NOT_SUPPORTED,
                offlineSupport = OfflineSupportStatus.VERIFIED_ON_DEVICE
            )
            val (manager, engine) = buildManager()

            val diag = engine.inspectAvailability()
            assertEquals(SpeechAvailability.LANGUAGE_NOT_SUPPORTED, diag.availability)
            assertTrue(engine.startListening(SpeechInputMode.FREE_DICTATION).isFailure)

            val plan = manager.resolveActiveEnginePlan(SpeechSelectionMode.AUTO)
            assertEquals(SpeechEngineType.VOSK_OFFLINE, plan.engineType)
            assertTrue(plan.wasFallback)
        } finally {
            voskModelManager.removeInstalledModel()
        }
    }

    @Test
    fun unknownOrCloudPrivacyWithoutConsent_blocksAutoAndroidSpeechAndSuggestsVosk() = runTest {
        installFakeVoskModel()
        try {
            prefs.setOnlineAudioConsent(false)
            fakeBackend.capabilities = AndroidSpeechCapabilities(
                isServiceAvailable = true,
                providerPackage = "com.google.android.googlequicksearchbox",
                providerLabel = "Google",
                persianSupport = PersianSupportStatus.UNKNOWN,
                offlineSupport = OfflineSupportStatus.PREFER_OFFLINE_ONLY
            )
            val (manager, engine) = buildManager()

            val diag = engine.inspectAvailability()
            assertEquals(SpeechAvailability.PRIVACY_REVIEW_REQUIRED, diag.availability)
            assertEquals(SpeechPrivacyStatus.EXTERNAL_CONSENT_REQUIRED, diag.privacyStatus)

            val plan = manager.resolveActiveEnginePlan(SpeechSelectionMode.AUTO)
            assertEquals(SpeechEngineType.VOSK_OFFLINE, plan.engineType)
            assertTrue(plan.wasFallback)

            // With explicit doctor consent, Android SpeechRecognizer becomes allowed with clear disclosure
            prefs.setOnlineAudioConsent(true)
            val allowedDiag = engine.inspectAvailability()
            assertEquals(SpeechAvailability.READY, allowedDiag.availability)
            assertEquals(SpeechPrivacyStatus.EXTERNAL_CONSENT_GRANTED, allowedDiag.privacyStatus)
            assertEquals(
                SpeechEngineType.ANDROID_SPEECH,
                manager.resolveActiveEnginePlan(SpeechSelectionMode.AUTO).engineType
            )
        } finally {
            voskModelManager.removeInstalledModel()
        }
    }

    @Test
    fun startFailure_andResultError_emitRecoverableErrorState() = runTest {
        val (_, engine) = buildManager()

        // 1. Start failure
        fakeBackend.startResult = Result.failure(IllegalStateException("binder dead"))
        assertTrue(engine.startListening(SpeechInputMode.FREE_DICTATION).isFailure)
        assertTrue(engine.state.value is SpeechRecognitionState.Error)

        // 2. Result error during active listening
        fakeBackend.startResult = Result.success(Unit)
        assertTrue(engine.startListening(SpeechInputMode.FREE_DICTATION).isSuccess)
        fakeBackend.lastCallbacks?.onError(
            SpeechRecognizer.ERROR_SERVER,
            AndroidSpeechEngine.mapRecognizerError(SpeechRecognizer.ERROR_SERVER)
        )
        val errState = engine.state.value
        assertTrue(errState is SpeechRecognitionState.Error)
        assertTrue((errState as SpeechRecognitionState.Error).error.recoverable)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun timeoutWatchdog_cancelsBackendAndReportsRecognitionTimeout() = runTest {
        val engine = AndroidSpeechEngine(
            context = context,
            preferencesRepository = prefs,
            networkMonitor = fakeNetwork,
            backend = fakeBackend,
            recognitionTimeoutMs = 120L,
            scope = backgroundScope
        )
        assertTrue(engine.startListening(SpeechInputMode.FREE_DICTATION).isSuccess)
        advanceTimeBy(150L)
        runCurrent()
        val state = engine.state.value
        assertTrue("Expected timeout error state, got $state", state is SpeechRecognitionState.Error)
        assertEquals(
            SpeechEngineError.RecognitionTimeout,
            (state as SpeechRecognitionState.Error).error
        )
        assertTrue(fakeBackend.cancelCount >= 1)
        engine.release()
    }

    @Test
    fun partialAndFinalResults_stopRestart_cancelAndRelease_ignoreStaleCallbacks() = runTest {
        val (_, engine) = buildManager()

        // Start, emit partial, then final
        assertTrue(engine.startListening(SpeechInputMode.FREE_DICTATION).isSuccess)
        assertEquals("fa-IR", fakeBackend.lastConfig?.localeTag)
        assertTrue(fakeBackend.lastConfig?.preferOfflineHint == true)

        fakeBackend.lastCallbacks?.onPartialText("بیمار تب")
        val partialState = engine.state.value as SpeechRecognitionState.ResultReady
        assertFalse(partialState.result.isFinal)
        assertEquals("بیمار تب", partialState.result.transcript)

        fakeBackend.lastCallbacks?.onFinalText("بیمار تب خفیف دارد")
        val finalState = engine.state.value as SpeechRecognitionState.ResultReady
        assertTrue(finalState.result.isFinal)
        assertEquals("بیمار تب خفیف دارد", finalState.result.transcript)

        // Stop & restart cleanly
        engine.stopListening()
        assertEquals(1, fakeBackend.stopCount)
        assertTrue(engine.startListening(SpeechInputMode.FREE_DICTATION).isSuccess)
        assertEquals(2, fakeBackend.startCount)

        // Cancel invalidates stale callbacks
        val staleCallback = fakeBackend.lastCallbacks
        engine.cancel()
        assertEquals(SpeechRecognitionState.Idle, engine.state.value)
        staleCallback?.onFinalText("متن قدیمی که نباید ثبت شود")
        assertEquals(SpeechRecognitionState.Idle, engine.state.value)

        // Release destroys recognizer and blocks late callbacks
        assertTrue(engine.startListening(SpeechInputMode.FREE_DICTATION).isSuccess)
        val postReleaseCallback = fakeBackend.lastCallbacks
        engine.release()
        assertEquals(1, fakeBackend.destroyCount)
        postReleaseCallback?.onFinalText("پس از آزادسازی")
        assertEquals(SpeechRecognitionState.Idle, engine.state.value)
    }

    @Test
    fun fallbackTransitions_voskToDitfaWithConsent_andBlocksDitfaWithoutConsent() = runTest {
        prefs.setAllowDitfaOnlineFallback(true)
        prefs.saveDitfaToken("sk-dp-test-only")
        networkFlow.value = NetworkStatus(ConnectivityState.ONLINE_UNMETERED)

        val (manager, _) = buildManager()

        // 1. Without consent -> NEVER auto-switch to Ditfa
        prefs.setOnlineAudioConsent(false)
        assertNull(
            manager.resolveFallbackEngineAfterFailure(
                SpeechEngineType.VOSK_OFFLINE,
                SpeechEngineError.ConnectionFailed("test")
            )
        )
        assertNull(
            manager.resolveFallbackEngineAfterFailure(
                SpeechEngineType.ANDROID_SPEECH,
                SpeechEngineError.ServiceUnavailable
            )
        )

        // 2. With explicit consent + allowDitfaOnlineFallback -> Vosk falls back to Ditfa
        prefs.setOnlineAudioConsent(true)
        val ditfaPlan = manager.resolveFallbackEngineAfterFailure(
            SpeechEngineType.VOSK_OFFLINE,
            SpeechEngineError.ConnectionFailed("vosk crash")
        )
        assertNotNull(ditfaPlan)
        assertEquals(SpeechEngineType.DITFA_ONLINE, ditfaPlan?.engineType)
        assertTrue(ditfaPlan?.wasFallback == true)

        // 3. When Vosk is installed, Android SpeechRecognizer ALWAYS falls back to Vosk BEFORE Ditfa
        installFakeVoskModel()
        try {
            val voskFirst = manager.resolveFallbackEngineAfterFailure(
                SpeechEngineType.ANDROID_SPEECH,
                SpeechEngineError.ServiceUnavailable
            )
            assertEquals(SpeechEngineType.VOSK_OFFLINE, voskFirst?.engineType)
        } finally {
            voskModelManager.removeInstalledModel()
        }
    }

    @Test
    fun appendTranscriptSegment_preservesPriorTextAndPreventsDuplicatesOrOverlap() {
        // Exact duplicate ignored
        assertEquals(
            "بیمار سردرد دارد",
            SpeechEngineManager.appendTranscriptSegment("بیمار سردرد دارد", "بیمار سردرد دارد")
        )
        // Arabic/Persian letter normalization prevents duplicate
        assertEquals(
            "فشار خون بالا و تب خفیف",
            SpeechEngineManager.appendTranscriptSegment("فشار خون بالا و تب خفیف", "فشار خون بالا و تب خفيف")
        )
        // Full prefix expansion replaces cleanly without doubling
        assertEquals(
            "سردرد دو روزه همراه با تهوع",
            SpeechEngineManager.appendTranscriptSegment("سردرد دو روزه", "سردرد دو روزه همراه با تهوع")
        )
        // Word-level suffix/prefix overlap across engine handoff
        assertEquals(
            "بیمار سرفه خشک دارد و تب ندارد",
            SpeechEngineManager.appendTranscriptSegment(
                "بیمار سرفه خشک دارد",
                "خشک دارد و تب ندارد"
            )
        )
        // Distinct sentences from two engines merge into one draft cleanly
        assertEquals(
            "بخش اول معاینه\nبخش دوم نسخه",
            SpeechEngineManager.appendTranscriptSegment("بخش اول معاینه", "بخش دوم نسخه")
        )
    }
}
