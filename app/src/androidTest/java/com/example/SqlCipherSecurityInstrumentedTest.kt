package com.example

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase as PlainSQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.security.DatabaseKeyFailureReason
import com.example.core.security.DatabaseKeyManager
import com.example.core.security.DatabaseKeyStatus
import com.example.core.security.EncryptedAudioStore
import com.example.core.security.KeystoreCryptoManager
import com.example.core.security.SecureFileUtils
import com.example.data.local.AndroidSqlCipherBridge
import com.example.data.local.DatabaseSnapshotCounts
import com.example.data.local.DoctorAssistantDatabase
import com.example.data.local.EncryptedDatabaseMigrator
import com.example.data.local.MigrationResult
import com.example.data.local.SqlCipherBridge
import com.example.data.local.entity.AccountingEntryEntity
import com.example.data.local.entity.AccountingType
import com.example.data.local.entity.AppointmentEntity
import com.example.data.local.entity.AppointmentStatus
import com.example.data.local.entity.BiologicalSex
import com.example.data.local.entity.DiagnosticItemEntity
import com.example.data.local.entity.DiagnosticType
import com.example.data.local.entity.MedicalRecordEntity
import com.example.data.local.entity.PatientEntity
import com.example.data.local.entity.PrescriptionEntity
import com.example.data.local.entity.VoiceSessionEntity
import com.example.data.local.entity.VoiceSessionMode
import com.example.data.local.entity.VoiceSessionStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
 * Real Android Instrumentation tests designed to execute on a physical Android device or emulator
 * with genuine `libsqlcipher.so` and `AndroidKeyStore`.
 *
 * Isolation guarantee: Every test uses uniquely prefixed temporary files (`phase6_test_<uuid>`)
 * and removes them in `@After` so real clinical/patient data is never modified or mixed.
 *
 * Run on a connected device/emulator with:
 *   `./gradlew :app:connectedDebugAndroidTest`
 */
@RunWith(AndroidJUnit4::class)
class SqlCipherSecurityInstrumentedTest {

