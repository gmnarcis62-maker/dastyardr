package com.example.ui.patients

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Badge
import androidx.compose.material.icons.outlined.Cake
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.MedicalInformation
import androidx.compose.material.icons.outlined.Phone
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.calendar.JalaliDate
import com.example.core.validation.PatientValidators
import com.example.data.local.entity.BiologicalSex
import com.example.data.local.entity.MedicalRecordEntity
import com.example.data.local.entity.PatientEntity
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusPill

@Composable
fun PatientDetailScreen(
    viewModel: PatientDetailViewModel,
    onBack: () -> Unit,
    onEditPatient: (Long) -> Unit,
    onPatientDeleted: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    if (state.isLoading) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    val patient = state.patient
    if (patient == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("پرونده بیمار یافت نشد.", style = MaterialTheme.typography.titleMedium)
                Button(onClick = onBack) { Text("بازگشت") }
            }
        }
        return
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
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Top bar
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("patient_detail_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "بازگشت"
                        )
                    }
                    Text(
                        text = "پرونده بیمار",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { onEditPatient(patient.id) },
                        modifier = Modifier.testTag("patient_detail_edit_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Edit,
                            contentDescription = "ویرایش مشخصات بیمار"
                        )
                    }
                    IconButton(
                        onClick = viewModel::requestDeletePatient,
                        modifier = Modifier.testTag("patient_detail_delete_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "حذف پرونده بیمار",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            // Feedback banner
            item {
                AnimatedVisibility(visible = state.feedbackMessage != null) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = state.feedbackMessage.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = viewModel::clearFeedback) {
                                Text("بستن")
                            }
                        }
                    }
                }
            }

            // Patient summary card
            item {
                PatientSummaryCard(patient = patient, visitCount = state.records.size)
            }

            // Clinical alerts (Allergies / Chronic conditions)
            if (patient.allergies.isNotBlank() || patient.chronicConditions.isNotBlank()) {
                item {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.3f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.WarningAmber,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "هشدارهای بالینی",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            if (patient.allergies.isNotBlank()) {
                                Text(
                                    text = "حساسیت: ${patient.allergies}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                            if (patient.chronicConditions.isNotBlank()) {
                                Text(
                                    text = "بیماری زمینه‌ای: ${patient.chronicConditions}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
                    }
                }
            }

            // EHR Section Header
            item {
                SectionHeader(
                    title = "پرونده الکترونیکی پزشکی (سوابق ویزیت)",
                    subtitle = "${JalaliDate.toPersianDigits(state.records.size.toString())} ویزیت ثبت‌شده",
                    trailingContent = {
                        TextButton(
                            onClick = viewModel::openNewVisitEditor,
                            modifier = Modifier.testTag("patient_detail_add_visit_text_button")
                        ) {
                            Text("ثبت ویزیت")
                        }
                    }
                )
            }

            if (state.records.isEmpty()) {
                item {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.MedicalInformation,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(34.dp)
                            )
                            Text(
                                text = "هنوز ویزیتی ثبت نشده است",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = "شرح حال، معاینه بالینی، تشخیص و طرح درمان را برای این بیمار ثبت کنید.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(items = state.records, key = { it.id }) { record ->
                    MedicalRecordCard(
                        record = record,
                        onEdit = { viewModel.openEditVisitEditor(record) },
                        onDelete = { viewModel.requestDeleteRecord(record) }
                    )
                }
            }
        }

        ExtendedFloatingActionButton(
            onClick = viewModel::openNewVisitEditor,
            icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
            text = { Text("ویزیت جدید") },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .testTag("patient_detail_add_visit_fab")
        )
    }

    // Visit Editor Dialog
    val editor = state.visitEditor
    if (editor != null) {
        VisitRecordEditorDialog(
            state = editor,
            onUpdate = viewModel::updateVisitEditor,
            onDismiss = viewModel::closeVisitEditor,
            onSave = viewModel::saveVisitRecord
        )
    }

    // Delete Visit Confirmation
    val pendingRecord = state.pendingDeleteRecord
    if (pendingRecord != null) {
        AlertDialog(
            onDismissRequest = viewModel::dismissDeleteRecord,
            title = { Text("حذف سابقه ویزیت") },
            text = {
                Text(
                    "آیا از حذف ویزیت تاریخ ${PatientValidators.formatJalaliDisplay(pendingRecord.visitDateJalali)} («${pendingRecord.chiefComplaint}») مطمئن هستید؟"
                )
            },
            confirmButton = {
                Button(
                    onClick = viewModel::confirmDeleteRecord,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("حذف")
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissDeleteRecord) { Text("انصراف") }
            }
        )
    }

    // Delete Patient Confirmation
    if (state.showDeletePatientDialog) {
        AlertDialog(
            onDismissRequest = viewModel::dismissDeletePatient,
            icon = {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text("حذف کامل پرونده بیمار") },
            text = {
                Text(
                    "با حذف «${patient.fullName}»، تمامی ${JalaliDate.toPersianDigits(state.records.size.toString())} ویزیت و سوابق مرتبط به‌صورت دائمی پاک می‌شوند."
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmDeletePatient(onPatientDeleted) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.testTag("patient_detail_confirm_delete_button")
                ) {
                    Text("حذف دائمی")
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissDeletePatient) { Text("انصراف") }
            }
        )
    }
}

