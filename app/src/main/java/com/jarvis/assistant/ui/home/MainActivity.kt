package com.jarvis.assistant.ui.home

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.databinding.ActivityMainBinding
import com.jarvis.assistant.ui.chat.ChatHistoryBottomSheet
import com.jarvis.assistant.ui.orb.OrbHelper
import com.jarvis.assistant.ui.settings.SettingsActivity
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()
    private lateinit var orbHelper: OrbHelper

    private val requestAllRuntimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        com.jarvis.assistant.JarvisApp.instance.callManager.refreshTelephonyListener()
        if (PermissionHelper.hasRecordAudioPermission(this)) {
            checkPermissionsAndStart(skipRuntimePromptIfAlreadyAsked = true)
        } else {
            Toast.makeText(
                this,
                "Microphone permission is required for voice conversation.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val mediaProjectionManager by lazy {
        getSystemService(MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            try {
                // Elevate foreground service to include MEDIA_PROJECTION (Android 14/15 requirement)
                val elevated = JarvisConversationService.elevateToMediaProjection()
                if (elevated) {
                    val projection = mediaProjectionManager.getMediaProjection(result.resultCode, result.data!!)
                    if (projection != null) {
                        val metrics = resources.displayMetrics
                        JarvisConversationService.startScreenCapture(projection, metrics)
                        JarvisConversationService.completeScreenCaptureConsent(true)
                        Toast.makeText(this, "JARVIS Screen Vision Active", Toast.LENGTH_SHORT).show()
                        orbHelper.updateScreenShareState(true)
                    } else {
                        JarvisConversationService.demoteFromMediaProjection()
                        JarvisConversationService.completeScreenCaptureConsent(false)
                        Toast.makeText(this, "Screen capture unavailable", Toast.LENGTH_SHORT).show()
                        orbHelper.updateScreenShareState(false)
                    }
                } else {
                    val serviceIntent = Intent(this, JarvisConversationService::class.java).apply {
                        action = JarvisConversationService.ACTION_START_SCREEN_CAPTURE
                        putExtra(JarvisConversationService.EXTRA_PROJECTION_RESULT_CODE, result.resultCode)
                        putExtra(JarvisConversationService.EXTRA_PROJECTION_RESULT_DATA, result.data)
                    }
                    androidx.core.content.ContextCompat.startForegroundService(this, serviceIntent)
                    JarvisConversationService.completeScreenCaptureConsent(true)
                    Toast.makeText(this, "Activating JARVIS Screen Vision...", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "Error starting MediaProjection: ${e.message}", e)
                JarvisConversationService.demoteFromMediaProjection()
                JarvisConversationService.completeScreenCaptureConsent(false)
                Toast.makeText(this, "Screen capture failed: ${e.message}", Toast.LENGTH_LONG).show()
                orbHelper.updateScreenShareState(false)
            }
        } else {
            JarvisConversationService.completeScreenCaptureConsent(false)
            Toast.makeText(this, "Screen capture permission denied.", Toast.LENGTH_SHORT).show()
            orbHelper.updateScreenShareState(false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        com.jarvis.assistant.ui.theme.LiquidGlassSystemUi.applySystemBarsAndWebViewTheme(this, binding.webViewOrb)
        setupOrb()
        observeViewModel()
        handleAutoScreenVisionIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAutoScreenVisionIntent(intent)
    }

    private fun handleAutoScreenVisionIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(JarvisConversationService.EXTRA_REQUEST_SCREEN_VISION, false) == true) {
            intent.removeExtra(JarvisConversationService.EXTRA_REQUEST_SCREEN_VISION)
            if (!JarvisConversationService.isScreenSharing.value) {
                screenCaptureLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
            } else {
                JarvisConversationService.completeScreenCaptureConsent(true)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        com.jarvis.assistant.ui.theme.LiquidGlassSystemUi.applySystemBarsAndWebViewTheme(this, binding.webViewOrb)
        viewModel.refreshSettings()
    }

    private fun setupOrb() {
        orbHelper = OrbHelper(binding.webViewOrb, object : OrbHelper.OrbListener {
            override fun onOrbClicked() {
                handleMicOrOrbClick()
            }

            override fun onMicClicked() {
                handleMicOrOrbClick()
            }

            override fun onPowerClicked() {
                handlePowerClick()
            }

            override fun onSettingsClicked() {
                startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
            }

            override fun onHistoryClicked() {
                showChatHistory()
            }

            override fun onScreenShareClicked() {
                handleScreenShareToggle()
            }
        })
        orbHelper.setup()
    }

    private var lastScreenShareToggleTime = 0L
    private var hasPromptedRuntimePermissions = false
    private var hasPromptedBatteryOptimization = false

    private fun handleScreenShareToggle() {
        val now = System.currentTimeMillis()
        if (now - lastScreenShareToggleTime < 800L) return
        lastScreenShareToggleTime = now

        if (JarvisConversationService.isScreenSharing.value) {
            JarvisConversationService.stopScreenCapture()
            orbHelper.updateScreenShareState(false)
            Toast.makeText(this, "Screen Vision Disabled", Toast.LENGTH_SHORT).show()
        } else {
            if (!JarvisConversationService.isSessionOn.value) {
                checkPermissionsAndStart()
                Toast.makeText(this, "Starting session — tap Vision again once Online", Toast.LENGTH_SHORT).show()
                return
            }
            screenCaptureLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
        }
    }

    private fun handlePowerClick() {
        if (JarvisConversationService.isSessionOn.value) {
            viewModel.toggleSession()
        } else {
            checkPermissionsAndStart()
        }
    }

    private fun handleMicOrOrbClick() {
        if (!JarvisConversationService.isSessionOn.value) {
            checkPermissionsAndStart()
        } else if (JarvisConversationService.conversationState.value == com.jarvis.assistant.data.model.ConversationState.SPEAKING) {
            JarvisConversationService.interruptPlayback()
        } else {
            viewModel.toggleMicMute()
        }
    }

    private fun showChatHistory() {
        ChatHistoryBottomSheet.newInstance().show(
            supportFragmentManager,
            ChatHistoryBottomSheet.TAG
        )
    }

    private fun checkPermissionsAndStart(skipRuntimePromptIfAlreadyAsked: Boolean = false) {
        val hasMic = PermissionHelper.hasRecordAudioPermission(this)
        val missingRuntimePerms = PermissionHelper.getMissingRuntimePermissions(this)

        // Always require RECORD_AUDIO; prompt once for optional runtime permissions if missing
        if (!hasMic || (missingRuntimePerms.isNotEmpty() && !skipRuntimePromptIfAlreadyAsked && !hasPromptedRuntimePermissions)) {
            hasPromptedRuntimePermissions = true
            requestAllRuntimePermissionsLauncher.launch(missingRuntimePerms)
            return
        }

        if (!PermissionHelper.hasBatteryOptimizationPermission(this) && !hasPromptedBatteryOptimization) {
            hasPromptedBatteryOptimization = true
            showBatteryPermissionDialog()
            return
        }

        viewModel.toggleSession()
    }

    private fun showBatteryPermissionDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Unrestricted Battery Recommended")
            .setMessage("Unrestricted Battery access helps Jarvis stay active in the background and respond to wake words reliably.\n\nAllow now or continue directly.")
            .setPositiveButton("ALLOW") { _, _ ->
                PermissionHelper.requestBatteryOptimization(this)
            }
            .setNeutralButton("SETTINGS") { _, _ ->
                startActivity(Intent(this, SettingsActivity::class.java))
            }
            .setNegativeButton("CONTINUE") { _, _ ->
                viewModel.toggleSession()
            }
            .show()
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.liveTime.collect { time ->
                        orbHelper.updateLiveTime(time)
                    }
                }

                launch {
                    viewModel.isSessionOn.collect { isOn ->
                        orbHelper.updatePowerState(isOn)
                    }
                }

                launch {
                    viewModel.isMicMuted.collect { isMuted ->
                        orbHelper.updateMicMuted(isMuted)
                    }
                }

                launch {
                    JarvisConversationService.isScreenSharing.collect { isSharing ->
                        orbHelper.updateScreenShareState(isSharing)
                    }
                }

                launch {
                    viewModel.conversationState.collect { state ->
                        orbHelper.updateState(state)
                    }
                }

                launch {
                    viewModel.audioLevel.collect { level ->
                        orbHelper.updateAudioLevel(level)
                    }
                }

                launch {
                    viewModel.audioFrequency.collect { freq ->
                        orbHelper.updateAudioFrequency(freq.amplitude, freq.pitchHz, freq.bass, freq.mid, freq.high)
                    }
                }

                launch {
                    viewModel.connectionStatus.collect { status ->
                        orbHelper.updateConnectionStatus(status)
                    }
                }

                launch {
                    viewModel.personalityName.collect { persona ->
                        orbHelper.updatePersona(persona)
                    }
                }

                launch {
                    viewModel.chatTurns.collect { turns ->
                        orbHelper.updateChatTurns(turns)
                    }
                }

                launch {
                    viewModel.liveUserTranscript.collect { transcript ->
                        if (transcript.isNotEmpty()) {
                            orbHelper.updateLiveUserTranscript(transcript)
                        } else if (viewModel.liveAssistantResponse.value.isEmpty()) {
                            orbHelper.finalizeLiveTurn()
                        }
                    }
                }

                launch {
                    viewModel.liveAssistantResponse.collect { response ->
                        if (response.isNotEmpty()) {
                            orbHelper.updateLiveAssistantResponse(response)
                        } else if (viewModel.liveUserTranscript.value.isEmpty()) {
                            orbHelper.finalizeLiveTurn()
                        }
                    }
                }

                launch {
                    viewModel.eventFlow.collect { message ->
                        Snackbar.make(binding.rootLayout, message, Snackbar.LENGTH_LONG).show()
                    }
                }

                launch {
                    JarvisConversationService.screenCaptureRequests.collect {
                        if (!JarvisConversationService.isScreenSharing.value) {
                            screenCaptureLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
                        } else {
                            JarvisConversationService.completeScreenCaptureConsent(true)
                        }
                    }
                }
            }
        }
    }
}
