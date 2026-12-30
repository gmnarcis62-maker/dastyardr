package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.backup.AndroidBackupDatabaseBridge
import com.example.core.backup.BackupCreateResult
import com.example.core.backup.BackupInspectResult
import com.example.core.backup.BackupRestoreResult
import com.example.core.backup.BackupSettingsPayload
import com.example.core.backup.EncryptedBackupManager
import com.example.core.security.DatabaseKeyManager
import com.example.core.security.DatabaseKeyStatus
import com.example.core.security.KeystoreCryptoManager
import com.example.core.security.SecureFileUtils
import com.example.data.local.DoctorAssistantDatabase
import com.example.data.local.EncryptedDatabaseMigrator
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.util.UUID

/**
 * Real Android Instrumentation tests for Phase 7 portable backup/restore using genuine
 * `libsqlcipher.so` (WAL mode) and two distinct `AndroidKeyStore` aliases simulating two phones.
 *
 * Isolation guarantee: uses uniquely prefixed temp files & Keystore aliases cleaned in `@After`.
 * Execute on a real device/emulator via: `./gradlew :app:connectedDebugAndroidTest`
 */
@RunWith(AndroidJUnit4::class)
class Phase7BackupInstrumentedTest {

    private lateinit var context: Context
    private lateinit var runId: String
    private lateinit var dirA: File
    private lateinit var dirB: File
    private lateinit var dbFileA: File
    private lateinit var dbFileB: File
    private lateinit var aliasA: String
    private lateinit var aliasB: String

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        runId = UUID.randomUUID().toString().take(8)
        dirA = File(context.noBackupFilesDir, "phase7_a_$runId").apply { mkdirs() }
        dirB = File(context.noBackupFilesDir, "phase7_b_$runId").apply { mkdirs() }
        dbFileA = context.getDatabasePath("phase7_db_a_$runId.db")
        dbFileB = context.getDatabasePath("phase7_db_b_$runId.db")
        aliasA = "phase7_ks_a_$runId"
        aliasB = "phase7_ks_b_$runId"
    }

    @After
    fun tearDown() {
        listOf(dbFileA, dbFileB).forEach { f ->
            listOf("-wal", "-shm", "-journal", ".restore_tmp", ".rollback").forEach { suffix ->
                SecureFileUtils.secureDelete(File("${f.absolutePath}$suffix"))
            }
            SecureFileUtils.secureDelete(f)
        }
        SecureFileUtils.wipeDirectoryContents(dirA)
        SecureFileUtils.wipeDirectoryContents(dirB)
        dirA.delete()
        dirB.delete()
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(aliasA)) ks.deleteEntry(aliasA)
            if (ks.containsAlias(aliasB)) ks.deleteEntry(aliasB)
        }
    }

    @Test
    fun realSqlCipherWalBackup_restoresOntoDifferentAndroidKeystore_withAll7TablesAndPersianData() = runBlocking {
        System.loadLibrary("sqlcipher")

        // 1. Open encrypted WAL-mode Room DB on "Phone A" with Keystore alias A
        val vaultA = KeystoreCryptoManager(aliasA)
        val keyMgrA = DatabaseKeyManager(dirA, vaultA, { dbFileA })
        val passA = (keyMgrA.obtainDatabaseKey() as DatabaseKeyStatus.Ready).passphraseBytes
        val dbA = Room.databaseBuilder(context, DoctorAssistantDatabase::class.java, dbFileA.name)
            .openHelperFactory(SupportOpenHelperFactory(passA.copyOf(), null, true))
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(DoctorAssistantDatabase.MIGRATION_1_2)
            .build()

        val p1Id: Long
        try {
            p1Id = dbA.patientDao().insert(
                PatientEntity(
                    fileCode = "P-1405-700",
                    fullName = "مهسا کریمی",
                    nationalId = "0012345679",
                    phoneNumber = "09120001122",
                    birthDateJalali = "1372-04-20",
                    sex = BiologicalSex.FEMALE,
                    address = "شیراز، خیابان زند"
                )
            )
            dbA.medicalRecordDao().insert(
                MedicalRecordEntity(
                    patientId = p1Id,
                    visitDateJalali = "1405-10-08",
                    chiefComplaint = "درد قفسه سینه",
                    diagnosis = "اسپاسم عضلانی"
                )
            )
            dbA.appointmentDao().insert(
                AppointmentEntity(
                    patientId = p1Id,
                    patientNameSnapshot = "مهسا کریمی",
                    dateJalali = "1405-10-15",
                    timeSlot = "11:00",
                    reason = "کنترل نوار قلب",
                    status = AppointmentStatus.SCHEDULED
                )
            )
            dbA.prescriptionDao().insert(
                PrescriptionEntity(
                    patientId = p1Id,
                    dateJalali = "1405-10-08",
                    medicationsJson = """[{"name":"ایبوپروفن ۴۰۰","dosage":"۱ قرص"}]""",
                    instructions = "همراه غذا"
                )
            )
            dbA.diagnosticItemDao().insert(
                DiagnosticItemEntity(
                    patientId = p1Id,
                    type = DiagnosticType.ECG,
                    title = "ECG پایه",
                    dateJalali = "1405-10-08"
                )
            )
            dbA.accountingDao().insert(
                AccountingEntryEntity(
                    patientId = p1Id,
                    type = AccountingType.INCOME,
                    category = "ویزیت",
                    amountToman = 650_000L,
                    dateJalali = "1405-10-08"
                )
            )
            dbA.voiceSessionDao().insert(
                VoiceSessionEntity(
                    patientId = p1Id,
                    engineType = "VOSK_OFFLINE",
                    mode = VoiceSessionMode.FREE_DICTATION,
                    transcriptText = "نتیجه معاینه فارسی پایدار",
                    status = VoiceSessionStatus.DRAFT,
                    dateJalali = "1405-10-08"
                )
            )

            // 2. Create live encrypted backup directly while Phone A DB is open in WAL mode
            val backupOut = ByteArrayOutputStream()
            val backupPassword = "PhoneTransfer#1405!".toCharArray()
            val managerA = EncryptedBackupManager(
                noBackupDir = dirA,
                encryptedDbFileProvider = { dbFileA },
                databaseKeyManager = keyMgrA,
                bridge = AndroidBackupDatabaseBridge(activeDbProvider = { dbA }),
                exportSettings = { BackupSettingsPayload(doctorName = "دکتر ناصری", clinicName = "مطب مرکزی") },
                importSettings = {},
                closeActiveDatabase = {},
                reopenAndVerifyDatabase = { true }
            )
            val created = managerA.createBackup(
                outputStreamProvider = { backupOut },
                passwordChars = backupPassword.copyOf(),
                displayFileName = "phone_transfer.dabak",
                createdAtEpochMs = System.currentTimeMillis(),
                createdDateJalali = "1405-10-08"
            )
            assertTrue("Backup create failed: $created", created is BackupCreateResult.Success)
            val backupBytes = backupOut.toByteArray()

            // Verify raw backup bytes contain zero plaintext Persian text
            val raw = String(backupBytes, Charsets.UTF_8)
            assertFalse(raw.contains("مهسا کریمی"))
            assertFalse(raw.contains("دکتر ناصری"))

            // 3. Simulate restoring onto "Phone B" with a completely different Android Keystore alias B
            val vaultB = KeystoreCryptoManager(aliasB)
            val keyMgrB = DatabaseKeyManager(dirB, vaultB, { dbFileB })
            var restoredSettings: BackupSettingsPayload? = null
            val managerB = EncryptedBackupManager(
                noBackupDir = dirB,
                encryptedDbFileProvider = { dbFileB },
                databaseKeyManager = keyMgrB,
                bridge = AndroidBackupDatabaseBridge(activeDbProvider = { null }),
                exportSettings = { BackupSettingsPayload() },
                importSettings = { restoredSettings = it },
                closeActiveDatabase = {},
                reopenAndVerifyDatabase = { true }
            )

            val inspect = managerB.inspectBackup(
                { ByteArrayInputStream(backupBytes) },
                backupBytes.size.toLong(),
                backupPassword.copyOf()
            )
            assertTrue(inspect is BackupInspectResult.Valid)
            assertEquals(7L, (inspect as BackupInspectResult.Valid).summary.totalRecords)

            val restore = managerB.restoreBackup(
                { ByteArrayInputStream(backupBytes) },
                backupBytes.size.toLong(),
                backupPassword.copyOf()
            )
            assertTrue("Restore failed: $restore", restore is BackupRestoreResult.Success)
            assertEquals("دکتر ناصری", restoredSettings?.doctorName)
            assertFalse(EncryptedDatabaseMigrator.isPlaintextSqliteHeader(dbFileB))

            // 4. Open restored DB on Phone B using ONLY Phone B's Keystore key
            val passB = (keyMgrB.obtainDatabaseKey() as DatabaseKeyStatus.Ready).passphraseBytes
            val dbB = Room.databaseBuilder(context, DoctorAssistantDatabase::class.java, dbFileB.name)
                .openHelperFactory(SupportOpenHelperFactory(passB, null, true))
                .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                .addMigrations(DoctorAssistantDatabase.MIGRATION_1_2)
                .build()
            try {
                val patients = dbB.patientDao().observeAll().first()
                assertEquals(1, patients.size)
                assertEquals("مهسا کریمی", patients.first().fullName)
                assertEquals("1372-04-20", patients.first().birthDateJalali)
                assertEquals(1, dbB.medicalRecordDao().observeAll().first().size)
                assertEquals(1, dbB.appointmentDao().observeTotalCount().first())
                assertEquals(1, dbB.prescriptionDao().observeCount().first())
                assertEquals(1, dbB.diagnosticItemDao().observeCount().first())
                assertEquals(1, dbB.accountingDao().observeAll().first().size)
                assertEquals("نتیجه معاینه فارسی پایدار", dbB.voiceSessionDao().observeAll().first().first().transcriptText)
            } finally {
                dbB.close()
            }
        } finally {
            dbA.close()
            SecureFileUtils.wipeBytes(passA)
        }
    }
}
