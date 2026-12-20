package com.jarvis.assistant.vision

import android.util.Log
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.background.JarvisConversationService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

data class TaskActionResult(
    val success: Boolean,
    val message: String,
    val currentStateSummary: String = "",
    val requiresUserConfirmation: Boolean = false,
    val requiresDisambiguation: Boolean = false,
    val isNoOp: Boolean = false,
    val candidates: List<String> = emptyList()
) {
    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("success", success)
            put("message", message)
            if (currentStateSummary.isNotBlank()) {
                put("current_state", currentStateSummary)
            }
            if (requiresUserConfirmation) {
                put("requires_confirmation", true)
            }
            if (requiresDisambiguation) {
                put("requires_disambiguation", true)
            }
            if (isNoOp) {
                put("is_noop", true)
                put("requires_guidance", true)
            }
            if (candidates.isNotEmpty()) {
                put("candidates", candidates.joinToString(", "))
            }
        }
    }
}

/**
 * Visual Task Orchestrator.
 * Connects Gemini Live & Worker agents to the Dual-Anchor Grounding Engine
 * with loading-state patience, dual-signal (Accessibility + Screen Vision frame hash)
 * closed-loop verification, and strict Safety Gate enforcement.
 */
class VisualTaskOrchestrator(
    private val groundingEngine: UiGroundingEngine = UiGroundingEngine()
) {
    companion object {
        private const val TAG = "VisualTaskOrchestrator"
        private const val INITIAL_SETTLE_DELAY_MS = 400L
        private const val LOADING_POLL_STEP_MS = 400L
        private const val MAX_LOADING_PATIENCE_MS = 3600L

        @Volatile
        private var instance: VisualTaskOrchestrator? = null

        fun getInstance(): VisualTaskOrchestrator {
            return instance ?: synchronized(this) {
                instance ?: VisualTaskOrchestrator().also { instance = it }
            }
        }

        private fun logI(msg: String) {
            try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
        }

        private fun logW(msg: String) {
            try { Log.w(TAG, msg) } catch (_: RuntimeException) {}
        }

        private fun logD(msg: String) {
            try { Log.d(TAG, msg) } catch (_: RuntimeException) {}
        }
    }

    private val screenCaptureManager = ScreenCaptureManager.getInstance()

    @Volatile
    private var consecutiveScrollCount = 0

    @Volatile
    private var lastScreenSignature = ""

    @Volatile
    private var duplicateSignatureCount = 0

    private fun resetScrollCount() {
        consecutiveScrollCount = 0
        lastScreenSignature = ""
        duplicateSignatureCount = 0
    }

    private fun dispatchImmediateScreenFrame() {
        try {
            val snapshot = screenCaptureManager.captureSnapshotJpeg(70)
            if (snapshot != null) {
                JarvisConversationService.sendImmediateVideoFrame(snapshot)
            }
        } catch (e: Exception) {
            logW("Failed dispatching immediate frame: ${e.message}")
        }
    }

    /**
     * Waits for post-action transition + any visible loading spinner (up to 3.6s),
     * then checks BOTH Accessibility tree fingerprint and live Screen Vision frame hash.
     */
    private suspend fun awaitStabilizedState(
        service: JarvisAccessibilityService,
        fingerprintBefore: String,
        frameHashBefore: Long?
    ): StabilizedUiState {
        delay(INITIAL_SETTLE_DELAY_MS)
        var waitedMs = INITIAL_SETTLE_DELAY_MS

        var rootAfter = service.getActiveRootNode()
        var elementsAfter = groundingEngine.scanScreen(rootAfter)
        var fingerprintAfter = groundingEngine.buildScreenFingerprint(rootAfter, elementsAfter)
        var frameHashAfter = screenCaptureManager.computeCurrentFrameHash()

        while (waitedMs < MAX_LOADING_PATIENCE_MS) {
            val stillLoading = groundingEngine.hasActiveLoadingIndicator(rootAfter)
            val treeUnchanged = fingerprintAfter == fingerprintBefore
            val frameUnchanged = frameHashBefore == null || frameHashAfter == null || frameHashBefore == frameHashAfter
            if (!stillLoading && (!treeUnchanged || !frameUnchanged)) {
                break
            }
            if (!stillLoading && waitedMs >= 800L) {
                break
            }
            delay(LOADING_POLL_STEP_MS)
            waitedMs += LOADING_POLL_STEP_MS
            rootAfter = service.getActiveRootNode()
            elementsAfter = groundingEngine.scanScreen(rootAfter)
            fingerprintAfter = groundingEngine.buildScreenFingerprint(rootAfter, elementsAfter)
            frameHashAfter = screenCaptureManager.computeCurrentFrameHash()
        }

        dispatchImmediateScreenFrame()
        val treeChanged = fingerprintAfter != fingerprintBefore
        val visualFrameChanged = frameHashBefore != null && frameHashAfter != null && frameHashBefore != frameHashAfter
        return StabilizedUiState(
            root = rootAfter,
            elements = elementsAfter,
            summary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter),
            fingerprintChanged = treeChanged,
            visualFrameChanged = visualFrameChanged
        )
    }

    private data class StabilizedUiState(
        val root: android.view.accessibility.AccessibilityNodeInfo?,
        val elements: List<UiElementInfo>,
        val summary: String,
        val fingerprintChanged: Boolean,
        val visualFrameChanged: Boolean
    ) {
        val anyDeltaDetected: Boolean
            get() = fingerprintChanged || visualFrameChanged
    }

    /**
     * Executes a precise visual click on the requested UI element.
     * Snaps to the exact hardware bounding box Rect from the accessibility tree.
     */
    suspend fun handleClick(
        targetName: String,
        elementId: Int? = null,
        description: String? = null,
        isToggle: Boolean = false,
        longPress: Boolean = false
    ): TaskActionResult = withContext(Dispatchers.IO) {
        resetScrollCount()
        val service = JarvisAccessibilityService.instance
        if (service == null) {
            return@withContext TaskActionResult(
                success = false,
                message = "Accessibility Service is not enabled. Please enable it in Settings."
            )
        }

        val (allowedBySafetyGate, safetyWarning) = com.jarvis.assistant.automation.safety.ExecutionSafetyGate.evaluateUiClickSafety(
            targetName = targetName,
            description = description ?: ""
        )
        if (!allowedBySafetyGate) {
            return@withContext TaskActionResult(
                success = false,
                message = safetyWarning ?: "Confirmation required before clicking '$targetName'.",
                requiresUserConfirmation = true
            )
        }

        if (isClearSearchButton(targetName, description)) {
            return@withContext TaskActionResult(
                success = false,
                message = "Refusing to click '$targetName'. Do not clear or erase the search input! Instead, click a matching result/folder from the list below, or submit.",
                currentStateSummary = captureCurrentStateSummary(service)
            )
        }

        val rootBefore = service.getActiveRootNode()
        val elementsBefore = groundingEngine.scanScreen(rootBefore)
        val toggleIntent = isToggle || isTogglePhrase(targetName) || isTogglePhrase(description ?: "")

        val target: UiElementInfo = when (
            val resolution = groundingEngine.findTargetElementDetailed(
                elements = elementsBefore,
                targetName = targetName,
                isToggleIntent = toggleIntent,
                elementId = elementId
            )
        ) {
            is UiGroundingEngine.GroundingResult.SingleMatch -> resolution.element
            is UiGroundingEngine.GroundingResult.MultipleMatches -> {
                val candidateLabels = resolution.candidates.map { "[#${it.id}] ${it.primaryLabel}" }
                return@withContext TaskActionResult(
                    success = false,
                    message = "Multiple matching UI elements found for '$targetName': ${candidateLabels.joinToString(", ")}. Stop and ask the user immediately which one (name or #ID) to tap.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore),
                    requiresDisambiguation = true,
                    candidates = candidateLabels
                )
            }
            is UiGroundingEngine.GroundingResult.NotFound -> {
                logD("Target '$targetName' not visible on current screen. Trying single auto-scroll down...")
                val scrolled = service.performSmartScrollVerified("down")
                if (scrolled) {
                    delay(500)
                    val rootAfterScroll = service.getActiveRootNode()
                    val elementsAfterScroll = groundingEngine.scanScreen(rootAfterScroll)
                    val fingerprintBeforeScrollTap = groundingEngine.buildScreenFingerprint(rootAfterScroll, elementsAfterScroll)
                    val frameHashBeforeScrollTap = screenCaptureManager.computeCurrentFrameHash()
                    when (
                        val afterScrollRes = groundingEngine.findTargetElementDetailed(
                            elements = elementsAfterScroll,
                            targetName = targetName,
                            isToggleIntent = toggleIntent,
                            elementId = elementId
                        )
                    ) {
                        is UiGroundingEngine.GroundingResult.MultipleMatches -> {
                            val candidateLabels = afterScrollRes.candidates.map { "[#${it.id}] ${it.primaryLabel}" }
                            return@withContext TaskActionResult(
                                success = false,
                                message = "Multiple matching UI elements found after scrolling for '$targetName': ${candidateLabels.joinToString(", ")}. Ask the user which one to tap.",
                                currentStateSummary = groundingEngine.formatElementsSummary(elementsAfterScroll, rootAfterScroll),
                                requiresDisambiguation = true,
                                candidates = candidateLabels
                            )
                        }
                        is UiGroundingEngine.GroundingResult.SingleMatch -> {
                            val targetAfterScroll = afterScrollRes.element
                            val (allowedAfterScroll, safetyAfterScroll) = com.jarvis.assistant.automation.safety.ExecutionSafetyGate.evaluateUiClickSafety(
                                targetName = targetAfterScroll.primaryLabel,
                                description = description ?: ""
                            )
                            if (!allowedAfterScroll) {
                                return@withContext TaskActionResult(
                                    success = false,
                                    message = safetyAfterScroll ?: "Confirmation required before clicking '${targetAfterScroll.primaryLabel}'.",
                                    requiresUserConfirmation = true
                                )
                            }
                            val initialScrollChecked = targetAfterScroll.isChecked
                            val clicked = if (longPress) {
                                service.performLongPressAtRectVerified(targetAfterScroll.bounds)
                            } else {
                                service.performClickAtRectVerified(targetAfterScroll.bounds)
                            }
                            if (!clicked) {
                                return@withContext TaskActionResult(
                                    success = false,
                                    message = "Found '${targetAfterScroll.primaryLabel}' after scrolling, but the tap gesture was cancelled or rejected.",
                                    currentStateSummary = captureCurrentStateSummary(service),
                                    isNoOp = true
                                )
                            }
                            val stateAfter = awaitStabilizedState(
                                service = service,
                                fingerprintBefore = fingerprintBeforeScrollTap,
                                frameHashBefore = frameHashBeforeScrollTap
                            )
                            if (targetAfterScroll.isSwitchOrToggle()) {
                                val updated = stateAfter.elements.firstOrNull {
                                    it.bounds == targetAfterScroll.bounds ||
                                        (targetAfterScroll.viewId.isNotBlank() && it.viewId == targetAfterScroll.viewId &&
                                            it.primaryLabel.equals(targetAfterScroll.primaryLabel, ignoreCase = true)) ||
                                        (it.isSwitchOrToggle() && targetAfterScroll.primaryLabel.isNotBlank() &&
                                            it.primaryLabel.equals(targetAfterScroll.primaryLabel, ignoreCase = true))
                                }
                                if ((updated != null && updated.isChecked == initialScrollChecked) ||
                                    (updated == null && !stateAfter.anyDeltaDetected)
                                ) {
                                    return@withContext TaskActionResult(
                                        success = false,
                                        message = "Tapped '${targetAfterScroll.primaryLabel}', but its toggle state stayed ${if (initialScrollChecked) "ON" else "OFF"} (no-op). Ask the user how to proceed.",
                                        currentStateSummary = stateAfter.summary,
                                        isNoOp = true
                                    )
                                }
                            } else if (!stateAfter.anyDeltaDetected) {
                                return@withContext TaskActionResult(
                                    success = false,
                                    message = "Tapped '${targetAfterScroll.primaryLabel}', but nothing on screen changed (no-op). Ask the user for guidance.",
                                    currentStateSummary = stateAfter.summary,
                                    isNoOp = true
                                )
                            }
                            return@withContext TaskActionResult(
                                success = true,
                                message = "Found '${targetAfterScroll.primaryLabel}' after scroll and verified screen update.",
                                currentStateSummary = stateAfter.summary
                            )
                        }
                        is UiGroundingEngine.GroundingResult.NotFound -> Unit
                    }
                }

                val (pkg, title) = groundingEngine.extractScreenContext(rootBefore, elementsBefore)
                return@withContext TaskActionResult(
                    success = false,
                    message = "Could not find element '$targetName' on current screen ('$title' in $pkg). Ask the user which visible item to tap instead.",
                    currentStateSummary = captureCurrentStateSummary(service)
                )
            }
        }

        if (targetName.isBlank()) {
            val (allowedResolved, safetyResolved) = com.jarvis.assistant.automation.safety.ExecutionSafetyGate.evaluateUiClickSafety(
                targetName = target.primaryLabel,
                description = description ?: ""
            )
            if (!allowedResolved) {
                return@withContext TaskActionResult(
                    success = false,
                    message = safetyResolved ?: "Confirmation required before clicking '${target.primaryLabel}'.",
                    requiresUserConfirmation = true
                )
            }
        }

        val fingerprintBefore = groundingEngine.buildScreenFingerprint(rootBefore, elementsBefore)
        val frameHashBefore = screenCaptureManager.computeCurrentFrameHash()
        val initialCheckedState = target.isChecked

        val clickOk = if (longPress) {
            service.performLongPressAtRectVerified(target.bounds)
        } else {
            service.performClickAtRectVerified(target.bounds)
        }

        if (!clickOk) {
            return@withContext TaskActionResult(
                success = false,
                message = "Tap gesture on '${target.primaryLabel}' failed or was cancelled. Report honestly and ask the user how to proceed.",
                currentStateSummary = captureCurrentStateSummary(service),
                isNoOp = true
            )
        }

        val stabilized = awaitStabilizedState(
            service = service,
            fingerprintBefore = fingerprintBefore,
            frameHashBefore = frameHashBefore
        )

        if (target.isSwitchOrToggle()) {
            val updatedTarget = stabilized.elements.firstOrNull {
                it.bounds == target.bounds ||
                    (target.viewId.isNotBlank() && it.viewId == target.viewId &&
                        it.primaryLabel.equals(target.primaryLabel, ignoreCase = true)) ||
                    (it.isSwitchOrToggle() && target.primaryLabel.isNotBlank() &&
                        it.primaryLabel.equals(target.primaryLabel, ignoreCase = true))
            }
            val nowChecked = updatedTarget?.isChecked
            logI("Toggle check: was=$initialCheckedState, now=$nowChecked")
            if ((nowChecked != null && nowChecked == initialCheckedState) ||
                (nowChecked == null && !stabilized.anyDeltaDetected)
            ) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Clicked '${target.primaryLabel}', but its toggle state did not change (still ${if (initialCheckedState) "ON" else "OFF"}). Stop and ask the user how to proceed.",
                    currentStateSummary = stabilized.summary,
                    isNoOp = true
                )
            }
        } else if (!stabilized.anyDeltaDetected) {
            return@withContext TaskActionResult(
                success = false,
                message = "${if (longPress) "Long-pressed" else "Tapped"} '${target.primaryLabel}', but nothing on screen changed (no-op). Describe what is visible and ask the user for guidance.",
                currentStateSummary = stabilized.summary,
                isNoOp = true
            )
        }

        return@withContext TaskActionResult(
            success = true,
            message = "Verified ${if (longPress) "long-press" else "tap"} on '${target.primaryLabel}' updated the screen.",
            currentStateSummary = stabilized.summary
        )
    }

    /**
     * Types text into a search bar or named input field with zero typos and strict target validation.
     */
    suspend fun handleType(
        text: String,
        targetInputName: String? = null,
        submit: Boolean = false,
        clearExisting: Boolean = false
    ): TaskActionResult = withContext(Dispatchers.IO) {
        resetScrollCount()
        val service = JarvisAccessibilityService.instance
        if (service == null) {
            return@withContext TaskActionResult(false, "Accessibility Service is not running.")
        }

        val root = service.getActiveRootNode()
        val elements = groundingEngine.scanScreen(root)
        val currentSummary = groundingEngine.formatElementsSummary(elements, root)
        val focusedNode = root?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)

        val matchedInput: UiElementInfo? = if (!targetInputName.isNullOrBlank()) {
            when (val res = groundingEngine.findEditableInputDetailed(elements, targetInputName)) {
                is UiGroundingEngine.GroundingResult.SingleMatch -> res.element
                is UiGroundingEngine.GroundingResult.MultipleMatches -> {
                    val candidateLabels = res.candidates.map { "[#${it.id}] ${it.primaryLabel}" }
                    return@withContext TaskActionResult(
                        success = false,
                        message = "Multiple input fields match '$targetInputName': ${candidateLabels.joinToString(", ")}. Ask the user which field to type into.",
                        currentStateSummary = currentSummary,
                        requiresDisambiguation = true,
                        candidates = candidateLabels
                    )
                }
                is UiGroundingEngine.GroundingResult.NotFound -> {
                    return@withContext TaskActionResult(
                        success = false,
                        message = "Could not find an input field named '$targetInputName' on the current screen. Ask the user which input box to use.",
                        currentStateSummary = currentSummary
                    )
                }
            }
        } else if (focusedNode != null && (focusedNode.isEditable || focusedNode.className?.toString()?.contains("EditText") == true)) {
            null
        } else {
            when (val res = groundingEngine.findEditableInputDetailed(elements, null)) {
                is UiGroundingEngine.GroundingResult.SingleMatch -> res.element
                is UiGroundingEngine.GroundingResult.MultipleMatches -> {
                    val candidateLabels = res.candidates.map { "[#${it.id}] ${it.primaryLabel}" }
                    return@withContext TaskActionResult(
                        success = false,
                        message = "Multiple input fields are visible on screen (${candidateLabels.joinToString(", ")}). Ask the user which field to type into.",
                        currentStateSummary = currentSummary,
                        requiresDisambiguation = true,
                        candidates = candidateLabels
                    )
                }
                is UiGroundingEngine.GroundingResult.NotFound -> {
                    return@withContext TaskActionResult(
                        success = false,
                        message = "No editable text input field was found on the current screen.",
                        currentStateSummary = currentSummary
                    )
                }
            }
        }

        val targetRect = matchedInput?.bounds
        val targetHintOrLabel = "${targetInputName ?: ""} ${matchedInput?.primaryLabel ?: ""} ${matchedInput?.viewId ?: ""}".lowercase(Locale.ROOT)
        val isSearchInput = targetHintOrLabel.contains("search") || targetHintOrLabel.contains("query") || targetHintOrLabel.contains("find")

        val success = service.smartTypeTextVerified(
            textToType = text,
            targetRect = targetRect,
            submit = submit,
            clearExisting = clearExisting,
            isSearchInput = isSearchInput
        )
        delay(450)
        if (submit) {
            var waited = 450L
            while (waited < 2400L && groundingEngine.hasActiveLoadingIndicator(service.getActiveRootNode())) {
                delay(400)
                waited += 400L
            }
        }
        dispatchImmediateScreenFrame()

        val rootAfter = service.getActiveRootNode()
        val elementsAfter = groundingEngine.scanScreen(rootAfter)
        val responseMsg = when {
            !success -> "Failed to verify typing '$text'${if (submit) " and submitting" else ""} into '${targetInputName ?: matchedInput?.primaryLabel ?: "input field"}'. Ask the user for guidance."
            isSearchInput && submit -> "Typed '$text' and submitted search. Select a matching result from visible elements before finishing."
            isSearchInput -> "Typed '$text' into search bar without auto-submitting."
            submit -> "Verified '$text' was typed and submitted."
            else -> "Verified '$text' is typed in the input box. Do not press Back or Send unless requested."
        }
        return@withContext TaskActionResult(
            success = success,
            message = responseMsg,
            currentStateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter),
            isNoOp = !success
        )
    }

    /**
     * Performs a callback-verified directional scroll with loop guard.
     */
    suspend fun handleScroll(direction: String, distance: String = "small"): TaskActionResult = withContext(Dispatchers.IO) {
        val service = JarvisAccessibilityService.instance
        if (service == null) {
            return@withContext TaskActionResult(false, "Accessibility Service not running.")
        }

        consecutiveScrollCount++
        if (consecutiveScrollCount > 15) {
            resetScrollCount()
            val root = service.getActiveRootNode()
            val elements = groundingEngine.scanScreen(root)
            val (pkg, title) = groundingEngine.extractScreenContext(root, elements)
            return@withContext TaskActionResult(
                success = false,
                message = "Scrolled 15 times in a row without finding target. You are currently in app '$pkg' on screen '$title'. If the item is not here, try navigating to another section or folder.",
                currentStateSummary = groundingEngine.formatElementsSummary(elements, root)
            )
        }

        val success = service.performSmartScrollVerified(direction, distance)
        delay(550)
        dispatchImmediateScreenFrame()

        val rootAfter = service.getActiveRootNode()
        val elementsAfter = groundingEngine.scanScreen(rootAfter)

        val dynamicElements = elementsAfter.filter { it.bounds.top > 350 }
        val currentSignature = if (dynamicElements.isNotEmpty()) {
            dynamicElements.takeLast(6).joinToString("|") { "${it.id}:${it.primaryLabel}@${it.bounds.top}" }
        } else {
            elementsAfter.takeLast(6).joinToString("|") { "${it.id}:${it.primaryLabel}@${it.bounds.top}" }
        }

        if (currentSignature.isNotBlank() && currentSignature == lastScreenSignature) {
            duplicateSignatureCount++
            if (duplicateSignatureCount >= 2) {
                resetScrollCount()
                val (pkg, title) = groundingEngine.extractScreenContext(rootAfter, elementsAfter)
                return@withContext TaskActionResult(
                    success = false,
                    message = "Reached end of screen in direction '$direction'. Cannot scroll further in this view. Current screen: '$title' in app '$pkg'. If looking for a photo/document, try opening another folder like 'WhatsApp Images', 'Screenshots', or 'Downloads'.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter)
                )
            }
        } else {
            duplicateSignatureCount = 0
        }
        lastScreenSignature = currentSignature

        return@withContext TaskActionResult(
            success = success,
            message = if (success) {
                "Scrolled screen $direction (scroll #$consecutiveScrollCount, distance: $distance)."
            } else {
                "Scroll gesture $direction failed on screen."
            },
            currentStateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter)
        )
    }

    /**
     * Dispatches system navigation keys (back, home, recents).
     */
    suspend fun handleKey(key: String): TaskActionResult = withContext(Dispatchers.IO) {
        resetScrollCount()
        val normalizedKey = key.trim().lowercase(Locale.ROOT)
        if (normalizedKey == "home" || normalizedKey == "homescreen" || normalizedKey == "home_screen") {
            val statusMsg = withContext(Dispatchers.Main) {
                com.jarvis.assistant.JarvisApp.instance.phoneControlManager.goToHomeScreen()
            }
            val homeOk = !statusMsg.startsWith("Could not", ignoreCase = true)
            delay(400)
            dispatchImmediateScreenFrame()
            val service = JarvisAccessibilityService.instance
            return@withContext TaskActionResult(
                success = homeOk,
                message = statusMsg,
                currentStateSummary = if (service != null) captureCurrentStateSummary(service) else "On Android Home Screen."
            )
        }

        val service = JarvisAccessibilityService.instance
        if (service == null) {
            return@withContext TaskActionResult(false, "Accessibility Service not running.")
        }

        val success = service.performSystemGesture(key)
        delay(400)
        dispatchImmediateScreenFrame()
        return@withContext TaskActionResult(
            success = success,
            message = if (success) "Pressed system key '$key'." else "Could not press system key '$key'.",
            currentStateSummary = captureCurrentStateSummary(service)
        )
    }

    /**
     * Inspects the current screen state in real time and returns a detailed summary
     * of the active foreground app, screen title, and visible content/elements across all visible windows.
     */
    suspend fun inspectScreen(waitForContent: Boolean = false): String = withContext(Dispatchers.IO) {
        val service = JarvisAccessibilityService.instance
            ?: return@withContext "Screen context unavailable: Accessibility Service is not active."
        var roots = service.getAllActiveWindowRoots()
        var elements = groundingEngine.scanRoots(roots)

        if (waitForContent) {
            var attempts = 0
            while (attempts < 4 && (elements.none { it.text.isNotBlank() || it.contentDescription.isNotBlank() } ||
                    groundingEngine.hasActiveLoadingIndicator(service.getActiveRootNode()))
            ) {
                delay(300)
                roots = service.getAllActiveWindowRoots()
                elements = groundingEngine.scanRoots(roots)
                attempts++
            }
        }

        if (roots.isEmpty() && elements.isEmpty()) {
            return@withContext "Screen context unavailable: Screen is blank or inaccessible."
        }

        dispatchImmediateScreenFrame()
        val primaryRoot = service.getActiveRootNode() ?: roots.firstOrNull()
        val summary = groundingEngine.formatElementsSummary(elements, primaryRoot)
        logI("Screen inspection generated:\n$summary")
        return@withContext summary
    }

    /**
     * Checks whether an active loading spinner or progress bar is currently visible
     * on the active Accessibility window. Safe to call when Accessibility is inactive.
     */
    fun isCurrentlyLoading(): Boolean {
        return try {
            val service = JarvisAccessibilityService.instance ?: return false
            groundingEngine.hasActiveLoadingIndicator(service.getActiveRootNode())
        } catch (_: Exception) {
            false
        }
    }

    suspend fun handleGesture(
        action: String,
        x: Int,
        y: Int,
        endX: Int? = null,
        endY: Int? = null,
        durationMs: Long? = null
    ): TaskActionResult = withContext(Dispatchers.IO) {
        val service = JarvisAccessibilityService.instance
            ?: return@withContext TaskActionResult(
                success = false,
                message = "Accessibility Service is not enabled. Please enable it in Settings."
            )

        val rootBefore = service.getActiveRootNode()
        val elementsBefore = groundingEngine.scanScreen(rootBefore)
        val fingerprintBefore = groundingEngine.buildScreenFingerprint(rootBefore, elementsBefore)
        val frameHashBefore = screenCaptureManager.computeCurrentFrameHash()

        val ok = service.performNormalizedGesture(
            action = action,
            normX = x,
            normY = y,
            normEndX = endX,
            normEndY = endY,
            durationMs = durationMs
        )
        if (!ok) {
            return@withContext TaskActionResult(
                success = false,
                message = "Gesture '$action' at ($x, $y) was cancelled or rejected.",
                currentStateSummary = captureCurrentStateSummary(service),
                isNoOp = true
            )
        }

        val stabilized = awaitStabilizedState(
            service = service,
            fingerprintBefore = fingerprintBefore,
            frameHashBefore = frameHashBefore
        )

        if (!stabilized.anyDeltaDetected) {
            return@withContext TaskActionResult(
                success = false,
                message = "Performed '$action' at ($x, $y), but neither UI tree nor visual screen frame changed (no-op). Ask the user for guidance.",
                currentStateSummary = stabilized.summary,
                isNoOp = true
            )
        }

        return@withContext TaskActionResult(
            success = true,
            message = "Performed '$action' gesture at ($x, $y) and verified screen update.",
            currentStateSummary = stabilized.summary
        )
    }

    private fun captureCurrentStateSummary(service: JarvisAccessibilityService): String {
        val roots = service.getAllActiveWindowRoots()
        if (roots.isEmpty()) return "Screen empty or not accessible."
        val elements = groundingEngine.scanRoots(roots)
        val primaryRoot = service.getActiveRootNode() ?: roots.firstOrNull()
        return groundingEngine.formatElementsSummary(elements, primaryRoot)
    }

    private fun isTogglePhrase(phrase: String): Boolean {
        val lower = phrase.lowercase(Locale.ROOT)
        return lower.contains("switch") || lower.contains("toggle") ||
                lower.contains("enable") || lower.contains("disable") ||
                lower.contains("turn on") || lower.contains("turn off")
    }

    private fun isClearSearchButton(target: String, desc: String?): Boolean {
        val combined = "$target ${desc ?: ""}".lowercase(Locale.ROOT)
        return combined.contains("clear search") || combined.contains("clear query") ||
                combined.contains("clear text") || combined.contains("clear input")
    }
}
