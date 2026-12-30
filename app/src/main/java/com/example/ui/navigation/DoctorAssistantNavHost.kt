package com.example.ui.navigation

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.core.di.AppContainer
import com.example.ui.dashboard.DashboardScreen
import com.example.ui.dashboard.DashboardViewModel
import com.example.ui.modules.ModuleScaffoldScreen
import com.example.ui.onboarding.OnboardingScreen
import com.example.ui.onboarding.OnboardingViewModel
import com.example.ui.patients.PatientDetailScreen
import com.example.ui.patients.PatientDetailViewModel
import com.example.ui.patients.PatientFormScreen
import com.example.ui.patients.PatientFormViewModel
import com.example.ui.patients.PatientsListScreen
import com.example.ui.patients.PatientsViewModel
import com.example.ui.records.MedicalRecordsHubScreen
import com.example.ui.records.MedicalRecordsHubViewModel
import com.example.ui.settings.SettingsScreen
import com.example.ui.settings.SettingsViewModel
import com.example.ui.voice.VoiceDictationScreen
import com.example.ui.voice.VoiceDictationViewModel

private const val ROUTE_PATIENT_FORM_NEW = "patient_form/new"
private const val ROUTE_PATIENT_FORM_EDIT = "patient_form/{patientId}"
private const val ROUTE_PATIENT_DETAIL = "patient_detail/{patientId}"

@Composable
fun DoctorAssistantAppShell(
    appContainer: AppContainer,
    isOnboardingCompleted: Boolean
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val rawRoute = backStackEntry?.destination?.route
    val currentRoute = AppRoute.fromRoute(rawRoute)
    val highlightedNavRoute = when {
        rawRoute == ROUTE_PATIENT_FORM_NEW ||
            rawRoute == ROUTE_PATIENT_FORM_EDIT ||
            rawRoute == ROUTE_PATIENT_DETAIL -> AppRoute.PATIENTS
        else -> currentRoute
    }

    val startDestination = if (isOnboardingCompleted) {
        AppRoute.DASHBOARD.route
    } else {
        AppRoute.ONBOARDING.route
    }

    val showChrome = rawRoute != null && rawRoute != AppRoute.ONBOARDING.route

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        if (useRail && showChrome) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
            ) {
                NavigationRail(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    AppRoute.primaryNavDestinations.forEach { destination ->
                        val selected = highlightedNavRoute == destination
                        NavigationRailItem(
                            selected = selected,
                            onClick = { navigatePrimary(navController, destination) },
                            icon = {
                                Icon(
                                    imageVector = if (selected) destination.selectedIcon else destination.icon,
                                    contentDescription = destination.shortTitleFa
                                )
                            },
                            label = { Text(destination.shortTitleFa) },
                            modifier = Modifier.testTag("rail_nav_${destination.route}")
                        )
                    }
                }
                Box(modifier = Modifier.weight(1f)) {
                    DoctorAssistantNavHost(
                        navController = navController,
                        appContainer = appContainer,
                        startDestination = startDestination
                    )
                }
            }
        } else {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                contentWindowInsets = WindowInsets.safeDrawing,
                containerColor = MaterialTheme.colorScheme.background,
                bottomBar = {
                    if (showChrome) {
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            windowInsets = WindowInsets.navigationBars,
                            tonalElevation = 2.dp
                        ) {
                            AppRoute.primaryNavDestinations.forEach { destination ->
                                val selected = highlightedNavRoute == destination
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { navigatePrimary(navController, destination) },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) destination.selectedIcon else destination.icon,
                                            contentDescription = destination.shortTitleFa
                                        )
                                    },
                                    label = { Text(destination.shortTitleFa) },
                                    modifier = Modifier.testTag("bottom_nav_${destination.route}")
                                )
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    DoctorAssistantNavHost(
                        navController = navController,
                        appContainer = appContainer,
                        startDestination = startDestination
                    )
                }
            }
        }
    }
}

