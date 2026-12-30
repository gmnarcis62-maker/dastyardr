package com.example.core.backup

import com.example.core.security.DatabaseKeyManager
import com.example.core.security.DatabaseKeyStatus
import com.example.core.security.SecureFileUtils
import com.example.data.local.EncryptedDatabaseMigrator
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Orchestrates portable, password-protected, end-to-end encrypted backup & atomic restore
 * for Doctor Assistant — completely independent of the source phone's Android Keystore.
 *
 * Security & durability properties:
 * - Zero plaintext database files ever written to disk (inner `database.db` stays SQLCipher-encrypted
 *   with a fresh ephemeral 256-bit key stored strictly inside the AES-256-GCM authenticated payload).
 * - Strict anti Zip-Slip / Zip-Bomb validation (allowlisted entries, path checks, byte caps).
 * - Exponential rate-limiting against brute-force guessing via [BackupAttemptGuard].
 * - Atomic restore with verified rollback copy: if ANY step fails, existing DB remains intact.
 * - Independent of source device's Android Keystore: re-keys into the target device's local key.
 */
class EncryptedBackupManager(
    private val noBackupDir: File,
    private val encryptedDbFileProvider: () -> File,
    private val databaseKeyManager: DatabaseKeyManager,
    private val bridge: BackupDatabaseBridge,
    private val cryptoEngine: BackupCryptoEngine = BackupCryptoEngine(),
    private val attemptGuard: BackupAttemptGuard = BackupAttemptGuard(
        File(noBackupDir, BackupAttemptGuard.STATE_FILE_NAME)
    ),
    private val exportSettings: suspend () -> BackupSettingsPayload,
    private val importSettings: suspend (BackupSettingsPayload) -> Unit,
    private val closeActiveDatabase: suspend () -> Unit,
    private val reopenAndVerifyDatabase: suspend () -> Boolean,
    private val expectedTables: List<String> = EncryptedDatabaseMigrator.ALL_ENTITY_TABLES,
    private val secureRandom: SecureRandom = SecureRandom(),
    private val restoreStateFile: File = File(noBackupDir, RESTORE_STATE_FILE_NAME)
) {
    private val mutex = Mutex()
    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val manifestAdapter = moshi.adapter(BackupManifest::class.java)
    private val settingsAdapter = moshi.adapter(BackupSettingsPayload::class.java)

    /**
     * Must be invoked on app startup BEFORE opening the encrypted Room database.
     * Recovers cleanly if the process/device was force-killed or lost power mid-restore swap,
     * and purges orphaned temp/staging artifacts left by interrupted backup or decrypt runs.
     *
     * @return true if an interrupted swap was rolled back to the previous healthy database.
     */
    fun recoverInterruptedRestoreIfNeeded(): Boolean {
        val targetDbFile = encryptedDbFileProvider()
        val rekeyTempFile = File(targetDbFile.parentFile, "${targetDbFile.name}.restore_tmp")
        val rollbackFile = File(targetDbFile.parentFile, "${targetDbFile.name}.rollback")
        val state = readRestoreState()
        val rollbackExists = rollbackFile.exists() && rollbackFile.length() > 0L
        val targetMissingOrEmpty = !targetDbFile.exists() || targetDbFile.length() == 0L

        // Always wipe orphaned staging directories from killed backup/inspect/restore tasks.
        listOf("backup_create_tmp", "backup_inspect_staging", "backup_restore_staging").forEach { dirName ->
            val dir = File(noBackupDir, dirName)
            if (dir.exists()) {
                SecureFileUtils.wipeDirectoryContents(dir)
                runCatching { dir.delete() }
            }
        }
        cleanupDbWithSidecars(rekeyTempFile)

        if (state == RESTORE_STATE_SWAPPING || (targetMissingOrEmpty && rollbackExists)) {
            if (rollbackExists) {
                restoreDbFromRollback(rollbackFile, targetDbFile)
            }
            cleanupDbWithSidecars(rollbackFile)
            SecureFileUtils.secureDelete(restoreStateFile)
            return rollbackExists
        }

        if (state == RESTORE_STATE_VERIFIED || rollbackFile.exists()) {
            cleanupDbWithSidecars(rollbackFile)
            SecureFileUtils.secureDelete(restoreStateFile)
        }
        return false
    }

    suspend fun createBackup(
        outputStreamProvider: () -> OutputStream?,
        passwordChars: CharArray,
        displayFileName: String,
        createdAtEpochMs: Long,
        createdDateJalali: String,
        onProgress: (BackupProgress) -> Unit = {}
    ): BackupCreateResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val passwordCopy = passwordChars.copyOf()
            val workDir = File(noBackupDir, "backup_create_tmp/${UUID.randomUUID()}")
            val snapshotDbFile = File(workDir, BackupFormatConstants.ENTRY_DATABASE)
            val payloadZipFile = File(workDir, "payload.zip")
            var snapshotKeyHex: ByteArray? = null
            try {
                when (val validation = BackupPasswordPolicy.validate(passwordCopy)) {
                    is PasswordValidationResult.Invalid -> {
                        return@withLock BackupCreateResult.Failure(
                            BackupErrorCode.WEAK_PASSWORD,
                            validation.reasonFa
                        )
                    }
                    is PasswordValidationResult.Valid -> Unit
                }

                onProgress(BackupProgress("در حال تهیه نسخه همگام از پایگاه داده رمزنگاری‌شده...", 0.1f))
                workDir.mkdirs()

                val rawSnapKey = ByteArray(32).also { secureRandom.nextBytes(it) }
                snapshotKeyHex = bytesToHexAscii(rawSnapKey)
                SecureFileUtils.wipeBytes(rawSnapKey)

                val dbSnapshot = bridge.exportLiveEncryptedSnapshot(
                    destSnapshotFile = snapshotDbFile,
                    snapshotKeyHexBytes = snapshotKeyHex,
                    expectedTables = expectedTables
                )

                onProgress(BackupProgress("در حال بسته‌بندی تنظیمات و کنترل صحت داده‌ها...", 0.3f))
                val settingsPayload = exportSettings()
                val settingsBytes = settingsAdapter.toJson(settingsPayload)
                    .toByteArray(StandardCharsets.UTF_8)
                val dbSha256 = BackupCryptoEngine.sha256Hex(snapshotDbFile)
                val settingsSha256 = BackupCryptoEngine.sha256Hex(settingsBytes)

                val manifest = BackupManifest(
                    backupFormatVersion = BackupFormatConstants.FORMAT_VERSION,
                    appId = BackupFormatConstants.APP_ID,
                    dbSchemaVersion = dbSnapshot.userVersion,
                    createdAtEpochMs = createdAtEpochMs,
                    createdDateJalali = createdDateJalali,
                    tableRowCounts = dbSnapshot.tableRowCounts,
                    databaseSizeBytes = snapshotDbFile.length(),
                    dbSha256Hex = dbSha256,
                    settingsSha256Hex = settingsSha256,
                    snapshotDbKeyBase64 = BackupCryptoEngine.encodeBase64NoPad(snapshotKeyHex),
                    apiTokenExcludedForSecurity = true
                )
                val manifestBytes = manifestAdapter.toJson(manifest)
                    .toByteArray(StandardCharsets.UTF_8)

                writeInnerZip(payloadZipFile, manifestBytes, settingsBytes, snapshotDbFile)
                SecureFileUtils.wipeBytes(settingsBytes)
                SecureFileUtils.wipeBytes(manifestBytes)
                SecureFileUtils.secureDelete(snapshotDbFile)

                onProgress(BackupProgress("در حال مشتق‌سازی کلید و رمزنگاری فایل پشتیبان (AES-256-GCM)...", 0.55f))
                val countingOut = CountingOutputStream(
                    outputStreamProvider()
                        ?: return@withLock BackupCreateResult.Failure(
                            BackupErrorCode.IO_ERROR,
                            "باز کردن محل ذخیره‌سازی انتخاب‌شده ممکن نشد."
                        )
                )
                countingOut.use { out ->
                    cryptoEngine.encryptPayloadToStream(
                        plainPayloadFile = payloadZipFile,
                        outputStream = out,
                        passwordChars = passwordCopy,
                        schemaVersion = dbSnapshot.userVersion,
                        createdAtEpochMs = createdAtEpochMs,
                        createdDateJalali = createdDateJalali,
                        onProgress = { frac ->
                            onProgress(
                                BackupProgress(
                                    "در حال رمزنگاری و ذخیره امن...",
                                    0.55f + frac * 0.43f
                                )
                            )
                        }
                    )
                }

                val meta = LastBackupMetadata(
                    createdAtEpochMs = createdAtEpochMs,
                    createdDateJalali = createdDateJalali,
                    sizeBytes = countingOut.bytesWritten,
                    fileName = displayFileName
                )
                onProgress(BackupProgress("فایل پشتیبان رمزنگاری‌شده با موفقیت ذخیره شد.", 1f))
                BackupCreateResult.Success(
                    metadata = meta,
                    tableRowCounts = dbSnapshot.tableRowCounts,
                    totalRecords = dbSnapshot.tableRowCounts.values.sum()
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (ex: BackupFormatException) {
                BackupCreateResult.Failure(ex.code, ex.messageFa)
            } catch (_: Throwable) {
                BackupCreateResult.Failure(
                    BackupErrorCode.IO_ERROR,
                    "ایجاد فایل پشتیبان ناموفق بود. فضای ذخیره‌سازی را بررسی کرده و دوباره تلاش کنید."
                )
            } finally {
                SecureFileUtils.wipeBytes(snapshotKeyHex)
                passwordCopy.fill('\u0000')
                SecureFileUtils.wipeDirectoryContents(workDir)
                runCatching { workDir.delete() }
            }
        }
    }

    /**
     * Validates a `.dabak` file completely (header, password, GCM tags, ZIP allowlist, SHA-256,
     * SQLCipher page HMAC, integrity_check, foreign_key_check, table counts) WITHOUT touching
     * the live database or settings.
     */
    suspend fun inspectBackup(
        inputStreamProvider: () -> InputStream?,
        fileSizeBytes: Long,
        passwordChars: CharArray,
        onProgress: (BackupProgress) -> Unit = {}
    ): BackupInspectResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val passwordCopy = passwordChars.copyOf()
            val stagingDir = File(noBackupDir, "backup_inspect_staging/${UUID.randomUUID()}")
            try {
                when (val staged = stageAndVerifyBackup(
                    inputStreamProvider = inputStreamProvider,
                    fileSizeBytes = fileSizeBytes,
                    passwordChars = passwordCopy,
                    stagingDir = stagingDir,
                    onProgress = onProgress
                )) {
                    is StagedResult.Error -> BackupInspectResult.Failure(
                        code = staged.code,
                        messageFa = staged.messageFa,
                        retryAfterSeconds = staged.retryAfterSeconds
                    )
                    is StagedResult.Ok -> {
                        attemptGuard.reset()
                        SecureFileUtils.wipeBytes(staged.snapshotKeyHex)
                        onProgress(BackupProgress("اعتبارسنجی کامل فایل پشتیبان با موفقیت انجام شد.", 1f))
                        BackupInspectResult.Valid(staged.summary)
                    }
                }
            } finally {
                passwordCopy.fill('\u0000')
                SecureFileUtils.wipeDirectoryContents(stagingDir)
                runCatching { stagingDir.delete() }
            }
        }
    }

    /**
     * Restores a `.dabak` backup atomically onto this device (even on a brand-new phone with a
     * completely different Android Keystore). Preserves existing data on ANY failure via rollback.
     */
    suspend fun restoreBackup(
        inputStreamProvider: () -> InputStream?,
        fileSizeBytes: Long,
        passwordChars: CharArray,
        onProgress: (BackupProgress) -> Unit = {}
    ): BackupRestoreResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val passwordCopy = passwordChars.copyOf()
            val stagingDir = File(noBackupDir, "backup_restore_staging/${UUID.randomUUID()}")
            val targetDbFile = encryptedDbFileProvider()
            val rekeyTempFile = File(targetDbFile.parentFile, "${targetDbFile.name}.restore_tmp")
            val rollbackFile = File(targetDbFile.parentFile, "${targetDbFile.name}.rollback")
            var localKeyBytes: ByteArray? = null
            var snapshotKeyHex: ByteArray? = null

            try {
                val staged = when (val res = stageAndVerifyBackup(
                    inputStreamProvider = inputStreamProvider,
                    fileSizeBytes = fileSizeBytes,
                    passwordChars = passwordCopy,
                    stagingDir = stagingDir,
                    onProgress = onProgress
                )) {
                    is StagedResult.Error -> return@withLock BackupRestoreResult.Failure(
                        code = res.code,
                        messageFa = res.messageFa,
                        existingDataPreserved = true,
                        retryAfterSeconds = res.retryAfterSeconds
                    )
                    is StagedResult.Ok -> res
                }
                snapshotKeyHex = staged.snapshotKeyHex

                onProgress(BackupProgress("در حال آماده‌سازی کلید امن محلی دستگاه جدید...", 0.75f))
                val keyStatus = databaseKeyManager.obtainDatabaseKey()
                localKeyBytes = when (keyStatus) {
                    is DatabaseKeyStatus.Ready -> keyStatus.passphraseBytes
                    is DatabaseKeyStatus.Unavailable -> {
                        return@withLock BackupRestoreResult.Failure(
                            code = BackupErrorCode.KEYSTORE_UNAVAILABLE,
                            messageFa = keyStatus.userMessageFa,
                            existingDataPreserved = true
                        )
                    }
                }

                onProgress(BackupProgress("در حال بازرمزنگاری پایگاه داده با کلید همین دستگاه...", 0.82f))
                targetDbFile.parentFile?.mkdirs()
                cleanupDbWithSidecars(rekeyTempFile)
                bridge.rekeyEncryptedDatabase(
                    srcEncryptedFile = staged.extractedDbFile,
                    srcKeyHexBytes = snapshotKeyHex,
                    destEncryptedFile = rekeyTempFile,
                    destKeyHexBytes = localKeyBytes,
                    userVersion = staged.manifest.dbSchemaVersion
                )

                // Independently verify re-keyed DB before EVER closing or touching live DB
                if (EncryptedDatabaseMigrator.isPlaintextSqliteHeader(rekeyTempFile) ||
                    bridge.canOpenAsPlaintextSqlite(rekeyTempFile)
                ) {
                    cleanupDbWithSidecars(rekeyTempFile)
                    return@withLock BackupRestoreResult.Failure(
                        code = BackupErrorCode.DATABASE_INTEGRITY_FAILED,
                        messageFa = "تأیید رمزنگاری پایگاه داده مقصد ناموفق بود؛ اطلاعات فعلی دست‌نخورده ماندند.",
                        existingDataPreserved = true
                    )
                }

                val wrongKey = ByteArray(localKeyBytes.size) { i ->
                    (localKeyBytes[i].toInt() xor 0x3C).toByte()
                }
                val wrongKeyAccepted = try {
                    bridge.canOpenEncryptedWithKey(rekeyTempFile, wrongKey)
                } finally {
                    SecureFileUtils.wipeBytes(wrongKey)
                }
                if (wrongKeyAccepted) {
                    cleanupDbWithSidecars(rekeyTempFile)
                    return@withLock BackupRestoreResult.Failure(
                        code = BackupErrorCode.DATABASE_INTEGRITY_FAILED,
                        messageFa = "بررسی رد کلید نامعتبر روی فایل بازیابی ناموفق بود؛ اطلاعات فعلی حفظ شدند.",
                        existingDataPreserved = true
                    )
                }

                val verifiedTarget = bridge.verifyEncryptedSnapshot(
                    encryptedDbFile = rekeyTempFile,
                    keyHexBytes = localKeyBytes,
                    expectedTables = expectedTables,
                    maxAllowedSchemaVersion = BackupFormatConstants.CURRENT_DB_SCHEMA_VERSION
                )
                if (verifiedTarget.userVersion != staged.manifest.dbSchemaVersion ||
                    verifiedTarget.tableRowCounts != staged.manifest.tableRowCounts
                ) {
                    cleanupDbWithSidecars(rekeyTempFile)
                    return@withLock BackupRestoreResult.Failure(
                        code = BackupErrorCode.DATABASE_INTEGRITY_FAILED,
                        messageFa = "تعداد رکوردهای پایگاه داده بازرمزنگاری‌شده با فایل پشتیبان تطابق ندارد.",
                        existingDataPreserved = true
                    )
                }

                // Atomic swap with rollback protection
                onProgress(BackupProgress("در حال جایگزینی امن و اتمیک پایگاه داده...", 0.92f))
                cleanupDbWithSidecars(rollbackFile)
                closeActiveDatabase()

                val hadExistingDb = targetDbFile.exists() && targetDbFile.length() > 0L
                if (hadExistingDb) {
                    backupExistingDbToRollback(targetDbFile, rollbackFile)
                    // Record durable crash-recovery marker BEFORE modifying the live DB file.
                    writeRestoreState(RESTORE_STATE_SWAPPING)
                }

                try {
                    removeSidecarsOnly(targetDbFile)
                    if (targetDbFile.exists()) targetDbFile.delete()
                    if (!rekeyTempFile.renameTo(targetDbFile)) {
                        rekeyTempFile.copyTo(targetDbFile, overwrite = true)
                        cleanupDbWithSidecars(rekeyTempFile)
                    }
                    removeSidecarsOnly(rekeyTempFile)

                    val reopened = reopenAndVerifyDatabase()
                    if (!reopened) {
                        throw IllegalStateException("بازگشایی پایگاه داده بازیابی‌شده ناموفق بود.")
                    }
                    writeRestoreState(RESTORE_STATE_VERIFIED)
                } catch (_: Throwable) {
                    // Roll back immediately so existing patient data is never lost
                    if (hadExistingDb) {
                        restoreDbFromRollback(rollbackFile, targetDbFile)
                        runCatching { reopenAndVerifyDatabase() }
                    } else {
                        cleanupDbWithSidecars(targetDbFile)
                    }
                    cleanupDbWithSidecars(rollbackFile)
                    SecureFileUtils.secureDelete(restoreStateFile)
                    return@withLock BackupRestoreResult.Failure(
                        code = BackupErrorCode.RESTORE_SWAP_FAILED_ROLLED_BACK,
                        messageFa = "جایگزینی پایگاه داده با خطا مواجه شد و اطلاعات قبلی به‌صورت خودکار بازگردانده شدند.",
                        existingDataPreserved = true
                    )
                }

                // Restore succeeded and verified live — wipe rollback, clear state journal & apply portable settings
                cleanupDbWithSidecars(rollbackFile)
                SecureFileUtils.secureDelete(restoreStateFile)
                var settingsRestored = false
                runCatching {
                    importSettings(staged.settingsPayload)
                    settingsRestored = true
                }
                attemptGuard.reset()
                onProgress(BackupProgress("بازیابی کامل اطلاعات با موفقیت انجام شد.", 1f))
                BackupRestoreResult.Success(
                    summary = staged.summary,
                    settingsRestored = settingsRestored
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (ex: BackupFormatException) {
                BackupRestoreResult.Failure(
                    code = ex.code,
                    messageFa = ex.messageFa,
                    existingDataPreserved = true
                )
            } catch (_: Throwable) {
                BackupRestoreResult.Failure(
                    code = BackupErrorCode.IO_ERROR,
                    messageFa = "خطا در بازیابی فایل پشتیبان؛ اطلاعات فعلی بدون تغییر حفظ شدند.",
                    existingDataPreserved = true
                )
            } finally {
                SecureFileUtils.wipeBytes(localKeyBytes)
                SecureFileUtils.wipeBytes(snapshotKeyHex)
                passwordCopy.fill('\u0000')
                cleanupDbWithSidecars(rekeyTempFile)
                SecureFileUtils.wipeDirectoryContents(stagingDir)
                runCatching { stagingDir.delete() }
            }
        }
    }

    private sealed interface StagedResult {
        data class Ok(
            val manifest: BackupManifest,
            val settingsPayload: BackupSettingsPayload,
            val extractedDbFile: File,
            val snapshotKeyHex: ByteArray,
            val summary: BackupInspectionSummary
        ) : StagedResult

        data class Error(
            val code: BackupErrorCode,
            val messageFa: String,
            val retryAfterSeconds: Long = 0L
        ) : StagedResult
    }

    private fun stageAndVerifyBackup(
        inputStreamProvider: () -> InputStream?,
        fileSizeBytes: Long,
        passwordChars: CharArray,
        stagingDir: File,
        onProgress: (BackupProgress) -> Unit
    ): StagedResult {
        if (passwordChars.isEmpty() || passwordChars.all { it.isWhitespace() }) {
            return StagedResult.Error(
                BackupErrorCode.WEAK_PASSWORD,
                "لطفاً رمز عبور فایل پشتیبان را وارد کنید."
            )
        }

        val guardStatus = attemptGuard.checkAllowed()
        if (!guardStatus.allowed) {
            return StagedResult.Error(
                BackupErrorCode.RATE_LIMITED,
                "تعداد تلاش‌های ناموفق زیاد بوده است. لطفاً ${guardStatus.retryAfterSeconds} ثانیه دیگر دوباره تلاش کنید.",
                retryAfterSeconds = guardStatus.retryAfterSeconds
            )
        }

        stagingDir.mkdirs()
        val payloadZipFile = File(stagingDir, "payload.zip")
        val extractedDbFile = File(stagingDir, BackupFormatConstants.ENTRY_DATABASE)

        val stream = inputStreamProvider()
            ?: return StagedResult.Error(
                BackupErrorCode.IO_ERROR,
                "خواندن فایل پشتیبان انتخاب‌شده ممکن نشد."
            )

        onProgress(BackupProgress("در حال بررسی ساختار، کلید و اصالت فایل پشتیبان...", 0.15f))
        val header = try {
            stream.use { input ->
                cryptoEngine.decryptStreamToPayload(
                    inputStream = input,
                    destPlainPayloadFile = payloadZipFile,
                    passwordChars = passwordChars,
                    onProgress = { frac ->
                        onProgress(
                            BackupProgress(
                                "در حال رمزگشایی و تأیید اصالت (AES-256-GCM)...",
                                0.15f + frac * 0.4f
                            )
                        )
                    }
                )
            }
        } catch (ex: BackupFormatException) {
            val retrySec = if (ex.code == BackupErrorCode.WRONG_PASSWORD_OR_TAMPERED) {
                attemptGuard.recordFailure().retryAfterSeconds
            } else {
                0L
            }
            val msg = if (retrySec > 0L) {
                "${ex.messageFa} به دلیل تلاش‌های ناموفق متوالی، تلاش بعدی تا $retrySec ثانیه محدود شد."
            } else {
                ex.messageFa
            }
            return StagedResult.Error(ex.code, msg, retrySec)
        } catch (_: Throwable) {
            return StagedResult.Error(
                BackupErrorCode.IO_ERROR,
                "خطا در خواندن فایل پشتیبان انتخاب‌شده."
            )
        }

        onProgress(BackupProgress("در حال استخراج امن و بررسی محتوای پشتیبان...", 0.6f))
        val extracted = try {
            extractAndValidateInnerZip(payloadZipFile, extractedDbFile)
        } catch (ex: BackupFormatException) {
            return StagedResult.Error(ex.code, ex.messageFa)
        } catch (_: Throwable) {
            return StagedResult.Error(
                BackupErrorCode.ARCHIVE_VALIDATION_FAILED,
                "ساختار داخلی فایل پشتیبان نامعتبر یا آسیب‌دیده است."
            )
        } finally {
            SecureFileUtils.secureDelete(payloadZipFile)
        }

        val manifest = runCatching {
            manifestAdapter.fromJson(String(extracted.manifestBytes, StandardCharsets.UTF_8))
        }.getOrNull() ?: return StagedResult.Error(
            BackupErrorCode.ARCHIVE_VALIDATION_FAILED,
            "فایل راهنمای پشتیبان (manifest) قابل خواندن نیست."
        )

        if (manifest.appId != BackupFormatConstants.APP_ID ||
            manifest.backupFormatVersion != BackupFormatConstants.FORMAT_VERSION
        ) {
            return StagedResult.Error(
                BackupErrorCode.INVALID_FORMAT,
                "شناسنامه داخلی فایل پشتیبان با Doctor Assistant همخوانی ندارد."
            )
        }
        if (manifest.dbSchemaVersion <= 0 ||
            manifest.dbSchemaVersion > BackupFormatConstants.CURRENT_DB_SCHEMA_VERSION ||
            manifest.dbSchemaVersion != header.schemaVersion
        ) {
            return StagedResult.Error(
                BackupErrorCode.SCHEMA_VERSION_UNSUPPORTED,
                "نسخه ساختار دیتابیس داخلی (${manifest.dbSchemaVersion}) با سربرگ فایل تطابق ندارد یا پشتیبانی نمی‌شود."
            )
        }

        // SHA-256 verification of extracted database & settings
        val actualDbHash = BackupCryptoEngine.sha256Hex(extractedDbFile)
        val actualSettingsHash = BackupCryptoEngine.sha256Hex(extracted.settingsBytes)
        if (!actualDbHash.equals(manifest.dbSha256Hex, ignoreCase = true) ||
            !actualSettingsHash.equals(manifest.settingsSha256Hex, ignoreCase = true) ||
            extractedDbFile.length() != manifest.databaseSizeBytes
        ) {
            return StagedResult.Error(
                BackupErrorCode.ARCHIVE_VALIDATION_FAILED,
                "بررسی هش امنیتی (SHA-256) فایل‌های داخلی ناموفق بود."
            )
        }

        val settingsPayload = runCatching {
            settingsAdapter.fromJson(String(extracted.settingsBytes, StandardCharsets.UTF_8))
        }.getOrNull() ?: return StagedResult.Error(
            BackupErrorCode.ARCHIVE_VALIDATION_FAILED,
            "اطلاعات تنظیمات داخل پشتیبان نامعتبر است."
        )

        val snapshotKeyHex = BackupCryptoEngine.decodeBase64NoPad(manifest.snapshotDbKeyBase64)
            ?: return StagedResult.Error(
                BackupErrorCode.ARCHIVE_VALIDATION_FAILED,
                "کلید موقت پایگاه داده داخل پشتیبان نامعتبر است."
            )
        if (snapshotKeyHex.size != 64) {
            SecureFileUtils.wipeBytes(snapshotKeyHex)
            return StagedResult.Error(
                BackupErrorCode.ARCHIVE_VALIDATION_FAILED,
                "طول کلید داخلی پایگاه داده نامعتبر است."
            )
        }

        onProgress(BackupProgress("در حال بررسی سلامت جداول، روابط و کلیدهای خارجی...", 0.7f))
        val verifiedSnapshot = try {
            bridge.verifyEncryptedSnapshot(
                encryptedDbFile = extractedDbFile,
                keyHexBytes = snapshotKeyHex,
                expectedTables = expectedTables,
                maxAllowedSchemaVersion = BackupFormatConstants.CURRENT_DB_SCHEMA_VERSION
            )
        } catch (ex: BackupFormatException) {
            SecureFileUtils.wipeBytes(snapshotKeyHex)
            return StagedResult.Error(ex.code, ex.messageFa)
        } catch (_: Throwable) {
            SecureFileUtils.wipeBytes(snapshotKeyHex)
            return StagedResult.Error(
                BackupErrorCode.DATABASE_INTEGRITY_FAILED,
                "بررسی سلامت پایگاه داده داخل فایل پشتیبان ناموفق بود."
            )
        }

        if (verifiedSnapshot.userVersion != manifest.dbSchemaVersion ||
            verifiedSnapshot.tableRowCounts != manifest.tableRowCounts
        ) {
            SecureFileUtils.wipeBytes(snapshotKeyHex)
            return StagedResult.Error(
                BackupErrorCode.DATABASE_INTEGRITY_FAILED,
                "تعداد رکوردهای پایگاه داده با اطلاعات ثبت‌شده در پشتیبان مطابقت ندارد."
            )
        }

        val summary = BackupInspectionSummary(
            formatVersion = header.formatVersion,
            dbSchemaVersion = manifest.dbSchemaVersion,
            createdAtEpochMs = manifest.createdAtEpochMs,
            createdDateJalali = manifest.createdDateJalali,
            fileSizeBytes = fileSizeBytes,
            tableRowCounts = verifiedSnapshot.tableRowCounts,
            totalRecords = verifiedSnapshot.tableRowCounts.values.sum(),
            doctorName = settingsPayload.doctorName,
            clinicName = settingsPayload.clinicName,
            apiTokenExcludedForSecurity = manifest.apiTokenExcludedForSecurity
        )
        return StagedResult.Ok(
            manifest = manifest,
            settingsPayload = settingsPayload,
            extractedDbFile = extractedDbFile,
            snapshotKeyHex = snapshotKeyHex,
            summary = summary
        )
    }

    private fun writeInnerZip(
        zipFile: File,
        manifestBytes: ByteArray,
        settingsBytes: ByteArray,
        dbFile: File
    ) {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
            zos.putNextEntry(ZipEntry(BackupFormatConstants.ENTRY_MANIFEST))
            zos.write(manifestBytes)
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(BackupFormatConstants.ENTRY_SETTINGS))
            zos.write(settingsBytes)
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(BackupFormatConstants.ENTRY_DATABASE))
            FileInputStream(dbFile).use { fis ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    zos.write(buf, 0, n)
                }
            }
            zos.closeEntry()
            zos.finish()
        }
    }

    private data class ExtractedInnerArchive(
        val manifestBytes: ByteArray,
        val settingsBytes: ByteArray
    )

    private fun extractAndValidateInnerZip(
        payloadZipFile: File,
        destDbFile: File
    ): ExtractedInnerArchive {
        var manifestBytes: ByteArray? = null
        var settingsBytes: ByteArray? = null
        var hasDb = false
        val seenEntries = mutableSetOf<String>()

        ZipInputStream(BufferedInputStream(FileInputStream(payloadZipFile))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                // Strict path-traversal / Zip-Slip rejection + allowlist
                if (entry.isDirectory ||
                    name.contains("..") ||
                    name.contains("/") ||
                    name.contains("\\") ||
                    name !in ALLOWED_ENTRIES
                ) {
                    throw BackupFormatException(
                        BackupErrorCode.ARCHIVE_VALIDATION_FAILED,
                        "فایل غیرمجاز یا مشکوک در ساختار داخلی پشتیبان شناسایی شد."
                    )
                }
                if (!seenEntries.add(name)) {
                    throw BackupFormatException(
                        BackupErrorCode.ARCHIVE_VALIDATION_FAILED,
                        "ورودی تکراری در فایل پشتیبان شناسایی شد."
                    )
                }

                when (name) {
                    BackupFormatConstants.ENTRY_MANIFEST -> {
                        manifestBytes = readBoundedBytes(zis, BackupFormatConstants.MAX_MANIFEST_BYTES)
                    }
                    BackupFormatConstants.ENTRY_SETTINGS -> {
                        settingsBytes = readBoundedBytes(zis, BackupFormatConstants.MAX_SETTINGS_BYTES)
                    }
                    BackupFormatConstants.ENTRY_DATABASE -> {
                        writeBoundedFile(zis, destDbFile, BackupFormatConstants.MAX_EXTRACTED_DB_BYTES)
                        hasDb = true
                    }
                }
                zis.closeEntry()
            }
        }

        val finalManifest = manifestBytes
        val finalSettings = settingsBytes
        if (finalManifest == null || finalSettings == null || !hasDb) {
            throw BackupFormatException(
                BackupErrorCode.ARCHIVE_VALIDATION_FAILED,
                "برخی بخش‌های ضروری در فایل پشتیبان یافت نشدند."
            )
        }
        return ExtractedInnerArchive(finalManifest, finalSettings)
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw BackupFormatException(
                    BackupErrorCode.ARCHIVE_VALIDATION_FAILED,
                    "حجم یکی از فایل‌های داخلی پشتیبان بیش از حد مجاز است."
                )
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun writeBoundedFile(input: InputStream, dest: File, maxBytes: Long) {
        dest.parentFile?.mkdirs()
        FileOutputStream(dest).use { fos ->
            val buf = ByteArray(32 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw BackupFormatException(
                        BackupErrorCode.ARCHIVE_VALIDATION_FAILED,
                        "حجم پایگاه داده داخل پشتیبان بیش از سقف امنیتی مجاز است."
                    )
                }
                fos.write(buf, 0, n)
            }
            fos.flush()
            runCatching { fos.fd.sync() }
        }
    }

    private fun backupExistingDbToRollback(liveDb: File, rollbackDb: File) {
        cleanupDbWithSidecars(rollbackDb)
        liveDb.copyTo(rollbackDb, overwrite = true)
        listOf("-wal", "-shm", "-journal").forEach { suffix ->
            val sidecar = File("${liveDb.absolutePath}$suffix")
            if (sidecar.exists()) {
                sidecar.copyTo(File("${rollbackDb.absolutePath}$suffix"), overwrite = true)
            }
        }
    }

    private fun restoreDbFromRollback(rollbackDb: File, liveDb: File) {
        if (!rollbackDb.exists()) return
        cleanupDbWithSidecars(liveDb)
        rollbackDb.copyTo(liveDb, overwrite = true)
        listOf("-wal", "-shm", "-journal").forEach { suffix ->
            val sidecar = File("${rollbackDb.absolutePath}$suffix")
            if (sidecar.exists()) {
                sidecar.copyTo(File("${liveDb.absolutePath}$suffix"), overwrite = true)
            }
        }
    }

    private fun removeSidecarsOnly(base: File) {
        SecureFileUtils.secureDelete(File("${base.absolutePath}-wal"))
        SecureFileUtils.secureDelete(File("${base.absolutePath}-shm"))
        SecureFileUtils.secureDelete(File("${base.absolutePath}-journal"))
    }

    private fun cleanupDbWithSidecars(base: File) {
        removeSidecarsOnly(base)
        SecureFileUtils.secureDelete(base)
    }

    private fun bytesToHexAscii(bytes: ByteArray): ByteArray {
        val hexChars = "0123456789abcdef"
        val out = ByteArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4].code.toByte()
            out[i * 2 + 1] = hexChars[v and 0x0F].code.toByte()
        }
        return out
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten += 1L
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len.toLong()
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }

    private fun readRestoreState(): String? {
        if (!restoreStateFile.exists()) return null
        return runCatching { restoreStateFile.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
    }

    private fun writeRestoreState(state: String) {
        runCatching {
            SecureFileUtils.writeAtomicWithSync(
                restoreStateFile,
                state.toByteArray(StandardCharsets.UTF_8)
            )
        }
    }

    companion object {
        const val RESTORE_STATE_FILE_NAME = "doctor_assistant_restore.state"
        const val RESTORE_STATE_SWAPPING = "SWAPPING"
        const val RESTORE_STATE_VERIFIED = "VERIFIED"

        private val ALLOWED_ENTRIES = setOf(
            BackupFormatConstants.ENTRY_MANIFEST,
            BackupFormatConstants.ENTRY_SETTINGS,
            BackupFormatConstants.ENTRY_DATABASE
        )
    }
}
