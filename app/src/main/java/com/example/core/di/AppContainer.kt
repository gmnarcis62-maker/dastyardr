package com.example.core.di

import android.content.Context
import com.example.core.backup.AndroidBackupDatabaseBridge
import com.example.core.backup.EncryptedBackupManager
import com.example.core.network.AndroidNetworkMonitor
import com.example.core.network.NetworkMonitor
import com.example.core.preferences.AppPreferencesRepository
import com.example.core.security.DatabaseKeyManager
import com.example.core.security.DatabaseKeyStatus
import com.example.core.security.EncryptedAudioStore
import com.example.core.security.KeystoreCryptoManager
import com.example.core.security.SecretVault
import com.example.core.security.SecureFileUtils
import com.example.data.local.DoctorAssistantDatabase
import com.example.data.local.EncryptedDatabaseMigrator
import com.example.data.local.MigrationResult
import com.example.data.repository.AccountingRepository
import com.example.data.repository.AppointmentRepository
import com.example.data.repository.ClinicalRepository
import com.example.data.repository.PatientRepository
import com.example.data.repository.VoiceSessionRepository
import com.example.speech.SpeechEngineManager
import com.example.speech.android.AndroidSpeechEngine
import com.example.speech.audio.AudioCaptureEngine
import com.example.speech.ditfa.DitfaOnlineSpeechEngine
import com.example.speech.vosk.VoskModelManager
import com.example.speech.vosk.VoskOfflineSpeechEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface DatabaseInitState {
    data object Initializing : DatabaseInitState
    data class Ready(val migratedFromLegacy: Boolean = false) : DatabaseInitState
    data class RecoveryRequired(
        val titleFa: String,
        val messageFa: String,
        val hasExistingEncryptedDb: Boolean,
        val hasLegacyPlaintextDb: Boolean
    ) : DatabaseInitState
}

