package com.example.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase as PlainSQLiteDatabase
import com.example.core.security.SecureFileUtils
import net.zetetic.database.sqlcipher.SQLiteDatabase as CipherSQLiteDatabase
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets

data class DatabaseSnapshotCounts(
    val userVersion: Int,
    val tableRowCounts: Map<String, Long>
)

sealed interface MigrationResult {
    data class Ready(
        val migratedFromLegacy: Boolean,
        val verifiedSnapshot: DatabaseSnapshotCounts? = null,
        val legacyFilesDeleted: Boolean = false
    ) : MigrationResult

    data class Failed(
        val reasonFa: String,
        val legacyPreserved: Boolean
    ) : MigrationResult
}

/**
 * Abstraction over low-level SQLite/SQLCipher operations so crash-safe migration logic,
 * integrity checks, row-count verification, and rollback behavior can be deterministically
 * tested in JVM/Robolectric without requiring Android Bionic `.so` native libraries.
 */
interface SqlCipherBridge {
    fun loadNativeLibrary()
    fun checkpointAndSnapshotPlaintext(plaintextDbFile: File, expectedTables: List<String>): DatabaseSnapshotCounts
    fun exportPlaintextToEncrypted(
        plaintextDbFile: File,
        tempEncryptedDbFile: File,
        passphraseBytes: ByteArray,
        userVersion: Int
    )
    fun verifyEncryptedDatabase(
        encryptedDbFile: File,
        passphraseBytes: ByteArray,
        expectedTables: List<String>
    ): DatabaseSnapshotCounts
    fun canOpenAsPlaintextSqlite(dbFile: File): Boolean
    fun canOpenEncryptedWithPassphrase(dbFile: File, passphraseBytes: ByteArray): Boolean
}

class AndroidSqlCipherBridge : SqlCipherBridge {

    override fun loadNativeLibrary() {
        System.loadLibrary("sqlcipher")
    }

    override fun checkpointAndSnapshotPlaintext(
        plaintextDbFile: File,
        expectedTables: List<String>
    ): DatabaseSnapshotCounts {
        val db = PlainSQLiteDatabase.openDatabase(
            plaintextDbFile.absolutePath,
            null,
            PlainSQLiteDatabase.OPEN_READWRITE
        )
        try {
            // Flush all recent writes from WAL into the main DB file before export.
            runCatching {
                db.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { it.moveToFirst() }
            }
            val userVersion = db.version
            val counts = readTableCountsPlain(db, expectedTables)
            return DatabaseSnapshotCounts(userVersion = userVersion, tableRowCounts = counts)
        } finally {
            runCatching { db.close() }
        }
    }

    override fun exportPlaintextToEncrypted(
        plaintextDbFile: File,
        tempEncryptedDbFile: File,
        passphraseBytes: ByteArray,
        userVersion: Int
    ) {
        loadNativeLibrary()
        val keyCopy = passphraseBytes.copyOf()
        val encryptedDb = CipherSQLiteDatabase.openDatabase(
            tempEncryptedDbFile.absolutePath,
            keyCopy,
            null,
            CipherSQLiteDatabase.OPEN_READWRITE or CipherSQLiteDatabase.CREATE_IF_NECESSARY,
            null,
            null
        )
        try {
            val escapedPlainPath = plaintextDbFile.absolutePath.replace("'", "''")
            encryptedDb.rawExecSQL("ATTACH DATABASE '$escapedPlainPath' AS plain KEY '';")
            try {
                encryptedDb.rawExecSQL("SELECT sqlcipher_export('main', 'plain');")
                encryptedDb.rawExecSQL("PRAGMA user_version = $userVersion;")
            } finally {
                runCatching { encryptedDb.rawExecSQL("DETACH DATABASE plain;") }
            }
            // Ensure WAL content is flushed into the encrypted main database file
            runCatching {
                encryptedDb.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            }
        } finally {
            runCatching { encryptedDb.close() }
            SecureFileUtils.wipeBytes(keyCopy)
        }
    }

