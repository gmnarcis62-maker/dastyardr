package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.network.ConnectivityState
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.preferences.AppPreferencesRepository
import com.example.core.security.EncryptedAudioStore
import com.example.core.security.SecretVault
import com.example.speech.audio.AudioCaptureEngine
import com.example.speech.audio.WavFileHelper
import com.example.speech.ditfa.ChunkedTranscriptionResult
import com.example.speech.ditfa.DitfaOnlineSpeechEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator

/**
 * Phase 9 Robolectric audio security tests covering:
 * - Private noBackupFilesDir storage (never public external storage)
 * - Startup crash/orphan cleanup across noBackupFilesDir and legacy cacheDir dirs
 * - Ditfa neutral upload filename ("audio.wav") with zero patient PII or local filename leak
 * - Encrypted pending retry chunk in-memory decryption, upload, and immediate deletion
 * - Partial failure preserves accumulated Persian transcript and remaining chunks
 * - Zero API token leakage on HTTP errors
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase9AudioSecurityRobolectricTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPreferencesRepository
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
        prefs = AppPreferencesRepository(context, fakeVault)
        networkFlow = MutableStateFlow(NetworkStatus(ConnectivityState.ONLINE_UNMETERED))
        fakeNetwork = object : NetworkMonitor {
            override val status: Flow<NetworkStatus> = networkFlow
            override fun currentStatus(): NetworkStatus = networkFlow.value
        }
    }

    private fun createSyntheticWav(file: File, seconds: Int = 2): File {
        val pcmLen = seconds * WavFileHelper.BYTES_PER_SECOND.toLong()
        file.parentFile?.mkdirs()
        file.writeBytes(WavFileHelper.buildHeader(pcmLen) + ByteArray(pcmLen.toInt()))
        return file
    }

    @Test
    fun audioCaptureEngine_usesPrivateNoBackupStorage_andPurgesCrashOrphans() {
        val engine = AudioCaptureEngine(context)
        val chunksDir = engine.getChunksDirectory()
        val recDir = File(context.noBackupFilesDir, "voice_recordings_tmp").apply { mkdirs() }
        val legacyRecDir = File(context.cacheDir, "voice_recordings").apply { mkdirs() }
        val legacyChunksDir = File(context.cacheDir, "voice_chunks").apply { mkdirs() }

        // Must reside inside private app sandbox (noBackupFilesDir), never public external storage
        assertTrue(chunksDir.absolutePath.startsWith(context.noBackupFilesDir.absolutePath))
        assertFalse(chunksDir.absolutePath.contains("/sdcard"))
        assertFalse(chunksDir.absolutePath.contains("DCIM"))

        // Simulate orphaned plaintext WAV, partial .tmp, and encrypted .enc files after crash
        val orphanWav = File(recDir, "dictation_orphan.wav").apply { writeText("PCM") }
        val orphanTmp = File(recDir, "dictation_orphan.tmp").apply { writeText("TMP") }
        val orphanEnc = File(chunksDir, "chunk_1.wav.enc").apply { writeText("DAEA") }
        val legacyWav = File(legacyRecDir, "old.wav").apply { writeText("OLD") }
        val legacyChunk = File(legacyChunksDir, "old_chunk.wav").apply { writeText("OLD") }

        engine.clearCachedRecordings()

        assertFalse(orphanWav.exists())
        assertFalse(orphanTmp.exists())
        assertFalse(orphanEnc.exists())
        assertFalse(legacyWav.exists())
        assertFalse(legacyChunk.exists())
    }

    @Test
    fun ditfaEngine_sendsNeutralFilename_noPatientPii_andNoTokenLeakOnError() = runTest {
        val secretToken = "sk-dp-SecretLeakCheck_0011223344"
        prefs.setOnlineAudioConsent(true)
        prefs.saveDitfaToken(secretToken)

        var capturedBodyText = ""
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedBodyText = buf.readUtf8()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(503)
                    .message("Service Unavailable")
                    .body("""{"error":"busy $secretToken"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val ditfa = DitfaOnlineSpeechEngine(fakeNetwork, prefs, client)
        val piiNamedWav = createSyntheticWav(
            File(context.noBackupFilesDir, "patient_Ali_Rezaei_09120001122.wav")
        )
        try {
            val res = ditfa.transcribeWavFile(piiNamedWav)
            assertTrue(res.isFailure)

            // Multipart must carry neutral filename "audio.wav", NEVER local filename or PII
            assertTrue(capturedBodyText.contains("filename=\"audio.wav\""))
            assertFalse(capturedBodyText.contains("Ali_Rezaei"))
            assertFalse(capturedBodyText.contains("09120001122"))

            // Returned error message must never leak API token
            val errMsg = res.exceptionOrNull()?.message.orEmpty()
            assertFalse(errMsg.contains("sk-dp-"))
            assertFalse(errMsg.contains("SecretLeakCheck"))
        } finally {
            piiNamedWav.delete()
        }
    }

    @Test
    fun ditfaEngine_encryptedPendingChunks_decryptsInMemory_preservesTranscriptOnFailure_andDeletesAfterSuccess() = runTest {
        prefs.setOnlineAudioConsent(true)
        prefs.saveDitfaToken("sk-dp-ValidResumeToken_123")

        val key = KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()
        val store = EncryptedAudioStore { key }

        val dir = File(context.noBackupFilesDir, "p9_resume_test").apply { mkdirs() }
        val c1Plain = createSyntheticWav(File(dir, "chunk_0.wav"))
        val c2Plain = createSyntheticWav(File(dir, "chunk_1.wav"))
        val c1Enc = File(dir, "chunk_0.wav.enc")
        val c2Enc = File(dir, "chunk_1.wav.enc")
        assertTrue(store.encryptFile(c1Plain, c1Enc).isSuccess)
        assertTrue(store.encryptFile(c2Plain, c2Enc).isSuccess)
        c1Plain.delete()
        c2Plain.delete()

        val callCounter = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val attempt = callCounter.incrementAndGet()
                val req = chain.request()
                if (attempt == 1) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"text":"بخش اول معاینه","language":"fa","duration":2.0}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else if (attempt == 2) {
                    // Simulate transient outage on chunk 2
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Busy")
                        .body("""{"error":"busy"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"text":"بخش دوم معاینه","language":"fa","duration":2.0}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }
            .build()

        val ditfa = DitfaOnlineSpeechEngine(fakeNetwork, prefs, client)
        try {
            // First attempt: chunk 0 succeeds (deleted), chunk 1 fails (kept encrypted)
            val partial = ditfa.resumeChunkedTranscription(
                remainingChunkPaths = listOf(c1Enc.absolutePath, c2Enc.absolutePath),
                priorAccumulatedText = "",
                priorCompletedCount = 0,
                totalChunks = 2,
                encryptedAudioStore = store
            )
            assertTrue(partial is ChunkedTranscriptionResult.PartialFailure)
            partial as ChunkedTranscriptionResult.PartialFailure
            assertEquals("بخش اول معاینه", partial.accumulatedText)
            assertEquals(1, partial.completedChunkCount)
            assertEquals(listOf(c2Enc.absolutePath), partial.remainingChunkPaths)
            assertFalse("Uploaded encrypted chunk 0 must be deleted", c1Enc.exists())
            assertTrue("Pending encrypted chunk 1 must remain for retry", c2Enc.exists())
            // Zero plaintext WAV files recreated in dir!
            assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".wav") })

            // Retry: chunk 1 succeeds in-memory and is immediately deleted
            val finalRes = ditfa.resumeChunkedTranscription(
                remainingChunkPaths = partial.remainingChunkPaths,
                priorAccumulatedText = partial.accumulatedText,
                priorCompletedCount = partial.completedChunkCount,
                totalChunks = partial.totalChunks,
                encryptedAudioStore = store
            )
            assertTrue(finalRes is ChunkedTranscriptionResult.Completed)
            finalRes as ChunkedTranscriptionResult.Completed
            assertEquals("بخش اول معاینه بخش دوم معاینه", finalRes.text)
            assertFalse("Encrypted chunk 1 must be deleted after success", c2Enc.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
