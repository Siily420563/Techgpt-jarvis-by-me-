package com.jarvis.assistant.automation.proactive

import android.util.Log
import com.jarvis.assistant.automation.notification.JarvisNotificationManager
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.memory.MemoryEntity
import com.jarvis.assistant.data.memory.MemoryRepository
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.data.schedule.ScheduleManager
import com.jarvis.assistant.network.WeatherEngine
import com.jarvis.assistant.util.IndianCalendarHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Proactive Morning & Evening Daily Briefing + Goal Follow-Up coordinator.
 * Combines live IST date/festivals, Open-Meteo live weather, Room schedules,
 * unresolved goal follow-ups, and priority unread notifications.
 */
class ProactiveBriefingManager(
    private val preferences: AppPreferences,
    private val scheduleManager: ScheduleManager,
    private val memoryRepository: MemoryRepository,
    private val notificationManager: JarvisNotificationManager,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "ProactiveBriefingMgr"
    }

    init {
        startBriefingMonitor()
    }

    private fun startBriefingMonitor() {
        scope.launch(Dispatchers.IO) {
            // Give app startup a short breathing window before checking
            delay(15_000L)
            while (isActive) {
                try {
                    checkAndTriggerScheduledBriefing()
                } catch (e: Exception) {
                    Log.w(TAG, "Briefing monitor check error: ${e.message}")
                }
                delay(60_000L)
            }
        }
    }

    private suspend fun checkAndTriggerScheduledBriefing() {
        if (!preferences.isDailyBriefingEnabled) return

        val cal = IndianCalendarHelper.getIstCalendar()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        if (preferences.isInQuietHours(hour)) return

        // Only deliver automatic spoken briefings while Jarvis is online or in wake standby (never during calls)
        val isLiveOrStandby = JarvisConversationService.isSessionOn.value ||
            JarvisConversationService.isStandby.value
        if (!isLiveOrStandby) return

        val todayKey = SimpleDateFormat("yyyy-MM-dd", IndianCalendarHelper.INDIA_LOCALE).apply {
            timeZone = IndianCalendarHelper.IST_TIME_ZONE
        }.format(cal.time)

        val morningHour = preferences.morningBriefingHour
        val eveningHour = preferences.eveningBriefingHour

        val shouldTriggerMorning = hour in morningHour..(morningHour + 2) &&
            preferences.lastMorningBriefingDate != todayKey
        val shouldTriggerEvening = hour in eveningHour..(eveningHour + 2) &&
            preferences.lastEveningBriefingDate != todayKey

        when {
            shouldTriggerMorning -> {
                preferences.lastMorningBriefingDate = todayKey
                val briefing = buildDailyBriefing("morning")
                Log.i(TAG, "Triggering proactive morning briefing for $todayKey")
                JarvisConversationService.deliverProactiveBriefing("morning", briefing)
            }
            shouldTriggerEvening -> {
                preferences.lastEveningBriefingDate = todayKey
                val briefing = buildDailyBriefing("evening")
                Log.i(TAG, "Triggering proactive evening briefing for $todayKey")
                JarvisConversationService.deliverProactiveBriefing("evening", briefing)
            }
        }
    }

    /**
     * Compiles a complete, structured morning or evening briefing payload for either
     * automatic proactive speech or the `get_daily_briefing` tool call.
     */
    suspend fun buildDailyBriefing(periodArg: String = "auto"): String {
        val cal = IndianCalendarHelper.getIstCalendar()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val resolvedPeriod = when (periodArg.trim().lowercase(Locale.ROOT)) {
            "morning", "subah" -> "morning"
            "evening", "night", "shaam", "raat" -> "evening"
            else -> if (hour < 15) "morning" else "evening"
        }

        val userTitle = GeminiConstants.getUserTitleForPersona(preferences.personality, preferences.userName)
        val dateStr = IndianCalendarHelper.getCurrentIstDateTimeString()
        val weather = WeatherEngine.fetchWeather(savedUserCity = preferences.userLocation)
        val scheduleSummary = if (resolvedPeriod == "morning") {
            scheduleManager.getScheduleSummary("today")
        } else {
            val todayPart = scheduleManager.getScheduleSummary("today")
            val tomorrowPart = scheduleManager.getScheduleSummary("tomorrow")
            "Today remaining: $todayPart | Tomorrow preview: $tomorrowPart"
        }

        val activeGoals = try {
            memoryRepository.getMemoriesByRuleType(MemoryEntity.RULE_TYPE_FOLLOW_UP_PLAN)
                .filter { !it.isResolved }
                .take(4)
        } catch (_: Exception) {
            emptyList()
        }

        val unreadAlerts = notificationManager.getPriorityUnreadSummary()
        val todayMonth = cal.get(Calendar.MONTH) + 1
        val todayDay = cal.get(Calendar.DAY_OF_MONTH)
        val todayFestivals = IndianCalendarHelper.getFestivalsForYear(cal.get(Calendar.YEAR))
            .filter { it.month == todayMonth && it.day == todayDay }

        val sb = StringBuilder()
        sb.append("${resolvedPeriod.uppercase(Locale.ROOT)} DAILY BRIEFING for $userTitle\n")
        sb.append("- Date & Time (IST): $dateStr\n")
        if (todayFestivals.isNotEmpty()) {
            sb.append("- Today's Occasion/Festival: ${todayFestivals.joinToString(", ") { "${it.name} (${it.hindiName})" }}\n")
        }
        sb.append("- Live Weather: ${weather?.toConciseSummary() ?: "Unavailable right now (check internet or set your city in Settings)."}\n")
        sb.append("- Schedule: $scheduleSummary\n")
        if (activeGoals.isNotEmpty()) {
            sb.append("- Active Goals / Follow-Ups: ${activeGoals.joinToString("; ") { it.rawText }}\n")
        }
        sb.append("- Priority Notifications: $unreadAlerts")
        return sb.toString()
    }
}
