package com.jarvis.assistant.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.jarvis.assistant.data.preferences.AppPreferences
import kotlin.math.roundToInt

/**
 * Ensures SARA / JARVIS / FRIDAY / VENOM always speaks at a comfortable, audible volume
 * (default 55% on phone speaker, 45% on headset/Bluetooth, user-configurable between 40% and 60%)
 * whenever waking up, announcing a call/notification/reminder, or conversing.
 *
 * Snapshots the user's previous media volume before normalizing and restores it automatically
 * when returning to Standby (unless the user explicitly changed media volume during the session).
 */
class VoiceVolumeGuard(
    private val context: Context,
    private val preferences: AppPreferences
) {
    companion object {
        private const val TAG = "VoiceVolumeGuard"
        const val MIN_SAFE_VOICE_PERCENT = 35
        const val MAX_SAFE_VOICE_PERCENT = 75
        const val DEFAULT_SPEAKER_PERCENT = 55
        const val DEFAULT_HEADSET_PERCENT = 45
    }

    private val savedVolumeByStream = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    @Volatile
    private var userExplicitlyChangedVolumeInSession: Boolean = false

    fun onUserExplicitVolumeChange() {
        userExplicitlyChangedVolumeInSession = true
        Log.d(TAG, "User explicitly changed voice volume during session; will keep new volume on standby.")
    }

    private fun resolveTargetStream(audioManager: AudioManager): Int? {
        val mode = audioManager.mode
        val isJarvisCommMode = com.jarvis.assistant.background.JarvisConversationService.isUsingOwnCommunicationMode
        return when {
            mode == AudioManager.MODE_IN_CALL -> null
            mode == AudioManager.MODE_IN_COMMUNICATION && !isJarvisCommMode -> null
            isJarvisCommMode || mode == AudioManager.MODE_IN_COMMUNICATION -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
    }

    /**
     * Snapshots current speaking stream volume (if not already snapshotted for this active session)
     * and sets it to the comfortable speaking target (35%..75% range).
     */
    fun ensureComfortableSpeechVolume() {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val stream = resolveTargetStream(audioManager) ?: return

            val maxIndex = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
            val currentIndex = audioManager.getStreamVolume(stream)

            if (savedVolumeByStream.isEmpty()) {
                userExplicitlyChangedVolumeInSession = false
            }
            savedVolumeByStream.putIfAbsent(stream, currentIndex)

            val isHeadset = isExternalAudioConnected(audioManager)
            val configuredPercent = preferences.assistantVoiceVolumePercent
            val targetPercent = if (configuredPercent in MIN_SAFE_VOICE_PERCENT..MAX_SAFE_VOICE_PERCENT) {
                if (isHeadset) (configuredPercent - 10).coerceAtLeast(MIN_SAFE_VOICE_PERCENT) else configuredPercent
            } else {
                if (isHeadset) DEFAULT_HEADSET_PERCENT else DEFAULT_SPEAKER_PERCENT
            }

            val targetIndex = ((targetPercent / 100.0) * maxIndex).roundToInt().coerceIn(1, maxIndex)

            val currentPercent = ((currentIndex.toDouble() / maxIndex.toDouble()) * 100.0).roundToInt()
            if (currentPercent < MIN_SAFE_VOICE_PERCENT || currentPercent > MAX_SAFE_VOICE_PERCENT || currentIndex != targetIndex) {
                audioManager.setStreamVolume(stream, targetIndex, 0)
                Log.i(
                    TAG,
                    "Normalized assistant voice volume (stream=$stream): $currentPercent% (idx=$currentIndex) -> $targetPercent% (idx=$targetIndex/$maxIndex, headset=$isHeadset)"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to normalize speech volume: ${e.message}")
        }
    }

    /**
     * Restores the user's previous volume when returning to Standby, unless the user
     * explicitly asked to change the volume during the active session.
     */
    fun restorePreviousVolumeIfNeeded() {
        if (savedVolumeByStream.isEmpty()) return
        val snapshot = savedVolumeByStream.toMap()
        savedVolumeByStream.clear()

        if (userExplicitlyChangedVolumeInSession) {
            userExplicitlyChangedVolumeInSession = false
            return
        }

        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val isJarvisCommMode = com.jarvis.assistant.background.JarvisConversationService.isUsingOwnCommunicationMode
            if (audioManager.mode == AudioManager.MODE_IN_CALL ||
                (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION && !isJarvisCommMode)
            ) {
                return
            }
            for ((savedStream, savedIndex) in snapshot) {
                val maxIndex = audioManager.getStreamMaxVolume(savedStream).coerceAtLeast(1)
                val clamped = savedIndex.coerceIn(0, maxIndex)
                audioManager.setStreamVolume(savedStream, clamped, 0)
                Log.i(TAG, "Restored user volume (stream=$savedStream) to index=$clamped/$maxIndex on standby transition")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to restore previous volume: ${e.message}")
        }
    }

    /**
     * Allows the user to configure SARA's fixed speaking volume (35%..75%).
     */
    fun setPreferredAssistantVoiceVolume(percent: Int): String {
        val clamped = percent.coerceIn(MIN_SAFE_VOICE_PERCENT, MAX_SAFE_VOICE_PERCENT)
        preferences.assistantVoiceVolumePercent = clamped
        ensureComfortableSpeechVolume()
        return "Assistant speaking volume fixed to $clamped%."
    }

    private fun isExternalAudioConnected(audioManager: AudioManager): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                outputs.any { dev ->
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager.isWiredHeadsetOn || audioManager.isBluetoothA2dpOn || audioManager.isBluetoothScoOn
            }
        } catch (_: Exception) {
            false
        }
    }
}
