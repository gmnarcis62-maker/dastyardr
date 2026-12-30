package com.example.ui.voice

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.calendar.JalaliDate
import com.example.core.validation.PatientValidators
import com.example.speech.SpeechEngineType
import com.example.speech.SpeechSelectionMode
import com.example.speech.audio.RecordingStatus
import com.example.speech.audio.WavFileHelper
import com.example.speech.vosk.VoskModelInstallState
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusPill

@Composable
fun VoiceDictationScreen(
    viewModel: VoiceDictationViewModel,
    onOpenSettings: () -> Unit,
    onOpenPatientDetail: (Long) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var micDeniedMessage by remember { mutableStateOf<String?>(null) }
    var showPatientDropdown by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicPermission = granted
        if (granted) {
            micDeniedMessage = null
            viewModel.startRecording()
        } else {
            micDeniedMessage = "مجوز میکروفون رد شد. برای ضبط صدا، دسترسی میکروفون را در تنظیمات اندروید فعال کنید."
        }
    }

    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importVoskZip(uri)
        }
    }

    // Prevent unintended background recording on screen leave / lock
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                viewModel.onLifecycleBackgrounded()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val selectedPatient = state.patients.firstOrNull { it.id == state.selectedPatientId }
    val isAudioRecordRecording = state.captureState.status == RecordingStatus.RECORDING
    val isRecording = isAudioRecordRecording || state.isAndroidSpeechListening
    val isPaused = state.captureState.status == RecordingStatus.PAUSED && !state.isAndroidSpeechListening
    val isActiveSession = isRecording || isPaused
    val activeElapsedMs = if (state.isAndroidSpeechListening) {
        state.androidSpeechElapsedMs
    } else {
        state.captureState.elapsedMs
    }
    val activeRmsLevel = if (state.isAndroidSpeechListening) {
        state.androidSpeechRmsLevel
    } else {
        state.captureState.audioLevel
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
                .widthIn(max = 820.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Title
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "ثبت اطلاعات با صدا",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "متن خام گفتار صرفاً به‌عنوان یادداشت پیش‌نویس ذخیره می‌شود و بدون تأیید پزشک تشخیص یا دارو ثبت نمی‌گردد.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Messages / Errors
            item {
                AnimatedVisibility(visible = micDeniedMessage != null || state.errorMessage != null || state.feedbackMessage != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val err = micDeniedMessage ?: state.errorMessage
                        if (err != null) {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.WarningAmber,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = err,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(onClick = {
                                        micDeniedMessage = null
                                        viewModel.clearMessages()
                                    }) {
                                        Icon(Icons.Outlined.Close, contentDescription = "بستن")
                                    }
                                }
                            }
                        }
                        state.feedbackMessage?.let { fb ->
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = fb,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(onClick = viewModel::clearMessages) {
                                        Text("بستن")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Resumable chunked Ditfa banner when a long recording partially succeeded
            item {
                AnimatedVisibility(visible = state.pendingChunkCount > 0) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("voice_pending_chunks_banner")
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "${JalaliDate.toPersianDigits(state.completedChunkCount.toString())} از ${JalaliDate.toPersianDigits(state.totalChunkCount.toString())} بخش تبدیل و ذخیره شد. ${JalaliDate.toPersianDigits(state.pendingChunkCount.toString())} بخش باقی مانده است.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = viewModel::resumePendingDitfaChunks,
                                    enabled = !state.isProcessingAudio,
                                    modifier = Modifier.testTag("voice_resume_chunks_button")
                                ) {
                                    Text("ادامه ارسال")
                                }
                                OutlinedButton(
                                    onClick = viewModel::discardPendingChunks,
                                    enabled = !state.isProcessingAudio,
                                    modifier = Modifier.testTag("voice_discard_chunks_button")
                                ) {
                                    Text("حذف صداهای موقت")
                                }
                            }
                        }
                    }
                }
            }

            // Patient Selector
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SectionHeader(title = "انتخاب بیمار")
                        Box {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { showPatientDropdown = true }
                                    .testTag("voice_patient_selector")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = selectedPatient?.let {
                                            "${it.fullName} (${JalaliDate.toPersianDigits(it.fileCode)})"
                                        } ?: "بدون انتخاب بیمار (فقط پیش‌نویس عمومی)",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = "تغییر",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                            DropdownMenu(
                                expanded = showPatientDropdown,
                                onDismissRequest = { showPatientDropdown = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("بدون انتخاب بیمار") },
                                    onClick = {
                                        viewModel.onPatientSelected(null)
                                        showPatientDropdown = false
                                    }
                                )
                                state.patients.forEach { p ->
                                    DropdownMenuItem(
                                        text = { Text("${p.fullName} — ${p.fileCode}") },
                                        onClick = {
                                            viewModel.onPatientSelected(p.id)
                                            showPatientDropdown = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Engine Mode Selector & Active Engine Banner
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "موتور تشخیص گفتار",
                                style = MaterialTheme.typography.titleSmall
                            )
                            StatusPill(
                                text = state.activeEngineType.titleFa,
                                containerColor = when (state.activeEngineType) {
                                    SpeechEngineType.VOSK_OFFLINE -> MaterialTheme.colorScheme.secondaryContainer
                                    SpeechEngineType.ANDROID_SPEECH -> MaterialTheme.colorScheme.primaryContainer
                                    SpeechEngineType.DITFA_ONLINE -> MaterialTheme.colorScheme.tertiaryContainer
                                },
                                contentColor = when (state.activeEngineType) {
                                    SpeechEngineType.VOSK_OFFLINE -> MaterialTheme.colorScheme.onSecondaryContainer
                                    SpeechEngineType.ANDROID_SPEECH -> MaterialTheme.colorScheme.onPrimaryContainer
                                    SpeechEngineType.DITFA_ONLINE -> MaterialTheme.colorScheme.onTertiaryContainer
                                },
                                leadingIcon = if (state.activeEngineType == SpeechEngineType.VOSK_OFFLINE) {
                                    Icons.Outlined.CloudOff
                                } else {
                                    Icons.Outlined.Mic
                                }
                            )
                        }

                        StatusPill(
                            text = state.activePrivacyStatus.labelFa,
                            containerColor = if (state.activePrivacyStatus == com.example.speech.SpeechPrivacyStatus.LOCAL_ONLY) {
                                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                            } else {
                                MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.8f)
                            },
                            contentColor = if (state.activePrivacyStatus == com.example.speech.SpeechPrivacyStatus.LOCAL_ONLY) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            }
                        )

                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            SpeechSelectionMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = state.selectionMode == mode,
                                    onClick = { viewModel.onSelectionModeChanged(mode) },
                                    label = { Text(mode.labelFa) },
                                    enabled = !isActiveSession,
                                    modifier = Modifier.testTag("voice_mode_${mode.name.lowercase()}")
                                )
                            }
                        }

                        state.activeEngineNoteFa?.let { note ->
                            Text(
                                text = note,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (state.isFallbackActive) {
                                    MaterialTheme.colorScheme.tertiary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }

                        // Compact Vosk model download/import bar when missing or downloading
                        VoskQuickSetupBar(
                            installState = state.voskInstallState,
                            onDownload = viewModel::downloadVoskModel,
                            onCancelDownload = viewModel::cancelVoskDownload,
                            onImportZip = { zipPickerLauncher.launch(arrayOf("application/zip", "*/*")) },
                            onOpenSettings = onOpenSettings
                        )
                    }
                }
            }

            // Large Microphone Recorder Studio Card
            item {
                val pulseScale by animateFloatAsState(
                    targetValue = if (isRecording) 1f + (activeRmsLevel * 0.28f) else 1f,
                    label = "micPulse"
                )
                val elapsedSeconds = (activeElapsedMs / 1000L).toInt()
                val formattedTime = JalaliDate.toPersianDigits(
                    "%02d:%02d".format(elapsedSeconds / 60, elapsedSeconds % 60)
                )

                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        StatusPill(
                            text = state.recognitionStatusLabelFa,
                            containerColor = if (isRecording) {
                                MaterialTheme.colorScheme.errorContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            contentColor = if (isRecording) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )

                        // Warning near 2-min limit for Ditfa online API
                        if (isActiveSession &&
                            state.activeEngineType == SpeechEngineType.DITFA_ONLINE &&
                            elapsedSeconds >= 100
                        ) {
                            Text(
                                text = "هشدار: سقف مجاز ارسال به Ditfa ۲ دقیقه است (${WavFileHelper.MAX_DITFA_DURATION_SECONDS - elapsedSeconds} ثانیه باقی‌مانده).",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        // Pulsing large mic button
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.size(118.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(104.dp)
                                    .scale(pulseScale)
                                    .clip(CircleShape)
                                    .background(
                                        if (isRecording) {
                                            MaterialTheme.colorScheme.error.copy(alpha = 0.16f)
                                        } else {
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                        }
                                    )
                            )
                            Surface(
                                shape = CircleShape,
                                color = if (isRecording) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                contentColor = if (isRecording) {
                                    MaterialTheme.colorScheme.onError
                                } else {
                                    MaterialTheme.colorScheme.onPrimary
                                },
                                shadowElevation = 4.dp,
                                modifier = Modifier
                                    .size(78.dp)
                                    .clickable(enabled = !state.isProcessingAudio) {
                                        when {
                                            isRecording -> viewModel.pauseRecording()
                                            isPaused -> viewModel.resumeRecording()
                                            else -> {
                                                if (hasMicPermission) {
                                                    viewModel.startRecording()
                                                } else {
                                                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                                }
                                            }
                                        }
                                    }
                                    .testTag("voice_main_mic_button")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    if (state.isProcessingAudio) {
                                        CircularProgressIndicator(
                                            color = MaterialTheme.colorScheme.onPrimary,
                                            modifier = Modifier.size(28.dp),
                                            strokeWidth = 3.dp
                                        )
                                    } else {
                                        Icon(
                                            imageVector = when {
                                                isRecording -> Icons.Outlined.Pause
                                                isPaused -> Icons.Outlined.PlayArrow
                                                else -> Icons.Outlined.Mic
                                            },
                                            contentDescription = "دکمه اصلی ضبط صدا",
                                            modifier = Modifier.size(36.dp)
                                        )
                                    }
                                }
                            }
                        }

                        // Timer & live audio level bar
                        Text(
                            text = formattedTime,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.testTag("voice_timer_text")
                        )

                        LinearProgressIndicator(
                            progress = { if (isRecording) activeRmsLevel else 0f },
                            modifier = Modifier
                                .fillMaxWidth(0.75f)
                                .height(8.dp)
                                .clip(CircleShape)
                        )

                        // Recording controls row (Start / Pause / Resume / Stop / Cancel)
                        if (isActiveSession) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedButton(
                                    onClick = viewModel::cancelRecording,
                                    modifier = Modifier.testTag("voice_cancel_button")
                                ) {
                                    Icon(Icons.Outlined.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("لغو")
                                }
                                if (isRecording && !state.isAndroidSpeechListening) {
                                    OutlinedButton(onClick = viewModel::pauseRecording) {
                                        Icon(Icons.Outlined.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("مکث")
                                    }
                                } else if (isPaused) {
                                    OutlinedButton(onClick = viewModel::resumeRecording) {
                                        Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("ادامه")
                                    }
                                }
                                Button(
                                    onClick = viewModel::stopRecordingAndTranscribe,
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary),
                                    modifier = Modifier.testTag("voice_stop_button")
                                ) {
                                    Icon(Icons.Outlined.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("توقف و تبدیل")
                                }
                            }
                        } else {
                            Text(
                                text = "برای شروع ضبط صدای پزشک، دکمه میکروفون را لمس کنید.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Live partial transcript + editable final text box
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        SectionHeader(
                            title = "متن گفتار (قابل ویرایش)",
                            subtitle = if (state.alreadyAttachedToRecord) {
                                "ثبت‌شده در پرونده بیمار"
                            } else {
                                "متن با چرخش صفحه حفظ می‌شود"
                            },
                            trailingContent = {
                                IconButton(
                                    onClick = viewModel::requestClearTranscript,
                                    enabled = state.transcriptText.isNotBlank(),
                                    modifier = Modifier.testTag("voice_clear_text_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.DeleteOutline,
                                        contentDescription = "پاک کردن متن",
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        )

                        AnimatedVisibility(visible = state.partialLiveText.isNotBlank()) {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "تشخیص زنده: ${state.partialLiveText}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontStyle = FontStyle.Italic,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }

                        OutlinedTextField(
                            value = state.transcriptText,
                            onValueChange = viewModel::onTranscriptEdited,
                            placeholder = { Text("متن تبدیل‌شده اینجا نمایش داده می‌شود و می‌توانید آن را ویرایش کنید...") },
                            minLines = 5,
                            maxLines = 12,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("voice_transcript_editor")
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = viewModel::saveDraft,
                                enabled = state.transcriptText.isNotBlank() && !isActiveSession,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("voice_save_draft_button")
                            ) {
                                Icon(Icons.Outlined.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("ذخیره پیش‌نویس")
                            }
                            Button(
                                onClick = viewModel::requestAttachToPatientRecord,
                                enabled = state.transcriptText.isNotBlank() && !isActiveSession && !state.alreadyAttachedToRecord,
                                modifier = Modifier
                                    .weight(1.2f)
                                    .testTag("voice_attach_ehr_button")
                            ) {
                                Icon(Icons.Outlined.AttachFile, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("ثبت در پرونده بیمار")
                            }
                        }
                    }
                }
            }

            // Saved drafts list
            if (state.savedDrafts.isNotEmpty()) {
                item {
                    SectionHeader(
                        title = "پیش‌نویس‌های ذخیره‌شده",
                        subtitle = "${JalaliDate.toPersianDigits(state.savedDrafts.size.toString())} مورد"
                    )
                }
                items(items = state.savedDrafts, key = { it.id }) { draft ->
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.loadDraft(draft) }
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = PatientValidators.formatJalaliDisplay(draft.dateJalali),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = when (draft.engineType) {
                                        SpeechEngineType.ANDROID_SPEECH.name -> "Android"
                                        SpeechEngineType.DITFA_ONLINE.name -> "Ditfa"
                                        else -> "Vosk"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = draft.transcriptText,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }

    // Clear Text Confirmation Dialog
    if (state.showClearConfirmDialog) {
        AlertDialog(
            onDismissRequest = viewModel::dismissClearDialog,
            title = { Text("پاک کردن متن") },
            text = { Text("آیا از پاک کردن کامل متن فعلی مطمئن هستید؟") },
            confirmButton = {
                Button(
                    onClick = viewModel::confirmClearTranscript,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("پاک کردن") }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissClearDialog) { Text("انصراف") }
            }
        )
    }

    // Confirm Attach to Patient EHR Dialog
    if (state.showAttachConfirmDialog && selectedPatient != null) {
        AlertDialog(
            onDismissRequest = viewModel::dismissAttachDialog,
            icon = {
                Icon(Icons.Outlined.AttachFile, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            },
            title = { Text("ثبت یادداشت پیش‌نویس در پرونده") },
            text = {
                Text(
                    "متن خام گفتار به‌عنوان «یادداشت پیش‌نویس» در پرونده «${selectedPatient.fullName}» ذخیره می‌شود.\n\n" +
                        "توجه: هیچ تشخیص قطعی، دارو یا دستور درمانی به‌صورت خودکار ثبت نمی‌شود و باید پس از بررسی پزشک تکمیل گردد."
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmAttachDraftToMedicalRecord(onOpenPatientDetail) },
                    modifier = Modifier.testTag("voice_confirm_attach_button")
                ) { Text("تأیید و ثبت") }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissAttachDialog) { Text("انصراف") }
            }
        )
    }
}

@Composable
private fun VoskQuickSetupBar(
    installState: VoskModelInstallState,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onImportZip: () -> Unit,
    onOpenSettings: () -> Unit
) {
    when (installState) {
        is VoskModelInstallState.Installed -> {
            StatusPill(
                text = "مدل آفلاین فارسی نصب است (${"%.1f".format(installState.sizeBytes / (1024f * 1024f))} MB)",
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
        is VoskModelInstallState.Downloading -> {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "در حال دانلود مدل Vosk: ${installState.progressPercent}%",
                        style = MaterialTheme.typography.labelMedium
                    )
                    TextButton(onClick = onCancelDownload) { Text("لغو") }
                }
                LinearProgressIndicator(
                    progress = { installState.progressPercent / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        is VoskModelInstallState.Verifying -> {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text("در حال بررسی و استخراج مدل...", style = MaterialTheme.typography.labelMedium)
            }
        }
        is VoskModelInstallState.Failed -> {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = installState.reasonFa,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onDownload) { Text("تلاش مجدد دانلود") }
                    OutlinedButton(onClick = onImportZip) { Text("نصب از ZIP محلی") }
                }
            }
        }
        VoskModelInstallState.NotInstalled -> {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onDownload,
                    modifier = Modifier.testTag("voice_download_vosk_button")
                ) {
                    Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("دانلود مدل Vosk (53MB)")
                }
                OutlinedButton(
                    onClick = onImportZip,
                    modifier = Modifier.testTag("voice_import_zip_button")
                ) {
                    Icon(Icons.Outlined.FolderZip, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("نصب از ZIP محلی")
                }
                TextButton(onClick = onOpenSettings) {
                    Text("تنظیمات Ditfa")
                }
            }
        }
    }
}
