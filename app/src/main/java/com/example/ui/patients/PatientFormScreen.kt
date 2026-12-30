package com.example.ui.patients

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.entity.BiologicalSex
import com.example.ui.components.SectionHeader

@Composable
fun PatientFormScreen(
    viewModel: PatientFormViewModel,
    onBack: () -> Unit,
    onSaved: (Long) -> Unit,
    onOpenExistingPatient: (Long) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    if (state.isLoading) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("patient_form_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "بازگشت"
                    )
                }
                Text(
                    text = if (state.isEditMode) "ویرایش مشخصات بیمار" else "ثبت بیمار جدید",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            // Duplicate Conflict Warning Banner
            AnimatedVisibility(visible = state.duplicateConflictMessage != null) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "جلوگیری از ثبت تکراری",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = state.duplicateConflictMessage.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                        val conflictId = state.duplicateConflictPatientId
                        if (conflictId != null) {
                            TextButton(onClick = { onOpenExistingPatient(conflictId) }) {
                                Text("مشاهده")
                            }
                        }
                    }
                }
            }

            // Core Identity & Contact Fields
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
                        title = "مشخصات هویتی و تماس",
                        subtitle = "فیلدهای ستاره‌دار الزامی هستند"
                    )

                    OutlinedTextField(
                        value = state.fullName,
                        onValueChange = viewModel::onFullNameChanged,
                        label = { Text("نام و نام خانوادگی *") },
                        placeholder = { Text("مثلاً: زهرا محمدی") },
                        isError = state.fullNameError != null,
                        supportingText = state.fullNameError?.let { { Text(it) } },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("patient_form_fullname_input")
                    )

                    // Sex selector
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "جنسیت",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val options = listOf(
                                BiologicalSex.FEMALE to "زن",
                                BiologicalSex.MALE to "مرد",
                                BiologicalSex.UNSPECIFIED to "نامشخص"
                            )
                            options.forEach { (sex, label) ->
                                val selected = state.sex == sex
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
                                        .height(48.dp)
                                        .clickable { viewModel.onSexChanged(sex) }
                                        .testTag("patient_form_sex_${sex.name.lowercase()}")
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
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

                    OutlinedTextField(
                        value = state.birthDateJalali,
                        onValueChange = viewModel::onBirthDateChanged,
                        label = { Text("تاریخ تولد شمسی (اختیاری)") },
                        placeholder = { Text("مثال: 1368/05/12") },
                        isError = state.birthDateError != null,
                        supportingText = state.birthDateError?.let { { Text(it) } },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("patient_form_birthdate_input")
                    )

                    OutlinedTextField(
                        value = state.phoneNumber,
                        onValueChange = viewModel::onPhoneChanged,
                        label = { Text("شماره تماس *") },
                        placeholder = { Text("09123456789") },
                        isError = state.phoneError != null,
                        supportingText = state.phoneError?.let { { Text(it) } },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("patient_form_phone_input")
                    )

                    OutlinedTextField(
                        value = state.nationalId,
                        onValueChange = viewModel::onNationalIdChanged,
                        label = { Text("کد ملی (اختیاری)") },
                        placeholder = { Text("۱۰ رقم با کنترل رقم صحت") },
                        isError = state.nationalIdError != null,
                        supportingText = state.nationalIdError?.let { { Text(it) } },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("patient_form_national_id_input")
                    )

                    OutlinedTextField(
                        value = state.address,
                        onValueChange = viewModel::onAddressChanged,
                        label = { Text("آدرس") },
                        placeholder = { Text("شهر، خیابان، پلاک...") },
                        minLines = 2,
                        maxLines = 3,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("patient_form_address_input")
                    )

                    OutlinedTextField(
                        value = state.fileCode,
                        onValueChange = viewModel::onFileCodeChanged,
                        label = { Text("شماره پرونده *") },
                        isError = state.fileCodeError != null,
                        supportingText = state.fileCodeError?.let { { Text(it) } },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("patient_form_filecode_input")
                    )
                }
            }

            // Optional clinical baseline info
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
                        title = "اطلاعات پایه بالینی (اختیاری)",
                        subtitle = "در بالای پرونده الکترونیکی برای هشدار سریع نمایش داده می‌شود"
                    )

                    OutlinedTextField(
                        value = state.bloodType,
                        onValueChange = viewModel::onBloodTypeChanged,
                        label = { Text("گروه خونی") },
                        placeholder = { Text("مثلاً: O+ یا A-") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = state.allergies,
                        onValueChange = viewModel::onAllergiesChanged,
                        label = { Text("حساسیت‌های دارویی / غذایی") },
                        placeholder = { Text("مثلاً: پنی‌سیلین") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = state.chronicConditions,
                        onValueChange = viewModel::onChronicConditionsChanged,
                        label = { Text("بیماری‌های زمینه‌ای") },
                        placeholder = { Text("مثلاً: دیابت، فشار خون") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = state.emergencyContact,
                        onValueChange = viewModel::onEmergencyContactChanged,
                        label = { Text("شماره تماس اضطراری") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = state.notes,
                        onValueChange = viewModel::onNotesChanged,
                        label = { Text("توضیحات تکمیلی") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onBack,
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                ) {
                    Text("انصراف")
                }
                Button(
                    onClick = { viewModel.savePatient(onSaved) },
                    enabled = !state.isSaving,
                    modifier = Modifier
                        .weight(1.5f)
                        .height(52.dp)
                        .testTag("patient_form_save_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Save,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (state.isEditMode) "ذخیره تغییرات" else "ثبت پرونده")
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}
