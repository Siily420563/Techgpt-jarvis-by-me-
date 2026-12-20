package com.jarvis.assistant

import com.jarvis.assistant.agents.core.AgentOrchestrator
import com.jarvis.assistant.agents.core.BackgroundTaskLifecycle
import com.jarvis.assistant.agents.core.CircuitBreakerState
import com.jarvis.assistant.agents.core.PlannedStep
import com.jarvis.assistant.agents.core.RiskTier
import com.jarvis.assistant.agents.core.StepActionType
import com.jarvis.assistant.agents.core.StepExecutionResult
import com.jarvis.assistant.agents.core.TaskOutcomeStatus
import com.jarvis.assistant.agents.core.TaskPlan
import com.jarvis.assistant.agents.core.ToolExecutionRequest
import com.jarvis.assistant.agents.workers.ContextSynthesizerAgent
import com.jarvis.assistant.agents.workers.MemoryLibrarianAgent
import com.jarvis.assistant.agents.workers.TaskPlannerAgent
import com.jarvis.assistant.agents.workers.UiControllerAgent
import com.jarvis.assistant.automation.command.CommandParser
import com.jarvis.assistant.automation.command.HinglishNormalizer
import com.jarvis.assistant.automation.command.JarvisCommand
import com.jarvis.assistant.automation.context.TaskContextStack
import com.jarvis.assistant.automation.safety.ExecutionSafetyGate
import com.jarvis.assistant.data.memory.BackgroundMemoryObserver
import com.jarvis.assistant.data.memory.MemoryDao
import com.jarvis.assistant.data.memory.MemoryEntity
import com.jarvis.assistant.data.memory.MemoryRepository
import com.jarvis.assistant.data.memory.SemanticMemoryIndex
import com.jarvis.assistant.data.memory.SessionBridgeManager
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.util.AppLauncher
import com.jarvis.assistant.vision.TaskActionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure JVM JUnit 4 verification suite for the Multi-Agent Architecture,
 * Circuit Breaker, Safety Gate, Hinglish Normalizer, Semantic Memory,
 * Background Observer, and Session Bridges (no Robolectric).
 */
class MultiAgentArchitectureTest {

    private class FakeMemoryDao : MemoryDao {
        private val nextId = AtomicLong(1L)
        private val state = MutableStateFlow<List<MemoryEntity>>(emptyList())

        private fun sorted(): List<MemoryEntity> = state.value.sortedByDescending { it.timestamp }

        override fun getAllMemoriesFlow(): Flow<List<MemoryEntity>> = state.map { list ->
            list.sortedByDescending { it.timestamp }
        }

        override suspend fun getAllMemories(): List<MemoryEntity> = sorted()

        override suspend fun getMemoryById(id: Long): MemoryEntity? = state.value.firstOrNull { it.id == id }

        override fun getMemoriesByCategoryFlow(category: String): Flow<List<MemoryEntity>> =
            state.map { list -> list.filter { it.category == category }.sortedByDescending { it.timestamp } }

        override fun searchMemoriesFlow(query: String): Flow<List<MemoryEntity>> =
            state.map { list ->
                list.filter { matchesSubstring(it, query) }.sortedByDescending { it.timestamp }
            }

        override suspend fun searchMemories(query: String): List<MemoryEntity> =
            sorted().filter { matchesSubstring(it, query) }

        override suspend fun getMemoriesByRuleType(ruleType: String): List<MemoryEntity> =
            sorted().filter { it.ruleType == ruleType }

        override suspend fun getDueFollowUpMemories(nowMillis: Long): List<MemoryEntity> =
            state.value.filter { it.followUpAt != null && !it.isResolved && it.followUpAt <= nowMillis }
                .sortedBy { it.followUpAt }

        override suspend fun markMemoryResolved(id: Long, resolved: Boolean) {
            state.value = state.value.map { if (it.id == id) it.copy(isResolved = resolved) else it }
        }

        override suspend fun touchMemoryAccess(id: Long, nowMillis: Long) {
            state.value = state.value.map {
                if (it.id == id) it.copy(lastAccessedAt = nowMillis, accessCount = it.accessCount + 1) else it
            }
        }

        override suspend fun deleteExpiredMemories(nowMillis: Long): Int {
            val before = state.value.size
            state.value = state.value.filterNot { it.expiresAt != null && it.expiresAt <= nowMillis }
            return before - state.value.size
        }

        override suspend fun getRecentByCategory(category: String, minTimestamp: Long, limit: Int): List<MemoryEntity> =
            sorted().filter { it.category == category && it.timestamp >= minTimestamp }.take(limit)

        override suspend fun deleteByCategory(category: String): Int {
            val before = state.value.size
            state.value = state.value.filterNot { it.category == category }
            return before - state.value.size
        }

        override suspend fun countByCategory(category: String): Int =
            state.value.count { it.category == category }

        override suspend fun insertMemory(memory: MemoryEntity): Long {
            val assignedId = if (memory.id > 0L) memory.id else nextId.getAndIncrement()
            val stored = memory.copy(id = assignedId)
            val filtered = state.value.filterNot { it.id == assignedId }
            state.value = filtered + stored
            return assignedId
        }

