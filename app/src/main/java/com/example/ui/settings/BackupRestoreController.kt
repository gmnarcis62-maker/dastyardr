package com.example.ui.settings

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.backup.BackupCreateResult
import com.example.core.backup.BackupInspectResult
import com.example.core.backup.BackupInspectionSummary
import com.example.core.backup.BackupPasswordPolicy
import com.example.core.backup.BackupProgress
import com.example.core.backup.BackupRestoreResult
import com.example.core.backup.EncryptedBackupManager
import com.example.core.backup.LastBackupMetadata
import com.example.core.backup.PasswordStrength
import com.example.core.backup.PasswordValidationResult
import com.example.core.calendar.JalaliDate
import com.example.core.preferences.AppPreferencesRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BackupUiState(
    val isBusy: Boolean = false,
    val progress: BackupProgress? = null,
    val lastBackup: LastBackupMetadata = LastBackupMetadata(),
    val inspectedSummary: BackupInspectionSummary? = null,
    val inspectedUri: Uri? = null,
    val existingRecordCount: Long = 0L,
    val errorMessageFa: String? = null,
    val successMessageFa: String? = null,
    val pendingRestoreUri: Uri? = null,
    val pendingRestoreFileName: String = "",
    val pendingRestoreFileSize: Long = 0L
)

/**
 * Coordinates Storage Access Framework (SAF) streams, independent password validation,
 * verify-without-replacing inspection, and atomic rollback-protected restore flows.
 * Passwords are held only transiently as CharArray during active crypto calls and wiped immediately.
 */
