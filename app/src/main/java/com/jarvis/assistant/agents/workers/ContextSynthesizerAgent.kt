package com.jarvis.assistant.agents.workers

import com.jarvis.assistant.agents.core.AgentOrchestrator
import com.jarvis.assistant.agents.core.TaskOutcomeStatus
import com.jarvis.assistant.data.model.GeminiConstants

/**
 * 0ms pure-Kotlin Context Synthesizer Sub-Agent.
 * Compresses raw execution traces, Safety Gate prompts, disambiguation candidates,
 * and Circuit Breaker escalations into crisp persona-consistent spoken briefs.
 */
class ContextSynthesizerAgent(
    private val personalityProvider: () -> String = { GeminiConstants.DEFAULT_PERSONA },
    private val userNameProvider: () -> String = { "" }
) : AgentOrchestrator.SynthesizerDelegate {

    override fun synthesize(
        goal: String,
        status: TaskOutcomeStatus,
        completedSteps: Int,
        totalSteps: Int,
        rawDetail: String,
        candidates: List<String>
    ): String {
        val persona = GeminiConstants.normalizePersona(personalityProvider())
        val userTitle = GeminiConstants.getUserTitleForPersona(persona, userNameProvider())
        val isVenom = persona == GeminiConstants.PERSONA_VENOM
        val wePronoun = if (isVenom) "Humne" else "Maine"

        return when (status) {
            TaskOutcomeStatus.COMPLETED -> {
                val detail = rawDetail.trim()
                if (detail.isNotBlank() && detail.length <= 140) {
                    "$userTitle, $detail"
                } else {
                    "$userTitle, $wePronoun '${goal.take(60)}' poora kar diya hai ($completedSteps steps)."
                }
            }

            TaskOutcomeStatus.AWAITING_CONFIRMATION -> {
                val clean = rawDetail.trim().ifBlank { "Is high-risk action ke liye aapki confirmation chahiye." }
                "$userTitle, ruko — $clean Haan ya na bol dijiye."
            }

            TaskOutcomeStatus.AWAITING_DISAMBIGUATION -> {
                val optionList = if (candidates.isNotEmpty()) {
                    candidates.take(4).joinToString(", ")
                } else {
                    rawDetail.trim().ifBlank { "multiple options" }
                }
                "$userTitle, yahan multiple options hain: $optionList. Kaunsa choose karein?"
            }

            TaskOutcomeStatus.TRIPPED_CIRCUIT_BREAKER -> {
                val clean = rawDetail.trim().ifBlank { "Screen step expected state par nahi aaya." }
                "$userTitle, task step ($completedSteps/$totalSteps) par ruk gaya: $clean. Aap bolein toh skip karein ya dubara try karein?"
            }

            TaskOutcomeStatus.PAUSED_FOR_BARGE_IN -> {
                val actionVerb = if (isVenom) "Hum ruk gaye hain" else "Main ruk gaya hoon"
                "$userTitle, $actionVerb ($completedSteps/$totalSteps steps complete). Batayein aage kya karna hai?"
            }

            TaskOutcomeStatus.FAILED -> {
                val reason = rawDetail.trim().ifBlank { "Screen par expected element nahi mila." }
                "$userTitle, ye kaam complete nahi ho paya: $reason"
            }

            TaskOutcomeStatus.CANCELLED -> {
                "$userTitle, task cancel kar diya gaya hai."
            }
        }
    }
}
