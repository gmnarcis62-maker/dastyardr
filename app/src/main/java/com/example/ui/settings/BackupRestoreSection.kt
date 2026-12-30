package com.example.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FactCheck
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.core.backup.BackupFormatConstants
import com.example.core.backup.BackupInspectionSummary
import com.example.core.backup.PasswordStrength
import com.example.core.calendar.JalaliDate
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusPill

@Composable
fun BackupRestoreSection(
    backupState: BackupUiState,
    controller: BackupRestoreController
) {
    val scope = rememberCoroutineScope()

    var showCreatePasswordDialog by remember { mutableStateOf(false) }
    var showRestorePasswordDialog by remember { mutableStateOf(false) }
    var showFinalReplaceConfirm by remember { mutableStateOf(false) }
    var restoreModeInspectOnly by remember { mutableStateOf(true) }

    // Transient password state held only inside active dialog composition and cleared on close/submit
    var createPassword by remember { mutableStateOf("") }
    var createConfirm by remember { mutableStateOf("") }
    var restorePassword by remember { mutableStateOf("") }
    var savedConfirmPasswordChars by remember { mutableStateOf<CharArray?>(null) }

    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            savedConfirmPasswordChars?.fill('\u0000')
            savedConfirmPasswordChars = null
            createPassword = ""
            createConfirm = ""
            restorePassword = ""
        }
    }

    val createBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(BackupFormatConstants.MIME_TYPE)
    ) { uri ->
        if (uri != null) {
            val pwd = createPassword.toCharArray()
            val cfm = createConfirm.toCharArray()
            createPassword = ""
            createConfirm = ""
            showCreatePasswordDialog = false
            controller.createBackupToUri(scope, uri, pwd, cfm)
        }
    }

    val openBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            controller.refreshExistingRecordCount(scope)
            controller.selectBackupFileForAction(uri)
            restorePassword = ""
            showRestorePasswordDialog = true
        }
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.testTag("settings_backup_section")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SectionHeader(
                title = "پشتیبان‌گیری و بازیابی رمزنگاری‌شده",
                subtitle = "مستقل از کلید گوشی فعلی (قالب DABK v1 — AES-256-GCM)"
            )

            Text(
                text = "فایل پشتیبان با رمز عبور مستقل شما رمزنگاری می‌شود و قابل انتقال به گوشی اندرویدی جدید بدون نیاز به اینترنت یا سرور است.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "محدوده پشتیبان: تمام ۷ جدول اطلاعات پزشکی (شامل متن و مشخصات جلسات صوتی) و تنظیمات مطب منتقل می‌شوند. فایل‌های صوتی آرشیوی (فعلاً در برنامه نگهداری نمی‌شوند) و توکن اختیاری سرویس آنلاین Ditfa (وابسته به کلید گوشی فعلی) در فایل پشتیبان قرار نمی‌گیرند.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.padding(10.dp)
                )
            }

            // Last backup metadata strip
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        if (backupState.lastBackup.createdAtEpochMs > 0L) {
                            Text(
                                text = "آخرین پشتیبان: ${JalaliDate.toPersianDigits(backupState.lastBackup.createdDateJalali)}",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "اندازه: ${BackupRestoreController.formatFileSizeFa(backupState.lastBackup.sizeBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Text(
                                text = "هنوز فایل پشتیبانی ثبت نشده است",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "پیشنهاد می‌شود به‌صورت دوره‌ای نسخه پشتیبان تهیه کنید.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Progress indicator
            AnimatedVisibility(visible = backupState.isBusy && backupState.progress != null) {
                val prog = backupState.progress
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = prog?.stageFa.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    LinearProgressIndicator(
                        progress = { (prog?.fraction ?: 0f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // Inline feedback
            AnimatedVisibility(visible = backupState.errorMessageFa != null) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = backupState.errorMessageFa.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            AnimatedVisibility(visible = backupState.successMessageFa != null) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = backupState.successMessageFa.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // Primary action buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        controller.clearMessages()
                        createPassword = ""
                        createConfirm = ""
                        showCreatePasswordDialog = true
                    },
                    enabled = !backupState.isBusy,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_create_backup_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Backup,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("ایجاد پشتیبان")
                }

                OutlinedButton(
                    onClick = {
                        controller.clearMessages()
                        restoreModeInspectOnly = false
                        openBackupLauncher.launch(arrayOf("*/*"))
                    },
                    enabled = !backupState.isBusy,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_restore_backup_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Restore,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("بازیابی از فایل")
                }
            }

            OutlinedButton(
                onClick = {
                    controller.clearMessages()
                    restoreModeInspectOnly = true
                    openBackupLauncher.launch(arrayOf("*/*"))
                },
                enabled = !backupState.isBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_verify_backup_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.FactCheck,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("بررسی صحت فایل پشتیبان (بدون جایگزینی اطلاعات)")
            }

            // Show summary of last inspected backup if present
            val inspected = backupState.inspectedSummary
            if (inspected != null) {
                InspectionSummaryCard(
                    summary = inspected,
                    onDismiss = controller::dismissInspection
                )
            }
        }
    }

    // Create backup password & confirmation dialog
    if (showCreatePasswordDialog) {
        var reveal by remember { mutableStateOf(false) }
        val (strength, validationErr) = controller.evaluatePasswordStrength(createPassword)
        val mismatch = createConfirm.isNotEmpty() && createPassword != createConfirm
        val canProceed = validationErr == null && createPassword == createConfirm && createPassword.isNotEmpty()

        AlertDialog(
            onDismissRequest = {
                createPassword = ""
                createConfirm = ""
                showCreatePasswordDialog = false
            },
            title = { Text("تعیین رمز عبور پشتیبان") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "این رمز در هیچ جایی ذخیره نمی‌شود. بدون این رمز عبور، بازیابی فایل روی گوشی جدید غیرممکن خواهد بود.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = createPassword,
                        onValueChange = { createPassword = it },
                        label = { Text("رمز عبور جدید پشتیبان") },
                        singleLine = true,
                        visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { reveal = !reveal }) {
                                Icon(
                                    imageVector = if (reveal) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                    contentDescription = if (reveal) "مخفی کردن رمز" else "نمایش رمز"
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("backup_create_password_input")
                    )
                    if (strength != null) {
                        StatusPill(
                            text = when (strength) {
                                PasswordStrength.STRONG -> "قدرت رمز: قوی"
                                PasswordStrength.MODERATE -> "قدرت رمز: قابل قبول"
                                PasswordStrength.WEAK -> "قدرت رمز: ضعیف"
                            },
                            containerColor = when (strength) {
                                PasswordStrength.STRONG -> MaterialTheme.colorScheme.secondaryContainer
                                else -> MaterialTheme.colorScheme.tertiaryContainer
                            },
                            contentColor = when (strength) {
                                PasswordStrength.STRONG -> MaterialTheme.colorScheme.onSecondaryContainer
                                else -> MaterialTheme.colorScheme.onTertiaryContainer
                            }
                        )
                    } else if (createPassword.isNotEmpty() && validationErr != null) {
                        Text(
                            text = validationErr,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    OutlinedTextField(
                        value = createConfirm,
                        onValueChange = { createConfirm = it },
                        label = { Text("تکرار رمز عبور") },
                        singleLine = true,
                        visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                        isError = mismatch,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("backup_create_confirm_input")
                    )
                    if (mismatch) {
                        Text(
                            text = "تکرار رمز عبور مطابقت ندارد.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Text(
                        text = "توجه: فایل‌های صوتی آرشیوی در این نسخه نگهداری نمی‌شوند (فقط متن و متادیتای جلسات صوتی ذخیره می‌شوند). توکن اختیاری Ditfa و مدل آفلاین Vosk نیز داخل فایل پشتیبان قرار نمی‌گیرند.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val today = JalaliDate.today().toCompactIso()
                        val defaultName = "doctor_assistant_$today.${BackupFormatConstants.FILE_EXTENSION}"
                        createBackupLauncher.launch(defaultName)
                    },
                    enabled = canProceed,
                    modifier = Modifier.testTag("backup_choose_location_button")
                ) {
                    Text("انتخاب محل ذخیره")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    createPassword = ""
                    createConfirm = ""
                    showCreatePasswordDialog = false
                }) {
                    Text("انصراف")
                }
            }
        )
    }

    // Restore / verify password dialog
    if (showRestorePasswordDialog && backupState.pendingRestoreUri != null) {
        var reveal by remember { mutableStateOf(false) }
        val selectedUri = backupState.pendingRestoreUri
        AlertDialog(
            onDismissRequest = {
                restorePassword = ""
                showRestorePasswordDialog = false
                controller.clearPendingRestoreFile()
            },
            title = {
                Text(
                    if (restoreModeInspectOnly) "بررسی صحت فایل پشتیبان" else "رمزگشایی فایل برای بازیابی"
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "فایل: ${backupState.pendingRestoreFileName.ifBlank { "فایل انتخاب‌شده" }} (${BackupRestoreController.formatFileSizeFa(backupState.pendingRestoreFileSize)})",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    OutlinedTextField(
                        value = restorePassword,
                        onValueChange = { restorePassword = it },
                        label = { Text("رمز عبور فایل پشتیبان") },
                        singleLine = true,
                        visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { reveal = !reveal }) {
                                Icon(
                                    imageVector = if (reveal) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                    contentDescription = if (reveal) "مخفی کردن رمز" else "نمایش رمز"
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("backup_restore_password_input")
                    )
                    if (!restoreModeInspectOnly) {
                        Text(
                            text = "یادآوری: فایل‌های صوتی آرشیوی در بکاپ وجود ندارند و توکن اختیاری Ditfa باید در صورت نیاز دوباره روی گوشی مقصد ثبت شود.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!restoreModeInspectOnly && backupState.existingRecordCount > 0L) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.WarningAmber,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "روی این دستگاه ${JalaliDate.toPersianDigits(backupState.existingRecordCount.toString())} رکورد ثبت شده است. بازیابی، پس از تأیید نهایی شما جایگزین اطلاعات فعلی می‌شود.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val pwdChars = restorePassword.toCharArray()
                        restorePassword = ""
                        showRestorePasswordDialog = false
                        if (restoreModeInspectOnly) {
                            controller.inspectBackupUri(scope, selectedUri, pwdChars)
                        } else {
                            savedConfirmPasswordChars = pwdChars
                            showFinalReplaceConfirm = true
                        }
                    },
                    enabled = restorePassword.isNotBlank(),
                    modifier = Modifier.testTag("backup_restore_continue_button")
                ) {
                    Text(if (restoreModeInspectOnly) "بررسی فایل" else "ادامه")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    restorePassword = ""
                    showRestorePasswordDialog = false
                    controller.clearPendingRestoreFile()
                }) {
                    Text("انصراف")
                }
            }
        )
    }

    // Final destructive-overwrite confirmation before replacing active database
    if (showFinalReplaceConfirm && backupState.pendingRestoreUri != null) {
        val selectedUri = backupState.pendingRestoreUri
        AlertDialog(
            onDismissRequest = {
                savedConfirmPasswordChars?.fill('\u0000')
                savedConfirmPasswordChars = null
                showFinalReplaceConfirm = false
                controller.clearPendingRestoreFile()
            },
            icon = {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text("تأیید نهایی جایگزینی اطلاعات") },
            text = {
                Text(
                    text = buildString {
                        append("ابتدا فایل پشتیبان به‌طور کامل در محیط موقت اعتبارسنجی می‌شود. ")
                        if (backupState.existingRecordCount > 0L) {
                            append("در صورت تأیید سلامت، اطلاعات فعلی (${JalaliDate.toPersianDigits(backupState.existingRecordCount.toString())} رکورد) با محتوای فایل پشتیبان جایگزین خواهد شد. ")
                        }
                        append("در صورت بروز هرگونه خطا، دیتابیس فعلی بدون تغییر باقی می‌ماند.")
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val pwd = savedConfirmPasswordChars ?: CharArray(0)
                        savedConfirmPasswordChars = null
                        showFinalReplaceConfirm = false
                        controller.restoreFromUri(scope, selectedUri, pwd)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    ),
                    modifier = Modifier.testTag("backup_final_restore_confirm_button")
                ) {
                    Text("تأیید و بازیابی")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    savedConfirmPasswordChars?.fill('\u0000')
                    savedConfirmPasswordChars = null
                    showFinalReplaceConfirm = false
                    controller.clearPendingRestoreFile()
                }) {
                    Text("انصراف")
                }
            }
        )
    }
}

@Composable
private fun InspectionSummaryCard(
    summary: BackupInspectionSummary,
    onDismiss: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.4f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("backup_inspection_summary")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "گزارش اعتبارسنجی فایل پشتیبان",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
                TextButton(onClick = onDismiss) {
                    Text("بستن")
                }
            }
            Text(
                text = "تاریخ ایجاد: ${JalaliDate.toPersianDigits(summary.createdDateJalali)} | اندازه: ${BackupRestoreController.formatFileSizeFa(summary.fileSizeBytes)}",
                style = MaterialTheme.typography.bodySmall
            )
            if (summary.doctorName.isNotBlank() || summary.clinicName.isNotBlank()) {
                Text(
                    text = "پزشک/مطب: ${listOf(summary.doctorName, summary.clinicName).filter { it.isNotBlank() }.joinToString(" — ")}",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Text(
                text = "مجموع رکوردها: ${JalaliDate.toPersianDigits(summary.totalRecords.toString())} (بیمار: ${JalaliDate.toPersianDigits((summary.tableRowCounts["patients"] ?: 0L).toString())} | پرونده: ${JalaliDate.toPersianDigits((summary.tableRowCounts["medical_records"] ?: 0L).toString())} | نوبت: ${JalaliDate.toPersianDigits((summary.tableRowCounts["appointments"] ?: 0L).toString())} | نسخه: ${JalaliDate.toPersianDigits((summary.tableRowCounts["prescriptions"] ?: 0L).toString())})",
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "نسخه قالب: DABK v${summary.formatVersion} | نسخه ساختار دیتابیس: ${summary.dbSchemaVersion}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
