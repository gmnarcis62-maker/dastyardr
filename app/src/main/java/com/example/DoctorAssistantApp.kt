package com.example

import android.app.Application
import com.example.core.di.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class DoctorAssistantApp : Application() {
    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // Purge any orphaned temporary WAV recordings/chunks left over from a crash or reboot,
        // and safely initialize/migrate the SQLCipher-encrypted database off the main thread.
        appScope.launch {
            container.audioCaptureEngine.clearCachedRecordings()
            container.initializeDatabaseSafely()
        }
    }
}
