package com.jarvis.assistant.data.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.jarvis.assistant.background.ScheduleReminderReceiver

object ScheduleAlarmScheduler {
    private const val TAG = "ScheduleAlarmScheduler"

    fun scheduleAlarm(context: Context, entity: ScheduleEntity) {
        if (entity.isCompleted) return
        val now = System.currentTimeMillis()
        if (entity.scheduledTimeMillis <= now - 60_000L) {
            return
        }

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, ScheduleReminderReceiver::class.java).apply {
            action = ScheduleReminderReceiver.ACTION_TRIGGER_SCHEDULE_REMINDER
            putExtra(ScheduleReminderReceiver.EXTRA_SCHEDULE_ID, entity.id)
            putExtra(ScheduleReminderReceiver.EXTRA_SCHEDULE_TITLE, entity.title)
            putExtra(ScheduleReminderReceiver.EXTRA_SCHEDULE_DESC, entity.description)
            putExtra(ScheduleReminderReceiver.EXTRA_SCHEDULE_CATEGORY, entity.category)
            putExtra(ScheduleReminderReceiver.EXTRA_SCHEDULE_RECURRENCE, entity.recurrence)
        }

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            entity.id.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val triggerAt = maxOf(entity.scheduledTimeMillis, now + 2_000L)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                }
            } else {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
            }
            Log.i(TAG, "Scheduled alarm for id=${entity.id} ('${entity.title}') at ${entity.formattedScheduledTime}")
        } catch (e: SecurityException) {
            Log.w(TAG, "Exact alarm fallback to inexact alarm: ${e.message}")
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Error scheduling alarm for id=${entity.id}: ${e.message}", e)
        }
    }

    fun cancelAlarm(context: Context, scheduleId: Long) {
        try {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, ScheduleReminderReceiver::class.java).apply {
                action = ScheduleReminderReceiver.ACTION_TRIGGER_SCHEDULE_REMINDER
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                scheduleId.toInt(),
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pendingIntent != null) {
                alarmManager.cancel(pendingIntent)
                pendingIntent.cancel()
                Log.i(TAG, "Cancelled alarm for scheduleId=$scheduleId")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error cancelling alarm: ${e.message}")
        }
    }
}
