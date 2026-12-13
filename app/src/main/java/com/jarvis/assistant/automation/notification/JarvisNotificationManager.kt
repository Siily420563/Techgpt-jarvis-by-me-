package com.jarvis.assistant.automation.notification

import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

class JarvisNotificationManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "JarvisNotifManager"
        private const val MAX_STORED_NOTIFICATIONS = 40
        private const val ANNOUNCE_COOLDOWN_MS = 7_000L

        @Volatile
        private var instance: JarvisNotificationManager? = null

        fun getInstance(context: Context): JarvisNotificationManager {
            return instance ?: synchronized(this) {
                instance ?: JarvisNotificationManager(context.applicationContext).also { instance = it }
            }
        }

        /**
         * Pure deterministic notification triage classifier (unit-testable without Context).
         */
        fun classifyNotificationPriority(
            appName: String,
            packageName: String,
            senderTitle: String,
            messageText: String,
            canReplyInline: Boolean
        ): TriageLevel {
            val combined = "$senderTitle $messageText".lowercase(Locale.ROOT)
            val lowerApp = appName.lowercase(Locale.ROOT)
            val lowerPkg = packageName.lowercase(Locale.ROOT)

            val promoSignals = listOf(
                "flat %", "% off", "upto ", "up to ", "cashback", "coupon", "voucher",
                "flash sale", "mega sale", "limited time offer", "shop now", "order now",
                "apply now", "pre-approved loan", "win ₹", "win rs", "claim your reward",
                "unsubscribe", "promotional", "deal of the day", "exclusive offer",
                "free delivery", "use code", "sponsored"
            )
            val isExplicitOtpOrUrgent = Regex("\\b(otp|one[- ]?time\\s+password|verification\\s+code|login\\s+code|urgent|emergency|call\\s+me\\s+now|asap|debited|credited|upi\\s+payment|transaction\\s+alert)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(combined)

            if (isExplicitOtpOrUrgent) return TriageLevel.CRITICAL
            if (promoSignals.any { combined.contains(it) }) return TriageLevel.NOISE

            val vipSenders = listOf("mom", "maa", "mummy", "dad", "papa", "boss", "wife", "husband", "bro", "sister")
            if (vipSenders.any { senderTitle.lowercase(Locale.ROOT).contains(it) }) {
                return TriageLevel.CRITICAL
            }

            val isMessagingApp = canReplyInline ||
                lowerApp.contains("whatsapp") ||
                lowerApp.contains("telegram") ||
                lowerApp.contains("messages") ||
                lowerApp.contains("instagram") ||
                lowerApp.contains("messenger") ||
                lowerApp.contains("gmail") ||
                lowerApp.contains("signal") ||
                lowerApp.contains("slack") ||
                lowerApp.contains("teams") ||
                lowerPkg.contains("mms") ||
                lowerPkg.contains("sms")

            return if (isMessagingApp) TriageLevel.NORMAL else TriageLevel.NOISE
        }
    }

    enum class TriageLevel {
        CRITICAL,
        NORMAL,
        NOISE
    }

    private val notifications = CopyOnWriteArrayList<CapturedNotification>()
    private val pendingBurstQueue = CopyOnWriteArrayList<CapturedNotification>()
    private val burstHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var burstFlushRunnable: Runnable? = null

    private val _activeNotificationsFlow = MutableStateFlow<List<CapturedNotification>>(emptyList())
    val activeNotificationsFlow: StateFlow<List<CapturedNotification>> = _activeNotificationsFlow.asStateFlow()

    @Volatile
    private var pendingReply: PendingNotificationReply? = null

    @Volatile
    private var lastSentReplyInfo: Pair<Long, String>? = null

    private var lastProactiveAnnounceTime = 0L

    private fun activeUserTitle(): String {
        return try {
            val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
            com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(prefs.personality, prefs.userName)
        } catch (_: Exception) {
            "Sir"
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

    fun hasPendingReply(): Boolean = pendingReply != null

    fun getPendingReply(): PendingNotificationReply? = pendingReply

    fun onNotificationCaptured(notification: CapturedNotification, isInitialSync: Boolean) {
        val now = System.currentTimeMillis()

        // Deduplicate identical notification updates within 8 seconds
        val existingDuplicate = notifications.firstOrNull {
            it.packageName == notification.packageName &&
            it.senderTitle.equals(notification.senderTitle, ignoreCase = true) &&
            it.messageText.equals(notification.messageText, ignoreCase = true) &&
            (now - it.timestamp) < 8_000L
        }
        if (existingDuplicate != null) {
            return
        }

        // Remove older notification with the same key
        notifications.removeAll { it.key == notification.key }
        notifications.add(0, notification)

        while (notifications.size > MAX_STORED_NOTIFICATIONS) {
            notifications.removeAt(notifications.size - 1)
        }
        _activeNotificationsFlow.value = notifications.toList()

        // If a reply is already staged for this same sender/app, keep its RemoteInput PendingIntent fresh
        val currentPending = pendingReply
        val freshCapability = notification.replyCapability
        if (currentPending != null &&
            freshCapability != null &&
            currentPending.appName.equals(notification.appName, ignoreCase = true) &&
            currentPending.senderTitle.equals(notification.senderTitle, ignoreCase = true)
        ) {
            pendingReply = currentPending.copy(
                notificationKey = notification.key,
                replyCapability = freshCapability
            )
        }

        val triage = classifyPriority(notification.appName, notification.packageName, notification.senderTitle, notification.messageText, notification.canReplyInline)

        Log.i(
            TAG,
            "Captured notification [$triage] from ${notification.appName} (${notification.senderTitle}): '${notification.messageText}' [canReply=${notification.canReplyInline}]"
        )

        // Proactively announce important messages aloud when Jarvis is active or in standby (if toggle is enabled)
        val prefs = try { com.jarvis.assistant.JarvisApp.instance.preferences } catch (_: Exception) { null }
        val isVerbalEnabled = prefs?.isNotificationVerbalEnabled ?: true
        val hasRingingCall = try {
            com.jarvis.assistant.JarvisApp.instance.callManager.hasRingingCall()
        } catch (_: Exception) {
            false
        }

        // Smart Priority Triage: silence promotional/spam NOISE; during Quiet Hours only allow CRITICAL (OTP/urgent/VIP)
        val currentHour = com.jarvis.assistant.util.IndianCalendarHelper.getIstCalendar().get(java.util.Calendar.HOUR_OF_DAY)
        val inQuietHours = prefs?.isInQuietHours(currentHour) == true
        val shouldAnnounceNow = when (triage) {
            TriageLevel.NOISE -> false
            TriageLevel.NORMAL -> !inQuietHours
            TriageLevel.CRITICAL -> true
        }

        if (!isInitialSync && isVerbalEnabled && !hasRingingCall && shouldAnnounceNow) {
            val isLiveActive = JarvisConversationService.isSessionOn.value
            val isStandbyActive = JarvisConversationService.isStandby.value
            if (isLiveActive || isStandbyActive) {
                val elapsed = now - lastProactiveAnnounceTime
                if (elapsed >= ANNOUNCE_COOLDOWN_MS) {
                    lastProactiveAnnounceTime = now
                    announceSingleNotification(notification, triage)
                } else {
                    // Batch rapid notification bursts instead of silently dropping them
                    if (pendingBurstQueue.size < 5 && pendingBurstQueue.none { it.key == notification.key }) {
                        pendingBurstQueue.add(notification)
                    }
                    scheduleBurstFlush((ANNOUNCE_COOLDOWN_MS - elapsed).coerceAtLeast(1_500L))
                }
            }
        }
    }

    private fun announceSingleNotification(notification: CapturedNotification, triage: TriageLevel) {
        val userTitle = activeUserTitle()
        val urgencyPrefix = if (triage == TriageLevel.CRITICAL) "Urgent/Priority alert! " else ""
        val livePrompt = "[PROACTIVE INCOMING NOTIFICATION]: ${urgencyPrefix}The user just received a new message on ${notification.appName} from \"${notification.senderTitle}\": \"${notification.messageText}\". State ONLY whose notification came (sender and app) and what the notification says in natural Hinglish (e.g., \"$userTitle, ${notification.appName} par ${notification.senderTitle} ka message aaya hai: ${notification.messageText}\"). STRICT PROHIBITION: NEVER ask \"Do you want to reply?\" or any follow-up question! Stop speaking immediately after reading the message and listen silently."
        val fallbackText = "$userTitle, ${notification.appName} par ${notification.senderTitle} ka naya message aaya hai: ${notification.messageText}"
        JarvisConversationService.triggerProactiveVoiceAnnouncement(
            promptForGemini = livePrompt,
            fallbackSpokenSummary = fallbackText
        )
    }

    private fun scheduleBurstFlush(delayMs: Long) {
        burstFlushRunnable?.let { burstHandler.removeCallbacks(it) }
        val runnable = Runnable {
            val batched = pendingBurstQueue.toList()
            pendingBurstQueue.clear()
            if (batched.isEmpty()) return@Runnable
            val hasRingingCall = try {
                com.jarvis.assistant.JarvisApp.instance.callManager.hasRingingCall()
            } catch (_: Exception) { false }
            if (hasRingingCall) return@Runnable
            val isLiveOrStandby = JarvisConversationService.isSessionOn.value || JarvisConversationService.isStandby.value
            if (!isLiveOrStandby) return@Runnable

            lastProactiveAnnounceTime = System.currentTimeMillis()
            if (batched.size == 1) {
                val n = batched.first()
                val triage = classifyPriority(n.appName, n.packageName, n.senderTitle, n.messageText, n.canReplyInline)
                announceSingleNotification(n, triage)
            } else {
                val userTitle = activeUserTitle()
                val summaryLines = batched.joinToString("; ") { "${it.senderTitle} on ${it.appName}: \"${it.messageText}\"" }
                val livePrompt = "[PROACTIVE NOTIFICATION BURST]: The user received ${batched.size} priority notifications: $summaryLines. Give a crisp, natural 1-2 sentence summary in Hinglish without asking any follow-up questions."
                val fallback = "$userTitle, ${batched.size} naye messages aaye hain: $summaryLines"
                JarvisConversationService.triggerProactiveVoiceAnnouncement(
                    promptForGemini = livePrompt,
                    fallbackSpokenSummary = fallback
                )
            }
        }
        burstFlushRunnable = runnable
        burstHandler.postDelayed(runnable, delayMs)
    }

    fun onNotificationRemoved(key: String) {
        notifications.removeAll { it.key == key }
        pendingBurstQueue.removeAll { it.key == key }
        _activeNotificationsFlow.value = notifications.toList()
    }

    /**
     * Pure deterministic notification triage classifier (unit-testable).
     * Separates CRITICAL (OTPs, urgent/emergency, bank alerts, VIP), NORMAL (human chats/emails),
     * and NOISE (promos, sales, cashback, spam, newsletters).
     */
    fun classifyPriority(
        appName: String,
        packageName: String,
        senderTitle: String,
        messageText: String,
        canReplyInline: Boolean
    ): TriageLevel = classifyNotificationPriority(appName, packageName, senderTitle, messageText, canReplyInline)

    /**
     * Returns a concise summary of unread CRITICAL and NORMAL notifications for Daily Briefings.
     */
    fun getPriorityUnreadSummary(): String {
        if (!PermissionHelper.isNotificationListenerEnabled(context)) {
            return "Notification Access not enabled."
        }
        val priorityUnread = notifications.filter { item ->
            !item.isReadByJarvis &&
                classifyPriority(item.appName, item.packageName, item.senderTitle, item.messageText, item.canReplyInline) != TriageLevel.NOISE
        }
        if (priorityUnread.isEmpty()) {
            return "No unread priority messages."
        }
        val top = priorityUnread.take(4)
        return "${priorityUnread.size} unread priority message(s): " +
            top.joinToString("; ") { "${it.senderTitle} (${it.appName}): \"${it.messageText}\"" }
    }

    fun getNotificationsSummary(appOrSenderFilter: String? = null, unreadOnly: Boolean = false): String {
        val userTitle = activeUserTitle()
        if (!PermissionHelper.isNotificationListenerEnabled(context)) {
            return "$userTitle, Notification Access is not enabled yet. Please enable Notification Access in Settings so I can read and reply to your notifications."
        }

        val filterClean = appOrSenderFilter?.trim()?.lowercase(Locale.ROOT) ?: ""
        val filtered = notifications.filter { item ->
            val matchesRead = if (unreadOnly) !item.isReadByJarvis else true
            val matchesQuery = if (filterClean.isBlank() || filterClean == "all" || filterClean == "unread") {
                true
            } else {
                item.appName.lowercase(Locale.ROOT).contains(filterClean) ||
                item.senderTitle.lowercase(Locale.ROOT).contains(filterClean) ||
                item.messageText.lowercase(Locale.ROOT).contains(filterClean)
            }
            matchesRead && matchesQuery
        }

        if (filtered.isEmpty()) {
            return if (filterClean.isNotBlank() && filterClean != "all" && filterClean != "unread") {
                "$userTitle, '$appOrSenderFilter' se juda koi naya notification abhi nahi hai."
            } else {
                "$userTitle, abhi aapke paas koi naya notification nahi hai."
            }
        }

        val topItems = filtered.take(5)
        topItems.forEach { it.isReadByJarvis = true }

        val sb = StringBuilder()
        sb.append("You have ${filtered.size} recent notification(s). ")
        topItems.forEachIndexed { index, item ->
            val replyTag = if (item.canReplyInline) " [Voice Reply Supported]" else ""
            sb.append("${index + 1}. On ${item.appName} from ${item.senderTitle} (${item.formattedTime}): \"${item.messageText}\"$replyTag. ")
        }
        return sb.toString().trim()
    }

    /**
     * Step 1 of Confirmed Voice Reply:
     * Locates the matching notification with inline reply support, stages it in [pendingReply],
     * and returns a message instructing Jarvis to read back the reply and ask for confirmation.
     */
    fun stageVoiceReply(targetSenderOrApp: String, replyMessage: String): Pair<Boolean, String> {
        val userTitle = activeUserTitle()
        val selfPronoun = activeSelfPronoun()
        if (!PermissionHelper.isNotificationListenerEnabled(context)) {
            return false to "$userTitle, Notification Access is not enabled yet. Please grant Notification Access in Settings so I can reply to notifications."
        }

        val cleanReply = replyMessage.trim()
        if (cleanReply.isBlank()) {
            return false to "$userTitle, what message would you like to send in the reply?"
        }

        val query = targetSenderOrApp.trim().lowercase(Locale.ROOT)
        val replyableList = notifications.filter { it.canReplyInline }

        if (replyableList.isEmpty()) {
            return false to "$userTitle, there are no active notifications right now that support direct inline reply."
        }

        val targetNotification = if (
            query.isBlank() ||
            query == "last" ||
            query == "latest" ||
            query == "them" ||
            query == "him" ||
            query == "her" ||
            query == "usko" ||
            query == "unhe"
        ) {
            replyableList.first()
        } else {
            replyableList.firstOrNull {
                it.senderTitle.lowercase(Locale.ROOT).contains(query) ||
                query.contains(it.senderTitle.lowercase(Locale.ROOT))
            } ?: replyableList.firstOrNull {
                it.appName.lowercase(Locale.ROOT).contains(query)
            } ?: replyableList.first()
        }

        val capability = targetNotification.replyCapability
            ?: return false to "$userTitle, the notification from ${targetNotification.senderTitle} does not support direct inline replies."

        val smartReplyText = com.jarvis.assistant.util.SmartReplyFormatter.formatSmartReply(
            rawInput = cleanReply,
            recipientName = targetNotification.senderTitle
        )

        val staged = PendingNotificationReply(
            notificationKey = targetNotification.key,
            appName = targetNotification.appName,
            senderTitle = targetNotification.senderTitle,
            originalMessage = targetNotification.messageText,
            replyText = smartReplyText,
            replyCapability = capability
        )
        pendingReply = staged
        lastSentReplyInfo = null

        Log.i(TAG, "Staged voice reply to ${staged.senderTitle} on ${staged.appName}: '${staged.replyText}'")
        val confirmationPrompt = "$userTitle, $selfPronoun ${staged.senderTitle} ko ${staged.appName} par ye reply taiyaar kiya hai: \"${staged.replyText}\". Kya ise abhi bhej doon?"
        return true to confirmationPrompt
    }

    /**
     * Step 2 of Confirmed Voice Reply:
     * Dispatches the staged RemoteInput PendingIntent after user confirms ("Yes" / "Haan bhej do").
     */
    @Synchronized
    fun confirmAndSendReply(): Pair<Boolean, String> {
        val userTitle = activeUserTitle()
        val now = System.currentTimeMillis()
        val staged = pendingReply
        if (staged == null) {
            val recentSent = lastSentReplyInfo
            if (recentSent != null && (now - recentSent.first) < 10_000L) {
                return true to recentSent.second
            }
            return false to "$userTitle, there is no pending notification reply waiting for confirmation."
        }
        pendingReply = null

        return try {
            val fillInIntent = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            val resultsBundle = Bundle().apply {
                putCharSequence(staged.replyCapability.resultKey, staged.replyText)
            }
            RemoteInput.addResultsToIntent(staged.replyCapability.remoteInputs, fillInIntent, resultsBundle)
            staged.replyCapability.actionIntent.send(context, 0, fillInIntent)

            notifications.firstOrNull { it.key == staged.notificationKey }?.isReadByJarvis = true
            val successMsg = "$userTitle, aapka reply \"${staged.replyText}\" ${staged.senderTitle} ko ${staged.appName} par bhej diya gaya hai."
            lastSentReplyInfo = now to successMsg
            Log.i(TAG, "Successfully sent inline voice reply to ${staged.senderTitle} on ${staged.appName}: '${staged.replyText}'")
            true to successMsg
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send inline RemoteInput reply: ${e.message}", e)
            false to "$userTitle, notification expire hone ki wajah se inline reply nahi bheja ja saka: ${e.localizedMessage ?: "error"}."
        }
    }

    @Synchronized
    fun cancelPendingReply(): String {
        val userTitle = activeUserTitle()
        val staged = pendingReply
        pendingReply = null
        lastSentReplyInfo = null
        return if (staged != null) {
            "$userTitle, ${staged.senderTitle} (${staged.appName}) ka reply cancel kar diya gaya hai."
        } else {
            "Reply cancel kar diya gaya hai, $userTitle."
        }
    }

    /**
     * Attempts to send a 100% silent background reply via Notification RemoteInput if there is
     * an active replyable notification from [senderName] on [appFilter] (e.g. "whatsapp" or "messages").
     * Returns true if the reply was dispatched in the background without opening any UI.
     */
    @Synchronized
    fun sendDirectSilentReplyIfAvailable(
        senderName: String,
        appFilter: String?,
        replyText: String
    ): Boolean {
        val cleanSender = senderName.trim().lowercase(Locale.ROOT)
        val cleanApp = appFilter?.trim()?.lowercase(Locale.ROOT) ?: ""
        val cleanText = replyText.trim()
        if (cleanSender.isBlank() || cleanText.isBlank()) return false

        val matched = notifications.firstOrNull { notif ->
            notif.canReplyInline &&
            notif.replyCapability != null &&
            (cleanApp.isBlank() ||
                notif.appName.lowercase(Locale.ROOT).contains(cleanApp) ||
                notif.packageName.lowercase(Locale.ROOT).contains(cleanApp)) &&
            (notif.senderTitle.lowercase(Locale.ROOT).contains(cleanSender) ||
                cleanSender.contains(notif.senderTitle.lowercase(Locale.ROOT)))
        } ?: return false

        val capability = matched.replyCapability ?: return false
        val smartText = com.jarvis.assistant.util.SmartReplyFormatter.formatSmartReply(
            rawInput = cleanText,
            recipientName = matched.senderTitle
        )
        return try {
            val fillInIntent = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            val resultsBundle = Bundle().apply {
                putCharSequence(capability.resultKey, smartText)
            }
            RemoteInput.addResultsToIntent(capability.remoteInputs, fillInIntent, resultsBundle)
            capability.actionIntent.send(context, 0, fillInIntent)
            matched.isReadByJarvis = true
            Log.i(TAG, "Sent silent background RemoteInput reply to ${matched.senderTitle} on ${matched.appName}: '$smartText'")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Direct silent RemoteInput reply failed for $senderName: ${e.message}")
            false
        }
    }

    fun buildPromptNotificationContext(): String {
        val recent = notifications.take(6)
        val pending = pendingReply
        val sb = StringBuilder("\n[RECENT DEVICE NOTIFICATIONS & INLINE VOICE REPLY STATUS]:\n")
        if (!PermissionHelper.isNotificationListenerEnabled(context)) {
            sb.append("- Notification Listener Access: NOT ENABLED YET (Remind user to enable Notification Access in Settings if they ask about notifications).\n")
            return sb.toString()
        }
        if (pending != null) {
            sb.append("- PENDING VOICE REPLY AWAITING USER CONFIRMATION: To '${pending.senderTitle}' on ${pending.appName} -> Message: \"${pending.replyText}\". If user says 'Yes' / 'Haan' / 'Send it', IMMEDIATELY call `confirm_notification_reply(confirmed=true)`!\n")
        }
        if (recent.isEmpty()) {
            sb.append("- No active notifications right now.\n")
        } else {
            recent.forEach { n ->
                val replyBadge = if (n.canReplyInline) "[Inline Voice Reply Available]" else "[Read-Only]"
                sb.append("- [${n.appName}] From: ${n.senderTitle} (${n.formattedTime}): \"${n.messageText}\" $replyBadge\n")
            }
        }
        return sb.toString()
    }
}
