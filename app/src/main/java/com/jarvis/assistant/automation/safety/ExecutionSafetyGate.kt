package com.jarvis.assistant.automation.safety

import android.util.Log
import java.util.Locale

/**
 * 3-Tier Execution Safety Gate for Autonomous Actions:
 * - Tier 1 (SAFE): Read-only, media, navigation, system toggles, opening apps -> immediate execution.
 * - Tier 2 (PREFERENCE_BOUND): Contact calls/messages & media playback -> enforces user's saved Memory Rules.
 * - Tier 3 (HIGH_RISK): Payments, money transfers, deleting all data, factory reset, account deletion ->
 *   blocks automatic click execution unless the user has explicitly confirmed the action in conversation.
 */
object ExecutionSafetyGate {
    private const val TAG = "ExecutionSafetyGate"
    private const val CONFIRMATION_TTL_MS = 30_000L

    private fun logI(msg: String) {
        try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
    }

    private fun logW(msg: String) {
        try { Log.w(TAG, msg) } catch (_: RuntimeException) {}
    }

    data class PendingConfirmation(
        val targetLabel: String,
        val matchedRisk: String,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    private val HIGH_RISK_UI_TERMS = listOf(
        "pay now",
        "pay ₹",
        "pay rs",
        "pay inr",
        "proceed to pay",
        "confirm payment",
        "make payment",
        "send money",
        "transfer money",
        "send payment",
        "upi pin",
        "enter pin",
        "place order",
        "confirm order",
        "order now",
        "confirm booking",
        "order confirm",
        "khana order",
        "complete purchase",
        "checkout",
        "buy now",
        "paise bhejo",
        "payment confirm",
        "factory reset",
        "erase all data",
        "format data",
        "delete account",
        "permanently delete",
        "delete all",
        "uninstall app",
        "remove app",
        "delete app",
        "app delete",
        "app hatao",
        "uninstall kar",
        "post tweet",
        "publish post",
        "share publicly",
        "upload post",
        "post now",
        "go live",
        "status post",
        "reel post",
        "story post",
        "tweet now",
        "post kar do",
        "post kardo",
        "upload kar do",
        "upload kardo",
        "share post"
    )

    // Standalone short words matched with word boundaries so e.g. "Google Pay" launcher isn't treated like "Pay" inside normal titles unless unambiguous
    private val HIGH_RISK_BOUNDARY_WORDS = listOf(
        Regex("\\bpay\\s*\\d+\\b", RegexOption.IGNORE_CASE),
        Regex("\\bpay\\b", RegexOption.IGNORE_CASE),
        Regex("\\bupi\\b", RegexOption.IGNORE_CASE),
        Regex("\\bcheckout\\b", RegexOption.IGNORE_CASE),
        Regex("\\buninstall\\b", RegexOption.IGNORE_CASE)
    )

    @Volatile
    private var pendingConfirmation: PendingConfirmation? = null

    @Volatile
    private var approvedSingleUseTarget: String? = null

    @Volatile
    private var approvedAtMs: Long = 0L

    @Synchronized
    fun stagePendingConfirmation(targetLabel: String, matchedRisk: String) {
        val cleanTarget = targetLabel.trim().lowercase(Locale.ROOT)
        pendingConfirmation = PendingConfirmation(
            targetLabel = cleanTarget,
            matchedRisk = matchedRisk,
            createdAtMs = System.currentTimeMillis()
        )
        approvedSingleUseTarget = null
        approvedAtMs = 0L
        logI("Staged pending payment/risk confirmation for target='$cleanTarget' ($matchedRisk)")
    }

    @Synchronized
    fun hasPendingConfirmation(): Boolean {
        val pending = pendingConfirmation ?: return false
        if (System.currentTimeMillis() - pending.createdAtMs > CONFIRMATION_TTL_MS) {
            pendingConfirmation = null
            return false
        }
        return true
    }

    @Synchronized
    fun getPendingConfirmationTarget(): String? {
        return if (hasPendingConfirmation()) pendingConfirmation?.targetLabel else null
    }

    @Synchronized
    fun clearPendingConfirmation() {
        pendingConfirmation = null
        approvedSingleUseTarget = null
        approvedAtMs = 0L
    }

    @Synchronized
    fun consumeMatchingConfirmation(userSpeech: String): Boolean {
        val pending = pendingConfirmation ?: return false
        if (System.currentTimeMillis() - pending.createdAtMs > CONFIRMATION_TTL_MS) {
            pendingConfirmation = null
            return false
        }
        val lower = userSpeech.trim().lowercase(Locale.ROOT)
        if (isUserRejectionSpeech(lower)) {
            logI("User rejected pending high-risk action '${pending.targetLabel}'")
            pendingConfirmation = null
            approvedSingleUseTarget = null
            approvedAtMs = 0L
            return false
        }
        if (isUserConfirmationSpeech(lower)) {
            approvedSingleUseTarget = pending.targetLabel
            approvedAtMs = System.currentTimeMillis()
            pendingConfirmation = null
            logI("Single-use confirmation approved for '${approvedSingleUseTarget}'")
            return true
        }
        return false
    }

    @Synchronized
    fun recordUserConfirmationForTarget(targetLabel: String) {
        val clean = targetLabel.trim().lowercase(Locale.ROOT)
        if (clean.isBlank()) return
        approvedSingleUseTarget = clean
        approvedAtMs = System.currentTimeMillis()
        pendingConfirmation = null
        logI("User confirmed single-use target: '$clean'")
    }

    fun isUserRejectionSpeech(userText: String): Boolean {
        val lower = userText.trim().lowercase(Locale.ROOT)
        if (lower.isBlank()) return false
        return Regex("\\b(no|nahi|mat|cancel|stop|ruko|don't|dont|band\\s+karo|rehne\\s+do)\\b").containsMatchIn(lower)
    }

    fun isUserConfirmationSpeech(userText: String): Boolean {
        val lower = userText.trim().lowercase(Locale.ROOT)
        if (lower.isBlank() || isUserRejectionSpeech(lower)) return false
        val confirmRegex = Regex(
            "\\b(yes|haan|han|confirm|kar\\s+do|kardo|bhej\\s+do|pay\\s+kar\\s+do|delete\\s+kar\\s+do|sure|proceed|go\\s+ahead)\\b",
            RegexOption.IGNORE_CASE
        )
        return confirmRegex.containsMatchIn(lower)
    }

    fun findMatchedRisk(targetName: String, description: String = ""): String? {
        val combined = "$targetName $description".trim().lowercase(Locale.ROOT)
        if (combined.isBlank()) return null
        HIGH_RISK_UI_TERMS.firstOrNull { combined.contains(it) }?.let { return it }
        HIGH_RISK_BOUNDARY_WORDS.firstOrNull { it.containsMatchIn(combined) }?.let { return it.pattern }
        return null
    }

    /**
     * Checks if clicking [targetName] or [description] is a high-risk financial/destructive action
     * that requires explicit single-use user confirmation before tapping.
     */
    @Synchronized
    fun evaluateUiClickSafety(
        targetName: String,
        description: String = "",
        recentUserSpeech: String = ""
    ): Pair<Boolean, String?> {
        val combined = "$targetName $description".trim().lowercase(Locale.ROOT)
        if (combined.isBlank()) return Pair(true, null)

        val matchedRisk = findMatchedRisk(targetName, description) ?: return Pair(true, null)

        val approved = approvedSingleUseTarget
        val withinTtl = approved != null && (System.currentTimeMillis() - approvedAtMs <= CONFIRMATION_TTL_MS)
        val targetMatchesApproved = approved != null && (
            combined.contains(approved) ||
                approved.contains(targetName.trim().lowercase(Locale.ROOT).takeIf { it.length >= 3 } ?: "____")
        )

        if (withinTtl && targetMatchesApproved) {
            logI("Single-use high-risk UI action '$targetName' ($matchedRisk) permitted and consumed.")
            approvedSingleUseTarget = null
            approvedAtMs = 0L
            return Pair(true, null)
        }

        // Allow direct inline confirmation only if both explicit confirmation phrase and matching pending target exist
        if (recentUserSpeech.isNotBlank() && hasPendingConfirmation() && consumeMatchingConfirmation(recentUserSpeech)) {
            approvedSingleUseTarget = null
            approvedAtMs = 0L
            return Pair(true, null)
        }

        stagePendingConfirmation(targetName.ifBlank { matchedRisk }, matchedRisk)
        val displayTarget = targetName.ifBlank { matchedRisk }
        val warning = "Safety Gate: Action '$displayTarget' involves a high-risk operation ($matchedRisk). Ask the user for explicit verbal confirmation before proceeding."
        logW(warning)
        return Pair(false, warning)
    }

    /**
     * Evaluates non-UI or planned orchestrator tool calls against Tier 3 High-Risk rules.
     */
    @Synchronized
    fun evaluateToolSafety(
        toolName: String,
        argsDescription: String,
        recentUserSpeech: String = ""
    ): Pair<Boolean, String?> {
        return evaluateUiClickSafety(
            targetName = argsDescription,
            description = toolName,
            recentUserSpeech = recentUserSpeech
        )
    }
}
