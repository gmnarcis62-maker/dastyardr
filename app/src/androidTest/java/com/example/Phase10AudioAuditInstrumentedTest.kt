package com.example

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.security.EncryptedAudioStore
import com.example.core.security.KeySecurityTier
import com.example.core.security.KeystoreCryptoManager
import com.example.core.security.SecureFileUtils
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID

/**
 * Phase 10 real-device Android Instrumentation audit tests:
 * - Verifies KeyInfo / TEE / StrongBox reporting via KeystoreCryptoManager.inspectHardwareSecurity()
 * - Verifies real AndroidKeyStore behavior after alias deletion without affecting other aliases
 * - Verifies authenticated END_MARKER truncation rejection on real device crypto provider
 *
 * COMPILED ONLY in headless CI environments; execute on a physical device via:
 *   `./gradlew :app:connectedDebugAndroidTest`
 */
@RunWith(AndroidJUnit4::class)
class Phase10AudioAuditInstrumentedTest {

    private lateinit var context: Context
    private lateinit var workDir: File
    private lateinit var audioAlias: String
    private lateinit var siblingAlias: String

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString().take(8)
        workDir = File(context.noBackupFilesDir, "p10_audit_$id").apply { mkdirs() }
        audioAlias = "p10_audio_$id"
        siblingAlias = "p10_sibling_$id"
    }

    @After
    fun tearDown() {
        SecureFileUtils.wipeDirectoryContents(workDir)
        workDir.delete()
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(audioAlias)) ks.deleteEntry(audioAlias)
            if (ks.containsAlias(siblingAlias)) ks.deleteEntry(siblingAlias)
        }
    }

    @Test
    fun realKeystore_reportsHardwareTier_andIsolatesDeletedAudioAlias() {
        val audioKeyMgr = KeystoreCryptoManager(audioAlias)
        val siblingKeyMgr = KeystoreCryptoManager(siblingAlias)

        audioKeyMgr.getOrCreateSecretKey()
        val siblingCipher = siblingKeyMgr.encrypt("keep-safe")

        val report = audioKeyMgr.inspectHardwareSecurity(context)
        assertTrue(report.keystoreAccessible)
        assertTrue(report.keyExists)
        assertTrue(
            report.securityTier in listOf(
                KeySecurityTier.STRONGBOX,
                KeySecurityTier.TRUSTED_ENVIRONMENT,
                KeySecurityTier.SOFTWARE,
                KeySecurityTier.UNKNOWN
            )
        )

        // Delete ONLY the audio key alias and confirm sibling key remains intact
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.deleteEntry(audioAlias)
        val afterDelete = audioKeyMgr.inspectHardwareSecurity(context)
        assertTrue(afterDelete.keystoreAccessible)
        assertFalse(afterDelete.keyExists)

        assertTrue(siblingKeyMgr.decrypt(siblingCipher) == "keep-safe")
    }

    @Test
    fun realKeystore_daeaV1_rejectsForgedEndMarkerTruncation() {
        val keyMgr = KeystoreCryptoManager(audioAlias)
        val store = EncryptedAudioStore { keyMgr.getOrCreateSecretKey() }
        val plain = ByteArray(140 * 1024).also { SecureRandom().nextBytes(it) }
        val src = File(workDir, "sample.wav").apply { writeBytes(plain) }
        val enc = File(workDir, "sample.enc")
        assertTrue(store.encryptFile(src, enc).isSuccess)

        // Truncate after magic + first ~100 bytes and append bare 0xFFFFFFFF
        val raw = enc.readBytes()
        val forged = File(workDir, "forged.enc")
        DataOutputStream(forged.outputStream()).use { out ->
            out.write(raw, 0, minOf(raw.size - 32, 1024))
            out.writeInt(-1)
        }
        assertTrue(store.decryptToByteArray(forged).isFailure)
        assertTrue(store.decryptFile(forged, File(workDir, "bad.wav")).isFailure)
    }
}
