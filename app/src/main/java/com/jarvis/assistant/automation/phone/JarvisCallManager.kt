package com.jarvis.assistant.automation.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.contacts.ContactInfo
import com.jarvis.assistant.automation.contacts.ContactResolver
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.util.ActivityLauncherHelper
import com.jarvis.assistant.util.WhatsAppMessenger
import java.util.Locale

/**
 * Self-contained Call Management Engine for JARVIS.
 *
 * Capabilities:
 * 1. Saved-Contacts Only Filter: Announces and controls incoming cellular (SIM) and WhatsApp
 *    calls strictly for contacts saved in the user's phonebook.
 * 2. Silent Ringtone Announcer: Completely silences the device ringtone when a managed call
 *    arrives so only JARVIS speaks verbally and listens for the user's command.
 * 3. Active & Background Standby Support: Works whenever JARVIS is running (Active or Standby)
 *    and the Call Management toggle is enabled in Settings.
 * 4. Voice Call Actions:
 *    - Pick up normally ("call uthao" / "pick up") -> answers & immediately stops JARVIS listening.
 *    - Pick up on speaker ("speaker pe uthao" / "answer on speaker") -> answers, enables speakerphone,
 *      and immediately stops JARVIS listening.
 *    - Reject call ("call cut karo" / "reject") -> declines call immediately.
 *    - Reject with message ("message bhej ke cut karo") -> declines call and asks whether to send
 *      the automated message via WhatsApp or SMS.
 */
class JarvisCallManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "JarvisCallManager"
        private const val DEFAULT_REJECT_MESSAGE = "Main abhi thoda busy hoon, thodi der mein call karta hoon."

        @Volatile
        private var instance: JarvisCallManager? = null

        fun getInstance(context: Context): JarvisCallManager {
            return instance ?: synchronized(this) {
                instance ?: JarvisCallManager(context.applicationContext).also { instance = it }
            }
        }
    }

    enum class CallSource {
        CELLULAR,
        WHATSAPP
    }

    data class ActiveIncomingCall(
        val contact: ContactInfo,
        val source: CallSource,
        val notificationKey: String? = null,
        val answerIntent: PendingIntent? = null,
        val declineIntent: PendingIntent? = null,
        val replyAction: Notification.Action? = null,
        val isVideo: Boolean = false,
        val detectedAtMs: Long = System.currentTimeMillis()
    )

    data class PendingRejectReply(
        val contact: ContactInfo,
        val messageText: String,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val contactResolver by lazy { ContactResolver(context) }

    @Volatile
    private var currentIncomingCall: ActiveIncomingCall? = null

    @Volatile
    private var lastRejectedCall: ActiveIncomingCall? = null

    @Volatile
    private var pendingRejectReply: PendingRejectReply? = null

    @Volatile
    private var lastCompletedRejectReplyResult: Pair<Long, String>? = null

    @Volatile
    private var savedRingVolume: Int = -1

    @Volatile
    private var isRingtoneLoweredByJarvis: Boolean = false

    @Volatile
    private var wasJarvisPausedForCall: Boolean = false

    @Volatile
    private var lastAnnouncedCallerKey: String = ""

    @Volatile
    private var lastAnnouncedTimeMs: Long = 0L

    private var telephonyCallbackRegistered = false
    private var audioModeListenerRegistered = false
    private var modernCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneListener: PhoneStateListener? = null

    fun startMonitoring() {
        registerTelephonyListener()
        registerAudioModeListener()
    }

    fun refreshTelephonyListener() {
        registerTelephonyListener()
        registerAudioModeListener()
        if (!isFeatureActive()) {
            restoreRingtoneVolume()
        }
    }

    private fun registerAudioModeListener() {
        if (audioModeListenerRegistered) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                audioManager.addOnModeChangedListener(context.mainExecutor) { mode ->
                    handleAudioModeChanged(mode)
                }
                audioModeListenerRegistered = true
                Log.i(TAG, "Registered real-time AudioManager.OnModeChangedListener (0ms call mic handoff)")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register OnModeChangedListener: ${e.message}")
            }
        }
    }

    private fun handleAudioModeChanged(mode: Int) {
        when (mode) {
            AudioManager.MODE_IN_CALL -> {
                // 0ms immediate mic release as soon as cellular call connects
                restoreRingtoneVolume()
                currentIncomingCall = null
                if (!wasJarvisPausedForCall &&
                    (isFeatureActive() || JarvisConversationService.isSessionOn.value || JarvisConversationService.isStandby.value)
                ) {
                    Log.i(TAG, "AudioManager mode changed to MODE_IN_CALL -> 0ms immediate JARVIS mic release")
                    pauseJarvisListeningDuringCall()
                }
            }
            AudioManager.MODE_IN_COMMUNICATION -> {
                val isOwnCommMode = JarvisConversationService.isUsingOwnCommunicationMode
                val isCellularOffhook = isCellularCallOffhook()
                if (isOwnCommMode && !isCellularOffhook) {
                    Log.d(TAG, "Ignoring MODE_IN_COMMUNICATION triggered by Jarvis AEC voice session")
                    return
                }
                // External VoIP call (e.g. WhatsApp/Telegram) connected
                restoreRingtoneVolume()
                currentIncomingCall = null
                if (!wasJarvisPausedForCall &&
                    (isFeatureActive() || JarvisConversationService.isSessionOn.value || JarvisConversationService.isStandby.value)
                ) {
                    Log.i(TAG, "AudioManager mode changed to external MODE_IN_COMMUNICATION -> 0ms immediate JARVIS mic release")
                    pauseJarvisListeningDuringCall()
                }
            }
            AudioManager.MODE_NORMAL -> {
                if (wasJarvisPausedForCall && !isDeviceCurrentlyRinging()) {
                    wasJarvisPausedForCall = false
                    currentIncomingCall = null
                    Log.i(TAG, "AudioManager mode returned to MODE_NORMAL -> Resuming JARVIS Active Mode")
                    JarvisConversationService.resumeActiveAfterPhoneCall(context)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun isCellularCallOffhook(): Boolean {
        val hasPhoneState = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhoneState) return false
        return try {
            @Suppress("DEPRECATION")
            telephonyManager?.callState == TelephonyManager.CALL_STATE_OFFHOOK
        } catch (_: Exception) {
            false
        }
    }

    fun registerTelephonyListener() {
        if (telephonyCallbackRegistered) return
        val hasPhoneState = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhoneState) {
            Log.d(TAG, "READ_PHONE_STATE not yet granted; relying on Call Notification detection until granted.")
            return
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = @RequiresApi(Build.VERSION_CODES.S)
                object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        handleCellularCallStateChanged(state, null)
                    }
                }
                telephonyManager?.registerTelephonyCallback(context.mainExecutor, cb)
                modernCallback = cb
                telephonyCallbackRegistered = true
                Log.i(TAG, "Registered modern TelephonyCallback for Call Management")
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        handleCellularCallStateChanged(state, phoneNumber)
                    }
                }
                @Suppress("DEPRECATION")
                telephonyManager?.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                legacyPhoneListener = listener
                telephonyCallbackRegistered = true
                Log.i(TAG, "Registered legacy PhoneStateListener for Call Management")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register telephony listener: ${e.message}", e)
        }
    }

    private fun isFeatureActive(): Boolean {
        val enabled = try {
            JarvisApp.instance.preferences.isCallManagementEnabled
        } catch (_: Exception) {
            true
        }
        if (!enabled) return false
        return JarvisConversationService.isServiceRunning() ||
               JarvisConversationService.isSessionOn.value ||
               JarvisConversationService.isStandby.value
    }

    @SuppressLint("MissingPermission")
    fun isDeviceCurrentlyRinging(): Boolean {
        if (audioManager.mode == AudioManager.MODE_RINGTONE) return true
        val hasPhoneState = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (hasPhoneState) {
            try {
                @Suppress("DEPRECATION")
                if (telephonyManager?.callState == TelephonyManager.CALL_STATE_RINGING) {
                    return true
                }
            } catch (_: Exception) {}
        }
        return false
    }

    fun hasRingingCall(): Boolean {
        val active = currentIncomingCall
        if (active != null && (System.currentTimeMillis() - active.detectedAtMs) > 45_000L && !isDeviceCurrentlyRinging()) {
            currentIncomingCall = null
            restoreRingtoneVolume()
        }
        return currentIncomingCall != null || isDeviceCurrentlyRinging()
    }

    fun hasPendingRejectChannelChoice(): Boolean {
        val pending = pendingRejectReply ?: return false
        if (System.currentTimeMillis() - pending.createdAtMs > 120_000L) {
            pendingRejectReply = null
            return false
        }
        return true
    }

    fun getPendingRejectReply(): PendingRejectReply? = pendingRejectReply

    fun hasRecentCallContext(): Boolean {
        if (hasRingingCall() || hasPendingRejectChannelChoice()) return true
        val recent = lastRejectedCall
        if (recent != null && (System.currentTimeMillis() - recent.detectedAtMs) < 120_000L) {
            return true
        }
        return false
    }

    fun getRecentOrActiveCallContact(): ContactInfo? {
        currentIncomingCall?.contact?.let { return it }
        pendingRejectReply?.contact?.let { return it }
        val recent = lastRejectedCall
        if (recent != null && (System.currentTimeMillis() - recent.detectedAtMs) < 180_000L) {
            return recent.contact
        }
        return findCallerFromAccessibilityScreen()
    }

    // -------------------------------------------------------------------------
    // 1. Incoming Call Detection (Telephony + NotificationListener + A11y)
    // -------------------------------------------------------------------------

    private fun handleCellularCallStateChanged(state: Int, incomingNumber: String?) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                if (!isFeatureActive()) return
                val resolvedNumber = incomingNumber?.takeIf { it.isNotBlank() } ?: queryLatestRingingNumberFromCallLog()
                if (!resolvedNumber.isNullOrBlank()) {
                    val savedContact = contactResolver.findSavedContactByNumberOrName(resolvedNumber, resolvedNumber)
                    if (savedContact != null) {
                        onSavedContactCallDetected(
                            ActiveIncomingCall(
                                contact = savedContact,
                                source = CallSource.CELLULAR
                            )
                        )
                        return
                    } else {
                        Log.i(TAG, "Ignored incoming cellular call from unsaved number: $resolvedNumber")
                        return
                    }
                }

                // On Android 12+, TelephonyCallback passes incomingNumber = null; resolve via active notifications, CallLog, or InCallUI screen
                Log.d(TAG, "CELLULAR RINGING detected; resolving caller identity from notification/screen/call-log")
                if (tryResolveCallerFromActiveNotificationsOrScreen()) {
                    return
                }
                for (delayMs in listOf(350L, 900L, 1600L)) {
                    mainHandler.postDelayed({
                        if (currentIncomingCall == null && isFeatureActive() && isDeviceCurrentlyRinging()) {
                            if (!tryResolveCallerFromActiveNotificationsOrScreen()) {
                                val delayedNum = queryLatestRingingNumberFromCallLog()
                                if (!delayedNum.isNullOrBlank()) {
                                    val contact = contactResolver.findSavedContactByNumberOrName(delayedNum, delayedNum)
                                    if (contact != null) {
                                        onSavedContactCallDetected(
                                            ActiveIncomingCall(contact = contact, source = CallSource.CELLULAR)
                                        )
                                    }
                                }
                            }
                        }
                    }, delayMs)
                }
            }

            TelephonyManager.CALL_STATE_OFFHOOK -> {
                // Call was answered (either by voice command or manually on screen) or outgoing call connected
                restoreRingtoneVolume()
                currentIncomingCall = null
                if (!wasJarvisPausedForCall &&
                    (isFeatureActive() || JarvisConversationService.isSessionOn.value || JarvisConversationService.isStandby.value)
                ) {
                    pauseJarvisListeningDuringCall()
                }
            }

            TelephonyManager.CALL_STATE_IDLE -> {
                restoreRingtoneVolume()
                currentIncomingCall?.let { active ->
                    lastRejectedCall = active.copy(detectedAtMs = System.currentTimeMillis())
                }
                currentIncomingCall = null
                if (wasJarvisPausedForCall) {
                    wasJarvisPausedForCall = false
                    Log.i(TAG, "Phone call ended (CALL_STATE_IDLE) -> Resuming JARVIS Active Mode")
                    JarvisConversationService.resumeActiveAfterPhoneCall(context)
                }
            }
        }
    }

    private fun tryResolveCallerFromActiveNotificationsOrScreen(): Boolean {
        try {
            val activeNotifs = com.jarvis.assistant.automation.notification.JarvisNotificationListenerService
                .getInstance()?.activeNotifications
            if (activeNotifs != null) {
                for (sbn in activeNotifs) {
                    if (onNotificationPosted(sbn) && currentIncomingCall != null) {
                        return true
                    }
                }
            }
        } catch (_: Exception) {}

        val screenContact = findCallerFromAccessibilityScreen()
        if (screenContact != null) {
            onSavedContactCallDetected(
                ActiveIncomingCall(
                    contact = screenContact,
                    source = CallSource.CELLULAR
                )
            )
            return true
        }
        return false
    }

    private fun findCallerFromAccessibilityScreen(): ContactInfo? {
        val a11y = JarvisAccessibilityService.instance ?: return null
        val roots = a11y.getAllActiveWindowRoots()
        for (root in roots) {
            val pkg = root.packageName?.toString()?.lowercase(Locale.ROOT) ?: ""
            val isCallScreen = pkg.contains("dialer") ||
                               pkg.contains("incallui") ||
                               pkg.contains("telecom") ||
                               pkg.contains("phone") ||
                               pkg.contains("whatsapp")
            if (!isCallScreen) continue
            val texts = mutableListOf<String>()
            collectNodeTexts(root, texts, 0)
            for (text in texts) {
                val matched = contactResolver.findSavedContactByNumberOrName(text, text)
                if (matched != null) {
                    return matched
                }
            }
        }
        return null
    }

    private fun collectNodeTexts(
        node: android.view.accessibility.AccessibilityNodeInfo?,
        out: MutableList<String>,
        depth: Int
    ) {
        if (node == null || depth > 14 || out.size > 40) return
        val t = node.text?.toString()?.trim()
        if (!t.isNullOrBlank() && t.length in 2..45) {
            out.add(t)
        }
        for (i in 0 until node.childCount) {
            collectNodeTexts(node.getChild(i), out, depth + 1)
        }
    }

    /**
     * Inspects incoming notifications from JarvisNotificationListenerService to detect
     * both WhatsApp incoming voice/video calls and system Dialer incoming calls.
     * Returns true if this notification is a call notification.
     */
    fun onNotificationPosted(sbn: StatusBarNotification): Boolean {
        val pkg = sbn.packageName?.lowercase(Locale.ROOT) ?: return false
        val notif = sbn.notification ?: return false
        val extras = notif.extras ?: return false

        val rawTitle = (
            extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
                ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
                ?: ""
        ).trim()
        val rawText = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                ?: ""
        ).trim()
        val lowerText = "$rawTitle $rawText".lowercase(Locale.ROOT)

        val isWhatsAppPkg = pkg.contains("com.whatsapp")
        val isDialerPkg = pkg.contains("dialer") ||
                          pkg.contains("incallui") ||
                          pkg.contains("telecom") ||
                          pkg == "com.android.phone" ||
                          pkg.contains("samsung.android.incallui") ||
                          pkg.contains("oplus") ||
                          pkg.contains("coloros") ||
                          pkg.contains("miui")

        val isCallCategory = notif.category == Notification.CATEGORY_CALL ||
                             (isDialerPkg && notif.fullScreenIntent != null)
        val hasIncomingCallKeywords = lowerText.contains("incoming voice call") ||
                                      lowerText.contains("incoming video call") ||
                                      lowerText.contains("incoming call") ||
                                      lowerText.contains("whatsapp voice call") ||
                                      lowerText.contains("whatsapp video call") ||
                                      lowerText.contains("voice call") && isWhatsAppPkg ||
                                      lowerText.contains("video call") && isWhatsAppPkg ||
                                      lowerText.contains("आने वाली कॉल") ||
                                      lowerText.contains("इनकमिंग कॉल")

        if (!isCallCategory && !hasIncomingCallKeywords) {
            return false
        }

        // Check if it's an ongoing connected call vs an incoming ringing call
        val actions = notif.actions.orEmpty()
        var answerIntent: PendingIntent? = null
        var declineIntent: PendingIntent? = null
        var replyAction: Notification.Action? = null

        for (action in actions) {
            if (replyAction == null && !action.remoteInputs.isNullOrEmpty() && action.actionIntent != null) {
                replyAction = action
            }
            val actionTitle = action.title?.toString()?.trim()?.lowercase(Locale.ROOT) ?: continue
            if (actionTitle.contains("answer") ||
                actionTitle.contains("accept") ||
                actionTitle.contains("उत्तर") ||
                actionTitle.contains("उठाएं") ||
                actionTitle.contains("स्वीकार")
            ) {
                answerIntent = action.actionIntent
            } else if (actionTitle.contains("decline") ||
                       actionTitle.contains("reject") ||
                       actionTitle.contains("dismiss") ||
                       actionTitle.contains("end") ||
                       actionTitle.contains("hang up") ||
                       actionTitle.contains("अस्वीकार") ||
                       actionTitle.contains("काटें")
            ) {
                declineIntent = action.actionIntent
            }
        }

        val isOngoingConnected = lowerText.contains("ongoing call") ||
                                 lowerText.contains("ongoing voice call") ||
                                 lowerText.contains("ongoing video call") ||
                                 (answerIntent == null && declineIntent != null && lowerText.matches(Regex(".*\\b\\d{2}:\\d{2}\\b.*")))

        val isRingingIncoming = !isOngoingConnected && (
            answerIntent != null ||
            hasIncomingCallKeywords ||
            (isDialerPkg && isCallCategory)
        )

        if (isOngoingConnected) {
            // Call just transitioned from ringing to connected (e.g. manual pickup on WhatsApp or Dialer)
            restoreRingtoneVolume()
            currentIncomingCall = null
            if (!wasJarvisPausedForCall &&
                (isFeatureActive() || JarvisConversationService.isSessionOn.value || JarvisConversationService.isStandby.value)
            ) {
                Log.i(TAG, "Ongoing connected call notification detected -> 0ms immediate JARVIS mic release")
                pauseJarvisListeningDuringCall()
            }
            return true
        }

        if (!isRingingIncoming) {
            return true
        }

        if (!isFeatureActive()) {
            Log.d(TAG, "Incoming call notification detected, but Call Management is disabled or Jarvis service is off.")
            return true
        }

        // Verify caller is in Saved Contacts (check rawTitle first, then rawText if rawTitle is generic like "Incoming call")
        val savedContact = contactResolver.findSavedContactByNumberOrName(rawTitle, rawTitle)
            ?: contactResolver.findSavedContactByNumberOrName(rawText, rawText)
            ?: findCallerFromAccessibilityScreen()
        if (savedContact == null) {
            Log.i(TAG, "Incoming call from '$rawTitle' / '$rawText' ($pkg) is NOT in saved contacts; ignoring.")
            return true
        }

        val callSource = if (isWhatsAppPkg) CallSource.WHATSAPP else CallSource.CELLULAR
        val isVideo = lowerText.contains("video")

        val existing = currentIncomingCall
        if (existing != null && existing.contact.phoneNumber == savedContact.phoneNumber) {
            // Update PendingIntents if we didn't have them yet
            currentIncomingCall = existing.copy(
                notificationKey = sbn.key,
                answerIntent = answerIntent ?: existing.answerIntent,
                declineIntent = declineIntent ?: existing.declineIntent,
                replyAction = replyAction ?: existing.replyAction,
                isVideo = isVideo || existing.isVideo
            )
            lowerIncomingRingtone()
            return true
        }

        onSavedContactCallDetected(
            ActiveIncomingCall(
                contact = savedContact,
                source = callSource,
                notificationKey = sbn.key,
                answerIntent = answerIntent,
                declineIntent = declineIntent,
                replyAction = replyAction,
                isVideo = isVideo
            )
        )
        return true
    }

    fun onNotificationRemoved(sbn: StatusBarNotification) {
        val key = sbn.key ?: return
        val active = currentIncomingCall ?: return
        if (active.notificationKey != key) return

        // Do NOT clear currentIncomingCall or restore loud ringtone if the phone is still ringing!
        // On many Android devices (ColorOS, Realme, Samsung, Xiaomi), heads-up call notifications collapse
        // or get replaced by the full-screen InCallUI while the phone is still ringing.
        if (isDeviceCurrentlyRinging()) {
            Log.d(TAG, "Call notification removed/collapsed while device is still ringing; keeping active call state.")
            return
        }

        if (active.source == CallSource.CELLULAR && telephonyCallbackRegistered) {
            // TelephonyCallback (CALL_STATE_OFFHOOK / CALL_STATE_IDLE) is authoritative for cellular calls
            Log.d(TAG, "Deferring cellular call end state to TelephonyCallback.")
            return
        }

        // Delay 1500ms to ensure notification wasn't simply updated/collapsed while call is still active
        mainHandler.postDelayed({
            val currentNow = currentIncomingCall
            if (currentNow != null && currentNow.notificationKey == key && !isDeviceCurrentlyRinging()) {
                restoreRingtoneVolume()
                val inComm = audioManager.mode == AudioManager.MODE_IN_CALL ||
                             audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
                lastRejectedCall = currentNow.copy(detectedAtMs = System.currentTimeMillis())
                currentIncomingCall = null
                if (inComm) {
                    pauseJarvisListeningDuringCall()
                }
            }
        }, 1500L)
    }

    private fun onSavedContactCallDetected(incoming: ActiveIncomingCall) {
        val now = System.currentTimeMillis()
        val callerKey = "${incoming.source}_${incoming.contact.phoneNumber}"
        currentIncomingCall = incoming
        startFastRingingPickupWatcher()

        // 1. Lower ringtone to minimum non-zero volume (1) so phone stays in Normal Mode (never Vibrate Mode)
        lowerIncomingRingtone()

        // Deduplicate announcement within 15 seconds for the same ringing call
        if (callerKey == lastAnnouncedCallerKey && (now - lastAnnouncedTimeMs) < 15_000L) {
            return
        }
        lastAnnouncedCallerKey = callerKey
        lastAnnouncedTimeMs = now

        val callTypeLabel = when {
            incoming.source == CallSource.WHATSAPP && incoming.isVideo -> "WhatsApp video call"
            incoming.source == CallSource.WHATSAPP -> "WhatsApp voice call"
            else -> "incoming phone call"
        }

        val userTitle = try {
            val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
            com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(prefs.personality, prefs.userName)
        } catch (_: Exception) {
            "Boss"
        }

        val spokenAnnouncement = when {
            incoming.source == CallSource.WHATSAPP && incoming.isVideo ->
                "$userTitle, ${incoming.contact.name} ki WhatsApp video call aa rahi hai."
            incoming.source == CallSource.WHATSAPP ->
                "$userTitle, ${incoming.contact.name} ki WhatsApp call aa rahi hai."
            else ->
                "$userTitle, ${incoming.contact.name} ki call aa rahi hai."
        }

        val geminiPrompt = "[PROACTIVE INCOMING CALL ALERT]: Saved contact \"${incoming.contact.name}\" is calling now ($callTypeLabel). Speak ONLY this exact short announcement in Hinglish: \"$spokenAnnouncement\" — DO NOT ask what to do, DO NOT list options like pick up, speaker, or reject. Just announce the caller's name and stop speaking immediately so the user can give their command."

        Log.i(TAG, "Announcing incoming $callTypeLabel from saved contact: ${incoming.contact.name}")
        JarvisConversationService.wakeOrAnnounceIncomingCall(
            context = context,
            promptForGemini = geminiPrompt,
            spokenAnnouncement = spokenAnnouncement
        )
    }

    @SuppressLint("MissingPermission")
    private fun queryLatestRingingNumberFromCallLog(): String? {
        val hasCallLog = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALL_LOG
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCallLog) return null

        return try {
            val now = System.currentTimeMillis()
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE),
                "${CallLog.Calls.DATE} >= ?",
                arrayOf((now - 8_000L).toString()),
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(CallLog.Calls.NUMBER)
                    val dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE)
                    val callDate = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    if (idx >= 0 && kotlin.math.abs(now - callDate) <= 8_000L) {
                        cursor.getString(idx)
                    } else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // 2. Low-Volume Ringtone Management (Preserves Normal Mode, Never Vibrate)
    // -------------------------------------------------------------------------

    private fun lowerIncomingRingtone() {
        try {
            // Only lower volume if phone is in Normal ringer mode.
            // Never set STREAM_RING to 0 and never call ADJUST_MUTE, as Android switches to Vibrate Mode on volume 0!
            if (audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                return
            }
            val currentRingVol = audioManager.getStreamVolume(AudioManager.STREAM_RING)
            if (!isRingtoneLoweredByJarvis && currentRingVol > 1) {
                savedRingVolume = currentRingVol
                isRingtoneLoweredByJarvis = true
            }
            if (currentRingVol > 1) {
                audioManager.setStreamVolume(AudioManager.STREAM_RING, 1, 0)
                if (audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                    audioManager.ringerMode = AudioManager.RINGER_MODE_NORMAL
                }
                Log.i(TAG, "Lowered STREAM_RING volume to 1 (savedRingVolume=$savedRingVolume) while keeping Normal Mode")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not lower ringtone stream: ${e.message}")
        }
    }

    fun restoreRingtoneVolume() {
        if (!isRingtoneLoweredByJarvis) return
        isRingtoneLoweredByJarvis = false
        try {
            if (savedRingVolume > 1 && audioManager.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
                audioManager.setStreamVolume(AudioManager.STREAM_RING, savedRingVolume, 0)
                Log.i(TAG, "Restored STREAM_RING volume to $savedRingVolume")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not restore ringtone volume: ${e.message}")
        } finally {
            savedRingVolume = -1
        }
    }

    // -------------------------------------------------------------------------
    // 3. Call Actions: Pick Up Normal, Pick Up Speaker, Reject, Reject w/ Msg
    // -------------------------------------------------------------------------

    private fun sendPendingIntentSafely(pendingIntent: PendingIntent): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val options = android.app.ActivityOptions.makeBasic().apply {
                    setPendingIntentBackgroundActivityStartMode(
                        android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                }
                pendingIntent.send(context, 0, null, null, null, null, options.toBundle())
            } else {
                pendingIntent.send()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "PendingIntent.send failed: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun answerIncomingCall(onSpeaker: Boolean): String {
        val incoming = currentIncomingCall
        val callerName = incoming?.contact?.name ?: "caller"
        val isWhatsApp = incoming?.source == CallSource.WHATSAPP

        var answered = false

        // 1. For Cellular calls (or unknown source), ALWAYS try TelecomManager.acceptRingingCall() FIRST!
        // Notification PendingIntents on many OEM dialers only open the InCallUI screen without answering.
        if (!isWhatsApp && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val hasAnswerPerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ANSWER_PHONE_CALLS
            ) == PackageManager.PERMISSION_GRANTED
            if (hasAnswerPerm) {
                try {
                    @Suppress("DEPRECATION")
                    telecomManager?.acceptRingingCall()
                    answered = true
                    Log.i(TAG, "Answered cellular call via TelecomManager.acceptRingingCall()")
                } catch (e: Exception) {
                    Log.w(TAG, "TelecomManager.acceptRingingCall failed: ${e.message}")
                }
            }
        }

        // 2. For WhatsApp calls (or if TelecomManager wasn't available), send Notification Answer PendingIntent
        if ((!answered || isWhatsApp) && incoming?.answerIntent != null) {
            if (sendPendingIntentSafely(incoming.answerIntent)) {
                answered = true
                Log.i(TAG, "Answered call from $callerName via Notification PendingIntent")
            }
        }

        // 3. Fallback verification at 300ms: if still ringing (e.g. OEM dialer ignored TelecomManager),
        // fire Notification PendingIntent AND Accessibility UI Answer button click!
        mainHandler.postDelayed({
            if (isDeviceCurrentlyRinging() || isWhatsApp) {
                if (incoming?.answerIntent != null && !isWhatsApp) {
                    sendPendingIntentSafely(incoming.answerIntent)
                }
                clickCallUiButton(isAnswer = true)
            }
        }, 300L)

        currentIncomingCall = null
        mainHandler.postDelayed({ restoreRingtoneVolume() }, 600L)

        // Configure Speakerphone routing if requested across call connection stages
        if (onSpeaker) {
            setSpeakerphoneEnabled(true)
            for (delayMs in listOf(350L, 800L, 1400L, 2200L, 3200L)) {
                mainHandler.postDelayed({
                    if (!wasJarvisPausedForCall) return@postDelayed
                    setSpeakerphoneEnabled(true)
                    if (delayMs == 1400L || delayMs == 2200L) {
                        clickSpeakerButtonIfNecessary()
                    }
                }, delayMs)
            }
        } else {
            setSpeakerphoneEnabled(false)
        }

        // 0ms immediate mic release so the user's call has exclusive microphone access right away
        pauseJarvisListeningDuringCall()

        val userTitle = activeUserTitle()
        val selfPronoun = activeSelfPronoun()
        return if (onSpeaker) {
            "$userTitle, $selfPronoun $callerName ka call speaker par pick kar liya hai."
        } else {
            "$userTitle, $selfPronoun $callerName ka call pick kar liya hai."
        }
    }

    private fun activeUserTitle(): String {
        return try {
            val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
            com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(prefs.personality, prefs.userName)
        } catch (_: Exception) {
            "Boss"
        }
    }

    private fun activeSelfPronoun(): String {
        return try {
            val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
            if (com.jarvis.assistant.data.model.GeminiConstants.normalizePersona(prefs.personality) ==
                com.jarvis.assistant.data.model.GeminiConstants.PERSONA_VENOM
            ) "humne" else "maine"
        } catch (_: Exception) {
            "maine"
        }
    }

    @SuppressLint("MissingPermission")
    fun rejectIncomingCall(): String {
        val incoming = currentIncomingCall
        val callerName = incoming?.contact?.name ?: "caller"
        val isWhatsApp = incoming?.source == CallSource.WHATSAPP

        var rejected = false

        // 1. For Cellular calls (or unknown source), try TelecomManager.endCall() FIRST (API 28+)
        if (!isWhatsApp && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val hasAnswerPerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ANSWER_PHONE_CALLS
            ) == PackageManager.PERMISSION_GRANTED
            if (hasAnswerPerm) {
                try {
                    @Suppress("DEPRECATION")
                    rejected = telecomManager?.endCall() == true
                    Log.i(TAG, "Rejected cellular call via TelecomManager.endCall(): $rejected")
                } catch (e: Exception) {
                    Log.w(TAG, "TelecomManager.endCall failed: ${e.message}")
                }
            }
        }

        // 2. Also fire Notification Decline PendingIntent if not yet rejected or for WhatsApp / OEM dialers
        if ((!rejected || isWhatsApp) && incoming?.declineIntent != null) {
            if (sendPendingIntentSafely(incoming.declineIntent)) {
                rejected = true
                Log.i(TAG, "Rejected call from $callerName via Notification PendingIntent")
            }
        }

        // 3. Try Accessibility UI Decline Button Click immediately if not yet rejected, and verify at 200ms & 450ms
        if (!rejected) {
            rejected = clickCallUiButton(isAnswer = false)
        }
        for (verifyDelayMs in listOf(200L, 450L)) {
            mainHandler.postDelayed({
                if (isDeviceCurrentlyRinging()) {
                    if (incoming?.declineIntent != null) {
                        sendPendingIntentSafely(incoming.declineIntent)
                    }
                    clickCallUiButton(isAnswer = false)
                }
            }, verifyDelayMs)
        }

        if (incoming != null) {
            lastRejectedCall = incoming.copy(detectedAtMs = System.currentTimeMillis())
        }
        currentIncomingCall = null
        mainHandler.postDelayed({ restoreRingtoneVolume() }, 500L)
        return "${activeUserTitle()}, ${activeSelfPronoun()} $callerName ka call reject kar diya hai."
    }

    /**
     * Ensures any foreground UI launch (WhatsApp chat or SMS fallback UI) waits until the
     * incoming call has actually disconnected and the InCallUI banner is gone, preventing
     * screen collisions and UI jitter.
     */
    private fun runAfterCallDisconnected(wasRinging: Boolean, block: () -> Unit) {
        if (!wasRinging && !isDeviceCurrentlyRinging()) {
            block()
            return
        }
        var checks = 0
        val pollRunnable = object : Runnable {
            override fun run() {
                checks++
                if (!isDeviceCurrentlyRinging() || checks >= 6) {
                    block()
                } else {
                    if (checks == 2) {
                        clickCallUiButton(isAnswer = false)
                    }
                    mainHandler.postDelayed(this, 180L)
                }
            }
        }
        mainHandler.postDelayed(pollRunnable, 550L)
    }

    /**
     * Rejects the incoming call with an intelligent 1st-person Hinglish message.
     *
     * Rules:
     * 1. Smart Rewriting ("Using His Brain"): Converts 3rd-person or filler-heavy speech
     *    (e.g. "call cut kr de aur bol de ki like I will talk to him later") into a natural
     *    1st-person Hinglish message ("Main abhi thoda busy hoon, baad mein baat karunga.").
     * 2. WhatsApp-First Auto-Routing: Unless the user explicitly asked for SMS, automatically
     *    prefers WhatsApp if WhatsApp is installed on the device; if not installed (or if the
     *    contact isn't on WhatsApp), automatically switches to background SMS!
     */
    fun rejectCallWithMessage(customMessage: String?, explicitChannel: String? = null): String {
        val now = System.currentTimeMillis()
        // Deduplicate if the fast-path already rejected the call and sent the reply moments ago
        val recentCompleted = lastCompletedRejectReplyResult
        if (recentCompleted != null && (now - recentCompleted.first) < 12_000L && currentIncomingCall == null && !isDeviceCurrentlyRinging()) {
            Log.i(TAG, "Returning already-completed reject+reply result to prevent duplicate/false error")
            return recentCompleted.second
        }

        val incoming = currentIncomingCall
        val contact = getRecentOrActiveCallContact()
        if (contact == null) {
            if (isDeviceCurrentlyRinging()) {
                rejectIncomingCall()
                return "${activeUserTitle()}, ${activeSelfPronoun()} incoming call reject kar diya hai."
            }
            return "${activeUserTitle()}, abhi koi incoming call active nahi hai."
        }

        val rawTrimmed = customMessage?.trim() ?: ""
        val lowerRaw = rawTrimmed.lowercase(Locale.ROOT)
        val inferredChannel = explicitChannel?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
            ?: when {
                lowerRaw == "whatsapp" || lowerRaw == "on whatsapp" || lowerRaw == "whatsapp pe" || lowerRaw == "whatsapp par" -> "whatsapp"
                lowerRaw == "sms" || lowerRaw == "on sms" || lowerRaw == "sms se" || lowerRaw == "sms app se" || lowerRaw == "normal sms" -> "sms"
                else -> null
            }

        // Use SmartReplyFormatter ("Using His Brain") to rewrite into natural 1st-person Hinglish
        val messageToSend = com.jarvis.assistant.util.SmartReplyFormatter.formatSmartReply(
            rawInput = rawTrimmed,
            recipientName = contact.name,
            defaultFallback = DEFAULT_REJECT_MESSAGE
        )

        val wasRingingNow = incoming != null || isDeviceCurrentlyRinging()
        // Reject the ringing call first if still ringing
        if (wasRingingNow) {
            rejectIncomingCall()
        }

        pendingRejectReply = null
        val recentCall = lastRejectedCall ?: incoming

        // Determine channel:
        // - If user explicitly requested SMS -> use SMS (100% background first)
        // - Otherwise -> prefer WhatsApp if installed on device, else auto-switch to background SMS!
        val cleanChannel = inferredChannel ?: ""
        val forceSms = cleanChannel == "sms" || cleanChannel == "text" || cleanChannel == "normal message"
        val contactHasWhatsApp = (recentCall?.source == CallSource.WHATSAPP) || contactResolver.hasWhatsAppAccount(contact)

        val res = if (forceSms) {
            dispatchRejectMessageViaChannel(
                contact = contact,
                message = messageToSend,
                useWhatsApp = false,
                autoFallbackFromWhatsApp = false,
                wasRinging = wasRingingNow
            )
        } else if (contactHasWhatsApp) {
            dispatchRejectMessageViaChannel(
                contact = contact,
                message = messageToSend,
                useWhatsApp = true,
                autoFallbackFromWhatsApp = false,
                wasRinging = wasRingingNow
            )
        } else {
            Log.i(TAG, "WhatsApp not available for ${contact.name} -> auto-switching call reject reply to background SMS")
            dispatchRejectMessageViaChannel(
                contact = contact,
                message = messageToSend,
                useWhatsApp = false,
                autoFallbackFromWhatsApp = true,
                wasRinging = wasRingingNow
            )
        }

        lastCompletedRejectReplyResult = System.currentTimeMillis() to res
        return res
    }

    /**
     * Dispatches the staged reject message if the user specifies "WhatsApp" or "SMS" in a follow-up turn.
     */
    fun confirmRejectMessageChannel(channelChoice: String): String {
        val now = System.currentTimeMillis()
        val lower = channelChoice.trim().lowercase(Locale.ROOT)
        val useSms = lower.contains("sms") || lower.contains("text") || lower.contains("normal") || lower.contains("sim")
        val useWhatsApp = !useSms

        val pending = pendingRejectReply
        if (pending != null) {
            pendingRejectReply = null
            val res = dispatchRejectMessageViaChannel(pending.contact, pending.messageText, useWhatsApp = useWhatsApp)
            lastCompletedRejectReplyResult = now to res
            return res
        }

        // If fast-path already sent the reply in the last 15 seconds, return that success message!
        val recentCompleted = lastCompletedRejectReplyResult
        if (recentCompleted != null && (now - recentCompleted.first) < 15_000L) {
            Log.i(TAG, "confirmRejectMessageChannel: returning already-completed reply result")
            return recentCompleted.second
        }

        // Fallback: if call was recently rejected (or is still ringing), cut if needed and send default message
        val contact = getRecentOrActiveCallContact()
        if (contact != null) {
            val wasRingingNow = currentIncomingCall != null || isDeviceCurrentlyRinging()
            if (wasRingingNow) {
                rejectIncomingCall()
            }
            val formattedDefault = com.jarvis.assistant.util.SmartReplyFormatter.formatSmartReply(
                rawInput = null,
                recipientName = contact.name,
                defaultFallback = DEFAULT_REJECT_MESSAGE
            )
            val res = dispatchRejectMessageViaChannel(
                contact = contact,
                message = formattedDefault,
                useWhatsApp = useWhatsApp,
                wasRinging = wasRingingNow
            )
            lastCompletedRejectReplyResult = now to res
            return res
        }

        return "${activeUserTitle()}, call cut kar ke reply bhej diya gaya hai."
    }

    private fun trySendCallNotificationInlineReply(action: Notification.Action?, message: String): Boolean {
        if (action == null) return false
        val remoteInputs = action.remoteInputs
        val actionIntent = action.actionIntent
        if (remoteInputs.isNullOrEmpty() || actionIntent == null) return false

        return try {
            val fillInIntent = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            val bundle = Bundle()
            for (ri in remoteInputs) {
                bundle.putCharSequence(ri.resultKey, message)
            }
            RemoteInput.addResultsToIntent(remoteInputs, fillInIntent, bundle)
            actionIntent.send(context, 0, fillInIntent)
            Log.i(TAG, "Sent inline RemoteInput reply directly via call notification action!")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Call notification inline reply failed: ${e.message}")
            false
        }
    }

    private fun dispatchRejectMessageViaChannel(
        contact: ContactInfo,
        message: String,
        useWhatsApp: Boolean,
        autoFallbackFromWhatsApp: Boolean = false,
        wasRinging: Boolean = false
    ): String {
        val recentCall = lastRejectedCall ?: currentIncomingCall
        return if (useWhatsApp) {
            // 1. Try 100% silent background reply via Call Notification RemoteInput or active WhatsApp Notification RemoteInput
            val sentSilentlyViaCallNotif = recentCall?.source == CallSource.WHATSAPP &&
                trySendCallNotificationInlineReply(recentCall.replyAction, message)
            val sentSilentlyViaMsgNotif = !sentSilentlyViaCallNotif &&
                com.jarvis.assistant.automation.notification.JarvisNotificationManager
                    .getInstance(context)
                    .sendDirectSilentReplyIfAvailable(contact.name, "whatsapp", message)

            if (sentSilentlyViaCallNotif || sentSilentlyViaMsgNotif) {
                return "${activeUserTitle()}, ${activeSelfPronoun()} ${contact.name} ka call cut kar ke background mein WhatsApp par reply bhej diya hai: \"$message\"."
            }

            // 2. Otherwise dispatch via WhatsAppMessenger + Accessibility auto-send AFTER call disconnects
            //    so the incoming call screen never collides with WhatsApp UI.
            runAfterCallDisconnected(wasRinging) {
                JarvisAccessibilityService.setWhatsAppFallbackToSms(
                    contactName = contact.name,
                    phoneNumber = contact.phoneNumber,
                    message = message
                ) {
                    Log.i(TAG, "WhatsApp reported contact ${contact.name} is not on WhatsApp -> executing automatic background SMS fallback!")
                    sendSmsMessage(contact, message, recentCall, autoFallbackFromWhatsApp = true, wasRinging = false)
                }

                val res = WhatsAppMessenger.sendMessage(
                    context = context,
                    recipientName = contact.name,
                    message = message,
                    confirmed = true,
                    explicitPhoneNumber = contact.phoneNumber
                )
                if (res !is WhatsAppMessenger.SendResult.Success) {
                    Log.w(TAG, "WhatsApp send returned $res for ${contact.name}; falling back to background SMS automatically.")
                    JarvisAccessibilityService.clearWhatsAppFallbackToSms()
                    sendSmsMessage(contact, message, recentCall, autoFallbackFromWhatsApp = true, wasRinging = false)
                }
            }
            "${activeUserTitle()}, ${activeSelfPronoun()} ${contact.name} ka call cut kar ke WhatsApp par reply bhej diya hai: \"$message\"."
        } else {
            sendSmsMessage(contact, message, recentCall, autoFallbackFromWhatsApp = autoFallbackFromWhatsApp, wasRinging = wasRinging)
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveSmsManagers(): List<SmsManager> {
        val managers = mutableListOf<SmsManager>()
        try {
            val defaultSubId = SubscriptionManager.getDefaultSmsSubscriptionId()
            if (defaultSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.getSystemService(SmsManager::class.java)
                        ?.createForSubscriptionId(defaultSubId)
                        ?.let { managers.add(it) }
                } else {
                    @Suppress("DEPRECATION")
                    managers.add(SmsManager.getSmsManagerForSubscriptionId(defaultSubId))
                }
            }
        } catch (_: Exception) {}

        try {
            val sysSms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            if (sysSms != null && !managers.contains(sysSms)) {
                managers.add(sysSms)
            }
        } catch (_: Exception) {}

        // Dual-SIM fallback: if default SMS subscription isn't set on a dual-SIM phone, check active SIMs
        val hasPhoneState = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (hasPhoneState) {
            try {
                val subMgr = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                val activeSubs = subMgr?.activeSubscriptionInfoList.orEmpty()
                for (sub in activeSubs) {
                    val subSms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        context.getSystemService(SmsManager::class.java)?.createForSubscriptionId(sub.subscriptionId)
                    } else {
                        @Suppress("DEPRECATION")
                        SmsManager.getSmsManagerForSubscriptionId(sub.subscriptionId)
                    }
                    if (subSms != null && !managers.contains(subSms)) {
                        managers.add(subSms)
                    }
                }
            } catch (_: Exception) {}
        }

        return managers
    }

    fun sendSmsMessage(
        contact: ContactInfo,
        message: String,
        recentCall: ActiveIncomingCall? = null,
        autoFallbackFromWhatsApp: Boolean = false,
        wasRinging: Boolean = false
    ): String {
        val userTitle = activeUserTitle()
        val selfPronoun = activeSelfPronoun()
        val prefixReason = if (autoFallbackFromWhatsApp) {
            "$userTitle, ${contact.name} ka WhatsApp nahi milne par $selfPronoun call cut kar ke"
        } else {
            "$userTitle, $selfPronoun ${contact.name} ka call cut kar ke"
        }

        // 1. Check if the cellular call notification or SMS notification has a direct silent RemoteInput action
        val sentViaCallNotif = recentCall?.source == CallSource.CELLULAR &&
            trySendCallNotificationInlineReply(recentCall.replyAction, message)
        val sentViaSmsNotif = !sentViaCallNotif &&
            com.jarvis.assistant.automation.notification.JarvisNotificationManager
                .getInstance(context)
                .sendDirectSilentReplyIfAvailable(contact.name, "messages", message)
        if (sentViaCallNotif || sentViaSmsNotif) {
            return "$prefixReason background mein SMS reply bhej diya hai: \"$message\"."
        }

        // 2. Sanitize phone number strictly (prepare both +91 E.164 and 10-digit local format for carrier compatibility)
        val rawPhone = contact.phoneNumber.trim()
        val digitsOnly = rawPhone.replace(Regex("[^0-9]"), "")
        val formattedPhone = when {
            rawPhone.startsWith("+") && digitsOnly.isNotEmpty() -> "+$digitsOnly"
            digitsOnly.length == 10 -> "+91$digitsOnly"
            digitsOnly.length == 11 && digitsOnly.startsWith("0") -> "+91${digitsOnly.substring(1)}"
            digitsOnly.length == 12 && digitsOnly.startsWith("91") -> "+$digitsOnly"
            digitsOnly.isNotEmpty() -> digitsOnly
            else -> rawPhone
        }
        val local10Digit = if (digitsOnly.length >= 10) digitsOnly.takeLast(10) else formattedPhone
        val candidateNumbers = listOf(formattedPhone, local10Digit).distinct().filter { it.isNotBlank() }

        val hasSmsPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED

        // 3. Send 100% silently in the background via SmsManager (supports single & dual SIM + multipart messages)
        if (hasSmsPerm && candidateNumbers.isNotEmpty()) {
            val smsManagers = resolveSmsManagers()
            for (smsManager in smsManagers) {
                for (targetNum in candidateNumbers) {
                    try {
                        val parts = smsManager.divideMessage(message)
                        if (parts != null && parts.size > 1) {
                            smsManager.sendMultipartTextMessage(targetNum, null, parts, null, null)
                        } else {
                            smsManager.sendTextMessage(targetNum, null, message, null, null)
                        }
                        Log.i(TAG, "Sent 100% silent background SMS to ${contact.name} ($targetNum): '$message'")
                        return "$prefixReason background mein SMS reply bhej diya hai: \"$message\"."
                    } catch (e: Exception) {
                        Log.w(TAG, "SmsManager attempt failed for $targetNum, trying next format/SIM: ${e.message}")
                    }
                }
            }
        }

        // 4. Fallback ONLY if background SmsManager could not send: wait until call is disconnected,
        //    then open SMS app AND auto-tap Send once cleanly via Accessibility!
        return try {
            runAfterCallDisconnected(wasRinging) {
                JarvisAccessibilityService.triggerSmsSend(message)
                val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$formattedPhone")).apply {
                    putExtra("sms_body", message)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val launched = ActivityLauncherHelper.startActivitySafely(context, smsIntent)
                if (!launched) {
                    Log.w(TAG, "Failed to launch SMS composer fallback for ${contact.name}")
                    lastCompletedRejectReplyResult = System.currentTimeMillis() to
                        "${activeUserTitle()}, SMS app open nahi ho paaya. Please manually message check kar lein."
                }
            }
            "$prefixReason SMS app khol kar reply bhej raha hoon: \"$message\"."
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send SMS: ${e.message}")
            "${activeUserTitle()}, SMS bhejne mein error aaya."
        }
    }

    // -------------------------------------------------------------------------
    // 4. Speakerphone, Mute & Mic Release Helpers
    // -------------------------------------------------------------------------

    fun setSpeakerphoneEnabled(enabled: Boolean): String {
        try {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = enabled

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (enabled) {
                    val speakerDevice = audioManager.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speakerDevice != null) {
                        audioManager.setCommunicationDevice(speakerDevice)
                    }
                } else {
                    audioManager.clearCommunicationDevice()
                }
            }
            Log.i(TAG, "Speakerphone set to: $enabled")
        } catch (e: Exception) {
            Log.w(TAG, "Error toggling speakerphone: ${e.message}")
        }
        return if (enabled) "Speakerphone turned on." else "Speakerphone turned off."
    }

    fun setCallMicrophoneMuted(muted: Boolean): String {
        return try {
            audioManager.isMicrophoneMute = muted
            if (muted) "Call microphone muted." else "Call microphone unmuted."
        } catch (e: Exception) {
            Log.w(TAG, "Error muting call microphone: ${e.message}")
            "Could not change call mute state."
        }
    }

    private fun pauseJarvisListeningDuringCall() {
        wasJarvisPausedForCall = true
        Log.i(TAG, "Call connected -> 0ms stopping JARVIS listening so call has full microphone access")
        JarvisConversationService.pauseForActivePhoneCall()
        startCallEndWatchdog()
    }

    private var fastRingingWatcherRunnable: Runnable? = null
    private var callEndWatchdogRunnable: Runnable? = null

    /**
     * Fast 150ms watcher while a call is ringing so manual screen pickup on any Android version
     * triggers 0ms mic release as soon as AudioManager enters MODE_IN_CALL or MODE_IN_COMMUNICATION.
     */
    private fun startFastRingingPickupWatcher() {
        fastRingingWatcherRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                if (wasJarvisPausedForCall) return
                val mode = audioManager.mode
                val externalCommActive = mode == AudioManager.MODE_IN_COMMUNICATION &&
                    (!JarvisConversationService.isUsingOwnCommunicationMode || isCellularCallOffhook())
                if (mode == AudioManager.MODE_IN_CALL || externalCommActive) {
                    restoreRingtoneVolume()
                    currentIncomingCall = null
                    pauseJarvisListeningDuringCall()
                    return
                }
                if (currentIncomingCall != null || isDeviceCurrentlyRinging()) {
                    mainHandler.postDelayed(this, 150L)
                }
            }
        }
        fastRingingWatcherRunnable = runnable
        mainHandler.postDelayed(runnable, 150L)
    }

    /**
     * Polls audio mode for WhatsApp/cellular calls so Jarvis automatically resumes Active Mode
     * as soon as the call finishes.
     */
    private fun startCallEndWatchdog() {
        callEndWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                if (!wasJarvisPausedForCall) return
                val mode = audioManager.mode
                val externalCommActive = mode == AudioManager.MODE_IN_COMMUNICATION &&
                    (!JarvisConversationService.isUsingOwnCommunicationMode || isCellularCallOffhook())
                val stillInCall = mode == AudioManager.MODE_IN_CALL || externalCommActive
                if (!stillInCall && currentIncomingCall == null && !isDeviceCurrentlyRinging()) {
                    wasJarvisPausedForCall = false
                    Log.i(TAG, "Call audio session ended -> Resuming JARVIS Active Mode")
                    JarvisConversationService.resumeActiveAfterPhoneCall(context)
                } else {
                    mainHandler.postDelayed(this, 1000L)
                }
            }
        }
        callEndWatchdogRunnable = runnable
        mainHandler.postDelayed(runnable, 1500L)
    }

    private fun clickCallUiButton(isAnswer: Boolean): Boolean {
        val a11y = JarvisAccessibilityService.instance ?: return false
        val roots = a11y.getAllActiveWindowRoots()
        val keywords = if (isAnswer) {
            listOf("answer", "accept", "pick up", "उत्तर", "स्वीकार", "उठाएं")
        } else {
            listOf("decline", "reject", "end call", "hang up", "dismiss", "अस्वीकार", "काटें")
        }
        val idKeywords = if (isAnswer) {
            listOf("answer", "accept", "pickup", "btn_answer")
        } else {
            listOf("decline", "reject", "end_call", "hangup", "btn_reject", "btn_decline")
        }

        for (root in roots) {
            val matchedNode = findMatchingCallNode(root, keywords, idKeywords, 0)
            if (matchedNode != null) {
                if (matchedNode.isClickable && matchedNode.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
                if (matchedNode.parent?.isClickable == true && matchedNode.parent.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
                val rect = android.graphics.Rect()
                matchedNode.getBoundsInScreen(rect)
                if (a11y.performClickAtRect(rect)) {
                    return true
                }
            }
        }
        return false
    }

    private fun findMatchingCallNode(
        node: android.view.accessibility.AccessibilityNodeInfo?,
        textKeywords: List<String>,
        idKeywords: List<String>,
        depth: Int
    ): android.view.accessibility.AccessibilityNodeInfo? {
        if (node == null || depth > 14) return null
        val text = node.text?.toString()?.lowercase(Locale.ROOT) ?: ""
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
        val viewId = node.viewIdResourceName?.lowercase(Locale.ROOT)?.substringAfterLast('/') ?: ""

        val matchesTextOrDesc = textKeywords.any { kw ->
            text == kw || desc == kw || text.contains(kw) || desc.contains(kw)
        }
        val matchesId = idKeywords.any { kw -> viewId.contains(kw) }

        if (matchesTextOrDesc || matchesId) {
            return node
        }

        for (i in 0 until node.childCount) {
            val found = findMatchingCallNode(node.getChild(i), textKeywords, idKeywords, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun clickSpeakerButtonIfNecessary() {
        val a11y = JarvisAccessibilityService.instance ?: return
        val roots = a11y.getAllActiveWindowRoots()
        val keywords = listOf("speaker", "speakerphone", "audio route", "स्पीकर")
        val idKeywords = listOf("speaker", "audio_button", "voice_call_speaker")
        for (root in roots) {
            val node = findMatchingCallNode(root, keywords, idKeywords, 0)
            if (node != null && !node.isSelected && !node.isChecked) {
                if (node.isClickable && node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
                    return
                }
                if (node.parent?.isClickable == true && node.parent.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
                    return
                }
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                a11y.performClickAtRect(rect)
                return
            }
        }
    }
}
