package com.jarvis.assistant.data.memory

import android.util.Log
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.data.preferences.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class MemoryManager(
    private val repository: MemoryRepository,
    private val preferences: AppPreferences,
    private val chatRepository: com.jarvis.assistant.data.repository.ChatRepository,
    private val scope: CoroutineScope,
    var scheduleManager: com.jarvis.assistant.data.schedule.ScheduleManager? = null,
    var notificationManager: com.jarvis.assistant.automation.notification.JarvisNotificationManager? = null,
    var sessionBridgeManager: SessionBridgeManager? = null
) {
    companion object {
        private const val TAG = "MemoryManager"
        private const val MAX_SHORT_TERM_TURNS = 25

        private fun logI(msg: String) {
            try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
        }

        private fun logW(msg: String) {
            try { Log.w(TAG, msg) } catch (_: RuntimeException) {}
        }
    }

    private val conflictResolver = MemoryConflictResolver(repository)

    private fun activeUserTitle(): String {
        return com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(
            preferences.personality,
            preferences.userName
        )
    }

    // In-memory fast cache for deterministic Contact Preference & App Preference rules
    // e.g. contactPreferenceCache["sameer"] = "Sameer"
    private val contactPreferenceCache = ConcurrentHashMap<String, String>()

    init {
        refreshRuleCachesAsync()
    }

    fun refreshRuleCachesAsync() {
        scope.launch(Dispatchers.IO) {
            try {
                val contactRules = repository.getMemoriesByRuleType(MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE)
                contactPreferenceCache.clear()
                for (rule in contactRules) {
                    val tKey = rule.targetKey.trim().lowercase(Locale.ROOT)
                    val pVal = rule.preferredValue.trim()
                    if (tKey.isNotBlank() && pVal.isNotBlank()) {
                        contactPreferenceCache[tKey] = pVal
                    }
                }
                val appRules = repository.getMemoriesByRuleType(MemoryEntity.RULE_TYPE_APP_PREFERENCE)
                val musicRule = appRules.firstOrNull {
                    val k = it.targetKey.lowercase(Locale.ROOT)
                    k.contains("music") || k.contains("song") || k.contains("audio") || k.contains("media") || k.contains("gana")
                }
                if (musicRule != null && musicRule.preferredValue.isNotBlank()) {
                    preferences.preferredMediaApp = musicRule.preferredValue.trim()
                }
            } catch (e: Exception) {
                logW("Rule cache refresh warning: ${e.message}")
            }
        }
    }

    /**
     * Deterministically resolves a preferred contact name or phone number when multiple contacts
     * share a base name (e.g., "Sameer" vs "Sameer 2").
     */
    fun resolvePreferredContact(spokenQuery: String): String? {
        val clean = spokenQuery.trim().lowercase(Locale.ROOT)
        if (clean.isBlank()) return null

        // Check in-memory rule cache (populated on init and every rule mutation; avoids ANR on Main thread)
        contactPreferenceCache[clean]?.let { return it }
        for ((key, preferred) in contactPreferenceCache.entries) {
            if (clean == key || clean.startsWith("$key ") || key.startsWith("$clean ")) {
                return preferred
            }
        }
        return null
    }

    /**
     * Returns the user's preferred custom app for playing songs/music (e.g., "Echo")
     * if they told SARA to use another app instead of YouTube.
     */
    fun resolvePreferredMediaApp(): String? {
        val pref = preferences.preferredMediaApp.trim()
        if (pref.isNotBlank() && !pref.equals("YouTube", ignoreCase = true)) {
            return pref
        }
        return null
    }

    // --- Short-Term Memory ---
    private val _shortTermHistory = MutableStateFlow<List<ChatTurn>>(emptyList())
    val shortTermHistory: StateFlow<List<ChatTurn>> = _shortTermHistory.asStateFlow()
    private val shortTermLock = Any()
    private val shortTermSummary = StringBuilder()

    fun addShortTermTurn(userText: String, jarvisText: String) {
        synchronized(shortTermLock) {
            val current = _shortTermHistory.value.toMutableList()
            val turn = ChatTurn(
                userTranscript = userText.trim(),
                jarvisResponse = jarvisText.trim()
            )
            current.add(turn)

            if (current.size > MAX_SHORT_TERM_TURNS) {
                val pruned = current.removeAt(0)
                if (shortTermSummary.length < 500) {
                    shortTermSummary.append("${pruned.userTranscript} -> ${pruned.jarvisResponse}; ")
                }
            }
            _shortTermHistory.value = current
        }
    }

    fun clearShortTermMemory() {
        synchronized(shortTermLock) {
            _shortTermHistory.value = emptyList()
            shortTermSummary.clear()
        }
    }

    fun getShortTermContextSummary(): String {
        return synchronized(shortTermLock) {
            shortTermSummary.toString().trim()
        }
    }

    // --- Active Rule & Long-Term Memory CRUD (Save, Implement, Edit, Delete) ---

    /**
     * Saves or updates an active behavioral rule (CONTACT_PREFERENCE, APP_PREFERENCE, FOLLOW_UP_PLAN, or FACT)
     * and immediately refreshes the runtime execution caches.
     */
    suspend fun saveOrUpdateRule(
        rawRuleText: String,
        ruleType: String,
        targetKey: String,
        preferredValue: String,
        followUpDelayMinutes: Int? = null
    ): MemoryEntity {
        val normalizedRuleType = when (ruleType.trim().uppercase(Locale.ROOT)) {
            "CONTACT_PREFERENCE", "CONTACT", "CONTACT_RULE" -> MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE
            "APP_PREFERENCE", "APP", "APP_RULE", "MEDIA_APP" -> MemoryEntity.RULE_TYPE_APP_PREFERENCE
            "FOLLOW_UP_PLAN", "FOLLOW_UP", "PLAN" -> MemoryEntity.RULE_TYPE_FOLLOW_UP_PLAN
            else -> MemoryEntity.RULE_TYPE_FACT
        }

        val cleanTarget = targetKey.trim().lowercase(Locale.ROOT)
        val cleanPreferred = preferredValue.trim()
        val category = when (normalizedRuleType) {
            MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE -> MemoryEntity.CATEGORY_CONTACTS
            MemoryEntity.RULE_TYPE_APP_PREFERENCE -> MemoryEntity.CATEGORY_PREFERENCES
            MemoryEntity.RULE_TYPE_FOLLOW_UP_PLAN -> MemoryEntity.CATEGORY_ROUTINES
            else -> MemoryEntity.CATEGORY_PREFERENCES
        }

        val uniqueKey = when (normalizedRuleType) {
            MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE -> "contact_rule_${cleanTarget.ifBlank { cleanPreferred.lowercase(Locale.ROOT) }}"
            MemoryEntity.RULE_TYPE_APP_PREFERENCE -> "app_rule_${cleanTarget.ifBlank { "music" }}"
            MemoryEntity.RULE_TYPE_FOLLOW_UP_PLAN -> "followup_${System.currentTimeMillis()}"
            else -> "rule_${cleanTarget.ifBlank { rawRuleText.take(20).lowercase(Locale.ROOT).replace(" ", "_") }}"
        }

        // Remove any older rule with the same key or same (ruleType + targetKey)
        if (normalizedRuleType != MemoryEntity.RULE_TYPE_FOLLOW_UP_PLAN && cleanTarget.isNotBlank()) {
            val existingRules = repository.getMemoriesByRuleType(normalizedRuleType)
            val staleIds = existingRules
                .filter { it.targetKey.equals(cleanTarget, ignoreCase = true) || it.key == uniqueKey }
                .map { it.id }
            if (staleIds.isNotEmpty()) {
                repository.deleteMemoriesByIds(staleIds)
            }
        }

        val followUpMillis = if (followUpDelayMinutes != null && followUpDelayMinutes > 0) {
            System.currentTimeMillis() + followUpDelayMinutes * 60_000L
        } else if (normalizedRuleType == MemoryEntity.RULE_TYPE_FOLLOW_UP_PLAN) {
            scheduleManager?.resolveTargetTimeMillis(null, null, rawRuleText)
                ?: (System.currentTimeMillis() + 60 * 60_000L)
        } else {
            null
        }

        val entity = MemoryEntity(
            category = category,
            key = uniqueKey,
            value = cleanPreferred.ifBlank { rawRuleText.trim() },
            rawText = rawRuleText.trim(),
            timestamp = System.currentTimeMillis(),
            temporalType = if (followUpMillis != null) MemoryEntity.TEMPORAL_UPCOMING else MemoryEntity.TEMPORAL_RECURRING,
            resolvedTime = followUpMillis?.let {
                com.jarvis.assistant.util.IndianCalendarHelper.formatIst(it, "dd MMM yyyy, hh:mm a 'IST'")
            },
            ruleType = normalizedRuleType,
            targetKey = cleanTarget,
            preferredValue = cleanPreferred,
            followUpAt = followUpMillis,
            isResolved = false
        )

        val newId = repository.insertEntity(entity)
        val saved = entity.copy(id = newId)

        // Immediately sync in-memory caches & AppPreferences
        if (normalizedRuleType == MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE && cleanTarget.isNotBlank() && cleanPreferred.isNotBlank()) {
            contactPreferenceCache[cleanTarget] = cleanPreferred
            logI("Active Contact Rule enforced: '$cleanTarget' -> '$cleanPreferred'")
        } else if (normalizedRuleType == MemoryEntity.RULE_TYPE_APP_PREFERENCE) {
            if (cleanTarget.isBlank() || cleanTarget.contains("music") || cleanTarget.contains("song") ||
                cleanTarget.contains("gana") || cleanTarget.contains("audio") || cleanTarget.contains("media") ||
                cleanTarget.contains("youtube")
            ) {
                preferences.preferredMediaApp = if (cleanPreferred.equals("youtube", ignoreCase = true) || cleanPreferred.equals("default", ignoreCase = true)) {
                    ""
                } else {
                    cleanPreferred
                }
                logI("Active Media App Rule enforced: preferredMediaApp='${preferences.preferredMediaApp}'")
            }
            if (cleanPreferred.isNotBlank()) {
                preferences.favoriteApp = cleanPreferred
            }
        }

        return saved
    }

    /**
     * Edits an existing memory or rule by ID or search keyword when the user asks to change/update it
     * (e.g., "Meri memory update karo, ab Sameer 2 ko message karna hai" or "Music app Echo ki jagah Spotify kar do").
     */
    suspend fun editMemoryByVoice(
        targetQueryOrId: String,
        updatedFactOrRule: String,
        newPreferredValue: String? = null
    ): Pair<Boolean, String> {
        val cleanQuery = targetQueryOrId.trim()
        val cleanNewFact = updatedFactOrRule.trim()
        if (cleanNewFact.isBlank()) {
            return Pair(false, "Updated memory text cannot be empty.")
        }

        val idNum = cleanQuery.toLongOrNull()
        val targetEntity = if (idNum != null) {
            repository.getMemoryById(idNum)
        } else {
            val ranked = SemanticMemoryIndex.search(
                query = cleanQuery,
                candidates = repository.getAllMemories(),
                topK = 3,
                includeSessionBridges = true
            )
            ranked.firstOrNull()?.entity ?: repository.searchMemories(cleanQuery).firstOrNull()
        }

        if (targetEntity != null) {
            val updatedPref = newPreferredValue?.trim()?.ifBlank { null } ?: targetEntity.preferredValue
            val updated = targetEntity.copy(
                rawText = cleanNewFact,
                value = updatedPref.ifBlank { cleanNewFact },
                preferredValue = updatedPref,
                timestamp = System.currentTimeMillis()
            )
            repository.updateMemory(updated)

            if (updated.ruleType == MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE &&
                updated.targetKey.isNotBlank() && updated.preferredValue.isNotBlank()
            ) {
                contactPreferenceCache[updated.targetKey.lowercase(Locale.ROOT)] = updated.preferredValue
            } else if (updated.ruleType == MemoryEntity.RULE_TYPE_APP_PREFERENCE && updated.preferredValue.isNotBlank()) {
                preferences.preferredMediaApp = if (updated.preferredValue.equals("youtube", ignoreCase = true)) "" else updated.preferredValue
                preferences.favoriteApp = updated.preferredValue
            }
            syncPreferencesFromFact(cleanNewFact, null)
            refreshRuleCachesAsync()
            logI("Edited memory id=${updated.id}: '${targetEntity.rawText}' -> '${updated.rawText}'")
            return Pair(true, "Updated memory (ID ${updated.id}) from '${targetEntity.rawText}' to '${updated.rawText}'.")
        }

        // If no direct keyword match was found, resolve & save via conflictResolver (which supersedes contradictions)
        val res = processExtractedFact(cleanNewFact)
        refreshRuleCachesAsync()
        return Pair(true, "Saved updated memory: '${res.savedEntity.rawText}'.")
    }

    /**
     * Direct UI-synced update used by MemoryActivity & Settings inline editor so rule caches stay consistent.
     */
    suspend fun editMemoryEntity(memory: MemoryEntity, newRawText: String): MemoryEntity {
        val clean = newRawText.trim()
        val updated = memory.copy(
            rawText = clean,
            value = clean,
            preferredValue = if (memory.ruleType != MemoryEntity.RULE_TYPE_FACT) clean else memory.preferredValue,
            timestamp = System.currentTimeMillis()
        )
        repository.updateMemory(updated)
        if (updated.ruleType == MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE && updated.targetKey.isNotBlank()) {
            contactPreferenceCache[updated.targetKey.lowercase(Locale.ROOT)] = updated.preferredValue
        } else if (updated.ruleType == MemoryEntity.RULE_TYPE_APP_PREFERENCE) {
            preferences.preferredMediaApp = if (updated.preferredValue.equals("youtube", ignoreCase = true)) "" else updated.preferredValue
        }
        syncPreferencesFromFact(clean, null)
        refreshRuleCachesAsync()
        return updated
    }

    suspend fun deleteMemoryByIdSynced(id: Long): Boolean {
        val existing = repository.getMemoryById(id) ?: return false
        repository.deleteMemoryById(id)
        clearPreferenceIfDeleted(existing)
        refreshRuleCachesAsync()
        return true
    }

    /**
     * Deletes a memory or rule by ID or keyword when the user commands the assistant to forget/delete it.
     * Enforces multi-match guard: if >1 rows match without explicit confirmation, lists candidates instead of deleting.
     */
    suspend fun deleteMemoryByVoice(queryOrId: String, confirmed: Boolean = false): Pair<Boolean, String> {
        val rawTrimmed = queryOrId.trim()
        val hasConfirmPhrase = confirmed || Regex("(?i)\\b(confirm|yes\\s+delete\\s+all|delete\\s+all)\\b").containsMatchIn(rawTrimmed)

        val clean = rawTrimmed
            .replace(Regex("(?i)\\b(confirm|yes\\s+delete\\s+all|delete\\s+all)\\b"), "")
            .replace(Regex("(?i)^(hey\\s+jarvis|hey\\s+sara|hey\\s+friday|hey\\s+venom|jarvis|sara|friday|venom|please)?\\s*(forget\\s+that|forget\\s+my|forget\\s+about|forget|delete\\s+memory|remove\\s+memory|ye\\s+baat\\s+bhool\\s+jao|bhool\\s+jao)\\s*"), "")
            .trim()

        if (clean.isBlank()) {
            return Pair(false, "Please specify which memory or rule to delete.")
        }

        val idNum = clean.toLongOrNull()
        if (idNum != null) {
            val existing = repository.getMemoryById(idNum)
            if (existing != null) {
                repository.deleteMemoryById(idNum)
                clearPreferenceIfDeleted(existing)
                refreshRuleCachesAsync()
                return Pair(true, "Deleted memory #${existing.id}: '${existing.rawText}'.")
            }
        }

        val directMatches = repository.searchMemories(clean)
        val matches = if (directMatches.isNotEmpty()) {
            directMatches
        } else {
            SemanticMemoryIndex.search(
                query = clean,
                candidates = repository.getAllMemories(),
                topK = 8,
                includeSessionBridges = true
            ).map { it.entity }
        }

        if (matches.isNotEmpty()) {
            if (matches.size > 1 && !hasConfirmPhrase) {
                val listText = matches.take(6).joinToString("; ") { "[#${it.id}] ${it.rawText}" }
                return Pair(
                    false,
                    "Found ${matches.size} matching memories for '$clean': $listText. Please tell me the exact #ID to delete, or confirm deleting all of them."
                )
            }
            matches.forEach { clearPreferenceIfDeleted(it) }
            val deletedCount = repository.deleteMemoriesByIds(matches.map { it.id })
            refreshRuleCachesAsync()
            return Pair(true, "Deleted $deletedCount memory record(s) matching '$clean' (e.g., '${matches.first().rawText}').")
        }

        // Also check if user asked to reset media app preference or contact rule
        val lower = clean.lowercase(Locale.ROOT)
        val savedMediaApp = preferences.preferredMediaApp.trim().lowercase(Locale.ROOT)
        if ((savedMediaApp.isNotBlank() && lower.contains(savedMediaApp)) ||
            lower.contains("music app") || lower.contains("song app") || lower.contains("media app")
        ) {
            preferences.preferredMediaApp = ""
            return Pair(true, "Cleared custom music app rule; reset to default.")
        }

        return Pair(false, "No saved memory or rule found matching '$clean'.")
    }

    private fun clearPreferenceIfDeleted(entity: MemoryEntity) {
        if (entity.ruleType == MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE) {
            contactPreferenceCache.remove(entity.targetKey.lowercase(Locale.ROOT))
        } else if (entity.ruleType == MemoryEntity.RULE_TYPE_APP_PREFERENCE) {
            if (preferences.preferredMediaApp.equals(entity.preferredValue, ignoreCase = true)) {
                preferences.preferredMediaApp = ""
            }
        }
    }

    suspend fun searchMemoriesSummary(query: String): String {
        val now = System.currentTimeMillis()
        repository.deleteExpiredMemories(now)
        val clean = query.trim()
        val includeBridges = clean.contains("bridge", ignoreCase = true) || clean.contains("session", ignoreCase = true)
        val list = if (clean.isBlank() || clean.equals("all", ignoreCase = true)) {
            repository.getAllMemories()
                .filter { !it.isExpired(now) && it.category != MemoryEntity.CATEGORY_SESSION_BRIDGE }
                .take(15)
        } else {
            SemanticMemoryIndex.search(
                query = clean,
                candidates = repository.getAllMemories(),
                topK = 15,
                includeSessionBridges = includeBridges,
                nowMillis = now
            ).map { it.entity }
        }

        if (list.isEmpty()) {
            return if (clean.isBlank()) {
                "Memory Core is currently empty."
            } else {
                "No saved memories found matching '$clean'."
            }
        }

        list.forEach { mem ->
            try { repository.touchMemoryAccess(mem.id, now) } catch (_: Exception) {}
        }

        return list.joinToString("\n") { mem ->
            val ruleBadge = if (mem.ruleType != MemoryEntity.RULE_TYPE_FACT) " [Rule: ${mem.ruleType} -> ${mem.preferredValue}]" else ""
            "- (ID: ${mem.id}) [${mem.category}] ${mem.rawText}$ruleBadge"
        }
    }

    suspend fun getRelevantMemoryContext(query: String, topK: Int = 5): String {
        val now = System.currentTimeMillis()
        repository.deleteExpiredMemories(now)
        val hits = SemanticMemoryIndex.search(
            query = query,
            candidates = repository.getAllMemories(),
            topK = topK,
            includeSessionBridges = false,
            nowMillis = now
        )
        if (hits.isEmpty()) return ""
        hits.forEach { hit ->
            try { repository.touchMemoryAccess(hit.entity.id, now) } catch (_: Exception) {}
        }
        return hits.joinToString("\n") { "- [${it.entity.category}] ${it.entity.rawText}" }
    }

    /**
     * Autonomous processing of extracted facts from Gemini Live or background extractors.
     * Integrates conflict detection, older fact replacement, deduplication, and preference syncing.
     */
    suspend fun processExtractedFact(
        fact: String,
        temporalType: String? = null,
        resolvedTime: String? = null,
        topic: String? = null
    ): MemoryConflictResolver.ResolutionResult {
        // Also run deterministic rule & preference extractors on the fact text
        learnPreferencesFromConversation(fact)

        val result = conflictResolver.resolveAndSaveFact(
            rawFact = fact,
            explicitTemporalType = temporalType,
            explicitResolvedTime = resolvedTime,
            explicitTopic = topic
        )

        syncPreferencesFromFact(fact, topic)

        // If an upcoming temporal event with resolvedTime was extracted, also add to inbuilt Schedule if not already present
        if (temporalType.equals(MemoryEntity.TEMPORAL_UPCOMING, ignoreCase = true) && !resolvedTime.isNullOrBlank()) {
            try {
                val schedMgr = scheduleManager
                if (schedMgr != null) {
                    val existing = schedMgr.getScheduleSummary("upcoming")
                    if (!existing.contains(fact.take(20), ignoreCase = true)) {
                        val savedSched = schedMgr.addScheduleItem(
                            title = fact,
                            description = "Auto-scheduled from conversation memory",
                            category = com.jarvis.assistant.data.schedule.ScheduleEntity.CATEGORY_EVENT,
                            scheduledIsoOrText = resolvedTime
                        )
                        // Schedule a proactive follow-up 45 minutes after the event time so SARA asks "Boss, [event] kaisa raha?"
                        val followUpTime = savedSched.scheduledTimeMillis + 45 * 60_000L
                        val updatedWithFollowUp = result.savedEntity.copy(
                            ruleType = MemoryEntity.RULE_TYPE_FOLLOW_UP_PLAN,
                            followUpAt = followUpTime,
                            isResolved = false
                        )
                        repository.updateMemory(updatedWithFollowUp)
                    }
                }
            } catch (e: Exception) {
                logW("Auto-schedule sync warning: ${e.message}")
            }
        }

        return result
    }

    private fun syncPreferencesFromFact(fact: String, topic: String?) {
        val lower = fact.lowercase(Locale.ROOT)
        if (topic == "favorite_song" || lower.contains("favorite song")) {
            val songMatch = Regex("(?i)(?:favorite song is|likes song|song is)\\s+([a-zA-Z0-9\\s]+)").find(fact)
            if (songMatch != null) {
                val song = songMatch.groupValues[1].trim()
                if (song.length in 3..40) {
                    preferences.favoriteSong = song
                }
            }
        }
    }

    suspend fun rememberFact(rawInput: String): String {
        val userTitle = activeUserTitle()
        val clean = rawInput
            .replace(Regex("(?i)^(hey jarvis|hey sara|hey friday|hey venom|jarvis|sara|friday|venom|please)?\\s*(remember that|remember to|remember|yaad rakhna ki|yaad rakho ki|yaad rakhna)\\s*"), "")
            .trim()

        if (clean.isBlank()) {
            return "$userTitle, didn't quite catch what you wanted me to remember."
        }

        learnPreferencesFromConversation(clean)

        val result = conflictResolver.resolveAndSaveFact(clean)
        logI("rememberFact resolved with action ${result.action}: ${result.message}")

        val response = if (result.supersededCount > 0) {
            "$userTitle, maine purani info update karke ye save kar liya hai: $clean."
        } else {
            "$userTitle, yaad rakhunga: $clean."
        }
        chatRepository.addTurn(clean, response)
        return response
    }

    suspend fun forgetFact(query: String): String {
        val (_, msg) = deleteMemoryByVoice(query)
        chatRepository.addTurn(query, msg)
        return msg
    }

    suspend fun getWhatDoYouRemember(): String {
        val userTitle = activeUserTitle()
        val all = repository.getAllMemories()
        if (all.isEmpty()) {
            return "$userTitle, my memory core is currently empty. You can tell me things like 'My birthday is 15th August' or 'Always play songs using my preferred music app'."
        }

        val count = all.size
        val topFacts = all.take(6).joinToString(". ") { it.rawText }
        val response = "I remember $count things about you in my Memory Core, including: $topFacts."
        chatRepository.addTurn("What do you remember about me?", response)
        return response
    }

    // --- Direct Recall Responses ---

    suspend fun getBirthdayResponse(): String {
        val userTitle = activeUserTitle()
        val bday = preferences.userBirthday
        if (bday.isNotBlank()) {
            val reply = "$userTitle, aapka birthday $bday ko hai."
            chatRepository.addTurn("When is my birthday?", reply)
            return reply
        }
        val memories = repository.searchMemories("birthday")
        val mem = memories.firstOrNull()
        if (mem != null) {
            preferences.userBirthday = mem.value
            val reply = "$userTitle, aapka birthday ${mem.value} ko hai."
            chatRepository.addTurn("When is my birthday?", reply)
            return reply
        }
        val notSet = "$userTitle, aapne abhi tak apna birthday nahi bataya hai. Bas bol dijiye 'My birthday is 15th August' aur main yaad rakhunga."
        chatRepository.addTurn("When is my birthday?", notSet)
        return notSet
    }

    fun getFavoriteSongResponse(): String {
        val userTitle = activeUserTitle()
        val song = resolveSongQuery("my favorite song")
        val reply = if (song.isNotBlank()) {
            "$userTitle, aapka favorite song $song hai."
        } else {
            "$userTitle, abhi tak aapne koi favorite song save ya zyada play nahi kiya hai. Bataiye kaunsa song pasand hai?"
        }
        chatRepository.addTurn("What is my favorite song?", reply)
        return reply
    }

    suspend fun getRoutineResponse(): String {
        val userTitle = activeUserTitle()
        val allMemories = repository.getAllMemories()
        val routines = allMemories.filter { it.category == MemoryEntity.CATEGORY_ROUTINES }
        if (routines.isNotEmpty()) {
            val summary = routines.joinToString("; ") { it.rawText }
            val reply = "$userTitle, aapka saved daily routine ye hai: $summary."
            chatRepository.addTurn("What is my routine?", reply)
            return reply
        }
        if (preferences.dailyRoutine.isNotBlank()) {
            val reply = "$userTitle, aapka daily routine ye hai: ${preferences.dailyRoutine}."
            chatRepository.addTurn("What is my routine?", reply)
            return reply
        }
        val notSet = "$userTitle, aapne abhi apna routine save nahi kiya hai. Bas bata dijiye 'I wake up at 7 am' ya 'I go to gym at 6 pm'."
        chatRepository.addTurn("What is my routine?", notSet)
        return notSet
    }

    // --- Automatic Habit & Preference Learning ---

    fun trackSongPlay(rawQuery: String) {
        val clean = rawQuery
            .replace(Regex("(?i)\\s+(song|video|gana|track|music|audio)$"), "")
            .replace(Regex("(?i)^(play|chalao|bajao)\\s+"), "")
            .trim()

        if (clean.isBlank() || clean.equals("my favorite song", ignoreCase = true) || clean.equals("favorite song", ignoreCase = true)) return

        val currentFav = preferences.recordSongPlay(clean)
        logI("Tracked song play: '$clean'. Current top favorite: '$currentFav'")

        scope.launch(Dispatchers.IO) {
            repository.saveMemory(
                rawText = "User played and likes the song $clean",
                category = MemoryEntity.CATEGORY_PREFERENCES,
                key = "song_$clean",
                value = clean
            )
            if (currentFav.equals(clean, ignoreCase = true)) {
                repository.deleteMemoryByKey("favorite_song")
                repository.saveMemory(
                    rawText = "User's favorite song is $clean",
                    category = MemoryEntity.CATEGORY_PREFERENCES,
                    key = "favorite_song",
                    value = clean
                )
            }
        }
    }

    fun resolveSongQuery(rawQuery: String): String {
        val clean = rawQuery.lowercase(Locale.ROOT).trim()
        val isFavoriteQuery = clean == "my favorite song" || clean == "my favourite song" ||
                clean == "favorite song" || clean == "favourite song" ||
                clean == "my song" || clean == "my favorite" || clean == "my favourite" ||
                clean == "something i like" || clean == "a song i like" ||
                clean == "mera favorite gana" || clean == "mera favourite gana" ||
                clean == "mera favorite song" || clean == "mera favourite song" ||
                clean == "mera pasandida gana" || clean == "pasandida gana"

        if (!isFavoriteQuery) {
            return rawQuery
        }

        val prefFav = preferences.favoriteSong
        if (prefFav.isNotBlank()) {
            logI("Resolved 'my favorite song' from preferences: $prefFav")
            return prefFav
        }

        val mostPlayed = preferences.getSongPlayCounts().maxByOrNull { it.value }?.key
        if (!mostPlayed.isNullOrBlank()) {
            logI("Resolved 'my favorite song' from play count history: $mostPlayed")
            return mostPlayed
        }

        logI("No favorite song learned yet")
        return ""
    }

    fun learnPreferencesFromConversation(userSpeech: String) {
        val clean = userSpeech.trim()
        if (clean.isBlank() || clean.length < 4) return

        scope.launch(Dispatchers.IO) {
            val lower = clean.lowercase(Locale.ROOT)

            // 0A. DETERMINISTIC CONTACT PREFERENCE RULE EXTRACTION
            // Example: "normal message hamesha Sameer ko hi karna, Sameer 2 ko nahi"
            // Example: "always message Sameer instead of Sameer 2"
            val contactRuleMatch = Regex(
                "(?i)(?:hamesha|always)\\s+([a-zA-Z0-9\\s]+?)\\s+ko\\s+(?:hi\\s+)?(?:message|call|whatsapp|phone|msg)\\s+karna[,\\s]+([a-zA-Z0-9\\s]+?)\\s+ko\\s+nahi"
            ).find(clean)
                ?: Regex(
                    "(?i)(?:message|call|whatsapp|msg)\\s+(?:hamesha|always)\\s+([a-zA-Z0-9\\s]+?)\\s+ko\\s+(?:hi\\s+)?karna(?:[,\\s]+([a-zA-Z0-9\\s]+?)\\s+ko\\s+nahi)?"
                ).find(clean)
                ?: Regex(
                    "(?i)always\\s+(?:message|call|whatsapp|text)\\s+([a-zA-Z0-9\\s]+?)\\s+(?:not|instead\\s+of)\\s+([a-zA-Z0-9\\s]+)"
                ).find(clean)

            if (contactRuleMatch != null) {
                val preferredContact = contactRuleMatch.groupValues[1].trim()
                val baseName = preferredContact.replace(Regex("\\s*\\d+$"), "").trim().lowercase(Locale.ROOT)
                if (preferredContact.isNotBlank() && baseName.isNotBlank()) {
                    saveOrUpdateRule(
                        rawRuleText = "Always contact '$preferredContact' when user says '$baseName' ($clean)",
                        ruleType = MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE,
                        targetKey = baseName,
                        preferredValue = preferredContact
                    )
                    logI("Learned deterministic contact rule from speech: '$baseName' -> '$preferredContact'")
                }
            }

            // 0B. DETERMINISTIC CUSTOM MEDIA APP RULE EXTRACTION ("Echo" App / Spotify / etc. instead of YouTube)
            // Examples:
            // - "YouTube ki jagah Echo app se gane play karna"
            // - "gana hamesha Echo app se bajana"
            // - "play songs on Echo instead of YouTube"
            val customMediaAppMatch = Regex(
                "(?i)(?:youtube\\s+ki\\s+jagah|instead\\s+of\\s+youtube)\\s+([a-zA-Z0-9]+)(?:\\s+app)?\\s+(?:se|par|pe|mein|on)\\s+(?:gane|gaane|gana|song|songs|music)"
            ).find(clean)
                ?: Regex(
                    "(?i)(?:gane|gaane|gana|song|songs|music)\\s+(?:youtube\\s+ki\\s+jagah\\s+)?(?:hamesha\\s+|always\\s+)?([a-zA-Z0-9]+)\\s+app\\s+(?:se|par|pe|mein|on)\\s+(?:play|chalana|bajana|chalao|bajao)"
                ).find(clean)
                ?: Regex(
                    "(?i)(?:always\\s+)?play\\s+(?:songs|music|tracks)\\s+(?:on|in|from|using)\\s+([a-zA-Z0-9]+)(?:\\s+app)?(?:\\s+instead\\s+of\\s+youtube)?"
                ).find(clean)

            if (customMediaAppMatch != null) {
                val appName = customMediaAppMatch.groupValues[1].trim()
                val ignoredWords = setOf("my", "the", "this", "that", "koi", "kisi")
                if (appName.length >= 2 && !ignoredWords.contains(appName.lowercase(Locale.ROOT))) {
                    saveOrUpdateRule(
                        rawRuleText = "Always play songs and music using $appName app instead of YouTube",
                        ruleType = MemoryEntity.RULE_TYPE_APP_PREFERENCE,
                        targetKey = "music_player",
                        preferredValue = appName
                    )
                    logI("Learned deterministic media app preference from speech: $appName")
                }
            }

            // 1. BIRTHDAY EXTRACTION (English & Hinglish)
            val bdayMatch = Regex("(?i).*\\b(?:my\\s+birthday\\s+is|born\\s+on|my\\s+bday\\s+is)\\s+(?:on\\s+)?([a-zA-Z0-9\\s,]+?)(?:[.,!]|\$|\\s+sir|\\s+jarvis)").find(clean)
                ?: Regex("(?i).*\\b(?:mera\\s+)?(?:birthday|bday|janamdin)\\s+(?:hai\\s+)?([a-zA-Z0-9\\s]+?)(?:\\s+ko\\s+hai|\\s+ko|\\s+hai)?\$").find(clean)
                ?: Regex("(?i).*\\b([a-zA-Z0-9\\s]+?)\\s+(?:ko\\s+mera\\s+birthday\\s+hai|mera\\s+birthday\\s+hai).*").find(clean)
                ?: Regex("(?i).*\\b(?:i\\s+was\\s+born\\s+on)\\s+([a-zA-Z0-9\\s,]+?)[.,!]?\$").find(clean)

            if (bdayMatch != null) {
                var bday = bdayMatch.groupValues[1].trim()
                bday = bday.replace(Regex("(?i)^(on|ko|hai)\\s+"), "")
                    .replace(Regex("(?i)\\s+(ko|hai|sir|jarvis|please)$"), "")
                    .trim()
                if (bday.length in 3..40 && !listOf("when", "what", "today", "tomorrow").contains(bday.lowercase(Locale.ROOT))) {
                    preferences.userBirthday = bday
                    repository.deleteMemoriesByKeyword("birthday")
                    repository.saveMemory(
                        rawText = "User's birthday is $bday",
                        category = MemoryEntity.CATEGORY_PERSONAL,
                        key = "birthday",
                        value = bday
                    )
                    logI("Learned user's birthday: $bday")
                }
            }

            // 2. AGE EXTRACTION
            val ageMatch = Regex("(?i).*\\b(?:(?:my\\s+age\\s+is|meri\\s+age|meri\\s+umar)\\s+(?:hai\\s+)?(\\d{1,3})(?:\\s*(?:years\\s+old|year\\s+old|saal|sal))?|(?:i\\s+am|main)\\s+(\\d{1,3})\\s+(?:years\\s+old|year\\s+old|saal\\s+ka|saal\\s+ki|sal\\s+ka|sal\\s+ki))\\b.*").find(clean)
            if (ageMatch != null) {
                val ageStr = (ageMatch.groupValues[1].ifBlank { ageMatch.groupValues[2] }).trim()
                val ageInt = ageStr.toIntOrNull()
                if (ageInt != null && ageInt in 5..110) {
                    preferences.userAge = ageStr
                    repository.deleteMemoryByKey("age")
                    repository.saveMemory(
                        rawText = "User is $ageStr years old",
                        category = MemoryEntity.CATEGORY_PERSONAL,
                        key = "age",
                        value = ageStr
                    )
                    logI("Learned user's age: $ageStr")
                }
            }

            // 3. LOCATION / RESIDENCE EXTRACTION
            val locMatch = Regex("(?i).*\\b(?:i\\s+live\\s+in|i\\s+stay\\s+in|i\\s+am\\s+from)\\s+([a-zA-Z\\s]+?)[.,!]?$").find(clean)
                ?: Regex("(?i).*\\bmain\\s+([a-zA-Z\\s]+?)\\s+mein\\s+rehta\\s+hoon.*").find(clean)
            if (locMatch != null) {
                val loc = locMatch.groupValues[1].trim()
                val nonLocs = listOf("here", "there", "home", "house", "city", "room", "india", "earth")
                if (loc.isNotBlank() && loc.length > 2 && !nonLocs.contains(loc.lowercase(Locale.ROOT))) {
                    preferences.userLocation = loc
                    repository.deleteMemoryByKey("location")
                    repository.saveMemory(
                        rawText = "User lives in $loc",
                        category = MemoryEntity.CATEGORY_PERSONAL,
                        key = "location",
                        value = loc
                    )
                    logI("Learned user's location: $loc")
                }
            }

            // 4. USER NAME
            val nameMatch = Regex("(?i).*\\b(?:my\\s+name\\s+is|call\\s+me|mera\\s+naam\\s+hai|mera\\s+naam)\\s+([a-zA-Z]+)[.,!]?$").find(clean)
            if (nameMatch != null) {
                val name = nameMatch.groupValues[1].trim()
                if (name.isNotBlank() && name.length > 1 && !listOf("jarvis", "sara", "friday", "venom", "sir", "boss", "user", "nothing", "what", "who", "back", "later").contains(name.lowercase(Locale.ROOT))) {
                    preferences.userName = name
                    repository.deleteMemoryByKey("user_name")
                    repository.saveMemory(
                        rawText = "User's name is $name",
                        category = MemoryEntity.CATEGORY_PERSONAL,
                        key = "user_name",
                        value = name
                    )
                    logI("Learned user's name: $name")
                }
            }

            // 5. DAILY ROUTINES (Wake Up, Sleep, Gym, Work, General)
            val wakeUpMatch = Regex("(?i).*\\b(?:i\\s+wake\\s+up\\s+at|i\\s+get\\s+up\\s+at|my\\s+wake\\s+up\\s+time\\s+is)\\s+([0-9:apmAPM\\s]+?)(?:\\s+(?:in\\s+the\\s+morning|everyday|daily|am))?[.,!]?$").find(clean)
                ?: Regex("(?i).*\\bmain\\s+subah\\s+([0-9:apmAPM\\s]+?)(?:\\s+baje)?\\s+uthta\\s+hoon.*").find(clean)
            if (wakeUpMatch != null) {
                val time = wakeUpMatch.groupValues[1].trim()
                repository.deleteMemoryByKey("routine_wake_up")
                repository.saveMemory(
                    rawText = "User wakes up at $time",
                    category = MemoryEntity.CATEGORY_ROUTINES,
                    key = "routine_wake_up",
                    value = time
                )
                logI("Learned wake up routine: $time")
            }

            val sleepMatch = Regex("(?i).*\\b(?:i\\s+sleep\\s+at|i\\s+go\\s+to\\s+bed\\s+at|i\\s+go\\s+to\\s+sleep\\s+at|my\\s+sleeping\\s+time\\s+is|bedtime\\s+is)\\s+([0-9:apmAPM\\s]+?)(?:\\s+(?:at\\s+night|everyday|daily|pm))?[.,!]?$").find(clean)
                ?: Regex("(?i).*\\bmain\\s+raat\\s+ko\\s+([0-9:apmAPM\\s]+?)(?:\\s+baje)?\\s+sota\\s+hoon.*").find(clean)
            if (sleepMatch != null) {
                val time = sleepMatch.groupValues[1].trim()
                repository.deleteMemoryByKey("routine_sleep")
                repository.saveMemory(
                    rawText = "User sleeps at $time",
                    category = MemoryEntity.CATEGORY_ROUTINES,
                    key = "routine_sleep",
                    value = time
                )
                logI("Learned sleep routine: $time")
            }

            val gymMatch = Regex("(?i).*\\b(?:i\\s+go\\s+to\\s+gym\\s+at|gym\\s+time\\s+is|workout\\s+at)\\s+([0-9:apmAPM\\s]+?)(?:\\s+(?:everyday|daily|pm|am))?[.,!]?$").find(clean)
                ?: Regex("(?i).*\\bmain\\s+gym\\s+([0-9:apmAPM\\s]+?)(?:\\s+baje)?\\s+jata\\s+hoon.*").find(clean)
            if (gymMatch != null) {
                val time = gymMatch.groupValues[1].trim()
                repository.deleteMemoryByKey("routine_gym")
                repository.saveMemory(
                    rawText = "User goes to gym at $time",
                    category = MemoryEntity.CATEGORY_ROUTINES,
                    key = "routine_gym",
                    value = time
                )
                logI("Learned gym routine: $time")
            }

            val workMatch = Regex("(?i).*\\b(?:i\\s+go\\s+to\\s+(?:office|work)\\s+at|(?:office|work)\\s+time\\s+is|work\\s+starts\\s+at)\\s+([0-9:apmAPM\\s]+?)(?:\\s+(?:daily|everyday|am))?[.,!]?$").find(clean)
            if (workMatch != null) {
                val time = workMatch.groupValues[1].trim()
                repository.deleteMemoryByKey("routine_work")
                repository.saveMemory(
                    rawText = "User goes to work/office at $time",
                    category = MemoryEntity.CATEGORY_ROUTINES,
                    key = "routine_work",
                    value = time
                )
                logI("Learned work routine: $time")
            }

            val generalRoutineMatch = Regex("(?i).*\\b(?:my\\s+(?:daily\\s+)?routine\\s+is|mera\\s+(?:daily\\s+)?routine\\s+(?:hai|ye\\s+hai))\\s*[:\\-]?\\s*(.+)$").find(clean)
            if (generalRoutineMatch != null) {
                val routineText = generalRoutineMatch.groupValues[1].trim()
                if (routineText.isNotBlank() && routineText.length > 5) {
                    preferences.dailyRoutine = routineText
                    repository.deleteMemoryByKey("routine_daily")
                    repository.saveMemory(
                        rawText = "Daily Routine: $routineText",
                        category = MemoryEntity.CATEGORY_ROUTINES,
                        key = "routine_daily",
                        value = routineText
                    )
                    logI("Learned general daily routine: $routineText")
                }
            }

            // 6. FAVORITE SONG
            val favSongMatch = Regex("(?i).*\\b(?:my\\s+favou?rite\\s+song\\s+is|i\\s+love\\s+(?:the\\s+)?song|i\\s+really\\s+like\\s+(?:the\\s+)?song)\\s+([a-zA-Z0-9\\s]+?)(?:\\s+(?:very\\s+much|a\\s+lot|too))?[.,!]?$").find(clean)
                ?: Regex("(?i).*\\b([a-zA-Z0-9\\s]+?)\\s+mera\\s+favou?rite\\s+(?:gana|song)\\s+hai.*").find(clean)
            if (favSongMatch != null) {
                val song = favSongMatch.groupValues[1].trim()
                    .replace(Regex("(?i)\\s+(song|gana|track)$"), "").trim()
                if (song.isNotBlank() && song.length > 2 && !listOf("it", "this", "that", "something").contains(song.lowercase(Locale.ROOT))) {
                    preferences.favoriteSong = song
                    repository.deleteMemoryByKey("favorite_song")
                    repository.saveMemory(
                        rawText = "User's favorite song is $song",
                        category = MemoryEntity.CATEGORY_PREFERENCES,
                        key = "favorite_song",
                        value = song
                    )
                    logI("Learned user's favorite song from conversation: $song")
                }
            }

            // 7. FAVORITE APP
            val favAppMatch = Regex("(?i).*\\b(?:my\\s+favou?rite\\s+app\\s+is\\s+([a-zA-Z0-9\\s]+?)|(?:i\\s+prefer\\s+using|i\\s+mostly\\s+use)\\s+([a-zA-Z0-9\\s]+?)\\s+app)[.,!]?$").find(clean)
            if (favAppMatch != null) {
                val rawApp = (favAppMatch.groupValues[1].ifBlank { favAppMatch.groupValues[2] }).trim()
                val app = rawApp.replace(Regex("(?i)\\s+(for\\s+.*|to\\s+.*|app)$"), "").trim()
                if (app.isNotBlank() && app.length > 2 && !listOf("it", "this", "that").contains(app.lowercase(Locale.ROOT))) {
                    preferences.favoriteApp = app
                    repository.deleteMemoryByKey("favorite_app")
                    repository.saveMemory(
                        rawText = "User's favorite app is $app",
                        category = MemoryEntity.CATEGORY_PREFERENCES,
                        key = "favorite_app",
                        value = app
                    )
                    logI("Learned user's favorite app from conversation: $app")
                }
            }

            // 8. FOOD PREFERENCES
            val foodMatch = Regex("(?i).*\\b(?:i\\s+love\\s+eating\\s+|my\\s+favou?rite\\s+food\\s+is\\s+)([a-zA-Z0-9\\s]+?)[.,!]?$").find(clean)
            if (foodMatch != null) {
                val food = foodMatch.groupValues[1].trim()
                if (food.isNotBlank() && food.length > 2 && !listOf("you", "it", "this", "that", "music", "song").contains(food.lowercase(Locale.ROOT))) {
                    repository.saveMemory(
                        rawText = "Favorite food / likes eating $food",
                        category = MemoryEntity.CATEGORY_PREFERENCES,
                        key = "food_$food",
                        value = food
                    )
                    logI("Learned food preference from conversation: $food")
                }
            }

            // 9. PERSONAL RELATIONSHIPS / CONTACTS
            val contactMatch = Regex("(?i).*\\b([a-zA-Z0-9]+)\\s+is\\s+my\\s+(brother|sister|friend|best\\s+friend|mom|dad|father|mother|cousin|boss)[.,!]?$").find(clean)
            if (contactMatch != null) {
                val name = contactMatch.groupValues[1].trim()
                val relation = contactMatch.groupValues[2].trim()
                if (name.isNotBlank() && name.length > 1 && !listOf("who", "he", "she", "this", "that").contains(name.lowercase(Locale.ROOT))) {
                    repository.saveMemory(
                        rawText = "$name is user's $relation",
                        category = MemoryEntity.CATEGORY_CONTACTS,
                        key = "relation_$name",
                        value = relation,
                        ruleType = MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE,
                        targetKey = relation.lowercase(Locale.ROOT),
                        preferredValue = name
                    )
                    contactPreferenceCache[relation.lowercase(Locale.ROOT)] = name
                    logI("Learned personal contact relationship: $name ($relation)")
                }
            }
        }
    }

    suspend fun getSystemPromptContext(): String {
        val now = System.currentTimeMillis()
        try { repository.deleteExpiredMemories(now) } catch (_: Exception) {}
        val all = repository.getAllMemories().filter {
            !it.isExpired(now) && it.category != MemoryEntity.CATEGORY_SESSION_BRIDGE
        }
        val favSong = resolveSongQuery("my favorite song")
        val preferredMusicApp = resolvePreferredMediaApp() ?: "YouTube"
        val resolvedUserTitle = com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(
            preferences.personality,
            preferences.userName
        )
        val sb = StringBuilder("\n[USER PERSONAL PROFILE & MEMORY CORE - HIGH PRIORITY]:\n")
        sb.append("- User's Preferred Name / Title: ${preferences.userName.ifBlank { resolvedUserTitle }}\n")
        sb.append("- Active Persona Addressing Title: $resolvedUserTitle\n")
        sb.append("- User's Birthday: ${preferences.userBirthday.ifBlank { "Not specified yet" }}\n")
        sb.append("- User's Known Favorite Song: ${favSong.ifBlank { "Not saved yet" }}\n")
        sb.append("- User's Preferred Music / Song App: $preferredMusicApp\n")
        sb.append("- User's Favorite General App: ${preferences.favoriteApp.ifBlank { preferredMusicApp }}\n")
        sb.append("- Assistant Speaking Volume Level: ${preferences.assistantVoiceVolumePercent}%\n")
        if (preferences.userLocation.isNotBlank()) {
            sb.append("- User's Home Location: ${preferences.userLocation}\n")
        }
        if (preferences.userAge.isNotBlank()) {
            sb.append("- User's Age: ${preferences.userAge} years old\n")
        }
        if (preferences.dailyRoutine.isNotBlank()) {
            sb.append("- User's Daily Routine: ${preferences.dailyRoutine}\n")
        }

        // Active Deterministic Rules (Contact Preferences & Custom App Preferences)
        val activeRules = all.filter {
            it.ruleType == MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE ||
                it.ruleType == MemoryEntity.RULE_TYPE_APP_PREFERENCE
        }
        if (activeRules.isNotEmpty() || preferredMusicApp != "YouTube") {
            val activeBotName = com.jarvis.assistant.data.model.GeminiConstants.getDisplayNameForPersona(preferences.personality)
            sb.append("\n[ACTIVE DETERMINISTIC EXECUTION RULES (STRICTLY ENFORCED)]:\n")
            if (preferredMusicApp != "YouTube") {
                sb.append("- [APP_PREFERENCE] User commanded to play songs/music on '$preferredMusicApp' instead of YouTube. Whenever playing a song, $activeBotName automatically launches and plays it inside '$preferredMusicApp'!\n")
            }
            activeRules.forEach { rule ->
                sb.append("- (ID: ${rule.id}) [${rule.ruleType}] Target '${rule.targetKey}' -> Always use '${rule.preferredValue}' (${rule.rawText})\n")
            }
        }

        // Upcoming temporal events & Follow-up plans
        val upcoming = all.filter {
            it.temporalType == MemoryEntity.TEMPORAL_UPCOMING ||
                (it.ruleType == MemoryEntity.RULE_TYPE_FOLLOW_UP_PLAN && !it.isResolved)
        }
        if (upcoming.isNotEmpty()) {
            sb.append("\n[UPCOMING EVENTS, PLANS & PROACTIVE FOLLOW-UPS]:\n")
            upcoming.take(10).forEach { item ->
                val timeNote = if (!item.resolvedTime.isNullOrBlank()) " (Scheduled/Follow-up: ${item.resolvedTime})" else ""
                sb.append("- (ID: ${item.id}) ${item.rawText}$timeNote\n")
            }
        }

        // User-Taught Task Examples & Learned Skills (Voice + Touch Demonstration)
        val learnedSkills = all.filter { it.category == MemoryEntity.CATEGORY_SKILLS }
        if (learnedSkills.isNotEmpty()) {
            sb.append("\n[USER-TAUGHT TASK EXAMPLES & SKILLS (LEARNED BY DEMONSTRATION - HIGHEST PRIORITY)]:\n")
            sb.append("The user personally taught you how to perform the following tasks using Voice + Touch demonstration. Whenever the user gives a command matching or similar to any of these tasks, YOU MUST FOLLOW THESE EXACT TAUGHT STEPS using your screen control tools (`open_app`, `click_ui_element`, `type_text`, `scroll_screen`, `press_key`, `task_completed`), dynamically replacing any target contact/item/text if the user specifies a different name:\n")
            learnedSkills.take(20).forEachIndexed { index, skill ->
                sb.append("\n--- Learned Example #${index + 1} (ID: ${skill.id}) ---\n${skill.rawText}\n")
            }
        }

        // Active preferences & facts
        val otherMemories = all.filter {
            it.temporalType != MemoryEntity.TEMPORAL_UPCOMING &&
                it.category != MemoryEntity.CATEGORY_SKILLS &&
                it.ruleType == MemoryEntity.RULE_TYPE_FACT
        }
        if (otherMemories.isNotEmpty()) {
            sb.append("\n[SAVED USER FACTS & PREFERENCES]:\n")
            otherMemories.take(25).forEach { mem ->
                val ttlTag = if (mem.expiresAt != null) " [Mood/Temp]" else ""
                sb.append("- (ID: ${mem.id}) [${mem.category}]$ttlTag ${mem.rawText}\n")
            }
        }
        sb.append("(Use these personal facts and rules naturally. When the user asks to save a rule, edit a memory, or delete/forget a memory, call `save_memory_rule`, `edit_memory`, or `delete_memory` immediately.)\n")

        // Cross-session episodic continuity (top 2 bridges from last 48 hours)
        val bridgeMgr = sessionBridgeManager ?: SessionBridgeManager(repository)
        val bridgesCtx = bridgeMgr.loadRecentBridgesContext(now)
        if (bridgesCtx.isNotBlank()) {
            sb.append(bridgesCtx)
        }

        scheduleManager?.let {
            sb.append(it.buildPromptScheduleContext())
        }
        notificationManager?.let {
            sb.append(it.buildPromptNotificationContext())
        }

        return sb.toString()
    }
}