        override suspend fun updateMemory(memory: MemoryEntity) {
            state.value = state.value.map { if (it.id == memory.id) memory else it }
        }

        override suspend fun deleteMemory(memory: MemoryEntity) {
            state.value = state.value.filterNot { it.id == memory.id }
        }

        override suspend fun deleteMemoryById(id: Long) {
            state.value = state.value.filterNot { it.id == id }
        }

        override suspend fun deleteMemoriesByKeyword(keyword: String): Int {
            val before = state.value.size
            state.value = state.value.filterNot {
                it.rawText.contains(keyword, ignoreCase = true) ||
                    it.key.contains(keyword, ignoreCase = true) ||
                    it.value.contains(keyword, ignoreCase = true) ||
                    it.targetKey.contains(keyword, ignoreCase = true)
            }
            return before - state.value.size
        }

        override suspend fun getMemoriesByCategory(category: String): List<MemoryEntity> =
            sorted().filter { it.category == category }

        override suspend fun getMemoriesByKey(key: String): List<MemoryEntity> =
            sorted().filter { it.key == key }

        override suspend fun getMemoriesByTemporalType(temporalType: String): List<MemoryEntity> =
            sorted().filter { it.temporalType == temporalType }

        override suspend fun deleteMemoryByKey(key: String): Int {
            val before = state.value.size
            state.value = state.value.filterNot { it.key == key }
            return before - state.value.size
        }

        override suspend fun deleteMemoriesByIds(ids: List<Long>): Int {
            val idSet = ids.toSet()
            val before = state.value.size
            state.value = state.value.filterNot { it.id in idSet }
            return before - state.value.size
        }

        override suspend fun clearAllMemories() {
            state.value = emptyList()
        }

        private fun matchesSubstring(entity: MemoryEntity, query: String): Boolean {
            return entity.rawText.contains(query, ignoreCase = true) ||
                entity.key.contains(query, ignoreCase = true) ||
                entity.value.contains(query, ignoreCase = true) ||
                entity.targetKey.contains(query, ignoreCase = true) ||
                entity.preferredValue.contains(query, ignoreCase = true) ||
                entity.normalizedTokens.contains(query, ignoreCase = true)
        }
    }

    @Before
    fun setUp() {
        ExecutionSafetyGate.clearPendingConfirmation()
    }

    @Test
    fun hinglishNormalizerAndCommandParserHandleDevanagariAndContractions() {
        val torchNorm = HinglishNormalizer.normalizeForCommand("टॉर्च चालू करो")
        assertTrue("Expected transliterated torch command, got '$torchNorm'", torchNorm.contains("torch") && torchNorm.contains("chalu"))

        val nameNorm = HinglishNormalizer.normalizeForCommand("मेरा नाम राहुल है")
        assertEquals("mera naam rahul hai", nameNorm.lowercase())

        assertEquals(
            HinglishNormalizer.phoneticSignature("Sameer"),
            HinglishNormalizer.phoneticSignature("Samir")
        )

        val flashCmd = CommandParser.parse("flashlight on krdo").command
        assertTrue(flashCmd is JarvisCommand.Flash && flashCmd.enabled)

        val volCmd = CommandParser.parse("volume full kar do").command
        assertTrue(volCmd is JarvisCommand.Volume && volCmd.level == 100)

        val visionOnCmd = CommandParser.parse("स्क्रीन विज़न ऑन करो").command
        assertTrue(visionOnCmd is JarvisCommand.SetScreenVision && visionOnCmd.enabled)

        val visionOffCmd = CommandParser.parse("turn off screen sharing").command
        assertTrue(visionOffCmd is JarvisCommand.SetScreenVision && !visionOffCmd.enabled)
    }

    @Test
    fun executionSafetyGateBlocksExpandedTier3ActionsAndRequiresExplicitConfirmation() {
        val tier3Targets = listOf(
            "Uninstall App",
            "Place Order",
            "Confirm Order",
            "Post Tweet",
            "Publish Post",
            "Pay ₹500",
            "Factory Reset"
        )
        for (target in tier3Targets) {
            ExecutionSafetyGate.clearPendingConfirmation()
            val (allowed, warning) = ExecutionSafetyGate.evaluateUiClickSafety(target)
            assertFalse("Expected '$target' to be blocked as HIGH_RISK", allowed)
            assertTrue("Expected warning for '$target'", !warning.isNullOrBlank())
        }

        // Confirm once unlocks ONE matching action, then re-locks
        ExecutionSafetyGate.clearPendingConfirmation()
        assertFalse(ExecutionSafetyGate.evaluateUiClickSafety("Uninstall App").first)
        assertTrue(ExecutionSafetyGate.consumeMatchingConfirmation("haan confirm kar do"))
        assertTrue(ExecutionSafetyGate.evaluateUiClickSafety("Uninstall App").first)
        assertFalse(ExecutionSafetyGate.evaluateUiClickSafety("Uninstall App").first)
    }

