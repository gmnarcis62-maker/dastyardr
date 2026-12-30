package com.example.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.SettingsBrightness
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.calendar.JalaliDate
import com.example.core.preferences.ThemeMode
import com.example.speech.SpeechEngineType
import com.example.speech.vosk.VoskModelInstallState
import com.example.speech.vosk.VoskModelManager
import com.example.ui.components.PrivacyShieldStrip
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusPill

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    backupController: BackupRestoreController? = null
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val backupState = backupController?.state?.collectAsStateWithLifecycle()?.value
    LaunchedEffect(state.lastBackup, backupController) {
        if (backupController != null) {
            backupController.updateLastBackupMetadata(state.lastBackup)
        }
    }

    var hasMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicPermission = granted
    }

    val voskZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.importVoskZip(uri)
    }

    var doctorNameInput by rememberSaveable { mutableStateOf(state.doctorName) }
    var clinicNameInput by rememberSaveable { mutableStateOf(state.clinicName) }
    var councilInput by rememberSaveable { mutableStateOf(state.medicalCouncilCode) }
    var tokenInput by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(state.doctorName, state.clinicName, state.medicalCouncilCode) {
        if (doctorNameInput.isEmpty() && state.doctorName.isNotEmpty()) doctorNameInput = state.doctorName
        if (clinicNameInput.isEmpty() && state.clinicName.isNotEmpty()) clinicNameInput = state.clinicName
        if (councilInput.isEmpty() && state.medicalCouncilCode.isNotEmpty()) councilInput = state.medicalCouncilCode
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "تنظیمات و موتورهای صوتی",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "پیکربندی آفلاین برنامه، اولویت سه‌گانه موتورهای گفتار فارسی و کلیدهای امن",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            item {
                AnimatedVisibility(visible = state.statusFeedback != null) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = state.statusFeedback.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = viewModel::clearFeedback) {
                                Text("بستن")
                            }
                        }
                    }
                }
            }

            // Dual Speech Engine Selector
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        SectionHeader(
                            title = "اولویت سه‌گانه و انتخاب موتور گفتار",
                            subtitle = "۱. داخلی اندروید ← ۲. Vosk آفلاین ← ۳. Ditfa آنلاین",
                            trailingContent = {
                                IconButton(onClick = viewModel::refreshDiagnostics) {
                                    Icon(
                                        imageVector = Icons.Outlined.Refresh,
                                        contentDescription = "بررسی مجدد موتورها"
                                    )
                                }
                            }
                        )

                        // Priority 1 toggle: Android SpeechRecognizer
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "اولویت Android SpeechRecognizer",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "به‌عنوان موتور اصلی فقط در صورت پشتیبانی فارسی و رعایت حریم خصوصی",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Switch(
                                checked = state.preferAndroidSpeechPrimary,
                                onCheckedChange = viewModel::setPreferAndroidSpeechPrimary,
                                modifier = Modifier.testTag("settings_prefer_android_switch")
                            )
                        }

                        // Priority 2 toggle: Vosk fallback
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "استفاده از Vosk در صورت شکست موتور اصلی",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "پشتیبان کاملاً آفلاین بدون خروج صدا از گوشی",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Switch(
                                checked = state.fallbackToVoskOnPrimaryFailure,
                                onCheckedChange = viewModel::setFallbackToVoskOnPrimaryFailure,
                                modifier = Modifier.testTag("settings_fallback_vosk_switch")
                            )
                        }

                        // Priority 3 toggle: Allow Ditfa online
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "اجازه استفاده از Ditfa آنلاین",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "حتی با فعال‌بودن این گزینه، ارسال صدا بدون رضایت صریح ممنوع است",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Switch(
                                checked = state.allowDitfaOnlineFallback,
                                onCheckedChange = viewModel::setAllowDitfaOnlineFallback,
                                modifier = Modifier.testTag("settings_allow_ditfa_fallback_switch")
                            )
                        }

                        // Live Android SpeechRecognizer capability & privacy summary
                        state.androidSpeechDiagnostic?.let { aDiag ->
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("settings_android_speech_status_card")
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "وضعیت تشخیص گفتار داخلی اندروید",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "سرویس فعال: ${aDiag.serviceProviderLabel ?: aDiag.serviceProviderPackage ?: "شناسایی نشد"}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    StatusPill(
                                        text = aDiag.persianSupportStatus.labelFa,
                                        containerColor = if (
                                            aDiag.persianSupportStatus == com.example.speech.PersianSupportStatus.SUPPORTED_ON_DEVICE ||
                                            aDiag.persianSupportStatus == com.example.speech.PersianSupportStatus.SUPPORTED
                                        ) {
                                            MaterialTheme.colorScheme.secondaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceVariant
                                        },
                                        contentColor = if (
                                            aDiag.persianSupportStatus == com.example.speech.PersianSupportStatus.SUPPORTED_ON_DEVICE ||
                                            aDiag.persianSupportStatus == com.example.speech.PersianSupportStatus.SUPPORTED
                                        ) {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                    StatusPill(
                                        text = aDiag.privacyStatus.labelFa,
                                        containerColor = if (aDiag.privacyStatus == com.example.speech.SpeechPrivacyStatus.LOCAL_ONLY) {
                                            MaterialTheme.colorScheme.secondaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.tertiaryContainer
                                        },
                                        contentColor = if (aDiag.privacyStatus == com.example.speech.SpeechPrivacyStatus.LOCAL_ONLY) {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onTertiaryContainer
                                        }
                                    )
                                    Text(
                                        text = aDiag.offlineSupportStatus.labelFa,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        SpeechEngineType.entries.forEach { engine ->
                            val selected = state.selectedEngine == engine
                            val diag = state.diagnostics.firstOrNull { it.engineType == engine }
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                },
                                border = BorderStroke(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant
                                    }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { viewModel.selectSpeechEngine(engine) }
                                    .testTag("settings_engine_${engine.name.lowercase()}")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    RadioButton(
                                        selected = selected,
                                        onClick = { viewModel.selectSpeechEngine(engine) }
                                    )
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                text = engine.titleFa,
                                                style = MaterialTheme.typography.titleSmall,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                            StatusPill(
                                                text = when (engine) {
                                                    SpeechEngineType.ANDROID_SPEECH -> "اولویت ۱ (سرویس دستگاه)"
                                                    SpeechEngineType.VOSK_OFFLINE -> "اولویت ۲ (آفلاین)"
                                                    SpeechEngineType.DITFA_ONLINE -> "اولویت ۳ (آنلاین اختیاری)"
                                                },
                                                containerColor = if (engine == SpeechEngineType.DITFA_ONLINE) {
                                                    MaterialTheme.colorScheme.tertiaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.secondaryContainer
                                                },
                                                contentColor = if (engine == SpeechEngineType.DITFA_ONLINE) {
                                                    MaterialTheme.colorScheme.onTertiaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSecondaryContainer
                                                }
                                            )
                                        }
                                        Text(
                                            text = engine.modelId,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        if (diag != null) {
                                            Text(
                                                text = diag.detailMessageFa,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "بازگشت خودکار به آفلاین در قطع اینترنت",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "در صورت نبود اتصال، موتور Vosk به‌جای Ditfa انتخاب می‌شود",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Switch(
                                checked = state.autoFallbackToOffline,
                                onCheckedChange = viewModel::setAutoFallbackToOffline,
                                modifier = Modifier.testTag("settings_auto_fallback_switch")
                            )
                        }
                    }
                }
            }

            // Vosk offline model management
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        SectionHeader(
                            title = "مدیریت مدل آفلاین Vosk",
                            subtitle = VoskModelManager.MODEL_ID
                        )
                        val installState = state.voskInstallState
                        when (installState) {
                            is VoskModelInstallState.Installed -> {
                                StatusPill(
                                    text = "نصب‌شده (${"%.1f".format(installState.sizeBytes / (1024f * 1024f))} MB)",
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    leadingIcon = Icons.Outlined.CloudDownload
                                )
                                if (!installState.sha256Hex.isNullOrBlank()) {
                                    Text(
                                        text = "SHA-256 محلی: ${installState.sha256Hex.take(16)}… (منبع رسمی فایل هش منتشر نمی‌کند)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            is VoskModelInstallState.Downloading -> {
                                Text(
                                    text = "در حال دانلود: ${installState.progressPercent}% (${"%.1f".format(installState.downloadedMb)} از ${"%.1f".format(installState.totalMb)} MB)",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                androidx.compose.material3.LinearProgressIndicator(
                                    progress = { installState.progressPercent / 100f },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedButton(onClick = viewModel::cancelVoskDownload) {
                                    Text("لغو دانلود")
                                }
                            }
                            is VoskModelInstallState.Verifying -> {
                                Text(
                                    text = "در حال بررسی ساختار و استخراج فایل‌های مدل...",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            is VoskModelInstallState.Failed -> {
                                Text(
                                    text = installState.reasonFa,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            VoskModelInstallState.NotInstalled -> {
                                StatusPill(
                                    text = "نصب نشده (حدود ۵۳.۴ مگابایت)",
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    leadingIcon = Icons.Outlined.CloudDownload
                                )
                            }
                        }
                        Text(
                            text = "مدل در حافظه داخلی و خصوصی برنامه نگهداری می‌شود و نیازی به مجوز دسترسی گسترده به حافظه دستگاه ندارد.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (installState is VoskModelInstallState.Installed) {
                                OutlinedButton(onClick = viewModel::removeVoskModel) {
                                    Icon(
                                        imageVector = Icons.Outlined.DeleteOutline,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("حذف مدل")
                                }
                            } else if (installState !is VoskModelInstallState.Downloading) {
                                Button(
                                    onClick = viewModel::requestVoskDownload,
                                    modifier = Modifier.testTag("settings_vosk_download_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.CloudDownload,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("دانلود مدل")
                                }
                                OutlinedButton(
                                    onClick = { voskZipLauncher.launch(arrayOf("application/zip", "*/*")) },
                                    modifier = Modifier.testTag("settings_vosk_zip_button")
                                ) {
                                    Text("نصب از ZIP")
                                }
                            }
                        }
                    }
                }
            }

            // Ditfa online consent, quota & Keystore token
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        SectionHeader(
                            title = "تنظیمات امنیتی موتور آنلاین Ditfa",
                            subtitle = "مدل ditfa/fa-stt-v1 — بدون ارسال پنهان صدا"
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "رضایت ارسال صوت به سرویس آنلاین",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "فقط با رضایت صریح پزشک و بیمار فعال شود.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Switch(
                                checked = state.onlineAudioConsentGranted,
                                onCheckedChange = viewModel::setOnlineAudioConsent,
                                modifier = Modifier.testTag("settings_ditfa_consent_switch")
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StatusPill(
                                text = "سهمیه مصرفی: ${JalaliDate.toPersianDigits(state.ditfaQuotaUsed.toString())} از ${JalaliDate.toPersianDigits(state.ditfaQuotaLimit.toString())}",
                                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            StatusPill(
                                text = if (state.hasDitfaTokenSaved) "توکن ثبت‌شده" else "بدون توکن",
                                containerColor = if (state.hasDitfaTokenSaved) {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                },
                                contentColor = if (state.hasDitfaTokenSaved) {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onTertiaryContainer
                                },
                                leadingIcon = Icons.Outlined.Key
                            )
                        }

                        OutlinedTextField(
                            value = tokenInput,
                            onValueChange = { tokenInput = it },
                            label = { Text("توکن اختیاری Ditfa (ذخیره رمزنگاری‌شده)") },
                            placeholder = { Text("در Android Keystore ذخیره می‌شود") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_ditfa_token_input")
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    viewModel.saveDitfaToken(tokenInput)
                                    tokenInput = ""
                                },
                                modifier = Modifier.testTag("settings_save_token_button")
                            ) {
                                Text("ذخیره امن توکن")
                            }
                            if (state.hasDitfaTokenSaved) {
                                OutlinedButton(
                                    onClick = viewModel::refreshDitfaCredits,
                                    modifier = Modifier.testTag("settings_check_credits_button")
                                ) {
                                    Text("استعلام اعتبار")
                                }
                                OutlinedButton(
                                    onClick = viewModel::clearDitfaToken,
                                    modifier = Modifier.testTag("settings_clear_token_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.DeleteOutline,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("حذف")
                                }
                            }
                        }
                        if (!state.ditfaWalletBalance.isNullOrBlank()) {
                            Text(
                                text = "آخرین وضعیت اعتبار API: ${state.ditfaWalletBalance}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            // Runtime Microphone Permission Check
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Mic,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = "مجوز میکروفون (حداقلی)",
                                    style = MaterialTheme.typography.titleSmall
                                )
                            }
                            Text(
                                text = if (hasMicPermission) {
                                    "مجوز ضبط صدا فعال است."
                                } else {
                                    "فقط هنگام نیاز به دیکته صوتی درخواست می‌شود."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (hasMicPermission) {
                            StatusPill(
                                text = "مجاز",
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        } else {
                            OutlinedButton(
                                onClick = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                                modifier = Modifier.testTag("settings_request_mic_button")
                            ) {
                                Text("بررسی مجوز")
                            }
                        }
                    }
                }
            }

            // Theme Mode
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        SectionHeader(title = "حالت نمایش روشن / تاریک")
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val items = listOf(
                                Triple(ThemeMode.SYSTEM, "سیستم", Icons.Outlined.SettingsBrightness),
                                Triple(ThemeMode.LIGHT, "روشن", Icons.Outlined.LightMode),
                                Triple(ThemeMode.DARK, "تاریک", Icons.Outlined.DarkMode)
                            )
                            items.forEach { (mode, label, icon) ->
                                val selected = state.themeMode == mode
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    },
                                    border = BorderStroke(
                                        width = if (selected) 1.5.dp else 1.dp,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant
                                        }
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(50.dp)
                                        .clickable { viewModel.setThemeMode(mode) }
                                        .testTag("settings_theme_${mode.name.lowercase()}")
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        Icon(
                                            imageVector = icon,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                            tint = if (selected) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (selected) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Local Doctor Profile
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        SectionHeader(title = "مشخصات پزشک و مطب")
                        OutlinedTextField(
                            value = doctorNameInput,
                            onValueChange = { doctorNameInput = it },
                            label = { Text("نام پزشک") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = clinicNameInput,
                            onValueChange = { clinicNameInput = it },
                            label = { Text("نام مطب") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = councilInput,
                            onValueChange = { councilInput = it },
                            label = { Text("شماره نظام پزشکی") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                viewModel.saveDoctorProfile(doctorNameInput, clinicNameInput, councilInput)
                            },
                            modifier = Modifier.testTag("settings_save_profile_button")
                        ) {
                            Text("ذخیره مشخصات")
                        }
                    }
                }
            }

            // Encrypted portable backup & restore section
            if (backupController != null && backupState != null) {
                item {
                    BackupRestoreSection(
                        backupState = backupState,
                        controller = backupController
                    )
                }
            }

            // Security architecture badge
            item {
                PrivacyShieldStrip(
                    title = if (state.keystoreAvailable) {
                        "رمزنگاری کامل دیتابیس با SQLCipher (AES-256) و Android Keystore"
                    } else {
                        "محرمانگی محلی و عدم اتصال به ابر"
                    },
                    subtitle = if (com.example.BuildConfig.DEBUG) {
                        "فایل اصلی و WAL دیتابیس و کلیدهای حساس محافظت می‌شوند. FLAG_SECURE در نسخه Release فعال است و در نسخه Debug برای نمایش شبیه‌ساز خاموش شده. هیچ پشتیبان‌گیری ابری فعال نیست."
                    } else {
                        "فایل اصلی و WAL دیتابیس، کلیدهای حساس و نمایش صفحه (FLAG_SECURE) محافظت می‌شوند. هیچ پشتیبان‌گیری ابری فعال نیست."
                    }
                )
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}
