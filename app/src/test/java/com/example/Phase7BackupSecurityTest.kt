package com.example

import com.example.core.backup.BackupAttemptGuard
import com.example.core.backup.BackupCryptoEngine
import com.example.core.backup.BackupDatabaseBridge
import com.example.core.backup.BackupErrorCode
import com.example.core.backup.BackupFormatConstants
import com.example.core.backup.BackupFormatException
import com.example.core.backup.BackupInspectResult
import com.example.core.backup.BackupPasswordPolicy
import com.example.core.backup.BackupRestoreResult
import com.example.core.backup.BackupSettingsPayload
import com.example.core.backup.BackupCreateResult
import com.example.core.backup.EncryptedBackupManager
import com.example.core.backup.PasswordStrength
import com.example.core.backup.PasswordValidationResult
import com.example.core.security.DatabaseKeyFailureReason
import com.example.core.security.DatabaseKeyManager
import com.example.core.security.DatabaseKeyStatus
import com.example.core.security.SecretVault
import com.example.data.local.DatabaseSnapshotCounts
import com.example.data.local.EncryptedDatabaseMigrator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Repeatable JVM tests verifying the DABK v1 encrypted backup format, PBKDF2-HMAC-SHA256 +
 * AES-256-GCM cryptography, password policy, rate limiting, tamper/truncation/version attacks,
 * Zip-Slip defense, cross-device Keystore independence, and atomic rollback guarantees.
 *
 * Note: Uses a deterministic in-memory [FakeBackupDatabaseBridge] and [FakeDeviceKeyVault]
 * because native Android `libsqlcipher.so` and hardware `AndroidKeyStore` cannot run on Linux JVM.
 * Real native SQLCipher + AndroidKeyStore tests are compiled separately in `Phase7BackupInstrumentedTest`.
 */
class Phase7BackupSecurityTest {

    // Fast valid iteration count inside policy bounds [100_000..2_000_000] for crisp JVM test speed
    private val testKdfIterations = 100_000

    private val fullTableCounts = linkedMapOf(
        "accounting_entries" to 2L,
        "appointments" to 3L,
        "diagnostic_items" to 1L,
        "medical_records" to 4L,
        "patients" to 2L,
        "prescriptions" to 2L,
        "voice_sessions" to 1L
    )

    private fun newTempDir(): File = Files.createTempDirectory("phase7_backup_test_").toFile()

    private class FakeDeviceKeyVault(private val tag: String) : SecretVault {
        var available = true
        var keyPresent = true

        override fun encrypt(plainText: String): String = error("unused")
        override fun decrypt(encodedCipherText: String): String? = error("unused")
        override fun isHardwareBackedAvailable(): Boolean = available
        override fun hasMasterKey(): Boolean = keyPresent

        override fun encryptBytes(plainBytes: ByteArray): ByteArray {
            check(available && keyPresent) { "Keystore unavailable" }
            val key = SecretKeySpec(tag.padEnd(32, 'K').toByteArray().copyOf(32), "AES")
            val iv = ByteArray(12) { (it + tag.hashCode()).toByte() }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            return iv + cipher.doFinal(plainBytes)
        }

        override fun decryptBytesStrict(cipherBytes: ByteArray): Result<ByteArray> = runCatching {
            check(available && keyPresent) { "Keystore key missing" }
            val key = SecretKeySpec(tag.padEnd(32, 'K').toByteArray().copyOf(32), "AES")
            val iv = cipherBytes.copyOfRange(0, 12)
            val body = cipherBytes.copyOfRange(12, cipherBytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.doFinal(body)
        }
    }

