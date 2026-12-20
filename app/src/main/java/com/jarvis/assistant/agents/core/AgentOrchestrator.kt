package com.jarvis.assistant.agents.core

import android.util.Log
import com.jarvis.assistant.automation.command.CommandParser
import com.jarvis.assistant.automation.command.HinglishNormalizer
import com.jarvis.assistant.automation.command.JarvisCommand
import com.jarvis.assistant.automation.context.TaskContextStack
import com.jarvis.assistant.automation.safety.ExecutionSafetyGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Master Traffic Controller + Circuit Breaker + Hybrid Router for JARVIS.
 *
 * Responsibilities:
 *  1. Hybrid fast-path routing: single-step intents execute deterministically in <10ms
 *     without LLM planner overhead; complex/indirect goals delegate to TaskPlannerAgent.
 *  2. Enforces 3-tier ExecutionSafetyGate on every tool call and planned UI step.
 *  3. Runs multi-step loops silently under CircuitBreakerState (max 1 retry/step, max 10-12 steps).
 *  4. Automatically turns whole-screen Vision ON when needed and OFF after completion
 *     (unless persistent continuous proactive vision mode is active).
 *  5. Supports instant voice barge-in interruption and TaskContextStack resumption.
 */
class AgentOrchestrator(
    private val taskContextStack: TaskContextStack = TaskContextStack(),
    private val plannerDelegate: PlannerDelegate = PlannerDelegate { goal, _, _ ->
        TaskPlan(
            goal = goal,
            summary = goal,
            estimatedMaxSteps = 1,
            requiresScreenVision = false,
            steps = emptyList()
        )
    },
    private val uiStepDelegate: UiStepDelegate = UiStepDelegate { step, _ ->
        StepExecutionResult(
            stepIndex = step.stepIndex,
            success = false,
            message = "UI worker not attached yet for step ${step.actionType}.",
            isNoOp = true
        )
    },
    private val systemToolDelegate: SystemToolDelegate = SystemToolDelegate { req ->
        ToolExecutionResponse(
            success = false,
            message = "System tool worker not attached yet for ${req.toolName}."
        )
    },
    private val memoryDelegate: MemoryDelegate = NoOpMemoryDelegate,
    private val autoVisionDelegate: AutoVisionDelegate = NoOpAutoVisionDelegate,
    private val synthesizerDelegate: SynthesizerDelegate = DefaultDeterministicSynthesizer,
    private val commandFastPathExecutor: suspend (JarvisCommand, String) -> String = { cmd, _ ->
        "Fast-path command ready: ${cmd::class.simpleName}"
    },
    private val backgroundTaskScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private var backgroundTaskUpdateListener: (suspend (OrchestratorTaskResult) -> Unit)? = null
) {
    fun interface PlannerDelegate {
        suspend fun buildPlan(
            goal: String,
            taughtSkillsPrompt: String,
            currentScreenSummary: String
        ): TaskPlan
    }

    fun interface UiStepDelegate {
        suspend fun executeStep(step: PlannedStep, attemptNumber: Int): StepExecutionResult
    }

    fun interface SystemToolDelegate {
        suspend fun executeTool(request: ToolExecutionRequest): ToolExecutionResponse
    }

    interface MemoryDelegate {
        suspend fun findRelevantSkillsAndRules(goal: String): String
        suspend fun recallPersonaContext(query: String): String
        suspend fun saveUserTaughtRuleIfDetected(utterance: String): String?
        suspend fun deleteMemoriesSafe(query: String, confirmed: Boolean): MemoryDeleteOutcome
    }

    interface AutoVisionDelegate {
        fun isScreenVisionActive(): Boolean
        fun isContinuousProactiveMode(): Boolean
        suspend fun ensureScreenVisionOn(reason: String): Boolean
        suspend fun turnOffAutoScreenVisionIfTemporary()
        suspend fun forceTurnOffScreenVision() {
            turnOffAutoScreenVisionIfTemporary()
        }
    }

    fun interface SynthesizerDelegate {
        fun synthesize(
            goal: String,
            status: TaskOutcomeStatus,
            completedSteps: Int,
            totalSteps: Int,
            rawDetail: String,
            candidates: List<String>
        ): String
    }

    companion object {
        private const val TAG = "AgentOrchestrator"

        private val STATUS_QUERY_PHRASES = listOf(
            "kaam kahan tak pahuncha",
            "kahan tak pahuncha",
            "hua kya",
            "kitna hua",
            "task status",
            "status batao",
            "status kya hai",
            "progress batao",
            "task progress",
            "kya chal raha hai"
        )

        private val CANCEL_TASK_PHRASES = listOf(
            "ruk ja",
            "ruko",
            "band kar",
            "band karo",
            "roko",
            "cancel",
            "stop task",
            "task stop",
            "task band",
            "task cancel",
            "chhod do"
        )

        fun isStatusQueryIntent(rawText: String): Boolean {
            val normalized = HinglishNormalizer.normalizeForCommand(rawText).lowercase(Locale.ROOT)
            if (normalized.isBlank()) return false
            return STATUS_QUERY_PHRASES.any { normalized.contains(it) }
        }

        fun isCancelTaskIntent(rawText: String): Boolean {
            val normalized = HinglishNormalizer.normalizeForCommand(rawText).lowercase(Locale.ROOT)
            if (normalized.isBlank()) return false
            return CANCEL_TASK_PHRASES.any { normalized.contains(it) }
        }
    }

    private object NoOpMemoryDelegate : MemoryDelegate {
        override suspend fun findRelevantSkillsAndRules(goal: String): String = ""
        override suspend fun recallPersonaContext(query: String): String = ""
        override suspend fun saveUserTaughtRuleIfDetected(utterance: String): String? = null
        override suspend fun deleteMemoriesSafe(query: String, confirmed: Boolean): MemoryDeleteOutcome =
            MemoryDeleteOutcome(deleted = false, message = "Memory worker not attached.")
    }

    private object NoOpAutoVisionDelegate : AutoVisionDelegate {
        override fun isScreenVisionActive(): Boolean = false
        override fun isContinuousProactiveMode(): Boolean = false
        override suspend fun ensureScreenVisionOn(reason: String): Boolean = false
        override suspend fun turnOffAutoScreenVisionIfTemporary() = Unit
    }

    object DefaultDeterministicSynthesizer : SynthesizerDelegate {
        override fun synthesize(
            goal: String,
            status: TaskOutcomeStatus,
            completedSteps: Int,
            totalSteps: Int,
            rawDetail: String,
            candidates: List<String>
        ): String {
            return when (status) {
                TaskOutcomeStatus.COMPLETED -> rawDetail.ifBlank { "Task completed ($completedSteps steps)." }
                TaskOutcomeStatus.AWAITING_CONFIRMATION -> rawDetail.ifBlank { "Confirmation required before proceeding." }
                TaskOutcomeStatus.AWAITING_DISAMBIGUATION -> {
                    if (candidates.isNotEmpty()) {
                        "Multiple options found: ${candidates.joinToString(", ")}. Kaunsa select karoon?"
                    } else {
                        rawDetail.ifBlank { "Multiple matches found. Please specify which one." }
                    }
                }
                TaskOutcomeStatus.TRIPPED_CIRCUIT_BREAKER -> rawDetail.ifBlank {
                    "Task step ruk gaya hai ($completedSteps/$totalSteps complete). Skip karoon ya dubara try karoon?"
                }
                TaskOutcomeStatus.PAUSED_FOR_BARGE_IN -> "Paused as requested ($completedSteps/$totalSteps steps done)."
                TaskOutcomeStatus.FAILED -> rawDetail.ifBlank { "Could not complete task." }
                TaskOutcomeStatus.CANCELLED -> "Task cancelled."
            }
        }
    }

    private data class PausedTaskPlanSnapshot(
        val plan: TaskPlan,
        val breaker: CircuitBreakerState,
        val nextStepIndex: Int,
        val autoVisionEnabledForTask: Boolean
    )

    private val lock = Any()
    private val activeTaskGeneration = AtomicLong(0L)
    private var activeTaskJob: Job? = null
    private var activeSnapshot: PausedTaskPlanSnapshot? = null
    private var lastPausedOrTrippedSnapshot: PausedTaskPlanSnapshot? = null
    private val _activeTaskStatus = MutableStateFlow(ActiveTaskStatus())
    val activeTaskStatus: StateFlow<ActiveTaskStatus> = _activeTaskStatus.asStateFlow()

    fun setBackgroundTaskUpdateListener(listener: (suspend (OrchestratorTaskResult) -> Unit)?) {
        backgroundTaskUpdateListener = listener
    }

    private fun logI(msg: String) {
        try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
    }

    private fun logW(msg: String) {
        try { Log.w(TAG, msg) } catch (_: RuntimeException) {}
    }

    fun isTaskRunning(): Boolean = synchronized(lock) {
        activeTaskJob?.isActive == true || _activeTaskStatus.value.isActive
    }

    fun hasPausedOrTrippedTask(): Boolean = synchronized(lock) { lastPausedOrTrippedSnapshot != null }

    fun getActiveTaskStatusBrief(): String {
        val status = _activeTaskStatus.value
        return when (status.status) {
            BackgroundTaskLifecycle.IDLE -> "Abhi koi background task nahi chal raha hai."
            BackgroundTaskLifecycle.RUNNING -> {
                val progress = if (status.totalSteps > 0) "step ${status.currentStep}/${status.totalSteps}" else "planning"
                val detail = status.lastUpdate.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
                "Background task '${status.goal}' abhi $progress par hai$detail."
            }
            BackgroundTaskLifecycle.PAUSED -> "Task '${status.goal}' paused hai (${status.currentStep}/${status.totalSteps}). Resume ya cancel karne ko bol sakte ho."
            BackgroundTaskLifecycle.TRIPPED -> "Task '${status.goal}' step ${status.currentStep}/${status.totalSteps} par ruka hua hai: ${status.lastUpdate}"
            BackgroundTaskLifecycle.AWAITING_CONFIRMATION -> "Task '${status.goal}' aapki confirmation ka wait kar raha hai: ${status.lastUpdate}"
            BackgroundTaskLifecycle.AWAITING_DISAMBIGUATION -> "Task '${status.goal}' ke liye option choose karna hai: ${status.lastUpdate}"
            BackgroundTaskLifecycle.COMPLETED -> "Pichhla task '${status.goal}' complete ho gaya hai: ${status.lastUpdate}"
            BackgroundTaskLifecycle.FAILED -> "Task '${status.goal}' complete nahi ho paya: ${status.lastUpdate}"
            BackgroundTaskLifecycle.CANCELLED -> "Task '${status.goal}' cancel kar diya gaya tha."
        }
    }

    private fun updateTaskStatus(
        taskId: String = _activeTaskStatus.value.id,
        goal: String = _activeTaskStatus.value.goal,
        currentStep: Int = _activeTaskStatus.value.currentStep,
        totalSteps: Int = _activeTaskStatus.value.totalSteps,
        status: BackgroundTaskLifecycle,
        lastUpdate: String
    ) {
        _activeTaskStatus.value = ActiveTaskStatus(
            id = taskId,
            goal = goal,
            currentStep = currentStep,
            totalSteps = totalSteps,
            status = status,
            lastUpdate = lastUpdate,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    /**
     * Launches a multi-step goal inside the non-blocking [backgroundTaskScope] and returns
     * an immediate STARTED response so Gemini Live audio never stalls.
     * Enforces one active background task at a time.
     */
    fun startBackgroundGoal(
        goal: String,
        recentUserSpeech: String = "",
        currentScreenSummary: String = ""
    ): ToolExecutionResponse {
        val cleanGoal = HinglishNormalizer.normalizeForCommand(goal)
        if (cleanGoal.isBlank()) {
            return ToolExecutionResponse(
                success = false,
                message = "No actionable goal provided."
            )
        }

        val currentStatus = _activeTaskStatus.value
        val existingRunning = synchronized(lock) { activeTaskJob?.isActive == true }
        if (existingRunning || currentStatus.isActive) {
            val activeGoal = currentStatus.goal.ifBlank { "current task" }
            val progress = if (currentStatus.totalSteps > 0) " (${currentStatus.currentStep}/${currentStatus.totalSteps})" else ""
            return ToolExecutionResponse(
                success = false,
                message = "Abhi '$activeGoal'$progress background mein chal raha hai. Pehle usko khatam hone dein ya 'ruk ja' bolkar cancel karein.",
                payload = mapOf(
                    "status" to "BUSY",
                    "active_task_id" to currentStatus.id,
                    "active_goal" to activeGoal,
                    "current_step" to currentStatus.currentStep,
                    "total_steps" to currentStatus.totalSteps
                )
            )
        }

        val gen = activeTaskGeneration.incrementAndGet()
        val taskId = "bg_task_${System.currentTimeMillis()}_$gen"
        updateTaskStatus(
            taskId = taskId,
            goal = goal.trim().ifBlank { cleanGoal },
            currentStep = 0,
            totalSteps = 0,
            status = BackgroundTaskLifecycle.RUNNING,
            lastUpdate = "Task plan ban raha hai..."
        )

        val job = backgroundTaskScope.launch {
            try {
                val result = executeGoal(
                    goal = goal,
                    recentUserSpeech = recentUserSpeech,
                    currentScreenSummary = currentScreenSummary,
                    trackedTaskId = taskId
                )
                if (activeTaskGeneration.get() == gen || result.status != TaskOutcomeStatus.PAUSED_FOR_BARGE_IN) {
                    val lifecycle = when (result.status) {
                        TaskOutcomeStatus.COMPLETED -> BackgroundTaskLifecycle.COMPLETED
                        TaskOutcomeStatus.TRIPPED_CIRCUIT_BREAKER -> BackgroundTaskLifecycle.TRIPPED
                        TaskOutcomeStatus.PAUSED_FOR_BARGE_IN -> BackgroundTaskLifecycle.PAUSED
                        TaskOutcomeStatus.AWAITING_CONFIRMATION -> BackgroundTaskLifecycle.AWAITING_CONFIRMATION
                        TaskOutcomeStatus.AWAITING_DISAMBIGUATION -> BackgroundTaskLifecycle.AWAITING_DISAMBIGUATION
                        TaskOutcomeStatus.CANCELLED -> BackgroundTaskLifecycle.CANCELLED
                        TaskOutcomeStatus.FAILED -> BackgroundTaskLifecycle.FAILED
                    }
                    updateTaskStatus(
                        taskId = taskId,
                        goal = result.goal,
                        currentStep = result.completedSteps,
                        totalSteps = result.totalSteps,
                        status = lifecycle,
                        lastUpdate = result.spokenBrief
                    )
                    if (result.status != TaskOutcomeStatus.CANCELLED) {
                        backgroundTaskUpdateListener?.invoke(result)
                    }
                }
            } catch (ce: CancellationException) {
                val cur = _activeTaskStatus.value
                if (cur.id == taskId && cur.status == BackgroundTaskLifecycle.RUNNING) {
                    updateTaskStatus(
                        taskId = taskId,
                        goal = goal,
                        currentStep = cur.currentStep,
                        totalSteps = cur.totalSteps,
                        status = BackgroundTaskLifecycle.CANCELLED,
                        lastUpdate = ce.message ?: "Task cancelled."
                    )
                }
                throw ce
            } catch (e: Exception) {
                logW("Background task '$goal' failed unexpectedly: ${e.message}")
                val failBrief = synthesizerDelegate.synthesize(
                    goal = goal,
                    status = TaskOutcomeStatus.FAILED,
                    completedSteps = _activeTaskStatus.value.currentStep,
                    totalSteps = _activeTaskStatus.value.totalSteps,
                    rawDetail = e.message ?: "Unexpected error during task execution.",
                    candidates = emptyList()
                )
                updateTaskStatus(
                    taskId = taskId,
                    goal = goal,
                    currentStep = _activeTaskStatus.value.currentStep,
                    totalSteps = _activeTaskStatus.value.totalSteps,
                    status = BackgroundTaskLifecycle.FAILED,
                    lastUpdate = failBrief
                )
                backgroundTaskUpdateListener?.invoke(
                    OrchestratorTaskResult(
                        success = false,
                        status = TaskOutcomeStatus.FAILED,
                        goal = goal,
                        completedSteps = _activeTaskStatus.value.currentStep,
                        totalSteps = _activeTaskStatus.value.totalSteps,
                        message = failBrief,
                        spokenBrief = failBrief
                    )
                )
            } finally {
                synchronized(lock) {
                    if (activeTaskJob?.isActive != true) {
                        activeTaskJob = null
                    }
                }
            }
        }

        synchronized(lock) {
            activeTaskJob = job
        }

        return ToolExecutionResponse(
            success = true,
            message = "Task background mein shuru kar diya hai: '${goal.trim().ifBlank { cleanGoal }}'. Aap baat jaari rakh sakte hain.",
            payload = linkedMapOf(
                "status" to "STARTED",
                "task_id" to taskId,
                "goal" to goal.trim().ifBlank { cleanGoal }
            )
        )
    }

    /**
     * Explicitly cancels the active background task via [TaskContextStack] on user stop/cancel command.
     */
    suspend fun cancelActiveTask(reason: String = "User cancelled task"): Boolean {
        val jobToCancel: Job?
        val snapshotToSave: PausedTaskPlanSnapshot?
        val statusBefore = _activeTaskStatus.value
        synchronized(lock) {
            activeTaskGeneration.incrementAndGet()
            jobToCancel = activeTaskJob
            activeTaskJob = null
            snapshotToSave = activeSnapshot
            activeSnapshot = null
            lastPausedOrTrippedSnapshot = null
        }
        jobToCancel?.cancel(CancellationException(reason))
        val hadTask = jobToCancel != null || snapshotToSave != null || statusBefore.isActive
        if (hadTask) {
            taskContextStack.pauseCurrentForTopicSwitch(reason)
            updateTaskStatus(
                taskId = statusBefore.id,
                goal = snapshotToSave?.plan?.goal ?: statusBefore.goal,
                currentStep = snapshotToSave?.nextStepIndex ?: statusBefore.currentStep,
                totalSteps = snapshotToSave?.plan?.steps?.size ?: statusBefore.totalSteps,
                status = BackgroundTaskLifecycle.CANCELLED,
                lastUpdate = reason
            )
            autoVisionDelegate.turnOffAutoScreenVisionIfTemporary()
            logI("Cancelled active task '${statusBefore.goal}': $reason")
        }
        return hadTask
    }

    /**
     * Immediately interrupts any running multi-step worker execution on explicit pause/barge-in,
     * preserving step progress onto TaskContextStack for later resumption.
     */
    suspend fun interruptActiveTask(reason: String = "User spoke mid-task"): Boolean {
        val snapshotToSave: PausedTaskPlanSnapshot?
        val jobToCancel: Job?
        val statusBefore = _activeTaskStatus.value
        synchronized(lock) {
            activeTaskGeneration.incrementAndGet()
            jobToCancel = activeTaskJob
            activeTaskJob = null
            snapshotToSave = activeSnapshot
            if (snapshotToSave != null) {
                snapshotToSave.breaker.pauseForBargeIn(reason)
                lastPausedOrTrippedSnapshot = snapshotToSave
            }
        }
        jobToCancel?.cancel(CancellationException(reason))
        if (snapshotToSave != null) {
            taskContextStack.pauseCurrentForTopicSwitch(reason)
            updateTaskStatus(
                taskId = statusBefore.id,
                goal = snapshotToSave.plan.goal,
                currentStep = snapshotToSave.nextStepIndex,
                totalSteps = snapshotToSave.plan.steps.size,
                status = BackgroundTaskLifecycle.PAUSED,
                lastUpdate = reason
            )
            autoVisionDelegate.turnOffAutoScreenVisionIfTemporary()
            logI("Interrupted autonomous task '${snapshotToSave.plan.goal}' at step ${snapshotToSave.nextStepIndex + 1}")
            return true
        }
        return false
    }

    /**
     * Unified entry point for Gemini Live tool calls.
     */
    suspend fun routeToolCall(request: ToolExecutionRequest): ToolExecutionResponse {
        val cleanName = request.toolName.trim()

        // Tier 3 Safety check for UI/system destructive tool arguments
        val targetHint = (request.args["target_name"] ?: request.args["app_name"] ?: request.args["goal"] ?: "").toString()
        val descHint = (request.args["description"] ?: request.args["action"] ?: "").toString()
        val normalizedUtterance = HinglishNormalizer.normalizeForCommand(request.userUtterance)
        if (cleanName == "click_ui_element" || cleanName == "perform_gesture" || cleanName == "open_app") {
            val (allowed, warning) = ExecutionSafetyGate.evaluateUiClickSafety(
                targetName = targetHint,
                description = descHint,
                recentUserSpeech = normalizedUtterance
            )
            if (!allowed) {
                return ToolExecutionResponse(
                    success = false,
                    message = warning ?: "Safety confirmation required before proceeding.",
                    requiresUserConfirmation = true
                )
            }
        }

        if (cleanName == "execute_autonomous_task") {
            val goal = request.args["goal"]?.toString()?.trim().orEmpty()
            return startBackgroundGoal(goal = goal, recentUserSpeech = request.userUtterance)
        }

        if (cleanName == "get_task_status") {
            val cur = _activeTaskStatus.value
            return ToolExecutionResponse(
                success = true,
                message = getActiveTaskStatusBrief(),
                payload = linkedMapOf(
                    "task_id" to cur.id,
                    "goal" to cur.goal,
                    "current_step" to cur.currentStep,
                    "total_steps" to cur.totalSteps,
                    "status" to cur.status.name,
                    "last_update" to cur.lastUpdate
                )
            )
        }

        if (cleanName == "resume_previous_task") {
            val skipFailed = request.args["skip_failed_step"]?.toString()?.toBooleanStrictOrNull() ?: false
            val resumed = resumePausedOrTrippedTask(skipFailedStep = skipFailed)
            if (resumed != null) {
                return ToolExecutionResponse(
                    success = resumed.success,
                    message = resumed.spokenBrief,
                    requiresUserConfirmation = resumed.requiresUserConfirmation,
                    requiresDisambiguation = resumed.requiresDisambiguation,
                    candidates = resumed.candidates,
                    currentStateSummary = resumed.currentStateSummary
                )
            }
        }

        if (cleanName == "toggle_screen_vision") {
            val enabled = request.args["enabled"]?.toString()?.toBooleanStrictOrNull() ?: true
            val ok = if (enabled) {
                autoVisionDelegate.ensureScreenVisionOn("User requested Screen Vision")
            } else {
                autoVisionDelegate.forceTurnOffScreenVision()
                true
            }
            return ToolExecutionResponse(
                success = ok,
                message = if (enabled) {
                    if (ok) "Screen Vision is now active." else "Screen capture permission is required to start Screen Vision."
                } else {
                    "Screen Vision turned off."
                }
            )
        }

        if (cleanName == "delete_memory") {
            val query = (request.args["target_id_or_query"]
                ?: request.args["target_keyword"]
                ?: request.args["query"]
                ?: "").toString().trim()
            val confirmed = request.args["confirmed"]?.toString()?.toBooleanStrictOrNull() ?: false
            val outcome = memoryDelegate.deleteMemoriesSafe(query, confirmed)
            return ToolExecutionResponse(
                success = outcome.deleted,
                message = outcome.message,
                requiresUserConfirmation = outcome.requiresConfirmation,
                candidates = outcome.matchingCandidates.map { "[#${it.id}] ${it.rawText}" }
            )
        }

        return systemToolDelegate.executeTool(request)
    }

    /**
     * Hybrid Cognitive Router:
     *  - Evaluates Devanagari/Hinglish normalized fast-path via CommandParser (<10ms).
     *  - Learns any conversational user-taught rule immediately.
     *  - Delegates complex/multi-step goals to TaskPlannerAgent + silent closed-loop execution.
     */
    suspend fun executeGoal(
        goal: String,
        recentUserSpeech: String = "",
        currentScreenSummary: String = "",
        trackedTaskId: String = "task_${System.currentTimeMillis()}"
    ): OrchestratorTaskResult = withContext(Dispatchers.IO) {
        val cleanGoal = HinglishNormalizer.normalizeForCommand(goal)
        if (cleanGoal.isBlank()) {
            val brief = synthesizerDelegate.synthesize(
                goal = goal,
                status = TaskOutcomeStatus.FAILED,
                completedSteps = 0,
                totalSteps = 0,
                rawDetail = "No actionable goal provided.",
                candidates = emptyList()
            )
            return@withContext OrchestratorTaskResult(
                success = false,
                status = TaskOutcomeStatus.FAILED,
                goal = goal,
                completedSteps = 0,
                totalSteps = 0,
                message = brief,
                spokenBrief = brief
            )
        }

        // Persist user-taught rule if user phrased a permanent instruction ("next time use...", "hamesha...")
        memoryDelegate.saveUserTaughtRuleIfDetected(goal)

        // Check for verbal resume/skip commands targeting a tripped or paused task
        val lower = cleanGoal.lowercase()
        if (hasPausedOrTrippedTask() && isResumeOrSkipIntent(lower)) {
            val shouldSkip = lower.contains("skip") || lower.contains("chhod") || lower.contains("aage badho")
            resumePausedOrTrippedTask(skipFailedStep = shouldSkip)?.let { return@withContext it }
        }

        // 1. HYBRID FAST-PATH (<10ms): deterministic single-step local command
        val fastParsed = CommandParser.parse(cleanGoal)
        if (fastParsed.command != null && fastParsed.confidence >= 0.94f && !isMultiClauseGoal(cleanGoal)) {
            if (fastParsed.command is JarvisCommand.SetScreenVision) {
                val enableVision = fastParsed.command.enabled
                val ok = if (enableVision) {
                    autoVisionDelegate.ensureScreenVisionOn("Voice toggle")
                } else {
                    autoVisionDelegate.forceTurnOffScreenVision()
                    true
                }
                val msg = if (enableVision) {
                    if (ok) "Screen Vision on ho gaya hai." else "Screen Vision shuru karne ke liye permission chahiye."
                } else {
                    "Screen Vision band kar diya hai."
                }
                return@withContext OrchestratorTaskResult(
                    success = ok,
                    status = if (ok) TaskOutcomeStatus.COMPLETED else TaskOutcomeStatus.FAILED,
                    goal = goal,
                    completedSteps = if (ok) 1 else 0,
                    totalSteps = 1,
                    message = msg,
                    spokenBrief = msg,
                    usedAutoVision = enableVision && ok
                )
            }

            val fastMsg = commandFastPathExecutor(fastParsed.command, cleanGoal)
            logI("Fast-path executed [${fastParsed.matchedPattern}]: $fastMsg")
            return@withContext OrchestratorTaskResult(
                success = true,
                status = TaskOutcomeStatus.COMPLETED,
                goal = goal,
                completedSteps = 1,
                totalSteps = 1,
                message = fastMsg,
                spokenBrief = fastMsg
            )
        }

        // 2. AUTONOMOUS MULTI-STEP PLANNER PATH (Skills First -> Deep Brain REST)
        val skillsContext = memoryDelegate.findRelevantSkillsAndRules(cleanGoal)
        val plan = plannerDelegate.buildPlan(cleanGoal, skillsContext, currentScreenSummary)
        if (plan.steps.isEmpty()) {
            val detail = plan.summary.ifBlank { "Could not decompose '$goal' into executable device steps." }
            val brief = synthesizerDelegate.synthesize(
                goal = goal,
                status = TaskOutcomeStatus.FAILED,
                completedSteps = 0,
                totalSteps = 0,
                rawDetail = detail,
                candidates = emptyList()
            )
            return@withContext OrchestratorTaskResult(
                success = false,
                status = TaskOutcomeStatus.FAILED,
                goal = goal,
                completedSteps = 0,
                totalSteps = 0,
                message = brief,
                spokenBrief = brief
            )
        }

        val breaker = CircuitBreakerState(plan.estimatedMaxSteps, plan.complexity)
        updateTaskStatus(
            taskId = trackedTaskId,
            goal = goal,
            currentStep = 0,
            totalSteps = plan.steps.size,
            status = BackgroundTaskLifecycle.RUNNING,
            lastUpdate = plan.summary.ifBlank { "Executing ${plan.steps.size} steps..." }
        )
        return@withContext runPlanSteps(
            plan = plan,
            breaker = breaker,
            startIndex = 0,
            recentUserSpeech = recentUserSpeech,
            trackedTaskId = trackedTaskId
        )
    }

    suspend fun resumePausedOrTrippedTask(skipFailedStep: Boolean = false): OrchestratorTaskResult? {
        val snapshot = synchronized(lock) {
            lastPausedOrTrippedSnapshot?.also { lastPausedOrTrippedSnapshot = null }
        } ?: return null

        val nextIdx = snapshot.breaker.resume(skipCurrentStep = skipFailedStep)
        logI("Resuming task '${snapshot.plan.goal}' from step ${nextIdx + 1} (skipFailed=$skipFailedStep)")
        return runPlanSteps(
            plan = snapshot.plan,
            breaker = snapshot.breaker,
            startIndex = nextIdx,
            recentUserSpeech = if (skipFailedStep) "skip" else "continue"
        )
    }

    private suspend fun runPlanSteps(
        plan: TaskPlan,
        breaker: CircuitBreakerState,
        startIndex: Int,
        recentUserSpeech: String,
        trackedTaskId: String = "task_${System.currentTimeMillis()}"
    ): OrchestratorTaskResult {
        val callerContext = currentCoroutineContext()
        val myGeneration = activeTaskGeneration.incrementAndGet()
        val myJob = Job(callerContext[Job])
        var turnedOnAutoVision = false

        synchronized(lock) {
            activeTaskJob = myJob
            activeSnapshot = PausedTaskPlanSnapshot(plan, breaker, startIndex, false)
        }

        var completedCount = startIndex
        var lastScreenSummary = ""

        return try {
            withContext(myJob + Dispatchers.IO) {
                if (plan.requiresScreenVision && !autoVisionDelegate.isScreenVisionActive()) {
                    turnedOnAutoVision = autoVisionDelegate.ensureScreenVisionOn(plan.goal)
                    synchronized(lock) {
                        activeSnapshot = activeSnapshot?.copy(autoVisionEnabledForTask = turnedOnAutoVision)
                    }
                }

            var idx = startIndex
            while (idx < plan.steps.size) {
                if (activeTaskGeneration.get() != myGeneration) {
                    return@withContext buildInterruptedResult(plan, completedCount, lastScreenSummary, turnedOnAutoVision)
                }

                val step = plan.steps[idx].copy(stepIndex = idx)
                synchronized(lock) {
                    activeSnapshot = PausedTaskPlanSnapshot(plan, breaker, idx, turnedOnAutoVision)
                }
                updateTaskStatus(
                    taskId = trackedTaskId,
                    goal = plan.goal,
                    currentStep = idx + 1,
                    totalSteps = plan.steps.size,
                    status = BackgroundTaskLifecycle.RUNNING,
                    lastUpdate = step.description.ifBlank { "${step.actionType} ${step.target}".trim() }
                )

                // Tier 3 Safety Gate check before running any step
                val stepTarget = step.target.ifBlank { step.value }
                if (step.safetyTier == RiskTier.HIGH_RISK ||
                    step.actionType in setOf(StepActionType.CLICK_UI, StepActionType.GESTURE, StepActionType.OPEN_APP)
                ) {
                    val (allowed, warning) = ExecutionSafetyGate.evaluateUiClickSafety(
                        targetName = stepTarget,
                        description = step.description,
                        recentUserSpeech = HinglishNormalizer.normalizeForCommand(recentUserSpeech)
                    )
                    if (!allowed) {
                        breaker.pauseForBargeIn("Safety Gate confirmation needed")
                        synchronized(lock) {
                            lastPausedOrTrippedSnapshot = PausedTaskPlanSnapshot(plan, breaker, idx, turnedOnAutoVision)
                        }
                        val brief = synthesizerDelegate.synthesize(
                            goal = plan.goal,
                            status = TaskOutcomeStatus.AWAITING_CONFIRMATION,
                            completedSteps = completedCount,
                            totalSteps = plan.steps.size,
                            rawDetail = warning ?: "Confirmation required for $stepTarget.",
                            candidates = emptyList()
                        )
                        return@withContext OrchestratorTaskResult(
                            success = false,
                            status = TaskOutcomeStatus.AWAITING_CONFIRMATION,
                            goal = plan.goal,
                            completedSteps = completedCount,
                            totalSteps = plan.steps.size,
                            message = brief,
                            spokenBrief = brief,
                            currentStateSummary = lastScreenSummary,
                            requiresUserConfirmation = true,
                            usedAutoVision = turnedOnAutoVision,
                            lastTrippedStep = step
                        )
                    }
                }

                if (!breaker.beginAttempt(step)) {
                    break
                }

                if (step.requiresScreenVision && !autoVisionDelegate.isScreenVisionActive()) {
                    if (autoVisionDelegate.ensureScreenVisionOn(step.description.ifBlank { plan.goal })) {
                        turnedOnAutoVision = true
                    }
                }

                var attemptResult = uiStepDelegate.executeStep(step, attemptNumber = 1)
                if (attemptResult.screenStateSummary.isNotBlank()) {
                    lastScreenSummary = attemptResult.screenStateSummary
                }

                if (attemptResult.requiresConfirmation || attemptResult.requiresDisambiguation) {
                    val outStatus = if (attemptResult.requiresConfirmation) {
                        TaskOutcomeStatus.AWAITING_CONFIRMATION
                    } else {
                        TaskOutcomeStatus.AWAITING_DISAMBIGUATION
                    }
                    breaker.pauseForBargeIn(attemptResult.message)
                    synchronized(lock) {
                        lastPausedOrTrippedSnapshot = PausedTaskPlanSnapshot(plan, breaker, idx, turnedOnAutoVision)
                    }
                    val brief = synthesizerDelegate.synthesize(
                        goal = plan.goal,
                        status = outStatus,
                        completedSteps = completedCount,
                        totalSteps = plan.steps.size,
                        rawDetail = attemptResult.message,
                        candidates = attemptResult.candidates
                    )
                    return@withContext OrchestratorTaskResult(
                        success = false,
                        status = outStatus,
                        goal = plan.goal,
                        completedSteps = completedCount,
                        totalSteps = plan.steps.size,
                        message = brief,
                        spokenBrief = brief,
                        currentStateSummary = lastScreenSummary,
                        requiresUserConfirmation = attemptResult.requiresConfirmation,
                        requiresDisambiguation = attemptResult.requiresDisambiguation,
                        candidates = attemptResult.candidates,
                        usedAutoVision = turnedOnAutoVision,
                        lastTrippedStep = step
                    )
                }

                if (attemptResult.success) {
                    breaker.recordStepSuccess(step, attemptResult.message)
                    completedCount++
                    taskContextStack.recordTaskStep(
                        toolName = step.actionType.name,
                        goalDescription = plan.goal,
                        targetAppOrContact = step.target,
                        stepSummary = step.description.ifBlank { attemptResult.message }
                    )
                    idx++
                    continue
                }

                // Attempt 1 failed or no-op -> check Circuit Breaker before single Attempt 2 recovery
                val decision = breaker.recordStepFailureOrNoOp(
                    step = step,
                    reason = attemptResult.message,
                    screenSummary = attemptResult.screenStateSummary,
                    isNoOp = attemptResult.isNoOp
                )
                if (decision == CircuitBreakerState.BreakerDecision.ALLOW_RETRY && breaker.beginAttempt(step)) {
                    // Auto-turn on Screen Vision for Attempt 2 visual coordinate fallback if off
                    if (!autoVisionDelegate.isScreenVisionActive()) {
                        if (autoVisionDelegate.ensureScreenVisionOn("Recovery vision fallback for ${step.target}")) {
                            turnedOnAutoVision = true
                        }
                    }
                    attemptResult = uiStepDelegate.executeStep(step, attemptNumber = 2)
                    if (attemptResult.screenStateSummary.isNotBlank()) {
                        lastScreenSummary = attemptResult.screenStateSummary
                    }
                    if (attemptResult.success) {
                        breaker.recordStepSuccess(step, attemptResult.message)
                        completedCount++
                        taskContextStack.recordTaskStep(
                            toolName = step.actionType.name,
                            goalDescription = plan.goal,
                            targetAppOrContact = step.target,
                            stepSummary = step.description.ifBlank { attemptResult.message }
                        )
                        idx++
                        continue
                    } else {
                        breaker.recordStepFailureOrNoOp(
                            step = step,
                            reason = attemptResult.message,
                            screenSummary = attemptResult.screenStateSummary,
                            isNoOp = attemptResult.isNoOp
                        )
                    }
                }

                // Circuit Breaker tripped -> Hard Stop & escalate cleanly
                synchronized(lock) {
                    lastPausedOrTrippedSnapshot = PausedTaskPlanSnapshot(plan, breaker, idx, turnedOnAutoVision)
                }
                val escalation = breaker.buildEscalationBrief()
                val brief = synthesizerDelegate.synthesize(
                    goal = plan.goal,
                    status = TaskOutcomeStatus.TRIPPED_CIRCUIT_BREAKER,
                    completedSteps = completedCount,
                    totalSteps = plan.steps.size,
                    rawDetail = escalation,
                    candidates = emptyList()
                )
                return@withContext OrchestratorTaskResult(
                    success = false,
                    status = TaskOutcomeStatus.TRIPPED_CIRCUIT_BREAKER,
                    goal = plan.goal,
                    completedSteps = completedCount,
                    totalSteps = plan.steps.size,
                    message = brief,
                    spokenBrief = brief,
                    currentStateSummary = lastScreenSummary,
                    usedAutoVision = turnedOnAutoVision,
                    lastTrippedStep = step
                )
            }

            if (breaker.status == CircuitBreakerState.Status.TRIPPED) {
                synchronized(lock) {
                    lastPausedOrTrippedSnapshot = PausedTaskPlanSnapshot(plan, breaker, completedCount, turnedOnAutoVision)
                }
                val brief = synthesizerDelegate.synthesize(
                    goal = plan.goal,
                    status = TaskOutcomeStatus.TRIPPED_CIRCUIT_BREAKER,
                    completedSteps = completedCount,
                    totalSteps = plan.steps.size,
                    rawDetail = breaker.buildEscalationBrief(),
                    candidates = emptyList()
                )
                return@withContext OrchestratorTaskResult(
                    success = false,
                    status = TaskOutcomeStatus.TRIPPED_CIRCUIT_BREAKER,
                    goal = plan.goal,
                    completedSteps = completedCount,
                    totalSteps = plan.steps.size,
                    message = brief,
                    spokenBrief = brief,
                    currentStateSummary = lastScreenSummary,
                    usedAutoVision = turnedOnAutoVision,
                    lastTrippedStep = breaker.lastFailedStep
                )
            }

            breaker.markCompleted()
            taskContextStack.completeCurrentTask("Completed ${plan.goal}")
            val finalDetail = breaker.getRecentHistory().lastOrNull() ?: "Done."
            val spoken = synthesizerDelegate.synthesize(
                goal = plan.goal,
                status = TaskOutcomeStatus.COMPLETED,
                completedSteps = completedCount,
                totalSteps = plan.steps.size,
                rawDetail = finalDetail,
                candidates = emptyList()
            )
            OrchestratorTaskResult(
                success = true,
                status = TaskOutcomeStatus.COMPLETED,
                goal = plan.goal,
                completedSteps = completedCount,
                totalSteps = plan.steps.size,
                message = spoken,
                spokenBrief = spoken,
                currentStateSummary = lastScreenSummary,
                usedAutoVision = turnedOnAutoVision
            )
            }
        } catch (ce: CancellationException) {
            if (!callerContext.isActive) throw ce
            buildInterruptedResult(plan, completedCount, lastScreenSummary, turnedOnAutoVision)
        } finally {
            myJob.cancel()
            synchronized(lock) {
                if (activeTaskJob === myJob) {
                    activeTaskJob = null
                }
                activeSnapshot = null
            }
            if (turnedOnAutoVision && !autoVisionDelegate.isContinuousProactiveMode()) {
                withContext(NonCancellable) {
                    autoVisionDelegate.turnOffAutoScreenVisionIfTemporary()
                }
            }
        }
    }

    private fun buildInterruptedResult(
        plan: TaskPlan,
        completedCount: Int,
        lastScreenSummary: String,
        usedAutoVision: Boolean
    ): OrchestratorTaskResult {
        val brief = synthesizerDelegate.synthesize(
            goal = plan.goal,
            status = TaskOutcomeStatus.PAUSED_FOR_BARGE_IN,
            completedSteps = completedCount,
            totalSteps = plan.steps.size,
            rawDetail = "Interrupted by user speech.",
            candidates = emptyList()
        )
        return OrchestratorTaskResult(
            success = false,
            status = TaskOutcomeStatus.PAUSED_FOR_BARGE_IN,
            goal = plan.goal,
            completedSteps = completedCount,
            totalSteps = plan.steps.size,
            message = brief,
            spokenBrief = brief,
            currentStateSummary = lastScreenSummary,
            pausedForBargeIn = true,
            usedAutoVision = usedAutoVision
        )
    }

    private fun isMultiClauseGoal(cleanGoal: String): Boolean {
        val lower = cleanGoal.lowercase()
        return lower.contains(" and then ") ||
            lower.contains(" aur phir ") ||
            lower.contains(" uske baad ") ||
            lower.contains(" karke ") ||
            lower.contains(" kar ke ")
    }

    private fun isResumeOrSkipIntent(lower: String): Boolean {
        return lower.contains("skip") ||
            lower.contains("aage badho") ||
            lower.contains("chhod do") ||
            lower.contains("continue") ||
            lower.contains("resume") ||
            lower.contains("dobara try") ||
            lower.contains("wapas")
    }
}
