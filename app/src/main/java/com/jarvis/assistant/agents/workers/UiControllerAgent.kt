package com.jarvis.assistant.agents.workers

import android.util.Base64
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.agents.core.AgentOrchestrator
import com.jarvis.assistant.agents.core.PlannedStep
import com.jarvis.assistant.agents.core.StepActionType
import com.jarvis.assistant.agents.core.StepExecutionResult
import com.jarvis.assistant.agents.core.SubAgentPrompts
import com.jarvis.assistant.automation.safety.ExecutionSafetyGate
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.network.LiveModelDiscoveryClient
import com.jarvis.assistant.util.AppLauncher
import com.jarvis.assistant.vision.ScreenCaptureManager
import com.jarvis.assistant.vision.TaskActionResult
import com.jarvis.assistant.vision.VisualTaskOrchestrator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Specialized UI Controller Sub-Agent.
 *
 * Attempt 1: Deterministic Accessibility tree grounding via [VisualTaskOrchestrator].
 * Attempt 2 (when Attempt 1 fails/no-ops): Gemini Vision REST coordinate grounding
 * against live JPEG screen frame + strict Safety Gate check.
 */
class UiControllerAgent(
    private val visualOrchestrator: VisualTaskOrchestrator = VisualTaskOrchestrator.getInstance(),
    private val screenCaptureManager: ScreenCaptureManager = ScreenCaptureManager.getInstance(),
    private val apiKeyProvider: () -> String = { "" },
    private val customGatewayUrlProvider: () -> String = { "" },
    private val visionModelsProvider: () -> List<String> = { emptyList() },
    private val openAppExecutor: suspend (String) -> Pair<Boolean, String>,
    private val openUrlExecutor: (String) -> String,
    private val searchWebExecutor: (String) -> String,
    private val toggleScreenVisionExecutor: (Boolean) -> Boolean,
    private val systemToolFallback: suspend (PlannedStep) -> StepExecutionResult,
    private val httpClient: OkHttpClient = defaultClient(),
    private val inspectScreenProvider: suspend (Boolean) -> String = { waitForContent ->
        visualOrchestrator.inspectScreen(waitForContent = waitForContent)
    },
    private val isLoadingProvider: () -> Boolean = {
        visualOrchestrator.isCurrentlyLoading()
    },
    private val delayProvider: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val clickExecutor: suspend (String, String, Boolean, Boolean) -> TaskActionResult = { target, desc, isToggle, longPress ->
        visualOrchestrator.handleClick(
            targetName = target,
            description = desc,
            isToggle = isToggle,
            longPress = longPress
        )
    },
    private val snapshotJpegProvider: () -> ByteArray? = {
        screenCaptureManager.captureSnapshotJpeg(75)
    }
) : AgentOrchestrator.UiStepDelegate {

    data class VisualCoordinateMatch(
        val found: Boolean,
        val x: Int,
        val y: Int,
        val confidence: Double,
        val label: String
    )

    companion object {
        private const val TAG = "UiControllerAgent"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val FALLBACK_VISION_MODELS = listOf(
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite"
        )

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(16, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        const val DEFAULT_MAX_WAIT_MS = 3800L
        const val DEFAULT_POLL_INTERVAL_MS = 350L

        private val LOADING_SUMMARY_HINTS = listOf(
            "loading", "please wait", "fetching", "connecting", "progressbar", "spinner"
        )

        /**
         * Determines whether a screen summary shows loaded UI content with no active loading state.
         */
        fun isScreenSummaryStabilized(summary: String, activeSpinner: Boolean = false): Boolean {
            if (activeSpinner) return false
            val trimmed = summary.trim()
            if (trimmed.isEmpty()) return false
            if (trimmed.startsWith("Screen context unavailable", ignoreCase = true)) return false
            val lower = trimmed.lowercase(Locale.ROOT)
            if (LOADING_SUMMARY_HINTS.any { lower.contains(it) }) return false
            // Must have meaningful visible content (not just an empty "Visible Elements:" header)
            val afterHeader = if (trimmed.contains("Visible Elements:", ignoreCase = true)) {
                trimmed.substringAfter("Visible Elements:").trim()
            } else {
                trimmed
            }
            return afterHeader.isNotBlank()
        }

        fun fromApp(app: JarvisApp): UiControllerAgent {
            return UiControllerAgent(
                visualOrchestrator = VisualTaskOrchestrator.getInstance(),
                screenCaptureManager = ScreenCaptureManager.getInstance(),
                apiKeyProvider = { app.preferences.apiKey.trim() },
                customGatewayUrlProvider = { app.preferences.customGatewayUrl.trim() },
                visionModelsProvider = { app.preferences.getDiscoveredDeepBrainModels() },
                openAppExecutor = { appName ->
                    val deepLink = AppLauncher.resolveMainstreamDeepLink(appName)
                    if (deepLink != null && (appName.contains("://") || appName.contains("t.me/", ignoreCase = true) || appName.contains("instagram.com/", ignoreCase = true) || appName.contains("wa.me/", ignoreCase = true))) {
                        val launched = AppLauncher.openDeepLink(app, deepLink.primaryUri, deepLink.fallbackPackage, deepLink.fallbackWebUrl)
                        launched to if (launched) "${deepLink.description}." else "Failed to open deep link for $appName."
                    } else {
                        when (val openRes = AppLauncher.openAppResult(app, appName, null)) {
                            is AppLauncher.OpenAppResult.Success -> true to "Opened ${openRes.app.label}."
                            is AppLauncher.OpenAppResult.MultipleFound -> {
                                val names = openRes.matches.mapIndexed { idx, info -> "${idx + 1}. ${info.label}" }.joinToString(", ")
                                false to "Multiple apps found for '$appName': $names"
                            }
                            is AppLauncher.OpenAppResult.NotFound -> false to "App '${openRes.appName}' was not found on this device."
                            is AppLauncher.OpenAppResult.Failure -> false to "Failed to open $appName."
                        }
                    }
                },
                openUrlExecutor = { url ->
                    val deepLink = AppLauncher.resolveMainstreamDeepLink(url)
                    if (deepLink != null && AppLauncher.openDeepLink(app, deepLink.primaryUri, deepLink.fallbackPackage, deepLink.fallbackWebUrl)) {
                        "Opened ${deepLink.description}."
                    } else {
                        app.phoneControlManager.openUrl(url)
                    }
                },
                searchWebExecutor = { q -> app.phoneControlManager.searchWeb(q) },
                toggleScreenVisionExecutor = { enabled -> JarvisConversationService.requestAutoScreenVision(enabled) },
                systemToolFallback = { step ->
                    val msg = "Unsupported OS step inside UI controller: ${step.actionType}"
                    StepExecutionResult(stepIndex = step.stepIndex, success = false, message = msg)
                }
            )
        }

        private fun logI(msg: String) {
            try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
        }

        private fun logW(msg: String) {
            try { Log.w(TAG, msg) } catch (_: RuntimeException) {}
        }

        /**
         * Parses normalized (0..1000) coordinate JSON returned by Gemini Vision.
         */
        fun parseCoordinateJson(rawJson: String): VisualCoordinateMatch? {
            val cleaned = rawJson.trim()
                .removePrefix("```json")
                .removePrefix("```JSON")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            val jsonSlice = if (start >= 0 && end > start) cleaned.substring(start, end + 1) else cleaned
            if (jsonSlice.isBlank()) return null

            return try {
                val obj = JSONObject(jsonSlice)
                val found = obj.optBoolean("found", false)
                val x = obj.optInt("x", -1)
                val y = obj.optInt("y", -1)
                val confidence = obj.optDouble("confidence", 0.0)
                val label = obj.optString("label", "").trim()
                if (!found || x !in 0..1000 || y !in 0..1000) {
                    VisualCoordinateMatch(false, 0, 0, confidence, label)
                } else {
                    VisualCoordinateMatch(true, x, y, confidence, label)
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * Adaptive UI stabilization wait: polls screen state every [pollIntervalMs] and exits early
     * as soon as visible content is loaded with no active progress/loading indicator.
     * Patient up to [maxWaitMs] (~3.8s) on slow screens.
     */
    suspend fun waitForUiStabilization(
        maxWaitMs: Long = DEFAULT_MAX_WAIT_MS,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS
    ): String {
        val safeMax = maxWaitMs.coerceAtLeast(0L)
        val safeInterval = pollIntervalMs.coerceAtLeast(1L)
        var elapsed = 0L
        var latestSummary = inspectScreenProvider(false)

        while (true) {
            val loading = try {
                isLoadingProvider()
            } catch (_: Exception) {
                false
            }
            if (isScreenSummaryStabilized(latestSummary, activeSpinner = loading)) {
                return latestSummary
            }
            if (elapsed >= safeMax) {
                return latestSummary
            }
            val sleepMs = minOf(safeInterval, safeMax - elapsed)
            delayProvider(sleepMs)
            elapsed += sleepMs
            latestSummary = inspectScreenProvider(false)
        }
    }

    override suspend fun executeStep(step: PlannedStep, attemptNumber: Int): StepExecutionResult = withContext(Dispatchers.IO) {
        when (step.actionType) {
            StepActionType.OPEN_APP -> {
                val appTarget = step.target.ifBlank { step.value }
                val (ok, msg) = openAppExecutor(appTarget)
                val summary = if (ok) waitForUiStabilization() else ""
                StepExecutionResult(
                    stepIndex = step.stepIndex,
                    success = ok,
                    message = msg,
                    screenStateSummary = summary
                )
            }

            StepActionType.CLICK_UI -> executeClickStep(step, attemptNumber)

            StepActionType.GESTURE -> {
                val action = step.value.ifBlank { "tap" }.lowercase(Locale.ROOT)
                val (x, y) = resolveCoordinates(step)
                val res = visualOrchestrator.handleGesture(action = action, x = x, y = y)
                StepExecutionResult(
                    stepIndex = step.stepIndex,
                    success = res.success,
                    message = res.message,
                    isNoOp = res.isNoOp,
                    requiresDisambiguation = res.requiresDisambiguation,
                    requiresConfirmation = res.requiresUserConfirmation,
                    candidates = res.candidates,
                    screenStateSummary = res.currentStateSummary
                )
            }

            StepActionType.TYPE_TEXT -> {
                val textToType = step.value.ifBlank { step.target }
                val inputName = if (step.value.isNotBlank() && step.target.isNotBlank()) step.target else null
                val res = visualOrchestrator.handleType(
                    text = textToType,
                    targetInputName = inputName,
                    submit = step.submit,
                    clearExisting = step.clearExisting
                )
                StepExecutionResult(
                    stepIndex = step.stepIndex,
                    success = res.success,
                    message = res.message,
                    isNoOp = res.isNoOp,
                    requiresDisambiguation = res.requiresDisambiguation,
                    requiresConfirmation = res.requiresUserConfirmation,
                    candidates = res.candidates,
                    screenStateSummary = res.currentStateSummary
                )
            }

            StepActionType.SCROLL -> {
                val dir = step.target.ifBlank { "down" }
                val dist = step.value.ifBlank { "small" }
                val res = visualOrchestrator.handleScroll(dir, dist)
                StepExecutionResult(
                    stepIndex = step.stepIndex,
                    success = res.success,
                    message = res.message,
                    screenStateSummary = res.currentStateSummary
                )
            }

            StepActionType.PRESS_KEY -> {
                val key = step.target.ifBlank { step.value.ifBlank { "back" } }
                val res = visualOrchestrator.handleKey(key)
                StepExecutionResult(
                    stepIndex = step.stepIndex,
                    success = res.success,
                    message = res.message,
                    screenStateSummary = res.currentStateSummary
                )
            }

            StepActionType.INSPECT_SCREEN -> {
                val summary = inspectScreenProvider(true)
                StepExecutionResult(
                    stepIndex = step.stepIndex,
                    success = !summary.startsWith("Screen context unavailable", ignoreCase = true),
                    message = summary,
                    screenStateSummary = summary
                )
            }

            StepActionType.WAIT_LOADING -> {
                val summary = waitForUiStabilization()
                StepExecutionResult(
                    stepIndex = step.stepIndex,
                    success = !summary.startsWith("Screen context unavailable", ignoreCase = true),
                    message = summary,
                    screenStateSummary = summary
                )
            }

            StepActionType.OPEN_URL -> {
                val url = step.target.ifBlank { step.value }
                val msg = openUrlExecutor(url)
                StepExecutionResult(
                    stepIndex = step.stepIndex,
                    success = !msg.startsWith("Could not", ignoreCase = true),
                    message = msg
                )
            }

            StepActionType.SEARCH_WEB -> {
                val query = step.target.ifBlank { step.value }
                val msg = searchWebExecutor(query)
                StepExecutionResult(
                    stepIndex = step.stepIndex,
                    success = !msg.startsWith("Please specify", ignoreCase = true),
                    message = msg
                )
            }

            StepActionType.TOGGLE_SCREEN_VISION -> {
                val wantOn = step.value.lowercase(Locale.ROOT) !in setOf("off", "false", "disable", "stop", "band")
                val ok = toggleScreenVisionExecutor(wantOn)
                StepExecutionResult(
                    stepIndex = step.stepIndex,
                    success = ok,
                    message = if (wantOn) {
                        if (ok) "Screen Vision enabled." else "Screen capture permission required for Screen Vision."
                    } else {
                        "Screen Vision turned off."
                    }
                )
            }

            StepActionType.COMPLETE -> StepExecutionResult(
                stepIndex = step.stepIndex,
                success = true,
                message = step.description.ifBlank { "Workflow complete." }
            )

            StepActionType.SYSTEM_TOGGLE,
            StepActionType.MEDIA_PLAY,
            StepActionType.CALL,
            StepActionType.MESSAGE -> systemToolFallback(step)
        }
    }

    private suspend fun executeClickStep(step: PlannedStep, attemptNumber: Int): StepExecutionResult {
        val target = step.target.ifBlank { step.value }
        val isToggle = target.contains("toggle", ignoreCase = true) ||
            target.contains("switch", ignoreCase = true) ||
            step.description.contains("toggle", ignoreCase = true)

        if (attemptNumber <= 1) {
            val res = clickExecutor(target, step.description, isToggle, step.longPress)
            return StepExecutionResult(
                stepIndex = step.stepIndex,
                success = res.success,
                message = res.message,
                isNoOp = res.isNoOp,
                requiresDisambiguation = res.requiresDisambiguation,
                requiresConfirmation = res.requiresUserConfirmation,
                candidates = res.candidates,
                screenStateSummary = res.currentStateSummary
            )
        }

        // Attempt 2: Try Gemini Vision visual coordinate recovery if Screen Vision JPEG is available
        val jpegBytes = snapshotJpegProvider()
        val apiKey = apiKeyProvider().trim()
        if (jpegBytes != null && apiKey.isNotBlank()) {
            val match = locateTargetViaVision(
                jpegBytes = jpegBytes,
                targetName = target,
                description = step.description,
                apiKey = apiKey
            )
            if (match != null && match.found && match.confidence >= 0.45) {
                val (allowed, warning) = ExecutionSafetyGate.evaluateUiClickSafety(
                    targetName = match.label.ifBlank { target },
                    description = step.description
                )
                if (!allowed) {
                    return StepExecutionResult(
                        stepIndex = step.stepIndex,
                        success = false,
                        message = warning ?: "Safety Gate confirmation required for '${match.label.ifBlank { target }}'.",
                        requiresConfirmation = true,
                        recoveryUsed = true
                    )
                }
                val gestureAction = if (step.longPress) "long_press" else "tap"
                val gestureRes = visualOrchestrator.handleGesture(gestureAction, match.x, match.y)
                return StepExecutionResult(
                    stepIndex = step.stepIndex,
                    success = gestureRes.success,
                    message = if (gestureRes.success) {
                        "Visual recovery tapped '${match.label.ifBlank { target }}' at (${match.x}, ${match.y})."
                    } else {
                        gestureRes.message
                    },
                    isNoOp = gestureRes.isNoOp,
                    screenStateSummary = gestureRes.currentStateSummary,
                    recoveryUsed = true
                )
            }
        }

        // Final fallback: wait adaptively for UI stabilization, then re-try Accessibility grounding once
        waitForUiStabilization()
        val retryRes = clickExecutor(target, step.description, isToggle, step.longPress)
        return StepExecutionResult(
            stepIndex = step.stepIndex,
            success = retryRes.success,
            message = retryRes.message,
            isNoOp = retryRes.isNoOp,
            requiresDisambiguation = retryRes.requiresDisambiguation,
            requiresConfirmation = retryRes.requiresUserConfirmation,
            candidates = retryRes.candidates,
            screenStateSummary = retryRes.currentStateSummary,
            recoveryUsed = true
        )
    }

    private fun resolveCoordinates(step: PlannedStep): Pair<Int, Int> {
        if (step.xNorm != null && step.yNorm != null) {
            return step.xNorm to step.yNorm
        }
        val coords = Regex("""(\d{1,4})\s*,\s*(\d{1,4})""").find(step.target.ifBlank { step.value })
        if (coords != null) {
            val x = coords.groupValues[1].toIntOrNull()?.coerceIn(0, 1000) ?: 500
            val y = coords.groupValues[2].toIntOrNull()?.coerceIn(0, 1000) ?: 500
            return x to y
        }
        return 500 to 500
    }

    private fun locateTargetViaVision(
        jpegBytes: ByteArray,
        targetName: String,
        description: String,
        apiKey: String
    ): VisualCoordinateMatch? {
        val baseUrl = LiveModelDiscoveryClient.normalizeGatewayBaseUrl(customGatewayUrlProvider())
        val models = (visionModelsProvider() + FALLBACK_VISION_MODELS)
            .map { it.removePrefix("models/").trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val encodedImage = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val queryText = "Locate UI target: '$targetName'. Context: '${description.ifBlank { "tap target" }}'."
        val bodyJson = JSONObject().apply {
            put("system_instruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", SubAgentPrompts.UI_CONTROLLER_PROMPT)))
            })
            put("contents", JSONArray().put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", queryText))
                        put(JSONObject().put("inline_data", JSONObject().apply {
                            put("mime_type", "image/jpeg")
                            put("data", encodedImage)
                        }))
                    })
                }
            ))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.05)
                put("responseMimeType", "application/json")
            })
        }.toString()

        for (model in models) {
            val url = "$baseUrl/v1beta/models/$model:generateContent?key=${URLEncoder.encode(apiKey, "UTF-8")}"
            try {
                val req = Request.Builder()
                    .url(url)
                    .post(bodyJson.toRequestBody(JSON_MEDIA))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val raw = resp.body?.string().orEmpty()
                    val text = extractTextFromResponse(raw)
                    val parsed = parseCoordinateJson(text)
                    if (parsed != null) {
                        logI("Vision coordinate lookup ($model) -> found=${parsed.found} (${parsed.x},${parsed.y}) conf=${parsed.confidence}")
                        return parsed
                    }
                }
            } catch (e: Exception) {
                logW("Vision coordinate lookup failed on $model: ${e.message}")
            }
        }
        return null
    }

    private fun extractTextFromResponse(raw: String): String {
        return try {
            val root = JSONObject(raw)
            val candidates = root.optJSONArray("candidates") ?: return ""
            val parts = candidates.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: return ""
            buildString {
                for (i in 0 until parts.length()) {
                    append(parts.optJSONObject(i)?.optString("text", "").orEmpty())
                }
            }.trim()
        } catch (_: Exception) {
            ""
        }
    }
}
