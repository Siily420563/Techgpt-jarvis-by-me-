package com.jarvis.assistant.data.memory

import android.util.Log
import java.util.Locale

/**
 * Intelligent Conflict & Duplicate Resolution Engine for Jarvis Memory Core.
 *
 * Ensures the assistant maintains an accurate, single source of truth about the user:
 * 1. Deduplication: Prevents saving redundant identical facts.
 * 2. Conflict Resolution: When a new fact arrives (e.g. "Switched from tea to black coffee",
 *    "Now preparing for UPSC instead of NEET", "Age is 22"), it locates older contradictory facts,
 *    removes or updates them, and saves the new reality.
 * 3. Temporal Tracking: Handles upcoming events, recurring schedules, and resolved ISO times.
 */
class MemoryConflictResolver(
    private val repository: MemoryRepository
) {
    companion object {
        private const val TAG = "MemoryConflictResolver"

        private fun logD(msg: String) {
            try { Log.d(TAG, msg) } catch (_: RuntimeException) {}
        }

        private fun logI(msg: String) {
            try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
        }
    }

    enum class ResolutionAction {
        INSERTED_NEW,
        UPDATED_EXISTING,
        SUPERSEDED_CONTRADICTORY,
        DUPLICATE_TOUCHED
    }

    data class ResolutionResult(
        val action: ResolutionAction,
        val savedEntity: MemoryEntity,
        val supersededCount: Int = 0,
        val message: String
    )

    /**
     * Resolves and stores a fact intelligently.
     */
    suspend fun resolveAndSaveFact(
        rawFact: String,
        explicitCategory: String? = null,
        explicitTemporalType: String? = null,
        explicitResolvedTime: String? = null,
        explicitTopic: String? = null
    ): ResolutionResult {
        val cleanFact = rawFact.trim()
        if (cleanFact.isBlank()) {
            val emptyEntity = MemoryEntity(
                category = MemoryEntity.CATEGORY_NOTES,
                key = "empty",
                value = "",
                rawText = ""
            )
            return ResolutionResult(ResolutionAction.DUPLICATE_TOUCHED, emptyEntity, 0, "Empty fact ignored.")
        }

        val topic = (explicitTopic?.trim()?.lowercase(Locale.ROOT) ?: detectTopic(cleanFact))
        val category = explicitCategory ?: mapTopicToCategory(topic, cleanFact)
        val temporalType = explicitTemporalType?.trim() ?: detectTemporalType(cleanFact)
        val resolvedTime = explicitResolvedTime?.trim()?.ifBlank { null }

        val calculatedKey = generateKeyForTopic(topic, cleanFact)

        logD("Resolving fact: '$cleanFact' | Topic: $topic | Key: $calculatedKey | Category: $category | Temporal: $temporalType")

        // 1. DUPLICATE CHECK: Exact or strong semantic match (ignoring SessionBridge snapshots)
        val existingCategoryMemories = repository.getMemoriesByCategory(category)
            .filter { it.category != MemoryEntity.CATEGORY_SESSION_BRIDGE && !it.isExpired() }

        val exactMatch = existingCategoryMemories.firstOrNull { existing ->
            existing.rawText.equals(cleanFact, ignoreCase = true) ||
            (existing.key == calculatedKey && existing.value.equals(cleanFact, ignoreCase = true))
        }

        if (exactMatch != null) {
            // Update timestamp & resolved time if changed, don't duplicate
            val updated = exactMatch.copy(
                timestamp = System.currentTimeMillis(),
                temporalType = temporalType,
                resolvedTime = resolvedTime ?: exactMatch.resolvedTime
            )
            repository.updateMemory(updated)
            logI("Duplicate detected. Updated timestamp for memory id=${exactMatch.id}: '$cleanFact'")
            return ResolutionResult(
                action = ResolutionAction.DUPLICATE_TOUCHED,
                savedEntity = updated,
                supersededCount = 0,
                message = "Already remembered. Updated freshness."
            )
        }

        // 2. CONFLICT / SUPERSEDE CHECK: Single-slot or contradictory topics
        val conflictingIds = mutableListOf<Long>()

        if (isExclusiveSingleSlotTopic(topic)) {
            // E.g., user age, birthday, current residence, top favorite song, daily wake/sleep routine
            for (mem in existingCategoryMemories) {
                if (mem.key == calculatedKey || isTopicMatch(mem, topic)) {
                    conflictingIds.add(mem.id)
                }
            }
        } else {
            // E.g., beverages (tea vs coffee), diet (vegan vs non-veg), exam/career aspiration
            for (mem in existingCategoryMemories) {
                if (mem.key == calculatedKey || areContradictory(mem.rawText, cleanFact, topic)) {
                    conflictingIds.add(mem.id)
                }
            }
        }

        // 3. Remove conflicting/superseded older entries
        var supersededCount = 0
        if (conflictingIds.isNotEmpty()) {
            supersededCount = repository.deleteMemoriesByIds(conflictingIds)
            logI("Superseded $supersededCount contradictory memories for topic '$topic' (IDs: $conflictingIds)")
        }

        // 4. Insert the fresh memory
        val normalized = com.jarvis.assistant.automation.command.HinglishNormalizer.normalizeForMemoryIndex(
            "$calculatedKey $cleanFact"
        )
        val newEntity = MemoryEntity(
            category = category,
            key = calculatedKey,
            value = cleanFact,
            rawText = cleanFact,
            timestamp = System.currentTimeMillis(),
            temporalType = temporalType,
            resolvedTime = resolvedTime,
            normalizedTokens = normalized
        )

        val newId = repository.insertEntity(newEntity)
        val savedEntity = newEntity.copy(id = newId)

        val action = if (supersededCount > 0) ResolutionAction.SUPERSEDED_CONTRADICTORY else ResolutionAction.INSERTED_NEW
        val msg = if (supersededCount > 0) {
            "Updated memory: superseded $supersededCount older conflicting record(s)."
        } else {
            "Recorded new memory: '$cleanFact'"
        }

        logI("Successfully resolved and saved (id=$newId, action=$action): '$cleanFact'")
        return ResolutionResult(action, savedEntity, supersededCount, msg)
    }

    /**
     * Determines if a topic only permits one active value at any given time.
     */
    private fun isExclusiveSingleSlotTopic(topic: String): Boolean {
        return when (topic) {
            "age", "birthday", "location", "user_name", "profession",
            "routine_wake_up", "routine_sleep", "favorite_song", "favorite_app" -> true
            else -> false
        }
    }

    private fun isTopicMatch(entity: MemoryEntity, targetTopic: String): Boolean {
        val lowerKey = entity.key.lowercase(Locale.ROOT)
        val lowerText = entity.rawText.lowercase(Locale.ROOT)
        return when (targetTopic) {
            "age" -> lowerKey.contains("age") || lowerText.contains("years old") || lowerText.contains("umar")
            "birthday" -> lowerKey.contains("birthday") || lowerText.contains("birthday") || lowerText.contains("janamdin")
            "location" -> lowerKey.contains("location") || lowerText.contains("lives in") || lowerText.contains("stay in")
            "user_name" -> lowerKey.contains("user_name") || lowerText.contains("name is")
            "profession" -> lowerKey.contains("profession") || lowerText.contains("aspirant") || lowerText.contains("student") || lowerText.contains("works as")
            "routine_wake_up" -> lowerKey.contains("wake_up") || lowerText.contains("wake up") || lowerText.contains("subah")
            "routine_sleep" -> lowerKey.contains("sleep") || lowerText.contains("bedtime") || lowerText.contains("sota hoon")
            "favorite_song" -> lowerKey.contains("favorite_song") || lowerText.contains("favorite song")
            "favorite_app" -> lowerKey.contains("favorite_app") || lowerText.contains("favorite app")
            else -> lowerKey == targetTopic
        }
    }

    /**
     * Detects if two fact texts are directly contradictory.
     */
    private fun areContradictory(oldText: String, newText: String, topic: String): Boolean {
        val oldLower = oldText.lowercase(Locale.ROOT)
        val newLower = newText.lowercase(Locale.ROOT)

        // Beverage switch: tea <-> coffee (bidirectional) with word boundaries
        val teaRegex = Regex("\\b(tea|chai)\\b")
        val coffeeRegex = Regex("\\b(coffee|caffeine)\\b")
        val oldTea = teaRegex.containsMatchIn(oldLower)
        val newTea = teaRegex.containsMatchIn(newLower)
        val oldCoffee = coffeeRegex.containsMatchIn(oldLower)
        val newCoffee = coffeeRegex.containsMatchIn(newLower)
        val hasSwitchVerb = newLower.contains("now") || newLower.contains("switch") ||
            newLower.contains("prefer") || newLower.contains("drinks") || newLower.contains("likes")
        if (((oldTea && newCoffee) || (oldCoffee && newTea)) && hasSwitchVerb) {
            return true
        }

        // Exam/Aspirant switch: NEET vs JEE vs UPSC vs GATE
        val exams = listOf("neet", "jee", "upsc", "gate", "cat", "nda", "clat")
        val oldExam = exams.firstOrNull { Regex("\\b$it\\b").containsMatchIn(oldLower) }
        val newExam = exams.firstOrNull { Regex("\\b$it\\b").containsMatchIn(newLower) }
        if (oldExam != null && newExam != null && oldExam != newExam) {
            return true
        }

        // Diet: Vegetarian vs Non-vegetarian vs Vegan (bidirectional)
        val nonVegRegex = Regex("\\b(non-?vegetarian|meat|chicken|mutton|fish|eggs?)\\b")
        val vegRegex = Regex("\\b(vegetarian|vegan|pure veg)\\b")
        val isOldNonVeg = nonVegRegex.containsMatchIn(oldLower)
        val isNewNonVeg = nonVegRegex.containsMatchIn(newLower)
        val isOldVeg = !isOldNonVeg && vegRegex.containsMatchIn(oldLower)
        val isNewVeg = !isNewNonVeg && vegRegex.containsMatchIn(newLower)
        if ((isOldVeg && isNewNonVeg) || (isOldNonVeg && isNewVeg)) {
            return true
        }

        return false
    }

    /**
     * Generates a stable key for grouping and conflict detection.
     */
    private fun generateKeyForTopic(topic: String, text: String): String {
        return when (topic) {
            "age" -> "user_age"
            "birthday" -> "user_birthday"
            "location" -> "user_location"
            "user_name" -> "user_name"
            "profession" -> "user_profession"
            "routine_wake_up" -> "routine_wake_up"
            "routine_sleep" -> "routine_sleep"
            "favorite_song" -> "favorite_song"
            "favorite_app" -> "favorite_app"
            "music_artist" -> {
                val cleaned = text.lowercase(Locale.ROOT)
                    .replace(Regex("[^a-z0-9\\s]"), " ")
                    .split(Regex("\\s+"))
                    .filter { it.length > 2 && it !in listOf("user", "likes", "listening", "music", "song", "songs", "artist", "singer", "rapper", "prefers") }
                if (cleaned.isNotEmpty()) "artist_${cleaned.take(2).joinToString("_")}" else "music_taste"
            }
            "exam" -> "exam_goal"
            "beverage" -> "beverage_preference"
            else -> {
                val words = text.lowercase(Locale.ROOT)
                    .replace(Regex("[^a-z0-9\\s]"), "")
                    .split("\\s+".toRegex())
                    .filter { it.length > 3 && !listOf("user", "likes", "preferred", "prefers", "always", "about").contains(it) }
                if (words.isNotEmpty()) words.take(2).joinToString("_") else text.take(24).trim().replace(" ", "_")
            }
        }
    }

    /**
     * Maps semantic topic into one of the standard categories.
     */
    private fun mapTopicToCategory(topic: String, text: String): String {
        return when (topic) {
            "age", "birthday", "location", "user_name", "profession", "family" -> MemoryEntity.CATEGORY_PERSONAL
            "routine_wake_up", "routine_sleep", "schedule", "routine_gym", "routine_work" -> MemoryEntity.CATEGORY_ROUTINES
            "contact", "phone", "friend", "relationship" -> MemoryEntity.CATEGORY_CONTACTS
            "favorite_song", "favorite_app", "music_artist", "music_taste", "food", "beverage", "habit", "preference" -> MemoryEntity.CATEGORY_PREFERENCES
            else -> {
                val lower = text.lowercase(Locale.ROOT)
                when {
                    lower.contains("routine") || lower.contains("wake") || lower.contains("sleep") || lower.contains("gym") -> MemoryEntity.CATEGORY_ROUTINES
                    lower.contains("like") || lower.contains("love") || lower.contains("prefer") || lower.contains("music") || lower.contains("song") -> MemoryEntity.CATEGORY_PREFERENCES
                    lower.contains("call") || lower.contains("contact") || lower.contains("friend") -> MemoryEntity.CATEGORY_CONTACTS
                    lower.contains("birthday") || lower.contains("age") || lower.contains("live") || lower.contains("name") || lower.contains("student") -> MemoryEntity.CATEGORY_PERSONAL
                    else -> MemoryEntity.CATEGORY_NOTES
                }
            }
        }
    }

    private fun detectTopic(text: String): String {
        val lower = text.lowercase(Locale.ROOT)
        return when {
            lower.contains("birthday") || lower.contains("born on") || lower.contains("janamdin") -> "birthday"
            lower.contains("years old") || lower.contains("age is") || lower.contains("meri age") -> "age"
            lower.contains("live in") || lower.contains("stay in") || lower.contains("rehta hoon") -> "location"
            lower.contains("call me") || lower.contains("my name is") || lower.contains("mera naam") -> "user_name"
            lower.contains("aspirant") || lower.contains("preparing for") || lower.contains("student") || lower.contains("profession") || lower.contains("job") || lower.contains("engineer") || lower.contains("doctor") -> "profession"
            lower.contains("exam") || lower.contains("neet") || lower.contains("jee") || lower.contains("upsc") || lower.contains("test") -> "exam"
            lower.contains("wake up") || lower.contains("subah uthta") -> "routine_wake_up"
            lower.contains("sleep") || lower.contains("sota hoon") || lower.contains("bedtime") -> "routine_sleep"
            lower.contains("gym") || lower.contains("workout") -> "routine_gym"
            lower.contains("favorite song") || lower.contains("fav song") || lower.contains("favorite track") -> "favorite_song"
            lower.contains("favorite app") || lower.contains("preferred app") -> "favorite_app"
            lower.contains("tea") || lower.contains("chai") || lower.contains("coffee") -> "beverage"
            lower.contains("artist") || lower.contains("singer") || lower.contains("rapper") || lower.contains("music") || lower.contains("song") -> "music_artist"
            else -> "general"
        }
    }

    private fun detectTemporalType(text: String): String {
        val lower = text.lowercase(Locale.ROOT)
        return when {
            lower.contains("daily") || lower.contains("everyday") || lower.contains("always") || lower.contains("har roz") || lower.contains("hamesha") -> MemoryEntity.TEMPORAL_RECURRING
            lower.contains("tomorrow") || lower.contains("upcoming") || lower.contains("kal") || lower.contains("parso") || lower.contains("next week") || lower.contains("coming") || lower.contains("planned") -> MemoryEntity.TEMPORAL_UPCOMING
            lower.contains("yesterday") || lower.contains("was") || lower.contains("past") || lower.contains("earlier") || lower.contains("purana") -> MemoryEntity.TEMPORAL_PAST
            else -> MemoryEntity.TEMPORAL_GENERAL
        }
    }
}