class BackupRestoreController(
    private val appContext: Context,
    private val backupManager: EncryptedBackupManager,
    private val preferencesRepository: AppPreferencesRepository,
    private val existingRecordCountProvider: suspend () -> Long,
    private val onRestoreCompleted: (String) -> Unit
) {
    private val _state = MutableStateFlow(BackupUiState())
    val state: StateFlow<BackupUiState> = _state.asStateFlow()

    fun updateLastBackupMetadata(metadata: LastBackupMetadata) {
        _state.update { it.copy(lastBackup = metadata) }
    }

    fun clearMessages() {
        _state.update { it.copy(errorMessageFa = null, successMessageFa = null) }
    }

    fun dismissInspection() {
        _state.update { it.copy(inspectedSummary = null, inspectedUri = null) }
    }

    fun selectBackupFileForAction(uri: Uri) {
        val (name, size) = queryDisplayNameAndSize(uri)
        _state.update {
            it.copy(
                pendingRestoreUri = uri,
                pendingRestoreFileName = name,
                pendingRestoreFileSize = size,
                inspectedSummary = null,
                errorMessageFa = null,
                successMessageFa = null
            )
        }
    }

    fun clearPendingRestoreFile() {
        _state.update {
            it.copy(
                pendingRestoreUri = null,
                pendingRestoreFileName = "",
                pendingRestoreFileSize = 0L
            )
        }
    }

    fun refreshExistingRecordCount(scope: kotlinx.coroutines.CoroutineScope) {
        scope.launch {
            val count = existingRecordCountProvider()
            _state.update { it.copy(existingRecordCount = count) }
        }
    }

    fun evaluatePasswordStrength(password: String): Pair<PasswordStrength?, String?> {
        val chars = password.toCharArray()
        return try {
            when (val res = BackupPasswordPolicy.validate(chars)) {
                is PasswordValidationResult.Valid -> res.strength to null
                is PasswordValidationResult.Invalid -> null to res.reasonFa
            }
        } finally {
            chars.fill('\u0000')
        }
    }

    fun createBackupToUri(
        scope: kotlinx.coroutines.CoroutineScope,
        destinationUri: Uri,
        passwordChars: CharArray,
        confirmChars: CharArray
    ) {
        if (!passwordChars.contentEquals(confirmChars)) {
            passwordChars.fill('\u0000')
            confirmChars.fill('\u0000')
            _state.update { it.copy(errorMessageFa = "رمز عبور و تکرار آن یکسان نیستند.") }
            return
        }
        confirmChars.fill('\u0000')

        val (displayName, _) = queryDisplayNameAndSize(destinationUri)
        val todayJalali = JalaliDate.today().toCompactIso()
        val nowMs = System.currentTimeMillis()

        scope.launch {
            _state.update {
                it.copy(
                    isBusy = true,
                    progress = BackupProgress("در حال آماده‌سازی پشتیبان...", 0.05f),
                    errorMessageFa = null,
                    successMessageFa = null
                )
            }
            val result = try {
                backupManager.createBackup(
                    outputStreamProvider = {
                        appContext.contentResolver.openOutputStream(destinationUri, "w")
                    },
                    passwordChars = passwordChars,
                    displayFileName = displayName.ifBlank { "doctor_assistant_$todayJalali.dabak" },
                    createdAtEpochMs = nowMs,
                    createdDateJalali = todayJalali,
                    onProgress = { prog -> _state.update { it.copy(progress = prog) } }
                )
            } finally {
                passwordChars.fill('\u0000')
            }

            when (result) {
                is BackupCreateResult.Success -> {
                    preferencesRepository.recordLastBackup(result.metadata)
                    val totalFa = JalaliDate.toPersianDigits(result.totalRecords.toString())
                    val sizeKb = formatFileSizeFa(result.metadata.sizeBytes)
                    _state.update {
                        it.copy(
                            isBusy = false,
                            progress = null,
                            lastBackup = result.metadata,
                            successMessageFa = "پشتیبان رمزنگاری‌شده با موفقیت ذخیره شد ($totalFa رکورد، $sizeKb). رمز عبور را در جای امنی یادداشت کنید."
                        )
                    }
                }
                is BackupCreateResult.Failure -> {
                    // Best-effort cleanup of empty/partial SAF document so broken files are not left behind
                    runCatching {
                        DocumentsContract.deleteDocument(appContext.contentResolver, destinationUri)
                    }
                    _state.update {
                        it.copy(
                            isBusy = false,
                            progress = null,
                            errorMessageFa = result.messageFa
                        )
                    }
                }
            }
        }
    }

    fun inspectBackupUri(
        scope: kotlinx.coroutines.CoroutineScope,
        uri: Uri,
        passwordChars: CharArray
    ) {
        val (_, size) = queryDisplayNameAndSize(uri)
        scope.launch {
            _state.update {
                it.copy(
                    isBusy = true,
                    progress = BackupProgress("در حال اعتبارسنجی فایل پشتیبان...", 0.05f),
                    errorMessageFa = null,
                    successMessageFa = null,
                    inspectedSummary = null
                )
            }
            val result = try {
                backupManager.inspectBackup(
                    inputStreamProvider = { appContext.contentResolver.openInputStream(uri) },
                    fileSizeBytes = size,
                    passwordChars = passwordChars,
                    onProgress = { prog -> _state.update { it.copy(progress = prog) } }
                )
            } finally {
                passwordChars.fill('\u0000')
            }

            val existing = existingRecordCountProvider()
            when (result) {
                is BackupInspectResult.Valid -> {
                    _state.update {
                        it.copy(
                            isBusy = false,
                            progress = null,
                            inspectedSummary = result.summary,
                            inspectedUri = uri,
                            existingRecordCount = existing,
                            successMessageFa = "فایل پشتیبان کاملاً سالم و معتبر است. هیچ تغییری روی اطلاعات فعلی اعمال نشد."
                        )
                    }
                }
                is BackupInspectResult.Failure -> {
                    _state.update {
                        it.copy(
                            isBusy = false,
                            progress = null,
                            errorMessageFa = result.messageFa
                        )
                    }
                }
            }
        }
    }

    fun restoreFromUri(
        scope: kotlinx.coroutines.CoroutineScope,
        uri: Uri,
        passwordChars: CharArray
    ) {
        val (_, size) = queryDisplayNameAndSize(uri)
        scope.launch {
            _state.update {
                it.copy(
                    isBusy = true,
                    progress = BackupProgress("در حال بازیابی امن اطلاعات...", 0.05f),
                    errorMessageFa = null,
                    successMessageFa = null
                )
            }
            val result = try {
                backupManager.restoreBackup(
                    inputStreamProvider = { appContext.contentResolver.openInputStream(uri) },
                    fileSizeBytes = size,
                    passwordChars = passwordChars,
                    onProgress = { prog -> _state.update { it.copy(progress = prog) } }
                )
            } finally {
                passwordChars.fill('\u0000')
            }

            when (result) {
                is BackupRestoreResult.Success -> {
                    val totalFa = JalaliDate.toPersianDigits(result.summary.totalRecords.toString())
                    val msg = buildString {
                        append("بازیابی کامل اطلاعات با موفقیت انجام شد ($totalFa رکورد بازیابی شد).")
                        if (result.summary.apiTokenExcludedForSecurity) {
                            append("\nتوجه امنیتی: توکن اختیاری سرویس آنلاین Ditfa داخل فایل پشتیبان ذخیره نمی‌شود و در صورت نیاز باید دوباره ثبت شود.")
                        }
                    }
                    _state.update {
                        it.copy(
                            isBusy = false,
                            progress = null,
                            inspectedSummary = null,
                            inspectedUri = null,
                            pendingRestoreUri = null,
                            successMessageFa = msg
                        )
                    }
                    onRestoreCompleted(msg)
                }
                is BackupRestoreResult.Failure -> {
                    _state.update {
                        it.copy(
                            isBusy = false,
                            progress = null,
                            errorMessageFa = result.messageFa
                        )
                    }
                }
            }
        }
    }

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        var name = ""
        var size = 0L
        runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) name = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        return name to size
    }

    companion object {
        fun formatFileSizeFa(bytes: Long): String {
            if (bytes <= 0L) return "نامشخص"
            return if (bytes < 1024L * 1024L) {
                val kb = (bytes / 1024.0).coerceAtLeast(1.0)
                "${JalaliDate.toPersianDigits("%.1f".format(kb))} کیلوبایت"
            } else {
                val mb = bytes / (1024.0 * 1024.0)
                "${JalaliDate.toPersianDigits("%.2f".format(mb))} مگابایت"
            }
        }
    }
}