    @Test
    fun circuitBreakerLimitsRetriesToOneAndSupportsBargeInResume() {
        val breaker = CircuitBreakerState(requestedMaxSteps = 99)
        assertEquals(CircuitBreakerState.MAX_HARD_STEP_LIMIT, breaker.maxStepsCap)

        val step1 = PlannedStep(stepIndex = 0, actionType = StepActionType.CLICK_UI, target = "Connect")
        assertTrue(breaker.beginAttempt(step1))
        val firstFailDecision = breaker.recordStepFailureOrNoOp(step1, "Element missing", "Home screen")
        assertEquals(CircuitBreakerState.BreakerDecision.ALLOW_RETRY, firstFailDecision)

        assertTrue(breaker.beginAttempt(step1))
        val secondFailDecision = breaker.recordStepFailureOrNoOp(step1, "Still missing", "Home screen")
        assertEquals(CircuitBreakerState.BreakerDecision.TRIPPED, secondFailDecision)
        assertEquals(CircuitBreakerState.Status.TRIPPED, breaker.status)
        assertFalse(breaker.canExecuteMoreSteps())
        assertTrue(breaker.buildEscalationBrief().contains("Step 1"))

        val resumeIdx = breaker.resume(skipCurrentStep = true)
        assertEquals(1, resumeIdx)
        assertEquals(CircuitBreakerState.Status.CLOSED, breaker.status)
    }

    @Test
    fun taskPlannerAgentReplaysTaughtSkillsAndPromotesTier3JsonSteps() {
        val taughtPrompt = """
            [USER-TAUGHT SKILLS & RULES - HIGHEST PRIORITY]:
            Task: "Order dinner snacks"
            Tool Execution Sequence: open_app(app_name="Swiggy") -> click_ui_element(target_name="Place Order", description="Checkout") -> task_completed()
        """.trimIndent()

        val taughtPlan = TaskPlannerAgent.tryBuildPlanFromTaughtSkill("Order dinner snacks please", taughtPrompt)
        assertNotNull(taughtPlan)
        assertEquals("Order dinner snacks", taughtPlan!!.usedTaughtSkill)
        assertEquals(3, taughtPlan.steps.size)
        assertEquals(StepActionType.OPEN_APP, taughtPlan.steps[0].actionType)
        assertEquals(RiskTier.HIGH_RISK, taughtPlan.steps[1].safetyTier)

        val fencedJson = """
            ```json
            {
              "summary": "Check notifications and open chats",
              "estimated_max_steps": 30,
              "requires_screen_vision": true,
              "steps": [
                {"action": "OPEN_APP", "target": "WhatsApp", "description": "Open WhatsApp"},
                {"action": "CLICK_UI", "target": "Post Now", "description": "Publish status", "safety_tier": "SAFE"}
              ]
            }
            ```
        """.trimIndent()
        val parsed = TaskPlannerAgent.parsePlanJson("Share status", fencedJson)
        assertEquals(CircuitBreakerState.ABSOLUTE_MAX_STEP_CEILING, parsed.estimatedMaxSteps)
        assertTrue(parsed.requiresScreenVision)
        assertEquals(2, parsed.steps.size)
        assertEquals(RiskTier.HIGH_RISK, parsed.steps[1].safetyTier)
    }

    @Test
    fun agentOrchestratorHybridFastPathAndAutoScreenVisionLifecycleAndCircuitBreaker() = runBlocking {
        var plannerCalled = false
        var fastPathCalled = false
        val orchestratorFast = AgentOrchestrator(
            plannerDelegate = AgentOrchestrator.PlannerDelegate { goal, _, _ ->
                plannerCalled = true
                TaskPlan(goal = goal)
            },
            commandFastPathExecutor = { _, _ ->
                fastPathCalled = true
                "Flashlight turned on."
            }
        )
        val fastRes = orchestratorFast.executeGoal("flashlight on krdo")
        assertTrue(fastRes.success)
        assertFalse("Fast path should bypass LLM planner", plannerCalled)
        assertTrue(fastPathCalled)

        // Multi-step silent execution: Step 1 attempt 1 fails -> auto-enables Vision -> attempt 2 succeeds -> turns OFF Vision
        var visionOn = false
        val visionTurnedOnCount = AtomicInteger(0)
        val visionTurnedOffCount = AtomicInteger(0)
        val visionDelegate = object : AgentOrchestrator.AutoVisionDelegate {
            override fun isScreenVisionActive(): Boolean = visionOn
            override fun isContinuousProactiveMode(): Boolean = false
            override suspend fun ensureScreenVisionOn(reason: String): Boolean {
                visionOn = true
                visionTurnedOnCount.incrementAndGet()
                return true
            }
            override suspend fun turnOffAutoScreenVisionIfTemporary() {
                visionOn = false
                visionTurnedOffCount.incrementAndGet()
            }
        }

        val orchestratorAutoVision = AgentOrchestrator(
            taskContextStack = TaskContextStack(),
            plannerDelegate = AgentOrchestrator.PlannerDelegate { goal, _, _ ->
                TaskPlan(
                    goal = goal,
                    summary = goal,
                    estimatedMaxSteps = 4,
                    requiresScreenVision = false,
                    steps = listOf(
                        PlannedStep(stepIndex = 0, actionType = StepActionType.CLICK_UI, target = "Connect")
                    )
                )
            },
            uiStepDelegate = AgentOrchestrator.UiStepDelegate { step, attempt ->
                if (attempt == 1) {
                    StepExecutionResult(step.stepIndex, success = false, message = "Not in accessibility tree", isNoOp = true)
                } else {
                    StepExecutionResult(step.stepIndex, success = true, message = "Connected via Vision", recoveryUsed = true)
                }
            },
            autoVisionDelegate = visionDelegate
        )

        val autoRes = orchestratorAutoVision.executeGoal("connect bluetooth device silently")
        assertTrue(autoRes.success)
        assertEquals(TaskOutcomeStatus.COMPLETED, autoRes.status)
        assertTrue(autoRes.usedAutoVision)
        assertEquals(1, visionTurnedOnCount.get())
        assertTrue(visionTurnedOffCount.get() >= 1)
        assertFalse("Temporary Screen Vision must be turned OFF after task finishes", visionOn)

        // Circuit breaker hard stop on repeated failure + post-trip resume with skip
        val orchestratorTripped = AgentOrchestrator(
            plannerDelegate = AgentOrchestrator.PlannerDelegate { goal, _, _ ->
                TaskPlan(
                    goal = goal,
                    estimatedMaxSteps = 5,
                    steps = listOf(
                        PlannedStep(0, StepActionType.CLICK_UI, target = "MissingButton"),
                        PlannedStep(1, StepActionType.COMPLETE, description = "All done")
                    )
                )
            },
            uiStepDelegate = AgentOrchestrator.UiStepDelegate { step, _ ->
                if (step.actionType == StepActionType.CLICK_UI) {
                    StepExecutionResult(step.stepIndex, success = false, message = "Not found", isNoOp = true)
                } else {
                    StepExecutionResult(step.stepIndex, success = true, message = "Completed step 2")
                }
            }
        )
        val tripped = orchestratorTripped.executeGoal("click missing button and finish")
        assertFalse(tripped.success)
        assertEquals(TaskOutcomeStatus.TRIPPED_CIRCUIT_BREAKER, tripped.status)
        assertTrue(orchestratorTripped.hasPausedOrTrippedTask())

        val resumed = orchestratorTripped.resumePausedOrTrippedTask(skipFailedStep = true)
        assertNotNull(resumed)
        assertTrue(resumed!!.success)
        assertEquals(TaskOutcomeStatus.COMPLETED, resumed.status)
    }

