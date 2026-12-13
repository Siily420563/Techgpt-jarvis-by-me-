package com.jarvis.assistant.vision

import android.graphics.Rect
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
    val requiresUserConfirmation: Boolean = false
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
        }
    }
}

/**
 * Visual Task Orchestrator.
 * Connects Gemini Live's visual tool calls to the Dual-Anchor Grounding Engine
 * and executes precise, closed-loop verified actions on the Android OS.
 */
class VisualTaskOrchestrator(
    private val groundingEngine: UiGroundingEngine = UiGroundingEngine()
) {
    companion object {
        private const val TAG = "VisualTaskOrchestrator"

        @Volatile
        private var instance: VisualTaskOrchestrator? = null

        fun getInstance(): VisualTaskOrchestrator {
            return instance ?: synchronized(this) {
                instance ?: VisualTaskOrchestrator().also { instance = it }
            }
        }
    }

    private val screenCaptureManager = ScreenCaptureManager.getInstance()
    private var consecutiveScrollCount = 0
    private var lastScreenSignature = ""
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
            Log.w(TAG, "Failed dispatching immediate frame: ${e.message}")
        }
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

        // 3-Tier Execution Safety Gate check (allows confirmed targets, gates unconfirmed financial/destructive actions)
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
        // Anti-Clear-Search Guard: prevent AI from reflexively clicking "Clear search" in the middle of a search task
        if (isClearSearchButton(targetName, description)) {
            return@withContext TaskActionResult(
                success = false,
                message = "Refusing to click '$targetName'. Do not clear or erase the search input! Instead, click a matching result/folder from the list below, or submit.",
                currentStateSummary = captureCurrentStateSummary(service)
            )
        }

        val rootBefore = service.getActiveRootNode()
        val elementsBefore = groundingEngine.scanScreen(rootBefore)

        val target = groundingEngine.findTargetElement(
            elements = elementsBefore,
            targetName = targetName,
            isToggleIntent = isToggle || isTogglePhrase(targetName) || isTogglePhrase(description ?: ""),
            elementId = elementId
        )

        if (target == null) {
            // Self-correction attempt: auto-scroll down to see if target is slightly offscreen
            Log.d(TAG, "Target '$targetName' not visible on current screen. Trying auto-scroll down...")
            val scrolled = service.performSmartScroll("down")
            if (scrolled) {
                delay(600)
                val rootAfterScroll = service.getActiveRootNode()
                val elementsAfterScroll = groundingEngine.scanScreen(rootAfterScroll)
                val targetAfterScroll = groundingEngine.findTargetElement(
                    elements = elementsAfterScroll,
                    targetName = targetName,
                    isToggleIntent = isToggle,
                    elementId = elementId
                )
                if (targetAfterScroll != null) {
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
                            currentStateSummary = captureCurrentStateSummary(service)
                        )
                    }
                    delay(500)
                    dispatchImmediateScreenFrame()
                    val rootPostScroll = service.getActiveRootNode()
                    val elementsPostScroll = groundingEngine.scanScreen(rootPostScroll)
                    if (targetAfterScroll.isSwitchOrToggle()) {
                        val updated = elementsPostScroll.firstOrNull {
                            it.bounds == targetAfterScroll.bounds ||
                                (targetAfterScroll.viewId.isNotBlank() && it.viewId == targetAfterScroll.viewId &&
                                    it.primaryLabel.equals(targetAfterScroll.primaryLabel, ignoreCase = true)) ||
                                (it.isSwitchOrToggle() && targetAfterScroll.primaryLabel.isNotBlank() &&
                                    it.primaryLabel.equals(targetAfterScroll.primaryLabel, ignoreCase = true))
                        }
                        if (updated != null && updated.isChecked == initialScrollChecked) {
                            return@withContext TaskActionResult(
                                success = false,
                                message = "Tapped '${targetAfterScroll.primaryLabel}', but its toggle state stayed ${if (initialScrollChecked) "ON" else "OFF"}. Stop and ask the user how to proceed.",
                                currentStateSummary = groundingEngine.formatElementsSummary(elementsPostScroll, rootPostScroll)
                            )
                        }
                    }
                    return@withContext TaskActionResult(
                        success = true,
                        message = "Found '${targetAfterScroll.primaryLabel}' after scroll and clicked.",
                        currentStateSummary = groundingEngine.formatElementsSummary(elementsPostScroll, rootPostScroll)
                    )
                }
            }

            val (pkg, title) = groundingEngine.extractScreenContext(rootBefore, elementsBefore)
            return@withContext TaskActionResult(
                success = false,
                message = "Could not find element '$targetName' on current screen ('$title' in $pkg). Stop and tell the user honestly.",
                currentStateSummary = captureCurrentStateSummary(service)
            )
        }

        // Also re-check safety gate against resolved UI element label in case elementId was passed without text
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

        val initialCheckedState = target.isChecked
        val clickOk = if (longPress) {
            service.performLongPressAtRectVerified(target.bounds)
        } else {
            service.performClickAtRectVerified(target.bounds)
        }

        if (!clickOk) {
            return@withContext TaskActionResult(
                success = false,
                message = "Tap gesture on '${target.primaryLabel}' failed or was cancelled. Stop and report honestly to the user.",
                currentStateSummary = captureCurrentStateSummary(service)
            )
        }

        // Closed-loop verification: wait 450ms for UI animation and verify effect
        delay(450)
        dispatchImmediateScreenFrame()
        val rootAfter = service.getActiveRootNode()
        val elementsAfter = groundingEngine.scanScreen(rootAfter)
        val summary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter)

        // Verify if toggle state changed
        if (target.isSwitchOrToggle()) {
            val updatedTarget = elementsAfter.firstOrNull {
                it.bounds == target.bounds ||
                    (target.viewId.isNotBlank() && it.viewId == target.viewId &&
                        it.primaryLabel.equals(target.primaryLabel, ignoreCase = true)) ||
                    (it.isSwitchOrToggle() && target.primaryLabel.isNotBlank() &&
                        it.primaryLabel.equals(target.primaryLabel, ignoreCase = true))
            }
            val nowChecked = updatedTarget?.isChecked
            Log.i(TAG, "Toggle check: was=$initialCheckedState, now=$nowChecked")
            if (nowChecked != null && nowChecked == initialCheckedState) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Clicked '${target.primaryLabel}', but its toggle state did not change (still ${if (nowChecked) "ON" else "OFF"}). Stop and report honestly.",
                    currentStateSummary = summary
                )
            }
        }

        return@withContext TaskActionResult(
            success = true,
            message = "Successfully clicked '${target.primaryLabel}' at exact screen bounds.",
            currentStateSummary = summary
        )
    }

    /**
     * Types text into a search bar or input field with zero typos.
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
        var targetRect: Rect? = null
        var matchedInput: UiElementInfo? = null

        if (!targetInputName.isNullOrBlank()) {
            matchedInput = groundingEngine.findTargetElement(elements, targetInputName)
                ?: elements.firstOrNull { it.isEditable }
            targetRect = matchedInput?.bounds
        } else {
            matchedInput = elements.firstOrNull { it.isEditable }
        }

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
        dispatchImmediateScreenFrame()

        val rootAfter = service.getActiveRootNode()
        val elementsAfter = groundingEngine.scanScreen(rootAfter)
        val responseMsg = when {
            !success -> "Failed to type '$text' (or submit) into the input field. Stop and tell the user honestly."
            isSearchInput -> "Typed '$text' into search bar. Results are now displayed below. NEXT ACTION: If searching to open an item, call click_ui_element on the matching result from the visible elements list."
            submit -> "Typed '$text' and submitted/sent it."
            else -> "Successfully typed '$text' into the chat/text box. CRITICAL STOP RULE: Since the user only asked to write/type this text, DO NOT press 'back', DO NOT tap 'Send', and DO NOT click any other element on the screen! Leave the typed text in the box and confirm to the user."
        }
        return@withContext TaskActionResult(
            success = success,
            message = responseMsg,
            currentStateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter)
        )
    }

    /**
     * Performs a directional scroll with loop guard.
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

        val success = service.performSmartScroll(direction, distance)
        delay(600) // allow scroll momentum to settle
        dispatchImmediateScreenFrame()

        val rootAfter = service.getActiveRootNode()
        val elementsAfter = groundingEngine.scanScreen(rootAfter)

        // Only compute signature from dynamic content (elements below fixed header y > 350)
        // Taking the top 6 elements was matching fixed header tabs (All, Camera, etc.) and prematurely stopping scrolls!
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
            while (attempts < 4 && elements.none { it.text.isNotBlank() || it.contentDescription.isNotBlank() }) {
                delay(250)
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
        Log.i(TAG, "Screen inspection generated:\n$summary")
        return@withContext summary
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
                currentStateSummary = captureCurrentStateSummary(service)
            )
        }
        delay(450)
        dispatchImmediateScreenFrame()
        return@withContext TaskActionResult(
            success = true,
            message = "Performed '$action' gesture at ($x, $y).",
            currentStateSummary = captureCurrentStateSummary(service)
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

    private fun isSensitiveTarget(target: String, desc: String?): Boolean {
        val combined = "$target ${desc ?: ""}".lowercase(Locale.ROOT)
        return combined.contains("pay") || combined.contains("payment") ||
                combined.contains("delete all") || combined.contains("factory reset") ||
                combined.contains("format") || combined.contains("purchase") ||
                combined.contains("transfer money") || combined.contains("send money")
    }

    private fun isClearSearchButton(target: String, desc: String?): Boolean {
        val combined = "$target ${desc ?: ""}".lowercase(Locale.ROOT)
        return combined.contains("clear search") || combined.contains("clear query") ||
                combined.contains("clear text") || combined.contains("clear input")
    }
}
