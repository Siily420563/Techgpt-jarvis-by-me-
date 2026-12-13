package com.jarvis.assistant.automation.notification

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.Locale

class JarvisNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "JarvisNotifService"

        @Volatile
        private var activeInstance: JarvisNotificationListenerService? = null

        fun isRunning(): Boolean = activeInstance != null

        fun getInstance(): JarvisNotificationListenerService? = activeInstance

        private val IGNORED_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.google.android.gms",
            "com.android.providers.downloads"
        )
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance = this
        Log.i(TAG, "JarvisNotificationListenerService connected")
        syncExistingNotifications()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (activeInstance === this) {
            activeInstance = null
        }
        Log.i(TAG, "JarvisNotificationListenerService disconnected")
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    private fun syncExistingNotifications() {
        try {
            val current = activeNotifications ?: return
            for (sbn in current) {
                val parsed = parseStatusBarNotification(sbn)
                if (parsed != null) {
                    JarvisNotificationManager.getInstance(applicationContext).onNotificationCaptured(
                        notification = parsed,
                        isInitialSync = true
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing existing notifications: ${e.message}")
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn == null) return
        try {
            val handledAsCall = com.jarvis.assistant.automation.phone.JarvisCallManager
                .getInstance(applicationContext)
                .onNotificationPosted(sbn)
            if (handledAsCall) return

            val parsed = parseStatusBarNotification(sbn) ?: return
            JarvisNotificationManager.getInstance(applicationContext).onNotificationCaptured(
                notification = parsed,
                isInitialSync = false
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error in onNotificationPosted: ${e.message}", e)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        if (sbn == null) return
        try {
            com.jarvis.assistant.automation.phone.JarvisCallManager
                .getInstance(applicationContext)
                .onNotificationRemoved(sbn)
        } catch (_: Exception) {}
        val key = sbn.key ?: return
        JarvisNotificationManager.getInstance(applicationContext).onNotificationRemoved(key)
    }

    private fun parseStatusBarNotification(sbn: StatusBarNotification): CapturedNotification? {
        val pkg = sbn.packageName ?: return null
        if (pkg == applicationContext.packageName || IGNORED_PACKAGES.contains(pkg)) {
            return null
        }

        val notif = sbn.notification ?: return null
        val flags = notif.flags

        // Skip ongoing foreground service notifications and summary header notifications
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return null
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return null

        val extras = notif.extras ?: return null
        val rawTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?: ""

        val rawBigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val rawText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim() }
            ?.filter { line ->
                val l = line.lowercase(Locale.ROOT)
                l.isNotBlank() &&
                l != "checking for new messages" &&
                !l.matches(Regex("^\\d+\\s+new\\s+messages?$"))
            }
        val latestTextLine = textLines?.lastOrNull()
        val messageText = (rawBigText ?: latestTextLine ?: rawText ?: "").trim()

        if (rawTitle.isBlank() && messageText.isBlank()) return null

        // Filter out generic "Checking for new messages..." or "2 new messages" summary noise
        val lowerText = messageText.lowercase(Locale.ROOT)
        if (lowerText == "checking for new messages" ||
            lowerText.matches(Regex("^\\d+\\s+new\\s+messages?$"))
        ) {
            return null
        }

        val appName = resolveAppLabel(pkg)
        val replyCapability = extractReplyCapability(notif)

        return CapturedNotification(
            key = sbn.key ?: "${pkg}_${sbn.id}_${sbn.postTime}",
            packageName = pkg,
            appName = appName,
            senderTitle = rawTitle.trim().ifBlank { appName },
            messageText = messageText,
            timestamp = if (sbn.postTime > 0) sbn.postTime else System.currentTimeMillis(),
            category = notif.category,
            replyCapability = replyCapability
        )
    }

    private fun extractReplyCapability(notif: Notification): NotificationReplyCapability? {
        // 1. Standard notification actions
        val actions = notif.actions
        if (actions != null) {
            for (action in actions) {
                val remoteInputs = action.remoteInputs
                val actionIntent = action.actionIntent
                if (remoteInputs != null && remoteInputs.isNotEmpty() && actionIntent != null) {
                    val primaryInput = remoteInputs.firstOrNull { it.allowFreeFormInput } ?: remoteInputs.first()
                    return NotificationReplyCapability(
                        actionIntent = actionIntent,
                        remoteInputs = remoteInputs,
                        resultKey = primaryInput.resultKey,
                        actionTitle = action.title?.toString() ?: "Reply"
                    )
                }
            }
        }

        // 2. Wearable / hidden messaging extensions (used by some versions of WhatsApp / Messenger)
        try {
            val wearableExtender = Notification.WearableExtender(notif)
            for (action in wearableExtender.actions) {
                val remoteInputs = action.remoteInputs
                val actionIntent = action.actionIntent
                if (remoteInputs != null && remoteInputs.isNotEmpty() && actionIntent != null) {
                    val primaryInput = remoteInputs.firstOrNull { it.allowFreeFormInput } ?: remoteInputs.first()
                    return NotificationReplyCapability(
                        actionIntent = actionIntent,
                        remoteInputs = remoteInputs,
                        resultKey = primaryInput.resultKey,
                        actionTitle = action.title?.toString() ?: "Reply"
                    )
                }
            }
        } catch (_: Exception) {
        }

        return null
    }

    private fun resolveAppLabel(packageName: String): String {
        val lower = packageName.lowercase(Locale.ROOT)
        return when {
            lower.contains("com.whatsapp.w4b") -> "WhatsApp Business"
            lower.contains("com.whatsapp") -> "WhatsApp"
            lower.contains("org.telegram") -> "Telegram"
            lower.contains("com.instagram") -> "Instagram"
            lower.contains("com.google.android.apps.messaging") || lower.contains("mms") || lower.contains("sms") -> "Messages"
            lower.contains("com.google.android.gm") -> "Gmail"
            lower.contains("com.facebook.orca") -> "Messenger"
            lower.contains("com.snapchat") -> "Snapchat"
            lower.contains("com.discord") -> "Discord"
            else -> {
                try {
                    val pm = applicationContext.packageManager
                    val info = pm.getApplicationInfo(packageName, 0)
                    pm.getApplicationLabel(info).toString()
                } catch (_: PackageManager.NameNotFoundException) {
                    packageName.substringAfterLast('.')
                }
            }
        }
    }
}
