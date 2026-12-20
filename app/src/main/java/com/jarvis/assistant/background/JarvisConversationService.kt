package com.jarvis.assistant.background

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.agents.core.AgentOrchestrator
import com.jarvis.assistant.agents.core.ToolExecutionRequest
import com.jarvis.assistant.agents.core.ToolExecutionResponse
import com.jarvis.assistant.agents.workers.ContextSynthesizerAgent
import com.jarvis.assistant.agents.workers.MemoryLibrarianAgent
import com.jarvis.assistant.agents.workers.SystemToolExecutorAgent
import com.jarvis.assistant.agents.workers.TaskPlannerAgent
import com.jarvis.assistant.agents.workers.UiControllerAgent
import com.jarvis.assistant.audio.VoskModelManager
import com.jarvis.assistant.data.memory.SessionBridgeManager
import com.jarvis.assistant.util.AppLauncher
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener as VoskRecognitionListener
import org.vosk.android.SpeechService
import com.jarvis.assistant.audio.AudioPlayer
import com.jarvis.assistant.audio.AudioRecorder
import com.jarvis.assistant.automation.command.HinglishNormalizer
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.network.GeminiLiveWebSocket
import com.jarvis.assistant.ui.home.MainActivity
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.util.PromptGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the *entire* Jarvis conversation lifecycle: the microphone, the audio
 * player, the Gemini Live WebSocket, the 120-second inactivity timer, and the
 * wake-word standby listener.
 *
 * This intentionally does NOT live inside the Activity/ViewModel. When the
 * user removes the app from Recents (or the screen turns off), Android
 * destroys the Activity and its ViewModel - if the live session lived there,
 * the conversation would die with it. Because everything here is owned by a
 * foreground service instead, the mic stays on and Jarvis keeps talking
 * normally even with the app closed. The Activity/ViewModel only *observes*
 * this service's state through the companion StateFlows below; they never
 * own the audio pipeline.
 */
class JarvisConversationService : Service() {

