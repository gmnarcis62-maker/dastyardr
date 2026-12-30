package com.example.ui.dashboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Assignment
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SignalCellularAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.calendar.JalaliDate
import com.example.core.network.ConnectivityState
import com.example.speech.SpeechAvailability
import com.example.ui.components.GlassIconButton
import com.example.ui.components.GlassSurface
import com.example.ui.components.MetricCard
import com.example.ui.components.PrivacyShieldStrip
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusPill
import com.example.ui.navigation.AppRoute
import com.example.ui.navigation.ModuleImplementationStatus

@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel,
    onNavigate: (AppRoute) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        viewModel.refreshDiagnostics()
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
                .widthIn(max = 960.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header Card with Jalali date, greeting & live network pill
            item {
                DashboardHeaderCard(
                    state = state,
                    onOpenSettings = { onNavigate(AppRoute.SETTINGS) }
                )
            }

            // Real Room Statistics (genuinely 0 until data is added — no fake data!)
            item {
                SectionHeader(
                    title = "آمار واقعی پایگاه داده محلی",
                    subtitle = "مستقیم از Room Database روی دستگاه شما"
                )
                Spacer(modifier = Modifier.height(10.dp))
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val columns = if (maxWidth >= 600.dp) 4 else 2
                    if (columns == 4) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            MetricCard(
                                label = "پرونده بیماران",
                                valueText = JalaliDate.toPersianDigits(state.patientCount.toString()),
                                icon = Icons.Outlined.People,
                                modifier = Modifier.weight(1f),
                                accentColor = MaterialTheme.colorScheme.primary
                            )
                            MetricCard(
                                label = "نوبت‌های امروز",
                                valueText = JalaliDate.toPersianDigits(state.todayAppointmentCount.toString()),
                                icon = Icons.Outlined.CalendarMonth,
                                modifier = Modifier.weight(1f),
                                accentColor = MaterialTheme.colorScheme.secondary
                            )
                            MetricCard(
                                label = "نسخه‌های ثبت‌شده",
                                valueText = JalaliDate.toPersianDigits(state.prescriptionCount.toString()),
                                icon = Icons.AutoMirrored.Outlined.Assignment,
                                modifier = Modifier.weight(1f),
                                accentColor = MaterialTheme.colorScheme.primary
                            )
                            MetricCard(
                                label = "جلسات صوتی",
                                valueText = JalaliDate.toPersianDigits(state.voiceSessionCount.toString()),
                                icon = Icons.Outlined.Mic,
                                modifier = Modifier.weight(1f),
                                accentColor = MaterialTheme.colorScheme.tertiary
                            )
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                MetricCard(
                                    label = "پرونده بیماران",
                                    valueText = JalaliDate.toPersianDigits(state.patientCount.toString()),
                                    icon = Icons.Outlined.People,
                                    modifier = Modifier.weight(1f),
                                    accentColor = MaterialTheme.colorScheme.primary
                                )
                                MetricCard(
                                    label = "نوبت‌های امروز",
                                    valueText = JalaliDate.toPersianDigits(state.todayAppointmentCount.toString()),
                                    icon = Icons.Outlined.CalendarMonth,
                                    modifier = Modifier.weight(1f),
                                    accentColor = MaterialTheme.colorScheme.secondary
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                MetricCard(
                                    label = "نسخه‌های ثبت‌شده",
                                    valueText = JalaliDate.toPersianDigits(state.prescriptionCount.toString()),
                                    icon = Icons.AutoMirrored.Outlined.Assignment,
                                    modifier = Modifier.weight(1f),
                                    accentColor = MaterialTheme.colorScheme.primary
                                )
                                MetricCard(
                                    label = "جلسات صوتی",
                                    valueText = JalaliDate.toPersianDigits(state.voiceSessionCount.toString()),
                                    icon = Icons.Outlined.Mic,
                                    modifier = Modifier.weight(1f),
                                    accentColor = MaterialTheme.colorScheme.tertiary
                                )
                            }
                        }
                    }
                }
            }

            // Dual Speech Engine Status Card
            item {
                SpeechEngineStatusCard(
                    state = state,
                    onRefresh = viewModel::refreshDiagnostics,
                    onConfigure = { onNavigate(AppRoute.SETTINGS) }
                )
            }

            // Security & Privacy Shield
            item {
                PrivacyShieldStrip(
                    title = if (state.isKeystoreAvailable) {
                        "Android Keystore فعال و آماده حفاظت"
                    } else {
                        "ذخیره‌سازی کاملاً محلی و ایزوله"
                    },
                    subtitle = "پشتیبان‌گیری ابری اندروید غیرفعال است. هیچ Firebase، تبلیغ یا کلید ثابتی در برنامه وجود ندارد."
                )
            }

            // All planned modules grid
            item {
                SectionHeader(
                    title = "ماژول‌های معماری برنامه",
                    subtitle = "برچسب «فعال» و «فاز بعدی» نشانگر وضعیت واقعی پیاده‌سازی است"
                )
                Spacer(modifier = Modifier.height(10.dp))
                ModuleGrid(
                    modules = AppRoute.moduleGridItems,
                    onModuleClick = onNavigate
                )
            }

            item {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun DashboardHeaderCard(
    state: DashboardUiState,
    onOpenSettings: () -> Unit
) {
    val greetingName = state.doctorName.ifBlank { "پزشک گرامی" }
    val clinicLine = state.clinicName.ifBlank { "محیط محلی مطب آماده توسعه" }

    val (networkText, networkIcon, networkContainer, networkContent) = when (state.networkStatus.state) {
        ConnectivityState.OFFLINE -> Quad(
            "حالت آفلاین",
            Icons.Outlined.CloudOff,
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
        ConnectivityState.ONLINE_METERED -> Quad(
            "اینترنت همراه",
            Icons.Outlined.SignalCellularAlt,
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
        ConnectivityState.ONLINE_UNMETERED -> Quad(
            "آنلاین (وای‌فای)",
            Icons.Outlined.CloudDone,
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
    }

    GlassSurface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dashboard_header_card"),
        shape = MaterialTheme.shapes.large,
        strong = true
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.40f),
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.20f)
                        )
                    )
                )
                .padding(18.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.todayJalaliFormatted,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.testTag("dashboard_jalali_date")
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "سلام، $greetingName",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = clinicLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    GlassIconButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.testTag("dashboard_settings_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = "تنظیمات و موتورهای صوتی",
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusPill(
                        text = networkText,
                        containerColor = networkContainer,
                        contentColor = networkContent,
                        leadingIcon = networkIcon
                    )
                    StatusPill(
                        text = "بدون ابر",
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        leadingIcon = Icons.Outlined.Security
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeechEngineStatusCard(
    state: DashboardUiState,
    onRefresh: () -> Unit,
    onConfigure: () -> Unit
) {
    val active = state.activeEngineDiagnostic
    val selectedEngine = state.preferences.selectedSpeechEngine

    val badgeColors = when (active?.availability) {
        SpeechAvailability.READY ->
            MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        SpeechAvailability.MODEL_NOT_INSTALLED,
        SpeechAvailability.CONSENT_REQUIRED,
        SpeechAvailability.TOKEN_MISSING,
        SpeechAvailability.QUOTA_EXCEEDED ->
            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        else ->
            MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
    }

    val badgeText = when (active?.availability) {
        SpeechAvailability.READY -> "آماده"
        SpeechAvailability.MODEL_NOT_INSTALLED -> "نیازمند مدل"
        SpeechAvailability.CONSENT_REQUIRED -> "نیازمند رضایت"
        SpeechAvailability.TOKEN_MISSING -> "نیازمند توکن"
        SpeechAvailability.NO_INTERNET -> "آفلاین"
        SpeechAvailability.QUOTA_EXCEEDED -> "اتمام سهمیه"
        SpeechAvailability.ENGINE_LIBRARY_MISSING -> "آماده اتصال SDK"
        else -> "در حال بررسی"
    }

    GlassSurface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dashboard_speech_status_card"),
        shape = MaterialTheme.shapes.medium,
        strong = false
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Mic,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Column {
                        Text(
                            text = selectedEngine.titleFa,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = selectedEngine.modelId,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                StatusPill(
                    text = badgeText,
                    containerColor = badgeColors.first,
                    contentColor = badgeColors.second
                )
            }

            Text(
                text = active?.detailMessageFa ?: "در حال بررسی وضعیت موتور گفتار...",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onConfigure,
                    modifier = Modifier.testTag("dashboard_manage_speech_button")
                ) {
                    Text("مدیریت موتورهای صوتی")
                }
                GlassIconButton(
                    onClick = onRefresh,
                    modifier = Modifier.testTag("dashboard_refresh_speech_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = "به‌روزرسانی وضعیت موتور گفتار",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun ModuleGrid(
    modules: List<AppRoute>,
    onModuleClick: (AppRoute) -> Unit
) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val columnCount = when {
            maxWidth >= 760.dp -> 3
            else -> 2
        }
        val rows = modules.chunked(columnCount)
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            rows.forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    rowItems.forEach { route ->
                        ModuleTile(
                            route = route,
                            onClick = { onModuleClick(route) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    repeat(columnCount - rowItems.size) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun ModuleTile(
    route: AppRoute,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isActive = route.status == ModuleImplementationStatus.ACTIVE

    GlassSurface(
        modifier = modifier
            .clickable(onClick = onClick)
            .testTag("module_tile_${route.route}"),
        shape = MaterialTheme.shapes.medium,
        strong = isActive
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isActive) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = route.icon,
                        contentDescription = null,
                        tint = if (isActive) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(20.dp)
                    )
                }
                StatusPill(
                    text = route.status.labelFa,
                    containerColor = if (isActive) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    contentColor = if (isActive) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = route.shortTitleFa,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = route.descriptionFa,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private data class Quad<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D
)