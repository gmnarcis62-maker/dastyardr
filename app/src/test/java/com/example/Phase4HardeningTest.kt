package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.network.ConnectivityState
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.preferences.AppPreferencesRepository
import com.example.core.security.SecretVault
import com.example.speech.audio.AudioCaptureEngine
import com.example.speech.audio.WavAudioChunker
import com.example.speech.audio.WavFileHelper
import com.example.speech.ditfa.DitfaOnlineSpeechEngine
import com.example.speech.vosk.VoskModelManager
import com.example.speech.vosk.VoskOfflineSpeechEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4HardeningTest {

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

    @Test
    fun wavAudioChunker_shortFileReturnsSingleReferenceWithoutCopying() {
        val tempDir = Files.createTempDirectory("chunk_short").toFile()
        val wavFile = File(tempDir, "short.wav")
        try {
            val pcmBytes = 30L * WavFileHelper.BYTES_PER_SECOND // 30s < 95s target
            writeSyntheticWav(wavFile, pcmBytes)

            val chunks = WavAudioChunker.splitIntoChunks(wavFile, File(tempDir, "out"))
            assertEquals(1, chunks.size)
            assertEquals(wavFile.absolutePath, chunks.first().file.absolutePath)
            assertEquals(pcmBytes, chunks.first().pcmLengthBytes)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun wavAudioChunker_longFileSplitsLosslesslyAndStaysUnderTwoMinutes() {
        val tempDir = Files.createTempDirectory("chunk_long").toFile()
        val wavFile = File(tempDir, "long_210s.wav")
        val outDir = File(tempDir, "chunks")
        try {
            val totalSeconds = 210
            val pcmBytes = totalSeconds.toLong() * WavFileHelper.BYTES_PER_SECOND
            val pcm = ByteArray(pcmBytes.toInt())
            // Fill with steady tone amplitude ~8000
            var i = 0
            while (i + 1 < pcm.size) {
                pcm[i] = 0x00
                pcm[i + 1] = 0x20
                i += 2
            }
            // Carve a 1-second silence gap at 88s..89s inside first search window (83s..95s)
            val silenceStart1 = 88 * WavFileHelper.BYTES_PER_SECOND
            for (k in silenceStart1 until (silenceStart1 + WavFileHelper.BYTES_PER_SECOND)) {
                pcm[k] = 0
            }
            // Carve a 1-second silence gap inside second search window
            val silenceStart2 = 175 * WavFileHelper.BYTES_PER_SECOND
            for (k in silenceStart2 until (silenceStart2 + WavFileHelper.BYTES_PER_SECOND)) {
                pcm[k] = 0
            }
            wavFile.writeBytes(WavFileHelper.buildHeader(pcmBytes) + pcm)

            val chunks = WavAudioChunker.splitIntoChunks(wavFile, outDir)
            assertTrue("Expected at least 3 chunks for 210s audio", chunks.size >= 3)

            var sumPcm = 0L
            var expectedOffset = 0L
            for (chunk in chunks) {
                assertTrue("Chunk file must exist", chunk.file.exists())
                assertEquals("Zero gap/overlap offset mismatch", expectedOffset, chunk.startOffsetBytes)
                assertEquals("2-byte PCM alignment required", 0L, chunk.pcmLengthBytes % 2L)
                assertTrue(
                    "Each chunk must be strictly <= 120s for Ditfa",
                    chunk.durationSeconds <= WavFileHelper.MAX_DITFA_DURATION_SECONDS.toDouble()
                )
                assertEquals(
                    "File size must match 44-byte header + chunk PCM length",
                    WavFileHelper.HEADER_SIZE + chunk.pcmLengthBytes,
                    chunk.file.length()
                )
                assertEquals("RIFF header missing", "RIFF", String(chunk.file.readBytes().copyOfRange(0, 4)))
                sumPcm += chunk.pcmLengthBytes
                expectedOffset += chunk.pcmLengthBytes
            }
            assertEquals("Zero dropped or duplicated PCM bytes", pcmBytes, sumPcm)

            // First cut should land inside the 88s..89s silence window
            val firstCutSec = chunks.first().durationSeconds
            assertTrue(
                "Expected silence-aware cut inside 88s..89s, got ${firstCutSec}s",
                firstCutSec in 87.9..89.1
            )

            WavAudioChunker.cleanupChunkFiles(chunks, wavFile)
            assertTrue("Source WAV preserved by cleanupChunkFiles", wavFile.exists())
            chunks.forEach { assertFalse("Temp chunk deleted", it.file.exists()) }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun wavFileHelper_finalizeHeaderEnforcesEvenPcmAlignmentAndAccurateDuration() {
        val tempFile = File.createTempFile("unaligned", ".wav")
        try {
            // Write 44-byte placeholder + 32,001 bytes (odd length!)
            val oddPcmLen = WavFileHelper.BYTES_PER_SECOND + 1
            tempFile.writeBytes(WavFileHelper.buildHeader(0L) + ByteArray(oddPcmLen))

            WavFileHelper.finalizeHeader(tempFile)

            val expectedAlignedPcm = WavFileHelper.BYTES_PER_SECOND.toLong()
            assertEquals(WavFileHelper.HEADER_SIZE + expectedAlignedPcm, tempFile.length())
            assertEquals(1.0, WavFileHelper.durationSecondsOf(tempFile), 0.001)

            // Verify RIFF data chunk size field at offset 40..43 (little-endian)
            val bytes = tempFile.readBytes()
            val dataSize = ByteBuffer.wrap(bytes, 40, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong()
            assertEquals(expectedAlignedPcm, dataSize)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun voskModelManager_rejectsCorruptedOrIncompleteModelDirectories() {
        val root = Files.createTempDirectory("vosk_validate").toFile()
        try {
            // Empty dir
            assertFalse(VoskModelManager.hasValidModelStructure(root))

            // am/ with wrong file (missing final.mdl) + conf/ + graph/
            val am = File(root, "am").apply { mkdirs() }
            val conf = File(root, "conf").apply { mkdirs() }
            val graph = File(root, "graph").apply { mkdirs() }
            File(am, "other.bin").writeBytes(byteArrayOf(1))
            File(conf, "mfcc.conf").writeText("freq=16000")
            File(graph, "Gr.fst").writeBytes(byteArrayOf(1))
            assertFalse("Missing am/final.mdl must fail", VoskModelManager.hasValidModelStructure(root))

            // Zero-byte final.mdl must fail
            val finalMdl = File(am, "final.mdl").apply { writeBytes(ByteArray(0)) }
            assertFalse("Empty final.mdl must fail", VoskModelManager.hasValidModelStructure(root))

            // Valid final.mdl + empty conf/ must fail
            finalMdl.writeBytes(byteArrayOf(1, 2, 3))
            File(conf, "mfcc.conf").delete()
            assertFalse("Empty conf/ must fail", VoskModelManager.hasValidModelStructure(root))

            // Valid final.mdl + conf/ + neither graph/ nor ivector/ must fail
            File(conf, "mfcc.conf").writeText("freq=16000")
            graph.deleteRecursively()
            assertFalse("Missing graph/ and ivector/ must fail", VoskModelManager.hasValidModelStructure(root))

            // Adding ivector/ makes it valid
            val ivector = File(root, "ivector").apply { mkdirs() }
            File(ivector, "final.ie").writeBytes(byteArrayOf(9))
            assertTrue("Complete structure with ivector/ must pass", VoskModelManager.hasValidModelStructure(root))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun ditfaRedactSecrets_stripsApiKeyTokensFromErrorsAndCredits() {
        val leaked = "HTTP error with Bearer sk-dp-abc123_XYZ-999 rejected"
        val sanitized = DitfaOnlineSpeechEngine.redactSecrets(leaked)
        assertFalse(sanitized.contains("sk-dp-"))
        assertTrue(sanitized.contains("[کلید مخفی]"))

        val creditsSanitized = DitfaOnlineSpeechEngine.formatCreditsResponse(
            """{"note":"key sk-dp-secret_token_42 invalid"}"""
        )
        assertFalse(creditsSanitized.contains("sk-dp-secret_token_42"))
    }

    @Test
    fun ditfaDurationGuard_rejectsFractionalOverflowOver120Seconds() = runTest {
        prefs.setOnlineAudioConsent(true)
        prefs.saveDitfaToken("sk-dp-test-only")
        networkFlow.value = NetworkStatus(ConnectivityState.ONLINE_UNMETERED)

        val ditfa = DitfaOnlineSpeechEngine(fakeNetwork, prefs)
        val wav1205 = File(context.cacheDir, "over_120_5s.wav")
        try {
            // 120.5 seconds = 3,856,000 bytes (previously truncated to int 120 and bypassed!)
            val pcmLen = (120.5 * WavFileHelper.BYTES_PER_SECOND).toLong()
            writeSyntheticWav(wav1205, pcmLen)

            val res = ditfa.transcribeWavFile(wav1205)
            assertTrue("120.5s audio MUST be rejected by float duration guard", res.isFailure)
            assertTrue(res.exceptionOrNull()?.message?.contains("۲ دقیقه") == true)
        } finally {
            wav1205.delete()
        }
    }

    @Test
    fun voskEngine_acceptPcmAndReleaseAreSafeWhenCalledRepeatedlyWithoutModel() = runTest {
        val manager = VoskModelManager(context)
        val engine = VoskOfflineSpeechEngine(manager)

        // Calling acceptPcmChunk with odd length or no active recognizer must never throw
        engine.acceptPcmChunk(ByteArray(3), 3)
        engine.acceptPcmChunk(ByteArray(1024), 0)
        engine.cancel()
        engine.releaseResources()
        engine.releaseResources()
    }

    @Test
    fun audioCaptureEngine_clearCachedRecordingsDeletesOrphanedFilesAndChunks() {
        val capture = AudioCaptureEngine(context)
        val recDir = File(context.cacheDir, "voice_recordings").apply { mkdirs() }
        val chunkDir = capture.getChunksDirectory()
        val orphanWav = File(recDir, "orphan.wav").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val orphanChunk = File(chunkDir, "orphan_chunk.wav").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        capture.clearCachedRecordings()

        assertFalse("Orphaned recording must be deleted", orphanWav.exists())
        assertFalse("Orphaned chunk must be deleted", orphanChunk.exists())
    }

    private fun writeSyntheticWav(target: File, pcmBytes: Long) {
        target.writeBytes(WavFileHelper.buildHeader(pcmBytes) + ByteArray(pcmBytes.toInt()))
    }
}
