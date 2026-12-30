package com.example.ui.modules

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.widget.Toast
import java.io.File
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.calendar.JalaliDate
import com.example.core.di.AppContainer
import com.example.core.validation.PatientValidators
import com.example.data.local.entity.*
import com.example.ui.components.GlassIconButton
import com.example.ui.navigation.AppRoute
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.util.Locale

val CLINIC_MODULES = setOf(
    AppRoute.APPOINTMENTS,
    AppRoute.PRESCRIPTIONS,
    AppRoute.DIAGNOSTICS,
    AppRoute.ACCOUNTING,
    AppRoute.REPORTS
)

private class Field(val label: String, val initial: String = "", val lines: Int = 1)

private class Item(
    val id: Long,
    val title: String,
    val detail: String,
    val delete: suspend () -> Unit,
    val actions: List<Pair<String, suspend () -> Unit>> = emptyList()
)

private fun fa(text: String) = JalaliDate.toPersianDigits(text)
private fun money(value: Long) = fa("%,d".format(Locale.US, value)) + " تومان"
private fun today() = JalaliDate.today().toCompactIso().replace('-', '/')

private fun parseDate(raw: String): String? =
    if (raw.isBlank() || !PatientValidators.isValidJalaliBirthDate(raw)) null
    else PatientValidators.normalizeJalaliDate(raw)

