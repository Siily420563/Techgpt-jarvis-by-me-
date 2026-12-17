package com.jarvis.assistant.agents.workers

import android.util.Log
import com.jarvis.assistant.agents.core.AgentOrchestrator
import com.jarvis.assistant.agents.core.MemoryDeleteOutcome
import com.jarvis.assistant.agents.core.MemoryMatchCandidate
import com.jarvis.assistant.automation.command.HinglishNormalizer
import com.jarvis.assistant.data.memory.MemoryEntity
import com.jarvis.assistant.data.memory.MemoryManager
import com.jarvis.assistant.data.memory.MemoryRepository
import com.jarvis.assistant.data.memory.SemanticMemoryIndex
import java.util.Locale

/**
 * Specialized Memory Librarian Sub-Agent.
 *
 * Responsibilities:
 *  1. Prioritized User-Taught Skills & Active Execution Rules retrieval for [TaskPlannerAgent].
 *  2. Automatic detection & persistence of conversational user-taught preferences
 *     (e.g. "next time play songs using <AppName>" without hardcoding 3P open-source apps).
 *  3. Safe multi-match deletion: when a delete query matches >1 row without confirmation,
 *     returns matching candidates and requires explicit user confirmation instead of wiping all.
 *  4. Fast semantic + Hinglish phonetic memory recall.
 */
