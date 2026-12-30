package com.example

import android.content.Context
import android.os.Bundle as OsBundle
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.backup.AndroidBackupDatabaseBridge
import com.example.core.backup.BackupAttemptGuard
import com.example.core.backup.BackupCryptoEngine
import com.example.core.backup.BackupErrorCode
import com.example.core.backup.BackupFormatConstants
import com.example.core.backup.BackupFormatException
import com.example.core.backup.BackupSettingsPayload
import com.example.core.backup.EncryptedBackupManager
import com.example.core.security.DatabaseKeyManager
import com.example.core.security.DatabaseKeyStatus
import com.example.core.security.KeystoreCryptoManager
import com.example.core.security.SecureFileUtils
import com.example.data.local.DoctorAssistantDatabase
import com.example.data.local.entity.BiologicalSex
import com.example.data.local.entity.PatientEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID

/**
 * Phase 8 real-device Android Instrumentation validation tests.
 * Reports actual hardware Keystore status (`KeyInfo.isInsideSecureHardware`, TEE vs StrongBox)
 * and real on-device 600,000-iteration PBKDF2-HMAC-SHA256 timing via Instrumentation status bundle.
 *
 * Execute on a real phone/emulator with:
 *   `./gradlew :app:connectedDebugAndroidTest`
 * or via adb after installing both APKs:
 *   `adb shell am instrument -w -r com.aistudio.doctorassistant.qvxkmp.test/androidx.test.runner.AndroidJUnitRunner`
 */
@RunWith(AndroidJUnit4::class)
class Phase8DeviceValidationInstrumentedTest {

