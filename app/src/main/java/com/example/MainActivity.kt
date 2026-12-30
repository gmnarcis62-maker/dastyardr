package com.example

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.di.DatabaseInitState
import com.example.core.preferences.ThemeMode
import com.example.core.preferences.UserPreferences
import com.example.ui.navigation.DoctorAssistantAppShell
import com.example.ui.security.DatabaseRecoveryScreen
import com.example.ui.theme.DoctorAssistantTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Protect medical records from screenshots, screen recording, and Recent Apps leakage in release builds.
        // In debug builds, omit FLAG_SECURE so screen-streamed emulators do not render a black screen.
        if (!BuildConfig.DEBUG) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        enableEdgeToEdge()

        val appContainer = (application as DoctorAssistantApp).container

        setContent {
            val prefsState by appContainer.preferencesRepository.preferences
                .collectAsStateWithLifecycle(initialValue = null)
            val dbState by appContainer.databaseInitState
                .collectAsStateWithLifecycle()
            val dbGeneration by appContainer.databaseGeneration
                .collectAsStateWithLifecycle()
            val restoreNotice by appContainer.restoreNoticeFa
                .collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()

            val resolvedPrefs = prefsState ?: UserPreferences()
            val darkTheme = when (resolvedPrefs.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }

            DoctorAssistantTheme(darkTheme = darkTheme) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    when (val currentDbState = dbState) {
                        DatabaseInitState.Initializing -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator()
                            }
                        }
                        is DatabaseInitState.RecoveryRequired -> {
                            DatabaseRecoveryScreen(
                                state = currentDbState,
                                onRetry = {
                                    scope.launch {
                                        appContainer.initializeDatabaseSafely()
                                    }
                                }
                            )
                        }
                        is DatabaseInitState.Ready -> {
                            if (prefsState == null) {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator()
                                }
                            } else {
                                key(dbGeneration) {
                                    DoctorAssistantAppShell(
                                        appContainer = appContainer,
                                        isOnboardingCompleted = resolvedPrefs.isOnboardingCompleted
                                    )
                                }
                            }
                        }
                    }

                    if (restoreNotice != null) {
                        AlertDialog(
                            onDismissRequest = { appContainer.consumeRestoreNotice() },
                            title = { Text("بازیابی کامل شد") },
                            text = { Text(restoreNotice.orEmpty()) },
                            confirmButton = {
                                Button(onClick = { appContainer.consumeRestoreNotice() }) {
                                    Text("تأیید")
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}