    private lateinit var context: Context
    private lateinit var testRunId: String
    private lateinit var testNoBackupDir: File
    private lateinit var legacyDbFile: File
    private lateinit var encryptedDbFile: File
    private lateinit var stateFile: File
    private lateinit var keyAlias: String

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        testRunId = UUID.randomUUID().toString().take(8)
        testNoBackupDir = File(context.noBackupFilesDir, "phase6_test_$testRunId").apply { mkdirs() }
        legacyDbFile = context.getDatabasePath("phase6_legacy_$testRunId.db")
        encryptedDbFile = context.getDatabasePath("phase6_enc_$testRunId.db")
        stateFile = File(testNoBackupDir, "migration.state")
        keyAlias = "phase6_test_alias_$testRunId"
        legacyDbFile.parentFile?.mkdirs()
    }

    @After
    fun tearDown() {
        listOf(legacyDbFile, encryptedDbFile).forEach { base ->
            SecureFileUtils.secureDelete(File("${base.absolutePath}-wal"))
            SecureFileUtils.secureDelete(File("${base.absolutePath}-shm"))
            SecureFileUtils.secureDelete(File("${base.absolutePath}-journal"))
            SecureFileUtils.secureDelete(File("${base.absolutePath}.migrating"))
            SecureFileUtils.secureDelete(base)
        }
        SecureFileUtils.wipeDirectoryContents(testNoBackupDir)
        testNoBackupDir.delete()
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(keyAlias)) ks.deleteEntry(keyAlias)
        }
    }

    @Test
    fun realSqlCipher_encryptsMainAndWal_rejectsWrongKeyAndPlainSqlite() = runBlocking {
        System.loadLibrary("sqlcipher")
        val passphrase = ByteArray(64) { 'a'.code.toByte() }
        val secretPatientName = "بیمار-آزمایشی-محرمانه-فاز۶"
        val secretDiagnosis = "فشار خون کنترل‌شده ۱۴/۹"

        val factory = SupportOpenHelperFactory(passphrase.copyOf(), null, true)
        val db = Room.databaseBuilder(context, DoctorAssistantDatabase::class.java, encryptedDbFile.name)
            .openHelperFactory(factory)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(DoctorAssistantDatabase.MIGRATION_1_2)
            .build()

        try {
            val pid = db.patientDao().insert(
                PatientEntity(
                    fileCode = "P-TEST-001",
                    fullName = secretPatientName,
                    nationalId = "0012345679",
                    phoneNumber = "09120000000",
                    birthDateJalali = "1370-02-15",
                    sex = BiologicalSex.FEMALE,
                    address = "نشانی آزمایشی تهران"
                )
            )
            db.medicalRecordDao().insert(
                MedicalRecordEntity(
                    patientId = pid,
                    visitDateJalali = "1405-10-08",
                    chiefComplaint = "سرگیجه",
                    diagnosis = secretDiagnosis
                )
            )

            // Check live WAL file (before checkpoint/close) does NOT leak plaintext UTF-8 Persian bytes
            val walFile = File("${encryptedDbFile.absolutePath}-wal")
            if (walFile.exists() && walFile.length() > 0L) {
                val walText = String(walFile.readBytes(), Charsets.UTF_8)
                assertFalse("WAL file leaked patient name!", walText.contains(secretPatientName))
                assertFalse("WAL file leaked diagnosis!", walText.contains(secretDiagnosis))
            }
        } finally {
            db.close()
        }

        // Main DB file checks
        assertTrue(encryptedDbFile.exists() && encryptedDbFile.length() > 0L)
        assertFalse(
            "Encrypted DB must NOT carry SQLite plaintext header",
            EncryptedDatabaseMigrator.isPlaintextSqliteHeader(encryptedDbFile)
        )
        val mainRawText = String(encryptedDbFile.readBytes(), Charsets.UTF_8)
        assertFalse("Main DB leaked patient name!", mainRawText.contains(secretPatientName))
        assertFalse("Main DB leaked diagnosis!", mainRawText.contains(secretDiagnosis))

        val bridge = AndroidSqlCipherBridge()
        assertFalse(
            "Plain Android SQLite must NOT open SQLCipher DB",
            bridge.canOpenAsPlaintextSqlite(encryptedDbFile)
        )
        assertTrue(
            "Correct passphrase must open SQLCipher DB",
            bridge.canOpenEncryptedWithPassphrase(encryptedDbFile, passphrase)
        )
        val wrongPass = ByteArray(64) { 'b'.code.toByte() }
        assertFalse(
            "Wrong passphrase must be rejected by SQLCipher",
            bridge.canOpenEncryptedWithPassphrase(encryptedDbFile, wrongPass)
        )
        // Verify PRAGMA cipher_integrity_check + integrity_check + foreign_key_check
        val snapshot = bridge.verifyEncryptedDatabase(
            encryptedDbFile,
            passphrase,
            EncryptedDatabaseMigrator.ALL_ENTITY_TABLES
        )
        assertEquals(1L, snapshot.tableRowCounts["patients"])
        assertEquals(1L, snapshot.tableRowCounts["medical_records"])
    }

    @Test
    fun realSqlCipherMigration_all7Tables_persianAndJalali_foreignKeys_andLegacyRemovedOnlyAfterVerify() = runBlocking {
        // 1. Seed a REAL plaintext Room v2 database with ALL 7 entities
        val plainDb = Room.databaseBuilder(context, DoctorAssistantDatabase::class.java, legacyDbFile.name)
            .addMigrations(DoctorAssistantDatabase.MIGRATION_1_2)
            .build()
        val p1Id: Long
        val p2Id: Long
        try {
            p1Id = plainDb.patientDao().insert(
                PatientEntity(
                    fileCode = "P-1405-101",
                    fullName = "زهرا رضایی",
                    nationalId = "0012345679",
                    phoneNumber = "09121112233",
                    birthDateJalali = "1368-05-12",
                    sex = BiologicalSex.FEMALE,
                    address = "تهران، خیابان ولیعصر"
                )
            )
            p2Id = plainDb.patientDao().insert(
                PatientEntity(
                    fileCode = "P-1405-102",
                    fullName = "علی کریمی",
                    phoneNumber = "09123334455",
                    birthDateJalali = "1359-11-29",
                    sex = BiologicalSex.MALE
                )
            )
            plainDb.medicalRecordDao().insert(
                MedicalRecordEntity(
                    patientId = p1Id,
                    visitDateJalali = "1405-10-08",
                    chiefComplaint = "سردرد دو روزه",
                    diagnosis = "سردرد تنشی"
                )
            )
            plainDb.medicalRecordDao().insert(
                MedicalRecordEntity(
                    patientId = p2Id,
                    visitDateJalali = "1405-10-07",
                    chiefComplaint = "تب و سرفه"
                )
            )
            plainDb.appointmentDao().insert(
                AppointmentEntity(
                    patientId = p1Id,
                    patientNameSnapshot = "زهرا رضایی",
                    dateJalali = "1405-10-12",
                    timeSlot = "10:30",
                    reason = "ویزیت پیگیری",
                    status = AppointmentStatus.SCHEDULED
                )
            )
            plainDb.prescriptionDao().insert(
                PrescriptionEntity(
                    patientId = p1Id,
                    dateJalali = "1405-10-08",
                    medicationsJson = """[{"name":"استامینوفن ۵۰۰","dosage":"۱ قرص","frequency":"هر ۸ ساعت"}]""",
                    instructions = "پس از غذا"
                )
            )
            plainDb.diagnosticItemDao().insert(
                DiagnosticItemEntity(
                    patientId = p2Id,
                    type = DiagnosticType.LAB_RESULT,
                    title = "CBC",
                    dateJalali = "1405-10-07"
                )
            )
            plainDb.accountingDao().insert(
                AccountingEntryEntity(
                    patientId = p1Id,
                    type = AccountingType.INCOME,
                    category = "ویزیت",
                    amountToman = 500_000L,
                    dateJalali = "1405-10-08",
                    description = "ویزیت تخصصی"
                )
            )
            plainDb.voiceSessionDao().insert(
                VoiceSessionEntity(
                    patientId = p1Id,
                    engineType = "VOSK_OFFLINE",
                    mode = VoiceSessionMode.FREE_DICTATION,
                    transcriptText = "یادداشت صوتی آزمایشی فارسی",
                    status = VoiceSessionStatus.DRAFT,
                    dateJalali = "1405-10-08"
                )
            )
        } finally {
            plainDb.close()
        }

        assertTrue(EncryptedDatabaseMigrator.isPlaintextSqliteHeader(legacyDbFile))

        // 2. Migrate with REAL Android Keystore key + REAL SQLCipher bridge
        val vault = KeystoreCryptoManager(keyAlias)
        val keyManager = DatabaseKeyManager(testNoBackupDir, vault, { encryptedDbFile })
        val keyRes = keyManager.obtainDatabaseKey()
        assertTrue(keyRes is DatabaseKeyStatus.Ready)
        val passphrase = (keyRes as DatabaseKeyStatus.Ready).passphraseBytes

        val migrator = EncryptedDatabaseMigrator(
            legacyDbFile = legacyDbFile,
            encryptedDbFile = encryptedDbFile,
            stateFile = stateFile,
            bridge = AndroidSqlCipherBridge()
        )
        val migRes = migrator.migrateIfNeeded(passphrase.copyOf())
        assertTrue("Expected MigrationResult.Ready, got $migRes", migRes is MigrationResult.Ready)
        assertTrue((migRes as MigrationResult.Ready).migratedFromLegacy)
        assertFalse("Legacy plaintext DB must be deleted after full verification", legacyDbFile.exists())
        assertTrue(encryptedDbFile.exists())
        assertFalse(EncryptedDatabaseMigrator.isPlaintextSqliteHeader(encryptedDbFile))

        // 3. Reopen encrypted DB through Room + verify exact Persian strings, Jalali dates, FKs, zero duplicates
        val encDb = Room.databaseBuilder(context, DoctorAssistantDatabase::class.java, encryptedDbFile.name)
            .openHelperFactory(SupportOpenHelperFactory(passphrase, null, true))
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(DoctorAssistantDatabase.MIGRATION_1_2)
            .build()
        try {
            val patients = encDb.patientDao().observeAll().first()
            assertEquals(2, patients.size)
            assertEquals("زهرا رضایی", patients.first { it.id == p1Id }.fullName)
            assertEquals("1368-05-12", patients.first { it.id == p1Id }.birthDateJalali)
            assertEquals(2, encDb.medicalRecordDao().observeAll().first().size)
            assertEquals(1, encDb.appointmentDao().observeTotalCount().first())
            assertEquals(1, encDb.prescriptionDao().observeCount().first())
            assertEquals(1, encDb.diagnosticItemDao().observeCount().first())
            assertEquals(1, encDb.accountingDao().observeAll().first().size)
            assertEquals(1, encDb.voiceSessionDao().observeAll().first().size)
            assertEquals("یادداشت صوتی آزمایشی فارسی", encDb.voiceSessionDao().observeAll().first().first().transcriptText)
        } finally {
            encDb.close()
        }
    }

    @Test
    fun realSqlCipherMigration_crashMidMigration_preservesLegacyDb_andRetriesCleanly() = runBlocking {
        val plainDb = Room.databaseBuilder(context, DoctorAssistantDatabase::class.java, legacyDbFile.name)
            .addMigrations(DoctorAssistantDatabase.MIGRATION_1_2)
            .build()
        try {
            plainDb.patientDao().insert(
                PatientEntity(fileCode = "P-CRASH-1", fullName = "بیمار حفظ‌شده", sex = BiologicalSex.MALE)
            )
        } finally {
            plainDb.close()
        }

        val realBridge = AndroidSqlCipherBridge()
        val failingBridge = object : SqlCipherBridge by realBridge {
            override fun exportPlaintextToEncrypted(
                plaintextDbFile: File,
                tempEncryptedDbFile: File,
                passphraseBytes: ByteArray,
                userVersion: Int
            ) {
                tempEncryptedDbFile.writeBytes("PARTIAL".toByteArray())
                throw RuntimeException("Simulated crash")
            }
        }

        val vault = KeystoreCryptoManager(keyAlias)
        val keyStatus = DatabaseKeyManager(testNoBackupDir, vault, { encryptedDbFile }).obtainDatabaseKey()
        val passphrase = (keyStatus as DatabaseKeyStatus.Ready).passphraseBytes

        val firstAttempt = EncryptedDatabaseMigrator(
            legacyDbFile, encryptedDbFile, stateFile, failingBridge
        ).migrateIfNeeded(passphrase.copyOf())
        assertTrue(firstAttempt is MigrationResult.Failed)
        assertTrue("Legacy plaintext DB must stay intact on crash", legacyDbFile.exists())
        assertFalse(encryptedDbFile.exists())

        val retryAttempt = EncryptedDatabaseMigrator(
            legacyDbFile, encryptedDbFile, stateFile, realBridge
        ).migrateIfNeeded(passphrase.copyOf())
        assertTrue(retryAttempt is MigrationResult.Ready)
        assertEquals(1L, (retryAttempt as MigrationResult.Ready).verifiedSnapshot?.tableRowCounts?.get("patients"))
        SecureFileUtils.wipeBytes(passphrase)
    }

    @Test
    fun realAndroidKeystore_survivesKeyManagerRecreation_andBlocksOverwriteOnKeyLoss() {
        val vault = KeystoreCryptoManager(keyAlias)
        val mgr1 = DatabaseKeyManager(testNoBackupDir, vault, { encryptedDbFile })
        val first = mgr1.obtainDatabaseKey()
        assertTrue(first is DatabaseKeyStatus.Ready)
        val key1 = (first as DatabaseKeyStatus.Ready).passphraseBytes.copyOf()

        // Simulate app restart
        val mgr2 = DatabaseKeyManager(testNoBackupDir, KeystoreCryptoManager(keyAlias), { encryptedDbFile })
        val second = mgr2.obtainDatabaseKey()
        assertTrue(second is DatabaseKeyStatus.Ready)
        assertArrayEquals(key1, (second as DatabaseKeyStatus.Ready).passphraseBytes)

        // Simulate permanent Keystore key deletion while encrypted DB exists
        encryptedDbFile.writeBytes("EXISTING_DATA".toByteArray())
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.deleteEntry(keyAlias)

        val afterLoss = mgr2.obtainDatabaseKey()
        assertTrue(afterLoss is DatabaseKeyStatus.Unavailable)
        assertEquals(
            DatabaseKeyFailureReason.KEY_LOST_FOR_EXISTING_DATABASE,
            (afterLoss as DatabaseKeyStatus.Unavailable).reason
        )
        assertEquals("EXISTING_DATA", encryptedDbFile.readText())
    }

    @Test
    fun realAndroidKeystore_encryptedAudioStore_roundTripsAndRejectsTamper() {
        val keyMgr = KeystoreCryptoManager(keyAlias)
        val store = EncryptedAudioStore { keyMgr.getOrCreateSecretKey() }
        val plain = File(testNoBackupDir, "voice.wav")
        val enc = File(testNoBackupDir, "voice.wav.enc")
        val out = File(testNoBackupDir, "voice_restored.wav")

        val data = ByteArray(90_000).also { SecureRandom().nextBytes(it) }
        plain.writeBytes(data)

        assertTrue(store.encryptFile(plain, enc).isSuccess)
        assertTrue(store.decryptFile(enc, out).isSuccess)
        assertArrayEquals(data, out.readBytes())

        val tampered = enc.readBytes()
        tampered[tampered.lastIndex - 5] = (tampered[tampered.lastIndex - 5].toInt() xor 0xAA).toByte()
        val tamperedFile = File(testNoBackupDir, "tampered.enc").apply { writeBytes(tampered) }
        assertTrue(store.decryptFile(tamperedFile, File(testNoBackupDir, "tampered.wav")).isFailure)
    }

    @Test
    fun manifestAndBackupFlags_areHardenedOnRealAndroidPackage() {
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_ACTIVITIES
        )
        val perms = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertFalse(perms.contains("android.permission.READ_EXTERNAL_STORAGE"))
        assertFalse(perms.contains("android.permission.WRITE_EXTERNAL_STORAGE"))
        assertFalse(perms.contains("android.permission.READ_MEDIA_IMAGES"))
        assertFalse(perms.contains("android.permission.READ_MEDIA_VIDEO"))
    }
}