    /**
     * Simulates an encrypted SQLCipher database file on JVM using AES-256-GCM keyed with the
     * supplied 64-byte ASCII-hex passphrase so key mismatch, plaintext rejection, and re-keying
     * behave identically to real SQLCipher.
     */
    private class FakeBackupDatabaseBridge(
        private val initialContent: String = "بیمار: زهرا رضایی | تاریخ: ۱۴۰۵/۱۰/۰۸",
        private val snapshotCounts: DatabaseSnapshotCounts = DatabaseSnapshotCounts(
            userVersion = 2,
            tableRowCounts = linkedMapOf(
                "accounting_entries" to 2L,
                "appointments" to 3L,
                "diagnostic_items" to 1L,
                "medical_records" to 4L,
                "patients" to 2L,
                "prescriptions" to 2L,
                "voice_sessions" to 1L
            )
        )
    ) : BackupDatabaseBridge {
        var failExport = false
        var failRekey = false
        var lastRestoredKeyHex: String? = null
        var lastDecodedPayload: String? = null

        override fun exportLiveEncryptedSnapshot(
            destSnapshotFile: File,
            snapshotKeyHexBytes: ByteArray,
            expectedTables: List<String>
        ): DatabaseSnapshotCounts {
            if (failExport) throw RuntimeException("Simulated export crash")
            destSnapshotFile.parentFile?.mkdirs()
            val payload = encodeEnvelope(initialContent, snapshotCounts, snapshotKeyHexBytes)
            destSnapshotFile.writeBytes(payload)
            return snapshotCounts
        }

        override fun verifyEncryptedSnapshot(
            encryptedDbFile: File,
            keyHexBytes: ByteArray,
            expectedTables: List<String>,
            maxAllowedSchemaVersion: Int
        ): DatabaseSnapshotCounts {
            val (content, counts) = decodeEnvelope(encryptedDbFile.readBytes(), keyHexBytes)
            lastDecodedPayload = content
            if (counts.userVersion > maxAllowedSchemaVersion) {
                throw BackupFormatException(BackupErrorCode.SCHEMA_VERSION_UNSUPPORTED, "unsupported")
            }
            return counts
        }

        override fun rekeyEncryptedDatabase(
            srcEncryptedFile: File,
            srcKeyHexBytes: ByteArray,
            destEncryptedFile: File,
            destKeyHexBytes: ByteArray,
            userVersion: Int
        ) {
            if (failRekey) throw RuntimeException("Simulated rekey crash")
            val (content, counts) = decodeEnvelope(srcEncryptedFile.readBytes(), srcKeyHexBytes)
            destEncryptedFile.parentFile?.mkdirs()
            destEncryptedFile.writeBytes(encodeEnvelope(content, counts.copy(userVersion = userVersion), destKeyHexBytes))
            lastRestoredKeyHex = String(destKeyHexBytes, StandardCharsets.US_ASCII)
        }

        override fun canOpenAsPlaintextSqlite(dbFile: File): Boolean =
            EncryptedDatabaseMigrator.isPlaintextSqliteHeader(dbFile)

        override fun canOpenEncryptedWithKey(dbFile: File, keyHexBytes: ByteArray): Boolean =
            runCatching { decodeEnvelope(dbFile.readBytes(), keyHexBytes) }.isSuccess

        companion object {
            fun encodeEnvelope(content: String, counts: DatabaseSnapshotCounts, keyHex: ByteArray): ByteArray {
                val key = SecretKeySpec(keyHex.copyOf(32), "AES")
                val iv = ByteArray(12) { (it * 7 + 3).toByte() }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
                val countsStr = counts.tableRowCounts.entries.joinToString(",") { "${it.key}=${it.value}" }
                val plain = "v=${counts.userVersion}|$countsStr|$content".toByteArray(StandardCharsets.UTF_8)
                return iv + cipher.doFinal(plain)
            }

            fun decodeEnvelope(raw: ByteArray, keyHex: ByteArray): Pair<String, DatabaseSnapshotCounts> {
                val key = SecretKeySpec(keyHex.copyOf(32), "AES")
                val iv = raw.copyOfRange(0, 12)
                val body = raw.copyOfRange(12, raw.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                val text = String(cipher.doFinal(body), StandardCharsets.UTF_8)
                val parts = text.split("|", limit = 3)
                val version = parts[0].removePrefix("v=").toInt()
                val map = linkedMapOf<String, Long>()
                parts[1].split(",").forEach { kv ->
                    val (k, v) = kv.split("=")
                    map[k] = v.toLong()
                }
                return parts[2] to DatabaseSnapshotCounts(version, map)
            }
        }
    }

    @Test
    fun passwordPolicy_rejectsEmptyWeakRepeatedAndAcceptsStrongAndPersianPassphrase() {
        assertTrue(BackupPasswordPolicy.validate("".toCharArray()) is PasswordValidationResult.Invalid)
        assertTrue(BackupPasswordPolicy.validate("   ".toCharArray()) is PasswordValidationResult.Invalid)
        assertTrue(BackupPasswordPolicy.validate("short1!".toCharArray()) is PasswordValidationResult.Invalid)
        assertTrue(BackupPasswordPolicy.validate("aaaaaaaaaaaa".toCharArray()) is PasswordValidationResult.Invalid)
        assertTrue(BackupPasswordPolicy.validate("1234567890".toCharArray()) is PasswordValidationResult.Invalid)
        assertTrue(BackupPasswordPolicy.validate("onlylowercasechars".toCharArray().copyOfRange(0, 12)) is PasswordValidationResult.Invalid)

        val strong = BackupPasswordPolicy.validate("DrClinic#1405!Safe".toCharArray())
        assertTrue(strong is PasswordValidationResult.Valid)
        assertEquals(PasswordStrength.STRONG, (strong as PasswordValidationResult.Valid).strength)

        val persianPhrase = BackupPasswordPolicy.validate("مطب دکتر رضایی ۱۴۰۵ پاییز".toCharArray())
        assertTrue(persianPhrase is PasswordValidationResult.Valid)
    }

    @Test
    fun backupAndCrossDeviceRestore_preservesAll7TablesPersianJalaliAndSettings() = runBlocking {
        val deviceADir = newTempDir()
        val deviceBDir = newTempDir()
        try {
            val dbA = File(deviceADir, "doctor_assistant_encrypted.db")
            val dbB = File(deviceBDir, "doctor_assistant_encrypted.db")
            val vaultA = FakeDeviceKeyVault("DEVICE_A_KEYSTORE_MASTER_SECRET")
            val vaultB = FakeDeviceKeyVault("DEVICE_B_TOTALLY_DIFFERENT_KEY")
            val keyMgrA = DatabaseKeyManager(deviceADir, vaultA, { dbA })
            val keyMgrB = DatabaseKeyManager(deviceBDir, vaultB, { dbB })
            val bridge = FakeBackupDatabaseBridge(
                initialContent = "بیمار: علی محمدی | تشخیص: میگرن | تاریخ: 1405-10-08",
                snapshotCounts = DatabaseSnapshotCounts(2, fullTableCounts)
            )
            val crypto = BackupCryptoEngine(defaultKdfIterations = testKdfIterations)
            val sourceSettings = BackupSettingsPayload(
                doctorName = "دکتر سارا احمدی",
                clinicName = "کلینیک مهر",
                medicalCouncilCode = "123456",
                themeMode = "DARK",
                selectedSpeechEngine = "VOSK_OFFLINE"
            )
            val managerA = EncryptedBackupManager(
                noBackupDir = deviceADir,
                encryptedDbFileProvider = { dbA },
                databaseKeyManager = keyMgrA,
                bridge = bridge,
                cryptoEngine = crypto,
                exportSettings = { sourceSettings },
                importSettings = {},
                closeActiveDatabase = {},
                reopenAndVerifyDatabase = { true }
            )

            val outputBytes = ByteArrayOutputStream()
            val password = "DoctorBackup#1405!".toCharArray()
            val createRes = managerA.createBackup(
                outputStreamProvider = { outputBytes },
                passwordChars = password.copyOf(),
                displayFileName = "clinic_backup.dabak",
                createdAtEpochMs = 1798590000000L,
                createdDateJalali = "1405-10-08"
            )
            assertTrue("Expected success, got $createRes", createRes is BackupCreateResult.Success)
            val backupBytes = outputBytes.toByteArray()
            assertTrue(backupBytes.isNotEmpty())
            // Ensure NO plaintext Persian medical data leaks into backup bytes
            val rawText = String(backupBytes, StandardCharsets.UTF_8)
            assertFalse(rawText.contains("علی محمدی"))
            assertFalse(rawText.contains("میگرن"))
            assertFalse(rawText.contains("سارا احمدی"))

            // Restore on BRAND-NEW Device B with completely different Android Keystore!
            var importedSettings: BackupSettingsPayload? = null
            var reopenCalled = false
            val managerB = EncryptedBackupManager(
                noBackupDir = deviceBDir,
                encryptedDbFileProvider = { dbB },
                databaseKeyManager = keyMgrB,
                bridge = bridge,
                cryptoEngine = crypto,
                exportSettings = { BackupSettingsPayload() },
                importSettings = { importedSettings = it },
                closeActiveDatabase = {},
                reopenAndVerifyDatabase = {
                    reopenCalled = true
                    true
                }
            )

            // Inspect without replacing must leave Device B DB absent
            val inspectRes = managerB.inspectBackup(
                inputStreamProvider = { ByteArrayInputStream(backupBytes) },
                fileSizeBytes = backupBytes.size.toLong(),
                passwordChars = password.copyOf()
            )
            assertTrue(inspectRes is BackupInspectResult.Valid)
            assertFalse(dbB.exists())
            assertEquals(15L, (inspectRes as BackupInspectResult.Valid).summary.totalRecords)
            assertEquals("1405-10-08", inspectRes.summary.createdDateJalali)

            // Full atomic restore onto Device B
            val restoreRes = managerB.restoreBackup(
                inputStreamProvider = { ByteArrayInputStream(backupBytes) },
                fileSizeBytes = backupBytes.size.toLong(),
                passwordChars = password.copyOf()
            )
            assertTrue("Expected restore success, got $restoreRes", restoreRes is BackupRestoreResult.Success)
            assertTrue(reopenCalled)
            assertTrue(dbB.exists())
            assertEquals(sourceSettings, importedSettings)
            assertTrue(bridge.lastDecodedPayload!!.contains("علی محمدی"))
            assertTrue(bridge.lastDecodedPayload!!.contains("1405-10-08"))

            // Verify restored DB opens with Device B's Keystore key (NOT Device A's!)
            val keyB = (keyMgrB.obtainDatabaseKey() as DatabaseKeyStatus.Ready).passphraseBytes
            assertTrue(bridge.canOpenEncryptedWithKey(dbB, keyB))
            val keyA = (keyMgrA.obtainDatabaseKey() as DatabaseKeyStatus.Ready).passphraseBytes
            assertFalse(bridge.canOpenEncryptedWithKey(dbB, keyA))
        } finally {
            deviceADir.deleteRecursively()
            deviceBDir.deleteRecursively()
        }
    }

    @Test
    fun wrongPassword_tamperedHeaderOrPayload_truncated_andTrailingBytes_allRejected() = runBlocking {
        val dir = newTempDir()
        try {
            val dbFile = File(dir, "live.db").apply { writeBytes("EXISTING_LIVE_DB".toByteArray()) }
            val vault = FakeDeviceKeyVault("TEST_DEVICE")
            val keyMgr = DatabaseKeyManager(dir, vault, { dbFile })
            val bridge = FakeBackupDatabaseBridge(snapshotCounts = DatabaseSnapshotCounts(2, fullTableCounts))
            val crypto = BackupCryptoEngine(defaultKdfIterations = testKdfIterations)
            var nowMs = 1_000_000L
            val guard = BackupAttemptGuard(File(dir, "guard.state"), clockMs = { nowMs })
            val manager = EncryptedBackupManager(
                noBackupDir = dir,
                encryptedDbFileProvider = { dbFile },
                databaseKeyManager = keyMgr,
                bridge = bridge,
                cryptoEngine = crypto,
                attemptGuard = guard,
                exportSettings = { BackupSettingsPayload(doctorName = "دکتر تست") },
                importSettings = {},
                closeActiveDatabase = { error("Must never close live DB on invalid backup!") },
                reopenAndVerifyDatabase = { true }
            )

            val out = ByteArrayOutputStream()
            val goodPassword = "ValidBackup#2026!".toCharArray()
            assertTrue(
                manager.createBackup({ out }, goodPassword.copyOf(), "b.dabak", 1234L, "1405-10-08")
                    is BackupCreateResult.Success
            )
            val goodBytes = out.toByteArray()

            // 1. Tampered header byte (authenticated via GCM AAD)
            val tamperedHeader = goodBytes.copyOf().also { it[15] = (it[15].toInt() xor 0x01).toByte() }
            val r1 = manager.inspectBackup({ ByteArrayInputStream(tamperedHeader) }, tamperedHeader.size.toLong(), goodPassword.copyOf())
            assertTrue(r1 is BackupInspectResult.Failure)

            // 2. Tampered ciphertext byte
            val tamperedBody = goodBytes.copyOf().also { it[it.lastIndex - 4] = (it[it.lastIndex - 4].toInt() xor 0xAA).toByte() }
            val r2 = manager.inspectBackup({ ByteArrayInputStream(tamperedBody) }, tamperedBody.size.toLong(), goodPassword.copyOf())
            assertTrue(r2 is BackupInspectResult.Failure)
            assertEquals(BackupErrorCode.WRONG_PASSWORD_OR_TAMPERED, (r2 as BackupInspectResult.Failure).code)

            // 3. Appended trailing bytes
            val withTrailing = goodBytes + byteArrayOf(0x00, 0x01)
            val r3 = manager.inspectBackup({ ByteArrayInputStream(withTrailing) }, withTrailing.size.toLong(), goodPassword.copyOf())
            assertTrue(r3 is BackupInspectResult.Failure)

            // 4. Truncated file
            val truncated = goodBytes.copyOf(goodBytes.size / 2)
            val r4 = manager.inspectBackup({ ByteArrayInputStream(truncated) }, truncated.size.toLong(), goodPassword.copyOf())
            assertTrue(r4 is BackupInspectResult.Failure)
            assertEquals(BackupErrorCode.TRUNCATED_OR_CORRUPTED, (r4 as BackupInspectResult.Failure).code)

            // 5. Unknown future format version (version 99)
            val unknownVer = goodBytes.copyOf()
            unknownVer[4] = 0
            unknownVer[5] = 99
            val r5 = manager.inspectBackup({ ByteArrayInputStream(unknownVer) }, unknownVer.size.toLong(), goodPassword.copyOf())
            assertTrue(r5 is BackupInspectResult.Failure)
            assertEquals(BackupErrorCode.UNSUPPORTED_VERSION, (r5 as BackupInspectResult.Failure).code)

            // 6. Rate limiting after repeated wrong passwords (we already had 3 auth failures above)
            guard.reset()
            repeat(5) {
                val res = manager.inspectBackup(
                    { ByteArrayInputStream(goodBytes) },
                    goodBytes.size.toLong(),
                    "WrongPassword#9999!".toCharArray()
                )
                assertTrue(res is BackupInspectResult.Failure)
            }
            val blocked = manager.inspectBackup(
                { ByteArrayInputStream(goodBytes) },
                goodBytes.size.toLong(),
                goodPassword.copyOf()
            )
            assertTrue(blocked is BackupInspectResult.Failure)
            assertEquals(BackupErrorCode.RATE_LIMITED, (blocked as BackupInspectResult.Failure).code)

            // Advance clock past 30s cooldown -> succeeds again and resets counter
            nowMs += 35_000L
            val afterCooldown = manager.inspectBackup(
                { ByteArrayInputStream(goodBytes) },
                goodBytes.size.toLong(),
                goodPassword.copyOf()
            )
            assertTrue(afterCooldown is BackupInspectResult.Valid)

            // Live DB stayed completely untouched throughout all attacks!
            assertEquals("EXISTING_LIVE_DB", dbFile.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun restoreFailureDuringSwap_rollsBackAndPreservesExistingDatabase() = runBlocking {
        val dir = newTempDir()
        try {
            val dbFile = File(dir, "doctor_assistant_encrypted.db")
            val vault = FakeDeviceKeyVault("ROLLBACK_DEVICE")
            val keyMgr = DatabaseKeyManager(dir, vault, { dbFile })
            // Existing active phone already has its wrapped Keystore DB key
            assertTrue(keyMgr.obtainDatabaseKey() is DatabaseKeyStatus.Ready)
            dbFile.writeText("ORIGINAL_PATIENT_DATA_SAFE")
            val bridge = FakeBackupDatabaseBridge(snapshotCounts = DatabaseSnapshotCounts(2, fullTableCounts))
            val crypto = BackupCryptoEngine(defaultKdfIterations = testKdfIterations)
            var reopenAttempt = 0
            val manager = EncryptedBackupManager(
                noBackupDir = dir,
                encryptedDbFileProvider = { dbFile },
                databaseKeyManager = keyMgr,
                bridge = bridge,
                cryptoEngine = crypto,
                exportSettings = { BackupSettingsPayload() },
                importSettings = { error("Settings must not be applied on rollback") },
                closeActiveDatabase = {},
                reopenAndVerifyDatabase = {
                    reopenAttempt += 1
                    // Fail first reopen (the new swapped DB), succeed on rollback reopen!
                    reopenAttempt >= 2
                }
            )

            val out = ByteArrayOutputStream()
            val pwd = "RollbackTest#1405!".toCharArray()
            assertTrue(manager.createBackup({ out }, pwd.copyOf(), "r.dabak", 1L, "1405-10-08") is BackupCreateResult.Success)
            val backupBytes = out.toByteArray()

            val restoreRes = manager.restoreBackup(
                { ByteArrayInputStream(backupBytes) },
                backupBytes.size.toLong(),
                pwd.copyOf()
            )
            assertTrue(restoreRes is BackupRestoreResult.Failure)
            assertEquals(BackupErrorCode.RESTORE_SWAP_FAILED_ROLLED_BACK, (restoreRes as BackupRestoreResult.Failure).code)
            assertTrue(restoreRes.existingDataPreserved)
            // Original database bytes restored intact!
            assertEquals("ORIGINAL_PATIENT_DATA_SAFE", dbFile.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun interruptedBackupCreation_andZipSlipPayload_areHandledSafely() = runBlocking {
        val dir = newTempDir()
        try {
            val dbFile = File(dir, "live.db")
            val vault = FakeDeviceKeyVault("SAFE_DEVICE")
            val keyMgr = DatabaseKeyManager(dir, vault, { dbFile })
            val failingBridge = FakeBackupDatabaseBridge().apply { failExport = true }
            val crypto = BackupCryptoEngine(defaultKdfIterations = testKdfIterations)

            val manager = EncryptedBackupManager(
                noBackupDir = dir,
                encryptedDbFileProvider = { dbFile },
                databaseKeyManager = keyMgr,
                bridge = failingBridge,
                cryptoEngine = crypto,
                exportSettings = { BackupSettingsPayload() },
                importSettings = {},
                closeActiveDatabase = {},
                reopenAndVerifyDatabase = { true }
            )

            val failCreate = manager.createBackup(
                outputStreamProvider = { ByteArrayOutputStream() },
                passwordChars = "CrashTest#1405!".toCharArray(),
                displayFileName = "x.dabak",
                createdAtEpochMs = 1L,
                createdDateJalali = "1405-10-08"
            )
            assertTrue(failCreate is BackupCreateResult.Failure)
            // No orphaned staging files left behind!
            val tmpParent = File(dir, "backup_create_tmp")
            assertTrue(!tmpParent.exists() || tmpParent.listFiles().isNullOrEmpty())

            // Test Zip-Slip payload inside a valid AES-256-GCM envelope
            val maliciousZip = File(dir, "evil.zip")
            ZipOutputStream(maliciousZip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("../evil_escape.db"))
                zos.write("malicious".toByteArray())
                zos.closeEntry()
            }
            val evilEncOut = ByteArrayOutputStream()
            val pwd = "ZipSlipTest#1405!".toCharArray()
            crypto.encryptPayloadToStream(
                plainPayloadFile = maliciousZip,
                outputStream = evilEncOut,
                passwordChars = pwd,
                schemaVersion = 2,
                createdAtEpochMs = 1L,
                createdDateJalali = "1405-10-08"
            )
            val evilBytes = evilEncOut.toByteArray()
            val evilInspect = manager.inspectBackup(
                { ByteArrayInputStream(evilBytes) },
                evilBytes.size.toLong(),
                pwd.copyOf()
            )
            assertTrue(evilInspect is BackupInspectResult.Failure)
            assertEquals(BackupErrorCode.ARCHIVE_VALIDATION_FAILED, (evilInspect as BackupInspectResult.Failure).code)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downgradedKdfIterationsInHeader_isStrictlyRejected() {
        val dir = newTempDir()
        try {
            val payload = File(dir, "p.bin").apply { writeBytes("secret".toByteArray()) }
            val crypto = BackupCryptoEngine(defaultKdfIterations = testKdfIterations)
            val out = ByteArrayOutputStream()
            crypto.encryptPayloadToStream(
                plainPayloadFile = payload,
                outputStream = out,
                passwordChars = "HeaderAttack#1405!".toCharArray(),
                schemaVersion = 2,
                createdAtEpochMs = 1L,
                createdDateJalali = "1405-10-08"
            )
            val original = out.toByteArray()
            val headerLen = ByteBuffer.wrap(original, 6, 4).int
            val headerJson = String(original, 10, headerLen, StandardCharsets.UTF_8)
            val downgradedJson = headerJson.replace("\"kdfIterations\":$testKdfIterations", "\"kdfIterations\":1000")
            val newHeaderBytes = downgradedJson.toByteArray(StandardCharsets.UTF_8)
            val forged = ByteArrayOutputStream().apply {
                write(original, 0, 6)
                write(ByteBuffer.allocate(4).putInt(newHeaderBytes.size).array())
                write(newHeaderBytes)
                write(original, 10 + headerLen, original.size - (10 + headerLen))
            }.toByteArray()

            var caughtCode: BackupErrorCode? = null
            try {
                crypto.readHeader(ByteArrayInputStream(forged))
            } catch (ex: BackupFormatException) {
                caughtCode = ex.code
            }
            assertEquals(BackupErrorCode.INVALID_PARAMETERS, caughtCode)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun keyLossWhileExistingDbExists_neverCreatesEmptyReplacementKey() {
        val dir = newTempDir()
        try {
            val dbFile = File(dir, "doctor_assistant_encrypted.db").apply { writeBytes("PATIENT_RECORDS".toByteArray()) }
            val vault = FakeDeviceKeyVault("LOST_KEY").apply { keyPresent = false }
            val mgr = DatabaseKeyManager(dir, vault, { dbFile })
            val status = mgr.obtainDatabaseKey()
            assertTrue(status is DatabaseKeyStatus.Unavailable)
            assertEquals(
                DatabaseKeyFailureReason.KEY_LOST_FOR_EXISTING_DATABASE,
                (status as DatabaseKeyStatus.Unavailable).reason
            )
            assertEquals("PATIENT_RECORDS", dbFile.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