private const val BAD_DATE = "تاریخ شمسی معتبر وارد کنید (مثال: 1405/10/08)."
private const val NEED_PATIENT = "بیمار را انتخاب کنید."

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClinicModuleScreen(route: AppRoute, container: AppContainer, onBack: () -> Unit) {
    val patients by remember { container.patientRepository.allPatients }
        .collectAsStateWithLifecycle(emptyList())
    val names = patients.associate { it.id to it.fullName }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    when (route) {
        AppRoute.APPOINTMENTS -> {
            val repo = container.appointmentRepository
            var day by rememberSaveable { mutableStateOf(today()) }
            val date = parseDate(day)
            val list by remember(date) { repo.observeByDate(date.orEmpty()) }
                .collectAsStateWithLifecycle(emptyList())
            val statusFa = mapOf(
                AppointmentStatus.SCHEDULED to "رزرو شده",
                AppointmentStatus.CHECKED_IN to "حاضر",
                AppointmentStatus.COMPLETED to "انجام شد",
                AppointmentStatus.CANCELLED to "لغو شده",
                AppointmentStatus.NO_SHOW to "غیبت"
            )
            ModuleList(
                title = route.titleFa,
                onBack = onBack,
                patients = patients,
                header = {
                    OutlinedTextField(
                        value = day,
                        onValueChange = { day = it },
                        label = { Text("نوبت‌های تاریخ") },
                        isError = date == null,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                items = list.map { a ->
                    Item(
                        id = a.id,
                        title = fa(a.timeSlot) + " — " + a.patientNameSnapshot,
                        detail = listOf(statusFa.getValue(a.status), a.reason)
                            .filter { it.isNotBlank() }.joinToString(" | "),
                        delete = { repo.deleteAppointment(a) },
                        actions = statusFa.filterKeys { it != a.status }.map { (status, label) ->
                            label to suspend { repo.updateAppointment(a.copy(status = status)) }
                        }
                    )
                },
                fields = listOf(
                    Field("تاریخ", day),
                    Field("ساعت (مثال 17:30)"),
                    Field("نام بیمار (اگر پرونده ندارد)"),
                    Field("علت مراجعه")
                )
            ) { v, patient, _ ->
                val d = parseDate(v[0])
                val time = Regex("^([01]?\\d|2[0-3]):([0-5]\\d)$")
                    .matchEntire(PatientValidators.normalizeDigits(v[1]).trim())
                    ?.destructured?.let { (h, m) -> h.padStart(2, '0') + ":" + m }
                val name = patient?.fullName ?: v[2].trim()
                when {
                    d == null -> BAD_DATE
                    time == null -> "ساعت معتبر نیست."
                    name.isEmpty() -> "بیمار را انتخاب یا نام او را وارد کنید."
                    repo.observeByDate(d).first().any {
                        it.timeSlot == time && it.status != AppointmentStatus.CANCELLED
                    } -> "در این ساعت نوبت دیگری ثبت شده است."
                    else -> {
                        repo.addAppointment(
                            AppointmentEntity(
                                patientId = patient?.id, patientNameSnapshot = name,
                                dateJalali = d, timeSlot = time, reason = v[3].trim()
                            )
                        )
                        day = d.replace('-', '/')
                        null
                    }
                }
            }
        }

        AppRoute.PRESCRIPTIONS -> {
            val repo = container.clinicalRepository
            val list by remember { repo.allPrescriptions }.collectAsStateWithLifecycle(emptyList())
            ModuleList(
                title = route.titleFa,
                onBack = onBack,
                patients = patients,
                items = list.map { p ->
                    val meds = runCatching {
                        val json = JSONArray(p.medicationsJson)
                        List(json.length()) { json.getString(it) }.joinToString("\n")
                    }.getOrDefault(p.medicationsJson)
                    Item(
                        id = p.id,
                        title = names[p.patientId].orEmpty() + " — " + fa(p.dateJalali),
                        detail = listOf(meds, p.instructions).filter { it.isNotBlank() }.joinToString("\n"),
                        delete = { repo.deletePrescription(p) },
                        actions = listOf("چاپ" to suspend {
                            val doctor = container.preferencesRepository.preferences.first()
                            val patient = patients.firstOrNull { it.id == p.patientId }
                            printText(
                                context, "نسخه",
                                listOf(
                                    doctor.clinicName to listOf(
                                        doctor.doctorName,
                                        doctor.medicalCouncilCode.takeIf { it.isNotBlank() }
                                            ?.let { "نظام پزشکی: " + fa(it) }.orEmpty()
                                    ).filter { it.isNotBlank() }.joinToString("\n"),
                                    "بیمار" to (patient?.fullName.orEmpty() + "\nپرونده: " +
                                        patient?.fileCode.orEmpty() + "\nتاریخ: " + fa(p.dateJalali)),
                                    "داروها" to meds,
                                    "دستور مصرف" to p.instructions,
                                    "امضا و مهر پزشک" to "\n\n"
                                )
                            )
                        })
                    )
                },
                fields = listOf(
                    Field("تاریخ", today()),
                    Field("داروها (هر دارو در یک خط)", lines = 4),
                    Field("دستور مصرف و توضیحات", lines = 3)
                )
            ) { v, patient, _ ->
                val d = parseDate(v[0])
                val meds = v[1].lines().map { it.trim() }.filter { it.isNotEmpty() }
                when {
                    patient == null -> NEED_PATIENT
                    d == null -> BAD_DATE
                    meds.isEmpty() -> "حداقل یک دارو وارد کنید."
                    else -> {
                        repo.addPrescription(
                            PrescriptionEntity(
                                patientId = patient.id, dateJalali = d,
                                medicationsJson = JSONArray(meds).toString(),
                                instructions = v[2].trim()
                            )
                        )
                        null
                    }
                }
            }
        }

        AppRoute.DIAGNOSTICS -> {
            val repo = container.clinicalRepository
            val list by remember { repo.allDiagnostics }.collectAsStateWithLifecycle(emptyList())
            val types = listOf("آزمایش", "تصویربرداری", "پاتولوژی", "نوار قلب", "سایر")
            var targetId by rememberSaveable { mutableStateOf<Long?>(null) }
            var viewing by remember { mutableStateOf<String?>(null) }
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                val target = list.firstOrNull { it.id == targetId }
                if (uri != null && target != null) scope.launch {
                    try {
                        val path = importAttachment(context, container.encryptedAudioStore, uri)
                        repo.addDiagnostic(target.copy(localFilePath = path)) // same id: replaces the row
                        target.localFilePath?.let { File(it).delete() }
                    } catch (e: Exception) {
                        Toast.makeText(context, e.message ?: "پیوست انجام نشد.", Toast.LENGTH_LONG).show()
                    }
                }
            }
            viewing?.let {
                AttachmentViewer(it, container.encryptedAudioStore, context.cacheDir) { viewing = null }
            }
            ModuleList(
                title = route.titleFa,
                onBack = onBack,
                patients = patients,
                choices = types,
                items = list.map { item ->
                    Item(
                        id = item.id,
                        title = names[item.patientId].orEmpty() + " — " + item.title,
                        detail = types[item.type.ordinal] + " | " + fa(item.dateJalali) +
                            "\n" + item.summaryText,
                        delete = {
                            repo.deleteDiagnostic(item)
                            item.localFilePath?.let { File(it).delete() }
                        },
                        actions = listOfNotNull(
                            "پیوست عکس/PDF" to suspend {
                                targetId = item.id
                                picker.launch(arrayOf("image/*", "application/pdf"))
                            },
                            item.localFilePath?.let { path -> "مشاهده پیوست" to suspend { viewing = path } }
                        )
                    )
                },
                fields = listOf(Field("تاریخ", today()), Field("عنوان"), Field("نتیجه / خلاصه", lines = 4))
            ) { v, patient, choice ->
                val d = parseDate(v[0])
                when {
                    patient == null -> NEED_PATIENT
                    d == null -> BAD_DATE
                    v[1].isBlank() -> "عنوان را وارد کنید."
                    else -> {
                        repo.addDiagnostic(
                            DiagnosticItemEntity(
                                patientId = patient.id, type = DiagnosticType.entries[choice],
                                title = v[1].trim(), summaryText = v[2].trim(), dateJalali = d
                            )
                        )
                        null
                    }
                }
            }
        }

        AppRoute.ACCOUNTING -> {
            val repo = container.accountingRepository
            val list by remember { repo.allEntries }.collectAsStateWithLifecycle(emptyList())
            val todayIso = JalaliDate.today().toCompactIso()
            val todays = list.filter { it.dateJalali == todayIso }
            val income = todays.filter { it.type == AccountingType.INCOME }.sumOf { it.amountToman }
            val expense = todays.filter { it.type == AccountingType.EXPENSE }.sumOf { it.amountToman }
            val records by remember { container.clinicalRepository.allRecords }
                .collectAsStateWithLifecycle(emptyList())
            var reportOpen by rememberSaveable { mutableStateOf(false) }
            var month by rememberSaveable { mutableStateOf(today().take(7)) }
            if (reportOpen) {
                val prefix = parseDate("$month/01")?.take(7)
                val rows = list.filter { prefix != null && it.dateJalali.startsWith(prefix) }
                val inSum = rows.filter { it.type == AccountingType.INCOME }.sumOf { it.amountToman }
                val outSum = rows.filter { it.type == AccountingType.EXPENSE }.sumOf { it.amountToman }
                val byCategory = rows.groupBy { it.type to it.category }.entries
                    .joinToString("\n") { (key, group) ->
                        (if (key.first == AccountingType.INCOME) "درآمد " else "هزینه ") +
                            key.second + ": " + money(group.sumOf { it.amountToman })
                    }
                val visits = records.count { prefix != null && it.visitDateJalali.startsWith(prefix) }
                val summary = if (prefix == null) "ماه را به شکل 1405/10 وارد کنید." else
                    "درآمد: ${money(inSum)}\nهزینه: ${money(outSum)}\n" +
                        "مانده: ${if (inSum < outSum) "منفی " else ""}${money(kotlin.math.abs(inSum - outSum))}\n" +
                        "تعداد ویزیت: ${fa(visits.toString())}"
                AlertDialog(
                    onDismissRequest = { reportOpen = false },
                    title = { Text("گزارش ماهانه") },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            OutlinedTextField(month, { month = it }, label = { Text("سال/ماه") }, singleLine = true)
                            Text(summary + "\n\n" + byCategory)
                        }
                    },
                    confirmButton = {
                        TextButton(enabled = prefix != null, onClick = {
                            printText(
                                context, "گزارش ماهانه",
                                listOf("گزارش ماه ${fa(month)}" to summary, "به تفکیک دسته" to byCategory)
                            )
                        }) { Text("چاپ") }
                    },
                    dismissButton = { TextButton(onClick = { reportOpen = false }) { Text("بستن") } }
                )
            }
            ModuleList(
                title = route.titleFa,
                onBack = onBack,
                patients = patients,
                choices = listOf("درآمد", "هزینه"),
                header = {
                    Column {
                        Text("امروز — درآمد: ${money(income)} | هزینه: ${money(expense)}")
                        OutlinedButton(onClick = { reportOpen = true }) { Text("گزارش ماهانه") }
                    }
                },
                items = list.map { e ->
                    Item(
                        id = e.id,
                        title = (if (e.type == AccountingType.INCOME) "درآمد: " else "هزینه: ") +
                            money(e.amountToman),
                        detail = listOf(fa(e.dateJalali), e.category, names[e.patientId], e.description)
                            .filter { !it.isNullOrBlank() }.joinToString(" | "),
                        delete = { repo.deleteEntry(e) }
                    )
                },
                fields = listOf(
                    Field("تاریخ", today()), Field("مبلغ (تومان)"),
                    Field("دسته (مثلاً ویزیت، اجاره)"), Field("توضیحات", lines = 2)
                )
            ) { v, patient, choice ->
                val d = parseDate(v[0])
                val amount = PatientValidators.normalizeDigits(v[1])
                    .filterNot { it in ",،٬ " }.toLongOrNull()
                when {
                    d == null -> BAD_DATE
                    amount == null || amount <= 0 -> "مبلغ معتبر وارد کنید."
                    v[2].isBlank() -> "دسته را وارد کنید."
                    else -> {
                        repo.addEntry(
                            AccountingEntryEntity(
                                patientId = patient?.id, type = AccountingType.entries[choice],
                                category = v[2].trim(), amountToman = amount,
                                description = v[3].trim(), dateJalali = d
                            )
                        )
                        null
                    }
                }
            }
        }

        AppRoute.REPORTS -> {
            val accounting by remember { container.accountingRepository.allEntries }
                .collectAsStateWithLifecycle(emptyList())
            val records by remember { container.clinicalRepository.allRecords }
                .collectAsStateWithLifecycle(emptyList())
            val prescriptions by remember { container.clinicalRepository.allPrescriptions }
                .collectAsStateWithLifecycle(emptyList())
            val diagnostics by remember { container.clinicalRepository.allDiagnostics }
                .collectAsStateWithLifecycle(emptyList())

            var month by rememberSaveable { mutableStateOf(today().take(7)) }
            val prefix = parseDate("$month/01")?.take(7)

            val monthAccounting = accounting.filter { prefix != null && it.dateJalali.startsWith(prefix) }
            val income = monthAccounting.filter { it.type == AccountingType.INCOME }.sumOf { it.amountToman }
            val expense = monthAccounting.filter { it.type == AccountingType.EXPENSE }.sumOf { it.amountToman }
            val balance = income - expense

            val monthVisits = records.count { prefix != null && it.visitDateJalali.startsWith(prefix) }
            val monthPrescriptions = prescriptions.count { prefix != null && it.dateJalali.startsWith(prefix) }
            val monthDiagnostics = diagnostics.count { prefix != null && it.dateJalali.startsWith(prefix) }
            val monthNewPatients = patients.count { p ->
                prefix != null && JalaliDate.fromTimestamp(p.createdAt).toCompactIso().startsWith(prefix)
            }

            val byCategory = monthAccounting
                .groupBy { it.type to it.category }
                .entries
                .sortedBy { it.key.first.name + it.key.second }
                .joinToString("\n") { (key, group) ->
                    (if (key.first == AccountingType.INCOME) "درآمد " else "هزینه ") +
                        key.second + ": " + money(group.sumOf { it.amountToman })
                }
            val byPayment = monthAccounting
                .filter { it.paymentMethod.isNotBlank() }
                .groupBy { it.paymentMethod }
                .entries
                .joinToString("\n") { (method, group) ->
                    method + ": " + money(group.sumOf { it.amountToman })
                }

            val summary = if (prefix == null) {
                "ماه را به شکل 1405/10 وارد کنید."
            } else {
                buildString {
                    appendLine("بازه: $month")
                    appendLine("تعداد ویزیت: ${fa(monthVisits.toString())}")
                    appendLine("تعداد نسخه: ${fa(monthPrescriptions.toString())}")
                    appendLine("تعداد آزمایش/تصویر: ${fa(monthDiagnostics.toString())}")
                    appendLine("بیماران جدید: ${fa(monthNewPatients.toString())}")
                    appendLine("درآمد کل: ${money(income)}")
                    appendLine("هزینه کل: ${money(expense)}")
                    append("مانده: ")
                    append(if (balance < 0) "منفی " else "")
                    append(money(kotlin.math.abs(balance)))
                }
            }

            Scaffold(
                topBar = {
                    TopAppBar(
                        title = { Text(route.titleFa) },
                        navigationIcon = {
                            GlassIconButton(onClick = onBack) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "بازگشت")
                            }
                        }
                    )
                }
            ) { padding ->
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item {
                        OutlinedTextField(
                            value = month,
                            onValueChange = { month = it },
                            label = { Text("سال/ماه (مثال: 1405/10)") },
                            isError = prefix == null,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("خلاصه ماه", style = MaterialTheme.typography.titleMedium)
                                Text(summary)
                            }
                        }
                    }
                    if (byCategory.isNotBlank()) item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("به تفکیک دسته", style = MaterialTheme.typography.titleMedium)
                                Text(byCategory)
                            }
                        }
                    }
                    if (byPayment.isNotBlank()) item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("به تفکیک روش پرداخت", style = MaterialTheme.typography.titleMedium)
                                Text(byPayment)
                            }
                        }
                    }
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                enabled = prefix != null,
                                onClick = {
                                    printText(
                                        context, "گزارش ماهانه $month",
                                        listOf(
                                            "گزارش ماه $month" to summary,
                                            "به تفکیک دسته" to byCategory,
                                            "به تفکیک روش پرداخت" to byPayment
                                        )
                                    )
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("چاپ گزارش") }
                        }
                    }
                }
            }
        }

        else -> Unit
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModuleList(
    title: String,
    onBack: () -> Unit,
    patients: List<PatientEntity>,
    items: List<Item>,
    fields: List<Field>,
    choices: List<String> = emptyList(),
    header: @Composable () -> Unit = {},
    save: suspend (List<String>, PatientEntity?, Int) -> String?
) {
    val scope = rememberCoroutineScope()
    var adding by rememberSaveable { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Item?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    GlassIconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "بازگشت")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { adding = true }) {
                Icon(Icons.Default.Add, contentDescription = "ثبت جدید")
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 88.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item { header() }
            if (items.isEmpty()) item { Text("هنوز موردی ثبت نشده است.") }
            items(items, key = { it.id }) { row ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(row.title, style = MaterialTheme.typography.titleMedium)
                        Text(row.detail)
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            row.actions.forEach { (label, action) ->
                                TextButton(onClick = { scope.launch { action() } }) { Text(label) }
                            }
                            TextButton(onClick = { deleting = row }) {
                                Text("حذف", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }
    }

    deleting?.let { row ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("حذف شود؟") },
            text = { Text(row.title) },
            confirmButton = {
                TextButton(onClick = { deleting = null; scope.launch { row.delete() } }) { Text("حذف") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("انصراف") } }
        )
    }

    if (adding) {
        val values = fields.mapIndexed { i, f -> rememberSaveable(key = "f$i") { mutableStateOf(f.initial) } }
        var patientId by rememberSaveable { mutableStateOf<Long?>(null) }
        var choice by rememberSaveable { mutableIntStateOf(0) }
        var picking by remember { mutableStateOf(false) }
        var query by remember { mutableStateOf("") }
        var error by remember { mutableStateOf<String?>(null) }
        var saving by remember { mutableStateOf(false) }
        val patient = patients.firstOrNull { it.id == patientId }

        AlertDialog(
            onDismissRequest = { if (!saving) adding = false },
            title = { Text("ثبت جدید") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = { picking = !picking }, modifier = Modifier.fillMaxWidth()) {
                        Text(patient?.fullName ?: "انتخاب بیمار")
                    }
                    if (picking) {
                        OutlinedTextField(query, { query = it }, label = { Text("جستجوی نام بیمار") })
                        val q = PatientValidators.normalizePersianText(query)
                        patients.filter { PatientValidators.normalizePersianText(it.fullName).contains(q) }
                            .take(6)
                            .forEach { p ->
                                Text(
                                    p.fullName + " (" + p.fileCode + ")",
                                    Modifier.fillMaxWidth()
                                        .clickable { patientId = p.id; picking = false }
                                        .padding(8.dp)
                                )
                            }
                        TextButton(onClick = { patientId = null; picking = false }) { Text("بدون پرونده") }
                    }
                    if (choices.isNotEmpty()) {
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            choices.forEachIndexed { i, label ->
                                FilterChip(selected = choice == i, onClick = { choice = i }, label = { Text(label) })
                            }
                        }
                    }
                    fields.forEachIndexed { i, f ->
                        OutlinedTextField(
                            value = values[i].value,
                            onValueChange = { values[i].value = it; error = null },
                            label = { Text(f.label) },
                            singleLine = f.lines == 1,
                            minLines = f.lines,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                Button(
                    enabled = !saving,
                    onClick = {
                        saving = true
                        scope.launch {
                            try {
                                error = save(values.map { it.value }, patient, choice)
                                if (error == null) adding = false
                            } catch (e: Exception) {
                                error = "ذخیره انجام نشد."
                            } finally {
                                saving = false
                            }
                        }
                    }
                ) { Text("ذخیره") }
            },
            dismissButton = { TextButton(onClick = { adding = false }) { Text("انصراف") } }
        )
    }
}