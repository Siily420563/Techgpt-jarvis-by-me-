package com.jarvis.assistant.agents.core

/**
 * Lightweight, zero-overhead inter-agent data contracts shared across:
 *  - AgentOrchestrator (Master Traffic Controller)
 *  - TaskPlannerAgent
 *  - UiControllerAgent
 *  - SystemToolExecutorAgent
 *  - MemoryLibrarianAgent
 *  - ContextSynthesizerAgent
 */

enum class AgentRole {
    ORCHESTRATOR,
    TASK_PLANNER,
    UI_CONTROLLER,
    SYSTEM_EXECUTOR,
    MEMORY_LIBRARIAN,
    CONTEXT_SYNTHESIZER
}

enum class ExecutionRoute {
    DIRECT_FAST_PATH,
    AUTONOMOUS_PLANNER,
    SYSTEM_TOOL,
    MEMORY_OPERATION
}

enum class StepActionType {
    OPEN_APP,
    CLICK_UI,
    GESTURE,
    TYPE_TEXT,
    SCROLL,
    PRESS_KEY,
    INSPECT_SCREEN,
    SYSTEM_TOGGLE,
    MEDIA_PLAY,
    CALL,
    MESSAGE,
    OPEN_URL,
    SEARCH_WEB,
    TOGGLE_SCREEN_VISION,
    WAIT_LOADING,
    COMPLETE
}

enum class RiskTier {
    SAFE,
    PREFERENCE_BOUND,
    HIGH_RISK
}

data class PlannedStep(
    val stepIndex: Int,
    val actionType: StepActionType,
    val target: String = "",
    val value: String = "",
    val description: String = "",
    val requiresScreenVision: Boolean = false,
    val safetyTier: RiskTier = RiskTier.SAFE,
    val xNorm: Int? = null,
    val yNorm: Int? = null,
    val submit: Boolean = false,
    val clearExisting: Boolean = false,
    val longPress: Boolean = false
)

data class TaskPlan(
    val goal: String,
    val summary: String = "",
    val estimatedMaxSteps: Int = CircuitBreakerState.DEFAULT_MAX_STEPS,
    val complexity: CircuitBreakerState.TaskComplexity = CircuitBreakerState.TaskComplexity.MEDIUM,
    val requiresScreenVision: Boolean = false,
    val usedTaughtSkill: String? = null,
    val steps: List<PlannedStep> = emptyList()
)

data class StepExecutionResult(
    val stepIndex: Int,
    val success: Boolean,
    val message: String,
    val isNoOp: Boolean = false,
    val isLoading: Boolean = false,
    val requiresDisambiguation: Boolean = false,
    val requiresConfirmation: Boolean = false,
    val candidates: List<String> = emptyList(),
    val screenStateSummary: String = "",
    val treeHashBefore: String = "",
    val treeHashAfter: String = "",
    val frameHashChanged: Boolean = false,
    val recoveryUsed: Boolean = false
)

enum class TaskOutcomeStatus {
    COMPLETED,
    FAILED,
    TRIPPED_CIRCUIT_BREAKER,
    PAUSED_FOR_BARGE_IN,
    AWAITING_CONFIRMATION,
    AWAITING_DISAMBIGUATION,
    CANCELLED
}

enum class BackgroundTaskLifecycle {
    IDLE,
    RUNNING,
    PAUSED,
    TRIPPED,
    AWAITING_CONFIRMATION,
    AWAITING_DISAMBIGUATION,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class ActiveTaskStatus(
    val id: String = "",
    val goal: String = "",
    val currentStep: Int = 0,
    val totalSteps: Int = 0,
    val status: BackgroundTaskLifecycle = BackgroundTaskLifecycle.IDLE,
    val lastUpdate: String = "",
    val updatedAtMs: Long = 0L
) {
    val isActive: Boolean get() = status == BackgroundTaskLifecycle.RUNNING
}

data class OrchestratorTaskResult(
    val success: Boolean,
    val status: TaskOutcomeStatus,
    val goal: String,
    val completedSteps: Int,
    val totalSteps: Int,
    val message: String,
    val spokenBrief: String,
    val currentStateSummary: String = "",
    val requiresUserConfirmation: Boolean = false,
    val requiresDisambiguation: Boolean = false,
    val candidates: List<String> = emptyList(),
    val pausedForBargeIn: Boolean = false,
    val usedAutoVision: Boolean = false,
    val lastTrippedStep: PlannedStep? = null
)

data class ToolExecutionRequest(
    val callId: String,
    val toolName: String,
    val args: Map<String, Any?> = emptyMap(),
    val userUtterance: String = ""
)

data class ToolExecutionResponse(
    val success: Boolean,
    val message: String,
    val payload: Map<String, Any?> = emptyMap(),
    val requiresUserConfirmation: Boolean = false,
    val requiresDisambiguation: Boolean = false,
    val isNoOp: Boolean = false,
    val candidates: List<String> = emptyList(),
    val currentStateSummary: String = ""
)

data class MemoryMatchCandidate(
    val id: Long,
    val rawText: String,
    val category: String,
    val ruleType: String,
    val score: Double = 1.0
)

data class MemoryDeleteOutcome(
    val deleted: Boolean,
    val requiresConfirmation: Boolean = false,
    val matchingCandidates: List<MemoryMatchCandidate> = emptyList(),
    val message: String
)