class MemoryLibrarianAgent(
    private val memoryRepository: MemoryRepository,
    private val memoryManager: MemoryManager? = null
) : AgentOrchestrator.MemoryDelegate {

    companion object {
        private const val TAG = "MemoryLibrarianAgent"

        private val DELETE_NOISE_PREFIX = Regex(
            "(?i)^(hey\\s+jarvis|hey\\s+sara|hey\\s+friday|hey\\s+venom|jarvis|sara|friday|venom|please)?\\s*" +
                "(forget\\s+that|forget\\s+my|forget\\s+about|forget|delete\\s+memory|remove\\s+memory|ye\\s+baat\\s+bhool\\s+jao|bhool\\s+jao)\\s*"
        )

        private val APP_TEACH_PATTERNS = listOf(
            Regex("""(?i)(?:next\s+time|agli\s+baar|hamesha|always)\s+(?:play|open|use|run)?\s*(?:songs?|music|gaane|gana|videos?)?\s*(?:using|on|in|from|with|se|par|pe)\s+([a-zA-Z0-9][a-zA-Z0-9\s]{1,24}?)(?:\s+app)?(?:[.,!]|$)"""),
            Regex("""(?i)(?:youtube\s+ki\s+jagah|instead\s+of\s+youtube)\s+([a-zA-Z0-9][a-zA-Z0-9\s]{1,24}?)(?:\s+app)?\s+(?:se|par|pe|mein|on|use)"""),
            Regex("""(?i)([a-zA-Z0-9][a-zA-Z0-9\s]{1,24}?)\s+app\s+(?:se|par|pe|mein)\s+(?:gane|gaane|gana|song|songs|music)\s+(?:play|chalana|bajana|chalao|bajao)""")
        )

        private val WORKFLOW_TEACH_PATTERN = Regex(
            """(?i)(?:next\s+time|agli\s+baar|jab\s+bhi\s+main|whenever\s+i)\s+(.+?)\s*(?:,|\bthen\b|\btoh\b|\bto\b)\s+(.+)"""
        )

        private fun logI(msg: String) {
            try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
        }
    }

    override suspend fun findRelevantSkillsAndRules(goal: String): String {
        val now = System.currentTimeMillis()
        val all = memoryRepository.getAllMemories().filter { !it.isExpired(now) }
        if (all.isEmpty()) return ""

        val skillsAndRules = all.filter { entity ->
            entity.category == MemoryEntity.CATEGORY_SKILLS ||
                entity.ruleType == MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE ||
                entity.ruleType == MemoryEntity.RULE_TYPE_APP_PREFERENCE
        }
        if (skillsAndRules.isEmpty()) return ""

        val ranked = skillsAndRules
            .map { entity -> entity to SemanticMemoryIndex.scoreCandidate(entity, goal, now) }
            .sortedByDescending { it.second }
            .filter { (entity, score) ->
                score > 0.0 ||
                    entity.ruleType == MemoryEntity.RULE_TYPE_APP_PREFERENCE ||
                    entity.ruleType == MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE
            }
            .take(5)

        if (ranked.isEmpty()) return ""

        return buildString {
            append("[USER-TAUGHT SKILLS & RULES - HIGHEST PRIORITY]:\n")
            ranked.forEach { (mem, _) ->
                append(mem.rawText.trim())
                append("\n")
            }
        }.trim()
    }

    override suspend fun recallPersonaContext(query: String): String {
        val now = System.currentTimeMillis()
        val hits = SemanticMemoryIndex.search(
            query = query,
            candidates = memoryRepository.getAllMemories(),
            topK = 6,
            includeSessionBridges = false,
            nowMillis = now
        )
        if (hits.isEmpty()) return ""
        return hits.joinToString("\n") { "- [${it.entity.category}] ${it.entity.rawText}" }
    }

    override suspend fun saveUserTaughtRuleIfDetected(utterance: String): String? {
        val clean = utterance.trim()
        if (clean.length < 8) return null

        // 1. Conversational preferred app rule (e.g. "next time play songs using <AppName>")
        for (pattern in APP_TEACH_PATTERNS) {
            val match = pattern.find(clean)
            if (match != null) {
                val rawApp = match.groupValues[1]
                    .replace(Regex("(?i)\\b(my|the|this|that|app|instead)\\b"), "")
                    .trim()
                if (rawApp.length >= 2) {
                    val ruleText = "Always play songs/music using $rawApp app ($clean)"
                    if (memoryManager != null) {
                        memoryManager.saveOrUpdateRule(
                            rawRuleText = ruleText,
                            ruleType = MemoryEntity.RULE_TYPE_APP_PREFERENCE,
                            targetKey = "music_player",
                            preferredValue = rawApp
                        )
                    } else {
                        memoryRepository.deleteMemoryByKey("app_rule_music_player")
                        memoryRepository.saveMemory(
                            rawText = ruleText,
                            category = MemoryEntity.CATEGORY_PREFERENCES,
                            key = "app_rule_music_player",
                            value = rawApp,
                            temporalType = MemoryEntity.TEMPORAL_RECURRING,
                            ruleType = MemoryEntity.RULE_TYPE_APP_PREFERENCE,
                            targetKey = "music_player",
                            preferredValue = rawApp
                        )
                    }
                    logI("Saved conversational app preference rule -> $rawApp")
                    return ruleText
                }
            }
        }

        // 2. General conversational task rule (e.g. "agli baar jab main bolun X, toh Y karna")
        val workflowMatch = WORKFLOW_TEACH_PATTERN.find(clean)
        if (workflowMatch != null) {
            val trigger = workflowMatch.groupValues[1].trim()
            val action = workflowMatch.groupValues[2].trim()
            if (trigger.length >= 3 && action.length >= 4) {
                val formatted = "Task: \"$trigger\"\nWorkflow Steps: $action"
                val key = "skill_" + trigger.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").take(32)
                memoryRepository.deleteMemoryByKey(key)
                memoryRepository.saveMemory(
                    rawText = formatted,
                    category = MemoryEntity.CATEGORY_SKILLS,
                    key = key,
                    value = action,
                    temporalType = MemoryEntity.TEMPORAL_RECURRING,
                    ruleType = MemoryEntity.RULE_TYPE_FACT,
                    targetKey = trigger.lowercase(Locale.ROOT),
                    preferredValue = action
                )
                logI("Saved conversational taught skill: '$trigger' -> '$action'")
                return formatted
            }
        }

        return null
    }

    override suspend fun deleteMemoriesSafe(query: String, confirmed: Boolean): MemoryDeleteOutcome {
        val clean = DELETE_NOISE_PREFIX.replace(query.trim(), "").trim()
        if (clean.isBlank()) {
            return MemoryDeleteOutcome(
                deleted = false,
                message = "Please specify which memory or rule you want to delete."
            )
        }

        // Direct ID match deletes deterministically
        val idNum = clean.toLongOrNull()
        if (idNum != null) {
            val existing = memoryRepository.getMemoryById(idNum)
            return if (existing != null) {
                memoryRepository.deleteMemoryById(idNum)
                memoryManager?.refreshRuleCachesAsync()
                MemoryDeleteOutcome(
                    deleted = true,
                    message = "Deleted memory #${existing.id}: '${existing.rawText}'."
                )
            } else {
                MemoryDeleteOutcome(
                    deleted = false,
                    message = "No memory found with ID #$idNum."
                )
            }
        }

        // Fuzzy + Hinglish phonetic search across repository
        val directMatches = memoryRepository.searchMemories(clean)
        val matches: List<MemoryEntity> = if (directMatches.isNotEmpty()) {
            directMatches
        } else {
            SemanticMemoryIndex.search(
                query = clean,
                candidates = memoryRepository.getAllMemories(),
                topK = 8,
                includeSessionBridges = true
            ).map { it.entity }
        }

        if (matches.isEmpty()) {
            return MemoryDeleteOutcome(
                deleted = false,
                message = "No saved memory or rule found matching '$clean'."
            )
        }

        // Multi-match guard: ask explicit confirmation before wiping multiple rows
        if (matches.size > 1 && !confirmed) {
            val candidates = matches.take(6).map { entity ->
                MemoryMatchCandidate(
                    id = entity.id,
                    rawText = entity.rawText,
                    category = entity.category,
                    ruleType = entity.ruleType
                )
            }
            val listText = candidates.joinToString("; ") { "[#${it.id}] ${it.rawText}" }
            return MemoryDeleteOutcome(
                deleted = false,
                requiresConfirmation = true,
                matchingCandidates = candidates,
                message = "I found ${matches.size} matching memories for '$clean': $listText. Please tell me which #ID to delete, or confirm if you want to delete all of them."
            )
        }

        val ids = matches.map { it.id }
        val deletedCount = memoryRepository.deleteMemoriesByIds(ids)
        memoryManager?.refreshRuleCachesAsync()
        return MemoryDeleteOutcome(
            deleted = deletedCount > 0,
            message = if (deletedCount == 1) {
                "Deleted memory #${matches.first().id}: '${matches.first().rawText}'."
            } else {
                "Confirmed and deleted $deletedCount memories matching '$clean'."
            }
        )
    }
}
