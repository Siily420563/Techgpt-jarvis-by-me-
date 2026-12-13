package com.jarvis.assistant.automation.notification

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class NotificationReplyCapability(
    val actionIntent: PendingIntent,
    val remoteInputs: Array<RemoteInput>,
    val resultKey: String,
    val actionTitle: String
)

data class CapturedNotification(
    val key: String,
    val packageName: String,
    val appName: String,
    val senderTitle: String,
    val messageText: String,
    val timestamp: Long = System.currentTimeMillis(),
    val category: String? = null,
    val replyCapability: NotificationReplyCapability? = null,
    var isReadByJarvis: Boolean = false
) {
    val canReplyInline: Boolean
        get() = replyCapability != null

    val formattedTime: String
        get() = com.jarvis.assistant.util.IndianCalendarHelper.formatIst(
            timestamp,
            "hh:mm a 'IST'"
        )
}

data class PendingNotificationReply(
    val notificationKey: String,
    val appName: String,
    val senderTitle: String,
    val originalMessage: String,
    val replyText: String,
    val replyCapability: NotificationReplyCapability,
    val stagedAt: Long = System.currentTimeMillis()
)
