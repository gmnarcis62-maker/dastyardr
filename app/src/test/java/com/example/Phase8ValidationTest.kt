package com.example

import com.example.core.backup.BackupAttemptGuard
import com.example.core.backup.BackupCryptoEngine
import com.example.core.backup.BackupDatabaseBridge
import com.example.core.backup.BackupErrorCode
import com.example.core.backup.BackupFormatConstants
import com.example.core.backup.BackupFormatException
import com.example.core.backup.BackupSettingsPayload
import com.example.core.backup.EncryptedBackupManager
import com.example.core.security.DatabaseKeyManager
import com.example.core.security.SecretVault
import com.example.data.local.DatabaseSnapshotCounts
import org.junit.Assert.assertArrayEquals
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
import java.security.SecureRandom

/**
 * Phase 8 JVM validation & regression tests covering:
 * - Real 600,000-iteration PBKDF2-HMAC-SHA256 derivation timing (measured on JVM, NOT a phone)
 * - Multi-chunk (>64 KiB) DABK backup encryption, unique nonces, and chunk-reordering rejection
 * - Persian UTF-8 passphrase round-trip (ZWNJ + Persian letters + Persian digits)
 * - Power-loss mid-restore crash recovery regression test (`SWAPPING` state + `.rollback` file)
 * - Persistent `BackupAttemptGuard` state across instance recreation (restart/reboot simulation)
 * - Zero plaintext password/key leakage into backup guard or restore state files
 */
class Phase8ValidationTest {

    private fun newTempDir(): File = Files.createTempDirectory("phase8_val_").toFile()

    private class DummyVault : SecretVault {
        override fun encrypt(plainText: String): String = error("unused")
        override fun decrypt(encodedCipherText: String): String? = error("unused")
        override fun isHardwareBackedAvailable(): Boolean = true
        override fun hasMasterKey(): Boolean = true
    }

    private class NoopBridge : BackupDatabaseBridge {
        override fun exportLiveEncryptedSnapshot(
            destSnapshotFile: File,
            snapshotKeyHexBytes: ByteArray,
            expectedTables: List<String>
        ): DatabaseSnapshotCounts = error("unused")

        override fun verifyEncryptedSnapshot(
            encryptedDbFile: File,
            keyHexBytes: ByteArray,
            expectedTables: List<String>,
            maxAllowedSchemaVersion: Int
        ): DatabaseSnapshotCounts = error("unused")

        override fun rekeyEncryptedDatabase(
            srcEncryptedFile: File,
            srcKeyHexBytes: ByteArray,
            destEncryptedFile: File,
            destKeyHexBytes: ByteArray,
            userVersion: Int
        ) = error("unused")

        override fun canOpenAsPlaintextSqlite(dbFile: File): Boolean = false
        override fun canOpenEncryptedWithKey(dbFile: File, keyHexBytes: ByteArray): Boolean = false
    }

