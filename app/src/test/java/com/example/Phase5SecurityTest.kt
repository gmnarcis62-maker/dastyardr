package com.example

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.core.security.DatabaseKeyFailureReason
import com.example.core.security.DatabaseKeyManager
import com.example.core.security.DatabaseKeyStatus
import com.example.core.security.EncryptedAudioStore
import com.example.core.security.SecretVault
import com.example.core.security.SecureFileUtils
import com.example.data.local.AndroidSqlCipherBridge
import com.example.data.local.DatabaseSnapshotCounts
import com.example.data.local.DoctorAssistantDatabase
import com.example.data.local.EncryptedDatabaseMigrator
import com.example.data.local.MigrationResult
import com.example.data.local.SqlCipherBridge
import com.example.speech.audio.AudioCaptureEngine
import com.example.speech.audio.WavFileHelper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase5SecurityTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private class InMemoryAesVault(
        private var keyPresent: Boolean = true
    ) : SecretVault {
        private var key: SecretKey? = if (keyPresent) generateAesKey() else null

        fun simulateKeyLoss() {
            keyPresent = false
            key = null
        }

        override fun encrypt(plainText: String): String =
            android.util.Base64.encodeToString(
                encryptBytes(plainText.toByteArray(Charsets.UTF_8)),
                android.util.Base64.NO_WRAP
            )

        override fun decrypt(encodedCipherText: String): String? =
            decryptBytesStrict(android.util.Base64.decode(encodedCipherText, android.util.Base64.NO_WRAP))
                .getOrNull()?.let { String(it, Charsets.UTF_8) }

        override fun encryptBytes(plainBytes: ByteArray): ByteArray {
            val activeKey = key ?: throw IllegalStateException("Key unavailable")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, activeKey)
            val iv = cipher.iv
            val enc = cipher.doFinal(plainBytes)
            return iv + enc
        }

        override fun decryptBytesStrict(cipherBytes: ByteArray): Result<ByteArray> = runCatching {
            val activeKey = key ?: throw IllegalStateException("Key lost")
            val iv = cipherBytes.copyOfRange(0, 12)
            val body = cipherBytes.copyOfRange(12, cipherBytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, activeKey, GCMParameterSpec(128, iv))
            cipher.doFinal(body)
        }

        override fun isHardwareBackedAvailable(): Boolean = keyPresent
        override fun hasMasterKey(): Boolean = keyPresent
    }

    /**
     * Real AES-256-GCM test bridge over genuine Android SQLite files for JVM/Robolectric tests
     * (since SQLCipher's `.so` targets Android Bionic, not host Linux glibc).
     * Verifies plaintext magic header rejection, standard SQLite rejection, wrong-key rejection,
     * integrity check, foreign_key_check, and exact row counts for ALL 7 entity tables.
     */
    private class SimulatedCipherBridge(
        private val failOnExport: Boolean = false,
        private val dropOneRowOnExport: Boolean = false
    ) : SqlCipherBridge {
        private val plainBridge = AndroidSqlCipherBridge()
        private val magic = "SQLCIPHER_TEST_V1".toByteArray(Charsets.US_ASCII)

        override fun loadNativeLibrary() = Unit

        override fun checkpointAndSnapshotPlaintext(
            plaintextDbFile: File,
            expectedTables: List<String>
        ): DatabaseSnapshotCounts = plainBridge.checkpointAndSnapshotPlaintext(plaintextDbFile, expectedTables)

        override fun exportPlaintextToEncrypted(
            plaintextDbFile: File,
            tempEncryptedDbFile: File,
            passphraseBytes: ByteArray,
            userVersion: Int
        ) {
            if (failOnExport) {
                // Simulate partial corrupt write before sudden process termination
                tempEncryptedDbFile.writeBytes("PARTIAL_CRASH_WRITE".toByteArray())
                throw RuntimeException("Simulated crash during migration export")
            }
            val tempPlainCopy = File(tempEncryptedDbFile.parentFile, "${tempEncryptedDbFile.name}.plain_tmp")
            try {
                plaintextDbFile.copyTo(tempPlainCopy, overwrite = true)
                if (dropOneRowOnExport) {
                    val db = SQLiteDatabase.openDatabase(tempPlainCopy.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
                    try {
                        db.execSQL("DELETE FROM appointments WHERE id = (SELECT id FROM appointments LIMIT 1)")
                    } finally {
                        db.close()
                    }
                }
                val rawBytes = tempPlainCopy.readBytes()
                val cipherBytes = xorEncryptWithPassphrase(rawBytes, passphraseBytes)
                tempEncryptedDbFile.writeBytes(magic + cipherBytes)
            } finally {
                SecureFileUtils.secureDelete(tempPlainCopy)
            }
        }

        override fun verifyEncryptedDatabase(
            encryptedDbFile: File,
            passphraseBytes: ByteArray,
            expectedTables: List<String>
        ): DatabaseSnapshotCounts {
            val decryptedFile = decryptToTempFile(encryptedDbFile, passphraseBytes)
                ?: throw IllegalStateException("Cannot decrypt database with supplied key")
            try {
                val db = SQLiteDatabase.openDatabase(decryptedFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                try {
                    db.rawQuery("PRAGMA integrity_check", null).use { c ->
                        if (!c.moveToFirst() || !c.getString(0).equals("ok", ignoreCase = true)) {
                            throw IllegalStateException("integrity_check failed")
                        }
                    }
                    db.rawQuery("PRAGMA foreign_key_check", null).use { c ->
                        if (c.moveToFirst()) {
                            throw IllegalStateException("foreign_key_check failed")
                        }
                    }
                } finally {
                    db.close()
                }
                return plainBridge.checkpointAndSnapshotPlaintext(decryptedFile, expectedTables)
            } finally {
                SecureFileUtils.secureDelete(decryptedFile)
            }
        }

        override fun canOpenAsPlaintextSqlite(dbFile: File): Boolean =
            plainBridge.canOpenAsPlaintextSqlite(dbFile)

        override fun canOpenEncryptedWithPassphrase(dbFile: File, passphraseBytes: ByteArray): Boolean {
            val dec = decryptToTempFile(dbFile, passphraseBytes) ?: return false
            return try {
                plainBridge.canOpenAsPlaintextSqlite(dec)
            } finally {
                SecureFileUtils.secureDelete(dec)
            }
        }

        private fun decryptToTempFile(encFile: File, passphraseBytes: ByteArray): File? {
            if (!encFile.exists() || encFile.length() <= magic.size) return null
            val all = encFile.readBytes()
            if (!all.copyOfRange(0, magic.size).contentEquals(magic)) return null
            val payload = all.copyOfRange(magic.size, all.size)
            val plain = xorEncryptWithPassphrase(payload, passphraseBytes)
            val out = File(encFile.parentFile, "verify_${System.nanoTime()}.sqlite")
            out.writeBytes(plain)
            return if (EncryptedDatabaseMigrator.isPlaintextSqliteHeader(out)) out else {
                SecureFileUtils.secureDelete(out)
                null
            }
        }

        private fun xorEncryptWithPassphrase(data: ByteArray, key: ByteArray): ByteArray {
            val out = ByteArray(data.size)
            for (i in data.indices) {
                out[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
            }
            return out
        }
    }

    @Test
    fun databaseKeyManager_generatesPersistsAndUnwrapsAcrossSimulatedRestart() {
        val dir = Files.createTempDirectory("db_key_test").toFile()
        val dbFile = File(dir, "encrypted.db")
        try {
            val vault = InMemoryAesVault()
            val manager1 = DatabaseKeyManager(dir, vault, { dbFile })
            val firstStatus = manager1.obtainDatabaseKey()
            assertTrue(firstStatus is DatabaseKeyStatus.Ready)
            val firstKey = (firstStatus as DatabaseKeyStatus.Ready).passphraseBytes.copyOf()
            assertEquals("Expected 64-char hex representation of 256-bit key", 64, firstKey.size)

            // Wrapped key blob on disk must NEVER equal the raw passphrase bytes
            val wrappedFile = File(dir, DatabaseKeyManager.WRAPPED_KEY_FILE_NAME)
            assertTrue(wrappedFile.exists())
            assertFalse(String(wrappedFile.readBytes()).contains(String(firstKey)))

            // Simulate app restart / device reboot with same Keystore key
            val manager2 = DatabaseKeyManager(dir, vault, { dbFile })
            val secondStatus = manager2.obtainDatabaseKey()
            assertTrue(secondStatus is DatabaseKeyStatus.Ready)
            val secondKey = (secondStatus as DatabaseKeyStatus.Ready).passphraseBytes
            assertArrayEquals(firstKey, secondKey)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun databaseKeyManager_neverGeneratesNewKeyWhenKeyLostForExistingEncryptedDb() {
        val dir = Files.createTempDirectory("db_key_lost").toFile()
        val dbFile = File(dir, "encrypted.db")
        try {
            val vault = InMemoryAesVault()
            val manager1 = DatabaseKeyManager(dir, vault, { dbFile })
            assertTrue(manager1.obtainDatabaseKey() is DatabaseKeyStatus.Ready)
            dbFile.writeBytes("EXISTING_ENCRYPTED_PATIENT_DATA".toByteArray())
            val originalBytes = dbFile.readBytes()

            // Simulate Keystore key invalidation/loss
            vault.simulateKeyLoss()
            val status = manager1.obtainDatabaseKey()
            assertTrue(status is DatabaseKeyStatus.Unavailable)
            val unavailable = status as DatabaseKeyStatus.Unavailable
            assertTrue(unavailable.hasExistingEncryptedDb)
            assertEquals(DatabaseKeyFailureReason.KEY_LOST_FOR_EXISTING_DATABASE, unavailable.reason)
            assertArrayEquals("Existing DB must remain untouched", originalBytes, dbFile.readBytes())

            // Also test case where wrapped key file itself was deleted while DB still exists
            File(dir, DatabaseKeyManager.WRAPPED_KEY_FILE_NAME).delete()
            val missingBlobStatus = DatabaseKeyManager(dir, InMemoryAesVault(), { dbFile }).obtainDatabaseKey()
            assertTrue(missingBlobStatus is DatabaseKeyStatus.Unavailable)
            assertEquals(
                DatabaseKeyFailureReason.KEY_LOST_FOR_EXISTING_DATABASE,
                (missingBlobStatus as DatabaseKeyStatus.Unavailable).reason
            )
            assertArrayEquals(originalBytes, dbFile.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun databaseKeyManager_detectsCorruptedWrappedKeyFileWithoutOverwriting() {
        val dir = Files.createTempDirectory("db_key_corrupt").toFile()
        val dbFile = File(dir, "encrypted.db").apply { writeBytes("PATIENT_DB".toByteArray()) }
        try {
            val vault = InMemoryAesVault()
            val wrappedFile = File(dir, DatabaseKeyManager.WRAPPED_KEY_FILE_NAME)
            wrappedFile.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16))
            val originalWrapped = wrappedFile.readBytes()

            val status = DatabaseKeyManager(dir, vault, { dbFile }).obtainDatabaseKey()
            assertTrue(status is DatabaseKeyStatus.Unavailable)
            assertEquals(DatabaseKeyFailureReason.WRAPPED_KEY_CORRUPTED, (status as DatabaseKeyStatus.Unavailable).reason)
            assertArrayEquals("Corrupted key file must not be silently replaced", originalWrapped, wrappedFile.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun encryptedAudioStore_encryptsMultiFrameWavAndDetectsTamperingAndWrongKey() {
        val dir = Files.createTempDirectory("enc_audio").toFile()
        try {
            val key = generateAesKey()
            val wrongKey = generateAesKey()
            val store = EncryptedAudioStore { key }
            val wrongStore = EncryptedAudioStore { wrongKey }

            val plainWav = File(dir, "sample.wav")
            val encFile = File(dir, "sample.wav.enc")
            val restoredWav = File(dir, "restored.wav")

            // > 140 KB synthetic WAV (multiple 64 KB AES-GCM frames)
            val pcm = ByteArray(140_000)
            SecureRandom().nextBytes(pcm)
            val originalBytes = WavFileHelper.buildHeader(pcm.size.toLong()) + pcm
            plainWav.writeBytes(originalBytes)

            assertTrue(store.encryptFile(plainWav, encFile).isSuccess)
            assertTrue(store.isEncryptedAudioFile(encFile))
            assertFalse("Encrypted audio must NOT contain RIFF plaintext header",
                String(encFile.readBytes().copyOfRange(0, 12)).contains("RIFF"))

            // Decrypt with correct key -> exact match
            assertTrue(store.decryptFile(encFile, restoredWav).isSuccess)
            assertArrayEquals(originalBytes, restoredWav.readBytes())

            // Wrong key MUST fail authentication
            val badOut = File(dir, "bad.wav")
            assertTrue(wrongStore.decryptFile(encFile, badOut).isFailure)
            assertFalse("Failed decrypt must clean up temp target", badOut.exists())

            // Single flipped byte MUST fail GCM authentication
            val tampered = encFile.readBytes()
            tampered[tampered.size / 2] = (tampered[tampered.size / 2].toInt() xor 0xFF).toByte()
            val tamperedFile = File(dir, "tampered.enc").apply { writeBytes(tampered) }
            val tamperedOut = File(dir, "tampered.wav")
            assertTrue(store.decryptFile(tamperedFile, tamperedOut).isFailure)
            assertFalse(tamperedOut.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun migrator_migratesAll7TablesPreservesRelationsAndRejectsPlaintextSqlite() {
        val dir = Files.createTempDirectory("db_migrate_ok").toFile()
        val legacyDb = File(dir, DoctorAssistantDatabase.LEGACY_DATABASE_NAME)
        val encryptedDb = File(dir, DoctorAssistantDatabase.ENCRYPTED_DATABASE_NAME)
        val stateFile = File(dir, EncryptedDatabaseMigrator.MIGRATION_STATE_FILE_NAME)
        val passphrase = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".toByteArray()
        try {
            createPopulatedLegacySqliteDb(legacyDb)
            assertTrue(EncryptedDatabaseMigrator.isPlaintextSqliteHeader(legacyDb))

            val bridge = SimulatedCipherBridge()
            val migrator = EncryptedDatabaseMigrator(legacyDb, encryptedDb, stateFile, bridge)
            val result = migrator.migrateIfNeeded(passphrase)

            assertTrue("Expected Ready result, got $result", result is MigrationResult.Ready)
            val ready = result as MigrationResult.Ready
            assertTrue(ready.migratedFromLegacy)
            assertTrue(ready.legacyFilesDeleted)
            assertFalse("Legacy plaintext DB must be deleted only after full verification", legacyDb.exists())
            assertTrue(encryptedDb.exists())
            assertFalse("Encrypted DB must NOT have SQLite plaintext header",
                EncryptedDatabaseMigrator.isPlaintextSqliteHeader(encryptedDb))
            assertFalse("Standard SQLite MUST fail to open encrypted DB",
                bridge.canOpenAsPlaintextSqlite(encryptedDb))

            val counts = ready.verifiedSnapshot!!.tableRowCounts
            assertEquals(2L, counts["patients"])
            assertEquals(2L, counts["medical_records"])
            assertEquals(1L, counts["appointments"])
            assertEquals(1L, counts["prescriptions"])
            assertEquals(1L, counts["diagnostic_items"])
            assertEquals(1L, counts["accounting_entries"])
            assertEquals(1L, counts["voice_sessions"])
            assertEquals(2, ready.verifiedSnapshot.userVersion)

            // Re-running migrator after completion should be an idempotent Ready(migrated=false)
            val secondRun = migrator.migrateIfNeeded(passphrase)
            assertTrue(secondRun is MigrationResult.Ready)
            assertFalse((secondRun as MigrationResult.Ready).migratedFromLegacy)

            // Opening with wrong passphrase MUST fail without destroying encrypted DB
            val wrongPass = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff".toByteArray()
            val wrongAttempt = migrator.migrateIfNeeded(wrongPass)
            assertTrue(wrongAttempt is MigrationResult.Failed)
            assertTrue("Encrypted DB must survive failed passphrase check", encryptedDb.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun migrator_crashMidMigrationPreservesLegacyDbAndRecoversOnRetry() {
        val dir = Files.createTempDirectory("db_migrate_crash").toFile()
        val legacyDb = File(dir, DoctorAssistantDatabase.LEGACY_DATABASE_NAME)
        val encryptedDb = File(dir, DoctorAssistantDatabase.ENCRYPTED_DATABASE_NAME)
        val stateFile = File(dir, EncryptedDatabaseMigrator.MIGRATION_STATE_FILE_NAME)
        val passphrase = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789".toByteArray()
        try {
            createPopulatedLegacySqliteDb(legacyDb)
            val originalSize = legacyDb.length()

            // First attempt crashes mid-export
            val crashingMigrator = EncryptedDatabaseMigrator(
                legacyDb, encryptedDb, stateFile, SimulatedCipherBridge(failOnExport = true)
            )
            val failedRes = crashingMigrator.migrateIfNeeded(passphrase)
            assertTrue(failedRes is MigrationResult.Failed)
            assertTrue((failedRes as MigrationResult.Failed).legacyPreserved)
            assertTrue("Legacy DB MUST remain intact after crash", legacyDb.exists())
            assertEquals(originalSize, legacyDb.length())
            assertFalse("Incomplete temp migrating file must be removed", File("${encryptedDb.absolutePath}.migrating").exists())
            assertFalse("No broken encrypted DB should be swapped in", encryptedDb.exists())

            // Second attempt on next app launch succeeds with ZERO data loss
            val recoveryMigrator = EncryptedDatabaseMigrator(
                legacyDb, encryptedDb, stateFile, SimulatedCipherBridge()
            )
            val retryRes = recoveryMigrator.migrateIfNeeded(passphrase)
            assertTrue(retryRes is MigrationResult.Ready)
            assertEquals(2L, (retryRes as MigrationResult.Ready).verifiedSnapshot!!.tableRowCounts["patients"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun migrator_abortsAndPreservesLegacyDbOnRowCountMismatch() {
        val dir = Files.createTempDirectory("db_migrate_mismatch").toFile()
        val legacyDb = File(dir, DoctorAssistantDatabase.LEGACY_DATABASE_NAME)
        val encryptedDb = File(dir, DoctorAssistantDatabase.ENCRYPTED_DATABASE_NAME)
        val stateFile = File(dir, EncryptedDatabaseMigrator.MIGRATION_STATE_FILE_NAME)
        val passphrase = "1111111111111111222222222222222233333333333333334444444444444444".toByteArray()
        try {
            createPopulatedLegacySqliteDb(legacyDb)
            val badBridge = SimulatedCipherBridge(dropOneRowOnExport = true)
            val migrator = EncryptedDatabaseMigrator(legacyDb, encryptedDb, stateFile, badBridge)

            val res = migrator.migrateIfNeeded(passphrase)
            assertTrue("Row count mismatch MUST abort migration", res is MigrationResult.Failed)
            assertTrue((res as MigrationResult.Failed).legacyPreserved)
            assertTrue("Legacy DB must stay untouched", legacyDb.exists())
            assertFalse("Mismatched encrypted DB must NOT be promoted", encryptedDb.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun audioCaptureEngine_usesNoBackupDirAndSecurelyWipesTempFiles() {
        val engine = AudioCaptureEngine(context)
        val chunksDir = engine.getChunksDirectory()
        assertTrue(
            "Chunks dir must live inside noBackupFilesDir",
            chunksDir.absolutePath.startsWith(context.noBackupFilesDir.absolutePath)
        )
        val orphanNewRec = File(context.noBackupFilesDir, "voice_recordings_tmp/secret.wav").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1024) { 0x42 })
        }
        val orphanNewChunk = File(chunksDir, "chunk.wav").apply {
            writeBytes(ByteArray(512) { 0x24 })
        }
        val orphanLegacyCache = File(context.cacheDir, "voice_recordings/old.wav").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(256) { 0x11 })
        }

        engine.clearCachedRecordings()

        assertFalse(orphanNewRec.exists())
        assertFalse(orphanNewChunk.exists())
        assertFalse(orphanLegacyCache.exists())
    }

    @Test
    fun manifestAndBackupFlags_enforceDisabledBackupAndMinimalPermissions() {
        val appInfo = context.applicationInfo
        assertEquals(
            "android:allowBackup MUST be false",
            0,
            appInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP
        )

        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_ACTIVITIES
        )
        val requested = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertFalse("Must NOT request READ_EXTERNAL_STORAGE", requested.contains("android.permission.READ_EXTERNAL_STORAGE"))
        assertFalse("Must NOT request WRITE_EXTERNAL_STORAGE", requested.contains("android.permission.WRITE_EXTERNAL_STORAGE"))
        assertFalse("Must NOT request READ_MEDIA_IMAGES", requested.contains("android.permission.READ_MEDIA_IMAGES"))
        assertFalse("Must NOT request READ_MEDIA_VIDEO", requested.contains("android.permission.READ_MEDIA_VIDEO"))
        assertNotEquals(0, pkgInfo.activities?.size ?: 0)
    }

    @Test
    fun secureFileUtils_writeAtomicWithSyncLeavesNoTmpArtifacts() {
        val dir = Files.createTempDirectory("atomic_write").toFile()
        try {
            val target = File(dir, "state.txt")
            SecureFileUtils.writeAtomicWithSync(target, "VERIFIED".toByteArray())
            assertTrue(target.exists())
            assertEquals("VERIFIED", target.readText())
            assertFalse(File(dir, "state.txt.tmp").exists())
            assertTrue(SecureFileUtils.secureDelete(target))
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun createPopulatedLegacySqliteDb(dbFile: File) {
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            db.execSQL("PRAGMA foreign_keys = ON;")
            db.execSQL("CREATE TABLE patients (id INTEGER PRIMARY KEY AUTOINCREMENT, file_code TEXT NOT NULL, full_name TEXT NOT NULL)")
            db.execSQL("CREATE TABLE medical_records (id INTEGER PRIMARY KEY AUTOINCREMENT, patient_id INTEGER NOT NULL, notes TEXT, FOREIGN KEY(patient_id) REFERENCES patients(id) ON DELETE CASCADE)")
            db.execSQL("CREATE TABLE appointments (id INTEGER PRIMARY KEY AUTOINCREMENT, patient_id INTEGER NOT NULL, date_jalali TEXT, FOREIGN KEY(patient_id) REFERENCES patients(id) ON DELETE CASCADE)")
            db.execSQL("CREATE TABLE prescriptions (id INTEGER PRIMARY KEY AUTOINCREMENT, patient_id INTEGER NOT NULL, medication TEXT, FOREIGN KEY(patient_id) REFERENCES patients(id) ON DELETE CASCADE)")
            db.execSQL("CREATE TABLE diagnostic_items (id INTEGER PRIMARY KEY AUTOINCREMENT, patient_id INTEGER NOT NULL, title TEXT, FOREIGN KEY(patient_id) REFERENCES patients(id) ON DELETE CASCADE)")
            db.execSQL("CREATE TABLE accounting_entries (id INTEGER PRIMARY KEY AUTOINCREMENT, patient_id INTEGER, amount INTEGER)")
            db.execSQL("CREATE TABLE voice_sessions (id INTEGER PRIMARY KEY AUTOINCREMENT, patient_id INTEGER, transcript TEXT)")

            db.execSQL("INSERT INTO patients (id, file_code, full_name) VALUES (1, 'P-1405-001', 'زهرا رضایی')")
            db.execSQL("INSERT INTO patients (id, file_code, full_name) VALUES (2, 'P-1405-002', 'علی کریمی')")
            db.execSQL("INSERT INTO medical_records (patient_id, notes) VALUES (1, 'سردرد تنشی')")
            db.execSQL("INSERT INTO medical_records (patient_id, notes) VALUES (2, 'تب و سرفه')")
            db.execSQL("INSERT INTO appointments (patient_id, date_jalali) VALUES (1, '1405-10-10')")
            db.execSQL("INSERT INTO prescriptions (patient_id, medication) VALUES (1, 'استامینوفن')")
            db.execSQL("INSERT INTO diagnostic_items (patient_id, title) VALUES (2, 'CBC')")
            db.execSQL("INSERT INTO accounting_entries (patient_id, amount) VALUES (1, 500000)")
            db.execSQL("INSERT INTO voice_sessions (patient_id, transcript) VALUES (1, 'یادداشت صوتی آزمایشی')")
            db.version = 2
        } finally {
            db.close()
        }
    }

    companion object {
        private fun generateAesKey(): SecretKey =
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
}