/**
 * Manual dependency injection container for Doctor Assistant.
 * Keeps architecture clean, testable, and free from heavy annotation-processing DI frameworks.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val dbInitMutex = Mutex()

    val secretVault: SecretVault by lazy {
        KeystoreCryptoManager(KeystoreCryptoManager.DEFAULT_KEY_ALIAS)
    }
    private val dbKeyVault: SecretVault by lazy {
        KeystoreCryptoManager(KeystoreCryptoManager.DB_WRAP_KEY_ALIAS)
    }
    private val audioKeyManager: KeystoreCryptoManager by lazy {
        KeystoreCryptoManager(KeystoreCryptoManager.AUDIO_AES_KEY_ALIAS)
    }
    val encryptedAudioStore: EncryptedAudioStore by lazy {
        EncryptedAudioStore { audioKeyManager.getOrCreateSecretKey() }
    }
    val databaseKeyManager: DatabaseKeyManager by lazy {
        DatabaseKeyManager(
            context = appContext,
            encryptedDbName = DoctorAssistantDatabase.ENCRYPTED_DATABASE_NAME,
            keyVault = dbKeyVault
        )
    }
    val databaseMigrator: EncryptedDatabaseMigrator by lazy {
        EncryptedDatabaseMigrator(
            context = appContext,
            legacyDbName = DoctorAssistantDatabase.LEGACY_DATABASE_NAME,
            encryptedDbName = DoctorAssistantDatabase.ENCRYPTED_DATABASE_NAME
        )
    }

    val networkMonitor: NetworkMonitor by lazy { AndroidNetworkMonitor(appContext) }
    val preferencesRepository: AppPreferencesRepository by lazy {
        AppPreferencesRepository(appContext, secretVault)
    }

    private val _databaseInitState = MutableStateFlow<DatabaseInitState>(DatabaseInitState.Initializing)
    val databaseInitState: StateFlow<DatabaseInitState> = _databaseInitState.asStateFlow()

    private val _databaseGeneration = MutableStateFlow(0)
    val databaseGeneration: StateFlow<Int> = _databaseGeneration.asStateFlow()

    @Volatile
    private var activeDatabase: DoctorAssistantDatabase? = null

    val database: DoctorAssistantDatabase
        get() = activeDatabase
            ?: throw IllegalStateException("پایگاه داده رمزنگاری‌شده هنوز آماده نیست.")

    val encryptedBackupManager: EncryptedBackupManager by lazy {
        EncryptedBackupManager(
            noBackupDir = appContext.noBackupFilesDir,
            encryptedDbFileProvider = {
                appContext.getDatabasePath(DoctorAssistantDatabase.ENCRYPTED_DATABASE_NAME)
            },
            databaseKeyManager = databaseKeyManager,
            bridge = AndroidBackupDatabaseBridge(activeDbProvider = { activeDatabase }),
            exportSettings = { preferencesRepository.exportPortableSettings() },
            importSettings = { payload -> preferencesRepository.importPortableSettings(payload) },
            closeActiveDatabase = { closeActiveDatabaseForRestore() },
            reopenAndVerifyDatabase = { reopenAndVerifyDatabaseAfterRestore() }
        )
    }

    private val _restoreNoticeFa = MutableStateFlow<String?>(null)
    val restoreNoticeFa: StateFlow<String?> = _restoreNoticeFa.asStateFlow()

    fun consumeRestoreNotice() {
        _restoreNoticeFa.value = null
    }

    fun publishRestoreNotice(messageFa: String) {
        _restoreNoticeFa.value = messageFa
    }

    suspend fun countExistingRecordsSafely(): Long = withContext(Dispatchers.IO) {
        val db = activeDatabase ?: return@withContext 0L
        runCatching {
            val sql = db.openHelper.readableDatabase
            val tables = listOf(
                "patients",
                "medical_records",
                "appointments",
                "prescriptions",
                "diagnostic_items",
                "accounting_entries",
                "voice_sessions"
            )
            tables.sumOf { table ->
                sql.query("SELECT COUNT(*) FROM `$table`").use { c ->
                    if (c.moveToFirst()) c.getLong(0) else 0L
                }
            }
        }.getOrDefault(0L)
    }

    private suspend fun closeActiveDatabaseForRestore() {
        dbInitMutex.withLock {
            val old = activeDatabase
            activeDatabase = null
            runCatching { old?.close() }
            clearCachedRepositories()
        }
    }

    private suspend fun reopenAndVerifyDatabaseAfterRestore(): Boolean {
        return withContext(Dispatchers.IO) {
            dbInitMutex.withLock {
                val keyStatus = databaseKeyManager.obtainDatabaseKey()
                val passForRoom = when (keyStatus) {
                    is DatabaseKeyStatus.Ready -> keyStatus.passphraseBytes
                    is DatabaseKeyStatus.Unavailable -> return@withLock false
                }
                try {
                    val db = DoctorAssistantDatabase.createEncrypted(appContext, passForRoom)
                    db.openHelper.writableDatabase
                    activeDatabase = db
                    clearCachedRepositories()
                    _databaseGeneration.value = _databaseGeneration.value + 1
                    _databaseInitState.value = DatabaseInitState.Ready(migratedFromLegacy = false)
                    true
                } catch (_: Throwable) {
                    SecureFileUtils.wipeBytes(passForRoom)
                    false
                }
            }
        }
    }

    /**
     * Safely initializes the SQLCipher-encrypted Room database on a background dispatcher:
     * 1. Obtains/unwraps the 256-bit DB key from Android Keystore (never regenerates if lost!).
     * 2. Runs crash-safe migration from legacy plaintext Room DB if present.
     * 3. Opens the encrypted Room DB and verifies readiness.
     */
    suspend fun initializeDatabaseSafely(): DatabaseInitState = withContext(Dispatchers.IO) {
        dbInitMutex.withLock {
            val existing = activeDatabase
            if (existing != null) {
                return@withLock _databaseInitState.value
            }

            _databaseInitState.value = DatabaseInitState.Initializing

            // Recover cleanly if the process/device died mid-restore swap before touching Room or Keystore.
            runCatching { encryptedBackupManager.recoverInterruptedRestoreIfNeeded() }

            val legacyExists = appContext
                .getDatabasePath(DoctorAssistantDatabase.LEGACY_DATABASE_NAME)
                .let { it.exists() && it.length() > 0L }
            val encryptedExists = appContext
                .getDatabasePath(DoctorAssistantDatabase.ENCRYPTED_DATABASE_NAME)
                .let { it.exists() && it.length() > 0L }

            val keyStatus = databaseKeyManager.obtainDatabaseKey()
            val passphraseBytes = when (keyStatus) {
                is DatabaseKeyStatus.Ready -> keyStatus.passphraseBytes
                is DatabaseKeyStatus.Unavailable -> {
                    val state = DatabaseInitState.RecoveryRequired(
                        titleFa = "قفل امنیتی پایگاه داده فعال شد",
                        messageFa = keyStatus.userMessageFa,
                        hasExistingEncryptedDb = keyStatus.hasExistingEncryptedDb,
                        hasLegacyPlaintextDb = legacyExists
                    )
                    _databaseInitState.value = state
                    return@withLock state
                }
            }

            var passForRoom: ByteArray? = null
            try {
                // Keep a separate copy for Room so migrator checks never wipe Room's bytes prematurely
                passForRoom = passphraseBytes.copyOf()
                val migrationResult = databaseMigrator.migrateIfNeeded(passphraseBytes)
                SecureFileUtils.wipeBytes(passphraseBytes)

                when (migrationResult) {
                    is MigrationResult.Failed -> {
                        SecureFileUtils.wipeBytes(passForRoom)
                        passForRoom = null
                        val state = DatabaseInitState.RecoveryRequired(
                            titleFa = "مهاجرت امن پایگاه داده متوقف شد",
                            messageFa = migrationResult.reasonFa,
                            hasExistingEncryptedDb = encryptedExists,
                            hasLegacyPlaintextDb = migrationResult.legacyPreserved || legacyExists
                        )
                        _databaseInitState.value = state
                        return@withLock state
                    }
                    is MigrationResult.Ready -> {
                        val db = DoctorAssistantDatabase.createEncrypted(appContext, passForRoom)
                        // Touch openHelper once to confirm the encrypted DB opens cleanly right now
                        db.openHelper.writableDatabase
                        passForRoom = null // clearPassphrase=true wipes it inside SQLCipher
                        activeDatabase = db
                        clearCachedRepositories()
                        _databaseGeneration.value = _databaseGeneration.value + 1
                        val ready = DatabaseInitState.Ready(
                            migratedFromLegacy = migrationResult.migratedFromLegacy
                        )
                        _databaseInitState.value = ready
                        return@withLock ready
                    }
                }
            } catch (_: Throwable) {
                SecureFileUtils.wipeBytes(passphraseBytes)
                SecureFileUtils.wipeBytes(passForRoom)
                val state = DatabaseInitState.RecoveryRequired(
                    titleFa = "خطا در باز کردن پایگاه داده رمزنگاری‌شده",
                    messageFa = "دسترسی امن به پایگاه داده انجام نشد. برای جلوگیری از حذف یا بازنویسی پرونده‌ها، هیچ دیتابیس جدیدی ساخته نشد.",
                    hasExistingEncryptedDb = encryptedExists,
                    hasLegacyPlaintextDb = legacyExists
                )
                _databaseInitState.value = state
                return@withLock state
            }
        }
    }

    @Volatile private var cachedPatientRepo: PatientRepository? = null
    @Volatile private var cachedClinicalRepo: ClinicalRepository? = null
    @Volatile private var cachedAppointmentRepo: AppointmentRepository? = null
    @Volatile private var cachedAccountingRepo: AccountingRepository? = null
    @Volatile private var cachedVoiceSessionRepo: VoiceSessionRepository? = null

    private fun clearCachedRepositories() {
        cachedPatientRepo = null
        cachedClinicalRepo = null
        cachedAppointmentRepo = null
        cachedAccountingRepo = null
        cachedVoiceSessionRepo = null
    }

    val patientRepository: PatientRepository
        get() = cachedPatientRepo ?: PatientRepository(database.patientDao()).also {
            cachedPatientRepo = it
        }
    val clinicalRepository: ClinicalRepository
        get() = cachedClinicalRepo ?: ClinicalRepository(
            database.medicalRecordDao(),
            database.prescriptionDao(),
            database.diagnosticItemDao()
        ).also { cachedClinicalRepo = it }
    val appointmentRepository: AppointmentRepository
        get() = cachedAppointmentRepo ?: AppointmentRepository(database.appointmentDao()).also {
            cachedAppointmentRepo = it
        }
    val accountingRepository: AccountingRepository
        get() = cachedAccountingRepo ?: AccountingRepository(database.accountingDao()).also {
            cachedAccountingRepo = it
        }
    val voiceSessionRepository: VoiceSessionRepository
        get() = cachedVoiceSessionRepo ?: VoiceSessionRepository(database.voiceSessionDao()).also {
            cachedVoiceSessionRepo = it
        }

    val voskModelManager: VoskModelManager by lazy { VoskModelManager(appContext) }
    val audioCaptureEngine: AudioCaptureEngine by lazy {
        AudioCaptureEngine(appContext)
    }
    val androidSpeechEngine: AndroidSpeechEngine by lazy {
        AndroidSpeechEngine(appContext, preferencesRepository, networkMonitor)
    }
    val voskOfflineSpeechEngine: VoskOfflineSpeechEngine by lazy {
        VoskOfflineSpeechEngine(voskModelManager)
    }
    val ditfaOnlineSpeechEngine: DitfaOnlineSpeechEngine by lazy {
        DitfaOnlineSpeechEngine(networkMonitor, preferencesRepository)
    }
    val speechEngineManager: SpeechEngineManager by lazy {
        SpeechEngineManager(
            voskModelManager = voskModelManager,
            voskEngine = voskOfflineSpeechEngine,
            ditfaEngine = ditfaOnlineSpeechEngine,
            preferencesRepository = preferencesRepository,
            networkMonitor = networkMonitor,
            androidSpeechEngine = androidSpeechEngine
        )
    }
}