    @Test
    fun agentOrchestratorSupportsMidTaskVoiceBargeInAndSafeMemoryDeleteRouting() = runBlocking {
        val dao = FakeMemoryDao()
        val repo = MemoryRepository(dao)
        repo.saveMemory("Rahul lives in Delhi", MemoryEntity.CATEGORY_PERSONAL, key = "rahul_loc")
        repo.saveMemory("Rahul likes cricket", MemoryEntity.CATEGORY_PREFERENCES, key = "rahul_sport")
        val librarian = MemoryLibrarianAgent(repo)

        val stepStarted = CompletableDeferred<Unit>()
        var visionActive = false
        val visionTurnedOff = AtomicBoolean(false)

        val orchestrator = AgentOrchestrator(
            taskContextStack = TaskContextStack(),
            plannerDelegate = AgentOrchestrator.PlannerDelegate { goal, _, _ ->
                TaskPlan(
                    goal = goal,
                    estimatedMaxSteps = 4,
                    requiresScreenVision = true,
                    steps = listOf(
                        PlannedStep(0, StepActionType.CLICK_UI, target = "StepA"),
                        PlannedStep(1, StepActionType.CLICK_UI, target = "StepB")
                    )
                )
            },
            uiStepDelegate = AgentOrchestrator.UiStepDelegate { step, _ ->
                if (step.stepIndex == 0) {
                    stepStarted.complete(Unit)
                    delay(5_000L)
                }
                StepExecutionResult(step.stepIndex, success = true, message = "Done")
            },
            memoryDelegate = librarian,
            autoVisionDelegate = object : AgentOrchestrator.AutoVisionDelegate {
                override fun isScreenVisionActive(): Boolean = visionActive
                override fun isContinuousProactiveMode(): Boolean = false
                override suspend fun ensureScreenVisionOn(reason: String): Boolean {
                    visionActive = true
                    return true
                }
                override suspend fun turnOffAutoScreenVisionIfTemporary() {
                    visionActive = false
                    visionTurnedOff.set(true)
                }
            }
        )

        val job = async { orchestrator.executeGoal("run multi step screen task") }
        stepStarted.await()
        assertTrue(orchestrator.isTaskRunning())
        val interrupted = orchestrator.interruptActiveTask("User asked to pause")
        assertTrue(interrupted)
        assertTrue(visionTurnedOff.get())
        val cancelledOutcome = job.await()
        assertEquals(TaskOutcomeStatus.PAUSED_FOR_BARGE_IN, cancelledOutcome.status)

        // Safe multi-match delete routing via target_id_or_query
        val deletePrompt = orchestrator.routeToolCall(
            ToolExecutionRequest(
                callId = "c1",
                toolName = "delete_memory",
                args = mapOf("target_id_or_query" to "Rahul")
            )
        )
        assertFalse(deletePrompt.success)
        assertTrue(deletePrompt.requiresUserConfirmation)
        assertEquals(2, deletePrompt.candidates.size)
        assertEquals(2, repo.getAllMemories().size)
    }

