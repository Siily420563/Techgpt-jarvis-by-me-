package com.jarvis.assistant.automation.context

import android.util.Log
import java.util.ArrayDeque

/**
 * Stack-based Task Context & Topic-Switch State Machine.
 *
 * Tracks the currently active multi-step task (e.g., drafting a WhatsApp message,
 * searching and opening a document in Google Photos, automating an app screen)
 * and maintains a LIFO stack of paused tasks when the user switches topics mid-conversation.
 *
 * When the user says "achha wapas purane kaam pe aao" / "continue where we left off",
 * or when a side-query completes, SARA knows the exact task, target app/contact,
 * and last completed step without losing context or hallucinating.
 */
class TaskContextStack {

    companion object {
        private const val TAG = "TaskContextStack"
        private const val MAX_STACK_DEPTH = 6
        private const val TASK_EXPIRY_MS = 30 * 60 * 1000L // 30 minutes

        private fun logI(msg: String) {
            try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
        }
    }

    data class TaskFrame(
        val taskId: String,
        val goalDescription: String,
        val targetAppOrContact: String = "",
        val lastExecutedTool: String = "",
        val lastStepSummary: String = "",
        val draftPayload: String = "",
        val updatedAtMs: Long = System.currentTimeMillis()
    )

    private val lock = Any()
    private var activeTask: TaskFrame? = null
    private val pausedStack = ArrayDeque<TaskFrame>()

    /**
     * Starts or updates the currently active multi-step task.
     * If a different multi-step task was already in progress and the new tool represents
     * a distinct workflow, the previous task is automatically pushed onto [pausedStack].
     */
    fun recordTaskStep(
        toolName: String,
        goalDescription: String,
        targetAppOrContact: String = "",
        stepSummary: String = "",
        draftPayload: String = ""
    ) {
        synchronized(lock) {
            pruneExpiredLocked()
            val now = System.currentTimeMillis()
            val current = activeTask

            if (current != null && !isSameTaskDomain(current, toolName, targetAppOrContact)) {
                // Push previous unfinished task onto paused stack before switching
                pushToPausedLocked(current)
                logI("Auto-paused previous task '${current.goalDescription}' on stack for new task '$goalDescription'")
            }

            val mergedTarget = targetAppOrContact.ifBlank { current?.targetAppOrContact ?: "" }
            val mergedDraft = draftPayload.ifBlank { current?.draftPayload ?: "" }
            val mergedGoal = goalDescription.ifBlank { current?.goalDescription ?: toolName }

            activeTask = TaskFrame(
                taskId = current?.taskId ?: "task_$now",
                goalDescription = mergedGoal,
                targetAppOrContact = mergedTarget,
                lastExecutedTool = toolName,
                lastStepSummary = stepSummary,
                draftPayload = mergedDraft,
                updatedAtMs = now
            )
        }
    }

    /**
     * Explicitly pauses the active task when the user asks an unrelated side question
     * (e.g., "achha abhi time kya hua hai?" or "screen pe kya dikh raha hai?").
     */
    fun pauseCurrentForTopicSwitch(reason: String = "User switched topic"): TaskFrame? {
        synchronized(lock) {
            pruneExpiredLocked()
            val current = activeTask ?: return null
            pushToPausedLocked(current.copy(updatedAtMs = System.currentTimeMillis()))
            activeTask = null
            logI("Paused active task '${current.goalDescription}' ($reason). Paused stack size=${pausedStack.size}")
            return current
        }
    }

    /**
     * Marks the current active task as completed and pops the most recent paused task (if any)
     * so SARA can proactively offer to resume it.
     */
    fun completeCurrentTask(summary: String): TaskFrame? {
        synchronized(lock) {
            pruneExpiredLocked()
            logI("Completed active task '${activeTask?.goalDescription}': $summary")
            activeTask = null
            return pausedStack.peekFirst()
        }
    }

    /**
     * Pops the most recent paused task and makes it the active task again.
     */
    fun resumeLastPausedTask(): TaskFrame? {
        synchronized(lock) {
            pruneExpiredLocked()
            val next = if (pausedStack.isNotEmpty()) pausedStack.removeFirst() else activeTask
            if (next != null) {
                activeTask = next.copy(updatedAtMs = System.currentTimeMillis())
                logI("Resumed task '${next.goalDescription}' (lastStep='${next.lastStepSummary}')")
            }
            return activeTask
        }
    }

    fun getActiveOrTopPausedTask(): TaskFrame? {
        synchronized(lock) {
            pruneExpiredLocked()
            return activeTask ?: pausedStack.peekFirst()
        }
    }

    fun buildPromptContext(): String {
        synchronized(lock) {
            pruneExpiredLocked()
            if (activeTask == null && pausedStack.isEmpty()) return ""

            val sb = StringBuilder("\n[ACTIVE & PAUSED TASK CONTEXT STACK (TOPIC-SWITCH AWARENESS)]:\n")
            activeTask?.let { cur ->
                sb.append("- CURRENT ACTIVE TASK: ${cur.goalDescription}")
                if (cur.targetAppOrContact.isNotBlank()) sb.append(" | Target: ${cur.targetAppOrContact}")
                if (cur.lastStepSummary.isNotBlank()) sb.append(" | Last Step: ${cur.lastStepSummary}")
                if (cur.draftPayload.isNotBlank()) sb.append(" | Draft/Input: '${cur.draftPayload}'")
                sb.append("\n")
            }
            if (pausedStack.isNotEmpty()) {
                sb.append("- PAUSED TASKS ON STACK (Ready to resume when user says 'wapas purane kaam pe aao' / 'continue previous task'):\n")
                pausedStack.forEachIndexed { idx, frame ->
                    sb.append("  ${idx + 1}. ${frame.goalDescription}")
                    if (frame.targetAppOrContact.isNotBlank()) sb.append(" (Target: ${frame.targetAppOrContact})")
                    if (frame.lastStepSummary.isNotBlank()) sb.append(" — Paused after: ${frame.lastStepSummary}")
                    sb.append("\n")
                }
            }
            sb.append("(If the user switches topic mid-task, answer their new question smoothly without forgetting the paused task above. When they ask to return to the previous task, call `resume_previous_task()` or continue directly from the exact last step!)\n")
            return sb.toString()
        }
    }

    private fun isSameTaskDomain(
        current: TaskFrame,
        newTool: String,
        newTarget: String
    ): Boolean {
        val uiTools = setOf("open_app", "click_ui_element", "type_text", "scroll_screen", "press_key", "inspect_screen")
        if (current.lastExecutedTool in uiTools && newTool in uiTools) {
            if (newTarget.isBlank() || current.targetAppOrContact.isBlank() ||
                current.targetAppOrContact.equals(newTarget, ignoreCase = true)
            ) {
                return true
            }
        }
        if (newTarget.isNotBlank() && current.targetAppOrContact.equals(newTarget, ignoreCase = true)) {
            return true
        }
        return false
    }

    private fun pushToPausedLocked(frame: TaskFrame) {
        pausedStack.removeAll { it.goalDescription.equals(frame.goalDescription, ignoreCase = true) }
        pausedStack.addFirst(frame)
        while (pausedStack.size > MAX_STACK_DEPTH) {
            pausedStack.removeLast()
        }
    }

    private fun pruneExpiredLocked() {
        val now = System.currentTimeMillis()
        activeTask?.let {
            if (now - it.updatedAtMs > TASK_EXPIRY_MS) {
                activeTask = null
            }
        }
        val iterator = pausedStack.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().updatedAtMs > TASK_EXPIRY_MS) {
                iterator.remove()
            }
        }
    }
}
