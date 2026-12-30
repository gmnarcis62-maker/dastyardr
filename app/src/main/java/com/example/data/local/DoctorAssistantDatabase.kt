package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import com.example.data.local.dao.AccountingDao
import com.example.data.local.dao.AppointmentDao
import com.example.data.local.dao.DiagnosticItemDao
import com.example.data.local.dao.MedicalRecordDao
import com.example.data.local.dao.PatientDao
import com.example.data.local.dao.PrescriptionDao
import com.example.data.local.dao.VoiceSessionDao
import com.example.data.local.entity.AccountingEntryEntity
import com.example.data.local.entity.AppointmentEntity
import com.example.data.local.entity.DiagnosticItemEntity
import com.example.data.local.entity.MedicalRecordEntity
import com.example.data.local.entity.PatientEntity
import com.example.data.local.entity.PrescriptionEntity
import com.example.data.local.entity.VoiceSessionEntity

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Database(
    entities = [
        PatientEntity::class,
        MedicalRecordEntity::class,
        AppointmentEntity::class,
        PrescriptionEntity::class,
        DiagnosticItemEntity::class,
        AccountingEntryEntity::class,
        VoiceSessionEntity::class
    ],
    version = 2,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class DoctorAssistantDatabase : RoomDatabase() {
    abstract fun patientDao(): PatientDao
    abstract fun medicalRecordDao(): MedicalRecordDao
    abstract fun appointmentDao(): AppointmentDao
    abstract fun prescriptionDao(): PrescriptionDao
    abstract fun diagnosticItemDao(): DiagnosticItemDao
    abstract fun accountingDao(): AccountingDao
    abstract fun voiceSessionDao(): VoiceSessionDao

    companion object {
        const val LEGACY_DATABASE_NAME = "doctor_assistant_local.db"
        const val DATABASE_NAME = LEGACY_DATABASE_NAME
        const val ENCRYPTED_DATABASE_NAME = "doctor_assistant_encrypted.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE patients ADD COLUMN address TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_patients_phone_number ON patients (phone_number)"
                )
            }
        }

        /**
         * Creates the production full-AES-256 SQLCipher-encrypted Room database.
         * Both the primary database file and WAL journal pages are encrypted transparently.
         * [passphraseBytes] is automatically zeroed by SQLCipher when `clearPassphrase = true`.
         */
        fun createEncrypted(
            context: Context,
            passphraseBytes: ByteArray
        ): DoctorAssistantDatabase {
            System.loadLibrary("sqlcipher")
            val factory = SupportOpenHelperFactory(
                passphraseBytes,
                null,
                true
            )
            return Room.databaseBuilder(
                context.applicationContext,
                DoctorAssistantDatabase::class.java,
                ENCRYPTED_DATABASE_NAME
            )
                .openHelperFactory(factory)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .addMigrations(MIGRATION_1_2)
                .build()
        }

        @Deprecated(
            message = "Use createEncrypted() with Android Keystore-protected passphrase for all production databases.",
            replaceWith = ReplaceWith("createEncrypted(context, passphraseBytes)")
        )
        fun create(context: Context): DoctorAssistantDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                DoctorAssistantDatabase::class.java,
                DATABASE_NAME
            )
                .addMigrations(MIGRATION_1_2)
                .build()
    }
}