    override fun verifyEncryptedDatabase(
        encryptedDbFile: File,
        passphraseBytes: ByteArray,
        expectedTables: List<String>
    ): DatabaseSnapshotCounts {
        loadNativeLibrary()
        val keyCopy = passphraseBytes.copyOf()
        val db = CipherSQLiteDatabase.openDatabase(
            encryptedDbFile.absolutePath,
            keyCopy,
            null,
            CipherSQLiteDatabase.OPEN_READWRITE,
            null,
            null
        )
        try {
            // 1. SQLCipher page-level HMAC verification (returns 0 rows when completely intact)
            db.rawQuery("PRAGMA cipher_integrity_check", null).use { cursor ->
                if (cursor.moveToFirst()) {
                    throw IllegalStateException("خطا در تأیید صحت رمزنگاری صفحات پایگاه داده (HMAC).")
                }
            }
            // 2. Structural integrity check
            db.rawQuery("PRAGMA integrity_check", null).use { cursor ->
                if (!cursor.moveToFirst() || !cursor.getString(0).equals("ok", ignoreCase = true)) {
                    throw IllegalStateException("بررسی سلامت ساختار پایگاه داده رمزنگاری‌شده ناموفق بود.")
                }
            }
            // 2. Foreign key relationship check
            db.rawQuery("PRAGMA foreign_key_check", null).use { cursor ->
                if (cursor.moveToFirst()) {
                    throw IllegalStateException("عدم تطابق روابط کلید خارجی پس از مهاجرت تشخیص داده شد.")
                }
            }
            // 3. Read user_version and exact row counts
            val userVersion = db.rawQuery("PRAGMA user_version", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }
            val counts = readTableCountsCipher(db, expectedTables)
            // 4. Flush WAL cleanly before atomic rename
            runCatching {
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            }
            return DatabaseSnapshotCounts(userVersion = userVersion, tableRowCounts = counts)
        } finally {
            runCatching { db.close() }
            SecureFileUtils.wipeBytes(keyCopy)
        }
    }

    override fun canOpenAsPlaintextSqlite(dbFile: File): Boolean {
        if (!dbFile.exists() || dbFile.length() == 0L) return false
        return runCatching {
            val db = PlainSQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                PlainSQLiteDatabase.OPEN_READONLY
            )
            try {
                db.rawQuery("SELECT count(*) FROM sqlite_master", null).use { cursor ->
                    cursor.moveToFirst()
                }
                true
            } finally {
                runCatching { db.close() }
            }
        }.getOrDefault(false)
    }

    override fun canOpenEncryptedWithPassphrase(dbFile: File, passphraseBytes: ByteArray): Boolean {
        if (!dbFile.exists() || dbFile.length() == 0L) return false
        loadNativeLibrary()
        val keyCopy = passphraseBytes.copyOf()
        return try {
            val db = CipherSQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                keyCopy,
                null,
                CipherSQLiteDatabase.OPEN_READONLY,
                null,
                null
            )
            try {
                db.rawQuery("SELECT count(*) FROM sqlite_master", null).use { it.moveToFirst() }
                true
            } finally {
                runCatching { db.close() }
            }
        } catch (_: Throwable) {
            false
        } finally {
            SecureFileUtils.wipeBytes(keyCopy)
        }
    }

    private fun readTableCountsPlain(db: PlainSQLiteDatabase, expectedTables: List<String>): Map<String, Long> {
        val existingTables = mutableSetOf<String>()
        db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT IN ('android_metadata','room_master_table')",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                existingTables.add(cursor.getString(0))
            }
        }
        val result = linkedMapOf<String, Long>()
        val allTables = (expectedTables + existingTables).distinct().sorted()
        for (table in allTables) {
            if (table in existingTables) {
                val safeName = table.replace("`", "")
                val count = db.rawQuery("SELECT COUNT(*) FROM `$safeName`", null).use { c ->
                    if (c.moveToFirst()) c.getLong(0) else 0L
                }
                result[table] = count
            }
        }
        return result
    }

    private fun readTableCountsCipher(db: CipherSQLiteDatabase, expectedTables: List<String>): Map<String, Long> {
        val existingTables = mutableSetOf<String>()
        db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT IN ('android_metadata','room_master_table')",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                existingTables.add(cursor.getString(0))
            }
        }
        val result = linkedMapOf<String, Long>()
        val allTables = (expectedTables + existingTables).distinct().sorted()
        for (table in allTables) {
            if (table in existingTables) {
                val safeName = table.replace("`", "")
                val count = db.rawQuery("SELECT COUNT(*) FROM `$safeName`", null).use { c ->
                    if (c.moveToFirst()) c.getLong(0) else 0L
                }
                result[table] = count
            }
        }
        return result
    }
}