    @Test
    fun memoryLibrarianSemanticIndexBackgroundObserverAndSessionBridgeWorkEndToEnd() = runBlocking {
        val dao = FakeMemoryDao()
        val repo = MemoryRepository(dao)
        val librarian = MemoryLibrarianAgent(repo)

        // Dynamic user-taught app rule without hardcoded custom apps
        val savedRule = librarian.saveUserTaughtRuleIfDetected("agli baar Echo app se gane chalana")
        assertNotNull(savedRule)
        val rulesContext = librarian.findRelevantSkillsAndRules("play song")
        assertTrue(rulesContext.contains("Echo", ignoreCase = true))

        // Phonetic recall + TTL exclusion in SemanticMemoryIndex
        val now = 1_750_000_000_000L
        repo.saveMemory("Sameer lives in Pune", MemoryEntity.CATEGORY_CONTACTS, key = "contact_sameer", targetKey = "sameer", preferredValue = "Sameer")
        repo.saveMemory("Expired mood cue", MemoryEntity.CATEGORY_PERSONAL, key = "expired_mood", expiresAt = now - 1_000L)

        val phoneticHits = SemanticMemoryIndex.search("Samir Pune", repo.getAllMemories(), nowMillis = now)
        assertTrue("Expected phonetic hit for Sameer when querying Samir", phoneticHits.any { it.entity.rawText.contains("Sameer") })
        assertFalse("Expired TTL record must not be returned", phoneticHits.any { it.entity.key == "expired_mood" })

        // BackgroundMemoryObserver: routine filtering, toggle, 24h TTL mood, durable facts
        var autoLearnEnabled = true
        val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val observer = BackgroundMemoryObserver(
            repository = repo,
            memoryManager = null,
            scope = observerScope,
            isAutoLearningEnabled = { autoLearnEnabled }
        )

        val routineRes = observer.analyzeTurn("turn on flashlight", nowMillis = now)
        assertTrue(routineRes is BackgroundMemoryObserver.ObservationResult.Skipped)

        val moodRes = observer.analyzeTurn("aaj bahut sar dard hai", nowMillis = now)
        assertTrue(moodRes is BackgroundMemoryObserver.ObservationResult.MoodRecorded)
        val moodEntity = repo.getMemoriesByKey("mood_state").firstOrNull()
        assertNotNull(moodEntity)
        assertEquals(now + BackgroundMemoryObserver.MOOD_TTL_MILLIS, moodEntity!!.expiresAt)

        val durableRes = observer.analyzeTurn("my birthday is 15 August", nowMillis = now)
        assertTrue(durableRes is BackgroundMemoryObserver.ObservationResult.DurableLearned)
        val bdayEntity = repo.searchMemories("15 August").firstOrNull()
        assertNotNull(bdayEntity)
        assertNull("Durable facts must not expire", bdayEntity!!.expiresAt)

        autoLearnEnabled = false
        val disabledRes = observer.analyzeTurn("my name is Aarav", nowMillis = now)
        assertTrue(disabledRes is BackgroundMemoryObserver.ObservationResult.Skipped)

        // SessionBridgeManager: 48h window, max 2 loaded, clearSessionBridges preserves durable facts
        val bridgeMgr = SessionBridgeManager(repo, TaskContextStack())
        val baseTs = System.currentTimeMillis()
        // Old (>48h) bridge manually inserted
        repo.insertEntity(
            MemoryEntity(
                category = MemoryEntity.CATEGORY_SESSION_BRIDGE,
                key = "old_bridge",
                value = "Old stale session",
                rawText = "Old stale session",
                timestamp = baseTs - SessionBridgeManager.BRIDGE_WINDOW_MILLIS - 60_000L
            )
        )
        // Two recent bridges inside 48h window
        repo.insertEntity(
            MemoryEntity(
                category = MemoryEntity.CATEGORY_SESSION_BRIDGE,
                key = "bridge_1",
                value = "Discussed gym schedule",
                rawText = "Discussed gym schedule",
                timestamp = baseTs - 3_600_000L
            )
        )
        val latestBridge = bridgeMgr.generateAndSaveBridge(
            trigger = SessionBridgeManager.TRIGGER_STANDBY,
            recentTurns = listOf(ChatTurn(userTranscript = "Check battery", jarvisResponse = "Battery is 82%")),
            activePersona = "Jarvis",
            nowMillis = baseTs
        )
        assertNotNull(latestBridge)

        val loadedBridges = bridgeMgr.getRecentBridges(nowMillis = System.currentTimeMillis().coerceAtLeast(baseTs))
        assertEquals(2, loadedBridges.size)
        assertFalse(loadedBridges.any { it.key == "old_bridge" })

        val clearedCount = bridgeMgr.clearSessionBridges()
        assertEquals(3, clearedCount)
        assertEquals(0, bridgeMgr.getBridgeCount())
        assertTrue("Clearing Session Bridges must preserve durable birthday fact", repo.searchMemories("15 August").isNotEmpty())
    }