    companion object {
        const val ACTION_START_CONVERSATION = "com.jarvis.assistant.START_CONVERSATION"
        const val ACTION_STOP_ALL = "com.jarvis.assistant.STOP_ALL"
        const val ACTION_ENTER_STANDBY = "com.jarvis.assistant.ENTER_STANDBY"
        const val ACTION_START_SCREEN_CAPTURE = "com.jarvis.assistant.START_SCREEN_CAPTURE"
        const val EXTRA_PROJECTION_RESULT_CODE = "extra_projection_result_code"
        const val EXTRA_PROJECTION_RESULT_DATA = "extra_projection_result_data"
        const val EXTRA_REQUEST_SCREEN_VISION = "extra_request_screen_vision"

        private const val CHANNEL_ID = "jarvis_conversation"
        private const val NOTIFICATION_ID = 41
        private const val INACTIVITY_TIMEOUT_MS = 2 * 60 * 1000L // 2 minutes before standby
        private const val POST_NOTIFICATION_STANDBY_TIMEOUT_MS = 10_000L // 10 seconds wait after notification announcement
        private const val STANDBY_COOLDOWN_MS = 1500L
        private const val VOSK_MIN_AVERAGE_CONFIDENCE = 0.80f
        private const val VOSK_MIN_WORD_CONFIDENCE = 0.72f

        @Volatile private var activeInstance: JarvisConversationService? = null
        @Volatile var isUsingOwnCommunicationMode: Boolean = false
            private set

        private val _isSessionOn = MutableStateFlow(false)
        val isSessionOn: StateFlow<Boolean> = _isSessionOn.asStateFlow()

        private val _isStandby = MutableStateFlow(false)
        val isStandby: StateFlow<Boolean> = _isStandby.asStateFlow()

        private val _activePersona = MutableStateFlow(com.jarvis.assistant.data.model.GeminiConstants.DEFAULT_PERSONA)
        val activePersona: StateFlow<String> = _activePersona.asStateFlow()

        private val _conversationState = MutableStateFlow(ConversationState.IDLE)
        val conversationState: StateFlow<ConversationState> = _conversationState.asStateFlow()

        private val _connectionStatus = MutableStateFlow("READY")
        val connectionStatus: StateFlow<String> = _connectionStatus.asStateFlow()

        private val _audioLevel = MutableStateFlow(0f)
        val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

        private val _audioFrequency = MutableStateFlow(com.jarvis.assistant.audio.AudioFrequencyData())
        val audioFrequency: StateFlow<com.jarvis.assistant.audio.AudioFrequencyData> = _audioFrequency.asStateFlow()

        private val _liveUserTranscript = MutableStateFlow("")
        val liveUserTranscript: StateFlow<String> = _liveUserTranscript.asStateFlow()

        private val _liveAssistantResponse = MutableStateFlow("")
        val liveAssistantResponse: StateFlow<String> = _liveAssistantResponse.asStateFlow()

        private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val events: SharedFlow<String> = _events.asSharedFlow()

        /** True once a wake word has just brought the conversation back, for a one-off UI toast. */
        private val _wakeEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val wakeEvents: SharedFlow<Unit> = _wakeEvents.asSharedFlow()

        private val _screenCaptureRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
        val screenCaptureRequests: SharedFlow<Unit> = _screenCaptureRequests.asSharedFlow()

        @Volatile
        private var pendingScreenConsentDeferred: CompletableDeferred<Boolean>? = null

        fun setMicMuted(muted: Boolean) {
            activeInstance?.audioRecorder?.setMuted(muted)
        }

        fun interruptPlayback() {
            activeInstance?.let { service ->
                if (_conversationState.value == ConversationState.SPEAKING || service.audioPlayer?.isPlaying() == true) {
                    Log.i("JarvisService", "Manual interruption: stopping audio playback")
                    service.suppressAudioUntilTurnComplete = true
                    service.suppressAudioSetAtMs = System.currentTimeMillis()
                    service.proactiveSpeechGuardUntilMs = 0L
                    service.activeTurnGeneration.incrementAndGet()
                    service.audioPlayer?.flush()
                    if (_isSessionOn.value) {
                        _conversationState.value = ConversationState.LISTENING
                    }
                }
            }
        }

        val isScreenSharing: StateFlow<Boolean> = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing

        fun elevateToMediaProjection(): Boolean {
            return activeInstance?.elevateToMediaProjection() ?: false
        }

        fun demoteFromMediaProjection() {
            activeInstance?.demoteFromMediaProjection()
        }

        fun startScreenCapture(projection: android.media.projection.MediaProjection, metrics: android.util.DisplayMetrics) {
            com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().startCapture(projection, metrics) { jpegBytes ->
                val instance = activeInstance ?: return@startCapture
                if (instance.canSendVideoFrame()) {
                    instance.liveWebSocket?.sendMediaChunk(jpegBytes)
                }
            }
        }

        fun sendImmediateVideoFrame(jpegBytes: ByteArray) {
            val instance = activeInstance ?: return
            if (instance.canSendVideoFrame()) {
                instance.liveWebSocket?.sendMediaChunk(jpegBytes)
            }
        }

        fun stopScreenCapture() {
            com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().stopCapture()
            activeInstance?.demoteFromMediaProjection()
        }

        fun completeScreenCaptureConsent(granted: Boolean) {
            pendingScreenConsentDeferred?.complete(granted)
            pendingScreenConsentDeferred = null
        }

        fun requestAutoScreenVision(enabled: Boolean): Boolean {
            if (!enabled) {
                activeInstance?.autoVisionTurnedOnTemporarily = false
                stopScreenCapture()
                return true
            }
            if (isScreenSharing.value) return true
            val instance = activeInstance ?: return false
            instance.serviceScope.launch(Dispatchers.Main) {
                requestAutoScreenVisionSuspending(enabled = true)
            }
            return isScreenSharing.value
        }

        suspend fun requestAutoScreenVisionSuspending(enabled: Boolean): Boolean {
            if (!enabled) {
                activeInstance?.autoVisionTurnedOnTemporarily = false
                stopScreenCapture()
                return true
            }
            if (isScreenSharing.value) return true
            val instance = activeInstance ?: return false

            val existing = pendingScreenConsentDeferred
            if (existing != null && existing.isActive) {
                return withTimeoutOrNull(12_000L) { existing.await() } ?: isScreenSharing.value
            }

            val consentDeferred = CompletableDeferred<Boolean>()
            pendingScreenConsentDeferred = consentDeferred

            withContext(Dispatchers.Main) {
                val app = instance.application as? JarvisApp
                val isMainVisible = app?.currentResumedActivity is MainActivity
                if (isMainVisible) {
                    _screenCaptureRequests.tryEmit(Unit)
                } else {
                    try {
                        val launchIntent = Intent(instance, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            putExtra(EXTRA_REQUEST_SCREEN_VISION, true)
                        }
                        instance.startActivity(launchIntent)
                    } catch (e: Exception) {
                        Log.w("JarvisService", "Unable to launch MainActivity for Screen Vision consent: ${e.message}")
                        _screenCaptureRequests.tryEmit(Unit)
                    }
                    _events.emit("Screen Vision consent needed.")
                }
            }

            val granted = withTimeoutOrNull(12_000L) { consentDeferred.await() } ?: false
            if (pendingScreenConsentDeferred === consentDeferred) {
                pendingScreenConsentDeferred = null
            }
            return granted || isScreenSharing.value
        }

        /**
         * Injects a proactive prompt into the Gemini Live session so Jarvis speaks
         * an incoming notification or scheduled reminder aloud in its live voice (never default TTS).
         * If Jarvis is in Standby, wakes the Gemini Live session and speaks once connected.
         */
        fun triggerProactiveVoiceAnnouncement(
            promptForGemini: String,
            fallbackSpokenSummary: String
        ): Boolean {
            val instance = activeInstance ?: return false
            instance.serviceScope.launch(Dispatchers.Main) {
                (instance.application as? JarvisApp)?.voiceVolumeGuard?.ensureComfortableSpeechVolume()
                _events.emit(fallbackSpokenSummary)
                // Always enter 10-second post-notification wait window after reading notification
                instance.isPostNotificationWindow = true
                instance.cancelPostNotificationStandbyTimer()
                if (_isSessionOn.value) {
                    val ws = instance.liveWebSocket
                    if (ws != null && ws.isSessionReady() &&
                        _conversationState.value != ConversationState.SPEAKING &&
                        instance.audioPlayer?.isPlaying() != true
                    ) {
                        instance.proactiveSpeechGuardUntilMs = System.currentTimeMillis() + 500L
                        ws.sendClientContent(promptForGemini)
                    } else {
                        instance.pendingProactivePrompt = promptForGemini
                    }
                } else if (_isStandby.value) {
                    instance.pendingProactivePrompt = promptForGemini
                    instance.exitStandbyListening()
                    instance.beginActiveConversation(wakeTriggered = false)
                }
            }
            return true
        }

        /**
         * Delivers an automatic Morning or Evening Daily Briefing via Gemini Live voice.
         */
        fun deliverProactiveBriefing(period: String, briefingData: String) {
            val instance = activeInstance ?: return
            val label = if (period.equals("morning", ignoreCase = true)) "Morning Briefing" else "Evening Briefing"
            val prompt = "[PROACTIVE $label]: Deliver this live $label warmly, naturally, and concisely (3-5 spoken sentences max) in your active persona's voice. Highlight weather, top schedule items, active goals, and any priority unread alerts:\n$briefingData"
            triggerProactiveVoiceAnnouncement(
                promptForGemini = prompt,
                fallbackSpokenSummary = "$label ready"
            )
        }

        /** True while a foreground instance of this service exists in any mode. */
        fun isServiceRunning(): Boolean = activeInstance != null

        /**
         * Called by [com.jarvis.assistant.automation.phone.JarvisCallManager] when an incoming
         * call from a saved contact starts ringing.
         * Never uses Android default TTS — always announces the caller's name in Jarvis's
         * natural Gemini Live voice (waking from Standby automatically if needed).
         */
        fun wakeOrAnnounceIncomingCall(
            context: Context,
            promptForGemini: String,
            spokenAnnouncement: String
        ) {
            val instance = activeInstance ?: return
            instance.serviceScope.launch(Dispatchers.Main) {
                (instance.application as? JarvisApp)?.voiceVolumeGuard?.ensureComfortableSpeechVolume()
                _events.emit(spokenAnnouncement)
                instance.isPostNotificationWindow = false
                instance.cancelPostNotificationStandbyTimer()
                if (_isSessionOn.value) {
                    val ws = instance.liveWebSocket
                    if (ws != null && ws.isSessionReady()) {
                        instance.audioPlayer?.flush()
                        // Short pre-speech guard only until TTS playback starts; cleared at 0ms when playback ends
                        instance.proactiveSpeechGuardUntilMs = System.currentTimeMillis() + 500L
                        ws.sendClientContent(promptForGemini)
                    } else {
                        instance.pendingProactivePrompt = promptForGemini
                    }
                } else {
                    instance.pendingProactivePrompt = promptForGemini
                    instance.exitStandbyListening()
                    instance.beginActiveConversation(wakeTriggered = false)
                }
            }
        }

        /**
         * Immediately (0ms delay) stops JARVIS from listening/recording and releases the microphone
         * as soon as a phone or WhatsApp call connects, so the call has exclusive access to audio hardware.
         */
        fun pauseForActivePhoneCall() {
            val instance = activeInstance ?: return
            Log.i("JarvisService", "0ms Mic Release: Pausing JARVIS listening immediately for active phone call")
            instance.pendingProactivePrompt = null
            instance.isPostNotificationWindow = false
            instance.cancelPostNotificationStandbyTimer()
            // Synchronous 0ms hardware release on calling thread before dispatching state updates
            try {
                instance.audioRecorder?.stop()
                instance.audioRecorder = null
                instance.audioPlayer?.flush()
                instance.audioPlayer?.release()
                instance.audioPlayer = null
            } catch (e: Exception) {
                Log.w("JarvisService", "Immediate hardware release warning: ${e.message}")
            }
            instance.serviceScope.launch(Dispatchers.Main) {
                instance.stopActiveConversation()
                instance.exitStandbyListening()
                _isSessionOn.value = false
                _isStandby.value = false
                instance.updateNotification()
            }
        }

        /**
         * Resumes Active Mode immediately after an active phone call ends.
         */
        fun resumeActiveAfterPhoneCall(context: Context) {
            val instance = activeInstance ?: return
            instance.serviceScope.launch(Dispatchers.Main) {
                if (!_isSessionOn.value) {
                    Log.i("JarvisService", "Phone call ended — resuming JARVIS Active Mode")
                    instance.exitStandbyListening()
                    instance.beginActiveConversation(wakeTriggered = false)
                }
            }
        }

        /**
         * Kept for backward compatibility; delegates to [resumeActiveAfterPhoneCall] so Jarvis
         * always returns to Active Mode after a call ends.
         */
        fun resumeStandbyAfterPhoneCall(context: Context) {
            resumeActiveAfterPhoneCall(context)
        }

        /**
         * Hot-swaps the active AI persona and voice during a live call (or updates preferences if idle).
         */
        fun switchPersonaLive(
            targetPersona: String,
            announceGreeting: Boolean = true
        ) {
            val normalized = com.jarvis.assistant.data.model.GeminiConstants.normalizePersona(targetPersona)
            val newVoice = com.jarvis.assistant.data.model.GeminiConstants.getVoiceForPersona(normalized)
            val app = JarvisApp.instance
            app.preferences.personality = normalized
            app.preferences.voice = newVoice
            _activePersona.value = normalized

            val instance = activeInstance ?: return
            instance.serviceScope.launch(Dispatchers.Main) {
                instance.updateNotification()
                val displayName = com.jarvis.assistant.data.model.GeminiConstants.getDisplayNameForPersona(normalized)
                _events.emit("Switched to $displayName ($newVoice)")
                if (_isSessionOn.value) {
                    instance.hotSwapPersonaSession(normalized, announceGreeting)
                }
            }
        }

        /**
         * Hot-reloads active WebSocket session when user edits API key, AI model, or user name
         * in Settings while a live conversation is running.
         */
        fun reloadActiveSessionConfig() {
            val instance = activeInstance ?: return
            val app = instance.application as? JarvisApp ?: return
            val preferences = app.preferences
            _activePersona.value = com.jarvis.assistant.data.model.GeminiConstants.normalizePersona(preferences.personality)
            instance.serviceScope.launch(Dispatchers.Main) {
                instance.updateNotification()
                if (!_isSessionOn.value) return@launch
                val apiKey = preferences.apiKey.trim()
                if (apiKey.isBlank()) {
                    _events.emit("API key removed — stopping active session.")
                    instance.enterStandby(announce = false)
                    return@launch
                }
                Log.i("JarvisService", "Reloading active live session config (model=${preferences.aiModel}, persona=${_activePersona.value})")
                instance.isTurnCompletedByServer = false
                instance.suppressAudioUntilTurnComplete = false
                instance.activeTurnGeneration.incrementAndGet()
                instance.gateOpenedInCurrentUtterance = false
                instance.audioPlayer?.flush()
                instance.clearTurnTranscripts()
                _liveUserTranscript.value = ""
                _liveAssistantResponse.value = ""
                instance.hasExecutedCommandInCurrentTurn = false
                instance.connectLiveWebSocketForCurrentPersona(app, preferences, apiKey)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bridgeSaveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var autoVisionTurnedOnTemporarily = false
    @Volatile
    private var lastNonShutdownBridgeSavedAtMs = 0L
    private val shutdownBridgeSaved = AtomicBoolean(false)
    @Volatile
    private var inFlightShutdownBridge: Deferred<Unit>? = null
    @Volatile
    private var lastStatusAnnouncedAtMs = 0L

    private val agentOrchestrator: AgentOrchestrator by lazy { buildAgentOrchestrator() }

    private fun buildAgentOrchestrator(): AgentOrchestrator {
        val app = application as JarvisApp
        val systemToolAgent = SystemToolExecutorAgent(
            context = this,
            app = app,
            onFlushAudio = { audioPlayer?.flush() },
            onMinimizeToHome = { minimizeToHomeScreen() },
            onEnterStandby = { enterStandby(announce = false) },
            onEmitEvent = { msg -> _events.emit(msg) },
            onSwitchPersona = { persona -> switchPersonaLive(persona, announceGreeting = true) }
        )
        val plannerAgent = TaskPlannerAgent.fromPreferences(app.preferences, this)
        val uiAgent = UiControllerAgent(
            visualOrchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance(),
            screenCaptureManager = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance(),
            apiKeyProvider = { app.preferences.apiKey.trim() },
            customGatewayUrlProvider = { app.preferences.customGatewayUrl.trim() },
            visionModelsProvider = { app.preferences.getDiscoveredDeepBrainModels() },
            openAppExecutor = { appName ->
                when (val openRes = AppLauncher.openAppResult(this, appName, null)) {
                    is AppLauncher.OpenAppResult.Success -> true to "Opened ${openRes.app.label}."
                    is AppLauncher.OpenAppResult.MultipleFound -> {
                        val names = openRes.matches.mapIndexed { idx, info -> "${idx + 1}. ${info.label}" }.joinToString(", ")
                        false to "Multiple apps found for '$appName': $names"
                    }
                    is AppLauncher.OpenAppResult.NotFound -> false to "App '${openRes.appName}' was not found on this device."
                    is AppLauncher.OpenAppResult.Failure -> false to "Failed to open $appName."
                }
            },
            openUrlExecutor = { url ->
                val deepLink = AppLauncher.resolveMainstreamDeepLink(url)
                if (deepLink != null && AppLauncher.openDeepLink(this, deepLink.primaryUri, deepLink.fallbackPackage, deepLink.fallbackWebUrl)) {
                    "Opened ${deepLink.description}."
                } else {
                    app.phoneControlManager.openUrl(url)
                }
            },
            searchWebExecutor = { q -> app.phoneControlManager.searchWeb(q) },
            toggleScreenVisionExecutor = { enabled -> requestAutoScreenVision(enabled) },
            systemToolFallback = { step -> systemToolAgent.executePlannedSystemStep(step) }
        )
        val memoryAgent = MemoryLibrarianAgent(app.memoryRepository, app.memoryManager)
        val synthesizerAgent = ContextSynthesizerAgent(
            personalityProvider = { app.preferences.personality },
            userNameProvider = { app.preferences.userName }
        )
        val autoVisionDelegate = object : AgentOrchestrator.AutoVisionDelegate {
            override fun isScreenVisionActive(): Boolean = isScreenSharing.value

            override fun isContinuousProactiveMode(): Boolean {
                return try {
                    app.preferences.isProactiveScreenVisionEnabled
                } catch (_: Exception) {
                    false
                }
            }

            override suspend fun ensureScreenVisionOn(reason: String): Boolean {
                if (isScreenSharing.value) return true
                Log.i("JarvisService", "Auto Screen Vision ON requested: $reason")
                val enabled = requestAutoScreenVisionSuspending(true)
                if (enabled) {
                    autoVisionTurnedOnTemporarily = true
                }
                return enabled
            }

            override suspend fun turnOffAutoScreenVisionIfTemporary() {
                if (autoVisionTurnedOnTemporarily && !isContinuousProactiveMode()) {
                    autoVisionTurnedOnTemporarily = false
                    stopScreenCapture()
                    Log.i("JarvisService", "Auto Screen Vision turned OFF cleanly after task completion")
                }
            }

            override suspend fun forceTurnOffScreenVision() {
                autoVisionTurnedOnTemporarily = false
                stopScreenCapture()
                Log.i("JarvisService", "Screen Vision turned OFF by explicit request")
            }
        }
        return AgentOrchestrator(
            taskContextStack = app.taskContextStack,
            plannerDelegate = plannerAgent,
            uiStepDelegate = uiAgent,
            systemToolDelegate = systemToolAgent,
            memoryDelegate = memoryAgent,
            autoVisionDelegate = autoVisionDelegate,
            synthesizerDelegate = synthesizerAgent,
            commandFastPathExecutor = { cmd, _ -> app.commandExecutor.execute(cmd) },
            backgroundTaskUpdateListener = { result ->
                // Reuse existing pendingProactivePrompt queue via announce() so active speech isn't cut off mid-sentence
                announce(result.spokenBrief)
            }
        )
    }

    // --- Active-conversation components ---
    private var audioRecorder: AudioRecorder? = null
    private var audioPlayer: AudioPlayer? = null
    private var liveWebSocket: GeminiLiveWebSocket? = null
    private var connectWebSocketJob: Job? = null
    private var inactivityJob: Job? = null
    private val transcriptLock = Any()
    private val currentTurnAssistantText = StringBuilder()
    private val currentTurnUserText = StringBuilder()

    private fun clearTurnTranscripts() {
        synchronized(transcriptLock) {
            currentTurnAssistantText.clear()
            currentTurnUserText.clear()
        }
    }

    private fun appendAssistantTranscript(chunk: String): String = synchronized(transcriptLock) {
        currentTurnAssistantText.append(chunk)
        currentTurnAssistantText.toString()
    }

    private fun clearAssistantTranscript() {
        synchronized(transcriptLock) {
            currentTurnAssistantText.clear()
        }
    }

    private fun appendUserTranscriptWord(word: String): String = synchronized(transcriptLock) {
        if (currentTurnUserText.isNotEmpty() && !currentTurnUserText.endsWith(" ")) {
            currentTurnUserText.append(" ")
        }
        currentTurnUserText.append(word)
        currentTurnUserText.toString()
    }

    private fun clearUserTranscript() {
        synchronized(transcriptLock) {
            currentTurnUserText.clear()
        }
    }

    private fun snapshotTurnTranscripts(): Pair<String, String> = synchronized(transcriptLock) {
        currentTurnUserText.toString() to currentTurnAssistantText.toString()
    }

    private fun getUserTranscriptSnapshot(): String = synchronized(transcriptLock) {
        currentTurnUserText.toString()
    }

    @Volatile
    private var lastUserSpeechDetectedTime = 0L
    private var utteranceStartTimeMs = 0L
    @Volatile
    private var lastPlaybackEndTime = 0L
    private var hasSpeechInCurrentUtterance = false
    private var hasSignalledUtteranceEnd = false
    private var consecutiveVoicedFrames = 0
    private var totalVoicedFramesInCurrentUtterance = 0
    private var ambientNoiseFloor = 0.025f
    private var thinkingTimeoutJob: Job? = null
    @Volatile
    private var suppressAudioUntilTurnComplete = false
    @Volatile
    private var suppressAudioSetAtMs = 0L
    private val activeTurnGeneration = AtomicLong(0)
    private var gateOpenedInCurrentUtterance = false
    private val activeToolCalls = AtomicInteger(0)
    @Volatile
    private var proactiveSpeechGuardUntilMs = 0L
    private var previousAudioMode: Int? = null
    private var previousSpeakerphoneOn: Boolean? = null

    private fun enterCommunicationAudioMode() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (am.mode == AudioManager.MODE_IN_CALL) {
            Log.i("JarvisService", "Skipping MODE_IN_COMMUNICATION setup because cellular call is active")
            return
        }
        try {
            if (!isUsingOwnCommunicationMode && previousAudioMode == null) {
                previousAudioMode = am.mode
                @Suppress("DEPRECATION")
                previousSpeakerphoneOn = am.isSpeakerphoneOn
            }
            isUsingOwnCommunicationMode = true
            if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
            }
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val hasExternalHeadset = outputs.any { dev ->
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
            if (!hasExternalHeadset) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val speaker = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speaker != null) {
                        am.setCommunicationDevice(speaker)
                    }
                }
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
            Log.i("JarvisService", "Entered MODE_IN_COMMUNICATION for hardware AEC (externalHeadset=$hasExternalHeadset)")
        } catch (e: Exception) {
            Log.w("JarvisService", "Failed to configure MODE_IN_COMMUNICATION: ${e.message}")
        }
    }

