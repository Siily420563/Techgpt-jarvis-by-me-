package com.jarvis.assistant.data.memory

import android.util.Log
import com.jarvis.assistant.automation.command.HinglishNormalizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Dual-Stream Non-Blocking Background Memory Observer.
 *
 * Runs asynchronously off the Main/Audio threads after conversation turns:
 *  1. Respects the user's "Auto-Memory Learning" toggle in Settings.
 *  2. Filters out routine utility commands (flashlight, volume, time check, navigation) so
 *     the Memory Core stays clean and signal-rich.
 *  3. Extracts durable personal facts, relationships, preferences, and taught workflows
 *     permanently (`expiresAt = null`).
 *  4. Detects temporary emotional / mood / energy cues (e.g., "I am tired", "sar dard hai")
 *     and stores them with a finite TTL (`MOOD_TTL_MILLIS` = 24 hours) so mood cues automatically expire.
 */
class BackgroundMemoryObserver(
    private val repository: MemoryRepository,
    private val memoryManager: MemoryManager? = null,
    private val scope: CoroutineScope,
    private val isAutoLearningEnabled: () -> Boolean
) {
    companion object {
        private const val TAG = "BackgroundMemObserver"
        const val MOOD_TTL_MILLIS = 24L * 60L * 60L * 1000L // 24 hours

        private val ROUTINE_COMMAND_REGEX = Regex(
            """(?i)^(turn\s+(on|off)\s+(flashlight|torch|wifi|bluetooth|hotspot)|""" +
                """(flashlight|torch|wifi|bluetooth)\s+(on|off|chalu|band)(\s+karo|\s+kar\s+do)?|""" +
                """(increase|decrease|set|mute|unmute)\s+(volume|brightness).*|""" +
                """(volume|brightness|awaz)\s+(badhao|kam\s+karo|ghatao|full).*|""" +
                """(what\s+time\s+is\s+it|time\s+kya\s+hua|kitne\s+baje|date\s+kya\s+hai).*|""" +
                """(go\s+back|go\s+home|scroll\s+(up|down)|back|home|yes|no|ok|okay|haan|nahi|theek\s+hai|thank\s+you|thanks))$"""
        )

        private val MOOD_PATTERNS: List<Pair<Regex, String>> = listOf(
            Regex("""(?i)\b(sar\s*dard|headache|migraine|sir\s*dard)\b""") to "User mentioned having a headache",
            Regex("""(?i)\b(very\s+tired|so\s+tired|exhausted|thak\s+gaya|thak\s+gayi|bahut\s+thakan|drained)\b""") to "User mentioned feeling tired/exhausted",
            Regex("""(?i)\b(stressed|anxious|tension\s+hai|tension\s+ho\s+rahi|overwhelmed|pareshan)\b""") to "User mentioned feeling stressed/anxious",
            Regex("""(?i)\b(feeling\s+sad|feeling\s+low|udaas|depressed|not\s+in\s+a\s+good\s+mood)\b""") to "User mentioned feeling low/sad",
            Regex("""(?i)\b(neend\s+aa\s+rahi|sleepy|so\s+sleepy)\b""") to "User mentioned feeling sleepy",
            Regex("""(?i)\b(feeling\s+great|super\s+happy|excited\s+today|bahut\s+khush)\b""") to "User is feeling upbeat and excited"
        )

        private val DURABLE_FACT_SIGNALS = listOf(
            "birthday", "janamdin", "born on", "years old", "age is", "meri age", "meri umar",
            "live in", "stay in", "my name is", "mera naam", "wake up at", "sleep at", "gym at",
            "favorite", "favourite", "pasand", "love eating", "vegetarian", "vegan", "non-veg",
            "preparing for", "aspirant", "hamesha", "always", "instead of", "ki jagah",
            "next time", "agli baar", "brother", "sister", "friend", "mummy", "papa", "boss",
            "remember that", "yaad rakhna"
        )

        private fun logD(msg: String) {
            try { Log.d(TAG, msg) } catch (_: RuntimeException) {}
        }
    }

    sealed class ObservationResult {
        data class Skipped(val reason: String) : ObservationResult()
        data class MoodRecorded(val summary: String, val expiresAt: Long) : ObservationResult()
        data class DurableLearned(val summary: String) : ObservationResult()
    }

    fun analyzeTurnAsync(userText: String, assistantText: String = "", nowMillis: Long = System.currentTimeMillis()) {
        if (!isAutoLearningEnabled()) return
        scope.launch(Dispatchers.IO) {
            try {
                analyzeTurn(userText, assistantText, nowMillis)
            } catch (e: Exception) {
                logD("Async memory observer notice: ${e.message}")
            }
        }
    }

    suspend fun analyzeTurn(
        userText: String,
        assistantText: String = "",
        nowMillis: Long = System.currentTimeMillis()
    ): ObservationResult {
        if (!isAutoLearningEnabled()) {
            return ObservationResult.Skipped("Auto-memory learning disabled")
        }

        val clean = HinglishNormalizer.normalizeForCommand(userText).trim()
        if (clean.length < 6) {
            return ObservationResult.Skipped("Too short")
        }

        if (isRoutineCommand(clean)) {
            return ObservationResult.Skipped("Routine device command filtered")
        }

        // Prune stale TTL memories opportunistically
        repository.deleteExpiredMemories(nowMillis)

        // 1. Temporary mood / energy cue check -> store with finite 24h TTL
        val detectedMood = detectMoodSummary(clean)
        if (detectedMood != null) {
            val expiresAt = nowMillis + MOOD_TTL_MILLIS
            repository.deleteMemoryByKey("mood_state")
            repository.saveMemory(
                rawText = detectedMood,
                category = MemoryEntity.CATEGORY_PERSONAL,
                key = "mood_state",
                value = detectedMood,
                temporalType = MemoryEntity.TEMPORAL_GENERAL,
                resolvedTime = "Auto-expires in 24h",
                expiresAt = expiresAt,
                confidence = 0.85f
            )
            logD("Saved temporary mood state with 24h TTL: $detectedMood")
            return ObservationResult.MoodRecorded(detectedMood, expiresAt)
        }

        // 2. Durable personal facts, preferences, relationships, or user-taught workflows (permanent)
        val lower = clean.lowercase(Locale.ROOT)
        val hasDurableSignal = DURABLE_FACT_SIGNALS.any { lower.contains(it) }
        if (!hasDurableSignal) {
            return ObservationResult.Skipped("No durable personal fact or preference detected")
        }

        val savedText = if (memoryManager != null) {
            memoryManager.learnPreferencesFromConversation(clean)
            memoryManager.processExtractedFact(clean).savedEntity.rawText
        } else {
            MemoryConflictResolver(repository).resolveAndSaveFact(clean).savedEntity.rawText
        }
        logD("Processed durable background fact: $savedText")
        return ObservationResult.DurableLearned(savedText)
    }

    fun isRoutineCommand(normalizedText: String): Boolean {
        val compact = normalizedText.trim().replace(Regex("\\s{2,}"), " ")
        return ROUTINE_COMMAND_REGEX.matches(compact)
    }

    fun detectMoodSummary(normalizedText: String): String? {
        for ((regex, summary) in MOOD_PATTERNS) {
            if (regex.containsMatchIn(normalizedText)) {
                return summary
            }
        }
        return null
    }
}
