package com.example

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.security.EncryptedAudioStore
import com.example.core.security.KeystoreCryptoManager
import com.example.core.security.SecureFileUtils
import com.example.speech.audio.AudioCaptureEngine
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID

/**
 * Phase 9 real-device Android Instrumentation audio security tests.
 * Validates real AndroidKeyStore-backed EncryptedAudioStore (file & in-memory decrypt),
 * tamper/trailing-byte rejection, private noBackupFilesDir isolation, and orphan cleanup.
 *
 * Execute on a real phone/emulator with:
 *   `./gradlew :app:connectedDebugAndroidTest`
 */
@RunWith(AndroidJUnit4::class)
class Phase9AudioSecurityInstrumentedTest {

    private lateinit var context: Context
    private lateinit var runId: String
    private lateinit var workDir: File
    private lateinit var alias: String

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        runId = UUID.randomUUID().toString().take(8)
        workDir = File(context.noBackupFilesDir, "phase9_audio_dev_$runId").apply { mkdirs() }
        alias = "phase9_audio_ks_$runId"
    }

    @After
    fun tearDown() {
        SecureFileUtils.wipeDirectoryContents(workDir)
        workDir.delete()
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        }
    }

    @Test
    fun realAndroidKeystore_encryptedAudioStore_roundTripsAndRejectsTrailingBytes() {
        val keyMgr = KeystoreCryptoManager(alias)
        val store = EncryptedAudioStore { keyMgr.getOrCreateSecretKey() }

        val plainBytes = ByteArray(140 * 1024 + 17).also { SecureRandom().nextBytes(it) }
        val plainFile = File(workDir, "voice.wav").apply { writeBytes(plainBytes) }
        val encFile = File(workDir, "voice.wav.enc")
        val decFile = File(workDir, "voice_dec.wav")

        assertTrue(store.encryptFile(plainFile, encFile).isSuccess)
        assertTrue(store.isEncryptedAudioFile(encFile))
        assertTrue(store.decryptFile(encFile, decFile).isSuccess)
        assertArrayEquals(plainBytes, decFile.readBytes())

        val memRes = store.decryptToByteArray(encFile)
        assertTrue(memRes.isSuccess)
        val memBytes = memRes.getOrThrow()
        try {
            assertArrayEquals(plainBytes, memBytes)
        } finally {
            SecureFileUtils.wipeBytes(memBytes)
        }

        // Trailing-byte injection must be rejected
        val injected = File(workDir, "injected.enc").apply {
            writeBytes(encFile.readBytes() + byteArrayOf(0x09))
        }
        assertTrue(store.decryptToByteArray(injected).isFailure)
        assertTrue(store.decryptFile(injected, File(workDir, "bad.wav")).isFailure)
    }

    @Test
    fun audioTempDirectories_arePrivateNoBackup_andPurgedOnStartup() {
        val engine = AudioCaptureEngine(context)
        val chunksDir = engine.getChunksDirectory()
        assertTrue(chunksDir.absolutePath.startsWith(context.noBackupFilesDir.absolutePath))
        assertFalse(chunksDir.absolutePath.contains("external"))

        val orphan = File(chunksDir, "crash_orphan.wav.enc").apply { writeText("DAEA") }
        engine.clearCachedRecordings()
        assertFalse(orphan.exists())
    }
}