    private lateinit var context: Context
    private lateinit var runId: String
    private lateinit var workDir: File
    private lateinit var dbFile: File
    private lateinit var alias: String

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        runId = UUID.randomUUID().toString().take(8)
        workDir = File(context.noBackupFilesDir, "phase8_dev_$runId").apply { mkdirs() }
        dbFile = context.getDatabasePath("phase8_dev_db_$runId.db")
        alias = "phase8_ks_$runId"
    }

    @After
    fun tearDown() {
        listOf("-wal", "-shm", "-journal", ".restore_tmp", ".rollback").forEach { suffix ->
            SecureFileUtils.secureDelete(File("${dbFile.absolutePath}$suffix"))
        }
        SecureFileUtils.secureDelete(dbFile)
        SecureFileUtils.wipeDirectoryContents(workDir)
        workDir.delete()
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        }
    }

    @Test
    fun realHardwareKeystoreReport_andOnDevicePbkdf2_600k_timing() {
        val mgr = KeystoreCryptoManager(alias)
        // Ensure key exists so KeyInfo reflects the real generated key attributes
        mgr.getOrCreateSecretKey()
        val report = mgr.inspectHardwareSecurity(context)

        assertTrue("AndroidKeyStore must be accessible on device", report.keystoreAccessible)
        assertTrue("Generated key must exist in Keystore", report.keyExists)

        val payload = File(workDir, "timing.bin")
        payload.writeBytes(ByteArray(128 * 1024).also { SecureRandom().nextBytes(it) })
        val crypto = BackupCryptoEngine(
            defaultKdfIterations = BackupFormatConstants.DEFAULT_KDF_ITERATIONS
        )
        val pwd = "دکتر\u200Cرضایی ۱۴۰۵ مطب\u200Cامن!".toCharArray()
        val out = ByteArrayOutputStream()
        val t0 = System.nanoTime()
        crypto.encryptPayloadToStream(
            plainPayloadFile = payload,
            outputStream = out,
            passwordChars = pwd.copyOf(),
            schemaVersion = 2,
            createdAtEpochMs = System.currentTimeMillis(),
            createdDateJalali = "1405-10-08"
        )
        val encryptMs = (System.nanoTime() - t0) / 1_000_000L

        val decFile = File(workDir, "timing_dec.bin")
        val t1 = System.nanoTime()
        crypto.decryptStreamToPayload(
            inputStream = ByteArrayInputStream(out.toByteArray()),
            destPlainPayloadFile = decFile,
            passwordChars = pwd.copyOf()
        )
        val decryptMs = (System.nanoTime() - t1) / 1_000_000L

        val status = OsBundle().apply {
            putString("keystore_security_tier", report.securityTier.name)
            putBoolean("keystore_inside_secure_hardware", report.isInsideSecureHardware)
            putBoolean("device_supports_strongbox", report.deviceSupportsStrongBox)
            putLong("pbkdf2_600k_encrypt_ms", encryptMs)
            putLong("pbkdf2_600k_decrypt_ms", decryptMs)
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status)
        assertEquals(payload.length(), decFile.length())
    }

    @Test
    fun realSqlCipher_midSwapPowerLossRecovery_preservesOriginalPatients() = runBlocking {
        System.loadLibrary("sqlcipher")
        val vault = KeystoreCryptoManager(alias)
        val keyMgr = DatabaseKeyManager(workDir, vault, { dbFile })
        val pass = (keyMgr.obtainDatabaseKey() as DatabaseKeyStatus.Ready).passphraseBytes

        val db = Room.databaseBuilder(context, DoctorAssistantDatabase::class.java, dbFile.name)
            .openHelperFactory(SupportOpenHelperFactory(pass.copyOf(), null, true))
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(DoctorAssistantDatabase.MIGRATION_1_2)
            .build()
        try {
            db.patientDao().insert(
                PatientEntity(
                    fileCode = "P-P8-001",
                    fullName = "حسین علوی",
                    phoneNumber = "09120009988",
                    birthDateJalali = "1365-03-14",
                    sex = BiologicalSex.MALE
                )
            )
        } finally {
            db.close()
        }

        // Simulate power loss mid-swap: live DB moved to .rollback, target deleted, state = SWAPPING
        val rollback = File(dbFile.parentFile, "${dbFile.name}.rollback")
        val stateFile = File(workDir, EncryptedBackupManager.RESTORE_STATE_FILE_NAME)
        dbFile.copyTo(rollback, overwrite = true)
        dbFile.delete()
        stateFile.writeText(EncryptedBackupManager.RESTORE_STATE_SWAPPING)

        val manager = EncryptedBackupManager(
            noBackupDir = workDir,
            encryptedDbFileProvider = { dbFile },
            databaseKeyManager = keyMgr,
            bridge = AndroidBackupDatabaseBridge(activeDbProvider = { null }),
            exportSettings = { BackupSettingsPayload() },
            importSettings = {},
            closeActiveDatabase = {},
            reopenAndVerifyDatabase = { true }
        )
        assertTrue(manager.recoverInterruptedRestoreIfNeeded())
        assertTrue(dbFile.exists())
        assertFalse(rollback.exists())
        assertFalse(stateFile.exists())

        val reopened = Room.databaseBuilder(context, DoctorAssistantDatabase::class.java, dbFile.name)
            .openHelperFactory(SupportOpenHelperFactory(pass, null, true))
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(DoctorAssistantDatabase.MIGRATION_1_2)
            .build()
        try {
            val patients = reopened.patientDao().observeAll().first()
            assertEquals(1, patients.size)
            assertEquals("حسین علوی", patients.first().fullName)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun realDevice_chunkReorderAndAttemptGuardPersistence_verified() {
        val payload = File(workDir, "multi.bin")
        payload.writeBytes(ByteArray(150 * 1024).also { SecureRandom().nextBytes(it) })
        val crypto = BackupCryptoEngine(defaultKdfIterations = 100_000, defaultChunkSizeBytes = 64 * 1024)
        val out = ByteArrayOutputStream()
        val pwd = "DeviceChunk#1405!".toCharArray()
        val header = crypto.encryptPayloadToStream(
            payload, out, pwd.copyOf(), 2, System.currentTimeMillis(), "1405-10-08"
        )
        val raw = out.toByteArray()
        val headerLen = ByteBuffer.wrap(raw, 6, 4).int
        val start = 10 + headerLen
        val c0Len = ByteBuffer.wrap(raw, start, 4).int
        val c0 = raw.copyOfRange(start, start + 4 + c0Len)
        val c1Len = ByteBuffer.wrap(raw, start + 4 + c0Len, 4).int
        val c1 = raw.copyOfRange(start + 4 + c0Len, start + 4 + c0Len + 4 + c1Len)
        val rest = raw.copyOfRange(start + 4 + c0Len + 4 + c1Len, raw.size)

        val swapped = ByteArrayOutputStream().apply {
            write(raw, 0, start)
            write(c1)
            write(c0)
            write(rest)
        }.toByteArray()

        var code: BackupErrorCode? = null
        try {
            crypto.decryptStreamToPayload(ByteArrayInputStream(swapped), File(workDir, "bad.bin"), pwd.copyOf())
        } catch (e: BackupFormatException) {
            code = e.code
        }
        assertEquals(BackupErrorCode.WRONG_PASSWORD_OR_TAMPERED, code)

        val guardFile = File(workDir, BackupAttemptGuard.STATE_FILE_NAME)
        val g1 = BackupAttemptGuard(guardFile)
        repeat(5) { g1.recordFailure() }
        val g2 = BackupAttemptGuard(guardFile)
        assertFalse(g2.checkAllowed().allowed)
        g2.reset()
        assertTrue(g2.checkAllowed().allowed)
        assertEquals(3, header.chunkCount)
    }
}
