package com.jarvis.assistant.automation.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class JarvisAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "JarvisAccessibility"

        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
        fun isEnabled(): Boolean = instance != null

        fun triggerWhatsAppSend(targetText: String? = null) {
            instance?.armWhatsAppSend(targetText)
        }

        @Volatile
        private var whatsAppFallbackSmsAction: (() -> Unit)? = null

        fun setWhatsAppFallbackToSms(
            contactName: String,
            phoneNumber: String,
            message: String,
            onNotOnWhatsApp: () -> Unit
        ) {
            whatsAppFallbackSmsAction = onNotOnWhatsApp
        }

        fun clearWhatsAppFallbackToSms() {
            whatsAppFallbackSmsAction = null
        }

        fun triggerWhatsAppCall(isVideo: Boolean) {
            instance?.armWhatsAppCall(isVideo)
        }

        fun triggerYouTubeAutoPlay() {
            instance?.armYouTubePlay()
        }

        fun triggerYouTubeSubscribe() {
            instance?.armYouTubeSubscribe()
        }

        fun triggerYouTubeFullscreen() {
            instance?.armYouTubeFullscreen()
        }

        fun triggerWhatsAppDelete(forEveryone: Boolean) {
            instance?.armWhatsAppDelete(forEveryone)
        }

        fun triggerSmsSend(targetText: String? = null) {
            instance?.armSmsSend(targetText)
        }

        fun triggerCustomMediaAppPlay(appName: String, songQuery: String) {
            instance?.armCustomMediaAppPlay(appName, songQuery)
        }

        fun cancelCustomMediaAppPlay() {
            instance?.let {
                it.isWaitingForCustomMediaPlay = false
                it.pendingCustomMediaSong = ""
            }
        }

        fun cancelYouTubeAutoPlay() {
            instance?.isWaitingForYouTubePlay = false
        }

        fun cancelWhatsAppTasks() {
            instance?.let {
                it.isWaitingForWhatsAppSend = false
                it.pendingWhatsAppMessage = null
                it.isWaitingForWhatsAppCall = false
                it.isWaitingForWhatsAppDelete = false
                whatsAppFallbackSmsAction = null
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val taskHandler = Handler(Looper.getMainLooper())

    private var isWaitingForWhatsAppSend = false
    private var pendingWhatsAppMessage: String? = null
    private var whatsAppArmTime = 0L
    private var whatsAppSendTaps = 0
    private var lastWhatsAppTapTimeMs = 0L

    private var isWaitingForSmsSend = false
    private var pendingSmsMessage: String? = null
    private var smsArmTime = 0L
    private var smsSendTaps = 0
    private var lastSmsTapTimeMs = 0L

    private var lastA11yEventAttemptTimeMs = 0L

    private var isWaitingForWhatsAppCall = false
    private var isVideoCall = false
    private var whatsAppCallArmTime = 0L
    private var whatsAppCallTaps = 0

    private var isWaitingForYouTubePlay = false
    private var youTubeArmTime = 0L

    private var isWaitingForYouTubeSubscribe = false
    private var youTubeSubscribeArmTime = 0L

    private var isWaitingForYouTubeFullscreen = false
    private var youTubeFullscreenArmTime = 0L

    private var isWaitingForWhatsAppDelete = false
    private var deleteForEveryone = false
    private var whatsAppDeleteArmTime = 0L
    private var deleteStage = 0

    private var isWaitingForCustomMediaPlay = false
    private var pendingCustomMediaApp = ""
    private var pendingCustomMediaSong = ""
    private var customMediaArmTime = 0L
    private var customMediaStage = 0

    /**
     * Central Automation Mutex/Coordinator:
     * Ensures only ONE UI automation polling loop is active at any time so multiple tasks
     * never fight over the screen or dispatch simultaneous taps.
     */
    private fun cancelOtherAutomationTasks(keepTask: String) {
        taskHandler.removeCallbacksAndMessages(null)
        if (keepTask != "whatsapp_send") {
            isWaitingForWhatsAppSend = false
            pendingWhatsAppMessage = null
        }
        if (keepTask != "sms_send") {
            isWaitingForSmsSend = false
            pendingSmsMessage = null
        }
        if (keepTask != "whatsapp_call") {
            isWaitingForWhatsAppCall = false
        }
        if (keepTask != "youtube_play") {
            isWaitingForYouTubePlay = false
        }
        if (keepTask != "youtube_subscribe") {
            isWaitingForYouTubeSubscribe = false
        }
        if (keepTask != "youtube_fullscreen") {
            isWaitingForYouTubeFullscreen = false
        }
        if (keepTask != "whatsapp_delete") {
            isWaitingForWhatsAppDelete = false
        }
        if (keepTask != "custom_media") {
            isWaitingForCustomMediaPlay = false
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "JarvisAccessibilityService connected and active")
        ensureJarvisServiceActive()
    }

    private fun ensureJarvisServiceActive() {
        try {
            if (!com.jarvis.assistant.background.JarvisConversationService.isSessionOn.value &&
                !com.jarvis.assistant.background.JarvisConversationService.isStandby.value) {
                val intent = Intent(this, com.jarvis.assistant.background.JarvisConversationService::class.java).apply {
                    action = com.jarvis.assistant.background.JarvisConversationService.ACTION_ENTER_STANDBY
                }
                androidx.core.content.ContextCompat.startForegroundService(this, intent)
                Log.i(TAG, "JarvisAccessibilityService ensured JarvisConversationService is running in standby")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start JarvisConversationService from accessibility service: ${e.message}")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return

        val learningManager = com.jarvis.assistant.automation.learning.TaskLearningManager.getInstance(this)
        if (learningManager.isTeaching.value) {
            learningManager.onAccessibilityEvent(event, rootInActiveWindow)
        }

        val now = System.currentTimeMillis()
        // Debounce event-driven automation triggers so AccessibilityEvents do not race with polling loops
        if (now - lastA11yEventAttemptTimeMs < 550L) {
            return
        }

        if (isWaitingForWhatsAppSend && (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b")) {
            if (now - whatsAppArmTime < 14000) {
                lastA11yEventAttemptTimeMs = now
                attemptWhatsAppSendAction(0)
            } else {
                isWaitingForWhatsAppSend = false
                whatsAppFallbackSmsAction = null
            }
            return
        }

        if (isWaitingForWhatsAppCall && (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b")) {
            if (now - whatsAppCallArmTime < 14000) {
                lastA11yEventAttemptTimeMs = now
                attemptWhatsAppCallAction(0)
            } else {
                isWaitingForWhatsAppCall = false
            }
            return
        }

        if (isWaitingForYouTubePlay && (pkg == "com.google.android.youtube" || pkg == "app.revanced.android.youtube")) {
            if (now - youTubeArmTime < 10000) {
                lastA11yEventAttemptTimeMs = now
                attemptClickFirstYouTubeVideo(0)
            } else {
                isWaitingForYouTubePlay = false
            }
            return
        }

        if (isWaitingForYouTubeSubscribe && (pkg == "com.google.android.youtube" || pkg == "app.revanced.android.youtube")) {
            if (now - youTubeSubscribeArmTime < 10000) {
                lastA11yEventAttemptTimeMs = now
                attemptYouTubeSubscribe()
            } else {
                isWaitingForYouTubeSubscribe = false
            }
            return
        }

        if (isWaitingForYouTubeFullscreen && (pkg == "com.google.android.youtube" || pkg == "app.revanced.android.youtube")) {
            if (now - youTubeFullscreenArmTime < 8000) {
                lastA11yEventAttemptTimeMs = now
                attemptYouTubeFullscreen(1)
            } else {
                isWaitingForYouTubeFullscreen = false
            }
            return
        }

        if (isWaitingForWhatsAppDelete && (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b")) {
            if (now - whatsAppDeleteArmTime < 15000) {
                lastA11yEventAttemptTimeMs = now
                attemptWhatsAppDeleteAction()
            } else {
                isWaitingForWhatsAppDelete = false
            }
            return
        }

        if (isWaitingForSmsSend && isSmsPackage(pkg)) {
            if (now - smsArmTime < 16000) {
                lastA11yEventAttemptTimeMs = now
                attemptSmsSendAction(0)
            } else {
                isWaitingForSmsSend = false
            }
            return
        }

        if (isWaitingForCustomMediaPlay && !pkg.contains("com.jarvis.assistant") && !pkg.contains("systemui")) {
            if (now - customMediaArmTime < 16000) {
                lastA11yEventAttemptTimeMs = now
                attemptCustomMediaPlayStep()
            } else {
                isWaitingForCustomMediaPlay = false
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "JarvisAccessibilityService interrupted")
    }

    override fun onDestroy() {
        taskHandler.removeCallbacksAndMessages(null)
        handler.removeCallbacksAndMessages(null)
        if (instance === this) instance = null
        super.onDestroy()
    }

    // -------------------------------------------------------------
    // WhatsApp Send & Text Injection
    // -------------------------------------------------------------

    fun scheduleWhatsAppAutoSend(targetText: String? = null) {
        if (!isWaitingForWhatsAppSend) {
            armWhatsAppSend(targetText)
        }
    }

    fun scheduleWhatsAppCallAutoTap(callType: String) {
        val isVideo = callType.lowercase().contains("video")
        if (!isWaitingForWhatsAppCall) {
            armWhatsAppCall(isVideo)
        }
    }

    fun armWhatsAppSend(targetText: String?) {
        cancelOtherAutomationTasks("whatsapp_send")
        isWaitingForWhatsAppSend = true
        if (!targetText.isNullOrBlank()) {
            pendingWhatsAppMessage = targetText
        }
        whatsAppArmTime = System.currentTimeMillis()
        whatsAppSendTaps = 0
        lastWhatsAppTapTimeMs = 0L
        Log.i(TAG, "Armed for WhatsApp auto-send (has text=${!pendingWhatsAppMessage.isNullOrBlank()})")

        // Rapid polling to catch WhatsApp UI as soon as it renders
        taskHandler.postDelayed({ pollWhatsAppSend(1) }, 500)
    }

    private fun pollWhatsAppSend(attempt: Int) {
        if (!isWaitingForWhatsAppSend || attempt > 16) {
            isWaitingForWhatsAppSend = false
            pendingWhatsAppMessage = null
            whatsAppFallbackSmsAction = null
            return
        }

        attemptWhatsAppSendAction(attempt)
        if (!isWaitingForWhatsAppSend) return

        val root = rootInActiveWindow ?: windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root
        if (whatsAppSendTaps >= 1 && root != null) {
            val entryText = getWhatsAppEntryText(root)
            if (entryText.isNullOrBlank()) {
                Log.i(TAG, "WhatsApp message sent! Entry field cleared. Ending auto-send polling.")
                isWaitingForWhatsAppSend = false
                pendingWhatsAppMessage = null
                whatsAppFallbackSmsAction = null
                return
            }
        }

        val delay = if (attempt < 4) 400L else 550L
        taskHandler.postDelayed({ pollWhatsAppSend(attempt + 1) }, delay)
    }

    private fun isNumberNotOnWhatsAppDialogPresent(root: AccessibilityNodeInfo): Boolean {
        val lowerTree = StringBuilder()
        collectAllTextInTree(root, lowerTree, 0)
        val combined = lowerTree.toString().lowercase()
        return combined.contains("isn't on whatsapp") ||
               combined.contains("is not on whatsapp") ||
               combined.contains("not on whatsapp") ||
               combined.contains("invite to whatsapp") ||
               combined.contains("whatsapp पर नहीं है")
    }

    private fun collectAllTextInTree(node: AccessibilityNodeInfo?, out: StringBuilder, depth: Int) {
        if (node == null || depth > 12 || out.length > 1500) return
        node.text?.let { out.append(it).append(' ') }
        node.contentDescription?.let { out.append(it).append(' ') }
        for (i in 0 until node.childCount) {
            collectAllTextInTree(node.getChild(i), out, depth + 1)
        }
    }

    private fun attemptWhatsAppSendAction(attempt: Int): Boolean {
        val rootNode = rootInActiveWindow ?: windows.firstOrNull { 
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION 
        }?.root ?: return false

        // 0. Check if WhatsApp popped up "The phone number ... isn't on WhatsApp"
        if (isNumberNotOnWhatsAppDialogPresent(rootNode)) {
            Log.w(TAG, "Detected 'Phone number isn't on WhatsApp' dialog! Dismissing & triggering SMS fallback.")
            isWaitingForWhatsAppSend = false
            pendingWhatsAppMessage = null
            // Dismiss OK / Cancel dialog button if present
            val okNodes = rootNode.findAccessibilityNodeInfosByViewId("android:id/button1") +
                          rootNode.findAccessibilityNodeInfosByViewId("android:id/button2") +
                          rootNode.findAccessibilityNodeInfosByText("OK")
            okNodes.firstOrNull()?.let { clickNodeAndTap(it) }
            val fallback = whatsAppFallbackSmsAction
            whatsAppFallbackSmsAction = null
            fallback?.invoke()
            return false
        }

        val currentEntryText = getWhatsAppEntryText(rootNode)

        // If we already tapped send at least once and the entry box is now empty, we're done!
        if (whatsAppSendTaps >= 1 && currentEntryText.isNullOrBlank()) {
            Log.i(TAG, "WhatsApp message sent successfully (entry is empty). Disarming.")
            isWaitingForWhatsAppSend = false
            pendingWhatsAppMessage = null
            whatsAppFallbackSmsAction = null
            return true
        }

        // 1. Text injection check: if text field is empty and we have a message (and haven't tapped send yet), inject it
        if (currentEntryText.isNullOrBlank() && whatsAppSendTaps == 0) {
            injectTextIfEmpty(rootNode)
        }

        // Ensure entry actually has text before attempting to click send!
        // When entry is empty, the button is guaranteed to be a microphone/voice note button.
        val textAfterInject = getWhatsAppEntryText(rootNode)
        if (textAfterInject.isNullOrBlank()) {
            Log.d(TAG, "Entry field is empty; skipping send click to prevent clicking mic (attempt $attempt)")
            return false
        }

        // Enforce cooldown between send taps so we never double-tap while UI is updating
        val now = System.currentTimeMillis()
        if (now - lastWhatsAppTapTimeMs < 650L) {
            return false
        }

        // 2. Find and click ONLY the actual Send button (never send_container which holds the mic)
        var clicked = false
        val sendButtonIds = listOf(
            "com.whatsapp:id/send",
            "com.whatsapp.w4b:id/send",
            "com.whatsapp:id/send_btn",
            "com.whatsapp:id/send_media_button",
            "com.whatsapp.w4b:id/send_btn"
        )
        for (id in sendButtonIds) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                if (isVoiceOrMicNode(node)) {
                    Log.d(TAG, "Ignoring voice/mic node with ID $id")
                    continue
                }
                if (clickNodeAndTap(node) || tapNodeOrParent(node)) {
                    Log.i(TAG, "Successfully clicked WhatsApp send button by ID: $id (attempt $attempt)")
                    clicked = true
                    whatsAppSendTaps++
                    lastWhatsAppTapTimeMs = now
                    break
                }
            }
            if (clicked) break
        }

        if (!clicked) {
            clicked = findAndClickSendInTree(rootNode)
            if (clicked) {
                whatsAppSendTaps++
                lastWhatsAppTapTimeMs = now
            }
        }

        if (clicked) {
            // Schedule an immediate verification check
            taskHandler.postDelayed({
                val checkRoot = rootInActiveWindow ?: windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root
                if (checkRoot != null && getWhatsAppEntryText(checkRoot).isNullOrBlank()) {
                    Log.i(TAG, "Verified: WhatsApp entry field is clear. Disarming send.")
                    isWaitingForWhatsAppSend = false
                    pendingWhatsAppMessage = null
                    whatsAppFallbackSmsAction = null
                }
            }, 320)
        }

        return clicked
    }

    private fun isVoiceOrMicNode(node: AccessibilityNodeInfo): Boolean {
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""
        val className = node.className?.toString()?.lowercase() ?: ""

        if (desc.contains("voice") || desc.contains("record") || desc.contains("audio") ||
            desc.contains("mic") || desc.contains("microphone") || desc.contains("ptt") ||
            desc.contains("hold to") || desc.contains("ध्वनि") || desc.contains("बोलकर")) {
            return true
        }
        if (viewId.contains("voice") || viewId.contains("record") || viewId.contains("mic") || viewId.contains("ptt")) {
            return true
        }
        // Inspect child elements
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val cDesc = child.contentDescription?.toString()?.lowercase() ?: ""
            val cId = child.viewIdResourceName?.lowercase() ?: ""
            if (cDesc.contains("voice") || cDesc.contains("record") || cDesc.contains("audio") ||
                cDesc.contains("mic") || cDesc.contains("ptt") || cId.contains("mic") || cId.contains("voice")) {
                return true
            }
        }
        return false
    }

    private fun getWhatsAppEntryText(root: AccessibilityNodeInfo): String? {
        val entryIds = listOf("com.whatsapp:id/entry", "com.whatsapp.w4b:id/entry")
        for (id in entryIds) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                val text = node.text?.toString()
                if (text != null) return text.trim()
            }
        }
        // Fallback: search EditText
        return findFirstEditTextContent(root)
    }

    private fun findFirstEditTextContent(node: AccessibilityNodeInfo): String? {
        if (node.className?.toString()?.contains("EditText") == true) {
            return node.text?.toString()?.trim()
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findFirstEditTextContent(child)
            if (result != null) return result
        }
        return null
    }

    private fun injectTextIfEmpty(root: AccessibilityNodeInfo) {
        val targetText = pendingWhatsAppMessage
        if (targetText.isNullOrBlank()) return

        val entryIds = listOf(
            "com.whatsapp:id/entry",
            "com.whatsapp.w4b:id/entry"
        )
        for (id in entryIds) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                val currentText = node.text?.toString()?.trim() ?: ""
                if (currentText.isBlank()) {
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, targetText)
                    }
                    val set = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    Log.i(TAG, "Injected text into WhatsApp entry field: success=$set")
                    return
                }
            }
        }

        // Fallback: check all EditTexts in the active tree
        findAndInjectEditText(root, targetText)
    }

    private fun findAndInjectEditText(node: AccessibilityNodeInfo, text: String): Boolean {
        if (node.className?.toString()?.contains("EditText") == true) {
            val currentText = node.text?.toString()?.trim() ?: ""
            if (currentText.isBlank()) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val set = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                Log.i(TAG, "Injected text into generic EditText: success=$set")
                return true
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findAndInjectEditText(child, text)) return true
        }
        return false
    }

    private fun findAndClickSendInTree(node: AccessibilityNodeInfo): Boolean {
        val contentDesc = node.contentDescription?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""

        val isSendDesc = contentDesc == "send" || contentDesc == "send message" || contentDesc == "enviar" || contentDesc == "भेजें"
        val isSendId = viewId.endsWith("/send") || viewId.endsWith("/send_btn") || viewId.endsWith("/send_button") || viewId.endsWith("/send_media_button")

        if ((isSendDesc || isSendId) && !isVoiceOrMicNode(node)) {
            if (clickNodeAndTap(node)) return true
        }

        // Always recurse into children even if this container holds a voice/mic sibling!
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findAndClickSendInTree(child)) return true
        }

        return false
    }

    // -------------------------------------------------------------
    // WhatsApp Voice & Video Calling
    // -------------------------------------------------------------

    fun armWhatsAppCall(video: Boolean) {
        cancelOtherAutomationTasks("whatsapp_call")
        isWaitingForWhatsAppCall = true
        isVideoCall = video
        whatsAppCallArmTime = System.currentTimeMillis()
        whatsAppCallTaps = 0
        Log.i(TAG, "Armed for WhatsApp auto-call (video=$video)")
        taskHandler.postDelayed({ pollWhatsAppCall(1) }, 500)
    }

    private fun pollWhatsAppCall(attempt: Int) {
        if (!isWaitingForWhatsAppCall || attempt > 18) {
            isWaitingForWhatsAppCall = false
            return
        }

        val completedOrClicked = attemptWhatsAppCallAction(attempt)
        if (completedOrClicked && whatsAppCallTaps >= 2) {
            isWaitingForWhatsAppCall = false
            return
        }

        val delay = if (attempt < 4) 400L else 600L
        taskHandler.postDelayed({ pollWhatsAppCall(attempt + 1) }, delay)
    }

    fun getAllActiveWindowRoots(): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { roots.add(it) }
        try {
            for (w in windows) {
                val r = w.root ?: continue
                if (roots.none { it == r }) {
                    roots.add(r)
                }
            }
        } catch (_: Exception) {}
        return roots
    }

    private fun attemptWhatsAppCallAction(attempt: Int): Boolean {
        val roots = getAllActiveWindowRoots()
        if (roots.isEmpty()) return false

        // 0. Check if already in active call screen (ringing / connected / end call visible)
        for (root in roots) {
            val endCallNodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/end_call")
            val endCallNodesB = root.findAccessibilityNodeInfosByViewId("com.whatsapp.w4b:id/end_call")
            if (endCallNodes.isNotEmpty() || endCallNodesB.isNotEmpty()) {
                Log.i(TAG, "WhatsApp call active screen detected! Disarming auto-call.")
                isWaitingForWhatsAppCall = false
                return true
            }
        }

        // 1. Check for system or WhatsApp confirmation dialog ("Start voice call?", "Call", etc.)
        val dialogButtons = listOf(
            "android:id/button1",
            "com.whatsapp:id/ok",
            "com.whatsapp:id/call_button",
            "com.whatsapp.w4b:id/call_button",
            "com.whatsapp:id/action_button",
            "com.whatsapp:id/confirm_button"
        )
        for (root in roots) {
            for (btnId in dialogButtons) {
                val nodes = root.findAccessibilityNodeInfosByViewId(btnId)
                for (node in nodes) {
                    if (clickNodeAndTap(node)) {
                        Log.i(TAG, "Clicked call confirmation dialog button: $btnId")
                        whatsAppCallTaps++
                        isWaitingForWhatsAppCall = false
                        return true
                    }
                }
            }

            // Also check confirmation dialog by text ("Call", "Start call", "कॉल करें")
            val confirmTexts = listOf("call", "start call", "video call", "start video call", "कॉल करें", "कॉल")
            for (txt in confirmTexts) {
                val nodes = root.findAccessibilityNodeInfosByText(txt)
                for (node in nodes) {
                    val nodeText = node.text?.toString()?.trim()?.lowercase() ?: ""
                    if (nodeText == txt || nodeText.startsWith("call ")) {
                        if (node.isClickable || node.parent?.isClickable == true) {
                            if (clickNodeAndTap(node)) {
                                Log.i(TAG, "Clicked confirmation dialog button by text '$txt'")
                                whatsAppCallTaps++
                                isWaitingForWhatsAppCall = false
                                return true
                            }
                        }
                    }
                }
            }
        }

        // 2. Click Top Action Bar Call Button (Video or Voice)
        val targetIds = if (isVideoCall) {
            listOf(
                "com.whatsapp:id/video_call",
                "com.whatsapp.w4b:id/video_call",
                "com.whatsapp:id/action_video_call",
                "com.whatsapp.w4b:id/action_video_call",
                "com.whatsapp:id/menuitem_conversations_call_video",
                "com.whatsapp:id/menuitem_video_call"
            )
        } else {
            listOf(
                "com.whatsapp:id/voice_call",
                "com.whatsapp.w4b:id/voice_call",
                "com.whatsapp:id/action_voice_call",
                "com.whatsapp.w4b:id/action_voice_call",
                "com.whatsapp:id/menuitem_conversations_call_voice",
                "com.whatsapp:id/menuitem_call",
                "com.whatsapp:id/action_call"
            )
        }

        for (root in roots) {
            for (id in targetIds) {
                val nodes = root.findAccessibilityNodeInfosByViewId(id)
                for (node in nodes) {
                    if (clickNodeAndTap(node)) {
                        Log.i(TAG, "Clicked WhatsApp call button by ID: $id (video=$isVideoCall)")
                        whatsAppCallTaps++
                        return true
                    }
                }
            }

            // Fallback by content description in tree
            val clicked = findAndClickCallButtonInTree(root, isVideoCall)
            if (clicked) {
                whatsAppCallTaps++
                return true
            }
        }

        return false
    }

    private fun findAndClickCallButtonInTree(node: AccessibilityNodeInfo, isVideo: Boolean): Boolean {
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""

        if (desc.contains("profile") || desc.contains("photo") || desc.contains("picture") ||
            desc.contains("avatar") || desc.contains("header") || desc.contains("navigate up") ||
            desc.contains("back") || viewId.contains("picture") || viewId.contains("avatar")) {
            return false
        }

        val targetMatched = if (isVideo) {
            (desc.contains("video call") || desc.contains("वीडियो कॉल") || viewId.contains("video_call")) && !desc.contains("voice")
        } else {
            (desc == "voice call" || desc.startsWith("voice call") || desc.contains("वॉइस कॉल") ||
             desc == "call" || desc.contains("audio call") || desc.contains("ऑडियो कॉल") ||
             viewId.endsWith("voice_call") || viewId.endsWith("action_call")) && !desc.contains("video")
        }

        if (targetMatched) {
            if (clickNodeAndTap(node)) {
                Log.i(TAG, "Clicked call button by match: desc='$desc', id='$viewId'")
                return true
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findAndClickCallButtonInTree(child, isVideo)) return true
        }

        return false
    }

    // -------------------------------------------------------------
    // YouTube Auto Play
    // -------------------------------------------------------------

    fun armYouTubePlay() {
        cancelOtherAutomationTasks("youtube_play")
        isWaitingForYouTubePlay = true
        youTubeArmTime = System.currentTimeMillis()
        Log.i(TAG, "Armed for YouTube auto-play")
        taskHandler.postDelayed({ pollYouTubePlay(1) }, 1000)
    }

    private fun pollYouTubePlay(attempt: Int) {
        if (!isWaitingForYouTubePlay || attempt > 10) {
            isWaitingForYouTubePlay = false
            return
        }
        val clicked = attemptClickFirstYouTubeVideo(attempt)
        if (!clicked) {
            taskHandler.postDelayed({ pollYouTubePlay(attempt + 1) }, 600)
        }
    }

    private fun attemptClickFirstYouTubeVideo(attempt: Int): Boolean {
        val rootNode = rootInActiveWindow ?: return false

        val videoViewIds = listOf(
            "com.google.android.youtube:id/thumbnail",
            "com.google.android.youtube:id/video_info",
            "com.google.android.youtube:id/title",
            "com.google.android.youtube:id/compact_renderer",
            "app.revanced.android.youtube:id/thumbnail",
            "app.revanced.android.youtube:id/title"
        )

        for (id in videoViewIds) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                if (clickNodeAndTap(node)) {
                    Log.i(TAG, "Clicked first YouTube video item by ID: $id (attempt $attempt)")
                    isWaitingForYouTubePlay = false
                    return true
                }
            }
        }

        return false
    }

    // -------------------------------------------------------------
    // Custom Media App (e.g. Echo, Spotify, YT Music) Search & Play
    // -------------------------------------------------------------

    fun armCustomMediaAppPlay(appName: String, songQuery: String) {
        if (songQuery.isBlank()) return
        cancelOtherAutomationTasks("custom_media")
        isWaitingForCustomMediaPlay = true
        pendingCustomMediaApp = appName
        pendingCustomMediaSong = songQuery.trim()
        customMediaArmTime = System.currentTimeMillis()
        customMediaStage = 0
        Log.i(TAG, "Armed Custom Media App Play: app='$appName', song='$pendingCustomMediaSong'")
        taskHandler.postDelayed({ pollCustomMediaPlay(1) }, 900)
    }

    private fun pollCustomMediaPlay(attempt: Int) {
        if (!isWaitingForCustomMediaPlay || attempt > 18) {
            isWaitingForCustomMediaPlay = false
            return
        }
        attemptCustomMediaPlayStep()
        if (isWaitingForCustomMediaPlay) {
            val delay = if (customMediaStage == 2) 850L else 600L
            taskHandler.postDelayed({ pollCustomMediaPlay(attempt + 1) }, delay)
        }
    }

    private fun attemptCustomMediaPlayStep() {
        val rootNode = getActiveRootNode() ?: return
        val pkg = rootNode.packageName?.toString() ?: ""
        if (pkg.contains("com.jarvis.assistant") || pkg.contains("launcher") || pkg.contains("systemui")) {
            return
        }

        when (customMediaStage) {
            0 -> {
                // Stage 0: Check if an EditText is already visible/focused, otherwise click Search icon/tab/bar
                val existingEdit = findFirstEditableNode(rootNode)
                if (existingEdit != null) {
                    customMediaStage = 1
                    attemptCustomMediaPlayStep()
                    return
                }
                val searchNode = findSearchTriggerNode(rootNode)
                if (searchNode != null && clickNodeAndTap(searchNode)) {
                    Log.i(TAG, "CustomMediaPlay Stage 0 -> 1: Clicked search button/tab in $pkg")
                    customMediaStage = 1
                }
            }
            1 -> {
                // Stage 1: Inject songQuery into the search EditText and submit
                val editNode = findFirstEditableNode(rootNode)
                if (editNode != null) {
                    val typed = smartTypeText(
                        textToType = pendingCustomMediaSong,
                        submit = true,
                        clearExisting = true,
                        isSearchInput = true
                    )
                    if (typed) {
                        Log.i(TAG, "CustomMediaPlay Stage 1 -> 2: Typed & submitted '$pendingCustomMediaSong' in $pkg")
                        customMediaStage = 2
                    }
                } else {
                    // Maybe the first tap opened a Search tab that still has a search bar at the top
                    val searchNode = findSearchTriggerNode(rootNode)
                    if (searchNode != null) {
                        clickNodeAndTap(searchNode)
                    }
                }
            }
            2 -> {
                // Stage 2: Click the first playable song/track result in the list
                if (findAndClickFirstSongResult(rootNode, pendingCustomMediaSong)) {
                    Log.i(TAG, "CustomMediaPlay Stage 2 COMPLETE: Clicked song result for '$pendingCustomMediaSong' in $pkg")
                    isWaitingForCustomMediaPlay = false
                }
            }
        }
    }

    private fun findSearchTriggerNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val text = node.text?.toString()?.lowercase() ?: ""
        val vid = node.viewIdResourceName?.lowercase() ?: ""

        val isSearchLike = desc == "search" || desc.contains("search") ||
            text == "search" || text.startsWith("search ") ||
            vid.endsWith("search") || vid.contains("search_bar") ||
            vid.contains("search_button") || vid.contains("action_search") ||
            vid.contains("menu_search") || vid.contains("tab_search")

        if (isSearchLike && (node.isClickable || node.parent?.isClickable == true)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val res = findSearchTriggerNode(child)
            if (res != null) return res
        }
        return null
    }

    private fun findAndClickFirstSongResult(root: AccessibilityNodeInfo, songQuery: String): Boolean {
        val dm = resources.displayMetrics
        val minTopY = (dm.heightPixels * 0.17f).toInt()
        val maxBottomY = (dm.heightPixels * 0.84f).toInt()
        val queryTokens = songQuery.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 }

        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()

        fun traverse(node: AccessibilityNodeInfo) {
            if (!node.isVisibleToUser) return
            val cls = node.className?.toString() ?: ""
            if (node.isEditable || cls.contains("EditText")) return

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val text = node.text?.toString()?.trim() ?: ""
            val desc = node.contentDescription?.toString()?.trim() ?: ""
            val combined = "$text $desc".lowercase()
            val vid = node.viewIdResourceName?.lowercase() ?: ""

            val isFilterChipOrTab = combined in setOf("all", "songs", "videos", "artists", "albums", "playlists", "podcasts", "top results", "search") ||
                cls.contains("Tab") || vid.contains("chip") || vid.contains("tab")

            if (!isFilterChipOrTab && rect.top in minTopY..maxBottomY && rect.height() >= 36 && rect.width() >= 100) {
                val clickableTarget = when {
                    node.isClickable -> node
                    node.parent?.isClickable == true -> node.parent
                    else -> null
                }
                if (clickableTarget != null && combined.isNotBlank()) {
                    var score = 10
                    for (token in queryTokens) {
                        if (combined.contains(token)) score += 25
                    }
                    if (vid.contains("title") || vid.contains("song") || vid.contains("track") || vid.contains("item")) {
                        score += 15
                    }
                    // Prefer higher items on screen (first search result)
                    score += ((maxBottomY - rect.top) / 100).coerceAtLeast(0)
                    candidates.add(clickableTarget to score)
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                traverse(child)
            }
        }

        traverse(root)
        val best = candidates.maxByOrNull { it.second }?.first ?: return false
        return clickNodeAndTap(best)
    }

    // -------------------------------------------------------------
    // YouTube Subscribe
    // -------------------------------------------------------------

    fun armYouTubeSubscribe() {
        cancelOtherAutomationTasks("youtube_subscribe")
        isWaitingForYouTubeSubscribe = true
        youTubeSubscribeArmTime = System.currentTimeMillis()
        Log.i(TAG, "Armed for YouTube subscribe")
        taskHandler.postDelayed({ pollYouTubeSubscribe(1) }, 500)
    }

    private fun pollYouTubeSubscribe(attempt: Int) {
        if (!isWaitingForYouTubeSubscribe || attempt > 12) {
            isWaitingForYouTubeSubscribe = false
            return
        }
        if (!attemptYouTubeSubscribe()) {
            taskHandler.postDelayed({ pollYouTubeSubscribe(attempt + 1) }, 500)
        }
    }

    private fun attemptYouTubeSubscribe(): Boolean {
        val rootNode = rootInActiveWindow ?: return false

        val subIds = listOf(
            "com.google.android.youtube:id/subscribe_button",
            "app.revanced.android.youtube:id/subscribe_button"
        )
        for (id in subIds) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                val text = node.text?.toString()?.lowercase() ?: ""
                val desc = node.contentDescription?.toString()?.lowercase() ?: ""
                if (text.contains("subscribed") || desc.contains("subscribed")) {
                    Log.i(TAG, "Already subscribed to this channel; nothing to do.")
                    isWaitingForYouTubeSubscribe = false
                    return true
                }
                if (clickNodeAndTap(node)) {
                    Log.i(TAG, "Clicked YouTube subscribe button by ID: $id")
                    isWaitingForYouTubeSubscribe = false
                    return true
                }
            }
        }

        // Fallback: find any clickable node whose text/description says "Subscribe"
        // (but never one that already reads "Subscribed", to avoid accidentally unsubscribing).
        val fallback = findSubscribeNodeInTree(rootNode)
        if (fallback != null && clickNodeAndTap(fallback)) {
            Log.i(TAG, "Clicked YouTube subscribe button via tree fallback")
            isWaitingForYouTubeSubscribe = false
            return true
        }

        return false
    }

    private fun findSubscribeNodeInTree(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val text = node.text?.toString()?.lowercase() ?: ""
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val looksSubscribed = text.contains("subscribed") || desc.contains("subscribed")
        val looksLikeSubscribeButton = (text == "subscribe" || desc == "subscribe") && !looksSubscribed
        if (looksLikeSubscribeButton && (node.isClickable || node.parent?.isClickable == true)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findSubscribeNodeInTree(child)
            if (result != null) return result
        }
        return null
    }

    // -------------------------------------------------------------
    // YouTube Fullscreen Toggle
    // -------------------------------------------------------------

    fun armYouTubeFullscreen() {
        cancelOtherAutomationTasks("youtube_fullscreen")
        isWaitingForYouTubeFullscreen = true
        youTubeFullscreenArmTime = System.currentTimeMillis()
        Log.i(TAG, "Armed for YouTube fullscreen toggle")
        taskHandler.postDelayed({ pollYouTubeFullscreen(1) }, 400)
    }

    private fun pollYouTubeFullscreen(attempt: Int) {
        if (!isWaitingForYouTubeFullscreen || attempt > 8) {
            isWaitingForYouTubeFullscreen = false
            return
        }
        if (!attemptYouTubeFullscreen(attempt)) {
            taskHandler.postDelayed({ pollYouTubeFullscreen(attempt + 1) }, 450)
        }
    }

    private fun attemptYouTubeFullscreen(attempt: Int): Boolean {
        val rootNode = rootInActiveWindow ?: return false

        val fsIds = listOf(
            "com.google.android.youtube:id/fullscreen_button",
            "app.revanced.android.youtube:id/fullscreen_button"
        )
        for (id in fsIds) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                if (clickNodeAndTap(node)) {
                    Log.i(TAG, "Clicked YouTube fullscreen button by ID: $id")
                    isWaitingForYouTubeFullscreen = false
                    return true
                }
            }
        }

        val descMatch = findByContentDescriptionContains(
            rootNode,
            listOf("enter full screen", "full screen", "fullscreen")
        )
        if (descMatch != null && clickNodeAndTap(descMatch)) {
            Log.i(TAG, "Clicked YouTube fullscreen via content description fallback")
            isWaitingForYouTubeFullscreen = false
            return true
        }

        // The fullscreen control is usually hidden until the player controls are revealed.
        // Tap the center of the screen on the first couple attempts to reveal them, then retry.
        if (attempt <= 3) {
            val rect = Rect()
            rootNode.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                clickAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            }
        }

        return false
    }

    private fun findByContentDescriptionContains(node: AccessibilityNodeInfo, phrases: List<String>): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        if (desc.isNotBlank() && phrases.any { desc.contains(it) }) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findByContentDescriptionContains(child, phrases)
            if (result != null) return result
        }
        return null
    }

    // -------------------------------------------------------------
    // WhatsApp Delete Message (Delete for Everyone / Delete for Me)
    // -------------------------------------------------------------

    fun armWhatsAppDelete(forEveryone: Boolean) {
        cancelOtherAutomationTasks("whatsapp_delete")
        isWaitingForWhatsAppDelete = true
        deleteForEveryone = forEveryone
        whatsAppDeleteArmTime = System.currentTimeMillis()
        deleteStage = 0
        Log.i(TAG, "Armed for WhatsApp delete message (forEveryone=$forEveryone)")
        taskHandler.postDelayed({ pollWhatsAppDelete(1) }, 900)
    }

    private fun pollWhatsAppDelete(attempt: Int) {
        if (!isWaitingForWhatsAppDelete || attempt > 20) {
            isWaitingForWhatsAppDelete = false
            return
        }
        val done = attemptWhatsAppDeleteAction()
        if (!done) {
            taskHandler.postDelayed({ pollWhatsAppDelete(attempt + 1) }, 550)
        }
    }

    private fun attemptWhatsAppDeleteAction(): Boolean {
        val rootNode = rootInActiveWindow ?: windows.firstOrNull {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        }?.root ?: return false

        return when (deleteStage) {
            0 -> {
                // Stage 0: long-press the most recent message bubble to open the selection menu.
                val messageIds = listOf(
                    "com.whatsapp:id/message_text",
                    "com.whatsapp.w4b:id/message_text",
                    "com.whatsapp:id/conversation_text_row",
                    "com.whatsapp.w4b:id/conversation_text_row"
                )
                var target: AccessibilityNodeInfo? = null
                for (id in messageIds) {
                    val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
                    if (nodes.isNotEmpty()) target = nodes.last()
                }
                if (target == null) {
                    target = findLastMessageBubble(rootNode)
                }
                if (target != null) {
                    var longPressed = target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                    if (!longPressed) {
                        val rect = Rect()
                        target.getBoundsInScreen(rect)
                        if (rect.width() > 0 && rect.height() > 0) {
                            longPressAt(rect.centerX().toFloat(), rect.centerY().toFloat())
                            longPressed = true
                        }
                    }
                    if (longPressed) {
                        Log.i(TAG, "Long-pressed last WhatsApp message bubble")
                        deleteStage = 1
                    }
                }
                false
            }
            1 -> {
                // Stage 1: tap the delete (trash) icon in the selection action bar.
                val deleteIds = listOf(
                    "com.whatsapp:id/menuitem_delete",
                    "com.whatsapp.w4b:id/menuitem_delete"
                )
                var clicked = false
                for (id in deleteIds) {
                    val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
                    for (node in nodes) {
                        if (clickNodeAndTap(node)) {
                            Log.i(TAG, "Clicked WhatsApp delete icon")
                            clicked = true
                            break
                        }
                    }
                    if (clicked) break
                }
                if (!clicked) {
                    val descNode = findByContentDescriptionContains(rootNode, listOf("delete"))
                    if (descNode != null && clickNodeAndTap(descNode)) {
                        Log.i(TAG, "Clicked WhatsApp delete icon via content description")
                        clicked = true
                    }
                }
                if (clicked) deleteStage = 2
                false
            }
            2 -> {
                // Stage 2: choose "Delete for everyone" or "Delete for me" in the dialog.
                val optionText = if (deleteForEveryone) "Delete for everyone" else "Delete for me"
                var clicked = clickFirstMatchingText(rootNode, optionText)
                if (!clicked && deleteForEveryone) {
                    // Some WhatsApp versions phrase it slightly differently.
                    clicked = clickFirstMatchingText(rootNode, "everyone")
                }
                if (!clicked && !deleteForEveryone) {
                    clicked = clickFirstMatchingText(rootNode, "delete for me")
                }
                if (clicked) {
                    Log.i(TAG, "Selected WhatsApp delete option: $optionText")
                    deleteStage = 3
                }
                false
            }
            3 -> {
                // Stage 3: some versions show one more confirmation ("Delete") button.
                val confirmed = clickFirstMatchingText(rootNode, "delete") ||
                    rootNode.findAccessibilityNodeInfosByViewId("android:id/button1").any { clickNodeAndTap(it) }
                if (confirmed) {
                    Log.i(TAG, "Confirmed WhatsApp message deletion")
                }
                isWaitingForWhatsAppDelete = false
                true
            }
            else -> {
                isWaitingForWhatsAppDelete = false
                true
            }
        }
    }

    private fun findLastMessageBubble(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var result: AccessibilityNodeInfo? = null
        val viewId = node.viewIdResourceName ?: ""
        if (viewId.contains("message_text") || viewId.contains("conversation_text_row")) {
            result = node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val childResult = findLastMessageBubble(child)
            if (childResult != null) result = childResult
        }
        return result
    }

    private fun clickFirstMatchingText(root: AccessibilityNodeInfo, text: String): Boolean {
        val nodes = root.findAccessibilityNodeInfosByText(text)
        for (node in nodes) {
            if (node.isClickable || node.parent?.isClickable == true) {
                if (clickNodeAndTap(node)) return true
            }
        }
        return false
    }

    private fun longPressAt(x: Float, y: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val path = Path().apply { moveTo(x, y) }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, 700))
                    .build()
                dispatchGesture(gesture, null, null)
            } catch (e: Exception) {
                Log.d(TAG, "Long-press gesture failed: ${e.message}")
            }
        }
    }

    // -------------------------------------------------------------
    // Click & Touch Helpers
    // -------------------------------------------------------------

    private fun clickNodeAndTap(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }

        var parent = node.parent
        var depth = 0
        while (parent != null && depth < 4) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            parent = parent.parent
            depth++
        }

        // Only dispatch hardware coordinate gesture if semantic ACTION_CLICK was not handled
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) {
            return clickAt(rect.centerX().toFloat(), rect.centerY().toFloat())
        }

        return false
    }

    private fun clickAt(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            return try {
                val path = Path().apply { moveTo(x, y) }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
                    .build()
                dispatchGesture(gesture, null, null)
            } catch (e: Exception) {
                Log.d(TAG, "Gesture click failed: ${e.message}")
                false
            }
        }
        return false
    }

    // ---------------------------------------------------------------
    // Reference YouTube & Accessibility Actions
    // ---------------------------------------------------------------

    /** Taps the "Skip Ad" / "Skip Ads" button if currently visible. Returns true if found and tapped. */
    fun skipAd(): Boolean = clickNodeMatching("skip ad")

    /** Taps the Like button on the currently open video. */
    fun likeVideo(): Boolean = clickNodeMatching("like", exclude = "dislike")

    /** Taps the Subscribe button on the current channel/video. */
    fun subscribeChannel(): Boolean = clickNodeMatching("subscribe")

    /**
     * Opens the channel page by tapping the channel avatar/name row under the
     * video (NOT the "Subscribe" button).
     */
    fun openChannel(): Boolean {
        val root = rootInActiveWindow ?: return false
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectByResourceId(root, "channel", candidates)
        val target = candidates
            .filter { it.isClickable }
            .minByOrNull { nodeLabel(it).length }
        if (target != null) return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        return clickNodeMatching("channel", exclude = "subscribe")
    }

    /**
     * Taps the fullscreen toggle button (works for both entering and exiting fullscreen).
     */
    fun toggleFullscreen(): Boolean {
        if (clickNodeMatching("full screen", "fullscreen")) return true

        val root = rootInActiveWindow ?: return false
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectByResourceId(root, "fullscreen", candidates)
        val target = candidates.firstOrNull { it.isClickable } ?: return false
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /** Auto-clicks first video result when YouTube search opens. */
    fun clickFirstVideoResult(): Boolean {
        val root = rootInActiveWindow ?: return false
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectClickableVideoNodes(root, candidates)
        if (candidates.isNotEmpty()) {
            return candidates.first().performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        return tapAtPercentage(50f, 30f)
    }

    private fun collectClickableVideoNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (node.isClickable && (node.className?.contains("ViewGroup") == true || node.className?.contains("RelativeLayout") == true || node.className?.contains("FrameLayout") == true)) {
            val label = nodeLabel(node)
            if (label.length > 20) out.add(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectClickableVideoNodes(child, out)
        }
    }

    private fun clickNodeMatching(vararg keywords: String, exclude: String? = null): Boolean {
        return try {
            val root = rootInActiveWindow ?: return false
            val lowerKeywords = keywords.map { it.lowercase() }
            val lowerExclude = exclude?.lowercase()

            val candidates = mutableListOf<AccessibilityNodeInfo>()
            collectMatches(root, lowerKeywords, lowerExclude, candidates)
            if (candidates.isEmpty()) return false

            val target = candidates.minByOrNull { nodeLabel(it).length } ?: return false
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: Exception) {
            Log.w(TAG, "clickNodeMatching exception", e)
            false
        }
    }

    private fun nodeLabel(node: AccessibilityNodeInfo): String =
        node.text?.toString() ?: node.contentDescription?.toString() ?: ""

    private fun collectMatches(
        node: AccessibilityNodeInfo,
        keywords: List<String>,
        exclude: String?,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        try {
            val label = nodeLabel(node).lowercase()
            if (label.isNotBlank()) {
                val matches = keywords.any { label.contains(it) } && (exclude == null || !label.contains(exclude))
                if (matches && (node.isClickable || node.isCheckable)) {
                    out.add(node)
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collectMatches(child, keywords, exclude, out)
            }
        } catch (e: Exception) {
            Log.w(TAG, "collectMatches exception", e)
        }
    }

    private fun collectByResourceId(
        node: AccessibilityNodeInfo,
        needle: String,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        try {
            val id = node.viewIdResourceName?.lowercase() ?: ""
            if (id.contains(needle)) out.add(node)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collectByResourceId(child, needle, out)
            }
        } catch (e: Exception) {
            Log.w(TAG, "collectByResourceId exception", e)
        }
    }

    // ---------------------------------------------------------------
    // SMS / RCS App Auto-Send (Guaranteed Send Tap + Input Clear Verification)
    // ---------------------------------------------------------------

    private fun isSmsPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("messaging") ||
               lower.contains("mms") ||
               lower.contains("sms") ||
               lower.contains("messages") ||
               lower == "com.google.android.apps.messaging" ||
               lower == "com.samsung.android.messaging" ||
               lower == "com.android.mms" ||
               lower.contains("compose")
    }

    fun armSmsSend(targetText: String? = null) {
        // Avoid resetting tap count if already armed for the exact same SMS message within the last 1.5s
        val now = System.currentTimeMillis()
        if (isWaitingForSmsSend && !targetText.isNullOrBlank() && targetText == pendingSmsMessage && (now - smsArmTime) < 1500L) {
            return
        }
        cancelOtherAutomationTasks("sms_send")
        isWaitingForSmsSend = true
        if (!targetText.isNullOrBlank()) {
            pendingSmsMessage = targetText
        }
        smsArmTime = now
        smsSendTaps = 0
        lastSmsTapTimeMs = 0L
        Log.i(TAG, "Armed for SMS/RCS app auto-send (has text=${!pendingSmsMessage.isNullOrBlank()})")
        taskHandler.postDelayed({ pollSmsSend(1) }, 550)
    }

    fun scheduleSmsAutoSend(targetText: String? = null) {
        armSmsSend(targetText)
    }

    private fun getSmsComposeText(root: AccessibilityNodeInfo): String? {
        val raw = findFirstEditTextContent(root)?.trim() ?: return null
        val lower = raw.lowercase()
        val placeholders = setOf(
            "text message", "rcs message", "chat message", "send message",
            "type message", "enter message", "message", "sms", "mms",
            "text message (sms)", "rcs chat"
        )
        if (placeholders.contains(lower) || lower.startsWith("rcs message") || lower.startsWith("text message")) {
            return ""
        }
        return raw
    }

    private fun pollSmsSend(attempt: Int) {
        if (!isWaitingForSmsSend || attempt > 14) {
            isWaitingForSmsSend = false
            pendingSmsMessage = null
            return
        }

        attemptSmsSendAction(attempt)
        if (!isWaitingForSmsSend) return

        // Verify if the compose field is now empty after at least 1 tap
        if (smsSendTaps >= 1) {
            val roots = getAllActiveWindowRoots()
            for (root in roots) {
                val pkg = root.packageName?.toString()?.lowercase() ?: ""
                if (pkg.isNotEmpty() && !isSmsPackage(pkg)) continue
                val currentCompose = getSmsComposeText(root)
                if (currentCompose != null && currentCompose.isBlank()) {
                    Log.i(TAG, "Verified SMS/RCS compose box cleared after $smsSendTaps tap(s)! Disarming SMS auto-send.")
                    isWaitingForSmsSend = false
                    pendingSmsMessage = null
                    return
                }
            }
        }

        val delay = if (attempt < 4) 550L else 650L
        taskHandler.postDelayed({ pollSmsSend(attempt + 1) }, delay)
    }

    private fun attemptSmsSendAction(attempt: Int): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastSmsTapTimeMs < 650L) {
            return false
        }

        val roots = getAllActiveWindowRoots()
        if (roots.isEmpty()) return false

        for (rootNode in roots) {
            val pkg = rootNode.packageName?.toString()?.lowercase() ?: ""
            if (pkg.isNotEmpty() && !isSmsPackage(pkg)) continue

            val existingText = getSmsComposeText(rootNode)

            // If we already tapped send at least once and the compose field is now empty, we succeeded!
            if (smsSendTaps >= 1 && existingText != null && existingText.isBlank()) {
                Log.i(TAG, "SMS/RCS message sent (compose field is empty). Disarming.")
                isWaitingForSmsSend = false
                pendingSmsMessage = null
                return true
            }

            // 1. Ensure message text is present in the SMS compose field; inject if empty (only before first send tap)
            if (existingText.isNullOrBlank() && smsSendTaps == 0 && !pendingSmsMessage.isNullOrBlank()) {
                findAndInjectEditText(rootNode, pendingSmsMessage!!)
            }

            // Re-check that text is actually in the compose field so we never click the Voice Recorder icon
            val textAfterInject = getSmsComposeText(rootNode)
            if (textAfterInject.isNullOrBlank() && smsSendTaps == 0) {
                Log.d(TAG, "SMS compose field still empty on attempt $attempt; waiting for text before tapping Send.")
                continue
            }

            // NOTE: Never call ACTION_IME_ENTER on multi-line SMS EditTexts — in Google Messages it inserts
            // a newline or causes the input/chat list to jitter up and down without sending!

            // 2. Try known SMS/RCS Send button resource IDs across Google Messages, Samsung, Xiaomi/MIUI, ColorOS/Realme, AOSP
            val smsSendIds = listOf(
                "com.google.android.apps.messaging:id/send_message_button_icon",
                "com.google.android.apps.messaging:id/send_message_button_container",
                "com.google.android.apps.messaging:id/compose_message_send_button",
                "com.android.mms:id/send_button",
                "com.android.mms:id/send_button_sms",
                "com.android.mms:id/gn_send_msg_button",
                "com.samsung.android.messaging:id/send_button",
                "com.samsung.android.messaging:id/composer_send_button",
                "com.oplus.mms:id/send_button",
                "com.coloros.mms:id/send_button"
            )
            for (id in smsSendIds) {
                val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
                for (node in nodes) {
                    if (isVoiceOrMicNode(node)) continue
                    if (clickNodeAndTap(node)) {
                        Log.i(TAG, "Clicked SMS/RCS Send button by ID: $id (attempt $attempt, totalTaps=${smsSendTaps + 1})")
                        smsSendTaps++
                        lastSmsTapTimeMs = now
                        scheduleSmsClearCheck()
                        return true
                    }
                }
            }

            // 3. Search full tree for SMS/RCS Send button by contentDescription, resource ID suffix, or text
            //    (Traverses inside compose containers even when sibling voice/emoji buttons exist!)
            val sendNode = findSmsSendButtonInTree(rootNode)
            if (sendNode != null) {
                if (clickNodeAndTap(sendNode)) {
                    Log.i(TAG, "Clicked SMS/RCS Send button via tree search (attempt $attempt, totalTaps=${smsSendTaps + 1})")
                    smsSendTaps++
                    lastSmsTapTimeMs = now
                    scheduleSmsClearCheck()
                    return true
                }
            }

            // 4. Rightmost clickable action button in the compose row (for Jetpack Compose Google Messages UI
            //    where viewIdResourceName may be absent):
            val editRect = findFirstEditableBounds(rootNode)
            if (editRect != null) {
                val rightmostButton = findRightmostComposeSendButton(rootNode, editRect)
                if (rightmostButton != null && clickNodeAndTap(rightmostButton)) {
                    Log.i(TAG, "Clicked rightmost compose row Send button (attempt $attempt, totalTaps=${smsSendTaps + 1})")
                    smsSendTaps++
                    lastSmsTapTimeMs = now
                    scheduleSmsClearCheck()
                    return true
                }
            }
        }
        return false
    }

    private fun scheduleSmsClearCheck() {
        taskHandler.postDelayed({
            val roots = getAllActiveWindowRoots()
            for (root in roots) {
                val pkg = root.packageName?.toString()?.lowercase() ?: ""
                if (pkg.isNotEmpty() && !isSmsPackage(pkg)) continue
                val currentCompose = getSmsComposeText(root)
                if (currentCompose != null && currentCompose.isBlank()) {
                    Log.i(TAG, "Verified: SMS/RCS compose box is now clear. Disarming SMS auto-send.")
                    isWaitingForSmsSend = false
                    pendingSmsMessage = null
                    break
                }
            }
        }, 350)
    }

    private fun findFirstEditableBounds(node: AccessibilityNodeInfo): Rect? {
        if (node.isEditable || node.className?.toString()?.contains("EditText") == true) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) return r
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val res = findFirstEditableBounds(child)
            if (res != null) return res
        }
        return null
    }

    private fun findSmsSendButtonInTree(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
        val text = node.text?.toString()?.trim()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""

        val isSendDesc = desc == "send" ||
                         desc == "send sms" ||
                         desc == "send mms" ||
                         desc == "send message" ||
                         desc == "send text" ||
                         desc == "send rcs message" ||
                         desc == "send end-to-end encrypted message" ||
                         desc == "send e2ee message" ||
                         desc.startsWith("send ") ||
                         desc.startsWith("send by ") ||
                         desc.startsWith("send with ") ||
                         desc.contains("send sms") ||
                         desc.contains("send message") ||
                         desc.contains("encrypted message") ||
                         desc == "भेजें" ||
                         desc == "एसएमएस भेजें"

        val isSendText = text == "send" || text == "भेजें"

        val isSendId = viewId.endsWith("/send_message_button_icon") ||
                       viewId.endsWith("/send_message_button_container") ||
                       viewId.endsWith("/compose_message_send_button") ||
                       viewId.endsWith("/send_button") ||
                       viewId.endsWith("/send_button_sms") ||
                       viewId.endsWith("/send_btn") ||
                       viewId.endsWith("/btn_send") ||
                       viewId.endsWith("/send")

        if ((isSendDesc || isSendText || isSendId) && node.isVisibleToUser && !isVoiceOrMicNode(node)) {
            return node
        }

        // CRITICAL: Always traverse children even if a parent container also holds a voice/mic sibling!
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findSmsSendButtonInTree(child)
            if (found != null) return found
        }
        return null
    }

    private fun findRightmostComposeSendButton(
        root: AccessibilityNodeInfo,
        editRect: Rect
    ): AccessibilityNodeInfo? {
        val dm = resources.displayMetrics
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
        collectComposeRowClickableNodes(root, editRect, dm.widthPixels, candidates)
        return candidates.maxByOrNull { it.second.centerX() }?.first
    }

    private fun collectComposeRowClickableNodes(
        node: AccessibilityNodeInfo,
        editRect: Rect,
        screenWidth: Int,
        out: MutableList<Pair<AccessibilityNodeInfo, Rect>>
    ) {
        if (node.isVisibleToUser && node.isClickable && !node.isEditable) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val verticallyAlignedWithCompose = r.centerY() in (editRect.top - 60)..(editRect.bottom + 80)
            val inRightmostSendZone = r.centerX() >= (screenWidth * 0.82f).toInt() && r.left >= editRect.right - 20
            val reasonableButtonSize = r.width() in 36..260 && r.height() in 36..260

            if (verticallyAlignedWithCompose && inRightmostSendZone && reasonableButtonSize && !isVoiceOrMicNode(node)) {
                val desc = (node.contentDescription?.toString() ?: "").lowercase()
                val txt = (node.text?.toString() ?: "").lowercase()
                val combined = "$desc $txt"
                val isExcluded = combined.contains("emoji") ||
                                 combined.contains("gallery") ||
                                 combined.contains("image") ||
                                 combined.contains("photo") ||
                                 combined.contains("camera") ||
                                 combined.contains("attach") ||
                                 combined.contains("plus") ||
                                 combined.contains("more") ||
                                 combined.contains("sim")
                if (!isExcluded) {
                    out.add(node to r)
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectComposeRowClickableNodes(child, editRect, screenWidth, out)
        }
    }

    private fun tapNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 4) {
            if (current.isClickable) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            current = current.parent
            depth++
        }
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.width() > 0 && bounds.height() > 0) {
            return tapAtAbsoluteCoordinates(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        }
        return false
    }

    fun tapAtPercentage(xPercent: Float, yPercent: Float): Boolean {
        val dm = resources.displayMetrics
        val x = (xPercent / 100f) * dm.widthPixels
        val y = (yPercent / 100f) * dm.heightPixels
        return clickAt(x, y)
    }

    fun tapAtAbsoluteCoordinates(x: Float, y: Float): Boolean {
        return clickAt(x, y)
    }

    fun clickNodeWithText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        return clickFirstMatchingText(root, text)
    }

    fun typeText(textToType: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
            }
            return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
        return false
    }

    fun getActiveRootNode(): AccessibilityNodeInfo? {
        return rootInActiveWindow ?: windows.firstOrNull { 
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION 
        }?.root
    }

    fun performClickAtRect(rect: Rect): Boolean {
        if (rect.width() <= 0 || rect.height() <= 0) return false
        val cx = rect.exactCenterX()
        val cy = rect.exactCenterY()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return try {
            val path = Path().apply { moveTo(cx, cy) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
                .build()
            val dispatched = dispatchGesture(gesture, null, null)
            Log.i(TAG, "Tapping element at center ($cx, $cy) [bounds: $rect] dispatched=$dispatched")
            dispatched
        } catch (e: Exception) {
            Log.w(TAG, "Gesture click failed at ($cx, $cy): ${e.message}")
            false
        }
    }

    suspend fun performClickAtRectVerified(rect: Rect, timeoutMs: Long = 900L): Boolean {
        if (rect.width() <= 0 || rect.height() <= 0) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val cx = rect.exactCenterX()
        val cy = rect.exactCenterY()
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                try {
                    val path = Path().apply { moveTo(cx, cy) }
                    val gesture = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
                        .build()
                    val callback = object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            Log.w(TAG, "Gesture click cancelled at ($cx, $cy)")
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                    val dispatched = dispatchGesture(gesture, callback, handler)
                    if (!dispatched && cont.isActive) {
                        Log.w(TAG, "dispatchGesture returned false at ($cx, $cy)")
                        cont.resume(false)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "performClickAtRectVerified error: ${e.message}")
                    if (cont.isActive) cont.resume(false)
                }
            }
        } ?: false
    }

    suspend fun performLongPressAtRectVerified(rect: Rect, timeoutMs: Long = 1400L): Boolean {
        if (rect.width() <= 0 || rect.height() <= 0) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val cx = rect.exactCenterX()
        val cy = rect.exactCenterY()
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                try {
                    val path = Path().apply { moveTo(cx, cy) }
                    val gesture = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(path, 0, 650))
                        .build()
                    val callback = object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                    val dispatched = dispatchGesture(gesture, callback, handler)
                    if (!dispatched && cont.isActive) cont.resume(false)
                } catch (e: Exception) {
                    Log.w(TAG, "performLongPressAtRectVerified error: ${e.message}")
                    if (cont.isActive) cont.resume(false)
                }
            }
        } ?: false
    }

    suspend fun performNormalizedGesture(
        action: String,
        normX: Int,
        normY: Int,
        normEndX: Int? = null,
        normEndY: Int? = null,
        durationMs: Long? = null
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(1f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(1f)

        val sx = ((normX.coerceIn(0, 1000) / 1000f) * w).coerceIn(1f, w - 1f)
        val sy = ((normY.coerceIn(0, 1000) / 1000f) * h).coerceIn(1f, h - 1f)
        val ex = (((normEndX ?: normX).coerceIn(0, 1000) / 1000f) * w).coerceIn(1f, w - 1f)
        val ey = (((normEndY ?: normY).coerceIn(0, 1000) / 1000f) * h).coerceIn(1f, h - 1f)

        val normalizedAction = action.trim().lowercase()
        val strokeDuration = when (normalizedAction) {
            "long_press" -> (durationMs ?: 650L).coerceIn(450L, 1800L)
            "swipe" -> (durationMs ?: 380L).coerceIn(120L, 1500L)
            else -> (durationMs ?: 60L).coerceIn(30L, 300L)
        }

        suspend fun dispatchSingle(path: Path, dur: Long): Boolean {
            return withTimeoutOrNull(dur + 800L) {
                suspendCancellableCoroutine { cont ->
                    try {
                        val gesture = GestureDescription.Builder()
                            .addStroke(GestureDescription.StrokeDescription(path, 0, dur))
                            .build()
                        val cb = object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(true)
                            }
                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(false)
                            }
                        }
                        val ok = dispatchGesture(gesture, cb, handler)
                        if (!ok && cont.isActive) cont.resume(false)
                    } catch (e: Exception) {
                        Log.w(TAG, "performNormalizedGesture error: ${e.message}")
                        if (cont.isActive) cont.resume(false)
                    }
                }
            } ?: false
        }

        return when (normalizedAction) {
            "swipe" -> {
                val path = Path().apply {
                    moveTo(sx, sy)
                    lineTo(ex, ey)
                }
                dispatchSingle(path, strokeDuration)
            }
            "double_tap" -> {
                val p1 = Path().apply { moveTo(sx, sy) }
                val first = dispatchSingle(p1, 50L)
                kotlinx.coroutines.delay(90L)
                val p2 = Path().apply { moveTo(sx, sy) }
                first && dispatchSingle(p2, 50L)
            }
            else -> {
                val path = Path().apply { moveTo(sx, sy) }
                dispatchSingle(path, strokeDuration)
            }
        }
    }

    fun performSmartScroll(direction: String, distance: String = "small"): Boolean {
        val dm = resources.displayMetrics
        val width = dm.widthPixels.toFloat()
        val height = dm.heightPixels.toFloat()

        // Calculate delta based on distance:
        // "small" = gentle line-by-line scroll (~18% of screen height, moving 1-2 rows at a time with 0 fling)
        // "medium" = ~30% of screen height
        // "large" = ~45% of screen height
        val deltaY = when (distance.lowercase()) {
            "small" -> height * 0.18f
            "large" -> height * 0.45f
            else -> height * 0.28f
        }
        val durationMs = when (distance.lowercase()) {
            "small" -> 600L  // Slow, controlled drag with ZERO fling momentum
            "large" -> 400L
            else -> 550L
        }

        val (startX, startY, endX, endY) = when (direction.lowercase()) {
            "down" -> listOf(width * 0.5f, height * 0.58f, width * 0.5f, height * 0.58f - deltaY)
            "up" -> listOf(width * 0.5f, height * 0.42f, width * 0.5f, height * 0.42f + deltaY)
            "left" -> listOf(width * 0.75f, height * 0.5f, width * 0.25f, height * 0.5f)
            "right" -> listOf(width * 0.25f, height * 0.5f, width * 0.75f, height * 0.5f)
            else -> listOf(width * 0.5f, height * 0.58f, width * 0.5f, height * 0.58f - deltaY)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val path = Path().apply {
                    moveTo(startX, startY)
                    lineTo(endX, endY)
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                    .build()
                val dispatched = dispatchGesture(gesture, null, null)
                Log.i(TAG, "Dispatched scroll $direction gesture (distance=$distance, deltaY=$deltaY, duration=${durationMs}ms): $dispatched")
                return dispatched
            } catch (e: Exception) {
                Log.e(TAG, "Scroll gesture failed: ${e.message}")
            }
        }
        return false
    }

    suspend fun performSmartScrollVerified(
        direction: String,
        distance: String = "small",
        timeoutMs: Long = 1400L
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val dm = resources.displayMetrics
        val width = dm.widthPixels.toFloat()
        val height = dm.heightPixels.toFloat()

        val deltaY = when (distance.lowercase()) {
            "small" -> height * 0.18f
            "large" -> height * 0.45f
            else -> height * 0.28f
        }
        val durationMs = when (distance.lowercase()) {
            "small" -> 580L
            "large" -> 380L
            else -> 500L
        }

        val (startX, startY, endX, endY) = when (direction.lowercase()) {
            "down" -> listOf(width * 0.5f, height * 0.58f, width * 0.5f, height * 0.58f - deltaY)
            "up" -> listOf(width * 0.5f, height * 0.42f, width * 0.5f, height * 0.42f + deltaY)
            "left" -> listOf(width * 0.75f, height * 0.5f, width * 0.25f, height * 0.5f)
            "right" -> listOf(width * 0.25f, height * 0.5f, width * 0.75f, height * 0.5f)
            else -> listOf(width * 0.5f, height * 0.58f, width * 0.5f, height * 0.58f - deltaY)
        }

        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                try {
                    val path = Path().apply {
                        moveTo(startX, startY)
                        lineTo(endX, endY)
                    }
                    val gesture = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                        .build()
                    val cb = object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }
                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                    val ok = dispatchGesture(gesture, cb, handler)
                    if (!ok && cont.isActive) cont.resume(false)
                } catch (e: Exception) {
                    Log.w(TAG, "performSmartScrollVerified error: ${e.message}")
                    if (cont.isActive) cont.resume(false)
                }
            }
        } ?: false
    }

    fun smartTypeText(
        textToType: String,
        targetRect: Rect? = null,
        submit: Boolean = false,
        clearExisting: Boolean = false,
        isSearchInput: Boolean = false
    ): Boolean {
        var root = getActiveRootNode() ?: return false
        var focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

        // Only tap targetRect if there is no currently focused editable input (or if targetRect points to a different element)
        if (targetRect != null && targetRect.width() > 0) {
            val alreadyFocusedAtTarget = if (focused != null && (focused.isEditable || focused.className?.toString()?.contains("EditText") == true)) {
                val focusedRect = Rect()
                focused.getBoundsInScreen(focusedRect)
                Rect.intersects(focusedRect, targetRect)
            } else {
                false
            }
            if (!alreadyFocusedAtTarget) {
                performClickAtRect(targetRect)
                Thread.sleep(250) // allow focus to transfer
                root = getActiveRootNode() ?: return false
                focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            }
        }

        val targetNode = if (focused != null && (focused.isEditable || focused.className?.toString()?.contains("EditText") == true)) {
            focused
        } else {
            findFirstEditableNode(root)
        }

        if (targetNode != null && (targetNode.isEditable || targetNode.className?.toString()?.contains("EditText") == true)) {
            val viewId = targetNode.viewIdResourceName?.lowercase() ?: ""
            val desc = targetNode.contentDescription?.toString()?.lowercase() ?: ""
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                targetNode.hintText?.toString()?.trim() ?: ""
            } else {
                ""
            }
            val isShowingHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                targetNode.isShowingHintText
            } else {
                false
            }

            val looksLikeSearchField = isSearchInput ||
                viewId.contains("search") ||
                desc.contains("search") ||
                hint.lowercase().contains("search")

            val rawExisting = targetNode.text?.toString()?.trim() ?: ""
            val knownPlaceholders = setOf(
                "message", "type a message", "write a message", "type a message...",
                "write a message...", "message...", "search", "search...", "ask anything",
                "add a caption...", "add a comment...", "reply", "send a message"
            )
            val hasRealExistingText = !isShowingHint &&
                rawExisting.isNotBlank() &&
                !rawExisting.equals(hint, ignoreCase = true) &&
                !knownPlaceholders.contains(rawExisting.lowercase())

            val finalText = if (!clearExisting && !looksLikeSearchField && hasRealExistingText) {
                if (textToType.trim().startsWith(rawExisting, ignoreCase = true)) {
                    textToType.trim()
                } else {
                    "$rawExisting ${textToType.trim()}"
                }
            } else {
                textToType
            }

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText)
            }
            val success = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

            // Move cursor to the end of the text so the user can continue typing naturally
            if (success) {
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, finalText.length)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, finalText.length)
                }
                targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            }
            Log.i(TAG, "Injected text '$finalText' (preservedExisting=${!clearExisting && !looksLikeSearchField && hasRealExistingText}, submit=$submit): success=$success")

            if (submit && success) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    } catch (e: Exception) {
                        Log.d(TAG, "IME_ENTER action error: ${e.message}")
                    }
                }

                taskHandler.postDelayed({
                    val rootNow = getActiveRootNode() ?: return@postDelayed
                    val submitNode = if (looksLikeSearchField) {
                        findSearchOrSubmitButton(rootNow)
                    } else {
                        findSendOrSubmitButton(rootNow)
                    }
                    if (submitNode != null) {
                        clickNodeAndTap(submitNode)
                    } else if (looksLikeSearchField) {
                        val dm = resources.displayMetrics
                        val enterX = dm.widthPixels * 0.90f
                        val enterY = dm.heightPixels * 0.94f
                        clickAt(enterX, enterY)
                    }
                }, 300)
            }
            return success
        }
        return false
    }

    suspend fun smartTypeTextVerified(
        textToType: String,
        targetRect: Rect? = null,
        submit: Boolean = false,
        clearExisting: Boolean = false,
        isSearchInput: Boolean = false
    ): Boolean {
        var root = getActiveRootNode() ?: return false
        var focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

        if (targetRect != null && targetRect.width() > 0) {
            val alreadyFocusedAtTarget = if (focused != null && (focused.isEditable || focused.className?.toString()?.contains("EditText") == true)) {
                val focusedRect = Rect()
                focused.getBoundsInScreen(focusedRect)
                Rect.intersects(focusedRect, targetRect)
            } else {
                false
            }
            if (!alreadyFocusedAtTarget) {
                val tapped = performClickAtRectVerified(targetRect)
                if (!tapped) {
                    Log.w(TAG, "Failed to focus target input rect: $targetRect")
                    return false
                }
                delay(250)
                root = getActiveRootNode() ?: return false
                focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            }
        }

        val targetNode = if (focused != null && (focused.isEditable || focused.className?.toString()?.contains("EditText") == true)) {
            focused
        } else {
            findFirstEditableNode(root)
        } ?: return false

        if (!(targetNode.isEditable || targetNode.className?.toString()?.contains("EditText") == true)) {
            return false
        }

        val viewId = targetNode.viewIdResourceName?.lowercase() ?: ""
        val desc = targetNode.contentDescription?.toString()?.lowercase() ?: ""
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            targetNode.hintText?.toString()?.trim() ?: ""
        } else ""
        val isShowingHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            targetNode.isShowingHintText
        } else false

        val looksLikeSearchField = isSearchInput ||
            viewId.contains("search") ||
            desc.contains("search") ||
            hint.lowercase().contains("search")

        val rawExisting = targetNode.text?.toString()?.trim() ?: ""
        val knownPlaceholders = setOf(
            "message", "type a message", "write a message", "type a message...",
            "write a message...", "message...", "search", "search...", "ask anything",
            "add a caption...", "add a comment...", "reply", "send a message"
        )
        val hasRealExistingText = !isShowingHint &&
            rawExisting.isNotBlank() &&
            !rawExisting.equals(hint, ignoreCase = true) &&
            !knownPlaceholders.contains(rawExisting.lowercase())

        val finalText = if (!clearExisting && !looksLikeSearchField && hasRealExistingText) {
            if (textToType.trim().startsWith(rawExisting, ignoreCase = true)) {
                textToType.trim()
            } else {
                "$rawExisting ${textToType.trim()}"
            }
        } else {
            textToType
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText)
        }
        val setOk = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!setOk) {
            Log.w(TAG, "ACTION_SET_TEXT failed for '$finalText'")
            return false
        }

        val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, finalText.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, finalText.length)
        }
        targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)

        // Verify refreshed text actually took effect if non-blank text was typed
        delay(120)
        if (finalText.isNotBlank()) {
            targetNode.refresh()
            val refreshedText = targetNode.text?.toString()?.trim() ?: ""
            val expectedSnippet = textToType.trim()
            val textMatched = refreshedText.isNotBlank() && (
                expectedSnippet.isBlank() ||
                    refreshedText.contains(expectedSnippet, ignoreCase = true) ||
                    refreshedText.equals(finalText.trim(), ignoreCase = true)
            )
            if (!textMatched) {
                Log.w(TAG, "Post-type verification failed: expected '$expectedSnippet' in input, got '$refreshedText'")
                return false
            }
        }

        if (!submit) return true

        var imeEntered = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                imeEntered = targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } catch (e: Exception) {
                Log.d(TAG, "IME_ENTER action error: ${e.message}")
            }
        }

        delay(260)
        val rootNow = getActiveRootNode()
        if (rootNow != null) {
            val submitNode = if (looksLikeSearchField) {
                findSearchOrSubmitButton(rootNow)
            } else {
                findSendOrSubmitButton(rootNow)
            }
            if (submitNode != null) {
                val bounds = Rect()
                submitNode.getBoundsInScreen(bounds)
                val submitClicked = (submitNode.isClickable && submitNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) ||
                    performClickAtRectVerified(bounds) ||
                    clickNodeAndTap(submitNode)
                return submitClicked || imeEntered
            }
        }

        if (looksLikeSearchField && !imeEntered) {
            val dm = resources.displayMetrics
            val enterRect = Rect(
                (dm.widthPixels * 0.88f).toInt(),
                (dm.heightPixels * 0.92f).toInt(),
                (dm.widthPixels * 0.92f).toInt(),
                (dm.heightPixels * 0.96f).toInt()
            )
            return performClickAtRectVerified(enterRect)
        }

        return imeEntered
    }

    private fun findFirstEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable || node.className?.toString()?.contains("EditText") == true) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val res = findFirstEditableNode(child)
            if (res != null) return res
        }
        return null
    }

    private fun findSearchOrSubmitButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val text = node.text?.toString()?.lowercase() ?: ""
        val vid = node.viewIdResourceName?.lowercase() ?: ""

        if (desc.contains("search") || desc.contains("submit") || desc.contains("go") ||
            text == "search" || text == "go" || vid.contains("search_button") || vid.contains("search_go_btn")) {
            if (node.isClickable || node.parent?.isClickable == true) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findSearchOrSubmitButton(child)
            if (found != null) return found
        }
        return null
    }

    private fun findSendOrSubmitButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (isVoiceOrMicNode(node)) return null
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val text = node.text?.toString()?.lowercase() ?: ""
        val vid = node.viewIdResourceName?.lowercase() ?: ""

        if (desc == "send" || desc == "send message" || text == "send" ||
            vid.endsWith("/send") || vid.endsWith("/send_btn") || vid.endsWith("/send_button")) {
            if (node.isClickable || node.parent?.isClickable == true) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findSendOrSubmitButton(child)
            if (found != null) return found
        }
        return null
    }

    fun performSystemGesture(gesture: String): Boolean {
        return when (gesture.lowercase()) {
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            else -> false
        }
    }
}