/**
 * Crash-safe, zero-data-loss migrator from plaintext Room SQLite (`doctor_assistant_local.db`)
 * to full SQLCipher AES-256 encrypted Room database (`doctor_assistant_encrypted.db`).
 *
 * Guarantees:
 * - Never deletes the legacy plaintext DB until the new encrypted DB passes:
 *   1. Non-plaintext header verification
 *   2. Standard SQLite rejection test
 *   3. Wrong-passphrase rejection test
 *   4. `PRAGMA integrity_check` == "ok"
 *   5. `PRAGMA foreign_key_check` == empty
 *   6. Exact `user_version` match
 *   7. Exact row-count match for ALL tables (patients, medical_records, appointments,
 *      prescriptions, diagnostic_items, accounting_entries, voice_sessions)
 * - If interrupted or crashed mid-migration, cleans up only the `.migrating` temp file and
 *   retries safely from the untouched legacy plaintext DB on next startup.
 */
class EncryptedDatabaseMigrator(
    private val legacyDbFile: File,
    private val encryptedDbFile: File,
    private val stateFile: File,
    private val bridge: SqlCipherBridge = AndroidSqlCipherBridge(),
    private val expectedTables: List<String> = ALL_ENTITY_TABLES
) {
    constructor(
        context: Context,
        legacyDbName: String,
        encryptedDbName: String,
        bridge: SqlCipherBridge = AndroidSqlCipherBridge()
    ) : this(
        legacyDbFile = context.getDatabasePath(legacyDbName),
        encryptedDbFile = context.getDatabasePath(encryptedDbName),
        stateFile = File(context.noBackupFilesDir, MIGRATION_STATE_FILE_NAME),
        bridge = bridge
    )

    private val tempMigratingFile: File
        get() = File(encryptedDbFile.parentFile, "${encryptedDbFile.name}.migrating")

    fun migrateIfNeeded(passphraseBytes: ByteArray): MigrationResult {
        val currentState = readState()
        val legacyExists = legacyDbFile.exists() && legacyDbFile.length() > 0L
        val encryptedExists = encryptedDbFile.exists() && encryptedDbFile.length() > 0L

        // Always clear any orphaned temp file from an interrupted prior migration attempt.
        cleanupSidecarAndMain(tempMigratingFile)

        // Case 1: Encrypted DB already exists and no legacy DB remains -> verify openable with key.
        if (encryptedExists && !legacyExists) {
            if (!bridge.canOpenEncryptedWithPassphrase(encryptedDbFile, passphraseBytes)) {
                return MigrationResult.Failed(
                    reasonFa = "بازگشایی پایگاه داده رمزنگاری‌شده با کلید فعلی ناموفق بود. برای حفظ اطلاعات، هیچ دیتابیس جدیدی ساخته نشد.",
                    legacyPreserved = false
                )
            }
            if (currentState != STATE_LEGACY_REMOVED) {
                writeState(STATE_LEGACY_REMOVED)
            }
            return MigrationResult.Ready(migratedFromLegacy = false)
        }

        // Case 2: Both encrypted DB and legacy DB exist (e.g., crashed right after swap before legacy cleanup)
        if (encryptedExists && legacyExists && currentState == STATE_VERIFIED) {
            return runCatching {
                val legacySnap = bridge.checkpointAndSnapshotPlaintext(legacyDbFile, expectedTables)
                val encSnap = bridge.verifyEncryptedDatabase(encryptedDbFile, passphraseBytes, expectedTables)
                if (snapshotsMatch(legacySnap, encSnap) &&
                    !isPlaintextSqliteHeader(encryptedDbFile) &&
                    !bridge.canOpenAsPlaintextSqlite(encryptedDbFile)
                ) {
                    val deleted = deleteDatabaseWithSidecars(legacyDbFile)
                    writeState(STATE_LEGACY_REMOVED)
                    MigrationResult.Ready(
                        migratedFromLegacy = true,
                        verifiedSnapshot = encSnap,
                        legacyFilesDeleted = deleted
                    )
                } else {
                    MigrationResult.Failed(
                        reasonFa = "عدم تطابق بین دیتابیس قبلی و دیتابیس رمزنگاری‌شده تشخیص داده شد؛ نسخه قبلی حفظ شد.",
                        legacyPreserved = true
                    )
                }
            }.getOrElse {
                MigrationResult.Failed(
                    reasonFa = "بررسی نهایی مهاجرت با خطا مواجه شد؛ دیتابیس قبلی دست‌نخورده باقی ماند.",
                    legacyPreserved = true
                )
            }
        }

        // Case 3: Fresh install (neither exists) -> Room will create a brand-new encrypted DB.
        if (!legacyExists && !encryptedExists) {
            return MigrationResult.Ready(migratedFromLegacy = false)
        }

        // Case 4: Legacy plaintext DB exists (and either no encrypted DB yet or prior migration did not finish verification)
        if (!isPlaintextSqliteHeader(legacyDbFile)) {
            return MigrationResult.Failed(
                reasonFa = "فرمت فایل دیتابیس قبلی معتبر نیست و مهاجرت برای جلوگیری از آسیب به داده‌ها متوقف شد.",
                legacyPreserved = true
            )
        }

        return try {
            encryptedDbFile.parentFile?.mkdirs()
            writeState(STATE_IN_PROGRESS)

            // Step A: Checkpoint WAL & snapshot exact legacy schema version and row counts
            val legacySnapshot = bridge.checkpointAndSnapshotPlaintext(legacyDbFile, expectedTables)

            // Step B: Export into isolated temp encrypted database (legacy stays untouched!)
            cleanupSidecarAndMain(tempMigratingFile)
            bridge.exportPlaintextToEncrypted(
                plaintextDbFile = legacyDbFile,
                tempEncryptedDbFile = tempMigratingFile,
                passphraseBytes = passphraseBytes,
                userVersion = legacySnapshot.userVersion
            )

            // Step C: Verify encrypted file is NOT readable as plaintext SQLite
            if (isPlaintextSqliteHeader(tempMigratingFile)) {
                cleanupSidecarAndMain(tempMigratingFile)
                return MigrationResult.Failed(
                    reasonFa = "هدر فایل مقصد همچنان رمزنگاری‌نشده تشخیص داده شد؛ مهاجرت لغو و دیتابیس قبلی حفظ شد.",
                    legacyPreserved = true
                )
            }
            if (bridge.canOpenAsPlaintextSqlite(tempMigratingFile)) {
                cleanupSidecarAndMain(tempMigratingFile)
                return MigrationResult.Failed(
                    reasonFa = "فایل مقصد توسط SQLite معمولی قابل باز شدن بود؛ مهاجرت متوقف شد.",
                    legacyPreserved = true
                )
            }

            // Step D: Verify wrong key cannot open the encrypted file
            val wrongKey = ByteArray(passphraseBytes.size) { i -> (passphraseBytes[i].toInt() xor 0x5A).toByte() }
            try {
                if (bridge.canOpenEncryptedWithPassphrase(tempMigratingFile, wrongKey)) {
                    cleanupSidecarAndMain(tempMigratingFile)
                    return MigrationResult.Failed(
                        reasonFa = "بررسی رد کلید نامعتبر ناموفق بود؛ مهاجرت متوقف شد.",
                        legacyPreserved = true
                    )
                }
            } finally {
                SecureFileUtils.wipeBytes(wrongKey)
            }

            // Step E: Integrity, foreign keys, user_version, and exact per-table row count verification
            val migratedSnapshot = bridge.verifyEncryptedDatabase(
                encryptedDbFile = tempMigratingFile,
                passphraseBytes = passphraseBytes,
                expectedTables = expectedTables
            )
            if (!snapshotsMatch(legacySnapshot, migratedSnapshot)) {
                cleanupSidecarAndMain(tempMigratingFile)
                return MigrationResult.Failed(
                    reasonFa = "تعداد رکوردها یا نسخه ساختار پس از مهاجرت با دیتابیس قبلی تطابق نداشت؛ دیتابیس قبلی کاملاً حفظ شد.",
                    legacyPreserved = true
                )
            }

            // Step F: Atomic swap into final encrypted database path (preserve legacy backup until re-verified!)
            if (encryptedDbFile.exists()) {
                deleteDatabaseWithSidecars(encryptedDbFile)
            }
            if (!tempMigratingFile.renameTo(encryptedDbFile)) {
                tempMigratingFile.copyTo(encryptedDbFile, overwrite = true)
                cleanupSidecarAndMain(tempMigratingFile)
            }
            removeSidecarsOnly(tempMigratingFile)
            writeState(STATE_VERIFIED)

            // Step G: Re-verify final encrypted file after rename before deleting legacy plaintext files
            val finalVerifySnapshot = bridge.verifyEncryptedDatabase(
                encryptedDbFile = encryptedDbFile,
                passphraseBytes = passphraseBytes,
                expectedTables = expectedTables
            )
            if (!snapshotsMatch(legacySnapshot, finalVerifySnapshot)) {
                return MigrationResult.Failed(
                    reasonFa = "بررسی نهایی فایل رمزنگاری‌شده ناموفق بود؛ نسخه پشتیبان قبلی حفظ شده است.",
                    legacyPreserved = true
                )
            }

            val deleted = deleteDatabaseWithSidecars(legacyDbFile)
            writeState(STATE_LEGACY_REMOVED)

            MigrationResult.Ready(
                migratedFromLegacy = true,
                verifiedSnapshot = finalVerifySnapshot,
                legacyFilesDeleted = deleted
            )
        } catch (_: Throwable) {
            // Never delete legacyDbFile on failure! Clean only temporary migrating artifacts.
            cleanupSidecarAndMain(tempMigratingFile)
            MigrationResult.Failed(
                reasonFa = "مهاجرت امن به پایگاه داده رمزنگاری‌شده متوقف شد. دیتابیس قبلی بدون هیچ تغییری حفظ شده است.",
                legacyPreserved = true
            )
        }
    }

    private fun snapshotsMatch(expected: DatabaseSnapshotCounts, actual: DatabaseSnapshotCounts): Boolean {
        if (expected.userVersion != actual.userVersion) return false
        return expected.tableRowCounts == actual.tableRowCounts
    }

    private fun readState(): String? {
        if (!stateFile.exists()) return null
        return runCatching { stateFile.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
    }

    private fun writeState(state: String) {
        runCatching {
            SecureFileUtils.writeAtomicWithSync(stateFile, state.toByteArray(StandardCharsets.UTF_8))
        }
    }

    private fun removeSidecarsOnly(baseFile: File) {
        SecureFileUtils.secureDelete(File("${baseFile.absolutePath}-wal"))
        SecureFileUtils.secureDelete(File("${baseFile.absolutePath}-shm"))
        SecureFileUtils.secureDelete(File("${baseFile.absolutePath}-journal"))
    }

    private fun cleanupSidecarAndMain(baseFile: File) {
        removeSidecarsOnly(baseFile)
        SecureFileUtils.secureDelete(baseFile)
    }

    private fun deleteDatabaseWithSidecars(baseFile: File): Boolean {
        val walOk = SecureFileUtils.secureDelete(File("${baseFile.absolutePath}-wal"))
        val shmOk = SecureFileUtils.secureDelete(File("${baseFile.absolutePath}-shm"))
        val journalOk = SecureFileUtils.secureDelete(File("${baseFile.absolutePath}-journal"))
        val mainOk = SecureFileUtils.secureDelete(baseFile)
        return walOk && shmOk && journalOk && mainOk
    }

    companion object {
        const val MIGRATION_STATE_FILE_NAME = "doctor_assistant_db_migration.state"
        const val STATE_IN_PROGRESS = "IN_PROGRESS"
        const val STATE_VERIFIED = "VERIFIED"
        const val STATE_LEGACY_REMOVED = "LEGACY_REMOVED"

        private val SQLITE_PLAINTEXT_MAGIC =
            "SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII)

        val ALL_ENTITY_TABLES = listOf(
            "patients",
            "medical_records",
            "appointments",
            "prescriptions",
            "diagnostic_items",
            "accounting_entries",
            "voice_sessions"
        )

        fun isPlaintextSqliteHeader(file: File): Boolean {
            if (!file.exists() || file.length() < SQLITE_PLAINTEXT_MAGIC.size) return false
            return runCatching {
                FileInputStream(file).use { fis ->
                    val header = ByteArray(SQLITE_PLAINTEXT_MAGIC.size)
                    fis.read(header) == SQLITE_PLAINTEXT_MAGIC.size &&
                        header.contentEquals(SQLITE_PLAINTEXT_MAGIC)
                }
            }.getOrDefault(false)
        }
    }
}
