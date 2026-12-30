package com.example.ui.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Assignment
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.Biotech
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.MedicalInformation
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.ui.graphics.vector.ImageVector

enum class ModuleImplementationStatus(val labelFa: String) {
    ACTIVE("فعال"),
    SCAFFOLDED("فاز بعدی")
}

/**
 * Defines all 12 architectural screens/modules of Doctor Assistant.
 */
enum class AppRoute(
    val route: String,
    val titleFa: String,
    val shortTitleFa: String,
    val descriptionFa: String,
    val icon: ImageVector,
    val selectedIcon: ImageVector = icon,
    val status: ModuleImplementationStatus,
    val readyLayersFa: List<String> = emptyList(),
    val nextPhaseScopeFa: List<String> = emptyList()
) {
    ONBOARDING(
        route = "onboarding",
        titleFa = "راه‌اندازی اولیه",
        shortTitleFa = "شروع",
        descriptionFa = "تنظیم اولیه پروفایل پزشک، پوسته نمایش و موتور گفتار ترجیحی.",
        icon = Icons.Outlined.PlayCircleOutline,
        status = ModuleImplementationStatus.ACTIVE
    ),
    DASHBOARD(
        route = "dashboard",
        titleFa = "داشبورد پزشک",
        shortTitleFa = "داشبورد",
        descriptionFa = "نمای کلی مطب، تقویم شمسی، وضعیت شبکه و سلامت موتورهای صوتی.",
        icon = Icons.Outlined.Dashboard,
        selectedIcon = Icons.Rounded.Dashboard,
        status = ModuleImplementationStatus.ACTIVE
    ),
    PATIENTS(
        route = "patients",
        titleFa = "مدیریت بیماران",
        shortTitleFa = "بیماران",
        descriptionFa = "ثبت، جستجو و دسته‌بندی محلی پرونده پایه بیماران.",
        icon = Icons.Outlined.People,
        selectedIcon = Icons.Rounded.People,
        status = ModuleImplementationStatus.ACTIVE,
        readyLayersFa = listOf(
            "ثبت، ویرایش، مشاهده کامل و حذف با تایید",
            "جستجو (نام، شماره تماس، کد ملی، پرونده)، فیلتر و مرتب‌سازی",
            "جلوگیری از ثبت تکراری و اعتبارسنجی کد ملی ۱۰ رقمی"
        ),
        nextPhaseScopeFa = emptyList()
    ),
    MEDICAL_RECORDS(
        route = "medical_records",
        titleFa = "پرونده الکترونیکی بیمار",
        shortTitleFa = "پرونده",
        descriptionFa = "تاریخچه ویزیت‌ها، شرح‌حال، معاینه بالینی، تشخیص و طرح درمان.",
        icon = Icons.Outlined.MedicalInformation,
        status = ModuleImplementationStatus.ACTIVE,
        readyLayersFa = listOf(
            "ثبت، ویرایش و حذف سوابق ویزیت با تاریخ شمسی",
            "نمایش علائم حیاتی، شرح‌حال، معاینه بالینی، تشخیص و طرح درمان",
            "مرکز جستجوی پرونده‌های پزشکی تمام بیماران"
        ),
        nextPhaseScopeFa = emptyList()
    ),
    VOICE_RECORDING(
        route = "voice_recording",
        titleFa = "ثبت اطلاعات با صدا",
        shortTitleFa = "صوت",
        descriptionFa = "ضبط زنده با AudioRecord و تشخیص گفتار فارسی (Vosk آفلاین / Ditfa آنلاین).",
        icon = Icons.Outlined.Mic,
        selectedIcon = Icons.Rounded.Mic,
        status = ModuleImplementationStatus.ACTIVE,
        readyLayersFa = listOf(
            "ضبط زنده AudioRecord با مکث/ادامه/لغو و نمایشگر سطح صدا",
            "اتصال واقعی Vosk Android SDK 0.3.75 با دانلود یا نصب ZIP محلی",
            "اتصال واقعی API دیـتـفا (gateway.ditfa.com) با رضایت صریح و کلید Keystore",
            "ذخیره پیش‌نویس و ثبت کنترل‌شده در پرونده بیمار بدون تشخیص خودکار"
        ),
        nextPhaseScopeFa = emptyList()
    ),
    APPOINTMENTS(
        route = "appointments",
        titleFa = "مدیریت نوبت‌ها",
        shortTitleFa = "نوبت‌ها",
        descriptionFa = "برنامه‌ریزی نوبت‌های روزانه و هفتگی مطب بر پایه تقویم شمسی.",
        icon = Icons.Outlined.CalendarMonth,
        status = ModuleImplementationStatus.ACTIVE,
        readyLayersFa = listOf(
            "جدول Room: appointments (AppointmentEntity)",
            "موتور تبدیل تقویم شمسی JalaliDate (آفلاین)",
            "دسترسی واکنشی AppointmentDao و AppointmentRepository"
        ),
        nextPhaseScopeFa = listOf(
            "تقویم تعاملی شمسی و انتخاب بازه زمانی",
            "مدیریت وضعیت نوبت (ثبت‌شده، حاضر، انجام‌شده، لغو)",
            "اتصال سریع نوبت به پرونده بیمار"
        )
    ),
    PRESCRIPTIONS(
        route = "prescriptions",
        titleFa = "نسخه‌نویسی",
        shortTitleFa = "نسخه",
        descriptionFa = "ایجاد، نگهداری و چاپ محلی نسخه‌های دارویی بیمار.",
        icon = Icons.AutoMirrored.Outlined.Assignment,
        status = ModuleImplementationStatus.ACTIVE,
        readyLayersFa = listOf(
            "جدول Room: prescriptions (PrescriptionEntity)",
            "کلید خارجی به بیمار و ویزیت",
            "دسترسی از طریق ClinicalRepository"
        ),
        nextPhaseScopeFa = listOf(
            "ثبت قلم‌های دارویی با دوز و دستور مصرف",
            "الگوهای پرکاربرد پزشک (آفلاین)",
            "خروجی PDF محلی آماده چاپ"
        )
    ),
    DIAGNOSTICS(
        route = "diagnostics",
        titleFa = "آزمایش‌ها و تصاویر",
        shortTitleFa = "آزمایش",
        descriptionFa = "بایگانی محلی نتایج آزمایش، رادیولوژی و مدارک پزشکی بدون آپلود ابری.",
        icon = Icons.Outlined.Biotech,
        status = ModuleImplementationStatus.ACTIVE,
        readyLayersFa = listOf(
            "جدول Room: diagnostic_items (DiagnosticItemEntity)",
            "پشتیبانی از مسیر فایل محلی بدون مجوز دسترسی گسترده به حافظه",
            "دسترسی از طریق ClinicalRepository"
        ),
        nextPhaseScopeFa = listOf(
            "انتخاب تصویر با Android Photo Picker بدون نیاز به مجوز حافظه",
            "بایگانی رمزنگاری‌شده در فضای داخلی برنامه",
            "مقایسه زمانی نتایج آزمایش‌ها"
        )
    ),
    ACCOUNTING(
        route = "accounting",
        titleFa = "حسابداری مطب",
        shortTitleFa = "حسابداری",
        descriptionFa = "ثبت دریافتی‌های ویزیت، هزینه‌های مطب و تراز روزانه و ماهانه.",
        icon = Icons.Outlined.AccountBalanceWallet,
        status = ModuleImplementationStatus.ACTIVE,
        readyLayersFa = listOf(
            "جدول Room: accounting_entries (AccountingEntryEntity)",
            "کوئری‌های جمع درآمد و هزینه بر اساس تاریخ شمسی",
            "دسترسی از طریق AccountingRepository"
        ),
        nextPhaseScopeFa = listOf(
            "ثبت سریع درآمد ویزیت و هزینه‌ها به تومان",
            "فیلتر بر اساس ماه شمسی و روش پرداخت",
            "گزارش تراز مالی ساده و شفاف"
        )
    ),
    REPORTS(
        route = "reports",
        titleFa = "گزارش‌گیری",
        shortTitleFa = "گزارش‌ها",
        descriptionFa = "خلاصه آماری ویزیت‌ها، مراجعین و عملکرد مالی مطب به‌صورت محلی.",
        icon = Icons.Outlined.Analytics,
        status = ModuleImplementationStatus.ACTIVE,
        readyLayersFa = listOf(
            "گزارش ماهانه کامل بر پایه تاریخ شمسی (ویزیت، نسخه، نوبت، درآمد/هزینه)",
            "جمع درآمد و هزینه به تفکیک دسته و روش پرداخت",
            "چاپ مستقیم گزارش با PrintDocumentAdapter بدون WebView"
        ),
        nextPhaseScopeFa = emptyList()
    ),
    SETTINGS(
        route = "settings",
        titleFa = "تنظیمات و موتورهای صوتی",
        shortTitleFa = "تنظیمات",
        descriptionFa = "مدیریت پروفایل مطب، پوسته روشن/تاریک، موتور Vosk/Ditfa، رضایت صوتی و امنیت.",
        icon = Icons.Outlined.Settings,
        selectedIcon = Icons.Rounded.Settings,
        status = ModuleImplementationStatus.ACTIVE
    ),
    BACKUP(
        route = "backup",
        titleFa = "پشتیبان‌گیری و بازیابی",
        shortTitleFa = "پشتیبان",
        descriptionFa = "تهیه نسخه پشتیبان رمزنگاری‌شده محلی بدون ارسال به فضای ابری.",
        icon = Icons.Outlined.Backup,
        status = ModuleImplementationStatus.SCAFFOLDED,
        readyLayersFa = listOf(
            "غیرفعال‌سازی کامل Auto Backup ابری در AndroidManifest",
            "قوانین منع خروج داده در backup_rules.xml و data_extraction_rules.xml",
            "زیرساخت رمزنگاری AES-256-GCM با Android Keystore"
        ),
        nextPhaseScopeFa = listOf(
            "خروجی فایل پشتیبان رمزنگاری‌شده با گذرواژه پزشک (SAF)",
            "بازیابی امن با اعتبارسنجی یکپارچگی فایل"
        )
    );

    companion object {
        val primaryNavDestinations = listOf(DASHBOARD, PATIENTS, VOICE_RECORDING, SETTINGS)

        val moduleGridItems = listOf(
            PATIENTS,
            MEDICAL_RECORDS,
            VOICE_RECORDING,
            APPOINTMENTS,
            PRESCRIPTIONS,
            DIAGNOSTICS,
            ACCOUNTING,
            REPORTS,
            BACKUP,
            SETTINGS
        )

        fun fromRoute(route: String?): AppRoute? = entries.firstOrNull { it.route == route }
    }
}