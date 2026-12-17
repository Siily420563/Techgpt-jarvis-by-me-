package com.jarvis.assistant.agents.core

/**
 * Strict Circuit Breaker & Step Limit Guard for Autonomous Multi-Step Execution.
 *
 * Guarantees:
 *  - Per-step retry cap: Attempt 1 -> Max 1 Alternative Retry -> Hard Stop (TRIPPED).
 *  - Global step ceiling: Clamps AI-estimated max steps within [1, MAX_HARD_STEP_LIMIT] (12 max).
 *  - Full snapshot support for Voice Barge-In interruption and post-trip resumption.
 */
class CircuitBreakerState(
    requestedMaxSteps: Int = DEFAULT_MAX_STEPS
) {
    companion object {
        const val DEFAULT_MAX_STEPS = 10
        const val MAX_HARD_STEP_LIMIT = 12
        const val MAX_RETRIES_PER_STEP = 1 // Attempt 1 + 1 Retry = 2 attempts total
    }

    enum class Status {
        CLOSED,
        RETRYING,
        TRIPPED,
        PAUSED_BARGE_IN,
        COMPLETED
    }

    enum class BreakerDecision {
        ALLOW_RETRY,
        TRIPPED
    }

    val maxStepsCap: Int = requestedMaxSteps.coerceIn(1, MAX_HARD_STEP_LIMIT)

    @Volatile
    var status: Status = Status.CLOSED
        private set

    @Volatile
    var currentStepIndex: Int = 0
        private set

    @Volatile
    var attemptCountForCurrentStep: Int = 0
        private set

    @Volatile
    var totalStepsExecuted: Int = 0
        private set

    @Volatile
    var trippedReason: String = ""
        private set

    @Volatile
    var lastFailedStep: PlannedStep? = null
        private set

    @Volatile
    var lastScreenSummary: String = ""
        private set

    private val lock = Any()
    private val history = mutableListOf<String>()

    fun canExecuteMoreSteps(): Boolean = synchronized(lock) {
        status != Status.TRIPPED &&
            status != Status.PAUSED_BARGE_IN &&
            status != Status.COMPLETED &&
            totalStepsExecuted < maxStepsCap
    }

    fun beginAttempt(step: PlannedStep): Boolean = synchronized(lock) {
        if (status == Status.TRIPPED || status == Status.PAUSED_BARGE_IN || status == Status.COMPLETED) {
            return false
        }
        if (totalStepsExecuted >= maxStepsCap) {
            tripLocked("Reached maximum step safety limit ($maxStepsCap steps).", step, lastScreenSummary)
            return false
        }
        if (step.stepIndex != currentStepIndex) {
            currentStepIndex = step.stepIndex
            attemptCountForCurrentStep = 0
        }
        if (attemptCountForCurrentStep > MAX_RETRIES_PER_STEP) {
            tripLocked("Step #${step.stepIndex + 1} exceeded maximum retry limit.", step, lastScreenSummary)
            return false
        }
        attemptCountForCurrentStep++
        totalStepsExecuted++
        true
    }

    fun recordStepSuccess(step: PlannedStep, summary: String) = synchronized(lock) {
        history.add("Step ${step.stepIndex + 1} OK: ${step.actionType} '${step.target}' -> $summary")
        if (history.size > 12) history.removeAt(0)
        attemptCountForCurrentStep = 0
        currentStepIndex = step.stepIndex + 1
        lastFailedStep = null
        trippedReason = ""
        lastScreenSummary = summary
        if (status == Status.RETRYING) {
            status = Status.CLOSED
        }
    }

    fun recordStepFailureOrNoOp(
        step: PlannedStep,
        reason: String,
        screenSummary: String = ""
    ): BreakerDecision = synchronized(lock) {
        if (screenSummary.isNotBlank()) {
            lastScreenSummary = screenSummary
        }
        history.add("Step ${step.stepIndex + 1} FAIL(try=$attemptCountForCurrentStep): ${step.actionType} '${step.target}' -> $reason")
        if (history.size > 12) history.removeAt(0)

        // Allow at most 1 alternative retry if within global step budget
        if (attemptCountForCurrentStep <= MAX_RETRIES_PER_STEP && totalStepsExecuted < maxStepsCap) {
            status = Status.RETRYING
            lastFailedStep = step
            return BreakerDecision.ALLOW_RETRY
        }

        tripLocked(reason, step, screenSummary)
        return BreakerDecision.TRIPPED
    }

    private fun tripLocked(reason: String, step: PlannedStep?, screenSummary: String) {
        status = Status.TRIPPED
        trippedReason = reason.ifBlank { "Step could not make progress after retry." }
        lastFailedStep = step
        if (screenSummary.isNotBlank()) {
            lastScreenSummary = screenSummary
        }
    }

    fun pauseForBargeIn(reason: String = "User spoke mid-task") = synchronized(lock) {
        status = Status.PAUSED_BARGE_IN
        trippedReason = reason
    }

    fun markCompleted() = synchronized(lock) {
        status = Status.COMPLETED
    }

    /**
     * Resumes from a TRIPPED or PAUSED_BARGE_IN state.
     * When [skipCurrentStep] is true, advances past the failed/tripped step.
     */
    fun resume(skipCurrentStep: Boolean = false): Int = synchronized(lock) {
        if (skipCurrentStep && lastFailedStep != null) {
            currentStepIndex = lastFailedStep!!.stepIndex + 1
        }
        attemptCountForCurrentStep = 0
        trippedReason = ""
        lastFailedStep = null
        status = Status.CLOSED
        currentStepIndex
    }

    fun getRecentHistory(): List<String> = synchronized(lock) { history.toList() }

    fun buildEscalationBrief(): String = synchronized(lock) {
        val stepDesc = lastFailedStep?.let {
            val label = it.description.ifBlank { "${it.actionType} ${it.target}".trim() }
            "Step ${it.stepIndex + 1} ($label)"
        } ?: "Current step"
        val baseReason = trippedReason.ifBlank { "UI did not change after retry" }
        "$stepDesc ruka hua hai: $baseReason. Batayein skip karoon, dobara try karoon, ya kuch aur karoon?"
    }
}