@Composable
private fun PatientSummaryCard(
    patient: PatientEntity,
    visitCount: Int
) {
    val sexLabel = when (patient.sex) {
        BiologicalSex.FEMALE -> "زن"
        BiologicalSex.MALE -> "مرد"
        BiologicalSex.UNSPECIFIED -> "نامشخص"
    }
    val initial = patient.fullName.trim().firstOrNull()?.toString() ?: "ب"

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = initial,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = patient.fullName,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatusPill(
                            text = JalaliDate.toPersianDigits(patient.fileCode),
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        StatusPill(
                            text = sexLabel,
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (patient.bloodType.isNotBlank()) {
                            StatusPill(
                                text = "گروه ${patient.bloodType}",
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoRow(
                    icon = Icons.Outlined.Phone,
                    label = "شماره تماس",
                    value = JalaliDate.toPersianDigits(patient.phoneNumber.ifBlank { "—" })
                )
                InfoRow(
                    icon = Icons.Outlined.Badge,
                    label = "کد ملی",
                    value = JalaliDate.toPersianDigits(patient.nationalId.ifBlank { "ثبت نشده" })
                )
                InfoRow(
                    icon = Icons.Outlined.Cake,
                    label = "تاریخ تولد شمسی",
                    value = PatientValidators.formatJalaliDisplay(patient.birthDateJalali)
                )
                InfoRow(
                    icon = Icons.Outlined.Home,
                    label = "آدرس",
                    value = patient.address.ifBlank { "ثبت نشده" }
                )
                if (patient.emergencyContact.isNotBlank()) {
                    InfoRow(
                        icon = Icons.Outlined.Phone,
                        label = "تماس اضطراری",
                        value = JalaliDate.toPersianDigits(patient.emergencyContact)
                    )
                }
                if (patient.notes.isNotBlank()) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "یادداشت: ${patient.notes}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
            Text(
                text = "مجموع ویزیت‌ها: ${JalaliDate.toPersianDigits(visitCount.toString())}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun InfoRow(
    icon: ImageVector,
    label: String,
    value: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(16.dp)
        )
        Text(
            text = "$label:",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun MedicalRecordCard(
    record: MedicalRecordEntity,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("medical_record_card_${record.id}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                StatusPill(
                    text = PatientValidators.formatJalaliDisplay(record.visitDateJalali),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Row {
                    IconButton(onClick = onEdit) {
                        Icon(
                            imageVector = Icons.Outlined.Edit,
                            contentDescription = "ویرایش ویزیت",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "حذف ویزیت",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            Text(
                text = record.chiefComplaint,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            if (record.vitalsSummary.isNotBlank()) {
                RecordDetailLine("علائم حیاتی", record.vitalsSummary)
            }
            if (record.historyNotes.isNotBlank()) {
                RecordDetailLine("شرح‌حال", record.historyNotes)
            }
            if (record.physicalExam.isNotBlank()) {
                RecordDetailLine("معاینه بالینی", record.physicalExam)
            }
            if (record.diagnosis.isNotBlank()) {
                RecordDetailLine("تشخیص", record.diagnosis)
            }
            if (record.treatmentPlan.isNotBlank()) {
                RecordDetailLine("طرح درمان", record.treatmentPlan)
            }
        }
    }
}

@Composable
private fun RecordDetailLine(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun VisitRecordEditorDialog(
    state: VisitEditorState,
    onUpdate: ((VisitEditorState) -> VisitEditorState) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (state.editingRecordId != null) "ویرایش ویزیت" else "ثبت ویزیت جدید")
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = state.visitDateJalali,
                    onValueChange = { v -> onUpdate { it.copy(visitDateJalali = v, visitDateError = null) } },
                    label = { Text("تاریخ ویزیت شمسی *") },
                    placeholder = { Text("1405/10/08") },
                    isError = state.visitDateError != null,
                    supportingText = state.visitDateError?.let { { Text(it) } },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("visit_editor_date_input")
                )
                OutlinedTextField(
                    value = state.chiefComplaint,
                    onValueChange = { v -> onUpdate { it.copy(chiefComplaint = v, chiefComplaintError = null) } },
                    label = { Text("شکایت اصلی *") },
                    isError = state.chiefComplaintError != null,
                    supportingText = state.chiefComplaintError?.let { { Text(it) } },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("visit_editor_complaint_input")
                )
                OutlinedTextField(
                    value = state.vitalsSummary,
                    onValueChange = { v -> onUpdate { it.copy(vitalsSummary = v) } },
                    label = { Text("علائم حیاتی (فشار، نبض، تب...)") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = state.historyNotes,
                    onValueChange = { v -> onUpdate { it.copy(historyNotes = v) } },
                    label = { Text("شرح‌حال") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = state.physicalExam,
                    onValueChange = { v -> onUpdate { it.copy(physicalExam = v) } },
                    label = { Text("معاینه بالینی") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = state.diagnosis,
                    onValueChange = { v -> onUpdate { it.copy(diagnosis = v) } },
                    label = { Text("تشخیص") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("visit_editor_diagnosis_input")
                )
                OutlinedTextField(
                    value = state.treatmentPlan,
                    onValueChange = { v -> onUpdate { it.copy(treatmentPlan = v) } },
                    label = { Text("طرح درمان") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onSave,
                modifier = Modifier.testTag("visit_editor_save_button")
            ) {
                Text("ذخیره ویزیت")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("انصراف") }
        }
    )
}
