package com.jarvis.assistant.data.memory

import android.util.Log
import com.jarvis.assistant.automation.context.TaskContextStack
import com.jarvis.assistant.data.model.ChatTurn

/**
 * Cross-Session Episodic Continuity Manager (Session Bridges).
 *
 * Lifecycle:
 *  - Generates concise 2-3 sentence Session Bridges automatically on:
 *      1. `enterStandby`
 *      2. `fullStop` / `onDestroy`
 *      3. Right before the 9-minute Gemini Live session renewal
 *  - On a fresh session start (or renewal), loads the **2 most recent Session Bridges from
 *    the last 48 hours** so the assistant retains seamless episodic awareness across sessions.
 *  - Users can view and clear Session Bridges anytime from Settings or Memory Core.
 */
class SessionBridgeManager(
    private val repository: MemoryRepository,
    private val taskContextStack: TaskContextStack? = null
) {
    companion object {
        private const val TAG = "SessionBridgeManager"
        const val BRIDGE_WINDOW_MILLIS = 48L * 60L * 60L * 1000L // 48 hours
        const val MAX_LOADED_BRIDGES = 2
        const val MAX_STORED_BRIDGES = 20

        const val TRIGGER_STANDBY = "standby"
        const val TRIGGER_SHUTDOWN = "shutdown"
        const val TRIGGER_RENEWAL = "session_renewal"

        private fun logI(msg: String) {
            try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
        }
    }

    suspend fun generateAndSaveBridge(
        trigger: String,
        recentTurns: List<ChatTurn>,
        activePersona: String = "Jarvis",
        nowMillis: Long = System.currentTimeMillis()
    ): MemoryEntity? {
        val pausedOrActiveTask = taskContextStack?.getActiveOrTopPausedTask()
        if (recentTurns.isEmpty() && pausedOrActiveTask == null) {
            return null
        }

        val summaryText = buildBridgeSummary(trigger, recentTurns, pausedOrActiveTask, activePersona)
        if (summaryText.isBlank()) return null

        val key = "bridge_$nowMillis"
        val resolvedLabel = when (trigger) {
            TRIGGER_STANDBY -> "Saved before Standby"
            TRIGGER_RENEWAL -> "Saved before 9-min Session Renewal"
            TRIGGER_SHUTDOWN -> "Saved on Session End"
            else -> "Session Continuity Snapshot"
        }

        val id = repository.saveMemory(
            rawText = summaryText,
            category = MemoryEntity.CATEGORY_SESSION_BRIDGE,
            key = key,
            value = summaryText,
            temporalType = MemoryEntity.TEMPORAL_PAST,
            resolvedTime = resolvedLabel,
            ruleType = MemoryEntity.RULE_TYPE_FACT,
            confidence = 0.95f
        )

        trimOldBridges()
        logI("Generated Session Bridge (id=$id, trigger=$trigger)")
        return repository.getMemoryById(id)
    }

    fun buildBridgeSummary(
        trigger: String,
        recentTurns: List<ChatTurn>,
        pausedTask: TaskContextStack.TaskFrame?,
        activePersona: String
    ): String {
        val sb = StringBuilder()
        sb.append("[$activePersona • $trigger] ")

        val tailTurns = recentTurns.takeLast(3)
        if (tailTurns.isNotEmpty()) {
            val topics = tailTurns.joinToString(" | ") { turn ->
                val u = turn.userTranscript.trim().take(70)
                val a = turn.jarvisResponse.trim().take(80)
                "User: \"$u\" -> Assistant: \"$a\""
            }
            sb.append("Recent context: ").append(topics).append(". ")
        }

        if (pausedTask != null) {
            val stepInfo = pausedTask.lastStepSummary.ifBlank { pausedTask.lastExecutedTool.ifBlank { "in progress" } }
            val targetInfo = pausedTask.targetAppOrContact.ifBlank { "device" }
            sb.append("Task state: \"${pausedTask.goalDescription}\" ($stepInfo, target: $targetInfo).")
        }

        return sb.toString().trim()
    }

    /**
     * Loads up to [MAX_LOADED_BRIDGES] (2) most recent Session Bridges within the last 48 hours.
     */
    suspend fun getRecentBridges(nowMillis: Long = System.currentTimeMillis()): List<MemoryEntity> {
        val minTs = nowMillis - BRIDGE_WINDOW_MILLIS
        return repository.getRecentByCategory(
            category = MemoryEntity.CATEGORY_SESSION_BRIDGE,
            minTimestamp = minTs,
            limit = MAX_LOADED_BRIDGES
        )
    }

    suspend fun loadRecentBridgesContext(nowMillis: Long = System.currentTimeMillis()): String {
        val bridges = getRecentBridges(nowMillis)
        if (bridges.isEmpty()) return ""
        return buildString {
            append("\n[RECENT SESSION BRIDGES (LAST 48 HOURS - SEAMLESS CONTINUITY)]:\n")
            bridges.forEachIndexed { idx, bridge ->
                append("${idx + 1}. (${bridge.formattedDate}) ${bridge.rawText}\n")
            }
        }
    }

    suspend fun clearSessionBridges(): Int {
        val removed = repository.deleteByCategory(MemoryEntity.CATEGORY_SESSION_BRIDGE)
        logI("Cleared $removed Session Bridge record(s)")
        return removed
    }

    suspend fun getBridgeCount(): Int {
        return repository.countByCategory(MemoryEntity.CATEGORY_SESSION_BRIDGE)
    }

    private suspend fun trimOldBridges() {
        val allBridges = repository.getMemoriesByCategory(MemoryEntity.CATEGORY_SESSION_BRIDGE)
        if (allBridges.size > MAX_STORED_BRIDGES) {
            val staleIds = allBridges.drop(MAX_STORED_BRIDGES).map { it.id }
            repository.deleteMemoriesByIds(staleIds)
        }
    }
}
