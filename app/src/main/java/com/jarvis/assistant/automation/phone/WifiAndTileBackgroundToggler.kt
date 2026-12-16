package com.jarvis.assistant.automation.phone

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.util.ActivityLauncherHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Isolated, self-contained helper for background Wi-Fi, Mobile Data, Bluetooth, Hotspot,
 * Do Not Disturb, Auto-Rotate, Location, and Quick Settings tile toggling.
 *
 * Designed as a standalone file so that if the Quick Settings Wi-Fi/Data background toggle
 * behavior ever needs to be adjusted or disabled on specific OEM ROMs, it can be modified or
 * removed cleanly from this single file (`ENABLE_QUICK_SETTINGS_AUTO_TOGGLE`).
 */
object WifiAndTileBackgroundToggler {

    private const val TAG = "WifiTileBgToggler"

    /**
     * Master switch for automatic Quick Settings tile toggling + shade auto-close.
     * Set to false if you ever want to disable the Quick Settings automation fallback.
     */
    const val ENABLE_QUICK_SETTINGS_AUTO_TOGGLE = true

    data class ToggleResult(
        val success: Boolean,
        val message: String,
        val settingName: String,
        val targetState: String
    )

    /**
     * Executes a system setting toggle in the background using Direct Android APIs first,
     * then falling back to automatic Quick Settings tile click + instant shade dismissal
     * via Accessibility Service so the user's current foreground work is not interrupted.
     *
     * @param setting One of: "wifi", "bluetooth", "mobile_data", "hotspot", "dnd",
     *                "auto_rotate", "location", "airplane_mode", "ringer_mode", "flashlight"
     * @param state   One of: "on", "off", "toggle", "silent", "vibrate", "normal"
     */
    suspend fun toggleSystemSettingInBackground(
        context: Context,
        phoneControlManager: PhoneControlManager,
        setting: String,
        state: String = "on"
    ): ToggleResult = withContext(Dispatchers.Main) {
        val normSetting = normalizeSettingKey(setting)
        val normState = state.trim().lowercase(Locale.ROOT).ifBlank { "on" }
        val desiredOn: Boolean? = when (normState) {
            "on", "enable", "enabled", "true", "start", "chalu", "kholo" -> true
            "off", "disable", "disabled", "false", "stop", "band" -> false
            else -> null // "toggle" or mode-specific
        }

        Log.i(TAG, "toggleSystemSettingInBackground: setting=$normSetting, state=$normState (desiredOn=$desiredOn)")

        when (normSetting) {
            "wifi" -> toggleWifiInBackground(context, desiredOn)
            "bluetooth" -> toggleBluetoothInBackground(context, desiredOn)
            "mobile_data" -> toggleMobileDataInBackground(context, desiredOn)
            "hotspot" -> toggleHotspotInBackground(context, desiredOn)
            "dnd" -> toggleDndInBackground(context, desiredOn)
            "auto_rotate" -> toggleAutoRotateInBackground(context, desiredOn)
            "location" -> toggleLocationInBackground(context, desiredOn)
            "airplane_mode" -> toggleAirplaneModeInBackground(context, desiredOn)
            "flashlight" -> {
                val msg = if (desiredOn != null) {
                    phoneControlManager.setFlashlight(desiredOn)
                } else {
                    phoneControlManager.toggleFlashlight()
                }
                val ok = msg.startsWith("Flashlight turned", ignoreCase = true)
                ToggleResult(ok, msg, "Flashlight", normState)
            }
            "ringer_mode" -> toggleRingerModeInBackground(context, normState)
            else -> {
                if (ENABLE_QUICK_SETTINGS_AUTO_TOGGLE) {
                    val qsRes = performQuickSettingsTileToggleAndClose(
                        tileLabels = listOf(setting.trim()),
                        desiredOn = desiredOn
                    )
                    if (qsRes.verifiedSuccess) {
                        val stateWord = when (qsRes.resultingState) {
                            true -> "turned on"
                            false -> "turned off"
                            null -> if (desiredOn == false) "turned off" else "toggled"
                        }
                        return@withContext ToggleResult(
                            true,
                            "${setting.replaceFirstChar { it.uppercase() }} $stateWord in background.",
                            setting,
                            normState
                        )
                    } else if (qsRes.stateUnverified) {
                        return@withContext ToggleResult(
                            false,
                            "Tapped the Quick Settings tile for ${setting.trim()}, but its ON/OFF state could not be verified on this device. Please confirm if it changed.",
                            setting,
                            normState
                        )
                    }
                }
                ToggleResult(false, "Could not toggle $setting in background (Accessibility off or tile not found).", setting, normState)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 1. Wi-Fi Background Toggle (Isolated)
    // -------------------------------------------------------------------------
    @Suppress("DEPRECATION")
    suspend fun toggleWifiInBackground(context: Context, desiredOn: Boolean?): ToggleResult {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val currentlyOn = wifiManager?.isWifiEnabled == true
        val targetOn = desiredOn ?: !currentlyOn

        if (wifiManager != null && currentlyOn == targetOn && desiredOn != null) {
            return ToggleResult(
                true,
                if (targetOn) "Wi-Fi is already turned on." else "Wi-Fi is already turned off.",
                "Wi-Fi",
                if (targetOn) "on" else "off"
            )
        }

        // Step A: Try direct WifiManager API (works on Android <= 9 or system/privileged apps)
        if (wifiManager != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            try {
                val ok = wifiManager.setWifiEnabled(targetOn)
                if (ok) {
                    delay(300)
                    val verified = wifiManager.isWifiEnabled == targetOn
                    if (verified) {
                        return ToggleResult(
                            true,
                            if (targetOn) "Wi-Fi turned on in the background." else "Wi-Fi turned off in the background.",
                            "Wi-Fi",
                            if (targetOn) "on" else "off"
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Direct setWifiEnabled failed: ${e.message}")
            }
        }

        // Step B: Automated Quick Settings Tile Toggle + Instant Shade Close via Accessibility
        if (ENABLE_QUICK_SETTINGS_AUTO_TOGGLE) {
            val qsRes = performQuickSettingsTileToggleAndClose(
                tileLabels = listOf("Wi-Fi", "WiFi", "WLAN", "Internet"),
                desiredOn = targetOn,
                subToggleInsideInternetPanel = "Wi-Fi"
            )
            delay(250)
            val hwOk = wifiManager?.let { it.isWifiEnabled == targetOn } ?: qsRes.verifiedSuccess
            if (qsRes.verifiedSuccess && hwOk) {
                return ToggleResult(
                    true,
                    if (targetOn) "Wi-Fi turned on in the background." else "Wi-Fi turned off in the background.",
                    "Wi-Fi",
                    if (targetOn) "on" else "off"
                )
            }
        }

        // Step C: Fallback to lightweight Settings Panel slice popup (does not leave current app)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val panelIntent = Intent(Settings.Panel.ACTION_WIFI).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val panelOpened = ActivityLauncherHelper.startActivitySafely(context, panelIntent)
                if (panelOpened && ENABLE_QUICK_SETTINGS_AUTO_TOGGLE && JarvisAccessibilityService.isRunning()) {
                    delay(550)
                    val clickedInPanel = clickSwitchInsideSettingsPanel(listOf("Wi-Fi", "WiFi", "Use Wi-Fi"))
                    if (clickedInPanel) {
                        delay(300)
                        val verified = wifiManager?.let { it.isWifiEnabled == targetOn } ?: true
                        JarvisAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        if (verified) {
                            return ToggleResult(
                                true,
                                if (targetOn) "Wi-Fi turned on in the background." else "Wi-Fi turned off in the background.",
                                "Wi-Fi",
                                if (targetOn) "on" else "off"
                            )
                        }
                    }
                }
                return ToggleResult(
                    false,
                    if (panelOpened) "Opened Wi-Fi quick panel, but could not verify or switch Wi-Fi automatically."
                    else "Could not open Wi-Fi panel or toggle Wi-Fi automatically.",
                    "Wi-Fi",
                    if (targetOn) "on" else "off"
                )
            } catch (e: Exception) {
                Log.w(TAG, "Settings.Panel.ACTION_WIFI failed: ${e.message}")
            }
        }

        return ToggleResult(false, "Could not toggle Wi-Fi automatically.", "Wi-Fi", if (targetOn) "on" else "off")
    }

    // -------------------------------------------------------------------------
    // 2. Bluetooth Background Toggle
    // -------------------------------------------------------------------------
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    suspend fun toggleBluetoothInBackground(context: Context, desiredOn: Boolean?): ToggleResult {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        val currentlyOn = try { adapter?.isEnabled == true } catch (_: Exception) { false }
        val targetOn = desiredOn ?: !currentlyOn

        if (adapter != null && currentlyOn == targetOn && desiredOn != null) {
            return ToggleResult(
                true,
                if (targetOn) "Bluetooth is already turned on." else "Bluetooth is already turned off.",
                "Bluetooth",
                if (targetOn) "on" else "off"
            )
        }

        // Step A: Try direct BluetoothAdapter enable/disable in background
        if (adapter != null) {
            try {
                val directOk = if (targetOn) adapter.enable() else adapter.disable()
                if (directOk) {
                    delay(450)
                    val nowOn = try { adapter.isEnabled } catch (_: Exception) { targetOn }
                    if (nowOn == targetOn) {
                        Log.i(TAG, "Direct BluetoothAdapter.${if (targetOn) "enable" else "disable"}() verified in background")
                        return ToggleResult(
                            true,
                            if (targetOn) "Bluetooth turned on in the background." else "Bluetooth turned off in the background.",
                            "Bluetooth",
                            if (targetOn) "on" else "off"
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Direct BluetoothAdapter toggle blocked or missing permission: ${e.message}")
            }
        }

        // Step B: Quick Settings Tile Toggle + Instant Shade Close via Accessibility
        if (ENABLE_QUICK_SETTINGS_AUTO_TOGGLE) {
            val qsRes = performQuickSettingsTileToggleAndClose(
                tileLabels = listOf("Bluetooth", "BT"),
                desiredOn = targetOn
            )
            delay(350)
            val nowOn = try { adapter?.isEnabled == targetOn } catch (_: Exception) { qsRes.verifiedSuccess }
            if (qsRes.verifiedSuccess && nowOn) {
                return ToggleResult(
                    true,
                    if (targetOn) "Bluetooth turned on in the background." else "Bluetooth turned off in the background.",
                    "Bluetooth",
                    if (targetOn) "on" else "off"
                )
            }
        }

        // Step C: System Bluetooth request dialog (overlay) + auto-allow via Accessibility
        if (targetOn) {
            try {
                val enableIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val launched = ActivityLauncherHelper.startActivitySafely(context, enableIntent)
                if (launched && JarvisAccessibilityService.isRunning()) {
                    delay(500)
                    clickSwitchInsideSettingsPanel(listOf("Allow", "Yes", "Turn on", "OK"))
                    delay(500)
                    val verified = try { adapter?.isEnabled == true } catch (_: Exception) { false }
                    if (verified) {
                        return ToggleResult(true, "Bluetooth turned on.", "Bluetooth", "on")
                    }
                }
                return ToggleResult(
                    false,
                    if (launched) "Requested Bluetooth permission dialog, but could not verify Bluetooth turned on."
                    else "Could not toggle Bluetooth automatically.",
                    "Bluetooth",
                    "on"
                )
            } catch (_: Exception) {}
        }

        return ToggleResult(false, "Could not toggle Bluetooth automatically.", "Bluetooth", if (targetOn) "on" else "off")
    }

    // -------------------------------------------------------------------------
    // 3. Mobile Data Background Toggle
    // -------------------------------------------------------------------------
    suspend fun toggleMobileDataInBackground(context: Context, desiredOn: Boolean?): ToggleResult {
        val stateLabel = when (desiredOn) {
            true -> "on"
            false -> "off"
            null -> "toggle"
        }

        if (ENABLE_QUICK_SETTINGS_AUTO_TOGGLE) {
            val qsRes = performQuickSettingsTileToggleAndClose(
                tileLabels = listOf("Mobile data", "Mobile Data", "Data", "Cellular data", "Internet"),
                desiredOn = desiredOn,
                subToggleInsideInternetPanel = "Mobile data"
            )
            if (qsRes.verifiedSuccess) {
                val resultingOn = qsRes.resultingState ?: desiredOn ?: true
                return ToggleResult(
                    true,
                    if (resultingOn) "Mobile data turned on in the background." else "Mobile data turned off in the background.",
                    "Mobile Data",
                    if (resultingOn) "on" else "off"
                )
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val panelIntent = Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val panelOpened = ActivityLauncherHelper.startActivitySafely(context, panelIntent)
                if (panelOpened && ENABLE_QUICK_SETTINGS_AUTO_TOGGLE && JarvisAccessibilityService.isRunning()) {
                    delay(550)
                    val clicked = clickSwitchInsideSettingsPanel(listOf("Mobile data", "Mobile Data", "SIM"))
                    if (clicked) {
                        delay(250)
                        JarvisAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        val resultingOn = desiredOn ?: true
                        return ToggleResult(
                            true,
                            if (resultingOn) "Mobile data turned on in the background." else "Mobile data turned off in the background.",
                            "Mobile Data",
                            if (resultingOn) "on" else "off"
                        )
                    }
                }
                return ToggleResult(
                    false,
                    if (panelOpened) "Opened Mobile Data quick connectivity panel, but could not toggle it automatically."
                    else "Could not toggle Mobile Data automatically.",
                    "Mobile Data",
                    stateLabel
                )
            } catch (_: Exception) {}
        }

        return ToggleResult(false, "Could not toggle Mobile Data automatically.", "Mobile Data", stateLabel)
    }

    // -------------------------------------------------------------------------
    // 4. Hotspot Background Toggle
    // -------------------------------------------------------------------------
    suspend fun toggleHotspotInBackground(context: Context, desiredOn: Boolean?): ToggleResult {
        val stateLabel = when (desiredOn) {
            true -> "on"
            false -> "off"
            null -> "toggle"
        }
        if (ENABLE_QUICK_SETTINGS_AUTO_TOGGLE) {
            val qsRes = performQuickSettingsTileToggleAndClose(
                tileLabels = listOf("Hotspot", "Personal hotspot", "Wi-Fi hotspot", "Mobile Hotspot", "Tethering"),
                desiredOn = desiredOn
            )
            if (qsRes.verifiedSuccess) {
                val resultingOn = qsRes.resultingState ?: desiredOn ?: true
                return ToggleResult(
                    true,
                    if (resultingOn) "Hotspot turned on in the background." else "Hotspot turned off in the background.",
                    "Hotspot",
                    if (resultingOn) "on" else "off"
                )
            }
        }
        return ToggleResult(false, "Could not toggle Hotspot in background.", "Hotspot", stateLabel)
    }

    // -------------------------------------------------------------------------
    // 5. Do Not Disturb (DND) Background Toggle
    // -------------------------------------------------------------------------
    suspend fun toggleDndInBackground(context: Context, desiredOn: Boolean?): ToggleResult {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val currentlyOn = nm != null && nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        val resolvedOn = desiredOn ?: !currentlyOn

        if (nm != null && nm.isNotificationPolicyAccessGranted) {
            try {
                nm.setInterruptionFilter(
                    if (resolvedOn) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    else NotificationManager.INTERRUPTION_FILTER_ALL
                )
                delay(150)
                val nowOn = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
                if (nowOn == resolvedOn) {
                    return ToggleResult(
                        true,
                        if (resolvedOn) "Do Not Disturb turned on in the background." else "Do Not Disturb turned off in the background.",
                        "Do Not Disturb",
                        if (resolvedOn) "on" else "off"
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Direct DND API failed: ${e.message}")
            }
        }

        if (ENABLE_QUICK_SETTINGS_AUTO_TOGGLE) {
            val qsRes = performQuickSettingsTileToggleAndClose(
                tileLabels = listOf("Do Not Disturb", "DND", "Do not disturb"),
                desiredOn = desiredOn ?: resolvedOn
            )
            if (qsRes.verifiedSuccess) {
                val finalOn = qsRes.resultingState ?: resolvedOn
                return ToggleResult(
                    true,
                    if (finalOn) "Do Not Disturb turned on in the background." else "Do Not Disturb turned off in the background.",
                    "Do Not Disturb",
                    if (finalOn) "on" else "off"
                )
            }
        }

        return ToggleResult(false, "Could not toggle Do Not Disturb in background.", "Do Not Disturb", if (resolvedOn) "on" else "off")
    }

    // -------------------------------------------------------------------------
    // 6. Auto-Rotate Background Toggle
    // -------------------------------------------------------------------------
    suspend fun toggleAutoRotateInBackground(context: Context, desiredOn: Boolean?): ToggleResult {
        val current = try {
            Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
        } catch (_: Exception) { false }
        val targetOn = desiredOn ?: !current

        if (Settings.System.canWrite(context)) {
            try {
                val ok = Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.ACCELEROMETER_ROTATION,
                    if (targetOn) 1 else 0
                )
                if (ok) {
                    val after = Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
                    if (after == targetOn) {
                        return ToggleResult(
                            true,
                            if (targetOn) "Auto-rotate turned on in the background." else "Auto-rotate turned off in the background.",
                            "Auto-Rotate",
                            if (targetOn) "on" else "off"
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Direct ACCELEROMETER_ROTATION write failed: ${e.message}")
            }
        }

        if (ENABLE_QUICK_SETTINGS_AUTO_TOGGLE) {
            val qsRes = performQuickSettingsTileToggleAndClose(
                tileLabels = listOf("Auto-rotate", "Auto rotate", "Portrait", "Rotation"),
                desiredOn = targetOn
            )
            delay(150)
            val after = try {
                Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
            } catch (_: Exception) { qsRes.verifiedSuccess }
            if (qsRes.verifiedSuccess && after == targetOn) {
                return ToggleResult(
                    true,
                    if (targetOn) "Auto-rotate turned on in the background." else "Auto-rotate turned off in the background.",
                    "Auto-Rotate",
                    if (targetOn) "on" else "off"
                )
            }
        }

        return ToggleResult(false, "Could not toggle Auto-rotate in background.", "Auto-Rotate", if (targetOn) "on" else "off")
    }

    // -------------------------------------------------------------------------
    // 7. Location & Airplane Mode Background Toggles
    // -------------------------------------------------------------------------
    suspend fun toggleLocationInBackground(context: Context, desiredOn: Boolean?): ToggleResult {
        val stateLabel = when (desiredOn) {
            true -> "on"
            false -> "off"
            null -> "toggle"
        }
        if (ENABLE_QUICK_SETTINGS_AUTO_TOGGLE) {
            val qsRes = performQuickSettingsTileToggleAndClose(
                tileLabels = listOf("Location", "GPS"),
                desiredOn = desiredOn
            )
            if (qsRes.verifiedSuccess) {
                val finalOn = qsRes.resultingState ?: desiredOn ?: true
                return ToggleResult(
                    true,
                    if (finalOn) "Location turned on in the background." else "Location turned off in the background.",
                    "Location",
                    if (finalOn) "on" else "off"
                )
            }
        }
        return ToggleResult(false, "Could not toggle Location in background.", "Location", stateLabel)
    }

    suspend fun toggleAirplaneModeInBackground(context: Context, desiredOn: Boolean?): ToggleResult {
        val currentOn = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
        } catch (_: Exception) { false }
        val targetOn = desiredOn ?: !currentOn

        if (ENABLE_QUICK_SETTINGS_AUTO_TOGGLE) {
            val qsRes = performQuickSettingsTileToggleAndClose(
                tileLabels = listOf("Airplane mode", "Flight mode", "Aeroplane mode"),
                desiredOn = targetOn
            )
            delay(250)
            val afterOn = try {
                Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
            } catch (_: Exception) { currentOn }
            if (qsRes.verifiedSuccess && afterOn == targetOn) {
                return ToggleResult(
                    true,
                    if (targetOn) "Airplane mode turned on in the background." else "Airplane mode turned off in the background.",
                    "Airplane Mode",
                    if (targetOn) "on" else "off"
                )
            }
        }
        return ToggleResult(false, "Could not toggle Airplane Mode in background.", "Airplane Mode", if (targetOn) "on" else "off")
    }

    // -------------------------------------------------------------------------
    // 8. Ringer Mode (Silent / Vibrate / Normal) Background Toggle
    // -------------------------------------------------------------------------
    suspend fun toggleRingerModeInBackground(context: Context, mode: String): ToggleResult {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return ToggleResult(false, "Audio service unavailable.", "Ringer Mode", mode)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val hasDndAccess = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || (nm?.isNotificationPolicyAccessGranted == true)
        val clean = mode.lowercase(Locale.ROOT)
        val wantVibrate = clean.contains("vibrate") || clean.contains("vibration")
        val wantSilent = clean.contains("silent") || clean.contains("mute") || clean.contains("off")

        if (wantSilent && !hasDndAccess) {
            if (ENABLE_QUICK_SETTINGS_AUTO_TOGGLE) {
                val qsRes = performQuickSettingsTileToggleAndClose(
                    tileLabels = listOf("Silent", "Mute", "Sound", "Ring", "Ringer", "Do Not Disturb"),
                    desiredOn = true
                )
                if (qsRes.verifiedSuccess) {
                    return ToggleResult(true, "Phone set to silent mode via Quick Settings.", "Ringer Mode", "silent")
                }
            }
            return ToggleResult(
                false,
                "Silent mode ke liye Do Not Disturb (Notification Policy) permission chahiye. Please allow it in Settings or switch to Vibrate mode.",
                "Ringer Mode",
                "silent"
            )
        }

        return try {
            when {
                wantVibrate -> {
                    audioManager.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                    ToggleResult(true, "Phone set to vibrate mode in the background.", "Ringer Mode", "vibrate")
                }
                wantSilent -> {
                    audioManager.ringerMode = AudioManager.RINGER_MODE_SILENT
                    ToggleResult(true, "Phone set to silent mode in the background.", "Ringer Mode", "silent")
                }
                else -> {
                    if (!hasDndAccess && audioManager.ringerMode == AudioManager.RINGER_MODE_SILENT) {
                        if (ENABLE_QUICK_SETTINGS_AUTO_TOGGLE) {
                            val qsRes = performQuickSettingsTileToggleAndClose(
                                tileLabels = listOf("Sound", "Ring", "Ringer", "Mute", "Silent"),
                                desiredOn = true
                            )
                            if (qsRes.verifiedSuccess) {
                                return ToggleResult(true, "Phone set to normal ring mode via Quick Settings.", "Ringer Mode", "normal")
                            }
                        }
                        return ToggleResult(
                            false,
                            "Do Not Disturb / Notification Policy access needed to exit silent mode.",
                            "Ringer Mode",
                            "normal"
                        )
                    }
                    audioManager.ringerMode = AudioManager.RINGER_MODE_NORMAL
                    ToggleResult(true, "Phone set to normal ring mode in the background.", "Ringer Mode", "normal")
                }
            }
        } catch (se: SecurityException) {
            Log.w(TAG, "Ringer mode SecurityException (DND policy required): ${se.message}")
            ToggleResult(
                false,
                "Could not change ringer mode: Do Not Disturb policy access is required.",
                "Ringer Mode",
                mode
            )
        } catch (e: Exception) {
            Log.w(TAG, "Ringer mode change failed: ${e.message}")
            ToggleResult(false, "Could not change ringer mode.", "Ringer Mode", mode)
        }
    }

    // -------------------------------------------------------------------------
    // Quick Settings Shade Automation (Open -> Click Tile -> Verify -> Close)
    // -------------------------------------------------------------------------
    private data class QuickSettingsTileResult(
        val verifiedSuccess: Boolean,
        val resultingState: Boolean?,
        val stateUnverified: Boolean = false
    )

    private suspend fun performQuickSettingsTileToggleAndClose(
        tileLabels: List<String>,
        desiredOn: Boolean?,
        subToggleInsideInternetPanel: String? = null
    ): QuickSettingsTileResult {
        val service = JarvisAccessibilityService.instance
            ?: return QuickSettingsTileResult(false, null)

        return try {
            val opened = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            if (!opened) return QuickSettingsTileResult(false, null)

            delay(480)

            var verifiedSuccess = false
            var resultingState: Boolean? = null
            var stateUnverified = false
            val root = getActiveOrSystemUiRoot(service)
            if (root != null) {
                val targetNode = findMatchingTileNode(root, tileLabels)
                if (targetNode != null) {
                    val wasOn = isTileCurrentlyActive(targetNode)
                    if (desiredOn != null && wasOn != null && wasOn == desiredOn && subToggleInsideInternetPanel == null) {
                        verifiedSuccess = true
                        resultingState = wasOn
                    } else {
                        val clicked = clickNodeOrClickableParent(targetNode)
                        var handledInternetSubToggle = false
                        // Android 12+ combined "Internet" tile opens a mini dialog with both "Wi-Fi" and "Mobile data" switches
                        if (clicked && subToggleInsideInternetPanel != null) {
                            val nodeLabel = ((targetNode.text?.toString() ?: "") + " " + (targetNode.contentDescription?.toString() ?: "")).lowercase(Locale.ROOT)
                            if (nodeLabel.contains("internet")) {
                                handledInternetSubToggle = true
                                delay(500)
                                val subClicked = clickSwitchInsideSettingsPanel(listOf(subToggleInsideInternetPanel), desiredOn)
                                delay(250)
                                val subAfterNode = findMatchingTileAcrossAllWindows(service, listOf(subToggleInsideInternetPanel))
                                resultingState = subAfterNode?.let { resolveRowSwitchState(it) ?: isTileCurrentlyActive(it) }
                                if (subClicked && resultingState == null) {
                                    stateUnverified = true
                                }
                                verifiedSuccess = subClicked && resultingState != null && (desiredOn == null || resultingState == desiredOn)
                                clickSwitchInsideSettingsPanel(listOf("Done", "Close"))
                            }
                        }

                        if (!handledInternetSubToggle && clicked) {
                            delay(250)
                            val updatedRoot = getActiveOrSystemUiRoot(service)
                            val updatedNode = findMatchingTileNode(updatedRoot, tileLabels)
                            val nowOn = updatedNode?.let { isTileCurrentlyActive(it) }
                            resultingState = nowOn
                            verifiedSuccess = when {
                                desiredOn != null && nowOn != null -> nowOn == desiredOn
                                wasOn != null && nowOn != null -> nowOn != wasOn
                                else -> {
                                    stateUnverified = true
                                    false // Do NOT claim verifiedSuccess when tile state could not be read
                                }
                            }
                        }
                    }
                }
            }

            delay(200)
            dismissQuickSettingsShade(service)
            QuickSettingsTileResult(verifiedSuccess, resultingState, stateUnverified)
        } catch (e: Exception) {
            Log.e(TAG, "Quick Settings tile automation error: ${e.message}", e)
            try { dismissQuickSettingsShade(service) } catch (_: Exception) {}
            QuickSettingsTileResult(false, null)
        }
    }

    private fun dismissQuickSettingsShade(service: AccessibilityService) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val dismissed = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            if (!dismissed) {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            }
        } else {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }
    }

    private fun getActiveOrSystemUiRoot(service: AccessibilityService): AccessibilityNodeInfo? {
        val windows = try { service.windows } catch (_: Exception) { emptyList() }
        val sysUiWindow = windows.firstOrNull { win ->
            val pkg = win.root?.packageName?.toString()?.lowercase(Locale.ROOT) ?: ""
            pkg.contains("systemui") || win.type == AccessibilityWindowInfo.TYPE_SYSTEM
        }
        return sysUiWindow?.root ?: service.rootInActiveWindow
    }

    private fun findMatchingTileNode(root: AccessibilityNodeInfo?, labels: List<String>): AccessibilityNodeInfo? {
        if (root == null) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        val lowerLabels = labels.map { it.lowercase(Locale.ROOT) }
        var fallbackPartial: AccessibilityNodeInfo? = null

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = node.text?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
            val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
            val stateDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                node.stateDescription?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
            } else ""

            val combined = "$text $desc $stateDesc".trim()
            if (combined.isNotEmpty()) {
                for (target in lowerLabels) {
                    if (text == target || desc == target ||
                        desc.startsWith("$target,") || desc.startsWith("$target ") ||
                        text.startsWith("$target,")
                    ) {
                        return node
                    }
                    if (fallbackPartial == null && combined.contains(target)) {
                        fallbackPartial = node
                    }
                }
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return fallbackPartial
    }

    private fun isTileCurrentlyActive(node: AccessibilityNodeInfo): Boolean? {
        if (node.isCheckable) return node.isChecked
        val desc = (node.contentDescription?.toString() ?: "").lowercase(Locale.ROOT)
        val text = (node.text?.toString() ?: "").lowercase(Locale.ROOT)
        val state = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            (node.stateDescription?.toString() ?: "").lowercase(Locale.ROOT)
        } else ""
        val all = "$desc | $text | $state"
        return when {
            Regex("\\b(on|active|enabled|connected|chalu)\\b").containsMatchIn(all) &&
                !Regex("\\b(off|disabled|disconnected|not connected)\\b").containsMatchIn(all) -> true
            Regex("\\b(off|disabled|inactive|band)\\b").containsMatchIn(all) -> false
            else -> null
        }
    }

    private fun clickNodeOrClickableParent(node: AccessibilityNodeInfo?): Boolean {
        var curr = node
        var depth = 0
        while (curr != null && depth < 5) {
            if (curr.isClickable) {
                return curr.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            curr = curr.parent
            depth++
        }
        return node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun findMatchingTileAcrossAllWindows(
        service: AccessibilityService,
        labels: List<String>
    ): AccessibilityNodeInfo? {
        val candidateRoots = mutableListOf<AccessibilityNodeInfo>()
        try {
            service.windows?.mapNotNull { it.root }?.forEach { candidateRoots.add(it) }
        } catch (_: Exception) {}
        service.rootInActiveWindow?.let { active ->
            if (candidateRoots.none { it == active }) candidateRoots.add(active)
        }
        for (root in candidateRoots) {
            val found = findMatchingTileNode(root, labels)
            if (found != null) return found
        }
        return null
    }

    private fun findCheckableInRow(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val container = node.parent ?: node
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(container)
        while (queue.isNotEmpty()) {
            val curr = queue.removeFirst()
            if (curr.isCheckable) return curr
            for (i in 0 until curr.childCount) {
                curr.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun resolveRowSwitchState(target: AccessibilityNodeInfo): Boolean? {
        if (target.isCheckable) return target.isChecked
        findCheckableInRow(target)?.let { return it.isChecked }
        return isTileCurrentlyActive(target)
    }

    private fun clickSwitchInsideSettingsPanel(labels: List<String>, desiredOn: Boolean? = null): Boolean {
        val service = JarvisAccessibilityService.instance ?: return false
        val target = findMatchingTileAcrossAllWindows(service, labels) ?: return false
        if (desiredOn != null) {
            val currentlyOn = resolveRowSwitchState(target)
            if (currentlyOn != null && currentlyOn == desiredOn) {
                return true
            }
        }
        val checkable = if (target.isCheckable) target else findCheckableInRow(target)
        if (checkable != null && clickNodeOrClickableParent(checkable)) {
            return true
        }
        return clickNodeOrClickableParent(target)
    }

    fun normalizeSettingKey(raw: String): String {
        val clean = raw.trim().lowercase(Locale.ROOT)
        return when {
            clean.contains("wifi") || clean.contains("wi-fi") || clean.contains("wlan") -> "wifi"
            clean.contains("bluetooth") || clean == "bt" -> "bluetooth"
            clean.contains("data") || clean.contains("cellular") || clean.contains("internet") -> "mobile_data"
            clean.contains("hotspot") || clean.contains("tether") -> "hotspot"
            clean.contains("dnd") || clean.contains("disturb") -> "dnd"
            clean.contains("rotate") || clean.contains("rotation") || clean.contains("portrait") -> "auto_rotate"
            clean.contains("location") || clean.contains("gps") -> "location"
            clean.contains("airplane") || clean.contains("flight") || clean.contains("aeroplane") -> "airplane_mode"
            clean.contains("flash") || clean.contains("torch") -> "flashlight"
            clean.contains("silent") || clean.contains("vibrate") || clean.contains("ring") || clean.contains("sound mode") -> "ringer_mode"
            else -> clean
        }
    }
}