    @Test
    fun contextSynthesizerAndUiCoordinateParserWorkAcrossPersonas() {
        val venomSynth = ContextSynthesizerAgent(personalityProvider = { GeminiConstants.PERSONA_VENOM }, userNameProvider = { "Max" })
        val pausedVenom = venomSynth.synthesize(
            goal = "Open Settings",
            status = TaskOutcomeStatus.PAUSED_FOR_BARGE_IN,
            completedSteps = 1,
            totalSteps = 3,
            rawDetail = "",
            candidates = emptyList()
        )
        assertTrue(pausedVenom.contains("Hum ruk gaye hain"))

        val jarvisSynth = ContextSynthesizerAgent(personalityProvider = { GeminiConstants.PERSONA_JARVIS }, userNameProvider = { "Joy" })
        val confirmJarvis = jarvisSynth.synthesize(
            goal = "Pay bill",
            status = TaskOutcomeStatus.AWAITING_CONFIRMATION,
            completedSteps = 2,
            totalSteps = 3,
            rawDetail = "Pay ₹500 requires confirmation.",
            candidates = emptyList()
        )
        assertTrue(confirmJarvis.contains("ruko") && confirmJarvis.contains("Pay ₹500"))

        val coord = UiControllerAgent.parseCoordinateJson("""```json {"found": true, "x": 420, "y": 680, "confidence": 0.92, "label": "Confirm"} ```""")
        assertNotNull(coord)
        assertTrue(coord!!.found)
        assertEquals(420, coord.x)
        assertEquals(680, coord.y)
        assertEquals("Confirm", coord.label)
    }

    @Test
    fun hinglishNormalizerAppliedBeforeCommandAndOrchestratorRouting() = runBlocking {
        val rawDevanagari = "टॉर्च चालू करो"
        val normalized = HinglishNormalizer.normalizeForCommand(rawDevanagari)
        assertTrue("Expected normalized torch command, got '$normalized'", normalized.contains("torch") && normalized.contains("chalu"))
        val parsed = CommandParser.parse(normalized).command
        assertTrue(parsed is JarvisCommand.Flash && parsed.enabled)

        var seenNormalizedCmd = ""
        val orchestrator = AgentOrchestrator(
            commandFastPathExecutor = { cmd, normText ->
                seenNormalizedCmd = normText
                "Executed ${cmd::class.simpleName}"
            }
        )
        val res = orchestrator.executeGoal(rawDevanagari)
        assertTrue(res.success)
        assertEquals(normalized, seenNormalizedCmd)
        assertEquals("Original raw goal must stay preserved", rawDevanagari, res.goal)
    }

    @Test
    fun adaptiveStepBudgetAndConsecutiveNoOpWatchdogWorkCorrectly() = runBlocking {
        // Explicit complexity fields map to 4 / 10 / 18 and hard ceiling 25
        val (simpleC, simpleB) = TaskPlannerAgent.resolveComplexityAndBudget("SIMPLE", null, 2)
        assertEquals(CircuitBreakerState.TaskComplexity.SIMPLE, simpleC)
        assertEquals(4, simpleB)

        val (medC, medB) = TaskPlannerAgent.resolveComplexityAndBudget("MEDIUM", null, 6)
        assertEquals(CircuitBreakerState.TaskComplexity.MEDIUM, medC)
        assertEquals(10, medB)

        val (compC, compB) = TaskPlannerAgent.resolveComplexityAndBudget("COMPLEX", null, 14)
        assertEquals(CircuitBreakerState.TaskComplexity.COMPLEX, compC)
        assertEquals(18, compB)

        val (_, clampedB) = TaskPlannerAgent.resolveComplexityAndBudget("COMPLEX", 99, 2)
        assertEquals(CircuitBreakerState.ABSOLUTE_MAX_STEP_CEILING, clampedB)
        assertEquals(25, CircuitBreakerState.ABSOLUTE_MAX_STEP_CEILING)

        // Fallback inference from step count when complexity field is omitted
        val (inferredSimple, _) = TaskPlannerAgent.resolveComplexityAndBudget(null, null, 3)
        val (inferredMed, _) = TaskPlannerAgent.resolveComplexityAndBudget(null, null, 8)
        val (inferredComplex, _) = TaskPlannerAgent.resolveComplexityAndBudget(null, null, 15)
        assertEquals(CircuitBreakerState.TaskComplexity.SIMPLE, inferredSimple)
        assertEquals(CircuitBreakerState.TaskComplexity.MEDIUM, inferredMed)
        assertEquals(CircuitBreakerState.TaskComplexity.COMPLEX, inferredComplex)

        // 2-consecutive-no-op watchdog: 1st no-op gets 1 retry, 2nd consecutive no-op trips immediately
        val breaker = CircuitBreakerState(requestedMaxSteps = 10, complexity = CircuitBreakerState.TaskComplexity.MEDIUM)
        val s1 = PlannedStep(0, StepActionType.CLICK_UI, target = "BtnA")
        assertEquals(1, CircuitBreakerState.MAX_RETRIES_PER_STEP)
        assertTrue(breaker.beginAttempt(s1))
        assertEquals(
            CircuitBreakerState.BreakerDecision.ALLOW_RETRY,
            breaker.recordStepFailureOrNoOp(s1, "No screen change", isNoOp = true)
        )
        assertEquals(1, breaker.consecutiveNoOpSteps)
        assertTrue(breaker.beginAttempt(s1))
        assertEquals(
            CircuitBreakerState.BreakerDecision.TRIPPED,
            breaker.recordStepFailureOrNoOp(s1, "Still unchanged", isNoOp = true)
        )
        assertEquals(CircuitBreakerState.Status.TRIPPED, breaker.status)
        assertEquals(2, breaker.consecutiveNoOpSteps)
        assertTrue(breaker.buildEscalationBrief().contains("cancel karoon"))
    }

