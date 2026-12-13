package com.jarvis.assistant.data.schedule

import android.content.Context
import android.util.Log
import com.jarvis.assistant.background.ScheduleReminderReceiver
import com.jarvis.assistant.data.repository.ChatRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class ScheduleManager(
    private val context: Context,
    private val repository: ScheduleRepository,
    private val chatRepository: ChatRepository,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "ScheduleManager"
        private val WORD_TOMORROW = Regex("\\b(tomorrow|kal)\\b", RegexOption.IGNORE_CASE)
        private val WORD_DAY_AFTER = Regex("\\b(day after tomorrow|parso|parson)\\b", RegexOption.IGNORE_CASE)
        private val WORD_PM_HINT = Regex("\\b(shaam|raat|dopahar|evening|night|afternoon)\\b", RegexOption.IGNORE_CASE)
        private val WORD_AM_HINT = Regex("\\b(subah|morning)\\b", RegexOption.IGNORE_CASE)

        private val triggerMutex = Mutex()
        private val triggeredScheduleTimestamps = java.util.concurrent.ConcurrentHashMap<Long, Long>()

        /**
         * Atomically marks/advances a due schedule item exactly once per scheduled timestamp
         * so the background heartbeat and AlarmManager BroadcastReceiver never double-trigger
         * or double-advance DAILY/WEEKLY schedules.
         */
        suspend fun processTriggeredSchedule(
            context: Context,
            repository: ScheduleRepository,
            itemId: Long
        ): Boolean = triggerMutex.withLock {
            val latest = repository.getScheduleById(itemId) ?: return@withLock false
            if (latest.isCompleted) return@withLock false
            if (latest.recurrence.equals(ScheduleEntity.RECURRENCE_ONCE, ignoreCase = true) && latest.isNotified) {
                return@withLock false
            }
            val scheduledAt = latest.scheduledTimeMillis
            if (triggeredScheduleTimestamps[latest.id] == scheduledAt) {
                return@withLock false
            }
            triggeredScheduleTimestamps[latest.id] = scheduledAt

            when (latest.recurrence.uppercase(Locale.ROOT)) {
                ScheduleEntity.RECURRENCE_DAILY -> {
                    val nextTime = latest.scheduledTimeMillis + 24 * 60 * 60 * 1000L
                    val updated = latest.copy(scheduledTimeMillis = nextTime, isNotified = false)
                    repository.updateSchedule(updated)
                    ScheduleAlarmScheduler.scheduleAlarm(context, updated)
                }
                ScheduleEntity.RECURRENCE_WEEKLY -> {
                    val nextTime = latest.scheduledTimeMillis + 7 * 24 * 60 * 60 * 1000L
                    val updated = latest.copy(scheduledTimeMillis = nextTime, isNotified = false)
                    repository.updateSchedule(updated)
                    ScheduleAlarmScheduler.scheduleAlarm(context, updated)
                }
                else -> {
                    repository.setNotified(latest.id, true)
                }
            }
            true
        }

        /**
         * Pure time parser for ISO-8601 strings, relative offsets, Indian festivals, or natural
         * English/Hindi/Hinglish time expressions in IST.
         */
        fun resolveNaturalTimeMillis(
            scheduledTimeText: String?,
            delayMinutes: Int?,
            fallbackContextText: String = "",
            nowMillis: Long = System.currentTimeMillis()
        ): Long {
            if (delayMinutes != null && delayMinutes > 0) {
                return nowMillis + delayMinutes * 60_000L
            }

            val raw = (scheduledTimeText ?: "").trim()
            val combined = "$raw $fallbackContextText".lowercase(Locale.ROOT)

            // 1. Check relative minutes/hours in text ("in 15 minutes", "10 min baad", "in 2 hours", "2 ghante baad")
            val relMinMatch = Regex("(\\d{1,3})\\s*(?:minutes?|mins?|min|minute\\s+baad|min\\s+baad)").find(combined)
            if (relMinMatch != null) {
                val mins = relMinMatch.groupValues[1].toLongOrNull()
                if (mins != null && mins > 0) return nowMillis + mins * 60_000L
            }

            val relHourMatch = Regex("(\\d{1,2})\\s*(?:hours?|hrs?|ghante|ghanta)").find(combined)
            if (relHourMatch != null) {
                val hrs = relHourMatch.groupValues[1].toLongOrNull()
                if (hrs != null && hrs > 0) return nowMillis + hrs * 3600_000L
            }

            // 2. Check if an Indian Festival is referenced ("Diwali", "Holi", "Rakhi", "Republic Day", etc.)
            val festivalMatch = com.jarvis.assistant.util.IndianCalendarHelper.resolveFestivalTimeMillis(combined)
            if (festivalMatch != null) {
                return festivalMatch.second
            }

            // 3. Try standard ISO / Indian date-time formats in IST if raw is provided
            if (raw.isNotBlank()) {
                val formats = listOf(
                    "yyyy-MM-dd'T'HH:mm:ss",
                    "yyyy-MM-dd'T'HH:mm",
                    "yyyy-MM-dd HH:mm:ss",
                    "yyyy-MM-dd HH:mm",
                    "dd-MM-yyyy HH:mm",
                    "dd/MM/yyyy HH:mm",
                    "yyyy-MM-dd",
                    "dd-MM-yyyy"
                )
                for (pattern in formats) {
                    try {
                        val sdf = SimpleDateFormat(pattern, com.jarvis.assistant.util.IndianCalendarHelper.INDIA_LOCALE)
                        sdf.timeZone = com.jarvis.assistant.util.IndianCalendarHelper.IST_TIME_ZONE
                        val cleanIso = raw.replace("Z", "").replace(Regex("[+-]\\d{2}:\\d{2}$"), "")
                        val parsed = sdf.parse(cleanIso)
                        if (parsed != null && parsed.time > nowMillis - 60_000L) {
                            return parsed.time
                        }
                    } catch (_: Exception) {
                    }
                }
            }

            // 4. Parse natural time ("at 5 pm", "5:30 pm", "subah 9 baje", "shaam 6 baje", "kal 4 baje") in IST
            val cal = com.jarvis.assistant.util.IndianCalendarHelper.getIstCalendar().apply {
                timeInMillis = nowMillis
            }
            val isDayAfter = WORD_DAY_AFTER.containsMatchIn(combined)
            val isTomorrow = !isDayAfter && WORD_TOMORROW.containsMatchIn(combined)

            if (isDayAfter) {
                cal.add(Calendar.DAY_OF_YEAR, 2)
            } else if (isTomorrow) {
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }

            val explicitTimeRegex = Regex(
                "\\b(?:(at|subah|shaam|raat|dopahar)\\s+(?:ko\\s+)?)?(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|baje)?\\b",
                RegexOption.IGNORE_CASE
            )
            val timeMatch = explicitTimeRegex.findAll(combined).firstOrNull { match ->
                val prefixWord = match.groupValues[1]
                val minutePart = match.groupValues[3]
                val suffixWord = match.groupValues[4]
                val hourVal = match.groupValues[2].toIntOrNull() ?: -1
                hourVal in 0..23 && (prefixWord.isNotBlank() || minutePart.isNotBlank() || suffixWord.isNotBlank())
            }
            if (timeMatch != null) {
                val prefixHint = timeMatch.groupValues[1].lowercase(Locale.ROOT)
                var hour = timeMatch.groupValues[2].toIntOrNull() ?: 9
                val minute = timeMatch.groupValues[3].toIntOrNull() ?: 0
                val meridiem = timeMatch.groupValues[4].lowercase(Locale.ROOT)

                val hasExplicitAm = meridiem == "am" || prefixHint == "subah"
                val hasExplicitPm = meridiem == "pm" || prefixHint in listOf("shaam", "raat", "dopahar")
                val isPmHint = hasExplicitPm || (!hasExplicitAm && WORD_PM_HINT.containsMatchIn(combined))
                val isAmHint = hasExplicitAm || (!hasExplicitPm && WORD_AM_HINT.containsMatchIn(combined))

                if (isPmHint && hour in 1..11) {
                    hour += 12
                } else if (isAmHint && hour == 12) {
                    hour = 0
                } else if (!isAmHint && !isPmHint && hour in 1..7) {
                    // Default 1..7 without am/pm to PM (e.g. "4 baje" -> 16:00)
                    hour += 12
                }

                cal.set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
                cal.set(Calendar.MINUTE, minute.coerceIn(0, 59))
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)

                if (cal.timeInMillis <= nowMillis && !isTomorrow && !isDayAfter) {
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                }
                return cal.timeInMillis
            }

            // Default fallback: 1 hour from now (or 9 AM tomorrow if "tomorrow"/"kal" was mentioned)
            if (isTomorrow || isDayAfter) {
                cal.set(Calendar.HOUR_OF_DAY, 9)
                cal.set(Calendar.MINUTE, 0)
                cal.set(Calendar.SECOND, 0)
                return cal.timeInMillis
            }

            return nowMillis + 60 * 60 * 1000L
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

    init {
        startProactiveHeartbeat()
    }

    /**
     * Background heartbeat that checks every 25 seconds for any due schedule items
     * that haven't been notified yet, ensuring 100% reliable verbal + push reminders
     * even on devices that restrict background AlarmManager broadcasts.
     */
    private fun startProactiveHeartbeat() {
        scope.launch(Dispatchers.IO) {
            // Ensure all upcoming pending schedules have active AlarmManager alarms registered on app launch
            try {
                val upcoming = repository.getUpcomingSchedules(System.currentTimeMillis())
                for (item in upcoming) {
                    ScheduleAlarmScheduler.scheduleAlarm(context, item)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Initial alarm sync notice: ${e.message}")
            }

            while (isActive) {
                try {
                    val now = System.currentTimeMillis()
                    val pending = repository.getPendingSchedules()
                    for (item in pending) {
                        if (!item.isNotified && item.scheduledTimeMillis in (now - 15 * 60 * 1000L)..now) {
                            if (processTriggeredSchedule(context, repository, item.id)) {
                                Log.i(TAG, "Proactive heartbeat firing due schedule item id=${item.id}: ${item.title}")
                                ScheduleReminderReceiver.deliverReminderAlert(
                                    context = context,
                                    scheduleId = item.id,
                                    title = item.title,
                                    description = item.description,
                                    category = item.category
                                )
                                if (item.category == ScheduleEntity.CATEGORY_EVENT) {
                                    try {
                                        val memRepo = com.jarvis.assistant.JarvisApp.instance.memoryRepository
                                        val targetKey = item.title.lowercase(Locale.ROOT)
                                        val existingFollowUps = memRepo.getMemoriesByRuleType(
                                            com.jarvis.assistant.data.memory.MemoryEntity.RULE_TYPE_FOLLOW_UP_PLAN
                                        )
                                        val alreadyPending = existingFollowUps.any {
                                            !it.isResolved && it.targetKey == targetKey
                                        }
                                        if (!alreadyPending) {
                                            memRepo.saveMemory(
                                                rawText = item.title,
                                                category = com.jarvis.assistant.data.memory.MemoryEntity.CATEGORY_PREFERENCES,
                                                ruleType = com.jarvis.assistant.data.memory.MemoryEntity.RULE_TYPE_FOLLOW_UP_PLAN,
                                                targetKey = targetKey,
                                                preferredValue = item.description,
                                                followUpAt = now + 90 * 60 * 1000L,
                                                isResolved = false
                                            )
                                        }
                                    } catch (e: Exception) {
                                        Log.w(TAG, "Follow-up creation notice: ${e.message}")
                                    }
                                }
                            }
                        }
                    }

                    // Also check due Follow-Up Memories ("Sir, aapka interview/meeting kaisa raha?")
                    val prefs = try { com.jarvis.assistant.JarvisApp.instance.preferences } catch (_: Exception) { null }
                    val currentHour = com.jarvis.assistant.util.IndianCalendarHelper.getIstCalendar().get(Calendar.HOUR_OF_DAY)
                    val followUpsAllowed = (prefs?.isProactiveFollowUpEnabled ?: true) &&
                        !(prefs?.isInQuietHours(currentHour) ?: false)
                    val memRepo = try {
                        com.jarvis.assistant.JarvisApp.instance.memoryRepository
                    } catch (_: Exception) {
                        null
                    }
                    if (memRepo != null && followUpsAllowed) {
                        val dueFollowUps = memRepo.getDueFollowUpMemories(now)
                        for (mem in dueFollowUps) {
                            memRepo.markMemoryResolved(mem.id, true)
                            Log.i(TAG, "Proactive heartbeat firing due follow-up memory id=${mem.id}: ${mem.rawText}")
                            val userTitle = activeUserTitle()
                            ScheduleReminderReceiver.deliverReminderAlert(
                                context = context,
                                scheduleId = mem.id,
                                title = "Follow-Up Check-in: ${mem.rawText.take(50)}",
                                description = "$userTitle, aapka '${mem.rawText}' kaisa raha? Sab theek ho gaya?",
                                category = "FOLLOW_UP",
                                isFollowUp = true
                            )
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Proactive schedule heartbeat error: ${e.message}")
                }
                delay(25_000L)
            }
        }
    }

    suspend fun addScheduleItem(
        title: String,
        description: String = "",
        category: String = ScheduleEntity.CATEGORY_TASK,
        scheduledIsoOrText: String? = null,
        delayMinutes: Int? = null,
        recurrence: String = ScheduleEntity.RECURRENCE_ONCE
    ): ScheduleEntity {
        val cleanTitle = title.trim().ifBlank { "Personal Reminder" }
        val normalizedCategory = when (category.trim().lowercase(Locale.ROOT)) {
            "event", "appointment", "meeting", "date" -> ScheduleEntity.CATEGORY_EVENT
            "goal", "habit", "target" -> ScheduleEntity.CATEGORY_GOAL
            "reminder", "alert" -> ScheduleEntity.CATEGORY_REMINDER
            else -> ScheduleEntity.CATEGORY_TASK
        }
        val normalizedRecurrence = when (recurrence.trim().uppercase(Locale.ROOT)) {
            "DAILY", "EVERYDAY", "HAR ROZ" -> ScheduleEntity.RECURRENCE_DAILY
            "WEEKLY", "EVERY WEEK" -> ScheduleEntity.RECURRENCE_WEEKLY
            else -> ScheduleEntity.RECURRENCE_ONCE
        }

        val resolvedMillis = resolveTargetTimeMillis(scheduledIsoOrText, delayMinutes, cleanTitle)

        // Guard against duplicate insertion within 30 seconds (e.g. if both local parser and tool call fire)
        val now = System.currentTimeMillis()
        val recentExisting = repository.getPendingSchedules().firstOrNull { existing ->
            existing.title.equals(cleanTitle, ignoreCase = true) &&
            kotlin.math.abs(existing.scheduledTimeMillis - resolvedMillis) < 120_000L &&
            (now - existing.createdAt) < 30_000L
        }
        if (recentExisting != null) {
            Log.i(TAG, "Deduplicated schedule item '${recentExisting.title}' (id=${recentExisting.id})")
            return recentExisting
        }

        val entity = ScheduleEntity(
            title = cleanTitle,
            description = description.trim(),
            category = normalizedCategory,
            scheduledTimeMillis = resolvedMillis,
            recurrence = normalizedRecurrence,
            isCompleted = false,
            isNotified = false
        )

        val newId = repository.insertSchedule(entity)
        val saved = entity.copy(id = newId)

        ScheduleAlarmScheduler.scheduleAlarm(context, saved)
        Log.i(TAG, "Added schedule item id=$newId: '${saved.title}' [${saved.category}] at ${saved.formattedScheduledTime}")
        return saved
    }

    suspend fun getScheduleSummary(filter: String = "upcoming"): String {
        val lowerFilter = filter.lowercase(Locale.ROOT).trim()
        if (lowerFilter.contains("festival") || lowerFilter.contains("holiday") || lowerFilter.contains("tyohar") || lowerFilter.contains("indian calendar")) {
            return com.jarvis.assistant.util.IndianCalendarHelper.getIndianCalendarPromptSummary().trim()
        }

        val userTitle = activeUserTitle()
        val allPending = repository.getPendingSchedules()
        if (allPending.isEmpty()) {
            return "$userTitle, aapka personal schedule abhi bilkul clear hai. Koi pending task, event ya goal nahi hai."
        }

        val items = when (lowerFilter) {
            "today", "aaj" -> {
                val cal = com.jarvis.assistant.util.IndianCalendarHelper.getIstCalendar()
                cal.set(Calendar.HOUR_OF_DAY, 0)
                cal.set(Calendar.MINUTE, 0)
                cal.set(Calendar.SECOND, 0)
                val startOfDay = cal.timeInMillis
                cal.set(Calendar.HOUR_OF_DAY, 23)
                cal.set(Calendar.MINUTE, 59)
                cal.set(Calendar.SECOND, 59)
                val endOfDay = cal.timeInMillis
                allPending.filter { it.scheduledTimeMillis in startOfDay..endOfDay }
            }
            "tomorrow", "kal" -> {
                val cal = com.jarvis.assistant.util.IndianCalendarHelper.getIstCalendar()
                cal.add(Calendar.DAY_OF_YEAR, 1)
                cal.set(Calendar.HOUR_OF_DAY, 0)
                cal.set(Calendar.MINUTE, 0)
                cal.set(Calendar.SECOND, 0)
                val startOfDay = cal.timeInMillis
                cal.set(Calendar.HOUR_OF_DAY, 23)
                cal.set(Calendar.MINUTE, 59)
                cal.set(Calendar.SECOND, 59)
                val endOfDay = cal.timeInMillis
                allPending.filter { it.scheduledTimeMillis in startOfDay..endOfDay }
            }
            else -> allPending
        }

        if (items.isEmpty()) {
            return when (lowerFilter) {
                "today", "aaj" -> "$userTitle, aaj ke liye koi pending task schedule nahi hai. Aage ke dino ke liye ${allPending.size} upcoming item(s) hain."
                "tomorrow", "kal" -> "$userTitle, kal ke liye koi task ya event schedule nahi hai. Kul ${allPending.size} upcoming item(s) aapke schedule mein hain."
                else -> "$userTitle, aapka personal schedule abhi clear hai."
            }
        }

        val builder = StringBuilder()
        builder.append("$userTitle, aapke schedule mein ${items.size} item(s) hain: ")
        items.take(6).forEachIndexed { idx, item ->
            val recNote = if (item.recurrence != ScheduleEntity.RECURRENCE_ONCE) " (${item.recurrence})" else ""
            builder.append("${idx + 1}. [${item.category}] ${item.title} (${item.formattedScheduledTime})$recNote")
            if (idx < minOf(items.size, 6) - 1) builder.append("; ")
        }
        return builder.toString()
    }

    suspend fun completeScheduleItem(keywordOrId: String): String {
        val userTitle = activeUserTitle()
        val clean = keywordOrId.trim()
        val idNum = clean.toLongOrNull()
        if (idNum != null) {
            val item = repository.getScheduleById(idNum)
            if (item != null) {
                repository.setCompleted(item.id, true)
                ScheduleAlarmScheduler.cancelAlarm(context, item.id)
                return "Marked '${item.title}' as completed in your schedule, $userTitle."
            }
        }

        val matches = repository.searchSchedules(clean).filter { !it.isCompleted }
        val target = matches.firstOrNull()
        return if (target != null) {
            repository.setCompleted(target.id, true)
            ScheduleAlarmScheduler.cancelAlarm(context, target.id)
            "Marked '${target.title}' as completed in your schedule, $userTitle."
        } else {
            "I couldn't find an active task or goal matching '$clean' in your schedule, $userTitle."
        }
    }

    suspend fun deleteScheduleItem(keywordOrId: String): String {
        val userTitle = activeUserTitle()
        val clean = keywordOrId.trim()
        val idNum = clean.toLongOrNull()
        if (idNum != null) {
            val item = repository.getScheduleById(idNum)
            if (item != null) {
                repository.deleteScheduleById(item.id)
                ScheduleAlarmScheduler.cancelAlarm(context, item.id)
                return "Removed '${item.title}' from your schedule, $userTitle."
            }
        }

        val matches = repository.searchSchedules(clean)
        if (matches.isNotEmpty()) {
            matches.forEach {
                repository.deleteScheduleById(it.id)
                ScheduleAlarmScheduler.cancelAlarm(context, it.id)
            }
            return "Removed '${matches.first().title}' from your schedule, $userTitle."
        }
        return "I couldn't find any scheduled item matching '$clean' to remove, $userTitle."
    }

    suspend fun buildPromptScheduleContext(): String {
        val pending = repository.getPendingSchedules()
        val sb = StringBuilder()
        sb.append(com.jarvis.assistant.util.IndianCalendarHelper.getIndianCalendarPromptSummary())
        if (pending.isEmpty()) {
            sb.append("\n[USER PERSONAL SCHEDULE & CALENDAR (IST)]:\n- No pending scheduled tasks, goals, or events right now.\n")
            return sb.toString()
        }

        sb.append("\n[USER PERSONAL SCHEDULE, CALENDAR & ACTIVE GOALS (IST)]:\n")
        pending.take(12).forEach { item ->
            val recTag = if (item.recurrence != ScheduleEntity.RECURRENCE_ONCE) " [${item.recurrence}]" else ""
            val descTag = if (item.description.isNotBlank()) " — ${item.description}" else ""
            sb.append("- (ID: ${item.id}) [${item.category}] ${item.title} @ ${item.formattedScheduledTime}$recTag$descTag\n")
        }
        sb.append("(Proactively remind or encourage the user in Hinglish about their upcoming tasks, goals, and events when relevant.)\n")
        return sb.toString()
    }

    /**
     * Parses ISO-8601 strings, relative offsets, Indian festivals, or natural English/Hindi/Hinglish time expressions in IST.
     */
    fun resolveTargetTimeMillis(
        scheduledTimeText: String?,
        delayMinutes: Int?,
        fallbackContextText: String = ""
    ): Long = resolveNaturalTimeMillis(scheduledTimeText, delayMinutes, fallbackContextText)
}
