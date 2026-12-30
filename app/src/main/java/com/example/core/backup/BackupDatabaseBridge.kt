package com.example.core.backup

import com.example.core.security.SecureFileUtils
import com.example.data.local.DatabaseSnapshotCounts
import com.example.data.local.DoctorAssistantDatabase
import com.example.data.local.EncryptedDatabaseMigrator
import net.zetetic.database.sqlcipher.SQLiteDatabase as CipherSQLiteDatabase
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Abstraction over SQLCipher live snapshot export, verification, and re-keying so the full
 * backup/restore protocol can be deterministically tested in both JVM/Robolectric tests
 * and real Android Instrumentation tests with `libsqlcipher.so`.
 */
interface BackupDatabaseBridge {
    fun exportLiveEncryptedSnapshot(
        destSnapshotFile: File,
        snapshotKeyHexBytes: ByteArray,
        expectedTables: List<String>
    ): DatabaseSnapshotCounts

    fun verifyEncryptedSnapshot(
        encryptedDbFile: File,
        keyHexBytes: ByteArray,
        expectedTables: List<String>,
        maxAllowedSchemaVersion: Int
    ): DatabaseSnapshotCounts

    fun rekeyEncryptedDatabase(
        srcEncryptedFile: File,
        srcKeyHexBytes: ByteArray,
        destEncryptedFile: File,
        destKeyHexBytes: ByteArray,
        userVersion: Int
    )

    fun canOpenAsPlaintextSqlite(dbFile: File): Boolean
    fun canOpenEncryptedWithKey(dbFile: File, keyHexBytes: ByteArray): Boolean
}

class AndroidBackupDatabaseBridge(
    private val activeDbProvider: () -> DoctorAssistantDatabase?,
    private val sqlCipherBridge: EncryptedDatabaseMigrator.Companion = EncryptedDatabaseMigrator
) : BackupDatabaseBridge {

    private val plainMigratorBridge = com.example.data.local.AndroidSqlCipherBridge()

    override fun exportLiveEncryptedSnapshot(
        destSnapshotFile: File,
        snapshotKeyHexBytes: ByteArray,
        expectedTables: List<String>
    ): DatabaseSnapshotCounts {
        val db = activeDbProvider()
            ?: throw IllegalStateException("پایگاه داده فعال برای تهیه پشتیبان در دسترس نیست.")
        val keyStr = validateHexKey(snapshotKeyHexBytes)
        System.loadLibrary("sqlcipher")

        val sqliteDb = db.openHelper.writableDatabase
        // Flush committed WAL frames before exporting a self-contained snapshot.
        sqliteDb.query("PRAGMA wal_checkpoint(FULL)").use { it.moveToFirst() }
        val userVersion = sqliteDb.query("PRAGMA user_version").use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

        destSnapshotFile.parentFile?.mkdirs()
        if (destSnapshotFile.exists()) SecureFileUtils.secureDelete(destSnapshotFile)

        val escapedPath = destSnapshotFile.absolutePath.replace("'", "''")
        sqliteDb.execSQL("ATTACH DATABASE '$escapedPath' AS snap KEY '$keyStr';")
        try {
            sqliteDb.query("SELECT sqlcipher_export('snap')").use { it.moveToFirst() }
            sqliteDb.execSQL("PRAGMA snap.user_version = $userVersion;")
        } finally {
            runCatching { sqliteDb.execSQL("DETACH DATABASE snap;") }
        }

        // Verify and checkpoint the newly created encrypted snapshot (leaves zero WAL/SHM sidecars).
        return verifyEncryptedSnapshot(
            encryptedDbFile = destSnapshotFile,
            keyHexBytes = snapshotKeyHexBytes,
            expectedTables = expectedTables,
            maxAllowedSchemaVersion = BackupFormatConstants.CURRENT_DB_SCHEMA_VERSION
        )
    }

    override fun verifyEncryptedSnapshot(
        encryptedDbFile: File,
        keyHexBytes: ByteArray,
        expectedTables: List<String>,
        maxAllowedSchemaVersion: Int
    ): DatabaseSnapshotCounts {
        val snapshot = plainMigratorBridge.verifyEncryptedDatabase(
            encryptedDbFile = encryptedDbFile,
            passphraseBytes = keyHexBytes,
            expectedTables = expectedTables
        )
        if (snapshot.userVersion <= 0 || snapshot.userVersion > maxAllowedSchemaVersion) {
            throw BackupFormatException(
                BackupErrorCode.SCHEMA_VERSION_UNSUPPORTED,
                "نسخه ساختار پایگاه داده (${snapshot.userVersion}) پشتیبانی نمی‌شود."
            )
        }
        val missingTables = expectedTables.filter { it !in snapshot.tableRowCounts.keys }
        if (missingTables.isNotEmpty()) {
            throw BackupFormatException(
                BackupErrorCode.DATABASE_INTEGRITY_FAILED,
                "برخی جدول‌های ضروری پرونده پزشکی در فایل پشتیبان وجود ندارند."
            )
        }
        return snapshot
    }

    override fun rekeyEncryptedDatabase(
        srcEncryptedFile: File,
        srcKeyHexBytes: ByteArray,
        destEncryptedFile: File,
        destKeyHexBytes: ByteArray,
        userVersion: Int
    ) {
        val srcKeyStr = validateHexKey(srcKeyHexBytes)
        System.loadLibrary("sqlcipher")

        destEncryptedFile.parentFile?.mkdirs()
        cleanupDbAndSidecars(destEncryptedFile)

        val destKeyCopy = destKeyHexBytes.copyOf()
        val destDb = CipherSQLiteDatabase.openDatabase(
            destEncryptedFile.absolutePath,
            destKeyCopy,
            null,
            CipherSQLiteDatabase.OPEN_READWRITE or CipherSQLiteDatabase.CREATE_IF_NECESSARY,
            null,
            null
        )
        try {
            val escapedSrcPath = srcEncryptedFile.absolutePath.replace("'", "''")
            destDb.rawExecSQL("ATTACH DATABASE '$escapedSrcPath' AS src KEY '$srcKeyStr';")
            try {
                destDb.rawExecSQL("SELECT sqlcipher_export('main', 'src');")
                destDb.rawExecSQL("PRAGMA user_version = $userVersion;")
            } finally {
                runCatching { destDb.rawExecSQL("DETACH DATABASE src;") }
            }
            runCatching {
                destDb.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            }
        } finally {
            runCatching { destDb.close() }
            SecureFileUtils.wipeBytes(destKeyCopy)
        }
    }

    override fun canOpenAsPlaintextSqlite(dbFile: File): Boolean =
        plainMigratorBridge.canOpenAsPlaintextSqlite(dbFile)

    override fun canOpenEncryptedWithKey(dbFile: File, keyHexBytes: ByteArray): Boolean =
        plainMigratorBridge.canOpenEncryptedWithPassphrase(dbFile, keyHexBytes)

    private fun validateHexKey(bytes: ByteArray): String {
        val s = String(bytes, StandardCharsets.US_ASCII)
        require(HEX_64_REGEX.matches(s)) {
            "ساختار کلید رمزنگاری پایگاه داده نامعتبر است."
        }
        return s
    }

    private fun cleanupDbAndSidecars(base: File) {
        SecureFileUtils.secureDelete(File("${base.absolutePath}-wal"))
        SecureFileUtils.secureDelete(File("${base.absolutePath}-shm"))
        SecureFileUtils.secureDelete(File("${base.absolutePath}-journal"))
        SecureFileUtils.secureDelete(base)
    }

    companion object {
        private val HEX_64_REGEX = Regex("^[0-9a-f]{64}$")
    }
}
