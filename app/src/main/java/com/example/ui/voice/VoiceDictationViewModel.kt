package com.example.ui.voice

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import com.example.core.calendar.JalaliDate
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.preferences.AppPreferencesRepository
import com.example.core.security.EncryptedAudioStore
import com.example.data.local.entity.MedicalRecordEntity
import com.example.data.local.entity.PatientEntity
import com.example.data.local.entity.VoiceSessionEntity
import com.example.data.local.entity.VoiceSessionMode
import com.example.data.local.entity.VoiceSessionStatus
import com.example.data.repository.ClinicalRepository
import com.example.data.repository.PatientRepository
import com.example.data.repository.VoiceSessionRepository
import com.example.speech.OfflineSupportStatus
import com.example.speech.PersianSupportStatus
import com.example.speech.SpeechEngineManager
import com.example.speech.SpeechEngineType
import com.example.speech.SpeechPrivacyStatus
import com.example.speech.SpeechRecognitionState
import com.example.speech.SpeechSelectionMode
import com.example.speech.audio.AudioCaptureEngine
import com.example.speech.audio.AudioCaptureState
import com.example.speech.audio.RecordingStatus
import com.example.speech.ditfa.ChunkedTranscriptionResult
import com.example.speech.ditfa.DitfaOnlineSpeechEngine
import com.example.speech.vosk.VoskModelInstallState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

data class VoiceDictationUiState(
    val patients: List<PatientEntity> = emptyList(),
    val selectedPatientId: Long? = null,
    val selectionMode: SpeechSelectionMode = SpeechSelectionMode.AUTO,
    val activeEngineType: SpeechEngineType = SpeechEngineType.ANDROID_SPEECH,
    val activeEngineNoteFa: String? = null,
    val activePrivacyStatus: SpeechPrivacyStatus = SpeechPrivacyStatus.LOCAL_ONLY,
    val activePersianSupportStatus: PersianSupportStatus = PersianSupportStatus.UNKNOWN,
    val activeOfflineSupportStatus: OfflineSupportStatus = OfflineSupportStatus.UNKNOWN,
    val activeProviderLabel: String? = null,
    val isAndroidSpeechListening: Boolean = false,
    val androidSpeechElapsedMs: Long = 0L,
    val androidSpeechRmsLevel: Float = 0f,
    val isFallbackActive: Boolean = false,
    val onlineConsentGranted: Boolean = false,
    val hasDitfaToken: Boolean = false,
    val ditfaQuotaUsed: Int = 0,
    val ditfaQuotaLimit: Int = 500,
    val ditfaWalletBalance: String? = null,
    val networkStatus: NetworkStatus = NetworkStatus(),
    val captureState: AudioCaptureState = AudioCaptureState(),
    val voskInstallState: VoskModelInstallState = VoskModelInstallState.NotInstalled,
    val recognitionStatusLabelFa: String = "آماده ضبط",
    val isProcessingAudio: Boolean = false,
    val transcriptText: String = "",
    val partialLiveText: String = "",
    val activeDraftSessionId: Long? = null,
    val alreadyAttachedToRecord: Boolean = false,
    val savedDrafts: List<VoiceSessionEntity> = emptyList(),
    val showClearConfirmDialog: Boolean = false,
    val showAttachConfirmDialog: Boolean = false,
    val feedbackMessage: String? = null,
    val errorMessage: String? = null,
    val lastAudioFilePath: String? = null,
    val pendingChunkCount: Int = 0,
    val totalChunkCount: Int = 0,
    val completedChunkCount: Int = 0
)

class VoiceDictationViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val preselectedPatientId: Long?,
    private val patientRepository: PatientRepository,
    private val clinicalRepository: ClinicalRepository,
    private val voiceSessionRepository: VoiceSessionRepository,
    private val preferencesRepository: AppPreferencesRepository,
    private val networkMonitor: NetworkMonitor,
    private val speechEngineManager: SpeechEngineManager,
    private val audioCaptureEngine: AudioCaptureEngine,
    private val encryptedAudioStore: EncryptedAudioStore? = null
) : ViewModel() {

    private val _transcript = MutableStateFlow(savedStateHandle.get<String>(KEY_TRANSCRIPT).orEmpty())
    private val _selectedPatientId = MutableStateFlow<Long?>(
        savedStateHandle.get<Long>(KEY_PATIENT_ID)?.takeIf { it > 0L } ?: preselectedPatientId
    )
    private val _activeDraftId = MutableStateFlow<Long?>(
        savedStateHandle.get<Long>(KEY_DRAFT_ID)?.takeIf { it > 0L }
    )
    private val _partialText = MutableStateFlow("")
    private val _statusLabel = MutableStateFlow("آماده ضبط")
    private val _isProcessing = MutableStateFlow(false)
    private val _activeEngineType = MutableStateFlow(SpeechEngineType.ANDROID_SPEECH)
    private val _activeEngineNote = MutableStateFlow<String?>(null)
    private val _enginePrivacyMeta = MutableStateFlow(EnginePrivacyMeta())
    private val _androidLiveState = MutableStateFlow(AndroidLiveBundle())
    private val _isFallback = MutableStateFlow(false)
    private val _showClearDialog = MutableStateFlow(false)
    private val _showAttachDialog = MutableStateFlow(false)
    private val _feedback = MutableStateFlow<String?>(null)
    private val _error = MutableStateFlow<String?>(null)
    private val _alreadyAttached = MutableStateFlow(false)
    private val _lastAudioFilePath = MutableStateFlow<String?>(null)
    private val _chunkProgress = MutableStateFlow(ChunkProgressState())

    private var voskObserverJob: Job? = null
    private var androidObserverJob: Job? = null
    private var androidRmsJob: Job? = null
    private var androidTimerJob: Job? = null
    private var ditfaUploadJob: Job? = null
    private var recordingBaseTranscript = ""
    private var activeSessionEngineType = SpeechEngineType.ANDROID_SPEECH
    private var fallbackAttemptedInSession = false
    private var pendingChunkPaths: List<String> = emptyList()
    private var pendingSourceWavFile: File? = null

    private val textAndDialogs = combine(
        _transcript,
        _partialText,
        _statusLabel,
        _isProcessing,
        _alreadyAttached
    ) { text, partial, status, processing, attached ->
        TextBundle(text, partial, status, processing, attached)
    }

    private val engineMeta = combine(
        _activeEngineType,
        _activeEngineNote,
        _isFallback,
        _feedback,
        _error
    ) { eng, note, fallback, fb, err ->
        EngineMetaBundle(eng, note, fallback, fb, err)
    }

    private val dialogsAndSelection = combine(
        _selectedPatientId,
        _activeDraftId,
        _showClearDialog,
        _showAttachDialog,
        _lastAudioFilePath,
        _chunkProgress,
        _enginePrivacyMeta,
        _androidLiveState
    ) { values ->
        SelectionBundle(
            patientId = values[0] as Long?,
            draftId = values[1] as Long?,
            showClear = values[2] as Boolean,
            showAttach = values[3] as Boolean,
            wavPath = values[4] as String?,
            chunkProgress = values[5] as ChunkProgressState,
            privacyMeta = values[6] as EnginePrivacyMeta,
            androidLive = values[7] as AndroidLiveBundle
        )
    }

    private val dataSources = combine(
        patientRepository.allPatients,
        voiceSessionRepository.allSessions,
        preferencesRepository.preferences,
        networkMonitor.status,
        speechEngineManager.voskModelManager.installState
    ) { patients, sessions, prefs, net, vosk ->
        DataBundle(patients, sessions, prefs, net, vosk)
    }

    val uiState: StateFlow<VoiceDictationUiState> = combine(
        dataSources,
        audioCaptureEngine.state,
        textAndDialogs,
        engineMeta,
        dialogsAndSelection
    ) { data, capture, text, meta, sel ->
        VoiceDictationUiState(
            patients = data.patients,
            selectedPatientId = sel.patientId,
            selectionMode = data.prefs.speechSelectionMode,
            activeEngineType = meta.engine,
            activeEngineNoteFa = meta.note,
            activePrivacyStatus = sel.privacyMeta.privacyStatus,
            activePersianSupportStatus = sel.privacyMeta.persianSupportStatus,
            activeOfflineSupportStatus = sel.privacyMeta.offlineSupportStatus,
            activeProviderLabel = sel.privacyMeta.providerLabel,
            isAndroidSpeechListening = sel.androidLive.isListening,
            androidSpeechElapsedMs = sel.androidLive.elapsedMs,
            androidSpeechRmsLevel = sel.androidLive.rmsLevel,
            isFallbackActive = meta.isFallback,
            onlineConsentGranted = data.prefs.onlineAudioConsentGranted,
            hasDitfaToken = data.prefs.hasDitfaTokenSaved,
            ditfaQuotaUsed = data.prefs.ditfaMonthlyQuotaUsed,
            ditfaQuotaLimit = data.prefs.ditfaMonthlyQuotaLimit,
            ditfaWalletBalance = data.prefs.ditfaLastWalletBalance,
            networkStatus = data.net,
            captureState = capture,
            voskInstallState = data.vosk,
            recognitionStatusLabelFa = text.statusLabel,
            isProcessingAudio = text.isProcessing,
            transcriptText = text.transcript,
            partialLiveText = text.partial,
            activeDraftSessionId = sel.draftId,
            alreadyAttachedToRecord = text.alreadyAttached,
            savedDrafts = data.sessions.filter { it.status == VoiceSessionStatus.DRAFT || it.status == VoiceSessionStatus.TRANSCRIBED },
            showClearConfirmDialog = sel.showClear,
            showAttachConfirmDialog = sel.showAttach,
            feedbackMessage = meta.feedback,
            errorMessage = meta.error,
            lastAudioFilePath = sel.wavPath,
            pendingChunkCount = sel.chunkProgress.pendingCount,
            totalChunkCount = sel.chunkProgress.totalCount,
            completedChunkCount = sel.chunkProgress.completedCount
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = VoiceDictationUiState(
            transcriptText = _transcript.value,
            selectedPatientId = _selectedPatientId.value,
            activeDraftSessionId = _activeDraftId.value
        )
    )

    init {
        refreshEnginePlan()
        observeVoskLiveState()
        observeAndroidSpeechState()
    }

    private fun observeVoskLiveState() {
        voskObserverJob?.cancel()
        voskObserverJob = viewModelScope.launch {
            speechEngineManager.voskEngine.state.collect { state ->
                when (state) {
                    is SpeechRecognitionState.ResultReady -> {
                        if (activeSessionEngineType == SpeechEngineType.VOSK_OFFLINE) {
                            if (state.result.isFinal) {
                                _partialText.value = ""
                            } else {
                                _partialText.value = state.result.transcript
                            }
                        }
                    }
                    is SpeechRecognitionState.Error -> {
                        if (activeSessionEngineType == SpeechEngineType.VOSK_OFFLINE) {
                            _error.value = state.error.messageFa
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun observeAndroidSpeechState() {
        val engine = speechEngineManager.androidSpeechEngine ?: return
        androidObserverJob?.cancel()
        androidObserverJob = viewModelScope.launch {
            engine.state.collect { state ->
                if (activeSessionEngineType != SpeechEngineType.ANDROID_SPEECH) return@collect
                when (state) {
                    is SpeechRecognitionState.Listening -> {
                        _androidLiveState.update { it.copy(isListening = true) }
                        _isProcessing.value = false
                        _statusLabel.value = "در حال گوش‌دادن (موتور داخلی اندروید)..."
                    }
                    is SpeechRecognitionState.Processing -> {
                        _androidLiveState.update { it.copy(isListening = false, rmsLevel = 0f) }
                        _isProcessing.value = true
                        _statusLabel.value = "در حال پردازش نهایی (موتور داخلی اندروید)..."
                    }
                    is SpeechRecognitionState.ResultReady -> {
                        if (state.result.isFinal) {
                            stopAndroidTimer()
                            _androidLiveState.update { it.copy(isListening = false, rmsLevel = 0f) }
                            _isProcessing.value = false
                            _partialText.value = ""
                            appendTranscript(state.result.transcript)
                            _statusLabel.value = "تشخیص گفتار داخلی اندروید تکمیل شد"
                        } else {
                            _partialText.value = state.result.transcript
                        }
                    }
                    is SpeechRecognitionState.Error -> {
                        stopAndroidTimer()
                        _androidLiveState.update { it.copy(isListening = false, rmsLevel = 0f) }
                        _isProcessing.value = false
                        val pendingPartial = _partialText.value
                        if (pendingPartial.isNotBlank()) {
                            appendTranscript(pendingPartial)
                            _partialText.value = ""
                        }
                        handleAndroidSpeechErrorWithFallback(state.error)
                    }
                    SpeechRecognitionState.Idle -> {
                        stopAndroidTimer()
                        _androidLiveState.update { it.copy(isListening = false, rmsLevel = 0f) }
                        _isProcessing.value = false
                    }
                    SpeechRecognitionState.Initializing -> {
                        _statusLabel.value = "در حال بررسی سرویس گفتار داخلی..."
                    }
                }
            }
        }
        androidRmsJob?.cancel()
        androidRmsJob = viewModelScope.launch {
            engine.rmsLevel.collect { rms ->
                if (activeSessionEngineType == SpeechEngineType.ANDROID_SPEECH) {
                    _androidLiveState.update { it.copy(rmsLevel = rms) }
                }
            }
        }
    }

    private fun startAndroidTimer() {
        androidTimerJob?.cancel()
        _androidLiveState.update { it.copy(elapsedMs = 0L) }
        androidTimerJob = viewModelScope.launch {
            var elapsed = 0L
            while (true) {
                delay(250L)
                elapsed += 250L
                _androidLiveState.update { it.copy(elapsedMs = elapsed) }
            }
        }
    }

    private fun stopAndroidTimer() {
        androidTimerJob?.cancel()
        androidTimerJob = null
    }

    private suspend fun handleAndroidSpeechErrorWithFallback(
        error: com.example.speech.SpeechEngineError
    ) {
        if (!fallbackAttemptedInSession &&
            error !is com.example.speech.SpeechEngineError.PermissionDenied &&
            error !is com.example.speech.SpeechEngineError.RecognitionTimeout
        ) {
            val fallback = speechEngineManager.resolveFallbackEngineAfterFailure(
                failedEngine = SpeechEngineType.ANDROID_SPEECH,
                error = error
            )
            if (fallback != null) {
                fallbackAttemptedInSession = true
                _activeEngineType.value = fallback.engineType
                _activeEngineNote.value = fallback.reasonFa
                _isFallback.value = true
                applyPrivacyMeta(fallback)
                _feedback.value = "${fallback.reasonFa} متن قبلی حفظ شد."
                if (fallback.engineType == SpeechEngineType.VOSK_OFFLINE) {
                    startAudioRecordBackedSession(SpeechEngineType.VOSK_OFFLINE)
                    return
                } else if (fallback.engineType == SpeechEngineType.DITFA_ONLINE) {
                    startAudioRecordBackedSession(SpeechEngineType.DITFA_ONLINE)
                    return
                }
            }
        }
        _error.value = error.messageFa
        _statusLabel.value = "خطا در تشخیص گفتار"
    }

    private fun applyPrivacyMeta(plan: com.example.speech.ResolvedEnginePlan) {
        _enginePrivacyMeta.value = EnginePrivacyMeta(
            privacyStatus = plan.privacyStatus,
            persianSupportStatus = plan.persianSupportStatus,
            offlineSupportStatus = plan.offlineSupportStatus,
            providerLabel = plan.providerLabel
        )
    }

    fun refreshEnginePlan() {
        viewModelScope.launch {
            val plan = speechEngineManager.resolveActiveEnginePlan()
            _activeEngineType.value = plan.engineType
            _activeEngineNote.value = plan.reasonFa
            _isFallback.value = plan.wasFallback
            applyPrivacyMeta(plan)
        }
    }

    fun onSelectionModeChanged(mode: SpeechSelectionMode) {
        viewModelScope.launch {
            preferencesRepository.setSpeechSelectionMode(mode)
            val plan = speechEngineManager.resolveActiveEnginePlan(overrideMode = mode)
            _activeEngineType.value = plan.engineType
            _activeEngineNote.value = plan.reasonFa
            _isFallback.value = plan.wasFallback
            applyPrivacyMeta(plan)
            // Never clears transcript when switching engine!
            _feedback.value = "حالت انتخاب موتور روی «${mode.labelFa}» قرار گرفت. متن فعلی حفظ شد."
        }
    }

    fun onPatientSelected(patientId: Long?) {
        _selectedPatientId.value = patientId
        savedStateHandle[KEY_PATIENT_ID] = patientId ?: 0L
        _alreadyAttached.value = false
    }

    fun onTranscriptEdited(newText: String) {
        _transcript.value = newText
        savedStateHandle[KEY_TRANSCRIPT] = newText
        _alreadyAttached.value = false
    }

    fun startRecording() {
        viewModelScope.launch {
            _error.value = null
            _feedback.value = null
            _partialText.value = ""
            fallbackAttemptedInSession = false
            recordingBaseTranscript = _transcript.value.trim()

            val plan = speechEngineManager.resolveActiveEnginePlan()
            _activeEngineType.value = plan.engineType
            _activeEngineNote.value = plan.reasonFa
            _isFallback.value = plan.wasFallback
            applyPrivacyMeta(plan)

            if (plan.engineType == SpeechEngineType.ANDROID_SPEECH) {
                val androidEngine = speechEngineManager.androidSpeechEngine
                if (androidEngine != null) {
                    activeSessionEngineType = SpeechEngineType.ANDROID_SPEECH
                    // Ensure AudioRecord is never holding the mic concurrently
                    audioCaptureEngine.cancelRecording()
                    val startRes = androidEngine.startListening(
                        com.example.speech.SpeechInputMode.FREE_DICTATION
                    )
                    if (startRes.isSuccess) {
                        _androidLiveState.update { it.copy(isListening = true, elapsedMs = 0L) }
                        startAndroidTimer()
                        _statusLabel.value = "در حال گوش‌دادن (موتور داخلی اندروید)..."
                        return@launch
                    }
                    // Primary failed — try permitted fallback while keeping transcript intact
                    val err = com.example.speech.SpeechEngineError.ConnectionFailed(
                        startRes.exceptionOrNull()?.message ?: "خطا در راه‌اندازی سرویس داخلی اندروید"
                    )
                    handleAndroidSpeechErrorWithFallback(err)
                    return@launch
                } else {
                    // Fallback immediately if backend wasn't supplied
                    val fallback = speechEngineManager.resolveFallbackEngineAfterFailure(
                        SpeechEngineType.ANDROID_SPEECH,
                        com.example.speech.SpeechEngineError.ServiceUnavailable
                    )
                    if (fallback != null) {
                        _activeEngineType.value = fallback.engineType
                        _activeEngineNote.value = fallback.reasonFa
                        _isFallback.value = true
                        applyPrivacyMeta(fallback)
                        startAudioRecordBackedSession(fallback.engineType)
                    } else {
                        _error.value = com.example.speech.SpeechEngineError.ServiceUnavailable.messageFa
                    }
                    return@launch
                }
            }

            startAudioRecordBackedSession(plan.engineType)
        }
    }

    private suspend fun startAudioRecordBackedSession(targetEngine: SpeechEngineType) {
        activeSessionEngineType = targetEngine
        // Ensure Android SpeechRecognizer is stopped before opening AudioRecord
        speechEngineManager.androidSpeechEngine?.cancel()
        stopAndroidTimer()
        _androidLiveState.update { it.copy(isListening = false, rmsLevel = 0f) }

        val startCheck = when (targetEngine) {
            SpeechEngineType.VOSK_OFFLINE -> {
                if (speechEngineManager.voskModelManager.isModelInstalled()) {
                    speechEngineManager.voskEngine.startListening(com.example.speech.SpeechInputMode.FREE_DICTATION)
                } else {
                    Result.failure(
                        IllegalStateException("مدل آفلاین فارسی Vosk نصب نیست. برای تبدیل آفلاین، مدل را دانلود یا از ZIP نصب کنید.")
                    )
                }
            }
            SpeechEngineType.DITFA_ONLINE -> {
                speechEngineManager.ditfaEngine.startListening(com.example.speech.SpeechInputMode.FREE_DICTATION)
            }
            SpeechEngineType.ANDROID_SPEECH -> Result.failure(IllegalStateException("مسیر نامعتبر"))
        }

        if (startCheck.isFailure) {
            val msg = startCheck.exceptionOrNull()?.message
            if (targetEngine == SpeechEngineType.DITFA_ONLINE) {
                if (preferencesRepository.preferences.first().autoFallbackToOffline &&
                    speechEngineManager.voskModelManager.isModelInstalled()
                ) {
                    activeSessionEngineType = SpeechEngineType.VOSK_OFFLINE
                    _activeEngineType.value = SpeechEngineType.VOSK_OFFLINE
                    _isFallback.value = true
                    _activeEngineNote.value = "به دلیل عدم آمادگی Ditfa ($msg)، به‌طور خودکار به Vosk آفلاین منتقل شد."
                    speechEngineManager.voskEngine.startListening(com.example.speech.SpeechInputMode.FREE_DICTATION)
                } else {
                    _error.value = msg
                    return
                }
            } else {
                _error.value = msg
                return
            }
        }

        val pcmConsumer: ((ByteArray, Int) -> Unit)? =
            if (activeSessionEngineType == SpeechEngineType.VOSK_OFFLINE &&
                speechEngineManager.voskModelManager.isModelInstalled()
            ) {
                { buf, len -> speechEngineManager.voskEngine.acceptPcmChunk(buf, len) }
            } else {
                null
            }

        val captureRes = audioCaptureEngine.startRecording(
            onPcmChunk = pcmConsumer,
            onError = { err -> _error.value = DitfaOnlineSpeechEngine.redactSecrets(err) }
        )
        if (captureRes.isSuccess) {
            _lastAudioFilePath.value = captureRes.getOrNull()?.absolutePath
            _statusLabel.value = if (activeSessionEngineType == SpeechEngineType.VOSK_OFFLINE) {
                "در حال ضبط و تشخیص زنده آفلاین (Vosk)..."
            } else {
                "در حال ضبط صدا برای ارسال به Ditfa..."
            }
        } else {
            speechEngineManager.voskEngine.cancel()
            _statusLabel.value = "خطا در شروع ضبط"
        }
    }

    fun pauseRecording() {
        if (activeSessionEngineType == SpeechEngineType.ANDROID_SPEECH) {
            // SpeechRecognizer has no hardware pause; stop and preserve text cleanly
            stopRecordingAndTranscribe()
            return
        }
        audioCaptureEngine.pauseRecording()
        _statusLabel.value = "ضبط متوقف موقت (مکث)"
    }

    fun resumeRecording() {
        audioCaptureEngine.resumeRecording()
        _statusLabel.value = if (activeSessionEngineType == SpeechEngineType.VOSK_OFFLINE) {
            "ادامه ضبط و تشخیص زنده آفلاین..."
        } else {
            "ادامه ضبط صدا..."
        }
    }

    fun onLifecycleBackgrounded() {
        if (_androidLiveState.value.isListening) {
            val partial = _partialText.value
            if (partial.isNotBlank()) {
                appendTranscript(partial)
                _partialText.value = ""
            }
            stopAndroidTimer()
            _androidLiveState.update { it.copy(isListening = false, rmsLevel = 0f) }
            viewModelScope.launch {
                speechEngineManager.androidSpeechEngine?.cancel()
            }
            _feedback.value = "برای جلوگیری از ضبط ناخواسته در پس‌زمینه، شنیدن صوت متوقف شد و متن حفظ گردید."
            return
        }
        if (audioCaptureEngine.state.value.status == RecordingStatus.RECORDING) {
            pauseRecording()
            _feedback.value = "برای جلوگیری از ضبط ناخواسته در پس‌زمینه، ضبط به‌صورت خودکار متوقف موقت شد."
        }
    }

    fun stopRecordingAndTranscribe() {
        if (activeSessionEngineType == SpeechEngineType.ANDROID_SPEECH) {
            val partial = _partialText.value
            stopAndroidTimer()
            _androidLiveState.update { it.copy(isListening = false, rmsLevel = 0f) }
            viewModelScope.launch {
                speechEngineManager.androidSpeechEngine?.stopListening()
                if (partial.isNotBlank()) {
                    appendTranscript(partial)
                    _partialText.value = ""
                }
                _statusLabel.value = "درخواست پایان ضبط ارسال شد"
            }
            return
        }

        // A second tap must not cancel the running job (that would delete the audio).
        if (_isProcessing.value) return
        ditfaUploadJob?.cancel()
        ditfaUploadJob = viewModelScope.launch {
            _isProcessing.value = true
            _statusLabel.value = "در حال نهایی‌سازی فایل صوتی..."
            _error.value = null
            var wavFile: File? = null
            try {
                wavFile = audioCaptureEngine.stopRecordingAwait()
                _lastAudioFilePath.value = wavFile?.absolutePath
                _statusLabel.value = "در حال پردازش نهایی گفتار..."

                when (activeSessionEngineType) {
                    SpeechEngineType.VOSK_OFFLINE -> {
                        val resultText = try {
                            speechEngineManager.voskEngine.finishAndGetTranscript()
                        } finally {
                            // Temp audio is deleted immediately even if recognition throws
                            audioCaptureEngine.securelyDeleteFile(wavFile)
                            _lastAudioFilePath.value = null
                        }
                        appendTranscript(resultText)
                        _statusLabel.value = if (resultText.isNotBlank()) {
                            "تشخیص گفتار آفلاین تکمیل شد"
                        } else {
                            "متنی تشخیص داده نشد"
                        }
                    }
                    SpeechEngineType.DITFA_ONLINE -> {
                        if (wavFile != null && wavFile.exists()) {
                            val chunkRes = speechEngineManager.ditfaEngine.transcribeWavFileChunked(
                                wavFile = wavFile,
                                chunksOutputDir = audioCaptureEngine.getChunksDirectory(),
                                onChunkProgress = { completed, total ->
                                    _chunkProgress.value = ChunkProgressState(
                                        pendingCount = (total - completed).coerceAtLeast(0),
                                        completedCount = completed,
                                        totalCount = total
                                    )
                                    _statusLabel.value = "در حال پردازش قطعه $completed از $total (Ditfa)..."
                                }
                            )
                            handleDitfaChunkResult(wavFile, chunkRes)
                        } else {
                            _error.value = "فایل صوتی یافت نشد."
                            _statusLabel.value = "خطا"
                        }
                    }
                    SpeechEngineType.ANDROID_SPEECH -> Unit
                }
            } catch (_: CancellationException) {
                audioCaptureEngine.securelyDeleteFile(wavFile)
                com.example.core.security.SecureFileUtils.wipeDirectoryContents(
                    audioCaptureEngine.getChunksDirectory()
                )
                _lastAudioFilePath.value = null
            } catch (e: Exception) {
                audioCaptureEngine.securelyDeleteFile(wavFile)
                com.example.core.security.SecureFileUtils.wipeDirectoryContents(
                    audioCaptureEngine.getChunksDirectory()
                )
                _lastAudioFilePath.value = null
                _error.value = "خطا در پردازش صدا: ${DitfaOnlineSpeechEngine.redactSecrets(e.message ?: "نامشخص")}"
                _statusLabel.value = "خطا در تشخیص گفتار"
            } finally {
                _partialText.value = ""
                _isProcessing.value = false
                ditfaUploadJob = null
            }
        }
    }

    private suspend fun handleDitfaChunkResult(
        sourceWav: File?,
        result: ChunkedTranscriptionResult
    ) {
        when (result) {
            is ChunkedTranscriptionResult.Completed -> {
                appendTranscript(result.text)
                clearPendingChunks(deleteFiles = true)
                audioCaptureEngine.securelyDeleteFile(sourceWav)
                _lastAudioFilePath.value = null
                _statusLabel.value = if (result.totalChunks > 1) {
                    "تشخیص گفتار آنلاین (${result.totalChunks} بخش) تکمیل شد"
                } else {
                    "تشخیص گفتار آنلاین (Ditfa) تکمیل شد"
                }
            }
            is ChunkedTranscriptionResult.PartialFailure -> {
                val safeErr = DitfaOnlineSpeechEngine.redactSecrets(result.errorMessageFa)
                if (result.accumulatedText.isNotBlank()) {
                    // Replace base-joined segment cleanly and update base so resuming never duplicates
                    val merged = if (recordingBaseTranscript.isNotEmpty()) {
                        "$recordingBaseTranscript\n${result.accumulatedText}"
                    } else {
                        result.accumulatedText
                    }
                    _transcript.value = merged
                    savedStateHandle[KEY_TRANSCRIPT] = merged
                    recordingBaseTranscript = merged
                    _alreadyAttached.value = false
                }
                if (result.completedChunkCount == 0 && sourceWav != null && sourceWav.exists()) {
                    // No chunks succeeded yet: try automatic Vosk fallback before asking user to retry
                    clearPendingChunks(deleteFiles = true)
                    handleDitfaFallbackToVosk(sourceWav, safeErr)
                } else {
                    // Encrypt remaining pending chunks & source WAV at rest while awaiting retry
                    // Fail-closed: any chunk that cannot be encrypted is wiped instead of left in plaintext
                    val encryptedChunks = encryptPendingChunkPaths(result.remainingChunkPaths)
                    val encryptedSource = sourceWav?.let { encryptPendingFileAtRest(it) }
                    pendingChunkPaths = encryptedChunks
                    pendingSourceWavFile = encryptedSource
                    _lastAudioFilePath.value = null
                    _chunkProgress.value = ChunkProgressState(
                        pendingCount = encryptedChunks.size,
                        completedCount = result.completedChunkCount,
                        totalCount = result.totalChunks
                    )
                    val droppedCount = result.remainingChunkPaths.size - encryptedChunks.size
                    val dropNote = if (droppedCount > 0) {
                        " ($droppedCount بخش صوتی به‌دلیل خطای رمزنگاری موقت ایمن‌سازی و حذف شد.)"
                    } else {
                        ""
                    }
                    _error.value = "$safeErr (${result.completedChunkCount} از ${result.totalChunks} بخش تبدیل و حفظ شد.)$dropNote"
                    _statusLabel.value = if (encryptedChunks.isNotEmpty()) {
                        "پردازش ناقص — آماده ادامه ارسال"
                    } else {
                        "پردازش ناقص — متن تبدیل‌شده حفظ شد"
                    }
                }
            }
        }
    }

    fun resumePendingDitfaChunks() {
        val remaining = pendingChunkPaths
        if (remaining.isEmpty() || _isProcessing.value) return
        val progress = _chunkProgress.value
        ditfaUploadJob?.cancel()
        ditfaUploadJob = viewModelScope.launch {
            _isProcessing.value = true
            _error.value = null
            _statusLabel.value = "ادامه ارسال قطعات باقی‌مانده به Ditfa..."
            try {
                val res = speechEngineManager.ditfaEngine.resumeChunkedTranscription(
                    remainingChunkPaths = remaining,
                    priorAccumulatedText = "",
                    priorCompletedCount = progress.completedCount,
                    totalChunks = progress.totalCount,
                    encryptedAudioStore = encryptedAudioStore,
                    onChunkProgress = { completed, total ->
                        _chunkProgress.value = ChunkProgressState(
                            pendingCount = (total - completed).coerceAtLeast(0),
                            completedCount = completed,
                            totalCount = total
                        )
                        _statusLabel.value = "در حال پردازش قطعه $completed از $total (Ditfa)..."
                    }
                )
                handleDitfaChunkResult(pendingSourceWavFile, res)
            } catch (_: CancellationException) {
                // Upload cancelled by doctor; cancelRecording handles chunk cleanup
            } finally {
                _isProcessing.value = false
                ditfaUploadJob = null
            }
        }
    }

    fun discardPendingChunks() {
        clearPendingChunks(deleteFiles = true)
        audioCaptureEngine.securelyDeleteFile(pendingSourceWavFile)
        pendingSourceWavFile = null
        _lastAudioFilePath.value = null
        _feedback.value = "قطعات صوتی موقت حذف شدند؛ متن تبدیل‌شده حفظ شد."
    }

    private fun clearPendingChunks(deleteFiles: Boolean) {
        if (deleteFiles) {
            pendingChunkPaths.forEach { path ->
                audioCaptureEngine.securelyDeleteFile(File(path))
            }
        }
        pendingChunkPaths = emptyList()
        _chunkProgress.value = ChunkProgressState()
    }

    private suspend fun handleDitfaFallbackToVosk(wavFile: File, ditfaErr: String) {
        val safeDitfaErr = DitfaOnlineSpeechEngine.redactSecrets(ditfaErr)
        val prefs = preferencesRepository.preferences.first()
        if (prefs.autoFallbackToOffline && speechEngineManager.voskModelManager.isModelInstalled()) {
            _isFallback.value = true
            _activeEngineType.value = SpeechEngineType.VOSK_OFFLINE
            _activeEngineNote.value = "خطا در Ditfa ($safeDitfaErr) — بازیابی با Vosk آفلاین."
            _statusLabel.value = "در حال پردازش جایگزین با Vosk آفلاین..."
            val voskRes = speechEngineManager.voskEngine.transcribeWavFile(wavFile)
            if (voskRes.isSuccess) {
                val text = voskRes.getOrNull().orEmpty()
                appendTranscript(text)
                audioCaptureEngine.securelyDeleteFile(wavFile)
                _lastAudioFilePath.value = null
                _statusLabel.value = "متن با موتور جایگزین Vosk بازیابی شد"
                _feedback.value = "قطع اینترنت/خطای Ditfa رخ داد؛ صدا بدون از دست رفتن با Vosk پردازش شد."
            } else {
                // Track failed WAV so discardPendingChunks() / cancelRecording() / onCleared() wipe it
                pendingSourceWavFile = encryptPendingFileAtRest(wavFile)
                _lastAudioFilePath.value = null
                _error.value = "$safeDitfaErr | خطای Vosk: ${voskRes.exceptionOrNull()?.message}"
                _statusLabel.value = "خطا در تشخیص گفتار"
            }
        } else {
            pendingSourceWavFile = encryptPendingFileAtRest(wavFile)
            _lastAudioFilePath.value = null
            _error.value = safeDitfaErr
            _statusLabel.value = "خطا در سرویس آنلاین"
        }
    }

    private suspend fun encryptPendingChunkPaths(paths: List<String>): List<String> =
        withContext(Dispatchers.IO) {
            paths.mapNotNull { path ->
                val f = File(path)
                if (!f.exists()) null else encryptPendingFileAtRest(f)?.absolutePath
            }
        }

    /**
     * Encrypts a pending temporary audio file at rest.
     * Fail-closed: if encryption fails (e.g., Keystore key missing/invalidated or full disk),
     * securely wipes the plaintext file rather than silently retaining unencrypted patient audio.
     */
    private suspend fun encryptPendingFileAtRest(file: File): File? = withContext(Dispatchers.IO) {
        val store = encryptedAudioStore ?: run {
            audioCaptureEngine.securelyDeleteFile(file)
            return@withContext null
        }
        if (!file.exists()) return@withContext null
        if (store.isEncryptedAudioFile(file)) return@withContext file
        val encFile = File(file.parentFile, "${file.name}.enc")
        val encRes = store.encryptFile(file, encFile)
        // Always wipe the plaintext WAV once we either copied it into .enc or failed closed
        audioCaptureEngine.securelyDeleteFile(file)
        if (encRes.isSuccess) {
            encFile
        } else {
            audioCaptureEngine.securelyDeleteFile(encFile)
            null
        }
    }

    fun cancelRecording() {
        ditfaUploadJob?.cancel()
        ditfaUploadJob = null
        stopAndroidTimer()
        _androidLiveState.update { it.copy(isListening = false, rmsLevel = 0f, elapsedMs = 0L) }
        audioCaptureEngine.cancelRecording()
        clearPendingChunks(deleteFiles = true)
        audioCaptureEngine.securelyDeleteFile(pendingSourceWavFile)
        pendingSourceWavFile = null
        _lastAudioFilePath.value = null
        _isProcessing.value = false
        viewModelScope.launch {
            speechEngineManager.androidSpeechEngine?.cancel()
            speechEngineManager.voskEngine.cancel()
            speechEngineManager.ditfaEngine.cancel()
        }
        _partialText.value = ""
        _statusLabel.value = "ضبط لغو شد (متن قبلی حفظ شد)"
    }

    private fun appendTranscript(segment: String) {
        val clean = segment.trim()
        if (clean.isEmpty()) return
        val combined = SpeechEngineManager.appendTranscriptSegment(
            existingText = _transcript.value,
            newSegment = clean
        )
        _transcript.value = combined
        recordingBaseTranscript = combined
        savedStateHandle[KEY_TRANSCRIPT] = combined
        _alreadyAttached.value = false
    }

    fun requestClearTranscript() {
        if (_transcript.value.isNotBlank() || _partialText.value.isNotBlank()) {
            _showClearDialog.value = true
        }
    }

    fun dismissClearDialog() {
        _showClearDialog.value = false
    }

    fun confirmClearTranscript() {
        _showClearDialog.value = false
        _transcript.value = ""
        _partialText.value = ""
        recordingBaseTranscript = ""
        _activeDraftId.value = null
        _alreadyAttached.value = false
        savedStateHandle[KEY_TRANSCRIPT] = ""
        savedStateHandle[KEY_DRAFT_ID] = 0L
        _feedback.value = "متن پاک شد."
    }

    fun saveDraft() {
        val text = _transcript.value.trim()
        if (text.isEmpty()) {
            _error.value = "متنی برای ذخیره پیش‌نویس وجود ندارد."
            return
        }
        viewModelScope.launch {
            val prefs = preferencesRepository.preferences.first()
            val today = JalaliDate.today().toCompactIso()
            val activeId = _activeDraftId.value
            // A session already attached to a record must not be turned back into a draft.
            val attached = activeId?.let { clinicalRepository.findRecordByVoiceSessionId(it) }
            if (attached != null && attached.historyNotes == text &&
                attached.patientId == _selectedPatientId.value
            ) {
                _feedback.value = "این متن قبلاً در پرونده بیمار ثبت شده است."
                return@launch
            }
            val existingId = if (attached == null) activeId else null
            val entity = VoiceSessionEntity(
                id = existingId ?: 0L,
                patientId = _selectedPatientId.value,
                engineType = _activeEngineType.value.name,
                mode = VoiceSessionMode.FREE_DICTATION,
                transcriptText = text,
                localAudioPath = _lastAudioFilePath.value?.takeIf { it.endsWith(".enc") },
                durationMs = audioCaptureEngine.state.value.elapsedMs,
                status = VoiceSessionStatus.DRAFT,
                externalProcessingConsented = prefs.onlineAudioConsentGranted &&
                    _activeEngineType.value == SpeechEngineType.DITFA_ONLINE,
                dateJalali = today
            )
            val savedId = if (existingId != null) {
                voiceSessionRepository.updateSession(entity)
                existingId
            } else {
                voiceSessionRepository.addSession(entity)
            }
            _activeDraftId.value = savedId
            savedStateHandle[KEY_DRAFT_ID] = savedId
            _feedback.value = "پیش‌نویس صوتی با موفقیت در پایگاه داده محلی ذخیره شد."
        }
    }

    fun loadDraft(session: VoiceSessionEntity) {
        _transcript.value = session.transcriptText
        recordingBaseTranscript = session.transcriptText
        _activeDraftId.value = session.id
        _selectedPatientId.value = session.patientId
        _lastAudioFilePath.value = session.localAudioPath
        savedStateHandle[KEY_TRANSCRIPT] = session.transcriptText
        savedStateHandle[KEY_DRAFT_ID] = session.id
        savedStateHandle[KEY_PATIENT_ID] = session.patientId ?: 0L
        viewModelScope.launch {
            _alreadyAttached.value = clinicalRepository.findRecordByVoiceSessionId(session.id) != null
        }
        _feedback.value = "پیش‌نویس بازیابی شد."
    }

    fun requestAttachToPatientRecord() {
        if (_transcript.value.isBlank()) {
            _error.value = "ابتدا متن را ضبط یا وارد کنید."
            return
        }
        if (_selectedPatientId.value == null) {
            _error.value = "لطفاً ابتدا بیمار موردنظر را انتخاب کنید."
            return
        }
        _showAttachDialog.value = true
    }

    fun dismissAttachDialog() {
        _showAttachDialog.value = false
    }

    fun confirmAttachDraftToMedicalRecord(onAttached: (Long) -> Unit) {
        _showAttachDialog.value = false
        val patientId = _selectedPatientId.value ?: return
        val rawText = _transcript.value.trim()
        if (rawText.isEmpty()) return

        viewModelScope.launch {
            // Ensure a VoiceSession row exists first
            val prefs = preferencesRepository.preferences.first()
            val today = JalaliDate.today().toCompactIso()
            if (patientRepository.getPatient(patientId) == null) {
                _error.value = "پرونده بیمار انتخاب‌شده دیگر وجود ندارد."
                return@launch
            }
            val previousId = _activeDraftId.value
            val previous = previousId?.let { clinicalRepository.findRecordByVoiceSessionId(it) }
            if (previous != null && previous.historyNotes == rawText && previous.patientId == patientId) {
                _alreadyAttached.value = true
                _error.value = "این یادداشت صوتی قبلاً به پرونده بیمار متصل شده است (جلوگیری از ثبت تکراری)."
                return@launch
            }
            // New text or another patient after an attach gets a new session.
            val sessionId = previousId?.takeIf { previous == null } ?: voiceSessionRepository.addSession(
                VoiceSessionEntity(
                    patientId = patientId,
                    engineType = _activeEngineType.value.name,
                    mode = VoiceSessionMode.FREE_DICTATION,
                    transcriptText = rawText,
                    localAudioPath = _lastAudioFilePath.value?.takeIf { it.endsWith(".enc") },
                    durationMs = audioCaptureEngine.state.value.elapsedMs,
                    status = VoiceSessionStatus.ATTACHED_TO_RECORD,
                    externalProcessingConsented = prefs.onlineAudioConsentGranted &&
                        _activeEngineType.value == SpeechEngineType.DITFA_ONLINE,
                    dateJalali = today
                )
            )

            // Strictly save ONLY as raw draft note — NEVER auto-populate diagnosis or treatment plan!
            clinicalRepository.addRecord(
                MedicalRecordEntity(
                    patientId = patientId,
                    visitDateJalali = today,
                    chiefComplaint = "یادداشت صوتی (پیش‌نویس نیازمند تأیید پزشک)",
                    historyNotes = rawText,
                    physicalExam = "",
                    diagnosis = "",
                    treatmentPlan = "",
                    sourceVoiceSessionId = sessionId
                )
            )
            voiceSessionRepository.updateSession(
                VoiceSessionEntity(
                    id = sessionId,
                    patientId = patientId,
                    engineType = _activeEngineType.value.name,
                    mode = VoiceSessionMode.FREE_DICTATION,
                    transcriptText = rawText,
                    localAudioPath = _lastAudioFilePath.value?.takeIf { it.endsWith(".enc") },
                    durationMs = audioCaptureEngine.state.value.elapsedMs,
                    status = VoiceSessionStatus.ATTACHED_TO_RECORD,
                    externalProcessingConsented = prefs.onlineAudioConsentGranted &&
                        _activeEngineType.value == SpeechEngineType.DITFA_ONLINE,
                    dateJalali = today
                )
            )
            _activeDraftId.value = sessionId
            _alreadyAttached.value = true
            savedStateHandle[KEY_DRAFT_ID] = sessionId
            _feedback.value = "متن خام با موفقیت به‌عنوان یادداشت پیش‌نویس در پرونده بیمار ثبت شد."
            onAttached(patientId)
        }
    }

    fun downloadVoskModel() {
        viewModelScope.launch {
            _error.value = null
            val res = speechEngineManager.voskModelManager.downloadAndInstallModel()
            if (res.isSuccess) {
                _feedback.value = "مدل فارسی Vosk دانلود، بررسی و نصب شد."
                refreshEnginePlan()
            } else {
                _error.value = res.exceptionOrNull()?.message ?: "خطا در دانلود مدل Vosk"
            }
        }
    }

    fun cancelVoskDownload() {
        speechEngineManager.voskModelManager.cancelDownload()
    }

    fun importVoskZip(uri: Uri) {
        viewModelScope.launch {
            _error.value = null
            val res = speechEngineManager.voskModelManager.importModelFromZipUri(uri)
            if (res.isSuccess) {
                _feedback.value = "مدل آفلاین فارسی از فایل ZIP محلی نصب شد."
                refreshEnginePlan()
            } else {
                _error.value = res.exceptionOrNull()?.message ?: "خطا در نصب فایل ZIP"
            }
        }
    }

    fun clearMessages() {
        _feedback.value = null
        _error.value = null
    }

    override fun onCleared() {
        super.onCleared()
        voskObserverJob?.cancel()
        androidObserverJob?.cancel()
        androidRmsJob?.cancel()
        stopAndroidTimer()
        ditfaUploadJob?.cancel()
        ditfaUploadJob = null
        clearPendingChunks(deleteFiles = true)
        audioCaptureEngine.securelyDeleteFile(pendingSourceWavFile)
        pendingSourceWavFile = null
        audioCaptureEngine.release()
        speechEngineManager.androidSpeechEngine?.release()
        speechEngineManager.voskEngine.releaseResources()
    }

    private data class EnginePrivacyMeta(
        val privacyStatus: SpeechPrivacyStatus = SpeechPrivacyStatus.LOCAL_ONLY,
        val persianSupportStatus: PersianSupportStatus = PersianSupportStatus.UNKNOWN,
        val offlineSupportStatus: OfflineSupportStatus = OfflineSupportStatus.UNKNOWN,
        val providerLabel: String? = null
    )

    private data class AndroidLiveBundle(
        val isListening: Boolean = false,
        val elapsedMs: Long = 0L,
        val rmsLevel: Float = 0f
    )

    private data class TextBundle(
        val transcript: String,
        val partial: String,
        val statusLabel: String,
        val isProcessing: Boolean,
        val alreadyAttached: Boolean
    )

    private data class EngineMetaBundle(
        val engine: SpeechEngineType,
        val note: String?,
        val isFallback: Boolean,
        val feedback: String?,
        val error: String?
    )

    private data class ChunkProgressState(
        val pendingCount: Int = 0,
        val completedCount: Int = 0,
        val totalCount: Int = 0
    )

    private data class SelectionBundle(
        val patientId: Long?,
        val draftId: Long?,
        val showClear: Boolean,
        val showAttach: Boolean,
        val wavPath: String?,
        val chunkProgress: ChunkProgressState,
        val privacyMeta: EnginePrivacyMeta,
        val androidLive: AndroidLiveBundle
    )

    private data class DataBundle(
        val patients: List<PatientEntity>,
        val sessions: List<VoiceSessionEntity>,
        val prefs: com.example.core.preferences.UserPreferences,
        val net: NetworkStatus,
        val vosk: VoskModelInstallState
    )

    class Factory(
        private val preselectedPatientId: Long?,
        private val patientRepository: PatientRepository,
        private val clinicalRepository: ClinicalRepository,
        private val voiceSessionRepository: VoiceSessionRepository,
        private val preferencesRepository: AppPreferencesRepository,
        private val networkMonitor: NetworkMonitor,
        private val speechEngineManager: SpeechEngineManager,
        private val audioCaptureEngine: AudioCaptureEngine,
        private val encryptedAudioStore: EncryptedAudioStore? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(
            modelClass: Class<T>,
            extras: androidx.lifecycle.viewmodel.CreationExtras
        ): T {
            val savedStateHandle = extras.createSavedStateHandle()
            return VoiceDictationViewModel(
                savedStateHandle,
                preselectedPatientId,
                patientRepository,
                clinicalRepository,
                voiceSessionRepository,
                preferencesRepository,
                networkMonitor,
                speechEngineManager,
                audioCaptureEngine,
                encryptedAudioStore
            ) as T
        }
    }

    companion object {
        private const val KEY_TRANSCRIPT = "voice_draft_transcript"
        private const val KEY_PATIENT_ID = "voice_selected_patient_id"
        private const val KEY_DRAFT_ID = "voice_active_draft_id"
    }
}
