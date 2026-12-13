package com.jarvis.assistant.background

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.data.schedule.ScheduleAlarmScheduler
import com.jarvis.assistant.data.schedule.ScheduleEntity
import com.jarvis.assistant.ui.home.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale

class ScheduleReminderReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "ScheduleReminderRcvr"
        const val ACTION_TRIGGER_SCHEDULE_REMINDER = "com.jarvis.assistant.ACTION_TRIGGER_SCHEDULE_REMINDER"
        const val ACTION_MARK_SCHEDULE_COMPLETED = "com.jarvis.assistant.ACTION_MARK_SCHEDULE_COMPLETED"

        const val EXTRA_SCHEDULE_ID = "extra_schedule_id"
        const val EXTRA_SCHEDULE_TITLE = "extra_schedule_title"
        const val EXTRA_SCHEDULE_DESC = "extra_schedule_desc"
        const val EXTRA_SCHEDULE_CATEGORY = "extra_schedule_category"
        const val EXTRA_SCHEDULE_RECURRENCE = "extra_schedule_recurrence"

        private const val REMINDER_CHANNEL_ID = "jarvis_proactive_schedule_channel"
        private val recentlyDeliveredMap = java.util.concurrent.ConcurrentHashMap<Long, Long>()

        fun deliverReminderAlert(
            context: Context,
            scheduleId: Long,
            title: String,
            description: String,
            category: String,
            isFollowUp: Boolean = false
        ) {
            val now = System.currentTimeMillis()
            val dedupKey = if (isFollowUp) -scheduleId else scheduleId
            if (dedupKey != 0L) {
                val lastDelivered = recentlyDeliveredMap[dedupKey]
                if (lastDelivered != null && (now - lastDelivered) < 90_000L) {
                    Log.d(TAG, "Skipping duplicate reminder alert for key=$dedupKey ('$title')")
                    return
                }
                recentlyDeliveredMap[dedupKey] = now
            }

            postReminderNotification(context, scheduleId, title, description, category, isFollowUp)

            val (personaDisplay, userName) = try {
                val prefs = JarvisApp.instance.preferences
                com.jarvis.assistant.data.model.GeminiConstants.getDisplayNameForPersona(prefs.personality) to
                    com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(prefs.personality, prefs.userName)
            } catch (_: Exception) {
                "F.R.I.D.A.Y." to "Boss"
            }

            val spokenPrompt = buildString {
                append("[PROACTIVE SCHEDULE REMINDER TRIGGERED NOW (IST)]: ")
                append("It is now the exact scheduled time in IST for the user's $category: \"$title\"")
                if (description.isNotBlank()) {
                    append(" ($description)")
                }
                append(". Speak a natural, proactive, in-character reminder in Hinglish to $userName right now so they don't miss it!")
            }

            val fallbackSpeech = "Excuse me $userName, $personaDisplay schedule se ek zaroori reminder hai: abhi $title ka time ho gaya hai."

            JarvisConversationService.triggerProactiveVoiceAnnouncement(
                promptForGemini = spokenPrompt,
                fallbackSpokenSummary = fallbackSpeech
            )
        }

        private fun postReminderNotification(
            context: Context,
            scheduleId: Long,
            title: String,
            description: String,
            category: String,
            isFollowUp: Boolean = false
        ) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    REMINDER_CHANNEL_ID,
                    "Jarvis Proactive Schedule & Goals",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    this.description = "Proactive reminders for your personal tasks, events, and goals"
                    enableVibration(true)
                }
                nm.createNotificationChannel(channel)
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openRequestCode = ((scheduleId * 2L) + if (isFollowUp) 1L else 0L).toInt()
            val openPending = PendingIntent.getActivity(
                context,
                openRequestCode,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val contentText = if (description.isNotBlank()) "$title — $description" else title

            val builder = NotificationCompat.Builder(context, REMINDER_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_memory)
                .setContentTitle(if (isFollowUp) "JARVIS Follow-Up Check-in" else "JARVIS $category Reminder")
                .setContentText(contentText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setAutoCancel(true)
                .setContentIntent(openPending)

            if (!isFollowUp && scheduleId > 0L) {
                val completeIntent = Intent(context, ScheduleReminderReceiver::class.java).apply {
                    action = ACTION_MARK_SCHEDULE_COMPLETED
                    putExtra(EXTRA_SCHEDULE_ID, scheduleId)
                }
                val completePending = PendingIntent.getBroadcast(
                    context,
                    (scheduleId + 100000).toInt(),
                    completeIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(R.drawable.ic_memory, "Mark Done", completePending)
            }

            val notificationId = if (isFollowUp) {
                (50000 + (kotlin.math.abs(scheduleId) % 10000)).toInt()
            } else {
                (40000 + (kotlin.math.abs(scheduleId) % 10000)).toInt()
            }
            nm.notify(notificationId, builder.build())
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as? JarvisApp
                val repo = app?.scheduleRepository

                when (action) {
                    ACTION_TRIGGER_SCHEDULE_REMINDER -> {
                        val id = intent.getLongExtra(EXTRA_SCHEDULE_ID, -1L)
                        val title = intent.getStringExtra(EXTRA_SCHEDULE_TITLE) ?: "Scheduled Task"
                        val desc = intent.getStringExtra(EXTRA_SCHEDULE_DESC) ?: ""
                        val category = intent.getStringExtra(EXTRA_SCHEDULE_CATEGORY) ?: ScheduleEntity.CATEGORY_TASK

                        if (repo != null && id > 0) {
                            val shouldDeliver = com.jarvis.assistant.data.schedule.ScheduleManager
                                .processTriggeredSchedule(context, repo, id)
                            if (!shouldDeliver) {
                                Log.d(TAG, "Schedule id=$id already processed/completed; skipping alarm duplicate")
                                return@launch
                            }
                        }

                        Log.i(TAG, "Alarm triggered for schedule id=$id: $title")
                        deliverReminderAlert(context, id, title, desc, category)
                    }

                    ACTION_MARK_SCHEDULE_COMPLETED -> {
                        val id = intent.getLongExtra(EXTRA_SCHEDULE_ID, -1L)
                        if (id > 0 && repo != null) {
                            repo.setCompleted(id, true)
                            ScheduleAlarmScheduler.cancelAlarm(context, id)
                            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                            nm?.cancel((40000 + (id % 10000)).toInt())
                        }
                    }

                    Intent.ACTION_BOOT_COMPLETED -> {
                        if (repo != null) {
                            val upcoming = repo.getUpcomingSchedules(System.currentTimeMillis())
                            for (item in upcoming) {
                                ScheduleAlarmScheduler.scheduleAlarm(context, item)
                            }
                            Log.i(TAG, "Re-scheduled ${upcoming.size} upcoming alarms after device boot.")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error handling broadcast $action: ${e.message}", e)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