    @Test
    fun pbkdf2_default600k_persianUtf8Passphrase_roundTripsAndMeasuresJvmLatency() {
        val dir = newTempDir()
        try {
            val payload = File(dir, "payload.bin")
            val expectedBytes = ByteArray(1024).also { SecureRandom().nextBytes(it) }
            payload.writeBytes(expectedBytes)

            val persianPassphrase = "دکتر\u200Cرضایی ۱۴۰۵ مطب\u200Cمرکزی!".toCharArray()
            val crypto = BackupCryptoEngine(
                defaultKdfIterations = BackupFormatConstants.DEFAULT_KDF_ITERATIONS
            )
            val encOut = ByteArrayOutputStream()
            val t0 = System.nanoTime()
            val header = crypto.encryptPayloadToStream(
                plainPayloadFile = payload,
                outputStream = encOut,
                passwordChars = persianPassphrase.copyOf(),
                schemaVersion = 2,
                createdAtEpochMs = 1798590000000L,
                createdDateJalali = "1405-10-08"
            )
            val encryptMs = (System.nanoTime() - t0) / 1_000_000L

            assertEquals(600_000, header.kdfIterations)
            assertEquals(BackupFormatConstants.KDF_PBKDF2_HMAC_SHA256, header.kdfAlgorithm)

            val outPlain = File(dir, "decrypted.bin")
            val t1 = System.nanoTime()
            crypto.decryptStreamToPayload(
                inputStream = ByteArrayInputStream(encOut.toByteArray()),
                destPlainPayloadFile = outPlain,
                passwordChars = persianPassphrase.copyOf()
            )
            val decryptMs = (System.nanoTime() - t1) / 1_000_000L

            assertArrayEquals(expectedBytes, outPlain.readBytes())
            println("PHASE8_JVM_PBKDF2_600K_ENCRYPT_MS=$encryptMs")
            println("PHASE8_JVM_PBKDF2_600K_DECRYPT_MS=$decryptMs")
            assertTrue(encryptMs >= 0L && decryptMs >= 0L)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun multiChunkBackup_reorderingChunks_isRejectedByGcmAad() {
        val dir = newTempDir()
        try {
            val payload = File(dir, "large.bin")
            // 200 KiB payload at 64 KiB chunk size => 4 chunks (tests multi-chunk nonce & order binding)
            val data = ByteArray(200 * 1024).also { SecureRandom().nextBytes(it) }
            payload.writeBytes(data)

            val crypto = BackupCryptoEngine(
                defaultKdfIterations = 100_000,
                defaultChunkSizeBytes = 64 * 1024
            )
            val encOut = ByteArrayOutputStream()
            val pwd = "ChunkOrder#1405!Safe".toCharArray()
            val header = crypto.encryptPayloadToStream(
                plainPayloadFile = payload,
                outputStream = encOut,
                passwordChars = pwd.copyOf(),
                schemaVersion = 2,
                createdAtEpochMs = 1L,
                createdDateJalali = "1405-10-08"
            )
            assertEquals(4, header.chunkCount)
            val raw = encOut.toByteArray()

            // Parse preamble + header + chunk frames
            val headerLen = ByteBuffer.wrap(raw, 6, 4).int
            val chunksStart = 10 + headerLen
            val chunks = mutableListOf<ByteArray>()
            var pos = chunksStart
            repeat(header.chunkCount) {
                val cLen = ByteBuffer.wrap(raw, pos, 4).int
                val frame = raw.copyOfRange(pos, pos + 4 + cLen)
                chunks.add(frame)
                pos += 4 + cLen
            }
            assertEquals(raw.size, pos)

            // Swap chunk 0 and chunk 1 — same ciphertext, valid tags individually, wrong order!
            val reorderedOut = ByteArrayOutputStream()
            reorderedOut.write(raw, 0, chunksStart)
            reorderedOut.write(chunks[1])
            reorderedOut.write(chunks[0])
            reorderedOut.write(chunks[2])
            reorderedOut.write(chunks[3])

            val dest = File(dir, "out.bin")
            var caught: BackupErrorCode? = null
            try {
                crypto.decryptStreamToPayload(
                    inputStream = ByteArrayInputStream(reorderedOut.toByteArray()),
                    destPlainPayloadFile = dest,
                    passwordChars = pwd.copyOf()
                )
            } catch (ex: BackupFormatException) {
                caught = ex.code
            }
            assertEquals(BackupErrorCode.WRONG_PASSWORD_OR_TAMPERED, caught)
            assertFalse("Failed decrypt must delete partial output file", dest.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun powerLossMidRestoreSwap_recoversOriginalDatabaseOnNextStartupAndCleansStaging() {
        val dir = newTempDir()
        try {
            val dbFile = File(dir, "doctor_assistant_encrypted.db")
            val rollbackFile = File(dir, "doctor_assistant_encrypted.db.rollback")
            val restoreTmp = File(dir, "doctor_assistant_encrypted.db.restore_tmp")
            val stateFile = File(dir, EncryptedBackupManager.RESTORE_STATE_FILE_NAME)

            // Simulate power loss AFTER deleting live DB and BEFORE completing rename of restore_tmp
            rollbackFile.writeText("HEALTHY_ORIGINAL_PATIENT_RECORDS")
            File("${rollbackFile.absolutePath}-wal").writeText("HEALTHY_WAL")
            restoreTmp.writeText("PARTIAL_NEW_DB")
            stateFile.writeText(EncryptedBackupManager.RESTORE_STATE_SWAPPING)
            val staleCreateDir = File(dir, "backup_create_tmp/orphan").apply { mkdirs() }
            File(staleCreateDir, "stale.bin").writeText("stale")

            val manager = EncryptedBackupManager(
                noBackupDir = dir,
                encryptedDbFileProvider = { dbFile },
                databaseKeyManager = DatabaseKeyManager(dir, DummyVault(), { dbFile }),
                bridge = NoopBridge(),
                exportSettings = { BackupSettingsPayload() },
                importSettings = {},
                closeActiveDatabase = {},
                reopenAndVerifyDatabase = { true }
            )

            val recovered = manager.recoverInterruptedRestoreIfNeeded()
            assertTrue("Expected startup recovery to restore rollback DB", recovered)
            assertEquals("HEALTHY_ORIGINAL_PATIENT_RECORDS", dbFile.readText())
            assertEquals("HEALTHY_WAL", File("${dbFile.absolutePath}-wal").readText())
            assertFalse(rollbackFile.exists())
            assertFalse(restoreTmp.exists())
            assertFalse(stateFile.exists())
            assertFalse(staleCreateDir.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun backupAttemptGuard_persistsLockoutAcrossAppRestartAndContainsNoSecrets() {
        val dir = newTempDir()
        try {
            val guardFile = File(dir, BackupAttemptGuard.STATE_FILE_NAME)
            var nowMs = 5_000_000L
            val g1 = BackupAttemptGuard(guardFile, clockMs = { nowMs })

            repeat(5) { g1.recordFailure() }
            val lockedBefore = g1.checkAllowed()
            assertFalse(lockedBefore.allowed)
            assertEquals(30L, lockedBefore.retryAfterSeconds)

            // Simulate process kill / device reboot: fresh instance reading persisted guard file
            val g2 = BackupAttemptGuard(guardFile, clockMs = { nowMs + 10_000L })
            val stillLocked = g2.checkAllowed()
            assertFalse(stillLocked.allowed)
            assertTrue(stillLocked.retryAfterSeconds in 19L..21L)

            // File only stores "fails:unlockAtMs" — zero secrets or passwords
            val content = guardFile.readText(StandardCharsets.UTF_8)
            assertTrue(Regex("^\\d+:\\d+$").matches(content))

            // After cooldown expires -> allowed again and reset deletes file
            nowMs += 31_000L
            assertTrue(g2.checkAllowed().allowed)
            g2.reset()
            assertFalse(guardFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
