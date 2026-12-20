package com.jarvis.assistant.agents.workers

import android.content.Context
import android.net.Uri
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.agents.core.AgentOrchestrator
import com.jarvis.assistant.agents.core.PlannedStep
import com.jarvis.assistant.agents.core.StepActionType
import com.jarvis.assistant.agents.core.StepExecutionResult
import com.jarvis.assistant.agents.core.ToolExecutionRequest
import com.jarvis.assistant.agents.core.ToolExecutionResponse
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.phone.WifiAndTileBackgroundToggler
import com.jarvis.assistant.automation.safety.ExecutionSafetyGate
import com.jarvis.assistant.automation.youtube.YouTubeController
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.network.WeatherEngine
import com.jarvis.assistant.util.AppLauncher
import com.jarvis.assistant.util.BuiltInChromeEngine
import com.jarvis.assistant.util.ContactCaller
import com.jarvis.assistant.util.IndianCalendarHelper
import com.jarvis.assistant.util.SmartReplyFormatter
import com.jarvis.assistant.util.WhatsAppMessenger
import com.jarvis.assistant.vision.VisualTaskOrchestrator
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Specialized System Tool Executor Sub-Agent.
 * Handles all deterministic OS controls, telephony, WhatsApp/SMS, YouTube/custom media playback,
 * schedules, alarms/timers, notifications, weather, briefings, and memory updates while enforcing
 * Tier 2 preferences and Tier 3 Safety Gate checks.
 */
