package com.jarvis.assistant.agents.workers

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.jarvis.assistant.agents.core.AgentOrchestrator
import com.jarvis.assistant.agents.core.CircuitBreakerState
import com.jarvis.assistant.agents.core.PlannedStep
import com.jarvis.assistant.agents.core.RiskTier
import com.jarvis.assistant.agents.core.StepActionType
import com.jarvis.assistant.agents.core.SubAgentPrompts
import com.jarvis.assistant.agents.core.TaskPlan
import com.jarvis.assistant.automation.command.HinglishNormalizer
import com.jarvis.assistant.automation.safety.ExecutionSafetyGate
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.network.LiveModelDiscoveryClient
import com.jarvis.assistant.util.AppLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Specialized Deep Brain Sub-Agent that converts complex, multi-step, or indirect
 * Hinglish/English goals into a tight deterministic [TaskPlan].
 *
 * Priority order:
 *  1. Matching User-Taught Skills & Rules from Memory Core (0ms local replay if structured steps exist).
 *  2. Gemini Deep Brain REST JSON planning (`SubAgentPrompts.TASK_PLANNER_PROMPT`).
 */
class TaskPlannerAgent(
    private val apiKeyProvider: () -> String,
    private val customGatewayUrlProvider: () -> String = { "" },
    private val deepBrainModelsProvider: () -> List<String> = { emptyList() },
    private val installedAppHintsProvider: () -> String = { "" },
    private val httpClient: OkHttpClient = defaultClient()
) : AgentOrchestrator.PlannerDelegate {

    companion object {
        private const val TAG = "TaskPlannerAgent"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val FALLBACK_PLANNER_MODELS = listOf(
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite"
        )

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        fun fromPreferences(preferences: AppPreferences, context: Context? = null): TaskPlannerAgent {
            val hintsProvider: () -> String = {
                if (context == null) "" else collectInstalledAppHints(context)
            }
            return TaskPlannerAgent(
                apiKeyProvider = { preferences.apiKey.trim() },
                customGatewayUrlProvider = { preferences.customGatewayUrl.trim() },
                deepBrainModelsProvider = { preferences.getDiscoveredDeepBrainModels() },
                installedAppHintsProvider = hintsProvider
            )
        }

        private fun collectInstalledAppHints(context: Context): String {
            return try {
                val pm = context.packageManager
                val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                    addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                }
                val resolved = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                resolved.mapNotNull { it.loadLabel(pm)?.toString()?.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .take(45)
                    .joinToString(", ")
            } catch (_: Exception) {
                ""
            }
        }

        private fun logI(msg: String) {
            try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
        }

        private fun logW(msg: String) {
            try { Log.w(TAG, msg) } catch (_: RuntimeException) {}
        }

        /**
         * Resolves adaptive [CircuitBreakerState.TaskComplexity] and clamped step budget:
         *  - Uses planner's explicit `complexity` field when present.
         *  - Falls back locally based on step count / estimated steps (SIMPLE=4, MEDIUM=10, COMPLEX=18).
         *  - Always enforces [1, ABSOLUTE_MAX_STEP_CEILING] (25).
         */
        fun resolveComplexityAndBudget(
            rawComplexity: String?,
            rawEstimatedSteps: Int?,
            stepCount: Int
        ): Pair<CircuitBreakerState.TaskComplexity, Int> {
            val explicit = CircuitBreakerState.TaskComplexity.fromString(rawComplexity)
            val inferred = explicit ?: CircuitBreakerState.TaskComplexity.inferFromStepCount(
                maxOf(stepCount, rawEstimatedSteps ?: 0).coerceAtLeast(1)
            )
            val requested = rawEstimatedSteps?.takeIf { it > 0 } ?: inferred.stepBudget
            val budget = maxOf(requested, stepCount.coerceAtLeast(1))
                .coerceIn(1, CircuitBreakerState.ABSOLUTE_MAX_STEP_CEILING)
            return inferred to budget
        }

        /**
         * Builds a 0ms deep-link shortcut plan ONLY for mainstream apps (WhatsApp, Telegram, Instagram).
         * Custom/open-source apps (e.g. Echo Music, TubeHaus) are NOT hardcoded and return null.
         */
        fun tryBuildMainstreamDeepLinkPlan(goal: String): TaskPlan? {
            val clean = HinglishNormalizer.normalizeForCommand(goal)
            if (clean.isBlank()) return null

            val route = AppLauncher.resolveMainstreamDeepLink(clean) ?: return null
            val steps = mutableListOf<PlannedStep>()
            steps.add(
                PlannedStep(
                    stepIndex = 0,
                    actionType = StepActionType.OPEN_URL,
                    target = route.primaryUri,
                    value = route.fallbackPackage.orEmpty(),
                    description = route.description.ifBlank { "Open ${route.appKey} deep link" }
                )
            )
            return TaskPlan(
                goal = goal,
                summary = route.description.ifBlank { "Open ${route.appKey} shortcut" },
                estimatedMaxSteps = CircuitBreakerState.SIMPLE_MAX_STEPS,
                complexity = CircuitBreakerState.TaskComplexity.SIMPLE,
                requiresScreenVision = route.requiresContactSelection,
                steps = steps
            )
        }

        /**
         * Strips optional markdown code fences and parses a Deep Brain JSON plan into [TaskPlan].
         */
        fun parsePlanJson(
            goal: String,
            rawJson: String,
            usedTaughtSkill: String? = null
        ): TaskPlan {
            val cleaned = stripMarkdownCodeFences(rawJson)
            if (cleaned.isBlank()) {
                return TaskPlan(goal = goal, summary = "Empty planner output", steps = emptyList())
            }

            return try {
                val root = JSONObject(cleaned)
                val summary = root.optString("summary", goal).trim().ifBlank { goal }
                val rawComplexity = root.optString("complexity", "").takeIf { it.isNotBlank() }
                val rawEstimated = if (root.has("estimated_max_steps") && !root.isNull("estimated_max_steps")) {
                    root.optInt("estimated_max_steps")
                } else {
                    null
                }
                val requiresVision = root.optBoolean("requires_screen_vision", false)
                val stepsArr = root.optJSONArray("steps") ?: JSONArray()

                val parsedSteps = mutableListOf<PlannedStep>()
                val limit = minOf(stepsArr.length(), CircuitBreakerState.ABSOLUTE_MAX_STEP_CEILING)
                for (i in 0 until limit) {
                    val obj = stepsArr.optJSONObject(i) ?: continue
                    val rawAction = obj.optString("action", "").trim()
                    val actionType = parseActionType(rawAction) ?: continue
                    val target = obj.optString("target", "").trim()
                    val value = obj.optString("value", "").trim()
                    val description = obj.optString("description", "").trim()
                    val rawTier = obj.optString("safety_tier", "SAFE").trim().uppercase(Locale.ROOT)
                    val matchedRisk = ExecutionSafetyGate.findMatchedRisk(target, description)
                    val safetyTier = when {
                        rawTier == "HIGH_RISK" || matchedRisk != null -> RiskTier.HIGH_RISK
                        rawTier == "PREFERENCE_BOUND" -> RiskTier.PREFERENCE_BOUND
                        else -> RiskTier.SAFE
                    }
                    val stepVision = obj.optBoolean("requires_screen_vision", requiresVision && actionType in setOf(
                        StepActionType.CLICK_UI,
                        StepActionType.GESTURE,
                        StepActionType.INSPECT_SCREEN
                    ))
                    parsedSteps.add(
                        PlannedStep(
                            stepIndex = parsedSteps.size,
                            actionType = actionType,
                            target = target,
                            value = value,
                            description = description,
                            requiresScreenVision = stepVision,
                            safetyTier = safetyTier,
                            xNorm = if (obj.has("x") && !obj.isNull("x")) obj.optInt("x").coerceIn(0, 1000) else null,
                            yNorm = if (obj.has("y") && !obj.isNull("y")) obj.optInt("y").coerceIn(0, 1000) else null,
                            submit = obj.optBoolean("submit", false),
                            clearExisting = obj.optBoolean("clear_existing", false),
                            longPress = obj.optBoolean("long_press", false)
                        )
                    )
                }

                val (complexity, clampedMax) = resolveComplexityAndBudget(
                    rawComplexity = rawComplexity,
                    rawEstimatedSteps = rawEstimated,
                    stepCount = parsedSteps.size
                )

                TaskPlan(
                    goal = goal,
                    summary = summary,
                    estimatedMaxSteps = clampedMax,
                    complexity = complexity,
                    requiresScreenVision = requiresVision || parsedSteps.any { it.requiresScreenVision },
                    usedTaughtSkill = usedTaughtSkill,
                    steps = parsedSteps
                )
            } catch (e: Exception) {
                logW("Failed parsing planner JSON: ${e.message}")
                TaskPlan(goal = goal, summary = "Invalid planner JSON", steps = emptyList())
            }
        }

        /**
         * Attempts 0ms deterministic plan construction from a user-taught skill's
         * `Tool Execution Sequence:` block when it matches the user's goal.
         */
        fun tryBuildPlanFromTaughtSkill(goal: String, taughtSkillsPrompt: String): TaskPlan? {
            if (taughtSkillsPrompt.isBlank()) return null

            // 1. Direct JSON plan embedded in taughtSkillsPrompt
            val trimmed = taughtSkillsPrompt.trim()
            if (trimmed.startsWith("{") && trimmed.contains("\"steps\"")) {
                val parsed = parsePlanJson(goal, trimmed, usedTaughtSkill = "EmbeddedSkillJson")
                if (parsed.steps.isNotEmpty()) return parsed
            }

            // 2. Look for `Tool Execution Sequence: ...` inside a matching skill block
            val blocks = taughtSkillsPrompt.split(Regex("(?=Task:\\s*\")"))
            val goalTokens = HinglishNormalizer.normalizeForMemoryIndex(goal)
                .split(" ")
                .filter { it.length >= 3 }
                .toSet()

            for (block in blocks) {
                val taskMatch = Regex("Task:\\s*\"([^\"]+)\"").find(block) ?: continue
                val taskTitle = taskMatch.groupValues[1].trim()
                val titleTokens = HinglishNormalizer.normalizeForMemoryIndex(taskTitle)
                    .split(" ")
                    .filter { it.length >= 3 }
                    .toSet()
                val overlap = goalTokens.intersect(titleTokens).size
                val directMatch = goal.contains(taskTitle, ignoreCase = true) ||
                    taskTitle.contains(goal, ignoreCase = true) ||
                    (titleTokens.isNotEmpty() && overlap >= minOf(2, titleTokens.size))

                if (!directMatch) continue

                val seqLine = block.lineSequence()
                    .firstOrNull { it.trim().startsWith("Tool Execution Sequence:", ignoreCase = true) }
                    ?.substringAfter(":", "")
                    ?.trim()
                    ?: continue

                val steps = parseToolSequenceLine(seqLine)
                if (steps.isNotEmpty()) {
                    val (skillComplexity, skillBudget) = resolveComplexityAndBudget(
                        rawComplexity = null,
                        rawEstimatedSteps = steps.size,
                        stepCount = steps.size
                    )
                    return TaskPlan(
                        goal = goal,
                        summary = "Following user-taught skill: $taskTitle",
                        estimatedMaxSteps = skillBudget,
                        complexity = skillComplexity,
                        requiresScreenVision = steps.any { it.actionType == StepActionType.CLICK_UI },
                        usedTaughtSkill = taskTitle,
                        steps = steps
                    )
                }
            }
            return null
        }

        private fun parseToolSequenceLine(seqLine: String): List<PlannedStep> {
            val tokens = seqLine.split("->").map { it.trim() }.filter { it.isNotBlank() }
            val steps = mutableListOf<PlannedStep>()
            for (token in tokens) {
                if (steps.size >= CircuitBreakerState.ABSOLUTE_MAX_STEP_CEILING) break
                val idx = steps.size
                when {
                    token.startsWith("open_app(", ignoreCase = true) -> {
                        val appName = extractNamedArg(token, "app_name")
                        if (appName.isNotBlank()) {
                            steps.add(PlannedStep(idx, StepActionType.OPEN_APP, target = appName, description = "Open $appName"))
                        }
                    }
                    token.startsWith("click_ui_element(", ignoreCase = true) -> {
                        val targetName = extractNamedArg(token, "target_name")
                        val desc = extractNamedArg(token, "description")
                        val longPress = desc.contains("long", ignoreCase = true)
                        val risk = ExecutionSafetyGate.findMatchedRisk(targetName, desc)
                        if (targetName.isNotBlank()) {
                            steps.add(
                                PlannedStep(
                                    stepIndex = idx,
                                    actionType = StepActionType.CLICK_UI,
                                    target = targetName,
                                    description = desc.ifBlank { "Tap $targetName" },
                                    safetyTier = if (risk != null) RiskTier.HIGH_RISK else RiskTier.SAFE,
                                    longPress = longPress
                                )
                            )
                        }
                    }
                    token.startsWith("type_text(", ignoreCase = true) -> {
                        val text = extractNamedArg(token, "text")
                        val targetField = extractNamedArg(token, "target_input_name")
                        if (text.isNotBlank()) {
                            steps.add(
                                PlannedStep(
                                    stepIndex = idx,
                                    actionType = StepActionType.TYPE_TEXT,
                                    target = targetField,
                                    value = text,
                                    description = "Type '$text'"
                                )
                            )
                        }
                    }
                    token.startsWith("scroll_screen(", ignoreCase = true) -> {
                        val dir = extractNamedArg(token, "direction").ifBlank { "down" }
                        steps.add(PlannedStep(idx, StepActionType.SCROLL, target = dir, description = "Scroll $dir"))
                    }
                    token.startsWith("task_completed", ignoreCase = true) -> {
                        steps.add(PlannedStep(idx, StepActionType.COMPLETE, description = "Taught workflow completed."))
                    }
                }
            }
            return steps
        }

        private fun extractNamedArg(call: String, argName: String): String {
            val match = Regex("""\b$argName\s*=\s*"([^"]*)"""").find(call)
            return match?.groupValues?.getOrNull(1)?.trim().orEmpty()
        }

        private fun stripMarkdownCodeFences(raw: String): String {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("```")) {
                val firstBrace = trimmed.indexOf('{')
                val lastBrace = trimmed.lastIndexOf('}')
                return if (firstBrace >= 0 && lastBrace > firstBrace) {
                    trimmed.substring(firstBrace, lastBrace + 1)
                } else {
                    trimmed
                }
            }
            val withoutFence = trimmed
                .removePrefix("```json")
                .removePrefix("```JSON")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val firstBrace = withoutFence.indexOf('{')
            val lastBrace = withoutFence.lastIndexOf('}')
            return if (firstBrace >= 0 && lastBrace > firstBrace) {
                withoutFence.substring(firstBrace, lastBrace + 1)
            } else {
                withoutFence
            }
        }

        private fun parseActionType(rawAction: String): StepActionType? {
            return when (rawAction.uppercase(Locale.ROOT).replace("-", "_")) {
                "OPEN_APP", "LAUNCH_APP" -> StepActionType.OPEN_APP
                "CLICK_UI", "CLICK", "TAP", "CLICK_UI_ELEMENT" -> StepActionType.CLICK_UI
                "GESTURE", "PERFORM_GESTURE", "SWIPE" -> StepActionType.GESTURE
                "TYPE_TEXT", "TYPE", "INPUT_TEXT" -> StepActionType.TYPE_TEXT
                "SCROLL", "SCROLL_SCREEN" -> StepActionType.SCROLL
                "PRESS_KEY", "KEY", "SYSTEM_KEY" -> StepActionType.PRESS_KEY
                "INSPECT_SCREEN", "INSPECT" -> StepActionType.INSPECT_SCREEN
                "SYSTEM_TOGGLE", "TOGGLE_SETTING" -> StepActionType.SYSTEM_TOGGLE
                "MEDIA_PLAY", "PLAY_MEDIA" -> StepActionType.MEDIA_PLAY
                "CALL", "PHONE_CALL" -> StepActionType.CALL
                "MESSAGE", "SEND_MESSAGE" -> StepActionType.MESSAGE
                "OPEN_URL", "OPEN_WEBSITE" -> StepActionType.OPEN_URL
                "SEARCH_WEB", "SEARCH" -> StepActionType.SEARCH_WEB
                "TOGGLE_SCREEN_VISION", "SCREEN_VISION" -> StepActionType.TOGGLE_SCREEN_VISION
                "WAIT_LOADING", "WAIT" -> StepActionType.WAIT_LOADING
                "COMPLETE", "DONE", "TASK_COMPLETED" -> StepActionType.COMPLETE
                else -> null
            }
        }
    }

    override suspend fun buildPlan(
        goal: String,
        taughtSkillsPrompt: String,
        currentScreenSummary: String
    ): TaskPlan = withContext(Dispatchers.IO) {
        // 1. Check User-Taught Skills first (0ms replay, highest priority)
        tryBuildPlanFromTaughtSkill(goal, taughtSkillsPrompt)?.let { skillPlan ->
            logI("Matched taught skill '${skillPlan.usedTaughtSkill}' (${skillPlan.steps.size} steps)")
            return@withContext skillPlan
        }

        // 2. Mainstream app deep-link shortcuts (WhatsApp, Telegram, Instagram only)
        tryBuildMainstreamDeepLinkPlan(goal)?.let { deepLinkPlan ->
            logI("Matched mainstream deep-link shortcut: ${deepLinkPlan.summary}")
            return@withContext deepLinkPlan
        }

        val apiKey = apiKeyProvider().trim()
        if (apiKey.isBlank()) {
            return@withContext TaskPlan(
                goal = goal,
                summary = "API key is missing for TaskPlannerAgent.",
                steps = emptyList()
            )
        }

        val baseUrl = LiveModelDiscoveryClient.normalizeGatewayBaseUrl(customGatewayUrlProvider())
        val modelChain = (deepBrainModelsProvider() + FALLBACK_PLANNER_MODELS)
            .map { it.removePrefix("models/").trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val payloadJson = buildPlannerRequestPayload(
            goal = goal,
            taughtSkillsPrompt = taughtSkillsPrompt,
            installedApps = installedAppHintsProvider(),
            screenSummary = currentScreenSummary
        )

        for (modelId in modelChain) {
            val url = "$baseUrl/v1beta/models/$modelId:generateContent?key=${java.net.URLEncoder.encode(apiKey, "UTF-8")}"
            try {
                val req = Request.Builder()
                    .url(url)
                    .post(payloadJson.toRequestBody(JSON_MEDIA))
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        logW("Planner model '$modelId' failed with HTTP ${resp.code}")
                        return@use
                    }
                    val text = extractCandidateText(body)
                    if (text.isNotBlank()) {
                        val parsed = parsePlanJson(goal, text)
                        if (parsed.steps.isNotEmpty()) {
                            logI("Built ${parsed.steps.size}-step plan via $modelId (vision=${parsed.requiresScreenVision})")
                            return@withContext parsed
                        }
                    }
                }
            } catch (e: Exception) {
                logW("Planner request failed on $modelId: ${e.message}")
            }
        }

        TaskPlan(
            goal = goal,
            summary = "Could not synthesize an executable plan for '$goal'.",
            steps = emptyList()
        )
    }

    private fun buildPlannerRequestPayload(
        goal: String,
        taughtSkillsPrompt: String,
        installedApps: String,
        screenSummary: String
    ): String {
        val userPayload = JSONObject().apply {
            put("goal", goal)
            put("taught_skills", taughtSkillsPrompt.ifBlank { "None" })
            put("installed_apps", installedApps.ifBlank { "Standard Android apps" })
            put("screen_state", screenSummary.ifBlank { "Not inspected yet" })
        }.toString()

        return JSONObject().apply {
            put("system_instruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", SubAgentPrompts.TASK_PLANNER_PROMPT)))
            })
            put("contents", JSONArray().put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", userPayload)))
                }
            ))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.1)
                put("responseMimeType", "application/json")
            })
        }.toString()
    }

    private fun extractCandidateText(responseBody: String): String {
        return try {
            val root = JSONObject(responseBody)
            val candidates = root.optJSONArray("candidates") ?: return ""
            val first = candidates.optJSONObject(0) ?: return ""
            val content = first.optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val partText = parts.optJSONObject(i)?.optString("text", "").orEmpty()
                if (partText.isNotBlank()) sb.append(partText)
            }
            sb.toString().trim()
        } catch (_: Exception) {
            ""
        }
    }
}
