package com.jarvis.assistant.background

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Bundle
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
import com.jarvis.assistant.audio.VoskModelManager
import org.json.JSONObject
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener as VoskRecognitionListener
import org.vosk.android.SpeechService
import com.jarvis.assistant.audio.AudioPlayer
import com.jarvis.assistant.audio.AudioRecorder
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.network.GeminiLiveWebSocket
import com.jarvis.assistant.ui.home.MainActivity
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.util.PromptGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import kotlinx.coroutines.withContext
import java.util.Locale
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
                synchronized(instance.preRollLock) { instance.preRollBuffer.clear() }
                instance.clearTurnTranscripts()
                _liveUserTranscript.value = ""
                _liveAssistantResponse.value = ""
                instance.hasExecutedCommandInCurrentTurn = false
                instance.connectLiveWebSocketForCurrentPersona(app, preferences, apiKey)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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
    private var isPendingBackgroundTransition = false
    @Volatile
    private var suppressAudioUntilTurnComplete = false
    @Volatile
    private var suppressAudioSetAtMs = 0L
    private val activeTurnGeneration = AtomicLong(0)
    private var gateOpenedInCurrentUtterance = false
    private val activeToolCalls = AtomicInteger(0)
    private val preRollLock = Any()
    private val preRollBuffer = ArrayDeque<ByteArray>(10)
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
        synchronized(preRollLock) { preRollBuffer.clear() }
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
                            val userText = fullUserText.lowercase(Locale.ROOT)

                            // Only consume verbal confirmation when a payment/risk confirmation is actually pending
                            if (com.jarvis.assistant.automation.safety.ExecutionSafetyGate.hasPendingConfirmation()) {
                                com.jarvis.assistant.automation.safety.ExecutionSafetyGate.consumeMatchingConfirmation(userText)
                            }

                            // Priority 1: Immediate Incoming Call Voice Command Execution while phone is ringing
                            // Note: Only fire single-intent commands (AnswerIncomingCall / ConfirmCallRejectChannel)
                            // on partial chunks. Do NOT fire RejectIncomingCall or RejectCallWithMessage mid-sentence
                            // because the user may still be dictating a custom reply message ("...ki main abhi busy hoon").
                            if (!hasExecutedCommandInCurrentTurn &&
                                (app.callManager.hasRingingCall() || app.callManager.hasPendingRejectChannelChoice())
                            ) {
                                val parsedCallCmd = com.jarvis.assistant.automation.command.CommandParser.parse(
                                    input = userText,
                                    hasIncomingCall = app.callManager.hasRingingCall(),
                                    isAwaitingCallRejectChannel = app.callManager.hasPendingRejectChannelChoice()
                                ).command
                                if (parsedCallCmd is com.jarvis.assistant.automation.command.JarvisCommand.AnswerIncomingCall ||
                                    parsedCallCmd is com.jarvis.assistant.automation.command.JarvisCommand.ConfirmCallRejectChannel
                                ) {
                                    Log.i("JarvisService", "Immediate ringing call command detected in user speech: $parsedCallCmd")
                                    executeDetectedCommand(parsedCallCmd, userText)
                                    return
                                }
                            }

                            if (isExplicitHomeScreenCommand(userText)) {
                                val now = System.currentTimeMillis()
                                if (now - lastHomeScreenCommandTime > 3000L) {
                                    lastHomeScreenCommandTime = now
                                    Log.i("JarvisService", "Detected explicit Home Screen command in user speech: '$userText' (keeping Jarvis active)")
                                    app.phoneControlManager.goToHomeScreen()
                                }
                            } else if (isExplicitStandbyCommand(userText)) {
                                Log.i("JarvisService", "Detected explicit background / standby command in user speech: '$userText'")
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
                                synchronized(preRollLock) { preRollBuffer.clear() }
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
                            synchronized(preRollLock) { preRollBuffer.clear() }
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
                                        lastCommandExecutionTime = System.currentTimeMillis()
                                    }

                                    Log.i("JarvisService", "Handling native toolCall: $name with args: $args")
                                    val result = JSONObject()

                                when (name) {
                                    "open_app" -> {
                                        if (app.taskLearningManager.isTeaching.value) {
                                            result.put("success", true)
                                            result.put("message", "Teach Mode is active: User is demonstrating the steps physically on screen. Do not open apps yourself; just listen and wait until user says 'Save kar lo'.")
                                        } else {
                                            val appName = args.optString("app_name", "")
                                            val appNumber = if (args.has("app_number")) args.optInt("app_number", 1) else null
                                            when (val openRes = com.jarvis.assistant.util.AppLauncher.openAppResult(this@JarvisConversationService, appName, appNumber)) {
                                                is com.jarvis.assistant.util.AppLauncher.OpenAppResult.Success -> {
                                                    result.put("success", true)
                                                    result.put("message", "Opened ${openRes.app.label}.")
                                                    app.taskContextStack.recordTaskStep(
                                                        toolName = "open_app",
                                                        goalDescription = "Interacting with ${openRes.app.label}",
                                                        targetAppOrContact = openRes.app.label,
                                                        stepSummary = "Opened ${openRes.app.label}"
                                                    )
                                                    delay(600)
                                                    val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                                    val summary = orchestrator.inspectScreen(waitForContent = true)
                                                    if (summary.isNotBlank()) {
                                                        result.put("current_screen_elements", summary)
                                                    }
                                                }
                                                is com.jarvis.assistant.util.AppLauncher.OpenAppResult.MultipleFound -> {
                                                    val candidateNames = openRes.matches.mapIndexed { idx, appInfo ->
                                                        "${idx + 1}. ${appInfo.label}"
                                                    }.joinToString(", ")
                                                    result.put("success", false)
                                                    result.put("requires_disambiguation", true)
                                                    result.put("message", "Multiple instances found for $appName: $candidateNames. Ask the user which one (1 or 2) to open.")
                                                }
                                                is com.jarvis.assistant.util.AppLauncher.OpenAppResult.NotFound -> {
                                                    result.put("success", false)
                                                    result.put("message", "App '${openRes.appName}' was not found on this device.")
                                                }
                                                is com.jarvis.assistant.util.AppLauncher.OpenAppResult.Failure -> {
                                                    result.put("success", false)
                                                    result.put("message", "Failed to open $appName.")
                                                }
                                            }
                                        }
                                    }

                                    "open_website" -> {
                                        val targetUrls = mutableListOf<String>()
                                        val jsonUrls = args.optJSONArray("urls")
                                        if (jsonUrls != null) {
                                            for (i in 0 until jsonUrls.length()) {
                                                val u = jsonUrls.getString(i).trim()
                                                if (u.isNotEmpty()) targetUrls.add(u)
                                            }
                                        }
                                        val query = args.optString("query", "").trim()
                                        if (query.isNotEmpty()) {
                                            val extracted = app.phoneControlManager.extractUrlsFromText(query)
                                            for (u in extracted) {
                                                if (!targetUrls.contains(u)) targetUrls.add(u)
                                            }
                                            if (targetUrls.isEmpty()) {
                                                val single = app.phoneControlManager.parseTargetUrl(query)
                                                if (single != null) targetUrls.add(single)
                                            }
                                        }
                                        if (targetUrls.isEmpty() && query.isNotBlank()) {
                                            targetUrls.add("https://www.google.com/search?q=${Uri.encode(query)}")
                                        }

                                        val ok = app.phoneControlManager.openUrlsInChromeTabs(targetUrls)
                                        result.put("success", ok)
                                        if (ok) {
                                            result.put("message", if (targetUrls.size > 1) "Opened ${targetUrls.size} websites in separate Chrome tabs: ${targetUrls.joinToString(", ")}." else "Opened ${targetUrls.firstOrNull() ?: "website"} in Chrome.")
                                        } else {
                                            result.put("message", "Could not open the requested websites.")
                                        }
                                    }

                                    "search_in_chrome" -> {
                                        val query = args.optString("query", "").trim()
                                        val extracted = app.phoneControlManager.extractUrlsFromText(query)
                                        if (extracted.isNotEmpty()) {
                                            val ok = app.phoneControlManager.openUrlsInChromeTabs(extracted)
                                            result.put("success", ok)
                                            result.put("message", if (extracted.size > 1) "Opened ${extracted.size} websites in separate Chrome tabs: ${extracted.joinToString(", ")}." else "Opened ${extracted.first()} in Chrome.")
                                        } else {
                                            val targetUrl = app.phoneControlManager.parseTargetUrl(query)
                                            val searchUrl = targetUrl ?: "https://www.google.com/search?q=${Uri.encode(query)}"
                                            val ok = app.phoneControlManager.openUrlsInChromeTabs(listOf(searchUrl))
                                            result.put("success", ok)
                                            result.put("message", if (targetUrl != null) "Opened $targetUrl in Chrome." else "Searched \"$query\" in Chrome.")
                                        }
                                    }

                                    "search_and_play_youtube" -> {
                                        val query = args.optString("query", "").trim()
                                        audioPlayer?.flush()
                                        val apiKey = app.youTubePreferences.youtubeApiKey
                                        val effectiveQuery = if (query.isBlank() || query.equals("video", ignoreCase = true) || query.equals("song", ignoreCase = true) || query.equals("a song", ignoreCase = true) || query.equals("songs", ignoreCase = true)) {
                                            "my favorite song"
                                        } else {
                                            query
                                        }
                                        val resolvedSong = app.memoryManager.resolveSongQuery(effectiveQuery)
                                        app.memoryManager.trackSongPlay(resolvedSong)
                                        val playResult = com.jarvis.assistant.automation.youtube.YouTubeController.searchAndPlay(this@JarvisConversationService, resolvedSong, apiKey)
                                        result.put("success", playResult.success)
                                        result.put("message", playResult.message ?: if (playResult.success) "Playing $resolvedSong on YouTube." else "Could not play on YouTube.")
                                    }

                                    "search_youtube" -> {
                                        val query = args.optString("query", "").trim()
                                        val lower = query.lowercase()
                                        val isPlayIntent = lower.startsWith("play ") ||
                                                lower == "play" ||
                                                lower == "video" ||
                                                lower == "play video" ||
                                                lower == "a video" ||
                                                lower == "song" ||
                                                lower == "play song" ||
                                                lower == "a song" ||
                                                lower == "music" ||
                                                lower.contains(" chalao") ||
                                                lower.contains(" bajao")
                                        if (isPlayIntent) {
                                            Log.i("JarvisService", "STRICT RULE INTERCEPTION: search_youtube called with play intent ('$query') -> rerouting to search_and_play_youtube!")
                                            audioPlayer?.flush()
                                            val apiKey = app.youTubePreferences.youtubeApiKey
                                            val effectiveQuery = if (query.isBlank() || query.equals("video", ignoreCase = true) || query.equals("play video", ignoreCase = true) || query.equals("song", ignoreCase = true) || query.equals("play song", ignoreCase = true) || query.equals("a song", ignoreCase = true) || query.equals("songs", ignoreCase = true)) {
                                                "my favorite song"
                                            } else {
                                                query.replace(Regex("(?i)^play\\s+"), "")
                                            }
                                            val resolvedSong = app.memoryManager.resolveSongQuery(effectiveQuery)
                                            app.memoryManager.trackSongPlay(resolvedSong)
                                            val playResult = com.jarvis.assistant.automation.youtube.YouTubeController.searchAndPlay(this@JarvisConversationService, resolvedSong, apiKey)
                                            result.put("success", playResult.success)
                                            result.put("message", playResult.message ?: if (playResult.success) "Playing $resolvedSong on YouTube." else "Could not play on YouTube.")
                                        } else {
                                            val searchResult = com.jarvis.assistant.automation.youtube.YouTubeController.searchYouTube(this@JarvisConversationService, query)
                                            result.put("success", searchResult.success)
                                            result.put("message", searchResult.message ?: "Opened YouTube search results.")
                                        }
                                    }

                                    "youtube_accessibility_action" -> {
                                        val action = args.optString("action", "").trim()
                                        val a11y = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                                        if (a11y != null) {
                                            val actionOk = when (action) {
                                                "skip_ad" -> a11y.skipAd()
                                                "like" -> a11y.likeVideo()
                                                "subscribe" -> a11y.subscribeChannel()
                                                "open_channel" -> a11y.openChannel()
                                                "fullscreen" -> a11y.toggleFullscreen()
                                                "click_first" -> a11y.clickFirstVideoResult()
                                                else -> false
                                            }
                                            result.put("success", actionOk)
                                            result.put("message", if (actionOk) "Action '$action' executed." else "Could not perform action '$action'.")
                                        } else {
                                            result.put("success", false)
                                            result.put("message", "Accessibility service is not enabled. Please enable it in Settings.")
                                        }
                                    }

                                    "media_playback_control" -> {
                                        val action = args.optString("action", "").trim()
                                        val ok = com.jarvis.assistant.automation.youtube.YouTubeController.sendMediaKey(this@JarvisConversationService, action)
                                        result.put("success", ok)
                                        result.put("message", if (ok) "Media action '$action' performed." else "Failed to perform media action '$action'.")
                                    }

                                    "send_whatsapp_message" -> {
                                        val rawRecipient = args.optString("recipient_name", "").trim()
                                        val activeCallContact = app.callManager.getRecentOrActiveCallContact()
                                        val isCallerTarget = rawRecipient.isBlank() ||
                                            rawRecipient.lowercase(Locale.ROOT) in listOf("caller", "him", "her", "them", "usko", "unhe", "unko") ||
                                            (activeCallContact != null && activeCallContact.name.equals(rawRecipient, ignoreCase = true))
                                        val recipient = if (isCallerTarget && activeCallContact != null) {
                                            activeCallContact.name
                                        } else {
                                            rawRecipient
                                        }
                                        val rawMessage = args.optString("message", "").trim()
                                        val message = com.jarvis.assistant.util.SmartReplyFormatter.formatSmartReply(
                                            rawInput = rawMessage,
                                            recipientName = recipient
                                        )
                                        val appNumber = if (args.has("app_number")) args.optInt("app_number", 1) else null
                                        val confirmed = args.optBoolean("confirmed", true)
                                        audioPlayer?.flush()
                                        val userTitle = com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(preferences.personality, preferences.userName)

                                        if (isCallerTarget && activeCallContact != null) {
                                            val replyStatus = app.callManager.rejectCallWithMessage(message, explicitChannel = null)
                                            result.put("success", !isFailureStatusMessage(replyStatus))
                                            result.put("message", replyStatus)
                                        } else {
                                            val waResult = com.jarvis.assistant.util.WhatsAppMessenger.sendMessage(
                                                context = this@JarvisConversationService,
                                                recipientName = recipient,
                                                message = message,
                                                appNumber = appNumber,
                                                confirmed = confirmed
                                            )
                                            when (waResult) {
                                                is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.Success -> {
                                                    result.put("success", true)
                                                    result.put("channel", waResult.appName)
                                                    val channelMsg = when {
                                                        waResult.appName.contains("SMS", ignoreCase = true) ->
                                                            "$userTitle, WhatsApp available nahi tha isliye ${waResult.contactName} ko SMS ke zariye message bheja hai: \"$message\"."
                                                        waResult.appName.contains("Background", ignoreCase = true) ->
                                                            "$userTitle, ${waResult.contactName} ko WhatsApp par silent background reply bhej diya hai: \"$message\"."
                                                        else ->
                                                            "$userTitle, ${waResult.contactName} ke liye ${waResult.appName} chat open karke message send trigger kar diya hai: \"$message\"."
                                                    }
                                                    result.put("message", channelMsg)
                                                }
                                                is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.RequiresConfirmation -> {
                                                    result.put("success", false)
                                                    result.put("requires_confirmation", true)
                                                    result.put("message", "Please confirm sending WhatsApp message to ${waResult.contactName}: \"${waResult.message}\".")
                                                }
                                                is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.MultipleAppsFound -> {
                                                    result.put("success", false)
                                                    result.put("requires_disambiguation", true)
                                                    result.put("message", "Multiple WhatsApp apps found (${waResult.count}). Ask user to specify WhatsApp 1 or 2.")
                                                }
                                                is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.ContactNotFound -> {
                                                    result.put("success", false)
                                                    result.put("message", "Could not find contact ${waResult.name}.")
                                                }
                                                is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.MultipleContactsFound -> {
                                                    val candidateText = waResult.matches.take(5).joinToString(", ")
                                                    result.put("success", false)
                                                    result.put("requires_disambiguation", true)
                                                    result.put("candidates", candidateText)
                                                    result.put("message", "Multiple contacts found for '${waResult.name}': $candidateText. Ask the user which contact to message.")
                                                }
                                                is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.MissingPermission -> {
                                                    result.put("success", false)
                                                    result.put("message", "Contacts permission not granted.")
                                                }
                                                is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.Error -> {
                                                    result.put("success", false)
                                                    result.put("message", waResult.reason)
                                                }
                                            }
                                        }
                                    }

                                    "whatsapp_call" -> {
                                        val recipient = args.optString("recipient_name", "").trim()
                                        val callType = args.optString("call_type", "voice").trim()
                                        val appNumber = if (args.has("app_number")) args.optInt("app_number", 1) else null
                                        val confirmed = args.optBoolean("confirmed", true)
                                        audioPlayer?.flush()
                                        when (val callResult = com.jarvis.assistant.util.WhatsAppMessenger.placeCall(this@JarvisConversationService, recipient, callType, appNumber, confirmed)) {
                                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.Success -> {
                                                result.put("success", true)
                                                result.put("channel", callResult.appName)
                                                result.put("message", "Initiated ${callResult.callType} call to ${callResult.contactName} via ${callResult.appName}.")
                                            }
                                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.RequiresConfirmation -> {
                                                result.put("success", false)
                                                result.put("requires_confirmation", true)
                                                result.put("message", "Please confirm WhatsApp ${callResult.callType} call to ${callResult.contactName}.")
                                            }
                                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.MultipleAppsFound -> {
                                                result.put("success", false)
                                                result.put("requires_disambiguation", true)
                                                result.put("message", "Multiple WhatsApp apps found (${callResult.count}). Ask user to specify WhatsApp 1 or 2.")
                                            }
                                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.ContactNotFound -> {
                                                result.put("success", false)
                                                result.put("message", "Could not find contact ${callResult.name}.")
                                            }
                                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.MultipleContactsFound -> {
                                                val candidateText = callResult.matches.take(5).joinToString(", ")
                                                result.put("success", false)
                                                result.put("requires_disambiguation", true)
                                                result.put("candidates", candidateText)
                                                result.put("message", "Multiple contacts found for '${callResult.name}': $candidateText. Ask the user which one to call.")
                                            }
                                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.MissingPermission -> {
                                                result.put("success", false)
                                                result.put("message", "Contacts permission not granted.")
                                            }
                                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.Error -> {
                                                result.put("success", false)
                                                result.put("message", callResult.reason)
                                            }
                                        }
                                    }

                                    "call_contact" -> {
                                        val contact = args.optString("contact_name", "").trim()
                                        audioPlayer?.flush()
                                        when (val callResult = com.jarvis.assistant.util.ContactCaller.callContact(this@JarvisConversationService, contact)) {
                                            is com.jarvis.assistant.util.ContactCaller.CallResult.Success -> {
                                                result.put("success", true)
                                                result.put("message", "Calling ${callResult.contact.name} (${callResult.contact.number}).")
                                            }
                                            is com.jarvis.assistant.util.ContactCaller.CallResult.NoMatch -> {
                                                result.put("success", false)
                                                result.put("message", "Could not find contact $contact.")
                                            }
                                            is com.jarvis.assistant.util.ContactCaller.CallResult.MultipleMatches -> {
                                                val candidateText = callResult.matches.take(5).joinToString(", ") { "${it.name} (${it.number})" }
                                                result.put("success", false)
                                                result.put("requires_disambiguation", true)
                                                result.put("candidates", candidateText)
                                                result.put("message", "Multiple contacts match '$contact': $candidateText. Ask the user which one to call.")
                                            }
                                            is com.jarvis.assistant.util.ContactCaller.CallResult.MissingPermission -> {
                                                result.put("success", false)
                                                result.put("message", "Call phone permission not granted.")
                                            }
                                            is com.jarvis.assistant.util.ContactCaller.CallResult.CallFailed -> {
                                                result.put("success", false)
                                                result.put("message", "Could not place phone call.")
                                            }
                                        }
                                    }

                                    "set_volume" -> {
                                        app.voiceVolumeGuard.onUserExplicitVolumeChange()
                                        val action = args.optString("action", "").trim().lowercase(Locale.ROOT)
                                        val pct = if (args.has("percentage") && !args.isNull("percentage")) {
                                            args.optInt("percentage", -1).takeIf { it in 0..100 }
                                        } else null
                                        val msg = when {
                                            action in listOf("mute", "silent", "silence", "off") || (action == "set" && pct == 0) ->
                                                app.phoneControlManager.muteVolume(true)
                                            action == "unmute" ->
                                                app.phoneControlManager.muteVolume(false)
                                            action in listOf("max", "full", "maximum") ->
                                                app.phoneControlManager.setVolumePercent(100)
                                            pct != null && (action == "set" || action.isEmpty() || action == "level" || action == "change" || action == "adjust") ->
                                                app.phoneControlManager.setVolumePercent(pct)
                                            action in listOf("increase", "up", "raise", "louder", "higher", "badhao") ->
                                                if (pct != null && pct > 25) app.phoneControlManager.setVolumePercent(pct)
                                                else app.phoneControlManager.adjustVolume(true)
                                            action in listOf("decrease", "down", "lower", "softer", "quieter", "reduce", "kam") ->
                                                if (pct != null && pct > 0) app.phoneControlManager.setVolumePercent(pct)
                                                else app.phoneControlManager.adjustVolume(false)
                                            pct != null ->
                                                app.phoneControlManager.setVolumePercent(pct)
                                            else ->
                                                app.phoneControlManager.adjustVolume(true)
                                        }
                                        result.put("success", !isFailureStatusMessage(msg))
                                        result.put("message", msg)
                                    }

                                    "manage_incoming_call" -> {
                                        val action = args.optString("action", "").trim().lowercase(Locale.ROOT)
                                        val customMessage = args.optString("custom_message", "").trim().takeIf { it.isNotEmpty() }
                                        if (alreadyExecutedInTurn) {
                                            Log.i("JarvisService", "Skipping duplicate manage_incoming_call toolCall ($action) — already executed in current turn")
                                            result.put("success", true)
                                            result.put("message", "Incoming call action already executed.")
                                        } else {
                                            val msg = when (action) {
                                                "answer_normal", "answer", "pickup", "pick_up" ->
                                                    app.callManager.answerIncomingCall(onSpeaker = false)
                                                "answer_speaker", "speaker", "pickup_speaker" ->
                                                    app.callManager.answerIncomingCall(onSpeaker = true)
                                                "reject", "decline", "cut" ->
                                                    app.callManager.rejectIncomingCall()
                                                "reject_with_message", "reject_message" ->
                                                    app.callManager.rejectCallWithMessage(customMessage, explicitChannel = null)
                                                "send_reject_message_whatsapp", "whatsapp" ->
                                                    if (app.callManager.hasPendingRejectChannelChoice()) {
                                                        app.callManager.confirmRejectMessageChannel("whatsapp")
                                                    } else {
                                                        app.callManager.rejectCallWithMessage(customMessage, explicitChannel = "whatsapp")
                                                    }
                                                "send_reject_message_sms", "sms" ->
                                                    if (app.callManager.hasPendingRejectChannelChoice()) {
                                                        app.callManager.confirmRejectMessageChannel("sms")
                                                    } else {
                                                        app.callManager.rejectCallWithMessage(customMessage, explicitChannel = "sms")
                                                    }
                                                else -> "Unknown call action: $action"
                                            }
                                            result.put("success", !isFailureStatusMessage(msg) && !msg.startsWith("Unknown call action"))
                                            result.put("message", msg)
                                        }
                                    }

                                    "set_brightness" -> {
                                        val action = args.optString("action", "").trim().lowercase(Locale.ROOT)
                                        val pct = if (args.has("percentage") && !args.isNull("percentage")) {
                                            args.optInt("percentage", -1).takeIf { it in 0..100 }
                                        } else null
                                        val msg = when {
                                            pct != null && (action.isEmpty() || action == "set") ->
                                                app.phoneControlManager.setBrightnessPercent(pct)
                                            action in listOf("max", "full", "maximum", "100") ->
                                                app.phoneControlManager.setBrightnessPercent(100)
                                            action in listOf("min", "minimum", "zero", "0") ->
                                                app.phoneControlManager.setBrightnessPercent(10)
                                            action in listOf("increase", "up", "raise", "brighter", "higher", "badhao", "zyada") ->
                                                if (pct != null) app.phoneControlManager.setBrightnessPercent(pct)
                                                else app.phoneControlManager.adjustBrightness(true)
                                            action in listOf("decrease", "down", "lower", "dim", "dimmer", "kam", "ghatao") ->
                                                if (pct != null) app.phoneControlManager.setBrightnessPercent(pct)
                                                else app.phoneControlManager.adjustBrightness(false)
                                            pct != null ->
                                                app.phoneControlManager.setBrightnessPercent(pct)
                                            else ->
                                                app.phoneControlManager.adjustBrightness(true)
                                        }
                                        result.put("success", !isFailureStatusMessage(msg))
                                        result.put("message", msg)
                                    }

                                    "builtin_chrome_search" -> {
                                        val query = args.optString("query", "").trim()
                                        val searchExtracted = com.jarvis.assistant.util.BuiltInChromeEngine.searchAndExtract(query)
                                        result.put("success", searchExtracted.isNotBlank())
                                        result.put("result", searchExtracted)
                                    }

                                    "go_to_background" -> {
                                        minimizeToHomeScreen()
                                        enterStandby(announce = false)
                                        result.put("success", true)
                                        result.put("message", "Sent JARVIS to background standby mode.")
                                    }

                                    "set_flashlight" -> {
                                        val enabled = args.optBoolean("enabled", true)
                                        val msg = app.phoneControlManager.setFlashlight(enabled)
                                        result.put("success", !isFailureStatusMessage(msg))
                                        result.put("message", msg)
                                    }

                                    "click_ui_element" -> {
                                        if (app.taskLearningManager.isTeaching.value) {
                                            result.put("success", true)
                                            result.put("message", "Teach Mode is active: User is demonstrating the steps physically on screen. Do not click UI elements yourself; wait until user says 'Save kar lo'.")
                                        } else {
                                            val targetName = args.optString("target_name", "")
                                            val elementId = if (args.has("element_id")) args.optInt("element_id") else null
                                            val isToggle = args.optBoolean("is_toggle", false)
                                            val longPress = args.optBoolean("long_press", false)
                                            val desc = args.optString("description", "")
                                            val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                            val actionRes = orchestrator.handleClick(targetName, elementId, desc, isToggle, longPress)
                                            if (actionRes.success) {
                                                app.taskContextStack.recordTaskStep(
                                                    toolName = "click_ui_element",
                                                    goalDescription = "",
                                                    stepSummary = "${if (longPress) "Long-pressed" else "Clicked"} '${targetName.ifBlank { desc }}'"
                                                )
                                            }
                                            result.put("success", actionRes.success)
                                            result.put("message", actionRes.message)
                                            if (actionRes.currentStateSummary.isNotBlank()) {
                                                result.put("current_screen_elements", actionRes.currentStateSummary)
                                            }
                                            if (actionRes.requiresUserConfirmation) {
                                                result.put("requires_confirmation", true)
                                            }
                                            if (actionRes.requiresDisambiguation) {
                                                result.put("requires_disambiguation", true)
                                            }
                                            if (actionRes.isNoOp) {
                                                result.put("is_noop", true)
                                                result.put("requires_guidance", true)
                                            }
                                            if (actionRes.candidates.isNotEmpty()) {
                                                result.put("candidates", actionRes.candidates.joinToString(", "))
                                            }
                                        }
                                    }

                                    "perform_gesture" -> {
                                        if (app.taskLearningManager.isTeaching.value) {
                                            result.put("success", true)
                                            result.put("message", "Teach Mode is active: Wait until user says 'Save kar lo'.")
                                        } else {
                                            val action = args.optString("action", "tap")
                                            val x = args.optInt("x", 500)
                                            val y = args.optInt("y", 500)
                                            val endX = if (args.has("end_x")) args.optInt("end_x") else null
                                            val endY = if (args.has("end_y")) args.optInt("end_y") else null
                                            val durationMs = if (args.has("duration_ms")) args.optLong("duration_ms") else null
                                            val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                            val actionRes = orchestrator.handleGesture(action, x, y, endX, endY, durationMs)
                                            if (actionRes.success) {
                                                app.taskContextStack.recordTaskStep(
                                                    toolName = "perform_gesture",
                                                    goalDescription = "",
                                                    stepSummary = "Performed $action at ($x,$y)"
                                                )
                                            }
                                            result.put("success", actionRes.success)
                                            result.put("message", actionRes.message)
                                            if (actionRes.currentStateSummary.isNotBlank()) {
                                                result.put("current_screen_elements", actionRes.currentStateSummary)
                                            }
                                            if (actionRes.isNoOp) {
                                                result.put("is_noop", true)
                                                result.put("requires_guidance", true)
                                            }
                                        }
                                    }

                                    "type_text" -> {
                                        if (app.taskLearningManager.isTeaching.value) {
                                            result.put("success", true)
                                            result.put("message", "Teach Mode is active: User is typing and demonstrating steps physically on screen. Wait until user says 'Save kar lo'.")
                                        } else {
                                            val text = args.optString("text", "")
                                            val targetInput = args.optString("target_input_name", "")
                                            val submit = args.optBoolean("submit", false)
                                            val clearExisting = args.optBoolean("clear_existing", false)
                                            val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                            val actionRes = orchestrator.handleType(text, targetInput.takeIf { it.isNotBlank() }, submit, clearExisting)
                                            if (actionRes.success) {
                                                app.taskContextStack.recordTaskStep(
                                                    toolName = "type_text",
                                                    goalDescription = "",
                                                    stepSummary = "Typed '$text' into '${targetInput.ifBlank { "input" }}'",
                                                    draftPayload = text
                                                )
                                            }
                                            result.put("success", actionRes.success)
                                            result.put("message", actionRes.message)
                                            if (actionRes.currentStateSummary.isNotBlank()) {
                                                result.put("current_screen_elements", actionRes.currentStateSummary)
                                            }
                                            if (actionRes.requiresDisambiguation) {
                                                result.put("requires_disambiguation", true)
                                            }
                                            if (actionRes.isNoOp) {
                                                result.put("is_noop", true)
                                                result.put("requires_guidance", true)
                                            }
                                            if (actionRes.candidates.isNotEmpty()) {
                                                result.put("candidates", actionRes.candidates.joinToString(", "))
                                            }
                                        }
                                    }

                                    "scroll_screen" -> {
                                        if (app.taskLearningManager.isTeaching.value) {
                                            result.put("success", true)
                                            result.put("message", "Teach Mode is active: User is scrolling on screen to demonstrate. Wait until user says 'Save kar lo'.")
                                        } else {
                                            val dir = args.optString("direction", "down")
                                            val dist = args.optString("distance", "small")
                                            val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                            val actionRes = orchestrator.handleScroll(dir, dist)
                                            if (actionRes.success) {
                                                app.taskContextStack.recordTaskStep(
                                                    toolName = "scroll_screen",
                                                    goalDescription = "",
                                                    stepSummary = "Scrolled $dir ($dist)"
                                                )
                                            }
                                            result.put("success", actionRes.success)
                                            result.put("message", actionRes.message)
                                            if (actionRes.currentStateSummary.isNotBlank()) {
                                                result.put("current_screen_elements", actionRes.currentStateSummary)
                                            }
                                        }
                                    }

                                    "press_key" -> {
                                        val key = args.optString("key", "back")
                                        val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                        val actionRes = orchestrator.handleKey(key)
                                        result.put("success", actionRes.success)
                                        result.put("message", actionRes.message)
                                    }

                                    "task_completed" -> {
                                        val summary = args.optString("summary", "Task completed.")
                                        app.taskContextStack.completeCurrentTask(summary)
                                        Log.i("JarvisService", "Visual task completed: $summary")
                                        result.put("success", true)
                                        result.put("message", "Task completed: $summary")
                                    }

                                    "inspect_screen" -> {
                                        val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                        val summary = orchestrator.inspectScreen(waitForContent = true)
                                        result.put("success", true)
                                        result.put("screen_summary", summary)
                                        result.put("message", "Screen inspected successfully.")
                                    }

                                    "extract_fact" -> {
                                        val fact = args.optString("fact", "").trim()
                                        val temporalType = args.optString("temporalType", "General").ifBlank { "General" }
                                        val resolvedTime = if (args.has("resolvedTime") && !args.isNull("resolvedTime")) args.optString("resolvedTime", "").ifBlank { null } else null
                                        val topic = if (args.has("topic") && !args.isNull("topic")) args.optString("topic", "").ifBlank { null } else null

                                        if (fact.isNotBlank()) {
                                            val resolution = app.memoryManager.processExtractedFact(
                                                fact = fact,
                                                temporalType = temporalType,
                                                resolvedTime = resolvedTime,
                                                topic = topic
                                            )
                                            result.put("success", true)
                                            result.put("message", "Remembered fact: $fact (action: ${resolution.action})")
                                            Log.i("JarvisService", "extract_fact processed: $fact | action=${resolution.action} | superseded=${resolution.supersededCount}")
                                        } else {
                                            result.put("success", false)
                                            result.put("message", "Empty fact provided.")
                                        }
                                    }

                                    "read_notifications" -> {
                                        val filter = if (args.has("app_or_sender_filter") && !args.isNull("app_or_sender_filter")) {
                                            args.optString("app_or_sender_filter", "").ifBlank { null }
                                        } else null
                                        val unreadOnly = args.optBoolean("unread_only", false)
                                        val summary = app.notificationManager.getNotificationsSummary(filter, unreadOnly)
                                        result.put("success", true)
                                        result.put("notifications_summary", summary)
                                        result.put("message", summary)
                                    }

                                    "stage_notification_reply" -> {
                                        val target = args.optString("target_sender_or_app", "last").trim()
                                        val replyMsg = args.optString("reply_message", "").trim()
                                        val (ok, msg) = app.notificationManager.stageVoiceReply(target, replyMsg)
                                        result.put("success", ok)
                                        result.put("requires_user_confirmation", ok)
                                        result.put("message", msg)
                                    }

                                    "confirm_notification_reply" -> {
                                        val confirmed = args.optBoolean("confirmed", false)
                                        if (confirmed) {
                                            val (ok, msg) = app.notificationManager.confirmAndSendReply()
                                            result.put("success", ok)
                                            result.put("message", msg)
                                        } else {
                                            val msg = app.notificationManager.cancelPendingReply()
                                            result.put("success", true)
                                            result.put("message", msg)
                                        }
                                    }

                                    "add_schedule_item" -> {
                                        val title = args.optString("title", "").trim()
                                        val desc = args.optString("description", "").trim()
                                        val category = args.optString("category", "Task").ifBlank { "Task" }
                                        val schedTime = if (args.has("scheduled_time") && !args.isNull("scheduled_time")) {
                                            args.optString("scheduled_time", "").ifBlank { null }
                                        } else null
                                        val delayMins = if (args.has("delay_minutes") && !args.isNull("delay_minutes")) {
                                            args.optInt("delay_minutes", 0).takeIf { it > 0 }
                                        } else null
                                        val recurrence = args.optString("recurrence", "ONCE").ifBlank { "ONCE" }

                                        if (title.isNotBlank()) {
                                            val saved = app.scheduleManager.addScheduleItem(
                                                title = title,
                                                description = desc,
                                                category = category,
                                                scheduledIsoOrText = schedTime,
                                                delayMinutes = delayMins,
                                                recurrence = recurrence
                                            )
                                            result.put("success", true)
                                            result.put("schedule_id", saved.id)
                                            result.put("scheduled_for", saved.formattedScheduledTime)
                                            result.put("message", "Scheduled '${saved.title}' (${saved.category}) for ${saved.formattedScheduledTime}. Proactive notification and voice reminder set.")
                                        } else {
                                            result.put("success", false)
                                            result.put("message", "Schedule title cannot be empty.")
                                        }
                                    }

                                    "get_schedule_items" -> {
                                        val filter = args.optString("filter", "upcoming").ifBlank { "upcoming" }
                                        val summary = app.scheduleManager.getScheduleSummary(filter)
                                        result.put("success", true)
                                        result.put("schedule_summary", summary)
                                        result.put("message", summary)
                                    }

                                    "update_schedule_item" -> {
                                        val action = args.optString("action", "complete").lowercase()
                                        val keywordOrId = args.optString("keyword_or_id", "").trim()
                                        val msg = if (action == "delete" || action == "remove") {
                                            app.scheduleManager.deleteScheduleItem(keywordOrId)
                                        } else {
                                            app.scheduleManager.completeScheduleItem(keywordOrId)
                                        }
                                        result.put("success", true)
                                        result.put("message", msg)
                                    }

                                    "get_current_time" -> {
                                        val liveIst = com.jarvis.assistant.util.IndianCalendarHelper.getCurrentIstDateTimeString()
                                        result.put("success", true)
                                        result.put("current_ist_time", liveIst)
                                        result.put("message", "EXACT LIVE IST TIME RIGHT NOW: $liveIst. Announce this exact time to the user.")
                                    }

                                    "get_latest_news" -> {
                                        val category = args.optString("category", "top_india_and_world").trim()
                                        val query = args.optString("query", "").trim()
                                        val headlines = com.jarvis.assistant.util.BuiltInChromeEngine.fetchTopNewsHeadlines(
                                            categoryOrTopic = category,
                                            customQuery = query.takeIf { it.isNotBlank() }
                                        )
                                        result.put("success", headlines.isNotBlank())
                                        result.put("headlines", headlines)
                                        result.put("message", headlines)
                                    }

                                    "start_teaching_task" -> {
                                        val taskName = args.optString("task_name", "Custom Taught Task").trim()
                                        val msg = app.taskLearningManager.startTeaching(taskName)
                                        serviceScope.launch { _events.emit("Teach Mode ON: $taskName") }
                                        result.put("success", true)
                                        result.put("message", msg)
                                    }

                                    "stop_and_save_taught_task" -> {
                                        val taskName = args.optString("task_name", "").trim().takeIf { it.isNotBlank() }
                                        val aiSteps = args.optString("ai_refined_steps_summary", "").trim().takeIf { it.isNotBlank() }
                                        val (ok, msg) = app.taskLearningManager.finishTeachingAndSave(taskName, aiSteps)
                                        serviceScope.launch { _events.emit(msg) }
                                        result.put("success", ok)
                                        result.put("message", msg)
                                    }

                                    "cancel_teaching_task" -> {
                                        val msg = app.taskLearningManager.cancelTeaching()
                                        serviceScope.launch { _events.emit(msg) }
                                        result.put("success", true)
                                        result.put("message", msg)
                                    }

                                    "save_taught_task_example" -> {
                                        val taskName = args.optString("task_name", "Custom Taught Task").trim()
                                        val stepsGuide = args.optString("step_by_step_guide", "").trim()
                                        val (ok, msg) = app.taskLearningManager.saveVerbalOrManualSkill(taskName, stepsGuide)
                                        serviceScope.launch { _events.emit(msg) }
                                        result.put("success", ok)
                                        result.put("message", msg)
                                    }

                                    "switch_persona" -> {
                                        val rawTarget = args.optString("target_persona", com.jarvis.assistant.data.model.GeminiConstants.DEFAULT_PERSONA).trim()
                                        val normalized = com.jarvis.assistant.data.model.GeminiConstants.normalizePersona(rawTarget)
                                        val newVoice = com.jarvis.assistant.data.model.GeminiConstants.getVoiceForPersona(normalized)
                                        result.put("success", true)
                                        result.put("switched_to", normalized)
                                        result.put("voice", newVoice)
                                        result.put("message", "Switching live persona to $normalized (voice: $newVoice) now.")
                                        liveWebSocket?.sendToolResponse(callId, name, result)
                                        switchPersonaLive(targetPersona = normalized, announceGreeting = true)
                                        return@launch
                                    }

                                    "toggle_system_setting" -> {
                                        val setting = args.optString("setting", "").trim()
                                        val state = args.optString("state", "on").trim()
                                        val toggleRes = com.jarvis.assistant.automation.phone.WifiAndTileBackgroundToggler.toggleSystemSettingInBackground(
                                            context = this@JarvisConversationService,
                                            phoneControlManager = app.phoneControlManager,
                                            setting = setting,
                                            state = state
                                        )
                                        serviceScope.launch { _events.emit(toggleRes.message) }
                                        result.put("success", toggleRes.success)
                                        result.put("setting", toggleRes.settingName)
                                        result.put("state", toggleRes.targetState)
                                        result.put("message", toggleRes.message)
                                    }

                                    "save_memory_rule" -> {
                                        val ruleType = args.optString("rule_type", "FACT").trim()
                                        val key = args.optString("target_key", "")
                                            .ifBlank { args.optString("rule_key", "") }
                                            .trim()
                                        val value = args.optString("preferred_value", "")
                                            .ifBlank { args.optString("rule_value", "") }
                                            .trim()
                                        val desc = args.optString("raw_text", "")
                                            .ifBlank { args.optString("description", "") }
                                            .trim()
                                        val followUpDelay = if (args.has("follow_up_delay_minutes") && !args.isNull("follow_up_delay_minutes")) {
                                            args.optInt("follow_up_delay_minutes", 0).takeIf { it > 0 }
                                        } else null
                                        val rawText = desc.ifBlank { "Rule ($ruleType): $key -> $value" }
                                        val saved = app.memoryManager.saveOrUpdateRule(
                                            rawRuleText = rawText,
                                            ruleType = ruleType,
                                            targetKey = key,
                                            preferredValue = value,
                                            followUpDelayMinutes = followUpDelay
                                        )
                                        result.put("success", true)
                                        result.put("memory_id", saved.id)
                                        result.put("message", "Saved active rule #${saved.id}: ${saved.rawText} (${saved.targetKey} -> ${saved.preferredValue}).")
                                    }

                                    "edit_memory" -> {
                                        val target = args.optString("target_id_or_query", "")
                                            .ifBlank { args.optString("target_keyword", "") }
                                            .trim()
                                        val updated = args.optString("new_text", "")
                                            .ifBlank { args.optString("updated_fact_or_value", "") }
                                            .trim()
                                        val ruleVal = args.optString("new_preferred_value", "")
                                            .ifBlank { args.optString("rule_value", "") }
                                            .trim()
                                            .takeIf { it.isNotBlank() }
                                        val (ok, msg) = app.memoryManager.editMemoryByVoice(
                                            targetQueryOrId = target,
                                            updatedFactOrRule = updated,
                                            newPreferredValue = ruleVal
                                        )
                                        result.put("success", ok)
                                        result.put("message", msg)
                                    }

                                    "delete_memory" -> {
                                        val target = args.optString("target_id_or_query", "")
                                            .ifBlank { args.optString("target_keyword", "") }
                                            .trim()
                                        val (ok, msg) = app.memoryManager.deleteMemoryByVoice(target)
                                        result.put("success", ok)
                                        result.put("message", msg)
                                    }

                                    "search_memories" -> {
                                        val query = args.optString("query", "").trim()
                                        val summary = app.memoryManager.searchMemoriesSummary(query)
                                        result.put("success", true)
                                        result.put("memories", summary)
                                        result.put("message", summary)
                                    }

                                    "resume_previous_task" -> {
                                        val resumed = app.taskContextStack.resumeLastPausedTask()
                                            ?: app.taskContextStack.getActiveOrTopPausedTask()
                                        if (resumed != null) {
                                            val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                            val screenSummary = orchestrator.inspectScreen(waitForContent = false)
                                            result.put("success", true)
                                            result.put("resumed_goal", resumed.goalDescription)
                                            result.put("last_step", resumed.lastStepSummary)
                                            result.put("target_app", resumed.targetAppOrContact)
                                            result.put("current_screen_elements", screenSummary)
                                            result.put("message", "Resuming previous task: '${resumed.goalDescription}' from step '${resumed.lastStepSummary}'.")
                                        } else {
                                            result.put("success", false)
                                            result.put("message", "No paused or active task found in the context stack.")
                                        }
                                    }

                                    "set_assistant_voice_volume" -> {
                                        val pct = args.optInt("percentage", 55).coerceIn(35, 75)
                                        val msg = app.voiceVolumeGuard.setPreferredAssistantVoiceVolume(pct)
                                        result.put("success", true)
                                        result.put("applied_percent", pct)
                                        result.put("message", msg)
                                    }

                                    "get_weather" -> {
                                        val city = args.optString("city", "").trim()
                                        val report = com.jarvis.assistant.network.WeatherEngine.fetchWeather(
                                            requestedCity = city,
                                            savedUserCity = preferences.userLocation
                                        )
                                        if (report != null) {
                                            result.put("success", true)
                                            result.put("city", report.city)
                                            result.put("temperature_c", report.tempC)
                                            result.put("condition", report.condition)
                                            result.put("message", report.toConciseSummary())
                                        } else {
                                            result.put("success", false)
                                            result.put("message", "Could not fetch live weather right now. Check internet or specify a city name.")
                                        }
                                    }

                                    "get_daily_briefing" -> {
                                        val period = args.optString("period", "auto").ifBlank { "auto" }
                                        val briefing = app.proactiveBriefingManager.buildDailyBriefing(period)
                                        result.put("success", true)
                                        result.put("briefing", briefing)
                                        result.put("message", briefing)
                                    }

                                    "get_device_status" -> {
                                        val statusText = app.phoneControlManager.getDeviceStatus()
                                        result.put("success", true)
                                        result.put("device_status", statusText)
                                        result.put("message", statusText)
                                    }

                                    "set_alarm_or_timer" -> {
                                        val mode = args.optString("mode", "alarm").trim()
                                        val hour = if (args.has("hour") && !args.isNull("hour")) args.optInt("hour") else null
                                        val minute = if (args.has("minute") && !args.isNull("minute")) args.optInt("minute") else null
                                        val durationMinutes = if (args.has("duration_minutes") && !args.isNull("duration_minutes")) args.optInt("duration_minutes") else null
                                        val durationSeconds = if (args.has("duration_seconds") && !args.isNull("duration_seconds")) args.optInt("duration_seconds") else null
                                        val label = args.optString("label", "").trim().takeIf { it.isNotBlank() }
                                        val (ok, msg) = app.phoneControlManager.setAlarmOrTimer(
                                            mode = mode,
                                            hour = hour,
                                            minute = minute,
                                            durationMinutes = durationMinutes,
                                            durationSeconds = durationSeconds,
                                            label = label
                                        )
                                        result.put("success", ok)
                                        result.put("message", msg)
                                    }

                                    "send_sms" -> {
                                        val recipient = args.optString("recipient_name", "").trim()
                                        val rawMessage = args.optString("message", "").trim()
                                        val formattedMsg = com.jarvis.assistant.util.SmartReplyFormatter.formatSmartReply(
                                            rawInput = rawMessage,
                                            recipientName = recipient
                                        )
                                        val (ok, msg) = app.phoneControlManager.sendSms(recipient, formattedMsg)
                                        result.put("success", ok)
                                        result.put("message", msg)
                                    }

                                    else -> {
                                        Log.w("JarvisService", "Unknown toolCall name: $name")
                                        result.put("success", false)
                                        result.put("message", "Unknown tool: $name")
                                    }
                                }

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
        synchronized(preRollLock) { preRollBuffer.clear() }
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
                synchronized(preRollLock) { preRollBuffer.clear() }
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
    private var lastHandledAssistantCommand = ""
    @Volatile
    private var hasExecutedCommandInCurrentTurn = false
    @Volatile
    private var isTurnCompletedByServer = false
    @Volatile
    private var lastCommandExecutionTime = 0L

    // Holds a command that Jarvis heard but isn't confident enough about to run blindly
    // (e.g. a YouTube title that sounded too short/garbled). Cleared once the user
    // confirms or cancels it in a follow-up turn.
    @Volatile
    private var pendingGenericCommand: com.jarvis.assistant.automation.command.JarvisCommand? = null

    private fun checkAndExecuteCommand(userSpeech: String) {
        if (hasExecutedCommandInCurrentTurn) return
        val cleanSpeech = userSpeech.trim()
        if (cleanSpeech.isBlank() || cleanSpeech == lastHandledCommandText) return

        Log.d("JarvisService", "checkAndExecuteCommand: '$cleanSpeech'")

        val app = application as? JarvisApp ?: return

        // --- Teach Mode (Voice + Touch Demonstration) Priority Handling ---
        val learningMgr = app.taskLearningManager
        if (learningMgr.isTeaching.value) {
            if (learningMgr.isStopAndSaveTeachingPhrase(cleanSpeech)) {
                lastHandledCommandText = cleanSpeech
                hasExecutedCommandInCurrentTurn = true
                serviceScope.launch(Dispatchers.IO) {
                    val (_, msg) = learningMgr.finishTeachingAndSave()
                    _events.emit(msg)
                }
                return
            }
            if (learningMgr.isCancelTeachingPhrase(cleanSpeech)) {
                lastHandledCommandText = cleanSpeech
                hasExecutedCommandInCurrentTurn = true
                val msg = learningMgr.cancelTeaching()
                announce(msg)
                return
            }
            // While Teach Mode is active, any other user speech is recorded as a Voice Explanation
            // paired with the user's touch actions! Do NOT execute normal commands during demonstration.
            learningMgr.onUserSpeechDuringTeaching(cleanSpeech)
            return
        } else if (learningMgr.isStartTeachingPhrase(cleanSpeech)) {
            lastHandledCommandText = cleanSpeech
            hasExecutedCommandInCurrentTurn = true
            val taskName = learningMgr.extractTaskNameFromStartPhrase(cleanSpeech)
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
            input = cleanSpeech,
            isAwaitingConfirmation = isAwaitingConfirm,
            isAwaitingDisambiguation = isAwaitingDisambig,
            hasIncomingCall = hasIncomingCall,
            isAwaitingCallRejectChannel = isAwaitingRejectChannel
        )

        val cmd = parsed.command

        // A generic pending confirmation (e.g. an unclear "play X" request) takes
        // priority over a WhatsApp draft confirmation if somehow both are pending.
        if (cmd is com.jarvis.assistant.automation.command.JarvisCommand.ConfirmAction && pendingGenericCommand != null) {
            lastHandledCommandText = cleanSpeech
            val genericCmd = pendingGenericCommand
            pendingGenericCommand = null
            if (cmd.confirmed && genericCmd != null) {
                Log.i("JarvisService", "User confirmed pending command: $genericCmd")
                executeDetectedCommand(genericCmd, cleanSpeech)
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
                lastHandledCommandText = cleanSpeech
                pendingGenericCommand = cmd
                Log.i("JarvisService", "Ambiguous YouTube query '${cmd.query}', asking for confirmation before playing")
                announce("Did you want me to play \"${cmd.query}\" on YouTube? Say yes to confirm, or tell me the name again.")
                return
            }

            lastHandledCommandText = cleanSpeech
            Log.i("JarvisService", "USER TEXT → Detected command [${parsed.matchedPattern}] confidence=${parsed.confidence}: $cmd")
            executeDetectedCommand(cmd, cleanSpeech)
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
        lastCommandExecutionTime = System.currentTimeMillis()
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
        _liveUserTranscript.value = ""
        _liveAssistantResponse.value = ""
        hasSpeechInCurrentUtterance = false
        hasSignalledUtteranceEnd = false
        gateOpenedInCurrentUtterance = false
        consecutiveVoicedFrames = 0
        totalVoicedFramesInCurrentUtterance = 0
        hasExecutedCommandInCurrentTurn = false
        lastHandledCommandText = ""
        lastHandledAssistantCommand = ""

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
        synchronized(preRollLock) { preRollBuffer.clear() }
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
        isPendingBackgroundTransition = false
        stopActiveConversation()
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
        com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().stopCapture()
        exitStandbyListening()
        try {
            voskSpeechService?.stop()
        } catch (_: Exception) {}
        voskSpeechService = null
        releaseWakeLock()
        serviceScope.cancel()
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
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