@Composable
private fun DoctorAssistantNavHost(
    navController: NavHostController,
    appContainer: AppContainer,
    startDestination: String
) {
    NavHost(
        navController = navController,
        startDestination = startDestination,
        enterTransition = {
            fadeIn(animationSpec = tween(220)) +
                slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.Start, tween(220))
        },
        exitTransition = {
            fadeOut(animationSpec = tween(180))
        },
        popEnterTransition = {
            fadeIn(animationSpec = tween(200))
        },
        popExitTransition = {
            fadeOut(animationSpec = tween(180)) +
                slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.End, tween(180))
        }
    ) {
        composable(AppRoute.ONBOARDING.route) {
            val vm: OnboardingViewModel = viewModel(
                factory = OnboardingViewModel.Factory(appContainer.preferencesRepository)
            )
            OnboardingScreen(
                viewModel = vm,
                onCompleted = {
                    navController.navigate(AppRoute.DASHBOARD.route) {
                        popUpTo(AppRoute.ONBOARDING.route) { inclusive = true }
                    }
                }
            )
        }

        composable(AppRoute.DASHBOARD.route) {
            val vm: DashboardViewModel = viewModel(
                factory = DashboardViewModel.Factory(
                    preferencesRepository = appContainer.preferencesRepository,
                    patientRepository = appContainer.patientRepository,
                    appointmentRepository = appContainer.appointmentRepository,
                    clinicalRepository = appContainer.clinicalRepository,
                    accountingRepository = appContainer.accountingRepository,
                    voiceSessionRepository = appContainer.voiceSessionRepository,
                    networkMonitor = appContainer.networkMonitor,
                    speechEngineManager = appContainer.speechEngineManager,
                    secretVault = appContainer.secretVault
                )
            )
            DashboardScreen(
                viewModel = vm,
                onNavigate = { destination ->
                    if (destination in AppRoute.primaryNavDestinations) {
                        navigatePrimary(navController, destination)
                    } else {
                        navController.navigate(destination.route) {
                            launchSingleTop = true
                        }
                    }
                }
            )
        }

        // Phase 2: Patients Management
        composable(AppRoute.PATIENTS.route) {
            val vm: PatientsViewModel = viewModel(
                factory = PatientsViewModel.Factory(appContainer.patientRepository)
            )
            PatientsListScreen(
                viewModel = vm,
                onAddPatient = {
                    navController.navigate(ROUTE_PATIENT_FORM_NEW) { launchSingleTop = true }
                },
                onOpenPatientDetail = { patientId ->
                    navController.navigate("patient_detail/$patientId") { launchSingleTop = true }
                },
                onEditPatient = { patientId ->
                    navController.navigate("patient_form/$patientId") { launchSingleTop = true }
                }
            )
        }

        composable(ROUTE_PATIENT_FORM_NEW) {
            val vm: PatientFormViewModel = viewModel(
                factory = PatientFormViewModel.Factory(
                    patientRepository = appContainer.patientRepository,
                    patientId = null
                )
            )
            PatientFormScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onSaved = { savedId ->
                    navController.navigate("patient_detail/$savedId") {
                        popUpTo(ROUTE_PATIENT_FORM_NEW) { inclusive = true }
                    }
                },
                onOpenExistingPatient = { conflictId ->
                    navController.navigate("patient_detail/$conflictId") {
                        popUpTo(ROUTE_PATIENT_FORM_NEW) { inclusive = true }
                    }
                }
            )
        }

        composable(
            route = ROUTE_PATIENT_FORM_EDIT,
            arguments = listOf(navArgument("patientId") { type = NavType.LongType })
        ) { entry ->
            val patientId = entry.arguments?.getLong("patientId") ?: 0L
            val vm: PatientFormViewModel = viewModel(
                factory = PatientFormViewModel.Factory(
                    patientRepository = appContainer.patientRepository,
                    patientId = patientId
                )
            )
            PatientFormScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onSaved = { navController.popBackStack() },
                onOpenExistingPatient = { conflictId ->
                    navController.navigate("patient_detail/$conflictId") {
                        launchSingleTop = true
                    }
                }
            )
        }

        composable(
            route = ROUTE_PATIENT_DETAIL,
            arguments = listOf(navArgument("patientId") { type = NavType.LongType })
        ) { entry ->
            val patientId = entry.arguments?.getLong("patientId") ?: 0L
            val vm: PatientDetailViewModel = viewModel(
                factory = PatientDetailViewModel.Factory(
                    patientId = patientId,
                    patientRepository = appContainer.patientRepository,
                    clinicalRepository = appContainer.clinicalRepository
                )
            )
            PatientDetailScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onEditPatient = { id ->
                    navController.navigate("patient_form/$id") { launchSingleTop = true }
                },
                onPatientDeleted = {
                    if (!navController.popBackStack()) {
                        navigatePrimary(navController, AppRoute.PATIENTS)
                    }
                }
            )
        }

        // Phase 2: Electronic Medical Records Hub
        composable(AppRoute.MEDICAL_RECORDS.route) {
            val vm: MedicalRecordsHubViewModel = viewModel(
                factory = MedicalRecordsHubViewModel.Factory(
                    patientRepository = appContainer.patientRepository,
                    clinicalRepository = appContainer.clinicalRepository
                )
            )
            MedicalRecordsHubScreen(
                viewModel = vm,
                onBack = {
                    if (!navController.popBackStack()) {
                        navigatePrimary(navController, AppRoute.DASHBOARD)
                    }
                },
                onOpenPatientDetail = { patientId ->
                    navController.navigate("patient_detail/$patientId") { launchSingleTop = true }
                },
                onOpenPatientsList = {
                    navigatePrimary(navController, AppRoute.PATIENTS)
                }
            )
        }

        // Phase 3: Real Voice Dictation Screen
        composable(AppRoute.VOICE_RECORDING.route) {
            val vm: VoiceDictationViewModel = viewModel(
                factory = VoiceDictationViewModel.Factory(
                    preselectedPatientId = null,
                    patientRepository = appContainer.patientRepository,
                    clinicalRepository = appContainer.clinicalRepository,
                    voiceSessionRepository = appContainer.voiceSessionRepository,
                    preferencesRepository = appContainer.preferencesRepository,
                    networkMonitor = appContainer.networkMonitor,
                    speechEngineManager = appContainer.speechEngineManager,
                    audioCaptureEngine = appContainer.audioCaptureEngine,
                    encryptedAudioStore = appContainer.encryptedAudioStore
                )
            )
            VoiceDictationScreen(
                viewModel = vm,
                onOpenSettings = {
                    navigatePrimary(navController, AppRoute.SETTINGS)
                },
                onOpenPatientDetail = { patientId ->
                    navController.navigate("patient_detail/$patientId") { launchSingleTop = true }
                }
            )
        }

        composable(AppRoute.SETTINGS.route) {
            val vm: SettingsViewModel = viewModel(
                factory = SettingsViewModel.Factory(
                    preferencesRepository = appContainer.preferencesRepository,
                    speechEngineManager = appContainer.speechEngineManager,
                    networkMonitor = appContainer.networkMonitor,
                    secretVault = appContainer.secretVault
                )
            )
            val appCtx = androidx.compose.ui.platform.LocalContext.current.applicationContext
            val backupController = androidx.compose.runtime.remember(appContainer) {
                com.example.ui.settings.BackupRestoreController(
                    appContext = appCtx,
                    backupManager = appContainer.encryptedBackupManager,
                    preferencesRepository = appContainer.preferencesRepository,
                    existingRecordCountProvider = { appContainer.countExistingRecordsSafely() },
                    onRestoreCompleted = { notice ->
                        appContainer.publishRestoreNotice(notice)
                    }
                )
            }
            SettingsScreen(
                viewModel = vm,
                backupController = backupController
            )
        }

        // Honest architectural scaffolds for remaining planned clinic modules
        AppRoute.entries
            .filter {
                it != AppRoute.ONBOARDING &&
                    it != AppRoute.DASHBOARD &&
                    it != AppRoute.PATIENTS &&
                    it != AppRoute.MEDICAL_RECORDS &&
                    it != AppRoute.VOICE_RECORDING &&
                    it != AppRoute.SETTINGS
            }
            .forEach { moduleRoute ->
                composable(moduleRoute.route) {
                    if (moduleRoute in com.example.ui.modules.CLINIC_MODULES) {
                        com.example.ui.modules.ClinicModuleScreen(
                            route = moduleRoute,
                            container = appContainer,
                            onBack = {
                                if (!navController.popBackStack()) {
                                    navigatePrimary(navController, AppRoute.DASHBOARD)
                                }
                            }
                        )
                    } else ModuleScaffoldScreen(
                        route = moduleRoute,
                        onBack = {
                            if (!navController.popBackStack()) {
                                navigatePrimary(navController, AppRoute.DASHBOARD)
                            }
                        },
                        onOpenSettings = {
                            navigatePrimary(navController, AppRoute.SETTINGS)
                        }
                    )
                }
            }
    }
}

private fun navigatePrimary(navController: NavHostController, destination: AppRoute) {
    navController.navigate(destination.route) {
        popUpTo(navController.graph.findStartDestination().id) {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
}
