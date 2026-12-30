package com.example

import android.content.Context
import android.os.Bundle as OsBundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.network.AndroidNetworkMonitor
import com.example.core.preferences.AppPreferencesRepository
import com.example.core.security.KeystoreCryptoManager
import com.example.speech.android.AndroidSpeechEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real-device Android Instrumentation test inspecting the actual device's
 * RecognitionService, Persian (fa-IR) support, on-device availability, and privacy status.
 *
 * Execute on a real phone/emulator with:
 *   `./gradlew :app:connectedDebugAndroidTest`
 */
@RunWith(AndroidJUnit4::class)
class AndroidSpeechEngineInstrumentedTest {

    @Test
    fun realDevice_inspectAndroidSpeechCapabilities_andReleaseIsIdempotent() = runBlocking {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = AppPreferencesRepository(context, KeystoreCryptoManager())
        val network = AndroidNetworkMonitor(context)
        val engine = AndroidSpeechEngine(context, prefs, network)

        val diag = engine.inspectAvailability()
        assertNotNull(diag)

        val bundle = OsBundle().apply {
            putString("android_speech_availability", diag.availability.name)
            putString("android_speech_provider_pkg", diag.serviceProviderPackage ?: "none")
            putString("android_speech_persian_support", diag.persianSupportStatus.name)
            putString("android_speech_offline_support", diag.offlineSupportStatus.name)
            putString("android_speech_privacy_status", diag.privacyStatus.name)
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, bundle)

        engine.release()
        engine.release()
    }
}