    @Test
    fun mainstreamDeepLinksAndTelegramAliasesWorkWithoutHardcodingCustomApps() {
        assertEquals(listOf("telegram"), AppLauncher.resolveAliasCandidates("telegram"))
        assertEquals(listOf("telegram"), AppLauncher.resolveAliasCandidates("tg"))
        assertEquals(listOf("telegram"), AppLauncher.resolveAliasCandidates("tele"))

        val tgUser = AppLauncher.resolveMainstreamDeepLink("https://t.me/rahul_dev")
        assertNotNull(tgUser)
        assertEquals("tg://resolve?domain=rahul_dev", tgUser!!.primaryUri)

        val tgMsgNoHandle = AppLauncher.resolveMainstreamDeepLink(
            targetOrQuery = "Telegram pe Rahul ko bol de",
            message = "10 min mein aata hoon"
        )
        assertNotNull(tgMsgNoHandle)
        assertTrue(tgMsgNoHandle!!.primaryUri.startsWith("tg://msg?text="))
        assertTrue(tgMsgNoHandle.requiresContactSelection)

        val igUser = AppLauncher.resolveMainstreamDeepLink("https://instagram.com/virat.kohli")
        assertNotNull(igUser)
        assertEquals("instagram://user?username=virat.kohli", igUser!!.primaryUri)

        val igDm = AppLauncher.resolveMainstreamDeepLink("Instagram pe Rahul ko dm karo")
        assertNotNull(igDm)
        assertEquals("instagram://direct-inbox", igDm!!.primaryUri)
        assertTrue(igDm.requiresContactSelection)

        val wa = AppLauncher.resolveMainstreamDeepLink("https://wa.me/919999999999?text=hello")
        assertNotNull(wa)
        assertEquals("whatsapp", wa!!.appKey)

        // Open-source/custom apps MUST NOT be hardcoded in AppLauncher or TaskPlannerAgent
        assertNull(AppLauncher.resolveMainstreamDeepLink("open Echo Music and play song"))
        assertNull(AppLauncher.resolveMainstreamDeepLink("open TubeHaus"))
        assertNull(TaskPlannerAgent.tryBuildMainstreamDeepLinkPlan("play song on Echo Music"))
        assertNull(TaskPlannerAgent.tryBuildMainstreamDeepLinkPlan("search video on TubeHaus"))

        // Mainstream deep-link plan builds cleanly
        val tgPlan = TaskPlannerAgent.tryBuildMainstreamDeepLinkPlan("open https://t.me/jarvis_channel")
        assertNotNull(tgPlan)
        assertEquals(StepActionType.OPEN_URL, tgPlan!!.steps.first().actionType)
        assertEquals("tg://resolve?domain=jarvis_channel", tgPlan.steps.first().target)
    }

    @Test
    fun uiControllerAdaptiveStabilizationExitsEarlyAndWaitsBeforeClickRetry() = runBlocking {
        val timeline = mutableListOf<String>()
        var inspectCalls = 0
        val delaysRecorded = mutableListOf<Long>()

        // 1. Exits early as soon as content loads and spinner clears
        val fastAgent = UiControllerAgent(
            openAppExecutor = { true to "Opened TestApp" },
            openUrlExecutor = { it },
            searchWebExecutor = { it },
            toggleScreenVisionExecutor = { true },
            systemToolFallback = { StepExecutionResult(it.stepIndex, false, "unused") },
            inspectScreenProvider = { _ ->
                inspectCalls++
                if (inspectCalls == 1) "App: com.test\nVisible Elements:\nLoading..."
                else "App: com.test\nVisible Elements:\n[#1] Home Feed"
            },
            isLoadingProvider = { inspectCalls == 1 },
            delayProvider = { ms -> delaysRecorded.add(ms) }
        )

        val summary = fastAgent.waitForUiStabilization(maxWaitMs = 3800L, pollIntervalMs = 350L)
        assertTrue(summary.contains("Home Feed"))
        assertEquals("Should exit early after single poll delay", listOf(350L), delaysRecorded)
        assertEquals(2, inspectCalls)

        // 2. Retry path in executeClickStep waits for stabilization BEFORE retrying click
        var clickInspectCalls = 0
        val retryAgent = UiControllerAgent(
            openAppExecutor = { true to "Opened" },
            openUrlExecutor = { it },
            searchWebExecutor = { it },
            toggleScreenVisionExecutor = { true },
            systemToolFallback = { StepExecutionResult(it.stepIndex, false, "unused") },
            inspectScreenProvider = { _ ->
                clickInspectCalls++
                timeline.add("inspect_$clickInspectCalls")
                if (clickInspectCalls == 1) "App: com.test\nVisible Elements:\nPlease wait..."
                else "App: com.test\nVisible Elements:\n[#5] Submit"
            },
            isLoadingProvider = { clickInspectCalls == 1 },
            delayProvider = { ms -> timeline.add("delay_$ms") },
            clickExecutor = { target, _, _, _ ->
                timeline.add("click_$target")
                TaskActionResult(success = true, message = "Clicked $target")
            },
            snapshotJpegProvider = { null }
        )

        val retryRes = retryAgent.executeStep(
            PlannedStep(0, StepActionType.CLICK_UI, target = "Submit"),
            attemptNumber = 2
        )
        assertTrue(retryRes.success)
        assertTrue(retryRes.recoveryUsed)
        assertEquals(listOf("inspect_1", "delay_350", "inspect_2", "click_Submit"), timeline)
    }

