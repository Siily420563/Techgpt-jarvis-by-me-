package com.jarvis.assistant.data.schedule

import androidx.room.Entity
import androidx.room.PrimaryKey
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Entity(tableName = "schedules")
data class ScheduleEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val title: String,
    val description: String = "",
    val category: String = CATEGORY_TASK, // Task, Event, Goal, Reminder
    val scheduledTimeMillis: Long,
    val recurrence: String = RECURRENCE_ONCE, // ONCE, DAILY, WEEKLY
    val isCompleted: Boolean = false,
    val isNotified: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
) {
    companion object {
        const val CATEGORY_TASK = "Task"
        const val CATEGORY_EVENT = "Event"
        const val CATEGORY_GOAL = "Goal"
        const val CATEGORY_REMINDER = "Reminder"

        const val RECURRENCE_ONCE = "ONCE"
        const val RECURRENCE_DAILY = "DAILY"
        const val RECURRENCE_WEEKLY = "WEEKLY"

        val ALL_CATEGORIES = listOf(
            CATEGORY_TASK,
            CATEGORY_EVENT,
            CATEGORY_GOAL,
            CATEGORY_REMINDER
        )
    }

    val formattedScheduledTime: String
        get() = com.jarvis.assistant.util.IndianCalendarHelper.formatIst(
            scheduledTimeMillis,
            "EEE, dd MMM • hh:mm a 'IST'"
        )
}