class SystemToolExecutorAgent(
    private val context: Context,
    private val app: JarvisApp,
    private val onFlushAudio: () -> Unit = {},
    private val onMinimizeToHome: () -> Unit = {},
    private val onEnterStandby: () -> Unit = {},
    private val onEmitEvent: suspend (String) -> Unit = {},
    private val onSwitchPersona: suspend (String) -> Unit = {}
) : AgentOrchestrator.SystemToolDelegate {

    companion object {
        private const val TAG = "SystemToolExecutorAgent"

        private fun isFailureStatusMessage(msg: String): Boolean {
            val lower = msg.trim().lowercase(Locale.ROOT)
            return lower.startsWith("could not") ||
                lower.startsWith("failed") ||
                lower.startsWith("unable to") ||
                lower.startsWith("please grant") ||
                lower.startsWith("please specify") ||
                lower.startsWith("no ") ||
                lower.contains("not found") ||
                lower.contains("not granted") ||
                lower.contains("unavailable")
        }

        private fun logI(msg: String) {
            try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
        }

        private fun logW(msg: String) {
            try { Log.w(TAG, msg) } catch (_: RuntimeException) {}
        }
    }

    private fun optStr(args: Map<String, Any?>, key: String, default: String = ""): String {
        val v = args[key] ?: return default
        return v.toString().trim()
    }

    private fun optBool(args: Map<String, Any?>, key: String, default: Boolean): Boolean {
        return when (val v = args[key]) {
            is Boolean -> v
            is String -> v.trim().toBooleanStrictOrNull() ?: default
            is Number -> v.toInt() != 0
            else -> default
        }
    }

    private fun optInt(args: Map<String, Any?>, key: String): Int? {
        return when (val v = args[key]) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    private fun optLong(args: Map<String, Any?>, key: String): Long? {
        return when (val v = args[key]) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull()
            else -> null
        }
    }

    /**
     * Allows [UiControllerAgent] to execute OS/comms steps directly inside multi-step plans.
     */
    suspend fun executePlannedSystemStep(step: PlannedStep): StepExecutionResult {
        val req = when (step.actionType) {
            StepActionType.SYSTEM_TOGGLE -> ToolExecutionRequest(
                callId = "step_${step.stepIndex}",
                toolName = "toggle_system_setting",
                args = mapOf(
                    "setting" to step.target,
                    "state" to step.value.ifBlank { "on" }
                ),
                userUtterance = step.description
            )
            StepActionType.MEDIA_PLAY -> ToolExecutionRequest(
                callId = "step_${step.stepIndex}",
                toolName = "search_and_play_youtube",
                args = mapOf("query" to step.target.ifBlank { step.value }),
                userUtterance = step.description
            )
            StepActionType.CALL -> ToolExecutionRequest(
                callId = "step_${step.stepIndex}",
                toolName = "call_contact",
                args = mapOf("contact_name" to step.target.ifBlank { step.value }),
                userUtterance = step.description
            )
            StepActionType.MESSAGE -> {
                val combinedHint = "${step.target} ${step.description}".lowercase(Locale.ROOT)
                val isTelegramOrInsta = combinedHint.contains("telegram") ||
                    Regex("""\b(tg|tele)\b""").containsMatchIn(combinedHint) ||
                    combinedHint.contains("instagram") ||
                    combinedHint.contains("insta")
                if (isTelegramOrInsta) {
                    val appHint = if (combinedHint.contains("instagram") || combinedHint.contains("insta")) "instagram" else "telegram"
                    val deepLink = AppLauncher.resolveMainstreamDeepLink(
                        targetOrQuery = "${step.target} ${step.description}".trim(),
                        message = step.value,
                        preferAppHint = appHint
                    )
                    if (deepLink != null) {
                        val launched = AppLauncher.openDeepLink(
                            context = context,
                            uri = deepLink.primaryUri,
                            fallbackPackage = deepLink.fallbackPackage,
                            fallbackWebUrl = deepLink.fallbackWebUrl
                        )
                        val msg = if (launched) {
                            if (deepLink.requiresContactSelection) {
                                "${deepLink.description}. Please select the matching chat to send."
                            } else {
                                "Opened ${deepLink.description}."
                            }
                        } else {
                            "Could not open ${deepLink.appKey} deep link."
                        }
                        return StepExecutionResult(
                            stepIndex = step.stepIndex,
                            success = launched,
                            message = msg,
                            requiresDisambiguation = launched && deepLink.requiresContactSelection
                        )
                    }
                }
                ToolExecutionRequest(
                    callId = "step_${step.stepIndex}",
                    toolName = "send_whatsapp_message",
                    args = mapOf(
                        "recipient_name" to step.target,
                        "message" to step.value,
                        "confirmed" to false
                    ),
                    userUtterance = step.description
                )
            }
            StepActionType.OPEN_URL -> ToolExecutionRequest(
                callId = "step_${step.stepIndex}",
                toolName = "open_website",
                args = mapOf("query" to step.target.ifBlank { step.value }),
                userUtterance = step.description
            )
            else -> ToolExecutionRequest(
                callId = "step_${step.stepIndex}",
                toolName = step.actionType.name.lowercase(Locale.ROOT),
                args = mapOf("target" to step.target, "value" to step.value)
            )
        }
        val resp = executeTool(req)
        return StepExecutionResult(
            stepIndex = step.stepIndex,
            success = resp.success,
            message = resp.message,
            requiresConfirmation = resp.requiresUserConfirmation,
            requiresDisambiguation = resp.requiresDisambiguation,
            candidates = resp.candidates,
            screenStateSummary = resp.currentStateSummary
        )
    }

    override suspend fun executeTool(request: ToolExecutionRequest): ToolExecutionResponse {
        val name = request.toolName.trim()
        val args = request.args

        // Tier 3 Safety Gate check across all tool invocations
        val safetyDescriptor = args.values.filterNotNull().joinToString(" ")
        val (allowedByGate, safetyWarning) = ExecutionSafetyGate.evaluateToolSafety(
            toolName = name,
            argsDescription = safetyDescriptor,
            recentUserSpeech = request.userUtterance
        )
        if (!allowedByGate) {
            return ToolExecutionResponse(
                success = false,
                message = safetyWarning ?: "Confirmation required before executing $name.",
                requiresUserConfirmation = true
            )
        }

        val preferences = app.preferences

        return when (name) {
            "open_app" -> {
                if (app.taskLearningManager.isTeaching.value) {
                    ToolExecutionResponse(
                        success = true,
                        message = "Teach Mode is active: User is demonstrating the steps physically on screen. Do not open apps yourself; wait until user says 'Save kar lo'."
                    )
                } else {
                    val appName = optStr(args, "app_name")
                    val appNumber = optInt(args, "app_number")
                    val directDeepLink = if (
                        appName.contains("://") ||
                        appName.contains("t.me/", ignoreCase = true) ||
                        appName.contains("instagram.com/", ignoreCase = true) ||
                        appName.contains("wa.me/", ignoreCase = true)
                    ) {
                        AppLauncher.resolveMainstreamDeepLink(appName)
                    } else null
                    if (directDeepLink != null) {
                        val launched = AppLauncher.openDeepLink(
                            context = context,
                            uri = directDeepLink.primaryUri,
                            fallbackPackage = directDeepLink.fallbackPackage,
                            fallbackWebUrl = directDeepLink.fallbackWebUrl
                        )
                        return ToolExecutionResponse(
                            success = launched,
                            message = if (launched) "${directDeepLink.description}." else "Failed to open ${directDeepLink.appKey} link.",
                            payload = mapOf("channel" to directDeepLink.appKey)
                        )
                    }
                    when (val openRes = AppLauncher.openAppResult(context, appName, appNumber)) {
                        is AppLauncher.OpenAppResult.Success -> {
                            app.taskContextStack.recordTaskStep(
                                toolName = "open_app",
                                goalDescription = "Interacting with ${openRes.app.label}",
                                targetAppOrContact = openRes.app.label,
                                stepSummary = "Opened ${openRes.app.label}"
                            )
                            delay(600)
                            val summary = VisualTaskOrchestrator.getInstance().inspectScreen(waitForContent = true)
                            ToolExecutionResponse(
                                success = true,
                                message = "Opened ${openRes.app.label}.",
                                currentStateSummary = summary
                            )
                        }
                        is AppLauncher.OpenAppResult.MultipleFound -> {
                            val candidateNames = openRes.matches.mapIndexed { idx, appInfo ->
                                "${idx + 1}. ${appInfo.label}"
                            }
                            ToolExecutionResponse(
                                success = false,
                                requiresDisambiguation = true,
                                candidates = candidateNames,
                                message = "Multiple instances found for $appName: ${candidateNames.joinToString(", ")}. Ask the user which one (1 or 2) to open."
                            )
                        }
                        is AppLauncher.OpenAppResult.NotFound -> ToolExecutionResponse(
                            success = false,
                            message = "App '${openRes.appName}' was not found on this device."
                        )
                        is AppLauncher.OpenAppResult.Failure -> ToolExecutionResponse(
                            success = false,
                            message = "Failed to open $appName."
                        )
                    }
                }
            }

            "open_website" -> {
                val targetUrls = mutableListOf<String>()
                val rawUrls = args["urls"]
                when (rawUrls) {
                    is List<*> -> rawUrls.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }.forEach { targetUrls.add(it) }
                    is org.json.JSONArray -> {
                        for (i in 0 until rawUrls.length()) {
                            val u = rawUrls.optString(i, "").trim()
                            if (u.isNotEmpty()) targetUrls.add(u)
                        }
                    }
                }
                val query = optStr(args, "query")
                if (query.isNotEmpty()) {
                    val queryDeepLink = AppLauncher.resolveMainstreamDeepLink(query)
                    if (queryDeepLink != null && targetUrls.isEmpty()) {
                        val launched = AppLauncher.openDeepLink(
                            context = context,
                            uri = queryDeepLink.primaryUri,
                            fallbackPackage = queryDeepLink.fallbackPackage,
                            fallbackWebUrl = queryDeepLink.fallbackWebUrl
                        )
                        return ToolExecutionResponse(
                            success = launched,
                            message = if (launched) "${queryDeepLink.description}." else "Could not open ${queryDeepLink.appKey} link.",
                            payload = mapOf("channel" to queryDeepLink.appKey)
                        )
                    }
                    for (u in app.phoneControlManager.extractUrlsFromText(query)) {
                        if (!targetUrls.contains(u)) targetUrls.add(u)
                    }
                    if (targetUrls.isEmpty()) {
                        app.phoneControlManager.parseTargetUrl(query)?.let { targetUrls.add(it) }
                    }
                }
                if (targetUrls.size == 1) {
                    val singleDeepLink = AppLauncher.resolveMainstreamDeepLink(targetUrls.first())
                    if (singleDeepLink != null && AppLauncher.openDeepLink(
                            context = context,
                            uri = singleDeepLink.primaryUri,
                            fallbackPackage = singleDeepLink.fallbackPackage,
                            fallbackWebUrl = singleDeepLink.fallbackWebUrl
                        )
                    ) {
                        return ToolExecutionResponse(
                            success = true,
                            message = "${singleDeepLink.description}.",
                            payload = mapOf("channel" to singleDeepLink.appKey)
                        )
                    }
                }
                if (targetUrls.isEmpty() && query.isNotBlank()) {
                    targetUrls.add("https://www.google.com/search?q=${Uri.encode(query)}")
                }
                val ok = app.phoneControlManager.openUrlsInChromeTabs(targetUrls)
                ToolExecutionResponse(
                    success = ok,
                    message = if (ok) {
                        if (targetUrls.size > 1) "Opened ${targetUrls.size} websites in separate Chrome tabs: ${targetUrls.joinToString(", ")}."
                        else "Opened ${targetUrls.firstOrNull() ?: "website"} in Chrome."
                    } else {
                        "Could not open the requested websites."
                    }
                )
            }

            "search_in_chrome" -> {
                val query = optStr(args, "query")
                val extracted = app.phoneControlManager.extractUrlsFromText(query)
                if (extracted.isNotEmpty()) {
                    val ok = app.phoneControlManager.openUrlsInChromeTabs(extracted)
                    ToolExecutionResponse(
                        success = ok,
                        message = if (extracted.size > 1) "Opened ${extracted.size} websites in separate Chrome tabs: ${extracted.joinToString(", ")}." else "Opened ${extracted.first()} in Chrome."
                    )
                } else {
                    val targetUrl = app.phoneControlManager.parseTargetUrl(query)
                    val searchUrl = targetUrl ?: "https://www.google.com/search?q=${Uri.encode(query)}"
                    val ok = app.phoneControlManager.openUrlsInChromeTabs(listOf(searchUrl))
                    ToolExecutionResponse(
                        success = ok,
                        message = if (targetUrl != null) "Opened $targetUrl in Chrome." else "Searched \"$query\" in Chrome."
                    )
                }
            }

            "search_and_play_youtube" -> {
                val query = optStr(args, "query")
                onFlushAudio()
                val apiKey = app.youTubePreferences.youtubeApiKey
                val effectiveQuery = if (query.isBlank() || query.lowercase(Locale.ROOT) in setOf("video", "song", "a song", "songs")) {
                    "my favorite song"
                } else {
                    query
                }
                val resolvedSong = app.memoryManager.resolveSongQuery(effectiveQuery)
                app.memoryManager.trackSongPlay(resolvedSong)
                val playResult = YouTubeController.searchAndPlay(context, resolvedSong, apiKey)
                ToolExecutionResponse(
                    success = playResult.success,
                    message = playResult.message ?: if (playResult.success) "Playing $resolvedSong on YouTube." else "Could not play on YouTube."
                )
            }

            "search_youtube" -> {
                val query = optStr(args, "query")
                val lower = query.lowercase(Locale.ROOT)
                val isPlayIntent = lower.startsWith("play ") ||
                    lower in setOf("play", "video", "play video", "a video", "song", "play song", "a song", "music") ||
                    lower.contains(" chalao") ||
                    lower.contains(" bajao")
                if (isPlayIntent) {
                    onFlushAudio()
                    val apiKey = app.youTubePreferences.youtubeApiKey
                    val effectiveQuery = if (query.isBlank() || lower in setOf("video", "play video", "song", "play song", "a song", "songs")) {
                        "my favorite song"
                    } else {
                        query.replace(Regex("(?i)^play\\s+"), "")
                    }
                    val resolvedSong = app.memoryManager.resolveSongQuery(effectiveQuery)
                    app.memoryManager.trackSongPlay(resolvedSong)
                    val playResult = YouTubeController.searchAndPlay(context, resolvedSong, apiKey)
                    ToolExecutionResponse(
                        success = playResult.success,
                        message = playResult.message ?: if (playResult.success) "Playing $resolvedSong on YouTube." else "Could not play on YouTube."
                    )
                } else {
                    val searchResult = YouTubeController.searchYouTube(context, query)
                    ToolExecutionResponse(
                        success = searchResult.success,
                        message = searchResult.message ?: "Opened YouTube search results."
                    )
                }
            }

            "youtube_accessibility_action" -> {
                val action = optStr(args, "action")
                val a11y = JarvisAccessibilityService.instance
                if (a11y != null) {
                    val actionOk = when (action) {
                        "skip_ad" -> a11y.skipAd()
                        "like" -> a11y.likeVideo()
                        "subscribe" -> a11y.subscribeChannel()
                        "open_channel" -> a11y.openChannel()
                        "fullscreen" -> a11y.toggleFullscreen()
                        "click_first" -> a11y.clickFirstVideoResult()
                        else -> false
                    }
                    ToolExecutionResponse(
                        success = actionOk,
                        message = if (actionOk) "Action '$action' executed." else "Could not perform action '$action'."
                    )
                } else {
                    ToolExecutionResponse(
                        success = false,
                        message = "Accessibility service is not enabled. Please enable it in Settings."
                    )
                }
            }

            "media_playback_control" -> {
                val action = optStr(args, "action")
                val ok = YouTubeController.sendMediaKey(context, action)
                ToolExecutionResponse(
                    success = ok,
                    message = if (ok) "Media action '$action' performed." else "Failed to perform media action '$action'."
                )
            }

            "send_whatsapp_message" -> {
                val rawRecipient = optStr(args, "recipient_name")
                val resolvedRecipient = app.memoryManager.resolvePreferredContact(rawRecipient) ?: rawRecipient
                val activeCallContact = app.callManager.getRecentOrActiveCallContact()
                val isCallerTarget = resolvedRecipient.isBlank() ||
                    resolvedRecipient.lowercase(Locale.ROOT) in listOf("caller", "him", "her", "them", "usko", "unhe", "unko") ||
                    (activeCallContact != null && activeCallContact.name.equals(resolvedRecipient, ignoreCase = true))
                val recipient = if (isCallerTarget && activeCallContact != null) activeCallContact.name else resolvedRecipient
                val rawMessage = optStr(args, "message")
                val message = SmartReplyFormatter.formatSmartReply(rawInput = rawMessage, recipientName = recipient)
                val appNumber = optInt(args, "app_number")
                val confirmed = optBool(args, "confirmed", true)
                onFlushAudio()
                val userTitle = GeminiConstants.getUserTitleForPersona(preferences.personality, preferences.userName)

                if (isCallerTarget && activeCallContact != null) {
                    val replyStatus = app.callManager.rejectCallWithMessage(message, explicitChannel = null)
                    ToolExecutionResponse(
                        success = !isFailureStatusMessage(replyStatus),
                        message = replyStatus
                    )
                } else {
                    when (val waResult = WhatsAppMessenger.sendMessage(context, recipient, message, appNumber, confirmed)) {
                        is WhatsAppMessenger.SendResult.Success -> {
                            val channelMsg = when {
                                waResult.appName.contains("SMS", ignoreCase = true) ->
                                    "$userTitle, WhatsApp available nahi tha isliye ${waResult.contactName} ko SMS ke zariye message bheja hai: \"$message\"."
                                waResult.appName.contains("Background", ignoreCase = true) ->
                                    "$userTitle, ${waResult.contactName} ko WhatsApp par silent background reply bhej diya hai: \"$message\"."
                                else ->
                                    "$userTitle, ${waResult.contactName} ke liye ${waResult.appName} chat open karke message send trigger kar diya hai: \"$message\"."
                            }
                            ToolExecutionResponse(
                                success = true,
                                message = channelMsg,
                                payload = mapOf("channel" to waResult.appName)
                            )
                        }
                        is WhatsAppMessenger.SendResult.RequiresConfirmation -> ToolExecutionResponse(
                            success = false,
                            requiresUserConfirmation = true,
                            message = "Please confirm sending WhatsApp message to ${waResult.contactName}: \"${waResult.message}\"."
                        )
                        is WhatsAppMessenger.SendResult.MultipleAppsFound -> ToolExecutionResponse(
                            success = false,
                            requiresDisambiguation = true,
                            message = "Multiple WhatsApp apps found (${waResult.count}). Ask user to specify WhatsApp 1 or 2."
                        )
                        is WhatsAppMessenger.SendResult.ContactNotFound -> ToolExecutionResponse(
                            success = false,
                            message = "Could not find contact ${waResult.name}."
                        )
                        is WhatsAppMessenger.SendResult.MultipleContactsFound -> ToolExecutionResponse(
                            success = false,
                            requiresDisambiguation = true,
                            candidates = waResult.matches.take(5),
                            message = "Multiple contacts found for '${waResult.name}': ${waResult.matches.take(5).joinToString(", ")}. Ask the user which contact to message."
                        )
                        is WhatsAppMessenger.SendResult.MissingPermission -> ToolExecutionResponse(
                            success = false,
                            message = "Contacts permission not granted."
                        )
                        is WhatsAppMessenger.SendResult.Error -> ToolExecutionResponse(
                            success = false,
                            message = waResult.reason
                        )
                    }
                }
            }

            "whatsapp_call" -> {
                val rawRecipient = optStr(args, "recipient_name")
                val recipient = app.memoryManager.resolvePreferredContact(rawRecipient) ?: rawRecipient
                val callType = optStr(args, "call_type", "voice")
                val appNumber = optInt(args, "app_number")
                val confirmed = optBool(args, "confirmed", true)
                onFlushAudio()
                when (val callResult = WhatsAppMessenger.placeCall(context, recipient, callType, appNumber, confirmed)) {
                    is WhatsAppMessenger.CallResult.Success -> ToolExecutionResponse(
                        success = true,
                        message = "Initiated ${callResult.callType} call to ${callResult.contactName} via ${callResult.appName}.",
                        payload = mapOf("channel" to callResult.appName)
                    )
                    is WhatsAppMessenger.CallResult.RequiresConfirmation -> ToolExecutionResponse(
                        success = false,
                        requiresUserConfirmation = true,
                        message = "Please confirm WhatsApp ${callResult.callType} call to ${callResult.contactName}."
                    )
                    is WhatsAppMessenger.CallResult.MultipleAppsFound -> ToolExecutionResponse(
                        success = false,
                        requiresDisambiguation = true,
                        message = "Multiple WhatsApp apps found (${callResult.count}). Ask user to specify WhatsApp 1 or 2."
                    )
                    is WhatsAppMessenger.CallResult.ContactNotFound -> ToolExecutionResponse(
                        success = false,
                        message = "Could not find contact ${callResult.name}."
                    )
                    is WhatsAppMessenger.CallResult.MultipleContactsFound -> ToolExecutionResponse(
                        success = false,
                        requiresDisambiguation = true,
                        candidates = callResult.matches.take(5),
                        message = "Multiple contacts found for '${callResult.name}': ${callResult.matches.take(5).joinToString(", ")}. Ask the user which one to call."
                    )
                    is WhatsAppMessenger.CallResult.MissingPermission -> ToolExecutionResponse(
                        success = false,
                        message = "Contacts permission not granted."
                    )
                    is WhatsAppMessenger.CallResult.Error -> ToolExecutionResponse(
                        success = false,
                        message = callResult.reason
                    )
                }
            }

            "call_contact" -> {
                val rawContact = optStr(args, "contact_name")
                val contact = app.memoryManager.resolvePreferredContact(rawContact) ?: rawContact
                onFlushAudio()
                when (val callResult = ContactCaller.callContact(context, contact)) {
                    is ContactCaller.CallResult.Success -> ToolExecutionResponse(
                        success = true,
                        message = "Calling ${callResult.contact.name} (${callResult.contact.number})."
                    )
                    is ContactCaller.CallResult.NoMatch -> ToolExecutionResponse(
                        success = false,
                        message = "Could not find contact $contact."
                    )
                    is ContactCaller.CallResult.MultipleMatches -> {
                        val candidateList = callResult.matches.take(5).map { "${it.name} (${it.number})" }
                        ToolExecutionResponse(
                            success = false,
                            requiresDisambiguation = true,
                            candidates = candidateList,
                            message = "Multiple contacts match '$contact': ${candidateList.joinToString(", ")}. Ask the user which one to call."
                        )
                    }
                    is ContactCaller.CallResult.MissingPermission -> ToolExecutionResponse(
                        success = false,
                        message = "Call phone permission not granted."
                    )
                    is ContactCaller.CallResult.CallFailed -> ToolExecutionResponse(
                        success = false,
                        message = "Could not place phone call."
                    )
                }
            }

            "set_volume" -> {
                app.voiceVolumeGuard.onUserExplicitVolumeChange()
                val action = optStr(args, "action").lowercase(Locale.ROOT)
                val pct = optInt(args, "percentage")?.takeIf { it in 0..100 }
                val msg = when {
                    action in listOf("mute", "silent", "silence", "off") || (action == "set" && pct == 0) ->
                        app.phoneControlManager.muteVolume(true)
                    action == "unmute" ->
                        app.phoneControlManager.muteVolume(false)
                    action in listOf("max", "full", "maximum") ->
                        app.phoneControlManager.setVolumePercent(100)
                    pct != null && action in listOf("", "set", "level", "change", "adjust") ->
                        app.phoneControlManager.setVolumePercent(pct)
                    action in listOf("increase", "up", "raise", "louder", "higher", "badhao") ->
                        if (pct != null && pct > 25) app.phoneControlManager.setVolumePercent(pct)
                        else app.phoneControlManager.adjustVolume(true)
                    action in listOf("decrease", "down", "lower", "softer", "quieter", "reduce", "kam") ->
                        if (pct != null && pct > 0) app.phoneControlManager.setVolumePercent(pct)
                        else app.phoneControlManager.adjustVolume(false)
                    pct != null -> app.phoneControlManager.setVolumePercent(pct)
                    else -> app.phoneControlManager.adjustVolume(true)
                }
                ToolExecutionResponse(success = !isFailureStatusMessage(msg), message = msg)
            }

            "manage_incoming_call" -> {
                val action = optStr(args, "action").lowercase(Locale.ROOT)
                val customMessage = optStr(args, "custom_message").takeIf { it.isNotEmpty() }
                val msg = when (action) {
                    "answer_normal", "answer", "pickup", "pick_up" -> app.callManager.answerIncomingCall(onSpeaker = false)
                    "answer_speaker", "speaker", "pickup_speaker" -> app.callManager.answerIncomingCall(onSpeaker = true)
                    "reject", "decline", "cut" -> app.callManager.rejectIncomingCall()
                    "reject_with_message", "reject_message" -> app.callManager.rejectCallWithMessage(customMessage, explicitChannel = null)
                    "send_reject_message_whatsapp", "whatsapp" ->
                        if (app.callManager.hasPendingRejectChannelChoice()) app.callManager.confirmRejectMessageChannel("whatsapp")
                        else app.callManager.rejectCallWithMessage(customMessage, explicitChannel = "whatsapp")
                    "send_reject_message_sms", "sms" ->
                        if (app.callManager.hasPendingRejectChannelChoice()) app.callManager.confirmRejectMessageChannel("sms")
                        else app.callManager.rejectCallWithMessage(customMessage, explicitChannel = "sms")
                    else -> "Unknown call action: $action"
                }
                ToolExecutionResponse(
                    success = !isFailureStatusMessage(msg) && !msg.startsWith("Unknown call action"),
                    message = msg
                )
            }

            "set_brightness" -> {
                val action = optStr(args, "action").lowercase(Locale.ROOT)
                val pct = optInt(args, "percentage")?.takeIf { it in 0..100 }
                val msg = when {
                    pct != null && (action.isEmpty() || action == "set") -> app.phoneControlManager.setBrightnessPercent(pct)
                    action in listOf("max", "full", "maximum", "100") -> app.phoneControlManager.setBrightnessPercent(100)
                    action in listOf("min", "minimum", "zero", "0") -> app.phoneControlManager.setBrightnessPercent(10)
                    action in listOf("increase", "up", "raise", "brighter", "higher", "badhao", "zyada") ->
                        if (pct != null) app.phoneControlManager.setBrightnessPercent(pct) else app.phoneControlManager.adjustBrightness(true)
                    action in listOf("decrease", "down", "lower", "dim", "dimmer", "kam", "ghatao") ->
                        if (pct != null) app.phoneControlManager.setBrightnessPercent(pct) else app.phoneControlManager.adjustBrightness(false)
                    pct != null -> app.phoneControlManager.setBrightnessPercent(pct)
                    else -> app.phoneControlManager.adjustBrightness(true)
                }
                ToolExecutionResponse(success = !isFailureStatusMessage(msg), message = msg)
            }

            "builtin_chrome_search" -> {
                val query = optStr(args, "query")
                val searchExtracted = BuiltInChromeEngine.searchAndExtract(query)
                ToolExecutionResponse(
                    success = searchExtracted.isNotBlank(),
                    message = searchExtracted,
                    payload = mapOf("result" to searchExtracted)
                )
            }

            "go_to_background" -> {
                onMinimizeToHome()
                onEnterStandby()
                ToolExecutionResponse(success = true, message = "Sent JARVIS to background standby mode.")
            }

            "set_flashlight" -> {
                val enabled = optBool(args, "enabled", true)
                val msg = app.phoneControlManager.setFlashlight(enabled)
                ToolExecutionResponse(success = !isFailureStatusMessage(msg), message = msg)
            }

            "click_ui_element" -> {
                if (app.taskLearningManager.isTeaching.value) {
                    ToolExecutionResponse(
                        success = true,
                        message = "Teach Mode is active: User is demonstrating the steps physically on screen. Wait until user says 'Save kar lo'."
                    )
                } else {
                    val targetName = optStr(args, "target_name")
                    val elementId = optInt(args, "element_id")
                    val isToggle = optBool(args, "is_toggle", false)
                    val longPress = optBool(args, "long_press", false)
                    val desc = optStr(args, "description")
                    val actionRes = VisualTaskOrchestrator.getInstance().handleClick(targetName, elementId, desc, isToggle, longPress)
                    if (actionRes.success) {
                        app.taskContextStack.recordTaskStep(
                            toolName = "click_ui_element",
                            goalDescription = "",
                            stepSummary = "${if (longPress) "Long-pressed" else "Clicked"} '${targetName.ifBlank { desc }}'"
                        )
                    }
                    ToolExecutionResponse(
                        success = actionRes.success,
                        message = actionRes.message,
                        requiresUserConfirmation = actionRes.requiresUserConfirmation,
                        requiresDisambiguation = actionRes.requiresDisambiguation,
                        isNoOp = actionRes.isNoOp,
                        candidates = actionRes.candidates,
                        currentStateSummary = actionRes.currentStateSummary
                    )
                }
            }

            "perform_gesture" -> {
                if (app.taskLearningManager.isTeaching.value) {
                    ToolExecutionResponse(success = true, message = "Teach Mode is active: Wait until user says 'Save kar lo'.")
                } else {
                    val action = optStr(args, "action", "tap")
                    val x = optInt(args, "x") ?: 500
                    val y = optInt(args, "y") ?: 500
                    val endX = optInt(args, "end_x")
                    val endY = optInt(args, "end_y")
                    val durationMs = optLong(args, "duration_ms")
                    val actionRes = VisualTaskOrchestrator.getInstance().handleGesture(action, x, y, endX, endY, durationMs)
                    if (actionRes.success) {
                        app.taskContextStack.recordTaskStep(
                            toolName = "perform_gesture",
                            goalDescription = "",
                            stepSummary = "Performed $action at ($x,$y)"
                        )
                    }
                    ToolExecutionResponse(
                        success = actionRes.success,
                        message = actionRes.message,
                        requiresUserConfirmation = actionRes.requiresUserConfirmation,
                        isNoOp = actionRes.isNoOp,
                        currentStateSummary = actionRes.currentStateSummary
                    )
                }
            }

            "type_text" -> {
                if (app.taskLearningManager.isTeaching.value) {
                    ToolExecutionResponse(success = true, message = "Teach Mode is active: Wait until user says 'Save kar lo'.")
                } else {
                    val text = optStr(args, "text")
                    val targetInput = optStr(args, "target_input_name").takeIf { it.isNotBlank() }
                    val submit = optBool(args, "submit", false)
                    val clearExisting = optBool(args, "clear_existing", false)
                    val actionRes = VisualTaskOrchestrator.getInstance().handleType(text, targetInput, submit, clearExisting)
                    if (actionRes.success) {
                        app.taskContextStack.recordTaskStep(
                            toolName = "type_text",
                            goalDescription = "",
                            stepSummary = "Typed '$text' into '${targetInput ?: "input"}'",
                            draftPayload = text
                        )
                    }
                    ToolExecutionResponse(
                        success = actionRes.success,
                        message = actionRes.message,
                        requiresDisambiguation = actionRes.requiresDisambiguation,
                        isNoOp = actionRes.isNoOp,
                        candidates = actionRes.candidates,
                        currentStateSummary = actionRes.currentStateSummary
                    )
                }
            }

            "scroll_screen" -> {
                if (app.taskLearningManager.isTeaching.value) {
                    ToolExecutionResponse(success = true, message = "Teach Mode is active: Wait until user says 'Save kar lo'.")
                } else {
                    val dir = optStr(args, "direction", "down")
                    val dist = optStr(args, "distance", "small")
                    val actionRes = VisualTaskOrchestrator.getInstance().handleScroll(dir, dist)
                    if (actionRes.success) {
                        app.taskContextStack.recordTaskStep(
                            toolName = "scroll_screen",
                            goalDescription = "",
                            stepSummary = "Scrolled $dir ($dist)"
                        )
                    }
                    ToolExecutionResponse(
                        success = actionRes.success,
                        message = actionRes.message,
                        currentStateSummary = actionRes.currentStateSummary
                    )
                }
            }

            "press_key" -> {
                val key = optStr(args, "key", "back")
                val actionRes = VisualTaskOrchestrator.getInstance().handleKey(key)
                ToolExecutionResponse(
                    success = actionRes.success,
                    message = actionRes.message,
                    currentStateSummary = actionRes.currentStateSummary
                )
            }

            "task_completed" -> {
                val summary = optStr(args, "summary", "Task completed.")
                app.taskContextStack.completeCurrentTask(summary)
                ToolExecutionResponse(success = true, message = "Task completed: $summary")
            }

            "inspect_screen" -> {
                val summary = VisualTaskOrchestrator.getInstance().inspectScreen(waitForContent = true)
                ToolExecutionResponse(
                    success = true,
                    message = "Screen inspected successfully.",
                    currentStateSummary = summary,
                    payload = mapOf("screen_summary" to summary)
                )
            }

            "extract_fact" -> {
                val fact = optStr(args, "fact")
                val temporalType = optStr(args, "temporalType", "General")
                val resolvedTime = optStr(args, "resolvedTime").takeIf { it.isNotBlank() }
                val topic = optStr(args, "topic").takeIf { it.isNotBlank() }
                if (fact.isNotBlank()) {
                    val resolution = app.memoryManager.processExtractedFact(fact, temporalType, resolvedTime, topic)
                    ToolExecutionResponse(
                        success = true,
                        message = "Remembered fact: $fact (action: ${resolution.action})"
                    )
                } else {
                    ToolExecutionResponse(success = false, message = "Empty fact provided.")
                }
            }

            "read_notifications" -> {
                val filter = optStr(args, "app_or_sender_filter").takeIf { it.isNotBlank() }
                val unreadOnly = optBool(args, "unread_only", false)
                val summary = app.notificationManager.getNotificationsSummary(filter, unreadOnly)
                ToolExecutionResponse(
                    success = true,
                    message = summary,
                    payload = mapOf("notifications_summary" to summary)
                )
            }

            "stage_notification_reply" -> {
                val target = optStr(args, "target_sender_or_app", "last")
                val replyMsg = optStr(args, "reply_message")
                val (ok, msg) = app.notificationManager.stageVoiceReply(target, replyMsg)
                ToolExecutionResponse(success = ok, message = msg, requiresUserConfirmation = ok)
            }

            "confirm_notification_reply" -> {
                val confirmed = optBool(args, "confirmed", false)
                if (confirmed) {
                    val (ok, msg) = app.notificationManager.confirmAndSendReply()
                    ToolExecutionResponse(success = ok, message = msg)
                } else {
                    val msg = app.notificationManager.cancelPendingReply()
                    ToolExecutionResponse(success = true, message = msg)
                }
            }

            "add_schedule_item" -> {
                val title = optStr(args, "title")
                val desc = optStr(args, "description")
                val category = optStr(args, "category", "Task")
                val schedTime = optStr(args, "scheduled_time").takeIf { it.isNotBlank() }
                val delayMins = optInt(args, "delay_minutes")?.takeIf { it > 0 }
                val recurrence = optStr(args, "recurrence", "ONCE")
                if (title.isNotBlank()) {
                    val saved = app.scheduleManager.addScheduleItem(title, desc, category, schedTime, delayMins, recurrence)
                    ToolExecutionResponse(
                        success = true,
                        message = "Scheduled '${saved.title}' (${saved.category}) for ${saved.formattedScheduledTime}. Proactive notification and voice reminder set.",
                        payload = mapOf("schedule_id" to saved.id, "scheduled_for" to saved.formattedScheduledTime)
                    )
                } else {
                    ToolExecutionResponse(success = false, message = "Schedule title cannot be empty.")
                }
            }

            "get_schedule_items" -> {
                val filter = optStr(args, "filter", "upcoming")
                val summary = app.scheduleManager.getScheduleSummary(filter)
                ToolExecutionResponse(
                    success = true,
                    message = summary,
                    payload = mapOf("schedule_summary" to summary)
                )
            }

            "update_schedule_item" -> {
                val action = optStr(args, "action", "complete").lowercase(Locale.ROOT)
                val keywordOrId = optStr(args, "keyword_or_id")
                val msg = if (action == "delete" || action == "remove") {
                    app.scheduleManager.deleteScheduleItem(keywordOrId)
                } else {
                    app.scheduleManager.completeScheduleItem(keywordOrId)
                }
                ToolExecutionResponse(success = true, message = msg)
            }

            "get_current_time" -> {
                val liveIst = IndianCalendarHelper.getCurrentIstDateTimeString()
                ToolExecutionResponse(
                    success = true,
                    message = "EXACT LIVE IST TIME RIGHT NOW: $liveIst. Announce this exact time to the user.",
                    payload = mapOf("current_ist_time" to liveIst)
                )
            }

            "get_latest_news" -> {
                val category = optStr(args, "category", "top_india_and_world")
                val query = optStr(args, "query")
                val headlines = BuiltInChromeEngine.fetchTopNewsHeadlines(category, query.takeIf { it.isNotBlank() })
                ToolExecutionResponse(
                    success = headlines.isNotBlank(),
                    message = headlines,
                    payload = mapOf("headlines" to headlines)
                )
            }

            "start_teaching_task" -> {
                val taskName = optStr(args, "task_name", "Custom Taught Task")
                val msg = app.taskLearningManager.startTeaching(taskName)
                onEmitEvent("Teach Mode ON: $taskName")
                ToolExecutionResponse(success = true, message = msg)
            }

            "stop_and_save_taught_task" -> {
                val taskName = optStr(args, "task_name").takeIf { it.isNotBlank() }
                val aiSteps = optStr(args, "ai_refined_steps_summary").takeIf { it.isNotBlank() }
                val (ok, msg) = app.taskLearningManager.finishTeachingAndSave(taskName, aiSteps)
                onEmitEvent(msg)
                ToolExecutionResponse(success = ok, message = msg)
            }

            "cancel_teaching_task" -> {
                val msg = app.taskLearningManager.cancelTeaching()
                onEmitEvent(msg)
                ToolExecutionResponse(success = true, message = msg)
            }

            "save_taught_task_example" -> {
                val taskName = optStr(args, "task_name", "Custom Taught Task")
                val stepsGuide = optStr(args, "step_by_step_guide")
                val (ok, msg) = app.taskLearningManager.saveVerbalOrManualSkill(taskName, stepsGuide)
                onEmitEvent(msg)
                ToolExecutionResponse(success = ok, message = msg)
            }

            "switch_persona" -> {
                val rawTarget = optStr(args, "target_persona", GeminiConstants.DEFAULT_PERSONA)
                val normalized = GeminiConstants.normalizePersona(rawTarget)
                val newVoice = GeminiConstants.getVoiceForPersona(normalized)
                onSwitchPersona(normalized)
                ToolExecutionResponse(
                    success = true,
                    message = "Switching live persona to $normalized (voice: $newVoice) now.",
                    payload = mapOf("switched_to" to normalized, "voice" to newVoice)
                )
            }

            "toggle_system_setting" -> {
                val setting = optStr(args, "setting")
                val state = optStr(args, "state", "on")
                val toggleRes = WifiAndTileBackgroundToggler.toggleSystemSettingInBackground(
                    context = context,
                    phoneControlManager = app.phoneControlManager,
                    setting = setting,
                    state = state
                )
                onEmitEvent(toggleRes.message)
                ToolExecutionResponse(
                    success = toggleRes.success,
                    message = toggleRes.message,
                    payload = mapOf("setting" to toggleRes.settingName, "state" to toggleRes.targetState)
                )
            }

            "save_memory_rule" -> {
                val ruleType = optStr(args, "rule_type", "FACT")
                val key = optStr(args, "target_key").ifBlank { optStr(args, "rule_key") }
                val value = optStr(args, "preferred_value").ifBlank { optStr(args, "rule_value") }
                val desc = optStr(args, "raw_text").ifBlank { optStr(args, "description") }
                val followUpDelay = optInt(args, "follow_up_delay_minutes")?.takeIf { it > 0 }
                val rawText = desc.ifBlank { "Rule ($ruleType): $key -> $value" }
                val saved = app.memoryManager.saveOrUpdateRule(rawText, ruleType, key, value, followUpDelay)
                ToolExecutionResponse(
                    success = true,
                    message = "Saved active rule #${saved.id}: ${saved.rawText} (${saved.targetKey} -> ${saved.preferredValue}).",
                    payload = mapOf("memory_id" to saved.id)
                )
            }

            "edit_memory" -> {
                val target = optStr(args, "target_id_or_query").ifBlank { optStr(args, "target_keyword") }
                val updated = optStr(args, "new_text").ifBlank { optStr(args, "updated_fact_or_value") }
                val ruleVal = optStr(args, "new_preferred_value").ifBlank { optStr(args, "rule_value") }.takeIf { it.isNotBlank() }
                val (ok, msg) = app.memoryManager.editMemoryByVoice(target, updated, ruleVal)
                ToolExecutionResponse(success = ok, message = msg)
            }

            "search_memories" -> {
                val query = optStr(args, "query")
                val summary = app.memoryManager.searchMemoriesSummary(query)
                ToolExecutionResponse(
                    success = true,
                    message = summary,
                    payload = mapOf("memories" to summary)
                )
            }

            "set_assistant_voice_volume" -> {
                val pct = (optInt(args, "percentage") ?: 55).coerceIn(35, 75)
                val msg = app.voiceVolumeGuard.setPreferredAssistantVoiceVolume(pct)
                ToolExecutionResponse(
                    success = true,
                    message = msg,
                    payload = mapOf("applied_percent" to pct)
                )
            }

            "get_weather" -> {
                val city = optStr(args, "city")
                val report = WeatherEngine.fetchWeather(requestedCity = city, savedUserCity = preferences.userLocation)
                if (report != null) {
                    ToolExecutionResponse(
                        success = true,
                        message = report.toConciseSummary(),
                        payload = mapOf(
                            "city" to report.city,
                            "temperature_c" to report.tempC,
                            "condition" to report.condition
                        )
                    )
                } else {
                    ToolExecutionResponse(
                        success = false,
                        message = "Could not fetch live weather right now. Check internet or specify a city name."
                    )
                }
            }

            "get_daily_briefing" -> {
                val period = optStr(args, "period", "auto")
                val briefing = app.proactiveBriefingManager.buildDailyBriefing(period)
                ToolExecutionResponse(
                    success = true,
                    message = briefing,
                    payload = mapOf("briefing" to briefing)
                )
            }

            "get_device_status" -> {
                val statusText = app.phoneControlManager.getDeviceStatus()
                ToolExecutionResponse(
                    success = true,
                    message = statusText,
                    payload = mapOf("device_status" to statusText)
                )
            }

            "set_alarm_or_timer" -> {
                val mode = optStr(args, "mode", "alarm")
                val hour = optInt(args, "hour")
                val minute = optInt(args, "minute")
                val durationMinutes = optInt(args, "duration_minutes")
                val durationSeconds = optInt(args, "duration_seconds")
                val label = optStr(args, "label").takeIf { it.isNotBlank() }
                val (ok, msg) = app.phoneControlManager.setAlarmOrTimer(mode, hour, minute, durationMinutes, durationSeconds, label)
                ToolExecutionResponse(success = ok, message = msg)
            }

            "send_sms" -> {
                val rawRecipient = optStr(args, "recipient_name")
                val recipient = app.memoryManager.resolvePreferredContact(rawRecipient) ?: rawRecipient
                val rawMessage = optStr(args, "message")
                val formattedMsg = SmartReplyFormatter.formatSmartReply(rawMessage, recipient)
                val (ok, msg) = app.phoneControlManager.sendSms(recipient, formattedMsg)
                ToolExecutionResponse(success = ok, message = msg)
            }

            "resume_previous_task" -> {
                val resumed = app.taskContextStack.resumeLastPausedTask()
                    ?: app.taskContextStack.getActiveOrTopPausedTask()
                if (resumed != null) {
                    val screenSummary = VisualTaskOrchestrator.getInstance().inspectScreen(waitForContent = false)
                    ToolExecutionResponse(
                        success = true,
                        message = "Resuming previous task: '${resumed.goalDescription}' from step '${resumed.lastStepSummary}'.",
                        currentStateSummary = screenSummary,
                        payload = mapOf(
                            "resumed_goal" to resumed.goalDescription,
                            "last_step" to resumed.lastStepSummary,
                            "target_app" to resumed.targetAppOrContact
                        )
                    )
                } else {
                    ToolExecutionResponse(
                        success = false,
                        message = "No paused or active task found in the context stack."
                    )
                }
            }

            else -> {
                logW("Unknown tool requested in SystemToolExecutorAgent: $name")
                ToolExecutionResponse(success = false, message = "Unknown tool: $name")
            }
        }
    }
}