    @Test
    fun concurrentBackgroundTaskSupportsStatusCheckSingleTaskGuardAndCleanCancel() = runBlocking {
        val stepStarted = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        val backgroundUpdate = CompletableDeferred<String>()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val orchestrator = AgentOrchestrator(
            taskContextStack = TaskContextStack(),
            plannerDelegate = AgentOrchestrator.PlannerDelegate { goal, _, _ ->
                TaskPlan(
                    goal = goal,
                    summary = goal,
                    estimatedMaxSteps = 4,
                    complexity = CircuitBreakerState.TaskComplexity.SIMPLE,
                    steps = listOf(
                        PlannedStep(0, StepActionType.CLICK_UI, target = "StepOne", description = "Open chat"),
                        PlannedStep(1, StepActionType.COMPLETE, description = "Done")
                    )
                )
            },
            uiStepDelegate = AgentOrchestrator.UiStepDelegate { step, _ ->
                if (step.stepIndex == 0) {
                    stepStarted.complete(Unit)
                    allowFinish.await()
                }
                StepExecutionResult(step.stepIndex, success = true, message = "Completed ${step.target}")
            },
            backgroundTaskScope = scope,
            backgroundTaskUpdateListener = { res ->
                backgroundUpdate.complete(res.spokenBrief)
            }
        )

        // Intent helpers recognize Hinglish status and cancel phrases
        assertTrue(AgentOrchestrator.isStatusQueryIntent("kaam kahan tak pahuncha?"))
        assertTrue(AgentOrchestrator.isStatusQueryIntent("hua kya"))
        assertTrue(AgentOrchestrator.isCancelTaskIntent("ruk ja"))
        assertTrue(AgentOrchestrator.isCancelTaskIntent("band kar"))
        assertTrue(AgentOrchestrator.isCancelTaskIntent("cancel"))
        assertFalse(AgentOrchestrator.isCancelTaskIntent("yaar aaj mausam mast hai"))

        // 1. Returns immediately with STARTED status
        val startResp = orchestrator.routeToolCall(
            ToolExecutionRequest(
                callId = "bg1",
                toolName = "execute_autonomous_task",
                args = mapOf("goal" to "check telegram messages")
            )
        )
        assertTrue(startResp.success)
        assertEquals("STARTED", startResp.payload["status"])
        stepStarted.await()
        assertTrue(orchestrator.isTaskRunning())

        // 2. Second concurrent task is blocked with BUSY status (1 active task at a time)
        val busyResp = orchestrator.routeToolCall(
            ToolExecutionRequest(
                callId = "bg2",
                toolName = "execute_autonomous_task",
                args = mapOf("goal" to "another task")
            )
        )
        assertFalse(busyResp.success)
        assertEquals("BUSY", busyResp.payload["status"])

        // 3. Status query responds instantly without blocking or cancelling
        val statusResp = orchestrator.routeToolCall(
            ToolExecutionRequest(callId = "st1", toolName = "get_task_status")
        )
        assertTrue(statusResp.success)
        assertEquals(BackgroundTaskLifecycle.RUNNING.name, statusResp.payload["status"])
        assertTrue(statusResp.message.contains("1/2"))

        // 4. Allowing task to finish emits background update brief cleanly
        allowFinish.complete(Unit)
        val finalBrief = backgroundUpdate.await()
        assertTrue(finalBrief.isNotBlank())
        assertEquals(BackgroundTaskLifecycle.COMPLETED, orchestrator.activeTaskStatus.value.status)

        // 5. Start another long task and cleanly cancel it via cancelActiveTask
        val secondStarted = CompletableDeferred<Unit>()
        val cancelOrchestrator = AgentOrchestrator(
            taskContextStack = TaskContextStack(),
            plannerDelegate = AgentOrchestrator.PlannerDelegate { goal, _, _ ->
                TaskPlan(
                    goal = goal,
                    estimatedMaxSteps = 4,
                    complexity = CircuitBreakerState.TaskComplexity.SIMPLE,
                    steps = listOf(PlannedStep(0, StepActionType.WAIT_LOADING, target = "Screen"))
                )
            },
            uiStepDelegate = AgentOrchestrator.UiStepDelegate { step, _ ->
                secondStarted.complete(Unit)
                delay(10_000L)
                StepExecutionResult(step.stepIndex, true, "done")
            },
            backgroundTaskScope = scope
        )
        val start2 = cancelOrchestrator.startBackgroundGoal("wait on loading screen")
        assertTrue(start2.success)
        secondStarted.await()
        assertTrue(cancelOrchestrator.cancelActiveTask("User said ruk ja"))
        assertEquals(BackgroundTaskLifecycle.CANCELLED, cancelOrchestrator.activeTaskStatus.value.status)
    }
}