    private fun restoreNormalAudioMode() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        try {
            if (am != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try {
                        am.clearCommunicationDevice()
                    } catch (_: Exception) {}
                }
                val prevSpeaker = previousSpeakerphoneOn
                if (prevSpeaker != null) {
                    try {
                        @Suppress("DEPRECATION")
                        am.isSpeakerphoneOn = prevSpeaker
                    } catch (_: Exception) {}
                }
                val targetMode = previousAudioMode ?: AudioManager.MODE_NORMAL
                if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    am.mode = if (targetMode == AudioManager.MODE_IN_COMMUNICATION) AudioManager.MODE_NORMAL else targetMode
                }
            }
        } catch (e: Exception) {
            Log.w("JarvisService", "Failed to restore audio mode: ${e.message}")
        } finally {
            previousAudioMode = null
            previousSpeakerphoneOn = null
            isUsingOwnCommunicationMode = false
        }
    }

    /**
     * Determines whether a video frame can be sent to Gemini Live.
     * Under Gemini Live's native full-duplex multimodal streaming architecture, video frames stream
     * continuously even while the assistant speaks or listens so it can react proactively to live
     * on-screen changes, alerts, or transitions.
     */
    fun canSendVideoFrame(): Boolean {
        val ws = liveWebSocket ?: return false
        if (!ws.isSessionReady()) return false

        val proactiveVision = try {
            (application as JarvisApp).preferences.isProactiveScreenVisionEnabled
        } catch (_: Exception) {
            true
        }
        if (!proactiveVision && (_conversationState.value == ConversationState.SPEAKING || audioPlayer?.isPlaying() == true)) {
            return false
        }

        return true
    }

    // --- Standby / wake-word components (Pure Vosk) ---
    private var voskSpeechService: SpeechService? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var standbyActivatedTime = 0L
    @Volatile
    private var isPendingWakeGreeting = false
    @Volatile
    private var pendingProactivePrompt: String? = null
    @Volatile
    private var isPostNotificationWindow = false
    private var postNotificationStandbyJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        val initialPersona = (application as? JarvisApp)?.preferences?.personality
        _activePersona.value = com.jarvis.assistant.data.model.GeminiConstants.normalizePersona(initialPersona)
        createChannel()
    }

    private fun ensureMicrophoneForegroundService() {
        val notification = buildNotification()
        var combinedTypes = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q &&
            com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value) {
            combinedTypes = combinedTypes or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            try {
                startForeground(NOTIFICATION_ID, notification, combinedTypes)
                Log.d("JarvisService", "startForeground elevated to types=$combinedTypes")
            } catch (e: Exception) {
                Log.w("JarvisService", "startForeground with combined types failed: ${e.message}")
                try {
                    startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } catch (_: Exception) {
                    try {
                        startForeground(NOTIFICATION_ID, notification)
                    } catch (_: Exception) {}
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    fun elevateToMediaProjection(): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val notification = buildNotification()
            val types = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            return try {
                startForeground(NOTIFICATION_ID, notification, types)
                Log.i("JarvisService", "Foreground service elevated to include MEDIA_PROJECTION")
                true
            } catch (e: Exception) {
                Log.w("JarvisService", "Failed to elevate to MEDIA_PROJECTION: ${e.message}")
                false
            }
        }
        return true
    }

    fun demoteFromMediaProjection() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val notification = buildNotification()
            val types = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            try {
                startForeground(NOTIFICATION_ID, notification, types)
                Log.i("JarvisService", "Foreground service demoted from MEDIA_PROJECTION")
            } catch (e: Exception) {
                Log.w("JarvisService", "Failed to demote from MEDIA_PROJECTION: ${e.message}")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val includeProjection = intent?.action == ACTION_START_SCREEN_CAPTURE
        if (includeProjection) {
            elevateToMediaProjection()
        } else {
            ensureMicrophoneForegroundService()
        }
        acquireWakeLock()

        when (intent?.action) {
            ACTION_START_CONVERSATION -> {
                com.jarvis.assistant.audio.JarvisSoundEffects.playWakeSound()
                beginActiveConversation()
            }
            ACTION_START_SCREEN_CAPTURE -> {
                val resultCode = intent.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, android.app.Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_PROJECTION_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_PROJECTION_RESULT_DATA)
                }
                if (resultCode == android.app.Activity.RESULT_OK && resultData != null) {
                    try {
                        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
                        val projection = mpm.getMediaProjection(resultCode, resultData)
                        if (projection != null) {
                            startScreenCapture(projection, resources.displayMetrics)
                            serviceScope.launch { _events.emit("JARVIS Screen Vision Active") }
                        } else {
                            demoteFromMediaProjection()
                        }
                    } catch (e: Exception) {
                        Log.e("JarvisService", "Failed ACTION_START_SCREEN_CAPTURE: ${e.message}", e)
                        demoteFromMediaProjection()
                        serviceScope.launch { _events.emit("Screen capture failed: ${e.message}") }
                    }
                }
                if (!_isSessionOn.value && !_isStandby.value) {
                    enterStandby(announce = false)
                }
            }
            ACTION_ENTER_STANDBY -> enterStandby(announce = false)
            ACTION_STOP_ALL -> {
                fullStop()
                return START_NOT_STICKY
            }
            else -> {
                // System restarted service or restarted after recents removal
                if (!_isSessionOn.value && !_isStandby.value) {
                    enterStandby(announce = false)
                }
            }
        }
        return START_STICKY
    }

    // ---------------------------------------------------------------------
    // Active conversation
    // ---------------------------------------------------------------------

    private fun beginActiveConversation(wakeTriggered: Boolean = false) {
        if (_isSessionOn.value) return
        exitStandbyListening()
        isPendingWakeGreeting = wakeTriggered

        val app = application as JarvisApp
        val preferences = app.preferences
        val apiKey = preferences.apiKey.trim()
        if (apiKey.isBlank()) {
            serviceScope.launch { _events.emit("Please configure your Gemini API Key in Settings first.") }
            fullStop()
            return
        }

        if (!PermissionHelper.hasRecordAudioPermission(this)) {
            serviceScope.launch { _events.emit("Please allow Microphone permission to talk to Jarvis.") }
            fullStop()
            return
        }

        // Switch to communication audio mode for hardware AEC before normalizing voice volume
        enterCommunicationAudioMode()
        app.voiceVolumeGuard.ensureComfortableSpeechVolume()
        acquireActiveWifiLock()

        _isSessionOn.value = true
        _isStandby.value = false
        _activePersona.value = com.jarvis.assistant.data.model.GeminiConstants.normalizePersona(preferences.personality)
        lastUserSpeechDetectedTime = System.currentTimeMillis()
        hasSpeechInCurrentUtterance = false
        hasSignalledUtteranceEnd = false
        gateOpenedInCurrentUtterance = false
        suppressAudioUntilTurnComplete = false
        activeTurnGeneration.incrementAndGet()
        clearTurnTranscripts()
        startInactivityTimer()
        _conversationState.value = ConversationState.IDLE
        updateNotification()

        audioPlayer = AudioPlayer(
            onPlaybackStateChanged = { isPlaying ->
                if (isPlaying) {
                    _conversationState.value = ConversationState.SPEAKING
                } else {
                    val nowMs = System.currentTimeMillis()
                    lastPlaybackEndTime = nowMs
                    lastUserSpeechDetectedTime = nowMs
                    // Immediately release any proactive speech guard as soon as assistant finishes speaking
                    // so incoming call commands ("Uthao call", "Call cut karo") are heard with 0 delay!
                    proactiveSpeechGuardUntilMs = 0L
                    val noToolsRunning = activeToolCalls.get() == 0
                    if (isTurnCompletedByServer && noToolsRunning) {
                        finalizeTurn()
                    }
                    if (_isSessionOn.value && noToolsRunning) {
                        _conversationState.value = ConversationState.IDLE
                    }
                }
            },
            onPlaybackAmplitude = { amp ->
                if (_conversationState.value == ConversationState.SPEAKING) {
                    _audioLevel.value = amp
                    _audioFrequency.value = com.jarvis.assistant.audio.AudioFrequencyData(
                        amplitude = amp,
                        pitchHz = 180f,
                        bass = (amp * 0.7f).coerceIn(0f, 1f),
                        mid = (amp * 0.9f).coerceIn(0f, 1f),
                        high = (amp * 0.4f).coerceIn(0f, 1f)
                    )
                }
            }
        ).apply { start() }

        connectLiveWebSocketForCurrentPersona(app, preferences, apiKey)
        startAudioRecorder(app, preferences)
    }

    private fun connectLiveWebSocketForCurrentPersona(
        app: JarvisApp,
        preferences: com.jarvis.assistant.data.preferences.AppPreferences,
        apiKey: String
    ) {
        connectWebSocketJob?.cancel()
        connectWebSocketJob = serviceScope.launch(Dispatchers.IO) {
            val memoryContext = app.memoryManager.getSystemPromptContext() +
                "\n" + app.taskContextStack.buildPromptContext()
            val favSong = app.memoryManager.resolveSongQuery("my favorite song")
            val activePersona = com.jarvis.assistant.data.model.GeminiConstants.normalizePersona(preferences.personality)
            val activeVoice = com.jarvis.assistant.data.model.GeminiConstants.getVoiceForPersona(activePersona)
            val systemPrompt = PromptGenerator.generateSystemPrompt(
                personality = activePersona,
                userName = preferences.userName,
                memoryContext = memoryContext,
                favoriteSong = favSong,
                userBirthday = preferences.userBirthday,
                isScreenSharing = isScreenSharing.value,
                isAccessibilityEnabled = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.isRunning()
            )

            val failoverChain = preferences.resolveOrderedFailoverModels()
            val gatewayUrl = preferences.customGatewayUrl

            // Non-blocking refresh of live /v1beta/models cache if stale (> 6 hours) so Auto-Best stays up to date
            val cacheAgeMs = System.currentTimeMillis() - preferences.lastDiscoveryTimestampMs
            if (preferences.getDiscoveredLiveModels().isEmpty() || cacheAgeMs > 6 * 60 * 60 * 1000L) {
                serviceScope.launch(Dispatchers.IO) {
                    val discovery = com.jarvis.assistant.network.LiveModelDiscoveryClient.discoverModels(apiKey, gatewayUrl)
                    if (discovery.success && discovery.liveVoiceModels.isNotEmpty()) {
                        preferences.setDiscoveredLiveModels(discovery.liveVoiceModels)
                        if (discovery.deepBrainModels.isNotEmpty()) {
                            preferences.setDiscoveredDeepBrainModels(discovery.deepBrainModels)
                        }
                        preferences.lastPingMs = discovery.latencyMs.toInt()
                    }
                }
            }

            withContext(Dispatchers.Main) {
                if (!isActive || !_isSessionOn.value) return@withContext
                try {
                    liveWebSocket?.disconnect(emitOffline = false)
                } catch (_: Exception) {}
                liveWebSocket = GeminiLiveWebSocket(
                    apiKey = apiKey,
                    model = preferences.aiModel,
                    voiceName = activeVoice,
                    systemPrompt = systemPrompt,
                    fallbackModels = failoverChain,
                    customGatewayUrl = gatewayUrl,
                    listener = object : GeminiLiveWebSocket.Listener {
                        override fun onActiveModelVerified(
                            modelName: String,
                            setupTier: GeminiLiveWebSocket.SetupTier
                        ) {
                            preferences.lastVerifiedModel = modelName
                            Log.i("JarvisService", "Active Live Engine verified: $modelName (tier=$setupTier)")
                        }

                        override fun onBeforeSessionRenewal() {
                            serviceScope.launch(Dispatchers.IO) {
                                saveSessionBridgeSnapshot(SessionBridgeManager.TRIGGER_RENEWAL)
                                val refreshedContext = app.memoryManager.getSystemPromptContext() +
                                    "\n" + app.taskContextStack.buildPromptContext()
                                val refreshedPersona = com.jarvis.assistant.data.model.GeminiConstants.normalizePersona(preferences.personality)
                                val refreshedFavSong = app.memoryManager.resolveSongQuery("my favorite song")
                                val freshPrompt = PromptGenerator.generateSystemPrompt(
                                    personality = refreshedPersona,
                                    userName = preferences.userName,
                                    memoryContext = refreshedContext,
                                    favoriteSong = refreshedFavSong,
                                    userBirthday = preferences.userBirthday,
                                    isScreenSharing = isScreenSharing.value,
                                    isAccessibilityEnabled = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.isRunning()
                                )
                                liveWebSocket?.updateSystemPrompt(freshPrompt)
                            }
                        }

                        override fun onConnectionStateChanged(status: String) {
                            _connectionStatus.value = status
                            if (status == "LIVE") {
                                if (_conversationState.value != ConversationState.SPEAKING && _conversationState.value != ConversationState.THINKING) {
                                    _conversationState.value = ConversationState.IDLE
                                }
                                val proactivePrompt = pendingProactivePrompt
                                if (!proactivePrompt.isNullOrBlank()) {
                                    pendingProactivePrompt = null
                                    proactiveSpeechGuardUntilMs = System.currentTimeMillis() + 500L
                                    liveWebSocket?.sendClientContent(proactivePrompt)
                                } else if (isPendingWakeGreeting) {
                                    isPendingWakeGreeting = false
                                    if (!hasSpeechInCurrentUtterance) {
                                        liveWebSocket?.sendClientContent(
                                            "[WAKE GREETING] User just woke you ($activePersona). Reply in 2 to 5 words max with subtle persona warmth and zero filler."
                                        )
                                    }
                                }
                            }
                        }

                        override fun onAudioDataReceived(pcmData: ByteArray) {
                            thinkingTimeoutJob?.cancel()
                            thinkingTimeoutJob = null
                            // Once actual audio starts arriving, AudioPlayer state governs mic gating,
                            // so clear the pre-speech timeout guard to avoid blocking post-speech commands.
                            proactiveSpeechGuardUntilMs = 0L
                            if (suppressAudioUntilTurnComplete) {
                                // Safety expiry: never swallow a genuinely new turn if server skipped an explicit interrupted frame
                                if (System.currentTimeMillis() - suppressAudioSetAtMs < 1_600L) {
                                    return
                                }
                                suppressAudioUntilTurnComplete = false
                            }
                            _conversationState.value = ConversationState.SPEAKING
                            audioPlayer?.enqueueAudio(pcmData)
                        }

                        override fun onAssistantTextReceived(textChunk: String) {
                            if (textChunk.isEmpty()) return
                            thinkingTimeoutJob?.cancel()
                            thinkingTimeoutJob = null
                            suppressAudioUntilTurnComplete = false
                            val fullAssistantText = appendAssistantTranscript(textChunk)
                            _liveAssistantResponse.value = fullAssistantText.trim()
                            val assistantText = fullAssistantText.lowercase(Locale.ROOT)
                            Log.d("JarvisService", "Assistant text so far: '$assistantText'")
                        }

                        override fun onUserTextReceived(textChunk: String) {
                            lastUserSpeechDetectedTime = System.currentTimeMillis()
                            isTurnCompletedByServer = false
                            suppressAudioUntilTurnComplete = false
                            val trimmed = textChunk.trim()
                            val fullUserText = if (trimmed.isNotEmpty()) {
                                // User responded during the 10s post-notification window -> keep session active!
                                isPostNotificationWindow = false
                                cancelPostNotificationStandbyTimer()
                                val updated = appendUserTranscriptWord(trimmed)
                                _liveUserTranscript.value = updated.trim()
                                if (_conversationState.value == ConversationState.IDLE) {
                                    _conversationState.value = ConversationState.LISTENING
                                }
                                updated
                            } else {
                                getUserTranscriptSnapshot()
                            }
                            // Normalize ONLY for local command/safety/intent checks; preserve raw fullUserText for UI, LLM, & memory
                            val normalizedUserText = HinglishNormalizer.normalizeForCommand(fullUserText).lowercase(Locale.ROOT)

                            // Concurrent background task control: ONLY explicit stop/cancel words interrupt the task;
                            // regular conversation continues naturally! Status queries read ActiveTaskStatus instantly.
                            if (agentOrchestrator.isTaskRunning()) {
                                if (AgentOrchestrator.isCancelTaskIntent(normalizedUserText)) {
                                    serviceScope.launch(Dispatchers.IO) {
                                        val cancelled = agentOrchestrator.cancelActiveTask("User said: $trimmed")
                                        if (cancelled) {
                                            announce("Background task cancel kar diya hai.")
                                        }
                                    }
                                } else if (AgentOrchestrator.isStatusQueryIntent(normalizedUserText)) {
                                    val now = System.currentTimeMillis()
                                    if (now - lastStatusAnnouncedAtMs > 2500L) {
                                        lastStatusAnnouncedAtMs = now
                                        announce(agentOrchestrator.getActiveTaskStatusBrief())
                                    }
                                }
                            }

                            // Only consume verbal confirmation when a payment/risk confirmation is actually pending
                            if (com.jarvis.assistant.automation.safety.ExecutionSafetyGate.hasPendingConfirmation()) {
                                com.jarvis.assistant.automation.safety.ExecutionSafetyGate.consumeMatchingConfirmation(normalizedUserText)
                            }

                            // Priority 1: Immediate Incoming Call Voice Command Execution while phone is ringing
                            // Note: Only fire single-intent commands (AnswerIncomingCall / ConfirmCallRejectChannel)
                            // on partial chunks. Do NOT fire RejectIncomingCall or RejectCallWithMessage mid-sentence
                            // because the user may still be dictating a custom reply message ("...ki main abhi busy hoon").
                            if (!hasExecutedCommandInCurrentTurn &&
                                (app.callManager.hasRingingCall() || app.callManager.hasPendingRejectChannelChoice())
                            ) {
                                val parsedCallCmd = com.jarvis.assistant.automation.command.CommandParser.parse(
                                    input = normalizedUserText,
                                    hasIncomingCall = app.callManager.hasRingingCall(),
                                    isAwaitingCallRejectChannel = app.callManager.hasPendingRejectChannelChoice()
                                ).command
                                if (parsedCallCmd is com.jarvis.assistant.automation.command.JarvisCommand.AnswerIncomingCall ||
                                    parsedCallCmd is com.jarvis.assistant.automation.command.JarvisCommand.ConfirmCallRejectChannel
                                ) {
                                    Log.i("JarvisService", "Immediate ringing call command detected in user speech: $parsedCallCmd")
                                    executeDetectedCommand(parsedCallCmd, fullUserText)
                                    return
                                }
                            }

                            if (isExplicitHomeScreenCommand(normalizedUserText)) {
                                val now = System.currentTimeMillis()
                                if (now - lastHomeScreenCommandTime > 3000L) {
                                    lastHomeScreenCommandTime = now
                                    Log.i("JarvisService", "Detected explicit Home Screen command in user speech: '$normalizedUserText' (keeping Jarvis active)")
                                    app.phoneControlManager.goToHomeScreen()
                                }
                            } else if (isExplicitStandbyCommand(normalizedUserText)) {
                                Log.i("JarvisService", "Detected explicit background / standby command in user speech: '$normalizedUserText'")
                                minimizeToHomeScreen()
                                enterStandby(announce = true)
                                return
                            }
                        }

                        override fun onInterrupted() {
                            thinkingTimeoutJob?.cancel()
                            thinkingTimeoutJob = null
                            proactiveSpeechGuardUntilMs = 0L
                            isTurnCompletedByServer = false
                            suppressAudioUntilTurnComplete = false
                            activeTurnGeneration.incrementAndGet()
                            gateOpenedInCurrentUtterance = false
                            audioPlayer?.flush()
                            clearAssistantTranscript()
                            _liveAssistantResponse.value = ""
                            hasExecutedCommandInCurrentTurn = false
                            lastHandledCommandText = ""

                            val userActivelySpeaking = hasSpeechInCurrentUtterance &&
                                (System.currentTimeMillis() - lastUserSpeechDetectedTime < 800L)
                            if (!userActivelySpeaking) {
                                clearUserTranscript()
                                _liveUserTranscript.value = ""
                                hasSpeechInCurrentUtterance = false
                                hasSignalledUtteranceEnd = false
                                consecutiveVoicedFrames = 0
                                totalVoicedFramesInCurrentUtterance = 0
                                _conversationState.value = ConversationState.IDLE
                            } else {
                                _conversationState.value = ConversationState.LISTENING
                            }
                        }

                        override fun onTurnCompleted() {
                            thinkingTimeoutJob?.cancel()
                            thinkingTimeoutJob = null
                            proactiveSpeechGuardUntilMs = 0L
                            suppressAudioUntilTurnComplete = false
                            hasSpeechInCurrentUtterance = false
                            hasSignalledUtteranceEnd = false
                            consecutiveVoicedFrames = 0
                            totalVoicedFramesInCurrentUtterance = 0
                            if (_conversationState.value == ConversationState.THINKING &&
                                (audioPlayer == null || !audioPlayer!!.isPlaying()) &&
                                activeToolCalls.get() == 0
                            ) {
                                _conversationState.value = ConversationState.IDLE
                            }
                            val (rawUserSnapshot, rawAssistantSnapshot) = snapshotTurnTranscripts()
                            val userUtterance = rawUserSnapshot.trim()
                            val assistantText = rawAssistantSnapshot.lowercase(Locale.ROOT)
                            val isAskingOrRefusing = assistantText.contains("?") ||
                                assistantText.contains("not understand") ||
                                assistantText.contains("didn't understand") ||
                                assistantText.contains("don't understand") ||
                                assistantText.contains("couldn't understand") ||
                                assistantText.contains("sorry, i can't") ||
                                assistantText.contains("cannot") ||
                                assistantText.contains("can't") ||
                                assistantText.contains("nahi kar") ||
                                assistantText.contains("i'm not sure") ||
                                assistantText.contains("which") ||
                                assistantText.contains("kaun") ||
                                assistantText.contains("kis ") ||
                                assistantText.contains("kisko") ||
                                assistantText.contains("batao") ||
                                assistantText.contains("multiple") ||
                                assistantText.contains("please clarify") ||
                                assistantText.contains("confirm")

                            // Run deterministic user-speech command fallback only if Gemini Live did NOT invoke a tool,
                            // no tool calls are in flight, and assistant is not already asking for clarification.
                            val hasCallContext = app.callManager.hasRecentCallContext()
                            if (!hasExecutedCommandInCurrentTurn && activeToolCalls.get() == 0 && (!isAskingOrRefusing || hasCallContext)) {
                                checkAndExecuteCommand(userUtterance)
                            }

                            isTurnCompletedByServer = true
                            audioPlayer?.notifyTurnComplete()
                            if ((audioPlayer == null || !audioPlayer!!.isPlaying()) && activeToolCalls.get() == 0) {
                                finalizeTurn()
                            }
                        }

                        override fun onError(message: String) {
                            serviceScope.launch { _events.emit(message) }
                        }

                        override fun onToolCall(callId: String, name: String, args: JSONObject) {
                            thinkingTimeoutJob?.cancel()
                            thinkingTimeoutJob = null
                            val callGeneration = activeTurnGeneration.get()
                            serviceScope.launch(Dispatchers.IO) {
                                activeToolCalls.incrementAndGet()
                                isTurnCompletedByServer = false
                                try {
                                    val app = application as? JarvisApp ?: return@launch
                                    val alreadyExecutedInTurn = hasExecutedCommandInCurrentTurn
                                    if (name != "extract_fact" && callGeneration != activeTurnGeneration.get()) {
                                        val cancelledResult = JSONObject().apply {
                                            put("success", false)
                                            put("message", "Tool call cancelled because the user interrupted.")
                                        }
                                        liveWebSocket?.sendToolResponse(callId, name, cancelledResult)
                                        return@launch
                                    }
                                    if (name != "extract_fact") {
                                        hasExecutedCommandInCurrentTurn = true
                                    }

                                    Log.i("JarvisService", "Routing native toolCall via AgentOrchestrator: $name with args: $args")

                                    if (name == "manage_incoming_call" && alreadyExecutedInTurn) {
                                        Log.i("JarvisService", "Skipping duplicate manage_incoming_call toolCall — already executed in current turn")
                                        val dupResult = JSONObject().apply {
                                            put("success", true)
                                            put("message", "Incoming call action already executed.")
                                        }
                                        liveWebSocket?.sendToolResponse(callId, name, dupResult)
                                        return@launch
                                    }

                                    if (name == "switch_persona") {
                                        val rawTarget = args.optString("target_persona", com.jarvis.assistant.data.model.GeminiConstants.DEFAULT_PERSONA).trim()
                                        val normalized = com.jarvis.assistant.data.model.GeminiConstants.normalizePersona(rawTarget)
                                        val newVoice = com.jarvis.assistant.data.model.GeminiConstants.getVoiceForPersona(normalized)
                                        val switchResult = JSONObject().apply {
                                            put("success", true)
                                            put("switched_to", normalized)
                                            put("voice", newVoice)
                                            put("message", "Switching live persona to $normalized (voice: $newVoice) now.")
                                        }
                                        liveWebSocket?.sendToolResponse(callId, name, switchResult)
                                        switchPersonaLive(targetPersona = normalized, announceGreeting = true)
                                        return@launch
                                    }

                                    val toolResponse = agentOrchestrator.routeToolCall(
                                        ToolExecutionRequest(
                                            callId = callId,
                                            toolName = name,
                                            args = jsonObjectToMap(args),
                                            userUtterance = getUserTranscriptSnapshot()
                                        )
                                    )
                                    val result = toolResponseToJson(name, toolResponse)
                                    liveWebSocket?.sendToolResponse(callId, name, result)
                                } finally {
                                    val remaining = activeToolCalls.decrementAndGet()
                                    if (remaining == 0 && isTurnCompletedByServer && audioPlayer?.isPlaying() != true && _isSessionOn.value) {
                                        serviceScope.launch(Dispatchers.Main) {
                                            if (isTurnCompletedByServer && activeToolCalls.get() == 0 && _isSessionOn.value) {
                                                finalizeTurn()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                ).apply { connect(serviceScope) }
            }
        }
    }

    private fun hotSwapPersonaSession(normalizedPersona: String, announceGreeting: Boolean) {
        if (!_isSessionOn.value) return
        val app = application as? JarvisApp ?: return
        val preferences = app.preferences
        val apiKey = preferences.apiKey.trim()
        if (apiKey.isBlank()) return

        Log.i("JarvisService", "Hot-swapping live session to persona=$normalizedPersona (voice=${preferences.voice})")
        isTurnCompletedByServer = false
        suppressAudioUntilTurnComplete = false
        activeTurnGeneration.incrementAndGet()
        gateOpenedInCurrentUtterance = false
        audioPlayer?.flush()
        clearTurnTranscripts()
        _liveUserTranscript.value = ""
        _liveAssistantResponse.value = ""
        hasExecutedCommandInCurrentTurn = false

        connectWebSocketJob?.cancel()
        connectWebSocketJob = null
        try {
            liveWebSocket?.disconnect(emitOffline = false)
        } catch (_: Exception) {}
        liveWebSocket = null

        if (announceGreeting) {
            val title = com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(normalizedPersona, preferences.userName)
            pendingProactivePrompt = when (normalizedPersona) {
                com.jarvis.assistant.data.model.GeminiConstants.PERSONA_JARVIS ->
                    "[LIVE PERSONA HANDOFF] The user just switched to you (J.A.R.V.I.S.). Greet $title with composed warmth, dry wit, and quiet loyalty (e.g., 'At your service, $title. J.A.R.V.I.S. online — what are we tackling today?')."
                com.jarvis.assistant.data.model.GeminiConstants.PERSONA_SARA ->
                    "[LIVE PERSONA HANDOFF] The user just switched to you (Sara). Greet them warmly, playfully, and naturally like a close friend in Hinglish (e.g., 'Hey! Sara here — batao kya chal raha hai?')."
                com.jarvis.assistant.data.model.GeminiConstants.PERSONA_VENOM ->
                    "[LIVE PERSONA HANDOFF] The user just switched to you (Venom). Greet your Host with fierce, fun symbiote energy using 'Hum / We' (e.g., 'Hum Venom hain, Host! Batao aaj kya tabahi machani hai?')."
                else ->
                    "[LIVE PERSONA HANDOFF] The user just switched to you (F.R.I.D.A.Y.). Greet $title with sharp, warm, tactical loyalty (e.g., 'F.R.I.D.A.Y. online, $title. Ready whenever you are.')."
            }
        }

        connectLiveWebSocketForCurrentPersona(app, preferences, apiKey)
    }

    private fun startAudioRecorder(
        app: JarvisApp,
        preferences: com.jarvis.assistant.data.preferences.AppPreferences
    ) {
        audioRecorder = AudioRecorder { chunk, amplitude, frequencyData ->
            if (!_isSessionOn.value) return@AudioRecorder

            // Mic is muted: signal end of mic stream cleanly so server VAD does not hang
            if (chunk.isEmpty()) {
                if (gateOpenedInCurrentUtterance && !hasSignalledUtteranceEnd) {
                    hasSignalledUtteranceEnd = true
                    liveWebSocket?.sendAudioStreamEnd()
                }
                gateOpenedInCurrentUtterance = false
                hasSpeechInCurrentUtterance = false
                consecutiveVoicedFrames = 0
                totalVoicedFramesInCurrentUtterance = 0
                if (_conversationState.value == ConversationState.LISTENING) {
                    _conversationState.value = ConversationState.IDLE
                }
                _audioLevel.value = 0f
                return@AudioRecorder
            }

            val now = System.currentTimeMillis()
            val isCallRingingNow = app.callManager.hasRingingCall() || app.callManager.hasPendingRejectChannelChoice()
            val hasHardwareAec = audioRecorder?.isHardwareAecActive == true

            // Earcon Protection: skip streaming while short local wake/standby chime plays
            if (now < com.jarvis.assistant.audio.JarvisSoundEffects.activeUntilMs) {
                consecutiveVoicedFrames = 0
                return@AudioRecorder
            }

            // Proactive Announcement Pre-Speech Guard
            if (now < proactiveSpeechGuardUntilMs) {
                consecutiveVoicedFrames = 0
                return@AudioRecorder
            }

            // Software echo-decay guard ONLY needed on rare devices lacking hardware AEC
            if (!hasHardwareAec) {
                val echoDecayWindowMs = if (isCallRingingNow) 100L else 180L
                if (now - lastPlaybackEndTime < echoDecayWindowMs) {
                    consecutiveVoicedFrames = 0
                    return@AudioRecorder
                }
            }

            val isSpeakingNow = _conversationState.value == ConversationState.SPEAKING || audioPlayer?.isPlaying() == true

            // === NATIVE FULL-DUPLEX CONTINUOUS AUDIO STREAMING ===
            // Stream every 20ms PCM16 frame continuously without chunk buffering or artificial silence pauses.
            // Gemini Live's server-side automaticActivityDetection handles natural turn-taking and barge-in.
            val canStreamContinuouslyNow = hasHardwareAec || !isSpeakingNow
            if (canStreamContinuouslyNow) {
                gateOpenedInCurrentUtterance = true
                hasSignalledUtteranceEnd = false
                liveWebSocket?.sendAudioChunk(chunk)
            }

            // Instant local barge-in playback cut when user speaks over assistant
            if (isSpeakingNow) {
                val bargeInThreshold = if (hasHardwareAec) {
                    (ambientNoiseFloor * 2.1f + 0.075f).coerceIn(0.11f, 0.30f)
                } else {
                    (ambientNoiseFloor * 2.6f + 0.14f).coerceIn(0.18f, 0.42f)
                }
                if (amplitude >= bargeInThreshold) {
                    consecutiveVoicedFrames++
                    if (consecutiveVoicedFrames >= 3) {
                        Log.i("JarvisService", "Full-duplex barge-in (aec=$hasHardwareAec, micAmp=$amplitude, threshold=$bargeInThreshold)")
                        isPostNotificationWindow = false
                        cancelPostNotificationStandbyTimer()
                        suppressAudioUntilTurnComplete = true
                        suppressAudioSetAtMs = now
                        activeTurnGeneration.incrementAndGet()
                        audioPlayer?.flush()
                        _conversationState.value = ConversationState.LISTENING
                        lastUserSpeechDetectedTime = now
                        utteranceStartTimeMs = now
                        hasSpeechInCurrentUtterance = true
                        hasSignalledUtteranceEnd = false
                        gateOpenedInCurrentUtterance = true
                        clearTurnTranscripts()
                        _liveUserTranscript.value = ""
                        _liveAssistantResponse.value = ""
                        hasExecutedCommandInCurrentTurn = false
                        totalVoicedFramesInCurrentUtterance = consecutiveVoicedFrames
                        if (!canStreamContinuouslyNow) {
                            liveWebSocket?.sendAudioChunk(chunk)
                        }
                    }
                } else {
                    consecutiveVoicedFrames = 0
                }
                return@AudioRecorder
            }

            // Adaptive ambient noise floor for visual orb reactivity & barge-in sensitivity
            if (!hasSpeechInCurrentUtterance) {
                if (amplitude < ambientNoiseFloor) {
                    ambientNoiseFloor = (ambientNoiseFloor * 0.92f + amplitude * 0.08f).coerceIn(0.01f, 0.22f)
                } else if (consecutiveVoicedFrames < 3) {
                    ambientNoiseFloor = (ambientNoiseFloor * 0.985f + amplitude * 0.015f).coerceIn(0.01f, 0.22f)
                }
            }

            val maxThreshold = if (isCallRingingNow) 0.22f else 0.28f
            val voiceThreshold = (ambientNoiseFloor * 1.75f + 0.04f).coerceIn(0.07f, maxThreshold)
            val requiredFrames = if (isCallRingingNow) 3 else 4

            if (amplitude > voiceThreshold) {
                consecutiveVoicedFrames++
                lastUserSpeechDetectedTime = now
                _audioLevel.value = amplitude
                _audioFrequency.value = frequencyData

                if (consecutiveVoicedFrames >= requiredFrames) {
                    isPostNotificationWindow = false
                    cancelPostNotificationStandbyTimer()
                    // Do NOT cancel running background tasks on casual voice activity;
                    // explicit stop/cancel phrases are handled in onUserTextReceived().
                    if (!hasSpeechInCurrentUtterance) {
                        utteranceStartTimeMs = now
                        clearTurnTranscripts()
                        _liveUserTranscript.value = ""
                        _liveAssistantResponse.value = ""
                        hasExecutedCommandInCurrentTurn = false
                        totalVoicedFramesInCurrentUtterance = 0
                    }
                    hasSpeechInCurrentUtterance = true
                    totalVoicedFramesInCurrentUtterance++
                    if (_conversationState.value != ConversationState.LISTENING) {
                        _conversationState.value = ConversationState.LISTENING
                    }
                }

                // Ringing Call Safety: execute clear spoken call decision even if ringtone stays loud
                if (isCallRingingNow &&
                    hasSpeechInCurrentUtterance &&
                    (now - utteranceStartTimeMs > 3500L)
                ) {
                    val userTextNow = getUserTranscriptSnapshot()
                    if (userTextNow.trim().isNotEmpty()) {
                        hasSpeechInCurrentUtterance = false
                        checkAndExecuteCommand(userTextNow)
                    }
                }
            } else {
                consecutiveVoicedFrames = 0
                val silentDuration = now - lastUserSpeechDetectedTime
                // Fast visual transition to THINKING aligned with server-side 420ms VAD — WITHOUT sending audioStreamEnd!
                val uiPauseThresholdMs = if (isCallRingingNow) 340L else 500L

                if (_conversationState.value == ConversationState.LISTENING) {
                    _audioLevel.value = amplitude
                    _audioFrequency.value = frequencyData

                    if (silentDuration > uiPauseThresholdMs) {
                        val userTextNow = getUserTranscriptSnapshot()
                        val hasValidUtterance = userTextNow.trim().isNotEmpty() ||
                            totalVoicedFramesInCurrentUtterance >= 8

                        hasSpeechInCurrentUtterance = false
                        consecutiveVoicedFrames = 0
                        totalVoicedFramesInCurrentUtterance = 0

                        if (hasValidUtterance) {
                            if (isCallRingingNow && !hasExecutedCommandInCurrentTurn && userTextNow.trim().isNotEmpty()) {
                                checkAndExecuteCommand(userTextNow)
                            }
                            _conversationState.value = ConversationState.THINKING
                            thinkingTimeoutJob?.cancel()
                            thinkingTimeoutJob = serviceScope.launch {
                                delay(12_000L)
                                if (_conversationState.value == ConversationState.THINKING &&
                                    (audioPlayer == null || !audioPlayer!!.isPlaying()) &&
                                    activeToolCalls.get() == 0
                                ) {
                                    Log.i("JarvisService", "Thinking timeout safety; returning to IDLE")
                                    hasSpeechInCurrentUtterance = false
                                    consecutiveVoicedFrames = 0
                                    totalVoicedFramesInCurrentUtterance = 0
                                    _conversationState.value = ConversationState.IDLE
                                }
                            }
                        } else {
                            _conversationState.value = ConversationState.IDLE
                        }
                    }
                } else if (_conversationState.value == ConversationState.IDLE) {
                    _audioLevel.value = 0f
                }
            }
        }.apply {
            setMuted(preferences.isMicMuted)
            start(serviceScope)
        }
    }

    private var lastHandledCommandText = ""
    @Volatile
    private var hasExecutedCommandInCurrentTurn = false
    @Volatile
    private var isTurnCompletedByServer = false

    // Holds a command that Jarvis heard but isn't confident enough about to run blindly
    // (e.g. a YouTube title that sounded too short/garbled). Cleared once the user
    // confirms or cancels it in a follow-up turn.
    @Volatile
    private var pendingGenericCommand: com.jarvis.assistant.automation.command.JarvisCommand? = null

    private fun checkAndExecuteCommand(userSpeech: String) {
        if (hasExecutedCommandInCurrentTurn) return
        val rawSpeech = userSpeech.trim()
        val normalizedSpeech = HinglishNormalizer.normalizeForCommand(rawSpeech)
        if (normalizedSpeech.isBlank() || normalizedSpeech == lastHandledCommandText) return

        Log.d("JarvisService", "checkAndExecuteCommand: raw='$rawSpeech' normalized='$normalizedSpeech'")

        val app = application as? JarvisApp ?: return

        // --- Teach Mode (Voice + Touch Demonstration) Priority Handling ---
        val learningMgr = app.taskLearningManager
        if (learningMgr.isTeaching.value) {
            if (learningMgr.isStopAndSaveTeachingPhrase(normalizedSpeech)) {
                lastHandledCommandText = normalizedSpeech
                hasExecutedCommandInCurrentTurn = true
                serviceScope.launch(Dispatchers.IO) {
                    val (_, msg) = learningMgr.finishTeachingAndSave()
                    _events.emit(msg)
                }
                return
            }
            if (learningMgr.isCancelTeachingPhrase(normalizedSpeech)) {
                lastHandledCommandText = normalizedSpeech
                hasExecutedCommandInCurrentTurn = true
                val msg = learningMgr.cancelTeaching()
                announce(msg)
                return
            }
            // While Teach Mode is active, preserve raw user speech as the Voice Explanation
            learningMgr.onUserSpeechDuringTeaching(rawSpeech)
            return
        } else if (learningMgr.isStartTeachingPhrase(normalizedSpeech)) {
            lastHandledCommandText = normalizedSpeech
            hasExecutedCommandInCurrentTurn = true
            val taskName = learningMgr.extractTaskNameFromStartPhrase(rawSpeech)
            val msg = learningMgr.startTeaching(taskName)
            announce(msg)
            return
        }

        val isAwaitingConfirm = app.whatsAppAssistant.hasPendingDraft() ||
            app.notificationManager.hasPendingReply() ||
            pendingGenericCommand != null
        val isAwaitingDisambig = app.whatsAppAssistant.isAwaitingDisambiguation()
        val hasIncomingCall = app.callManager.hasRecentCallContext()
        val isAwaitingRejectChannel = app.callManager.hasPendingRejectChannelChoice()

        val parsed = com.jarvis.assistant.automation.command.CommandParser.parse(
            input = normalizedSpeech,
            isAwaitingConfirmation = isAwaitingConfirm,
            isAwaitingDisambiguation = isAwaitingDisambig,
            hasIncomingCall = hasIncomingCall,
            isAwaitingCallRejectChannel = isAwaitingRejectChannel
        )

        val cmd = parsed.command

        // A generic pending confirmation (e.g. an unclear "play X" request) takes
        // priority over a WhatsApp draft confirmation if somehow both are pending.
        if (cmd is com.jarvis.assistant.automation.command.JarvisCommand.ConfirmAction && pendingGenericCommand != null) {
            lastHandledCommandText = normalizedSpeech
            val genericCmd = pendingGenericCommand
            pendingGenericCommand = null
            if (cmd.confirmed && genericCmd != null) {
                Log.i("JarvisService", "User confirmed pending command: $genericCmd")
                executeDetectedCommand(genericCmd, rawSpeech)
            } else {
                Log.i("JarvisService", "User cancelled pending command: $genericCmd")
                announce("Okay, I won't do that.")
            }
            return
        }

        if (cmd != null && parsed.confidence >= 0.90f) {
            // If the requested video/song is too vague or could easily be a mis-hearing
            // (e.g. Jarvis only caught one short/filler word), confirm with the user
            // instead of guessing and playing the wrong thing.
            if (cmd is com.jarvis.assistant.automation.command.JarvisCommand.PlayYouTube &&
                com.jarvis.assistant.automation.command.CommandParser.isAmbiguousPlayQuery(cmd.query)
            ) {
                lastHandledCommandText = normalizedSpeech
                pendingGenericCommand = cmd
                Log.i("JarvisService", "Ambiguous YouTube query '${cmd.query}', asking for confirmation before playing")
                announce("Did you want me to play \"${cmd.query}\" on YouTube? Say yes to confirm, or tell me the name again.")
                return
            }

            lastHandledCommandText = normalizedSpeech
            Log.i("JarvisService", "USER TEXT → Detected command [${parsed.matchedPattern}] confidence=${parsed.confidence}: $cmd")
            executeDetectedCommand(cmd, rawSpeech)
        } else {
            Log.d("JarvisService", "No command match from user text (confidence=${parsed.confidence})")
        }
    }

    /**
     * Emits a message to the UI event stream and speaks it via Gemini Live in the active
     * persona's natural voice (or queues it if Gemini is currently mid-speech).
     */
    private fun announce(message: String) {
        serviceScope.launch(Dispatchers.Main) {
            _events.emit(message)
            if (_isSessionOn.value) {
                val noticePrompt = "[SYSTEM NOTICE]: Inform the user concisely in character: $message"
                val ws = liveWebSocket
                if (ws != null && ws.isSessionReady() &&
                    _conversationState.value != ConversationState.SPEAKING &&
                    audioPlayer?.isPlaying() != true
                ) {
                    proactiveSpeechGuardUntilMs = System.currentTimeMillis() + 500L
                    ws.sendClientContent(noticePrompt)
                } else {
                    pendingProactivePrompt = noticePrompt
                }
            }
        }
    }

    private fun executeDetectedCommand(command: com.jarvis.assistant.automation.command.JarvisCommand, source: String) {
        if (command is com.jarvis.assistant.automation.command.JarvisCommand.GoToBackground) {
            minimizeToHomeScreen()
            enterStandby(announce = false)
            return
        }
        if (command is com.jarvis.assistant.automation.command.JarvisCommand.GoToHomeScreen) {
            val app = application as? JarvisApp
            app?.phoneControlManager?.goToHomeScreen()
            return
        }
        hasExecutedCommandInCurrentTurn = true
        suppressAudioUntilTurnComplete = false
        audioPlayer?.flush()
        val app = application as? JarvisApp ?: return

        serviceScope.launch {
            try {
                val result = app.commandExecutor.execute(command)
                Log.i("JarvisService", "Command executed successfully: $result (source: $source)")
                app.memoryManager.addShortTermTurn(source, result)
            } catch (e: Exception) {
                Log.e("JarvisService", "Command execution FAILED: ${e.message}", e)
            }
        }
    }

    private fun finalizeTurn() {
        isTurnCompletedByServer = false
        val (rawQuerySnapshot, rawReplySnapshot) = snapshotTurnTranscripts()
        clearTurnTranscripts()
        val rawReply = rawReplySnapshot.trim()
        val reply = rawReply.replace(Regex("\\s+"), " ")
        val rawQuery = rawQuerySnapshot.trim()
        val query = rawQuery.replace(Regex("\\s+"), " ")
        val app = application as? JarvisApp

        if (query.isNotEmpty() && query.split(Regex("\\s+")).size >= 3) {
            app?.memoryManager?.learnPreferencesFromConversation(query)
        }

        if (reply.isNotEmpty() && app != null) {
            app.chatRepository.addTurn(
                userText = query,
                jarvisText = reply
            )
            app.memoryManager.addShortTermTurn(
                userText = query,
                jarvisText = reply
            )
        }
        if ((query.isNotEmpty() || reply.isNotEmpty()) && app != null) {
            app.backgroundMemoryObserver.analyzeTurnAsync(
                userText = query,
                assistantText = reply
            )
        }
        _liveUserTranscript.value = ""
        _liveAssistantResponse.value = ""
        hasSpeechInCurrentUtterance = false
        hasSignalledUtteranceEnd = false
        gateOpenedInCurrentUtterance = false
        consecutiveVoicedFrames = 0
        totalVoicedFramesInCurrentUtterance = 0
        hasExecutedCommandInCurrentTurn = false
        lastHandledCommandText = ""

        val queuedPrompt = pendingProactivePrompt
        if (!queuedPrompt.isNullOrBlank() && _isSessionOn.value && liveWebSocket?.isSessionReady() == true) {
            pendingProactivePrompt = null
            proactiveSpeechGuardUntilMs = System.currentTimeMillis() + 500L
            liveWebSocket?.sendClientContent(queuedPrompt)
        } else {
            proactiveSpeechGuardUntilMs = 0L
            if (isPostNotificationWindow && _isSessionOn.value) {
                startPostNotificationStandbyTimer()
            }
        }
    }

    private fun startPostNotificationStandbyTimer() {
        postNotificationStandbyJob?.cancel()
        postNotificationStandbyJob = serviceScope.launch(Dispatchers.Main) {
            Log.i("JarvisService", "Notification read complete: waiting 10 seconds for user command before Standby")
            delay(POST_NOTIFICATION_STANDBY_TIMEOUT_MS)
            if (isActive &&
                _isSessionOn.value &&
                isPostNotificationWindow &&
                !hasSpeechInCurrentUtterance &&
                getUserTranscriptSnapshot().isEmpty() &&
                _conversationState.value != ConversationState.SPEAKING &&
                _conversationState.value != ConversationState.THINKING &&
                (application as? JarvisApp)?.callManager?.hasRingingCall() != true
            ) {
                isPostNotificationWindow = false
                Log.i("JarvisService", "No user command within 10s after notification announcement -> entering Standby Mode")
                enterStandby(announce = false)
            }
        }
    }

    private fun cancelPostNotificationStandbyTimer() {
        postNotificationStandbyJob?.cancel()
        postNotificationStandbyJob = null
    }

    private fun stopActiveConversation() {
        inactivityJob?.cancel()
        inactivityJob = null
        cancelPostNotificationStandbyTimer()
        isPostNotificationWindow = false
        _isSessionOn.value = false
        activeTurnGeneration.incrementAndGet()
        gateOpenedInCurrentUtterance = false
        finalizeTurn()


        clearTurnTranscripts()
        hasSpeechInCurrentUtterance = false
        hasSignalledUtteranceEnd = false

        audioRecorder?.stop()
        audioRecorder = null

        audioPlayer?.flush()
        audioPlayer?.release()
        audioPlayer = null

        connectWebSocketJob?.cancel()
        connectWebSocketJob = null
        liveWebSocket?.disconnect()
        liveWebSocket = null

        restoreNormalAudioMode()
        releaseActiveWifiLock()

        _conversationState.value = ConversationState.IDLE
        _connectionStatus.value = "READY"
        _audioLevel.value = 0f
    }

    private fun startInactivityTimer() {
        inactivityJob?.cancel()
        inactivityJob = serviceScope.launch(Dispatchers.Main) {
            while (isActive && _isSessionOn.value) {
                delay(15_000)
                if (activeToolCalls.get() == 0 &&
                    audioPlayer?.isPlaying() != true &&
                    !hasSpeechInCurrentUtterance &&
                    System.currentTimeMillis() - lastUserSpeechDetectedTime >= INACTIVITY_TIMEOUT_MS
                ) {
                    enterStandby(announce = false)
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Standby / wake-word listening (Pure Vosk - Continuous Streaming)
    // ---------------------------------------------------------------------

    private fun enterStandby(announce: Boolean = false) {
        if (_isStandby.value) return
        com.jarvis.assistant.audio.JarvisSoundEffects.playStandbySound()
        stopActiveConversation()
        serviceScope.launch(Dispatchers.IO) {
            saveSessionBridgeSnapshot(SessionBridgeManager.TRIGGER_STANDBY)
        }
        (application as? JarvisApp)?.voiceVolumeGuard?.restorePreviousVolumeIfNeeded()
        clearTurnTranscripts()
        hasSpeechInCurrentUtterance = false
        hasSignalledUtteranceEnd = false
        _isStandby.value = true
        standbyActivatedTime = System.currentTimeMillis()
        updateNotification()

        serviceScope.launch(Dispatchers.Main) {
            delay(500)
            if (_isStandby.value && voskSpeechService == null) {
                startWakeListening()
            }
        }
    }

    private fun exitStandbyListening() {
        _isStandby.value = false
        try {
            voskSpeechService?.stop()
        } catch (e: Exception) {
            Log.e("JarvisService", "Error stopping Vosk SpeechService: ${e.message}")
        }
        voskSpeechService = null
    }

    private fun startWakeListening() {
        if (!_isStandby.value) return
        if (voskSpeechService != null) return

        val model = VoskModelManager.model
        if (model == null) {
            Log.i("JarvisService", "Vosk model still loading; triggering init and will start once ready")
            VoskModelManager.init(applicationContext, serviceScope)
            serviceScope.launch {
                VoskModelManager.isModelReady.first { it }
                withContext(Dispatchers.Main) {
                    if (_isStandby.value && voskSpeechService == null) {
                        startWakeListening()
                    }
                }
            }
            return
        }

        try {
            standbyActivatedTime = System.currentTimeMillis()
            // Multi-persona strict wake phrases ("Hey/Hi/Hello/Ok Sara, Jarvis, Friday, Venom")
            val grammar = "[\"hey sara\", \"hi sara\", \"hello sara\", \"ok sara\", \"okay sara\", \"wake up sara\", \"sara wake up\", " +
                "\"hey jarvis\", \"hi jarvis\", \"hello jarvis\", \"ok jarvis\", \"okay jarvis\", \"wake up jarvis\", \"jarvis wake up\", \"jarvis jarvis\", " +
                "\"hey friday\", \"hi friday\", \"hello friday\", \"ok friday\", \"okay friday\", \"wake up friday\", \"friday wake up\", " +
                "\"hey venom\", \"hi venom\", \"hello venom\", \"ok venom\", \"okay venom\", \"wake up venom\", \"venom wake up\", \"[unk]\"]"
            val rec = Recognizer(model, 16000.0f, grammar).apply {
                setWords(true)
            }
            val service = SpeechService(rec, 16000.0f)
            service.startListening(voskListener)
            voskSpeechService = service
            Log.i("JarvisService", "Vosk wake-word listening active (multi-persona grammar: Sara / Jarvis / Friday / Venom)")
        } catch (e: Exception) {
            Log.e("JarvisService", "Failed to start Vosk SpeechService: ${e.message}", e)
            try {
                voskSpeechService?.stop()
            } catch (_: Exception) {}
            voskSpeechService = null
            serviceScope.launch { _events.emit("Mic error: ${e.message}") }
        }
    }

    private val voskListener = object : VoskRecognitionListener {
        override fun onPartialResult(hypothesis: String?) {
            // NEVER trigger wake word on partial results.
            // Partial results in Kaldi are unstable, unpruned intermediate guesses
            // that cause spurious false-positive wakeups on ambient noise.
        }

        override fun onResult(hypothesis: String?) {
            checkVoskHypothesis(hypothesis)
        }

        override fun onFinalResult(hypothesis: String?) {
            checkVoskHypothesis(hypothesis)
        }

        override fun onError(exception: Exception?) {
            Log.e("JarvisService", "Vosk error: ${exception?.message}")
            if (_isStandby.value) {
                serviceScope.launch(Dispatchers.Main) {
                    delay(1500)
                    if (_isStandby.value && voskSpeechService == null) {
                        startWakeListening()
                    }
                }
            }
        }

        override fun onTimeout() {
            if (_isStandby.value && voskSpeechService == null) {
                startWakeListening()
            }
        }
    }

    private fun checkVoskHypothesis(hypothesisJson: String?) {
        if (hypothesisJson.isNullOrBlank() || !_isStandby.value) return
        if (isPhoneCallActive()) return

        // Standby cooldown: ignore any microphone input for the first 1.5 seconds after entering standby
        if (System.currentTimeMillis() - standbyActivatedTime < STANDBY_COOLDOWN_MS) {
            Log.d("JarvisService", "Ignored hypothesis during standby cooldown")
            return
        }

        try {
            val json = JSONObject(hypothesisJson)
            val text = if (json.has("text")) {
                json.getString("text")
            } else {
                ""
            }.trim().lowercase(Locale.ROOT)

            if (text.isEmpty() || text == "[unk]") return

            Log.i("JarvisService", "Vosk standby candidate: '$text'")
            if (containsWakeWord(text) && hasSufficientVoskConfidence(json)) {
                Log.i("JarvisService", "Vosk confirmed multi-word wake phrase with high confidence: '$text'")
                onWakeWordDetected(text)
            } else {
                Log.d("JarvisService", "Rejected Vosk candidate '$text' (failed multi-word or confidence check)")
            }
        } catch (e: Exception) {
            Log.e("JarvisService", "Error in checkVoskHypothesis: ${e.message}")
        }
    }

    private fun hasSufficientVoskConfidence(json: JSONObject): Boolean {
        val resultArray = json.optJSONArray("result") ?: return true
        if (resultArray.length() < 2) return false
        var confSum = 0.0
        var wordCount = 0
        for (i in 0 until resultArray.length()) {
            val wordObj = resultArray.optJSONObject(i) ?: continue
            val word = wordObj.optString("word", "").trim().lowercase(Locale.ROOT)
            if (word.isEmpty() || word == "[unk]") continue
            val conf = wordObj.optDouble("conf", 1.0).toFloat()
            if (conf < VOSK_MIN_WORD_CONFIDENCE) {
                Log.d("JarvisService", "Vosk word '$word' confidence too low: $conf")
                return false
            }
            confSum += conf
            wordCount++
        }
        if (wordCount < 2) return false
        val avgConf = (confSum / wordCount).toFloat()
        Log.d("JarvisService", "Vosk wake phrase avg confidence: $avgConf across $wordCount words")
        return avgConf >= VOSK_MIN_AVERAGE_CONFIDENCE
    }

    private fun containsWakeWord(phrase: String): Boolean {
        val words = phrase.lowercase(Locale.ROOT)
            .replace("[unk]", "")
            .replace(Regex("\\s+"), " ")
            .trim()
        val personas = listOf("sara", "jarvis", "friday", "venom")
        val prefixes = listOf("hey", "hi", "hello", "ok", "okay", "wake up")
        val validWakePhrases = buildList {
            for (persona in personas) {
                for (prefix in prefixes) {
                    add("$prefix $persona")
                }
                add("$persona wake up")
            }
            add("jarvis jarvis")
        }
        return validWakePhrases.any { wakePhrase ->
            words == wakePhrase || words.startsWith("$wakePhrase ") || words.endsWith(" $wakePhrase")
        }
    }

    private fun onWakeWordDetected(detectedPhrase: String = "") {
        if (!_isStandby.value) return
        val lower = detectedPhrase.lowercase(Locale.ROOT)
        val app = application as? JarvisApp
        if (app != null && lower.isNotBlank()) {
            val targetPersona = when {
                lower.contains("jarvis") -> com.jarvis.assistant.data.model.GeminiConstants.PERSONA_JARVIS
                lower.contains("sara") -> com.jarvis.assistant.data.model.GeminiConstants.PERSONA_SARA
                lower.contains("venom") -> com.jarvis.assistant.data.model.GeminiConstants.PERSONA_VENOM
                lower.contains("friday") -> com.jarvis.assistant.data.model.GeminiConstants.PERSONA_FRIDAY
                else -> null
            }
            if (targetPersona != null && !app.preferences.personality.equals(targetPersona, ignoreCase = true)) {
                app.preferences.personality = targetPersona
                app.preferences.voice = com.jarvis.assistant.data.model.GeminiConstants.getVoiceForPersona(targetPersona)
                _activePersona.value = targetPersona
            } else {
                _activePersona.value = com.jarvis.assistant.data.model.GeminiConstants.normalizePersona(app.preferences.personality)
            }
        }
        vibrateBriefly()
        com.jarvis.assistant.audio.JarvisSoundEffects.playWakeSound()
        exitStandbyListening()
        clearTurnTranscripts()
        hasSpeechInCurrentUtterance = false
        hasSignalledUtteranceEnd = false
        serviceScope.launch { _wakeEvents.emit(Unit) }
        beginActiveConversation(wakeTriggered = true)
    }

    private fun vibrateBriefly() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(40)
            }
        } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------------
    // Lifecycle plumbing
    // ---------------------------------------------------------------------

    private fun fullStop() {
        stopActiveConversation()
        startShutdownSessionBridgeAsync()
        com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().stopCapture()
        exitStandbyListening()
        _isStandby.value = false
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld != true) {
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:JarvisConversation")
                .also { it.acquire(6 * 60 * 60 * 1000L) }
        }
    }

    private fun acquireActiveWifiLock() {
        if (wifiLock?.isHeld != true) {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            wifiLock = wifiManager?.createWifiLock(
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
                },
                "$packageName:JarvisWifi"
            )?.also { it.acquire() }
        }
    }

    private fun releaseActiveWifiLock() {
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {}
        wifiLock = null
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        releaseActiveWifiLock()
    }

    override fun onDestroy() {
        stopActiveConversation()
        flushShutdownSessionBridgeBlocking(timeoutMs = 1500L)
        com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().stopCapture()
        exitStandbyListening()
        try {
            voskSpeechService?.stop()
        } catch (_: Exception) {}
        voskSpeechService = null
        releaseWakeLock()
        bridgeSaveScope.cancel()
        serviceScope.cancel()
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    private fun startShutdownSessionBridgeAsync() {
        if (shutdownBridgeSaved.compareAndSet(false, true)) {
            inFlightShutdownBridge = bridgeSaveScope.async {
                persistSessionBridge(SessionBridgeManager.TRIGGER_SHUTDOWN)
            }
        }
    }

    private fun flushShutdownSessionBridgeBlocking(timeoutMs: Long) {
        val pending = inFlightShutdownBridge
        if (pending != null) {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(timeoutMs) {
                    pending.await()
                }
            }
            return
        }
        if (shutdownBridgeSaved.compareAndSet(false, true)) {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(timeoutMs) {
                    persistSessionBridge(SessionBridgeManager.TRIGGER_SHUTDOWN)
                }
            }
        }
    }

    private suspend fun saveSessionBridgeSnapshot(trigger: String) {
        if (trigger == SessionBridgeManager.TRIGGER_SHUTDOWN) {
            if (!shutdownBridgeSaved.compareAndSet(false, true)) return
            persistSessionBridge(trigger)
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastNonShutdownBridgeSavedAtMs < 3_000L) return
        lastNonShutdownBridgeSavedAtMs = now
        persistSessionBridge(trigger)
    }

    private suspend fun persistSessionBridge(trigger: String) {
        val app = application as? JarvisApp ?: return
        try {
            val turns = app.chatRepository.turns.value.takeLast(8)
            val persona = _activePersona.value
            app.sessionBridgeManager.generateAndSaveBridge(
                trigger = trigger,
                recentTurns = turns,
                activePersona = persona
            )
        } catch (e: Exception) {
            Log.w("JarvisService", "Failed saving Session Bridge ($trigger): ${e.message}")
        }
    }

    private fun jsonObjectToMap(json: JSONObject): Map<String, Any?> {
        val map = linkedMapOf<String, Any?>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = json.opt(key)
            map[key] = when (value) {
                JSONObject.NULL -> null
                is JSONArray -> buildList {
                    for (i in 0 until value.length()) {
                        add(value.opt(i)?.takeIf { it != JSONObject.NULL })
                    }
                }
                else -> value
            }
        }
        return map
    }

    private fun toolResponseToJson(toolName: String, resp: ToolExecutionResponse): JSONObject {
        return JSONObject().apply {
            put("success", resp.success)
            put("message", resp.message)
            if (resp.requiresUserConfirmation) put("requires_confirmation", true)
            if (resp.requiresDisambiguation) put("requires_disambiguation", true)
            if (resp.isNoOp) {
                put("is_noop", true)
                put("requires_guidance", true)
            }
            if (resp.candidates.isNotEmpty()) {
                put("candidates", resp.candidates.joinToString(", "))
            }
            if (resp.currentStateSummary.isNotBlank()) {
                if (toolName == "inspect_screen") {
                    put("screen_summary", resp.currentStateSummary)
                } else {
                    put("current_screen_elements", resp.currentStateSummary)
                }
            }
            resp.payload.forEach { (k, v) ->
                if (v != null && !has(k)) {
                    put(k, v)
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Command and Call Helpers
    // ---------------------------------------------------------------------

    @Volatile
    private var lastHomeScreenCommandTime = 0L

    private fun isExplicitHomeScreenCommand(text: String): Boolean {
        val clean = text.lowercase(Locale.ROOT).trim()
        val patterns = listOf(
            "go to home screen", "go to the home screen", "go home", "go to home",
            "open home screen", "navigate to home screen", "take me to home screen",
            "home screen par chale jao", "home screen pe chale jao", "home screen per chale jao",
            "home screen par jao", "home screen pe jao", "home screen per jao",
            "home screen par chalo", "home screen pe chalo", "home screen per chalo",
            "home par chale jao", "home pe chale jao", "home per chale jao",
            "home par chalo", "home pe chalo", "home per chalo",
            "home par jao", "home pe jao", "home per jao"
        )
        return patterns.any { clean.contains(it) }
    }

    private fun isExplicitStandbyCommand(text: String): Boolean {
        val clean = text.lowercase(Locale.ROOT).trim()
        val patterns = listOf(
            "go to background", "go background", "go in background", "go in the background",
            "background me jao", "background mein jao", "background par chale jao",
            "background pe chale jao", "background per chale jao", "background mein chale jao",
            "send to background", "move to background", "minimize jarvis",
            "go to sleep", "sleep jarvis", "enter standby", "standby mode", "go to standby",
            "take a break", "so jao"
        )
        return patterns.any { clean.contains(it) }
    }

    private fun minimizeToHomeScreen() {
        val app = application as? JarvisApp
        val movedBack = app?.moveAppToBack() == true
        if (movedBack) {
            Log.i("JarvisService", "JARVIS foreground activity moved to back safely")
        } else {
            Log.i("JarvisService", "JARVIS going to background standby; leaving active foreground app intact")
        }
    }

    private fun isFailureStatusMessage(msg: String): Boolean {
        val lower = msg.trim().lowercase(Locale.ROOT)
        return lower.startsWith("please grant") ||
            lower.startsWith("please allow") ||
            lower.startsWith("please enable") ||
            lower.startsWith("please specify") ||
            lower.startsWith("could not") ||
            lower.startsWith("i could not") ||
            lower.startsWith("failed") ||
            lower.startsWith("unable to") ||
            lower.startsWith("no flashlight") ||
            lower.startsWith("no phone number") ||
            lower.startsWith("who would") ||
            lower.startsWith("which ") ||
            lower.startsWith("multiple ") ||
            lower.startsWith("tapped the quick settings tile") ||
            lower.contains("not granted") ||
            lower.contains("abhi koi incoming call active nahi")
    }

    private fun isPhoneCallActive(): Boolean {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return audioManager.mode == AudioManager.MODE_IN_CALL ||
            (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION && !isUsingOwnCommunicationMode)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.i("JarvisService", "onTaskRemoved: App removed from recents. Keeping service alive.")
        acquireWakeLock()
        // Do not invoke AlarmManager with PendingIntent.getService which throws background execution crashes on Android 8+.
        // As a persistent foreground service with stopWithTask="false", Jarvis stays alive in standby.
        if (!_isSessionOn.value && !_isStandby.value) {
            enterStandby(announce = false)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Jarvis", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun updateNotification() {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): android.app.Notification {
        val personaName = com.jarvis.assistant.data.model.GeminiConstants.getDisplayNameForPersona(_activePersona.value)
        val (title, text) = when {
            _isSessionOn.value -> "$personaName is listening" to "Voice session is active"
            _isStandby.value -> "$personaName is on standby" to "Say \"Hey Jarvis / Friday / Sara / Venom\" to wake me up"
            else -> personaName to "Starting up\u2026"
        }
        val contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Stop", PendingIntent.getService(
                this, 0, Intent(this, JarvisConversationService::class.java).setAction(ACTION_STOP_ALL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            ))
            .build()
    }
}
