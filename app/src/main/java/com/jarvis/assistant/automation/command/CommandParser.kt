package com.jarvis.assistant.automation.command

import com.jarvis.assistant.automation.phone.DomainNormalizer
import com.jarvis.assistant.util.SmartReplyFormatter
import java.util.Locale
import java.util.regex.Pattern

data class ParsedCommandResult(
    val command: JarvisCommand?,
    val confidence: Float,
    val matchedPattern: String = ""
)

object CommandParser {

    private const val CONFIDENCE_THRESHOLD = 0.90f

    // Words/queries that are too vague to safely act on without checking with the user first.
    // If speech recognition only picks up one of these (or something this short), it usually
    // means the mic missed the real title, not that the user actually wants to play "it".
    private val AMBIGUOUS_PLAY_WORDS = setOf(
        "something", "anything", "whatever", "that", "this", "it", "one",
        "song", "video", "music", "gana", "gane", "track",
        "kuch", "kuch bhi", "pata nahi", "i don't know", "idk", "um", "uh", "hmm", "huh"
    )

    /**
     * Returns true when a parsed YouTube play query is too vague/short to trust blindly
     * (likely a mis-heard or dropped title), meaning Jarvis should confirm with the user
     * before actually launching a video instead of guessing.
     */
    fun isAmbiguousPlayQuery(query: String): Boolean {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isBlank()) return true
        if (q.length < 3) return true
        if (AMBIGUOUS_PLAY_WORDS.contains(q)) return true
        val words = q.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return true
        if (words.size == 1 && words[0].length <= 3) return true
        if (words.all { AMBIGUOUS_PLAY_WORDS.contains(it) }) return true
        return false
    }

    /**
     * Detects when the user is speaking to another human in the room using first-person
     * declarative statements (e.g. "Mummy main Rahul ko call kar raha hoon", "Ruk bhai main YouTube kholta hoon")
     * rather than issuing an imperative command to the assistant.
     */
    private fun isThirdPartySideConversation(rawInput: String, cleanInput: String): Boolean {
        val rawLower = rawInput.trim().lowercase(Locale.ROOT)
        // If user explicitly addressed the assistant/persona, it's never side-talk
        if (Regex("\\b(jarvis|friday|sara|venom)\\b").containsMatchIn(rawLower)) {
            return false
        }
        // First-person continuous or future self-action descriptions ("main ... raha hoon", "main ... kholta hoon", "main ... karunga")
        if (Regex("\\b(?:main|mai|mein|hum)\\b.*\\b(?:kar\\s+raha|kar\\s+rahi|kar\\s+rahe|khol\\s+raha|khol\\s+rahi|laga\\s+raha|bhej\\s+raha|dekh\\s+raha|sun\\s+raha|kholta\\s+hoon|kholti\\s+hoon|karta\\s+hoon|karti\\s+hoon|karunga|karungi|bhejunga|lagata\\s+hoon)\\b").containsMatchIn(cleanInput)) {
            return true
        }
        // Direct address to family/friends at the start of a casual sentence without an imperative command to Jarvis
        if (Regex("^(?:mummy|papa|bhai|bhaiya|didi|beta|arey\\s+yaar|ruk\\s+ja|ek\\s+minute\\s+ruk)\\b").containsMatchIn(cleanInput) &&
            !Regex("\\b(?:ko\\s+call\\s+karo|ko\\s+message\\s+bhejo|open\\s+karo|play\\s+karo|chalu\\s+karo)\\b").containsMatchIn(cleanInput)
        ) {
            return true
        }
        return false
    }

    fun parse(
        input: String,
        isAwaitingConfirmation: Boolean = false,
        isAwaitingDisambiguation: Boolean = false,
        hasIncomingCall: Boolean = false,
        isAwaitingCallRejectChannel: Boolean = false
    ): ParsedCommandResult {
        val normalizedInput = HinglishNormalizer.normalizeForCommand(input)
        val rawOriginal = normalizedInput
            .replace(Regex("[.,!?:;\"'\\s]+$"), "")
            .trim()
        val rawNormalized = rawOriginal.lowercase(Locale.ROOT)
        val wakePrefixRegex = Regex(
            "^(?:(?:hey|hi|hello|ok|okay)\\s+)?(?:jarvis|friday|sara|sarah|venom|service)(?!\\s+(?:ko\\b|se\\b|mode\\b|persona\\b|switch\\b))[,\\s]*",
            RegexOption.IGNORE_CASE
        )
        val cleanOriginalCase = rawOriginal.replace(wakePrefixRegex, "").trim()
        val clean = rawNormalized.replace(wakePrefixRegex, "").trim()

        if (clean.isBlank()) {
            return ParsedCommandResult(null, 0.0f)
        }

        if (!hasIncomingCall && !isAwaitingConfirmation && !isAwaitingDisambiguation &&
            isThirdPartySideConversation(normalizedInput, clean)
        ) {
            return ParsedCommandResult(null, 0.0f)
        }

        // 0. Incoming Call Reject Message Channel Choice ("WhatsApp" vs "SMS")
        if (isAwaitingCallRejectChannel) {
            if (clean.contains("whatsapp") || clean.contains("whats app") || clean == "wa") {
                return ParsedCommandResult(JarvisCommand.ConfirmCallRejectChannel("whatsapp"), 1.0f, "CALL_REJECT_CHANNEL_WA")
            }
            if (clean.contains("sms") || clean.contains("normal") || clean.contains("text") || clean.contains("sim")) {
                return ParsedCommandResult(JarvisCommand.ConfirmCallRejectChannel("sms"), 1.0f, "CALL_REJECT_CHANNEL_SMS")
            }
        }

        // 0b. Incoming Call Voice Commands (Answer Normal, Answer Speaker, Reject, Reject with Message/Reply)
        val hasReplyIntentInCall = clean.contains("reply") ||
            clean.contains("message") ||
            clean.contains("msg") ||
            clean.contains("bhej") ||
            clean.contains("bol ") ||
            clean.contains("bolo") ||
            clean.contains("bata") ||
            clean.contains("keh") ||
            clean.contains("tell ") ||
            clean.contains("likh") ||
            (hasIncomingCall && (clean.contains("whatsapp") || clean.contains("sms")))

        val rejectVerb = "(?:reject|decline|cut|kaat|disconnect)"
        val connectorClause = "(?:karke|kar\\s+ke|krke|kr\\s+ke|(?:karo|kar\\s*do|kr\\s*do|kar\\s*de|kr\\s*de|do|de)?\\s*(?:and|aur))?"
        val channelClause = "(?:(?:whatsapp|sms)(?:\\s+app)?\\s*(?:pe|par|per|se|via|on)?\\s*)?"
        val recipientPronoun = "(?:usko\\s+|use\\s+|unhe\\s+|unko\\s+|him\\s+|her\\s+|them\\s+)?"
        val replyActionVerb = "(?:with\\s+(?:a\\s+)?(?:message|msg|reply)|(?:send\\s+(?:a\\s+)?)?(?:ek\\s+)?(?:message|msg|reply)\\s*(?:bhejo|bhej\\s*do|bhej\\s*de|karo|kar\\s*do|kr\\s*do|kar\\s*de|kr\\s*de|de\\s*do|dijiye|bhej\\s*ke|bhej\\s*kar|likh\\s*do|likh\\s*de)?|(?:bol|keh|bata|likh)\\s*(?:do|de|dena|dijiye|kar|ke)?|tell\\s+(?:him|her|them)|say)"

        val rejectWithMsgMatch = Regex(
            "(?:please\\s+)?\\b$rejectVerb\\s+(?:the\\s+|this\\s+)?(?:call\\s+|phone\\s+)?$connectorClause\\s*$channelClause$recipientPronoun$replyActionVerb\\s*(?:(?::|that|saying|ki|like)\\s*)+(.+)$",
            RegexOption.IGNORE_CASE
        ).find(clean) ?: Regex(
            "(?:please\\s+)?\\b(?:call|phone)\\s+$rejectVerb\\s*$connectorClause\\s*$channelClause$recipientPronoun$replyActionVerb\\s*(?:(?::|that|saying|ki|like)\\s*)*(.+)$",
            RegexOption.IGNORE_CASE
        ).find(clean) ?: Regex(
            "(?:please\\s+)?\\b(?:message|msg|reply)\\s+bhej\\s*(?:ke|kar)\\s+(?:call\\s+|phone\\s+)?$rejectVerb\\s*(?:karo|kar\\s*do|kr\\s*do|kar\\s*de|kr\\s*de)?\\s*(?:ki|that|saying|like|:)?\\s*(.*)$",
            RegexOption.IGNORE_CASE
        ).find(clean) ?: if (hasIncomingCall && hasReplyIntentInCall && Regex("\\b$rejectVerb\\b", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            Regex(
                "\\b(?:reply|message|msg|bhejo|bhej\\s*do|bhej\\s*de|bol\\s*do|bol\\s*de|keh\\s*do|keh\\s*de|bata\\s*do|bata\\s*de|tell\\s+(?:him|her|them)|karo|kar\\s*do|kr\\s*do|kar\\s*de|kr\\s*de)\\b\\s*(?:ki|that|saying|like|:)?\\s*(.*)$",
                RegexOption.IGNORE_CASE
            ).find(clean)
        } else null

        if (rejectWithMsgMatch != null) {
            val rawExtracted = rejectWithMsgMatch.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
            val formattedMsg = rawExtracted?.let { SmartReplyFormatter.formatSmartReply(it) }
            val explicitChannel = when {
                clean.contains("whatsapp") || clean.contains("whats app") -> "whatsapp"
                clean.contains("sms") || clean.contains("text message") -> "sms"
                else -> null
            }
            return ParsedCommandResult(
                JarvisCommand.RejectCallWithMessage(customMessage = formattedMsg, explicitChannel = explicitChannel),
                0.98f,
                "CALL_REJECT_WITH_MESSAGE"
            )
        }

        val isSpeakerPickup = clean.matches(Regex(".*\\b(pick\\s*up|pickup|pick|answer|receive|accept|uthao|utha\\s+lo|utha|pick\\s+karo|pick\\s+kar\\s+lo|receive\\s+karo)\\b.*\\b(speaker|speakerphone)\\b.*")) ||
            clean.matches(Regex(".*\\b(speaker|speakerphone)\\s*(pe|par|per|on|on\\s+karke|mein|me)?\\s*(call\\s+|phone\\s+)?(uthao|utha\\s+lo|utha|pick\\s*up|pickup|pick|answer|receive|pick\\s+karo|pick\\s+kar\\s+lo|receive\\s+karo)\\b.*")) ||
            (hasIncomingCall && clean.contains("speaker") && !clean.contains("off"))
        if (isSpeakerPickup) {
            return ParsedCommandResult(JarvisCommand.AnswerIncomingCall(onSpeaker = true), 0.98f, "CALL_ANSWER_SPEAKER")
        }

        val isNormalPickup = clean.matches(Regex("^(?:please\\s+)?(?:pick\\s*up|pickup|pick|answer|receive|accept)\\s+(?:the\\s+|this\\s+|incoming\\s+)?(?:call|phone)(?:\\s+(?:karo|kar\\s+lo|now))?$")) ||
            clean.matches(Regex("^(?:please\\s+)?(?:call|phone)\\s+(?:uthao|utha\\s+lo|utha|pick\\s*up|pickup|pick\\s+karo|pick\\s+kar\\s+lo|receive\\s+karo|receive\\s+kar\\s+lo|answer\\s+karo|उठाओ|उठा\\s+लो)$")) ||
            clean.matches(Regex("^(?:please\\s+)?(?:pick\\s*up|pickup|pick\\s+karo|pick\\s+kar\\s+lo|call\\s+uthao|call\\s+pick\\s+karo)$")) ||
            (hasIncomingCall && !clean.contains("speaker") && !clean.contains("reject") && !clean.contains("cut") && !clean.contains("decline") && !clean.contains("mat ") && !clean.contains("don't") && !clean.contains("nahi") && !hasReplyIntentInCall &&
                Regex("\\b(pick\\s*up|pickup|pick\\s+the\\s+call|pick\\s+call|pick\\s+karo|pick\\s+kar\\s+lo|answer|receive|accept|uthao|utha\\s+lo|call\\s+utha|phone\\s+utha|उठाओ|उठा\\s+लो)\\b", RegexOption.IGNORE_CASE).containsMatchIn(clean))
        if (isNormalPickup) {
            return ParsedCommandResult(JarvisCommand.AnswerIncomingCall(onSpeaker = false), 0.98f, "CALL_ANSWER_NORMAL")
        }

        val isRejectCall = !hasReplyIntentInCall && !clean.contains("karke") && !clean.contains("kar ke") && (
            clean.matches(Regex("^(?:please\\s+)?(?:reject|decline|cut|hang\\s*up|disconnect)\\s+(?:the\\s+|this\\s+|incoming\\s+)?(?:call|phone)(?:\\s+(?:karo|kar\\s+do|kardo))?$")) ||
            clean.matches(Regex("^(?:please\\s+)?(?:call|phone)\\s+(?:cut|reject|decline|kaat|band|disconnect)\\s*(?:karo|kar\\s+do|kardo|do)?$")) ||
            clean.matches(Regex("^(?:please\\s+)?(?:reject\\s+karo|reject\\s+kar\\s+do|call\\s+cut\\s+karo|call\\s+kaat\\s+do)$")) ||
            (hasIncomingCall && Regex("\\b(reject|decline|cut\\s+the\\s+call|cut\\s+call|call\\s+cut|cut\\s+karo|cut\\s+kar\\s+do|disconnect|hang\\s*up|kaat\\s+do|call\\s+kaat|mat\\s+uthao|nahi\\s+uthana)\\b", RegexOption.IGNORE_CASE).containsMatchIn(clean)) ||
            (hasIncomingCall && clean.matches(Regex("^(?:please\\s+)?(?:cut|kaat)$")))
        )
        if (isRejectCall) {
            return ParsedCommandResult(JarvisCommand.RejectIncomingCall, 0.98f, "CALL_REJECT")
        }

        // 1. Confirmations & Cancellations (Priority when awaiting confirmation)
        if (isAwaitingConfirmation) {
            if (clean.matches(Regex("^(yes|yeah|yup|send|send it|confirm|do it|sure|okay|go ahead|please send|haan|ha|han|bhej do|bhejo|send kar do|send kardo|kar do).*"))) {
                return ParsedCommandResult(JarvisCommand.ConfirmAction(true), 1.0f, "CONFIRM")
            }
            if (clean.matches(Regex("^(no|nope|cancel|don't|dont|never mind|stop|abort|nahi|na|mat bhejo|rehne do|cancel karo).*"))) {
                return ParsedCommandResult(JarvisCommand.ConfirmAction(false), 1.0f, "CANCEL")
            }
        }

        // 2. Disambiguation choice when multiple contacts match
        if (isAwaitingDisambiguation) {
            return ParsedCommandResult(JarvisCommand.DisambiguationChoice(clean), 0.95f, "DISAMBIGUATION")
        }

        val prefix = "^(?:please\\s+|can you\\s+|could you\\s+|just\\s+)?"

        // 2b. Live Persona Handoff / Switching ("Jarvis ko bulao", "Switch to Jarvis", "Sara ko bulao", "Switch to Friday", "Venom se baat karao")
        val personaSwitchMatch = Regex(
            "(?:switch\\s+to|change\\s+(?:persona\\s+)?to|hand\\s+over\\s+to|connect\\s+me\\s+to|talk\\s+to|bring\\s+in|call\\s+persona)\\s+(jarvis|j\\.a\\.r\\.v\\.i\\.s\\.?|sara|sarah|friday|f\\.r\\.i\\.d\\.a\\.y\\.?|venom)\\b",
            RegexOption.IGNORE_CASE
        ).find(rawNormalized) ?: Regex(
            "\\b(jarvis|j\\.a\\.r\\.v\\.i\\.s\\.?|sara|sarah|friday|f\\.r\\.i\\.d\\.a\\.y\\.?|venom)\\s+(?:ko\\s+bulao|ko\\s+bula\\s+do|ko\\s+bula\\s+lo|ko\\s+lao|ko\\s+la\\s+do|ko\\s+de\\s+do|ko\\s+line\\s+pe\\s+lo|ko\\s+phone\\s+do|se\\s+baat\\s+karao|se\\s+baat\\s+karwao|se\\s+baat\\s+karni\\s+hai|mode\\s+on\\s+karo|persona\\s+lagao|switch\\s+karo)\\b",
            RegexOption.IGNORE_CASE
        ).find(rawNormalized) ?: Regex(
            "^(?:(?:hey|hi|hello|ok|okay)\\s+(?:jarvis|friday|sara|venom)[,\\s]+)?(?:please\\s+)?(?:bulao|call)\\s+(jarvis|sara|sarah|friday|venom)$",
            RegexOption.IGNORE_CASE
        ).find(rawNormalized)

        if (personaSwitchMatch != null) {
            val rawTarget = personaSwitchMatch.groupValues[1].lowercase(Locale.ROOT)
            val normalizedTarget = when {
                rawTarget.contains("jarvis") || rawTarget.contains("j.a.r.v.i.s") -> "Jarvis"
                rawTarget.contains("sara") -> "Sara"
                rawTarget.contains("venom") -> "Venom"
                else -> "Friday"
            }
            return ParsedCommandResult(JarvisCommand.SwitchPersona(normalizedTarget), 0.99f, "SWITCH_PERSONA")
        }

        // 2b-ii. Daily Briefing ("morning briefing", "evening briefing", "give me my daily briefing", "aaj ka briefing do")
        val briefingMatch = Regex(
            "(?:\\b(morning|evening|daily|aaj\\s+ka|subah\\s+ka|shaam\\s+ka)\\s+briefing\\b|\\bbrief\\s+me\\s+(?:for\\s+)?(?:the\\s+)?(day|morning|evening)\\b)",
            RegexOption.IGNORE_CASE
        ).find(clean)
        if (briefingMatch != null) {
            val token = (briefingMatch.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
                ?: briefingMatch.groupValues.getOrNull(2).orEmpty()).lowercase(Locale.ROOT)
            val period = when {
                token.contains("morning") || token.contains("subah") -> "morning"
                token.contains("evening") || token.contains("shaam") -> "evening"
                else -> "auto"
            }
            return ParsedCommandResult(JarvisCommand.GetDailyBriefing(period), 0.97f, "DAILY_BRIEFING")
        }

        // 2b-iii. Live Weather ("what's the weather in Delhi", "aaj ka mausam kaisa hai", "Mumbai weather")
        val weatherCityMatch = Regex(
            "(?:weather|mausam|temperature)\\s+(?:in|at|for|of|ka)\\s+([a-zA-Z\\s]{2,32})$",
            RegexOption.IGNORE_CASE
        ).find(clean) ?: Regex(
            "^([a-zA-Z\\s]{2,28})\\s+(?:ka\\s+)?(?:weather|mausam|temperature)(?:\\s+(?:kaisa\\s+hai|batao|bata\\s+do|kya\\s+hai))?$",
            RegexOption.IGNORE_CASE
        ).find(clean)
        if (weatherCityMatch != null) {
            val candidateCity = weatherCityMatch.groupValues[1].trim()
                .replace(Regex("(?i)\\b(today|aaj|abhi|right now|kaisa hai|kya hai|batao|bata do|what is|whats|the|my|check|tell me)\\b"), "")
                .trim()
            return ParsedCommandResult(
                JarvisCommand.GetWeather(candidateCity.takeIf { it.length >= 2 }),
                0.96f,
                "GET_WEATHER"
            )
        }
        if (Regex("\\b(weather|mausam|temperature\\s+outside|bahar\\s+ka\\s+mausam)\\b", RegexOption.IGNORE_CASE).containsMatchIn(clean) &&
            !clean.contains("app")
        ) {
            return ParsedCommandResult(JarvisCommand.GetWeather(null), 0.94f, "GET_WEATHER")
        }

        // 2b-iv. Device Status ("check battery", "battery kitni hai", "device status", "phone status")
        if (Regex("\\b(battery\\s+(?:level|percentage|status|kitni|kitna)|check\\s+(?:my\\s+)?(?:battery|device\\s+status|phone\\s+status)|device\\s+status|phone\\s+status)\\b", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            return ParsedCommandResult(JarvisCommand.GetDeviceStatus, 0.96f, "DEVICE_STATUS")
        }

        // 2b-v. Countdown Timer & Alarm ("set a timer for 10 minutes", "set alarm for 6:30 am", "subah 7 baje ka alarm laga do")
        val timerMatch = Regex(
            "(?:set\\s+(?:a\\s+)?timer\\s+(?:for\\s+)?|start\\s+(?:a\\s+)?timer\\s+(?:for\\s+)?)(\\d{1,3})\\s*(minute|minutes|min|mins|second|seconds|sec|secs)(?:\\s+(?:for|called|named|label)\\s+(.+))?$",
            RegexOption.IGNORE_CASE
        ).find(clean) ?: Regex(
            "^(\\d{1,3})\\s*(minute|minutes|min|mins|second|seconds|sec|secs)\\s+ka\\s+timer\\s*(?:laga\\s*do|lagao|set\\s+karo|set\\s+kar\\s+do|chalu\\s+karo)$",
            RegexOption.IGNORE_CASE
        ).find(clean)
        if (timerMatch != null) {
            val amount = timerMatch.groupValues[1].toIntOrNull()
            val unit = timerMatch.groupValues[2].lowercase(Locale.ROOT)
            val label = timerMatch.groupValues.getOrNull(3)?.trim()?.takeIf { it.isNotBlank() }
            if (amount != null && amount > 0) {
                return ParsedCommandResult(
                    JarvisCommand.SetAlarmOrTimer(
                        mode = "timer",
                        durationMinutes = if (unit.startsWith("min")) amount else null,
                        durationSeconds = if (unit.startsWith("sec")) amount else null,
                        label = label
                    ),
                    0.97f,
                    "SET_TIMER"
                )
            }
        }

        val alarmMatch = Regex(
            "(?:set\\s+(?:an\\s+)?alarm\\s+(?:for\\s+|at\\s+)?|wake\\s+me\\s+up\\s+at\\s+)(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?(?:\\s+(?:for|called|named|label)\\s+(.+))?$",
            RegexOption.IGNORE_CASE
        ).find(clean) ?: Regex(
            "^(?:subah|shaam|raat\\s+)?(\\d{1,2})(?::(\\d{2}))?\\s*(?:am|pm)?\\s*baje\\s+ka\\s+alarm\\s*(?:laga\\s*do|lagao|set\\s+karo|set\\s+kar\\s+do)$",
            RegexOption.IGNORE_CASE
        ).find(clean)
        if (alarmMatch != null) {
            var hour = alarmMatch.groupValues[1].toIntOrNull()
            val minute = alarmMatch.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
            val ampm = alarmMatch.groupValues.getOrNull(3)?.lowercase(Locale.ROOT) ?: ""
            val label = alarmMatch.groupValues.getOrNull(4)?.trim()?.takeIf { it.isNotBlank() }
            if (hour != null && hour in 0..23) {
                if (ampm == "pm" && hour in 1..11) hour += 12
                if (ampm == "am" && hour == 12) hour = 0
                if (ampm.isBlank() && (clean.contains("shaam") || clean.contains("raat")) && hour in 1..11) hour += 12
                return ParsedCommandResult(
                    JarvisCommand.SetAlarmOrTimer(mode = "alarm", hour = hour, minute = minute, label = label),
                    0.97f,
                    "SET_ALARM"
                )
            }
        }

        // 2b-vi. Direct SMS ("send sms to Rahul saying I am on my way", "Rahul ko sms bhejo ki main aa raha hoon")
        val smsMatch = Regex(
            "$prefix(?:send\\s+(?:an?\\s+)?(?:sms|text\\s+message)\\s+to|sms\\s+to)\\s+([a-zA-Z0-9+\\s]+?)\\s+(?:saying|that|:)\\s*(.+)$",
            RegexOption.IGNORE_CASE
        ).find(clean) ?: Regex(
            "^([a-zA-Z0-9+\\s]+?)\\s+ko\\s+sms\\s*(?:bhejo|bhej\\s*do|karo|kar\\s*do)\\s*(?:ki|that|saying|:)?\\s*(.+)$",
            RegexOption.IGNORE_CASE
        ).find(clean)
        if (smsMatch != null) {
            val recipient = smsMatch.groupValues[1].trim()
            val smsBody = smsMatch.groupValues[2].trim()
            if (recipient.isNotBlank() && smsBody.isNotBlank()) {
                return ParsedCommandResult(JarvisCommand.SendSms(recipient, smsBody), 0.97f, "SEND_SMS")
            }
        }

        // 2c. Background System Setting Toggles (Bluetooth, Wi-Fi, Mobile Data, Hotspot, DND, Auto-Rotate, Location, Airplane Mode)
        val sysToggleOnMatch = Regex(
            "$prefix(?:turn\\s+on|enable|switch\\s+on|start|activate)\\s+(?:the\\s+|my\\s+)?(bluetooth|wi-?fi|wlan|mobile\\s+data|internet\\s+data|data|hotspot|do\\s+not\\s+disturb|dnd|auto\\s*rotate|screen\\s+rotation|location|gps|airplane\\s+mode|flight\\s+mode)$",
            RegexOption.IGNORE_CASE
        ).find(clean) ?: Regex(
            "$prefix(?:turn|switch)\\s+(?:the\\s+|my\\s+)?(bluetooth|wi-?fi|wlan|mobile\\s+data|internet\\s+data|data|hotspot|do\\s+not\\s+disturb|dnd|auto\\s*rotate|screen\\s+rotation|location|gps|airplane\\s+mode|flight\\s+mode)\\s+on$",
            RegexOption.IGNORE_CASE
        ).find(clean) ?: Regex(
            "^$prefix(?:mera\\s+|phone\\s+ka\\s+)?(bluetooth|wi-?fi|wlan|mobile\\s+data|internet\\s+data|data|hotspot|do\\s+not\\s+disturb|dnd|auto\\s*rotate|screen\\s+rotation|location|gps|airplane\\s+mode|flight\\s+mode)\\s+(?:ko\\s+)?(?:on|chalu|start|enable)\\s*(?:karo|kar\\s+do|kardo|kar\\s+dijiye)?$",
            RegexOption.IGNORE_CASE
        ).find(clean)

        if (sysToggleOnMatch != null) {
            val settingToken = normalizeSystemSetting(sysToggleOnMatch.groupValues[1])
            return ParsedCommandResult(JarvisCommand.ToggleSystemSetting(settingToken, "on"), 0.98f, "SYS_TOGGLE_ON")
        }

        val sysToggleOffMatch = Regex(
            "$prefix(?:turn\\s+off|disable|switch\\s+off|stop|deactivate)\\s+(?:the\\s+|my\\s+)?(bluetooth|wi-?fi|wlan|mobile\\s+data|internet\\s+data|data|hotspot|do\\s+not\\s+disturb|dnd|auto\\s*rotate|screen\\s+rotation|location|gps|airplane\\s+mode|flight\\s+mode)$",
            RegexOption.IGNORE_CASE
        ).find(clean) ?: Regex(
            "$prefix(?:turn|switch)\\s+(?:the\\s+|my\\s+)?(bluetooth|wi-?fi|wlan|mobile\\s+data|internet\\s+data|data|hotspot|do\\s+not\\s+disturb|dnd|auto\\s*rotate|screen\\s+rotation|location|gps|airplane\\s+mode|flight\\s+mode)\\s+off$",
            RegexOption.IGNORE_CASE
        ).find(clean) ?: Regex(
            "^$prefix(?:mera\\s+|phone\\s+ka\\s+)?(bluetooth|wi-?fi|wlan|mobile\\s+data|internet\\s+data|data|hotspot|do\\s+not\\s+disturb|dnd|auto\\s*rotate|screen\\s+rotation|location|gps|airplane\\s+mode|flight\\s+mode)\\s+(?:ko\\s+)?(?:off|band|stop|disable)\\s*(?:karo|kar\\s+do|kardo|kar\\s+dijiye)?$",
            RegexOption.IGNORE_CASE
        ).find(clean)

        if (sysToggleOffMatch != null) {
            val settingToken = normalizeSystemSetting(sysToggleOffMatch.groupValues[1])
            return ParsedCommandResult(JarvisCommand.ToggleSystemSetting(settingToken, "off"), 0.98f, "SYS_TOGGLE_OFF")
        }

        // 2c-ii. Screen Vision / Screen Sharing Voice Toggle (On / Off)
        val visionTarget = "(?:screen\\s+share|screen\\s+sharing|screen\\s+vision|live\\s+vision|vision\\s+mode|vision)"
        if (clean.matches(Regex("$prefix(?:turn\\s+on|start|enable|activate|open)\\s+(?:the\\s+|my\\s+)?$visionTarget$")) ||
            clean.matches(Regex("$prefix(?:turn|switch)\\s+(?:the\\s+|my\\s+)?$visionTarget\\s+on$")) ||
            clean.matches(Regex("^$prefix$visionTarget(?:\\s+ko)?\\s+(?:on|chalu|start|enable)\\s*(?:karo|kar\\s+do|kar\\s+de|kijiye)?$")) ||
            clean.matches(Regex("^$prefix(?:start|enable)\\s+sharing\\s+(?:my\\s+)?screen$"))
        ) {
            return ParsedCommandResult(JarvisCommand.SetScreenVision(true), 0.98f, "SCREEN_VISION_ON")
        }
        if (clean.matches(Regex("$prefix(?:turn\\s+off|stop|disable|deactivate|close)\\s+(?:the\\s+|my\\s+)?$visionTarget$")) ||
            clean.matches(Regex("$prefix(?:turn|switch)\\s+(?:the\\s+|my\\s+)?$visionTarget\\s+off$")) ||
            clean.matches(Regex("^$prefix$visionTarget(?:\\s+ko)?\\s+(?:off|band|stop|disable)\\s*(?:karo|kar\\s+do|kar\\s+de|kijiye)?$")) ||
            clean.matches(Regex("^${prefix}stop\\s+sharing\\s+(?:my\\s+)?screen$"))
        ) {
            return ParsedCommandResult(JarvisCommand.SetScreenVision(false), 0.98f, "SCREEN_VISION_OFF")
        }

        // 3. Flashlight / Torch Commands (Strict Anchoring & Natural Variations)
        if (clean.matches(Regex("$prefix(?:turn\\s+on|open|enable|switch\\s+on)\\s+(?:the\\s+)?(?:flash|flashlight|torch)$")) ||
            clean.matches(Regex("$prefix(?:turn|switch)\\s+(?:the\\s+)?(?:flash|flashlight|torch)\\s+on$")) ||
            clean.matches(Regex("$prefix(?:flash|flashlight|torch)\\s+(?:on|chalu|jalao|(?:on|chalu)\\s+(?:karo|kar\\s+do|kar\\s+de|kardo|karde|kijiye))$")) ||
            clean.matches(Regex("$prefix(?:turn\\s+torch\\s+on|turn\\s+flashlight\\s+on)$"))
        ) {
            return ParsedCommandResult(JarvisCommand.Flash(true), 0.98f, "FLASH_ON")
        }
        if (clean.matches(Regex("$prefix(?:turn\\s+off|close|disable|switch\\s+off)\\s+(?:the\\s+)?(?:flash|flashlight|torch)$")) ||
            clean.matches(Regex("$prefix(?:turn|switch)\\s+(?:the\\s+)?(?:flash|flashlight|torch)\\s+off$")) ||
            clean.matches(Regex("$prefix(?:flash|flashlight|torch)\\s+(?:off|band|bujhao|(?:off|band)\\s+(?:karo|kar\\s+do|kar\\s+de|kardo|karde|kijiye))$")) ||
            clean.matches(Regex("$prefix(?:turn\\s+torch\\s+off|turn\\s+flashlight\\s+off)$"))
        ) {
            return ParsedCommandResult(JarvisCommand.Flash(false), 0.98f, "FLASH_OFF")
        }

        // 3b. YouTube Subscribe (Strict Anchoring)
        if (clean.matches(Regex("$prefix(?:subscribe|hit\\s+subscribe|click\\s+subscribe|press\\s+subscribe|subscribe\\s+to\\s+(?:this|the)\\s+channel|subscribe\\s+(?:karo|kardo|kar\\s+do))$"))) {
            return ParsedCommandResult(JarvisCommand.SubscribeChannel, 0.97f, "YOUTUBE_SUBSCRIBE")
        }

        // 3c. YouTube Fullscreen Toggle (Strict Anchoring)
        if (clean.matches(Regex("$prefix(?:make\\s+it\\s+|go\\s+)?full\\s*screen(?:\\s+mode)?$")) ||
            clean.matches(Regex("$prefix(?:make|go)\\s+full\\s*screen$")) ||
            clean.matches(Regex("$prefix(?:expand|maximi[sz]e)\\s+(?:the\\s+)?(?:video|screen|player)$")) ||
            clean.matches(Regex("^full\\s*screen\\s+(?:karo|kardo|kar\\s+do)$"))
        ) {
            return ParsedCommandResult(JarvisCommand.ToggleFullscreen, 0.97f, "YOUTUBE_FULLSCREEN")
        }

        // 4. Brightness Controls (Strict Anchoring)
        val levelWords = "(\\d{1,3}|zero|mute|min|minimum|lowest|silence|nil|off|ten|twenty|twenty five|quarter|thirty|forty|fifty|half|sixty|seventy|seventy five|eighty|ninety|hundred|full|max|maximum|highest)"
        val brightnessPattern = Regex("$prefix(?:set|make|turn|put|bring)?\\s*(?:the\\s+)?(?:screen\\s+)?brightness\\s*(?:to|at|is|=)?\\s*$levelWords\\s*%?$")
            .find(clean)
            ?: Regex("^(?:screen\\s+)?brightness\\s+(?:ko\\s+)?$levelWords\\s*(?:percent|%|karo)?$").find(clean)
            ?: Regex("$prefix(?:make|set)\\s+(?:the\\s+)?(?:screen\\s+)?brightness\\s+$levelWords$").find(clean)

        if (brightnessPattern != null) {
            val token = brightnessPattern.groupValues[1]
            val level = parseNumericLevel(token)
            if (level != null) {
                return ParsedCommandResult(JarvisCommand.Brightness(level), 0.96f, "BRIGHTNESS_SET")
            }
        }

        val isBrightnessUp = clean.matches(Regex(".*\\b(brightness|light|screen\\s+light)\\s+(up|increase|badhao|badha\\s+do|bada\\s+do|badao|badhana|badhaiye|badha\\s+dijiye)\\b.*")) ||
            clean.matches(Regex(".*\\b(increase|up|raise|turn\\s+up)\\s+(the\\s+)?(screen\\s+)?brightness\\b.*")) ||
            clean.matches(Regex(".*\\b(thoda|thodi)?\\s*(brightness|light)\\s+(badhao|badha\\s+do|bada\\s+do|badao).*")) ||
            clean == "increase brightness" || clean == "brightness up" ||
            clean == "make it brighter" || clean == "make screen brighter" ||
            clean == "turn up brightness" || clean == "raise brightness" ||
            clean == "brighter" || clean == "more brightness" ||
            clean == "bright up" || clean == "screen brighter" ||
            clean == "brightness badhao" || clean == "light badhao" ||
            clean == "brightness badha do" || clean == "light badha do"

        if (isBrightnessUp) {
            return ParsedCommandResult(JarvisCommand.Brightness(0, isRelative = true, delta = 20), 0.95f, "BRIGHTNESS_UP")
        }

        val isBrightnessDown = clean.matches(Regex(".*\\b(brightness|light|screen\\s+light)\\s+(down|decrease|kam|kam\\s+karo|kam\\s+kar\\s+do|ghatao|ghata\\s+do|kam\\s+kijiye)\\b.*")) ||
            clean.matches(Regex(".*\\b(decrease|lower|turn\\s+down|reduce|dim)\\s+(the\\s+)?(screen\\s+)?brightness\\b.*")) ||
            clean.matches(Regex(".*\\b(thoda|thodi)?\\s*(brightness|light)\\s+(kam|kam\\s+karo|kam\\s+kar\\s+do).*")) ||
            clean == "decrease brightness" || clean == "brightness down" ||
            clean == "dim brightness" || clean == "lower brightness" ||
            clean == "make it dimmer" || clean == "make screen dimmer" ||
            clean == "turn down brightness" || clean == "reduce brightness" ||
            clean == "dim the screen" || clean == "dimmer" ||
            clean == "less brightness" || clean == "screen dimmer" ||
            clean == "brightness kam" || clean == "light kam" ||
            clean == "brightness kam karo" || clean == "light kam karo"

        if (isBrightnessDown) {
            return ParsedCommandResult(JarvisCommand.Brightness(0, isRelative = true, delta = -20), 0.95f, "BRIGHTNESS_DOWN")
        }

        if (clean == "maximum brightness" || clean == "full brightness" ||
            clean == "brightness maximum" || clean == "brightness full" ||
            clean == "max brightness" || clean == "brightness max" ||
            clean == "brightness full karo" || clean == "light full karo" ||
            clean == "brightest") {
            return ParsedCommandResult(JarvisCommand.Brightness(100), 0.95f, "BRIGHTNESS_MAX")
        }
        if (clean == "minimum brightness" || clean == "lowest brightness" ||
            clean == "brightness minimum" || clean == "brightness lowest" ||
            clean == "min brightness" || clean == "brightness min" ||
            clean == "brightness zero" || clean == "dimmest") {
            return ParsedCommandResult(JarvisCommand.Brightness(0), 0.95f, "BRIGHTNESS_MIN")
        }

        // 5. Volume Controls (Strict Anchoring)
        val volumePattern = Regex("$prefix(?:set|make|turn|put|bring)?\\s*(?:the\\s+)?(?:media\\s+|sound\\s+|audio\\s+)?(?:volume|sound|awaz|aawaz)\\s*(?:to|at|is|=|ko)?\\s*$levelWords\\s*(?:%|percent|pe|par)?(?:\\s+(?:karo|kar\\s+do|set\\s+karo|set\\s+kar\\s+do|rakh\\s+do|rakho))?$")
            .find(clean)
            ?: Regex("^(?:media\\s+|sound\\s+|audio\\s+)?(?:volume|sound|awaz|aawaz)\\s+(?:ko\\s+)?$levelWords\\s*(?:percent|%|pe|par|karo|kar\\s+do)?(?:\\s+(?:karo|kar\\s+do|set\\s+karo))?$").find(clean)
            ?: Regex("$prefix(?:make|set)\\s+(?:the\\s+)?(?:media\\s+|sound\\s+|audio\\s+)?(?:volume|sound|awaz|aawaz)\\s+$levelWords$").find(clean)

        if (volumePattern != null) {
            val token = volumePattern.groupValues[1]
            val level = parseNumericLevel(token)
            if (level != null) {
                return ParsedCommandResult(JarvisCommand.Volume(level), 0.96f, "VOLUME_SET")
            }
        }

        val isVolumeUp = clean.matches(Regex(".*\\b(volume|sound|awaz|aawaz|audio)\\s+(ko\\s+)?(thoda\\s+|thodi\\s+)?(up|increase|badhao|badha\\s+do|bada\\s+do|badao|badhana|badhaiye|badha\\s+dijiye|tej|tez|tej\\s+karo|tez\\s+karo|tej\\s+kar\\s+do|tez\\s+kar\\s+do|high|zyada|jyada)\\b.*")) ||
            clean.matches(Regex(".*\\b(increase|up|raise|turn\\s+up|boost)\\s+(the\\s+)?(media\\s+|sound\\s+|audio\\s+|phone\\s+|device\\s+)?(volume|sound|awaz|aawaz)\\b.*")) ||
            clean.matches(Regex(".*\\b(thoda|thodi)\\s+(volume|sound|awaz|aawaz)\\s+(badhao|badha\\s+do|bada\\s+do|badao|tej\\s+karo|tez\\s+karo).*")) ||
            clean == "volume up" || clean == "increase volume" ||
            clean == "louder" || clean == "turn up volume" ||
            clean == "turn up the volume" || clean == "raise volume" ||
            clean == "raise the volume" || clean == "more volume" ||
            clean == "volume increase" || clean == "increase the volume" ||
            clean == "make it louder" || clean == "up the volume" ||
            clean == "sound up" || clean == "audio up" ||
            clean == "volume badhao" || clean == "awaz badhao" ||
            clean == "volume badha do" || clean == "awaz badha do" ||
            clean == "awaz tej karo" || clean == "awaz tez karo" ||
            clean == "crank up" || clean == "pump up the volume"

        if (isVolumeUp) {
            return ParsedCommandResult(JarvisCommand.Volume(0, isRelative = true, delta = 1), 0.95f, "VOLUME_UP")
        }

        val isVolumeDown = clean.matches(Regex(".*\\b(volume|sound|awaz|aawaz|audio)\\s+(ko\\s+)?(thoda\\s+|thodi\\s+)?(down|decrease|kam|kam\\s+karo|kam\\s+kar\\s+do|ghatao|ghata\\s+do|kam\\s+kijiye|dheere|dheere\\s+karo|dheema|low|slow)\\b.*")) ||
            clean.matches(Regex(".*\\b(decrease|lower|turn\\s+down|reduce|softer|quieter)\\s+(the\\s+)?(media\\s+|sound\\s+|audio\\s+|phone\\s+|device\\s+)?(volume|sound|awaz|aawaz)\\b.*")) ||
            clean.matches(Regex(".*\\b(thoda|thodi)\\s+(volume|sound|awaz|aawaz)\\s+(kam|kam\\s+karo|kam\\s+kar\\s+do|dheere\\s+karo).*")) ||
            clean == "volume down" || clean == "decrease volume" ||
            clean == "lower volume" || clean == "softer" ||
            clean == "turn down volume" || clean == "turn down the volume" ||
            clean == "reduce volume" || clean == "reduce the volume" ||
            clean == "less volume" || clean == "volume decrease" ||
            clean == "decrease the volume" || clean == "lower the volume" ||
            clean == "make it softer" || clean == "quieter" ||
            clean == "sound down" || clean == "audio down" ||
            clean == "volume kam" || clean == "awaz kam" ||
            clean == "volume kam karo" || clean == "awaz kam karo" ||
            clean == "awaz dheere karo" || clean == "make it quieter" || clean == "down the volume"

        if (isVolumeDown) {
            return ParsedCommandResult(JarvisCommand.Volume(0, isRelative = true, delta = -1), 0.95f, "VOLUME_DOWN")
        }

        if (clean == "go silent" || clean == "silent mode" || clean == "phone silent" ||
            clean == "silent phone" || clean == "phone ko silent karo" ||
            clean == "phone silent karo" || clean == "put phone on silent"
        ) {
            return ParsedCommandResult(JarvisCommand.ToggleSystemSetting("ringer_mode", "silent"), 0.96f, "RINGER_SILENT")
        }
        if (clean == "vibrate mode" || clean == "vibration mode" || clean == "put phone on vibrate" ||
            clean == "phone vibrate karo" || clean == "phone ko vibrate karo"
        ) {
            return ParsedCommandResult(JarvisCommand.ToggleSystemSetting("ringer_mode", "vibrate"), 0.96f, "RINGER_VIBRATE")
        }
        if (clean == "ring mode" || clean == "normal sound mode" || clean == "unmute ringer" ||
            clean == "sound mode normal" || clean == "phone ring mode"
        ) {
            return ParsedCommandResult(JarvisCommand.ToggleSystemSetting("ringer_mode", "normal"), 0.96f, "RINGER_NORMAL")
        }

        if (clean == "mute" || clean == "mute volume" || clean == "silence media" ||
            clean == "mute the volume" || clean == "mute it" ||
            clean == "sound band" || clean == "volume band" ||
            clean == "volume band karo" || clean == "awaz band karo" ||
            clean == "volume zero" || clean == "awaz band" || clean == "volume mute" || clean == "volume mute karo") {
            return ParsedCommandResult(JarvisCommand.Volume(0), 0.95f, "VOLUME_MUTE")
        }
        if (clean == "full volume" || clean == "max volume" ||
            clean == "maximum volume" || clean == "volume max" ||
            clean == "volume full" || clean == "awaz full" ||
            clean == "volume full karo" || clean == "awaz full karo" ||
            clean == "volume full kar do" || clean == "awaz full kar do" ||
            clean == "loudest") {
            return ParsedCommandResult(JarvisCommand.Volume(100), 0.95f, "VOLUME_MAX")
        }

        // 6. Media Playback Controls (Strict Anchoring)
        if (clean == "pause" || clean == "pause music" || clean == "pause video" || clean == "pause playback" ||
            clean == "pause the music" || clean == "pause the video" || clean == "stop playing") {
            return ParsedCommandResult(JarvisCommand.PauseMedia, 0.98f, "MEDIA_PAUSE")
        }
        if (clean == "resume" || clean == "resume music" || clean == "resume playback" || clean == "continue playback" ||
            clean == "resume the music" || clean == "continue playing" || clean == "resume playing") {
            return ParsedCommandResult(JarvisCommand.ResumeMedia, 0.98f, "MEDIA_RESUME")
        }
        if (clean == "next" || clean == "next video" || clean == "next song" || clean == "skip" ||
            clean == "skip this" || clean == "next track" || clean == "play next") {
            return ParsedCommandResult(JarvisCommand.NextMedia, 0.98f, "MEDIA_NEXT")
        }
        if (clean == "previous" || clean == "previous video" || clean == "previous song" ||
            clean == "previous track" || clean == "play previous") {
            return ParsedCommandResult(JarvisCommand.PreviousMedia, 0.98f, "MEDIA_PREVIOUS")
        }

        // 7. Memory Commands
        if (clean.startsWith("remember ") || clean.startsWith("remember that ")) {
            val fact = input.replace(Regex("(?i)^(?:(?:hey|hi|hello|ok|okay)\\s+)?(?:jarvis|friday|sara|venom|please)?\\s*(?:remember that|remember)\\s*"), "").trim()
            return ParsedCommandResult(JarvisCommand.Remember(fact), 0.95f, "MEMORY_REMEMBER")
        }
        if (clean.startsWith("forget ") || clean.startsWith("forget that ") || clean.startsWith("forget my ")) {
            val target = input.replace(Regex("(?i)^(?:(?:hey|hi|hello|ok|okay)\\s+)?(?:jarvis|friday|sara|venom|please)?\\s*(?:forget that|forget my|forget about|forget)\\s*"), "").trim()
            return ParsedCommandResult(JarvisCommand.Forget(target), 0.95f, "MEMORY_FORGET")
        }
        if (clean == "what do you remember about me" || clean == "what do you remember" || clean == "tell me what you remember") {
            return ParsedCommandResult(JarvisCommand.WhatDoYouRemember, 0.98f, "MEMORY_WHAT")
        }

        // Memory Recall: Birthday
        if (clean.matches(Regex("$prefix(?:when\\s+is|what\\s+is|when's|what's|tell\\s+me|do\\s+you\\s+know)\\s+(?:my\\s+)?birthday$")) ||
            clean.matches(Regex("$prefix(?:mera\\s+)?(?:birthday|janamdin)\\s+(?:kab\\s+hai|kab\\s+aata\\s+hai|kab\\s+h)$")) ||
            clean == "when is my birthday" || clean == "what is my birthday" || clean == "mera birthday kab hai") {
            return ParsedCommandResult(JarvisCommand.RecallBirthday, 0.98f, "MEMORY_RECALL_BIRTHDAY")
        }

        // Memory Recall: Favorite Song
        if (clean.matches(Regex("$prefix(?:what\\s+is|what's|tell\\s+me|do\\s+you\\s+know)\\s+(?:my\\s+)?favou?rite\\s+(?:song|music|gana|track)$")) ||
            clean.matches(Regex("$prefix(?:mera\\s+)?favou?rite\\s+(?:gana|song)\\s+(?:kaun\\s+sa\\s+hai|kya\\s+hai)$")) ||
            clean == "what is my favorite song" || clean == "what is my favourite song" || clean == "mera favorite gana kaun sa hai") {
            return ParsedCommandResult(JarvisCommand.RecallFavoriteSong, 0.98f, "MEMORY_RECALL_FAVORITE_SONG")
        }

        // Memory Recall: Routine
        if (clean.matches(Regex("$prefix(?:what\\s+is|what's|tell\\s+me|do\\s+you\\s+know)\\s+(?:my\\s+)?(?:daily\\s+)?routine$")) ||
            clean.matches(Regex("$prefix(?:mera\\s+)?(?:daily\\s+)?routine\\s+(?:kya\\s+hai|batao)$")) ||
            clean == "what is my routine" || clean == "what is my daily routine" || clean == "mera routine kya hai") {
            return ParsedCommandResult(JarvisCommand.RecallRoutine, 0.98f, "MEMORY_RECALL_ROUTINE")
        }

        // 7b. Notification & Schedule Commands
        if (clean.matches(Regex("$prefix(?:read|check|show|tell\\s+me)\\s+(?:my\\s+|the\\s+|all\\s+)?notifications?$")) ||
            clean.matches(Regex("$prefix(?:what\\s+are\\s+my|do\\s+i\\s+have\\s+any|any\\s+new)\\s+(?:notifications?|messages?)$")) ||
            clean.matches(Regex("$prefix(?:mere|meri)\\s+notifications?\\s+(?:padho|batao|check\\s+karo|kya\\s+hai|sunao)$")) ||
            clean.matches(Regex("$prefix(?:koi\\s+naya\\s+notification\\s+hai\\s+kya|notifications?\\s+batao|notifications?\\s+padho)$"))) {
            return ParsedCommandResult(JarvisCommand.ReadNotifications(), 0.97f, "NOTIFICATION_READ")
        }

        val notifFromAppMatch = Regex("$prefix(?:read|check)\\s+(?:my\\s+)?(whatsapp|telegram|instagram|messages?|sms|gmail)\\s+notifications?$").find(clean)
        if (notifFromAppMatch != null) {
            val appFilter = notifFromAppMatch.groupValues[1].trim()
            return ParsedCommandResult(JarvisCommand.ReadNotifications(appFilter), 0.97f, "NOTIFICATION_READ_APP")
        }

        val replyNotifEng = Regex("$prefix(?:reply\\s+to\\s+)(.+?)\\s+(?:saying|that|with|:)\\s+(.+)$", RegexOption.IGNORE_CASE).find(cleanOriginalCase)
        val replyNotifHinglish = Regex("^(?:please\\s+)?(.+?)\\s+ko\\s+(?:reply|message|bol)\\s+(?:karo|bhejo|kar\\s*do|kr\\s*do|kar\\s*de|kr\\s*de|bhej\\s*do|bhej\\s*de|do|de)\\s+(?:ki|saying|that|like|:)?\\s*(.+)$", RegexOption.IGNORE_CASE).find(cleanOriginalCase)
        val replyMatch = replyNotifEng ?: replyNotifHinglish
        if (replyMatch != null) {
            val rawSender = replyMatch.groupValues[1]
                .replace(Regex("(?i)^(?:(?:hey|hi|hello|ok|okay)\\s+)?(?:jarvis|friday|sara|venom|please)\\s+"), "")
                .replace(Regex("(?i)\\s+(notification|message|on whatsapp|on telegram)$"), "")
                .trim()
            val sender = if (rawSender.lowercase(Locale.ROOT) in listOf("him", "her", "them", "usko", "use", "unhe", "unko", "last", "notification", "message")) {
                "last"
            } else {
                rawSender
            }
            val rawMsg = replyMatch.groupValues[2].trim()
            if (sender.isNotBlank() && rawMsg.isNotBlank()) {
                val formattedMsg = SmartReplyFormatter.formatSmartReply(rawMsg, sender.takeUnless { it == "last" })
                return ParsedCommandResult(JarvisCommand.ReplyNotification(sender, formattedMsg), 0.97f, "NOTIFICATION_REPLY")
            }
        }

        // Direct reply to the latest notification without repeating sender's name (e.g. "reply kar do ki main busy hoon", "bol de ki like I will talk to him later")
        val replyLastNotifMatch = Regex(
            "$prefix(?:(?:usko|use|unhe|unko)\\s+)?(?:reply\\s+(?:karo|kar\\s*do|kr\\s*do|kar\\s*de|kr\\s*de|bhejo|bhej\\s*do|bhej\\s*de|de\\s*do|saying|that|with)|(?:bol|keh|bata)\\s*(?:do|de)\\s+ki)\\s*(?:ki|saying|that|like|:)?\\s*(.+)$",
            RegexOption.IGNORE_CASE
        ).find(clean)
        if (replyLastNotifMatch != null && !hasIncomingCall) {
            val rawMsg = replyLastNotifMatch.groupValues[1].trim()
            if (rawMsg.isNotBlank() && rawMsg.length >= 2) {
                val formattedMsg = SmartReplyFormatter.formatSmartReply(rawMsg)
                return ParsedCommandResult(JarvisCommand.ReplyNotification("last", formattedMsg), 0.96f, "NOTIFICATION_REPLY_LAST")
            }
        }

        if (clean.matches(Regex("$prefix(?:what\\s+is|what's|read|check|tell\\s+me|show)\\s+(?:my\\s+)?(?:today's\\s+|todays\\s+)?(?:schedule|calendar|tasks?|agenda|reminders?)(?:\\s+for\\s+today)?$")) ||
            clean.matches(Regex("$prefix(?:mera\\s+)?(?:aaj\\s+ka\\s+)?(?:schedule|calendar|tasks?|plan)\\s+(?:kya\\s+hai|batao|sunao|check\\s+karo)$"))) {
            return ParsedCommandResult(JarvisCommand.ReadSchedule("today"), 0.97f, "SCHEDULE_READ_TODAY")
        }

        if (clean.matches(Regex("$prefix(?:what\\s+is|what's|read|tell\\s+me)\\s+(?:my\\s+)?(?:tomorrow's\\s+|tomorrows\\s+)(?:schedule|calendar|tasks?|plan)$")) ||
            clean.matches(Regex("$prefix(?:what\\s+is|what's|read|tell\\s+me)\\s+(?:my\\s+)?(?:schedule|calendar|tasks?)\\s+for\\s+tomorrow$")) ||
            clean.matches(Regex("$prefix(?:mera\\s+)?kal\\s+ka\\s+(?:schedule|calendar|tasks?|plan)\\s+(?:kya\\s+hai|batao|sunao)$"))) {
            return ParsedCommandResult(JarvisCommand.ReadSchedule("tomorrow"), 0.97f, "SCHEDULE_READ_TOMORROW")
        }

        if (clean.matches(Regex("$prefix(?:upcoming\\s+festivals?|indian\\s+calendar|agla\\s+festival\\s+kab\\s+hai|agle\\s+tyohar\\s+batao|indian\\s+festivals?\\s+batao)$"))) {
            return ParsedCommandResult(JarvisCommand.ReadSchedule("festivals"), 0.97f, "SCHEDULE_READ_FESTIVALS")
        }

        val remindMeRegex = Regex(
            "$prefix(?:remind\\s+me\\s+to|set\\s+a\\s+reminder\\s+to|add\\s+to\\s+(?:my\\s+)?schedule\\s+to|schedule)\\s+(.+?)\\s+((?:at|in|on|tomorrow|kal|aaj)\\s+.+)$",
            RegexOption.IGNORE_CASE
        )
        val remindMatch = remindMeRegex.find(clean)
        if (remindMatch != null) {
            val title = remindMatch.groupValues[1].trim()
            val fullTimeExpr = remindMatch.groupValues[2].trim()
            if (title.isNotBlank() && fullTimeExpr.isNotBlank()) {
                return ParsedCommandResult(
                    JarvisCommand.AddScheduleItem(title = title, category = "Reminder", timeExpression = fullTimeExpr),
                    0.96f,
                    "SCHEDULE_ADD"
                )
            }
        }

        // 8. Calling & Messaging (Strict Intent Filtering)

        // 0. WhatsApp Delete Message ("delete for everyone" must be checked before the
        //    generic "delete message" pattern so intent isn't lost)
        val deleteEveryoneRegex = Regex(
            "${prefix}delete\\s+(?:the\\s+)?(?:last\\s+|my\\s+|that\\s+)?(?:whatsapp\\s+)?message" +
                "(?:\\s+(?:on|from|in)\\s+whatsapp)?\\s*(?:from|for)\\s+everyone" +
                "(?:\\s+(?:to|for|from)\\s+([a-zA-Z0-9\\s]+))?$",
            RegexOption.IGNORE_CASE
        )
        val deleteEveryoneMatch = deleteEveryoneRegex.find(clean)
        if (deleteEveryoneMatch != null) {
            val contact = deleteEveryoneMatch.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
            return ParsedCommandResult(JarvisCommand.WhatsAppDeleteMessage(contact, forEveryone = true), 0.96f, "WHATSAPP_DELETE_EVERYONE")
        }

        val deleteForMeRegex = Regex(
            "${prefix}delete\\s+(?:the\\s+)?(?:last\\s+|my\\s+|that\\s+)?(?:whatsapp\\s+)?message" +
                "(?:\\s+(?:on|from|in)\\s+whatsapp)?" +
                "(?:\\s+(?:to|for)\\s+([a-zA-Z0-9\\s]+))?$",
            RegexOption.IGNORE_CASE
        )
        val deleteForMeMatch = deleteForMeRegex.find(clean)
        if (deleteForMeMatch != null) {
            val contact = deleteForMeMatch.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
            return ParsedCommandResult(JarvisCommand.WhatsAppDeleteMessage(contact, forEveryone = false), 0.94f, "WHATSAPP_DELETE_FOR_ME")
        }

        // A. WhatsApp Video Call
        val waVideoRegex = Regex("$prefix(?:whatsapp\\s+(?:pe\\s+)?video\\s+call(?:\\s+to|\\s+lagao|\\s+karo)?|video\\s+call(?:\\s+to)?)\\s*([a-zA-Z0-9\\s]+?)(?:\\s+(?:on|pe|via)\\s+whatsapp|\\s+ko)?$", RegexOption.IGNORE_CASE)
        val waVideoHinglish = Regex("^([a-zA-Z0-9\\s]+?)\\s+ko\\s+(?:whatsapp\\s+pe\\s+|whatsapp\\s+)?video\\s+call\\s*(?:karo|lagao|kardo|laga\\s+do)$", RegexOption.IGNORE_CASE)
        val waVideoMatch = waVideoRegex.find(clean) ?: waVideoHinglish.find(clean)
        if (waVideoMatch != null && (clean.contains("video") || clean.contains("whatsapp"))) {
            val raw = (waVideoMatch.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() } ?: waVideoMatch.groupValues[1])
            val contact = raw
                .replace(Regex("(?i)\\s+(on\\s+whatsapp|using\\s+whatsapp|pe\\s+whatsapp|karo|lagao|kardo|ko)$"), "")
                .trim()
            if (contact.isNotBlank() && !listOf("me", "him", "her", "them", "someone", "anyone").contains(contact)) {
                return ParsedCommandResult(JarvisCommand.WhatsAppCall(contact, video = true), 0.96f, "WHATSAPP_VIDEO_CALL")
            }
        }

        // B. WhatsApp Voice Call
        val waVoiceRegex = Regex("$prefix(?:whatsapp\\s+(?:pe\\s+)?call(?:\\s+to|\\s+lagao|\\s+karo)?|make\\s+a\\s+whatsapp\\s+call\\s+to|call\\s+([a-zA-Z0-9\\s]+?)\\s+(?:on|pe|via)\\s+whatsapp)\\s*([a-zA-Z0-9\\s]*)$", RegexOption.IGNORE_CASE)
        val waVoiceHinglish = Regex("^([a-zA-Z0-9\\s]+?)\\s+ko\\s+(?:whatsapp\\s+pe\\s+|whatsapp\\s+)?call\\s*(?:karo|lagao|kardo|laga\\s+do)$", RegexOption.IGNORE_CASE)
        val waVoiceMatch = waVoiceRegex.find(clean) ?: waVoiceHinglish.find(clean)
        if (waVoiceMatch != null && clean.contains("whatsapp") && !clean.contains("message") && !clean.contains("msg")) {
            val c1 = waVoiceMatch.groupValues.getOrNull(2)?.trim() ?: ""
            val c2 = waVoiceMatch.groupValues.getOrNull(1)?.trim() ?: ""
            val rawContact = if (c1.isNotBlank()) c1 else c2
            val contact = rawContact.replace(Regex("(?i)\\s+(on\\s+whatsapp|using\\s+whatsapp|pe\\s+whatsapp|karo|lagao|kardo|ko)$"), "").trim()
            if (contact.isNotBlank() && !listOf("me", "him", "her", "them", "someone").contains(contact)) {
                return ParsedCommandResult(JarvisCommand.WhatsAppCall(contact, video = false), 0.96f, "WHATSAPP_VOICE_CALL")
            }
        }

        // C. WhatsApp Messages (Anchored with clear recipient and message; never match on-screen typing commands)
        val isTypingInFieldCommand = Regex("\\b(likho|likh\\s+do|type\\s+karo|type\\s+kar\\s+do|type\\s+in|write\\s+in|chat\\s+area|chat\\s+box|message\\s+box|text\\s+box|input\\s+box)\\b", RegexOption.IGNORE_CASE).containsMatchIn(clean)
        val waComprehensiveRegex = Regex("$prefix(?:send\\s+(?:a\\s+)?(?:whatsapp\\s+)?message\\s+to|send\\s+(?:a\\s+)?whatsapp\\s+to|whatsapp\\s+message\\s+to|message\\s+to|whatsapp\\s+to)\\s+([a-zA-Z0-9+\\s]+?)\\s+(?:that|saying|:)\\s*(.+)$", RegexOption.IGNORE_CASE)
        val waComprehensiveSingleWordFallback = Regex("$prefix(?:send\\s+(?:a\\s+)?(?:whatsapp\\s+)?message\\s+to|send\\s+(?:a\\s+)?whatsapp\\s+to|whatsapp\\s+message\\s+to|message\\s+to|whatsapp\\s+to)\\s+([a-zA-Z0-9]+)\\s+(.+)$", RegexOption.IGNORE_CASE)
        val waComprehensiveHinglish = Regex("^([a-zA-Z0-9+\\s]+?)\\s+ko\\s+(?:whatsapp\\s+)?(?:message|msg)\\s*(?:bhejo|karo|bhej\\s*do|bhej\\s*de|kar\\s*do|kar\\s*de)\\s*(?:saying|that|ki|:)?\\s*(.+)$", RegexOption.IGNORE_CASE)
        val waSendMatch = if (!isTypingInFieldCommand) (waComprehensiveRegex.find(clean) ?: waComprehensiveSingleWordFallback.find(clean) ?: waComprehensiveHinglish.find(clean)) else null
        if (waSendMatch != null) {
            val contact = waSendMatch.groupValues[1]
                .replace(Regex("(?i)\\s+(on\\s+whatsapp|via\\s+whatsapp|using\\s+whatsapp)$"), "")
                .trim()
            val rawMessage = waSendMatch.groupValues[2].trim()
            val nonContacts = listOf(
                "me", "someone", "anyone", "him", "her", "that", "to", "the", "for",
                "box", "area", "field", "input", "bar", "chat", "here", "there", "yahan", "isme", "usme"
            )
            if (contact.isNotBlank() && rawMessage.isNotBlank() && !nonContacts.contains(contact.lowercase(Locale.ROOT))) {
                val formattedMsg = SmartReplyFormatter.formatSmartReply(rawMessage, contact)
                return ParsedCommandResult(JarvisCommand.WhatsAppMessage(contact, formattedMsg), 0.96f, "WHATSAPP_MESSAGE")
            }
        }

        // D. Cellular Phone Call (SIM / Dialer)
        // Must start with call verb (e.g. "call mom", "dial 9876543210", "make a phone call to dad")
        val phoneCallRegex = Regex("$prefix(?:make\\s+(?:a\\s+)?(?:phone\\s+)?call\\s+to|phone\\s+call\\s+to|dial|call(?:\\s+to)?)\\s+([a-zA-Z0-9+\\s]+)$", RegexOption.IGNORE_CASE)
        val phoneCallHinglish = Regex("^([a-zA-Z0-9+\\s]+?)\\s+ko\\s+(?:phone\\s+|call\\s+)?(?:call\\s+karo|call\\s+lagao|phone\\s+karo|phone\\s+lagao)$", RegexOption.IGNORE_CASE)
        val phoneCallMatch = phoneCallRegex.find(clean) ?: phoneCallHinglish.find(clean)
        if (phoneCallMatch != null && !clean.contains("whatsapp") && !clean.contains("video")) {
            val target = phoneCallMatch.groupValues[1].trim()
                .replace(Regex("(?i)^(him|her|them|someone|anyone|later|back)$"), "")
                .trim()
            val nonTargetWords = listOf("it", "that", "this", "day", "off", "back", "later", "yesterday", "tomorrow", "jarvis", "friday", "sara", "venom")
            if (target.isNotBlank() && target.length >= 2 && !nonTargetWords.contains(target.lowercase(Locale.ROOT))) {
                return ParsedCommandResult(JarvisCommand.PhoneCall(target), 0.96f, "PHONE_CALL")
            }
        }

        // 9. YouTube Video Play & Search (Strict Intent Anchoring)
        // Compound command: "open youtube and play [song]" / "open youtube and search [query]"
        val openAndPlayMatch = Regex("$prefix(?:open\\s+youtube\\s+(?:and|&)?\\s*(play|search(?:\\s+for)?)\\s+)(.+)$", RegexOption.IGNORE_CASE).find(clean)
        if (openAndPlayMatch != null) {
            val verb = openAndPlayMatch.groupValues[1].lowercase(Locale.ROOT)
            val query = openAndPlayMatch.groupValues[2].trim()
            if (query.isNotBlank()) {
                return if (verb.startsWith("search")) {
                    ParsedCommandResult(JarvisCommand.SearchYouTube(query), 0.96f, "YOUTUBE_OPEN_AND_SEARCH")
                } else {
                    ParsedCommandResult(JarvisCommand.PlayYouTube(query), 0.96f, "YOUTUBE_OPEN_AND_PLAY")
                }
            }
        }

        // Explicit "play on youtube [query]" or "play in youtube [query]"
        val playOnYtMatch = Regex("$prefix(?:play\\s+(?:on|in|from)\\s+youtube\\s+)(.+)$", RegexOption.IGNORE_CASE).find(clean)
        if (playOnYtMatch != null) {
            val q = playOnYtMatch.groupValues[1]
                .replace(Regex("(?i)\\s+(song|video|gana)$"), "")
                .trim()
            if (q.isNotBlank()) {
                return ParsedCommandResult(JarvisCommand.PlayYouTube(q), 0.97f, "YOUTUBE_PLAY_ON")
            }
        }

        // Hinglish Suffix Play: "<query> (song|gana|video)? (play karo|chalao|laga do|chala do|play kardo|bajao)"
        val ytSuffixRegex = Regex("^(.+?)\\s+(?:song|gana|video|track)?\\s*(?:play\\s+karo|play\\s+kardo|chalao|laga\\s+do|chala\\s+do|bajao|baja\\s+do)$", RegexOption.IGNORE_CASE)
        val ytSuffixMatch = ytSuffixRegex.find(clean)
        if (ytSuffixMatch != null && !clean.startsWith("open ") && !clean.startsWith("launch ")) {
            var raw = ytSuffixMatch.groupValues[1].trim()
            raw = raw.replace(Regex("(?i)^(?:(?:hey|hi|hello|ok|okay)\\s+)?(?:jarvis|friday|sara|venom|please|in|on|at|pe|par)\\s+"), "")
                .replace(Regex("(?i)^(youtube\\s+(?:pe|par|in|on)?)\\s*"), "")
                .replace(Regex("(?i)\\s+(ke\\s+gane|ka\\s+gana|song|video|gana)$"), "")
                .trim()
            if (raw.isNotBlank() && raw.length > 1 && !listOf("cricket", "match", "game", "football").contains(raw.lowercase(Locale.ROOT))) {
                return ParsedCommandResult(JarvisCommand.PlayYouTube(raw), 0.96f, "YOUTUBE_PLAY_HINGLISH_SUFFIX")
            }
        }

        // Favorite Song Shortcut ("play my favorite song", "mera favorite gana chalao")
        if (clean.matches(Regex("$prefix(?:play\\s+(?:my\\s+)?(?:favou?rite\\s+song|favou?rite|song)|(?:mera\\s+)?favou?rite\\s+(?:gana|song)\\s+(?:play\\s+karo|chalao|bajao|laga\\s+do))$")) ||
            clean == "play something i like" || clean == "play my song") {
            return ParsedCommandResult(JarvisCommand.PlayYouTube("my favorite song"), 0.98f, "YOUTUBE_PLAY_FAVORITE")
        }

        // Standard Play: "Play Believer", "Play Shape of You on YouTube", "youtube pe Believer chalao"
        val ytPlayRegex = Regex("$prefix(?:play|chalao|laga\\s+do|bajao)\\s+(?:a\\s+|the\\s+)?(?:song\\s+|video\\s+)?(.+)$", RegexOption.IGNORE_CASE)
        val ytPlayMatch = ytPlayRegex.find(clean)
        val isCasualSpeech = clean.contains("game") || clean.contains("match") || clean.contains("store") ||
                clean.contains("cricket") || clean.contains("football") || clean.contains("with") ||
                clean.contains("talking") || clean.contains("friend") || clean.contains("cousin") ||
                clean.startsWith("open ") || clean.startsWith("launch ")

        if (ytPlayMatch != null && !isCasualSpeech) {
            var rawQuery = ytPlayMatch.groupValues[1].trim()
                .replace(Regex("[.,!?:;\"'\\s]+$"), "")
            rawQuery = rawQuery
                .replace(Regex("(?i)^(in|on|at)\\s+youtube\\s+"), "")
                .replace(Regex("(?i)\\s+(on|in|pe|par|from|or|and)\\s+youtube$"), "")
                .replace(Regex("(?i)\\s+(song|video|gana|track|again)$"), "")
                .replace(Regex("[.,!?:;\"'\\s]+$"), "")
                .trim()
            if (rawQuery.isNotBlank() && rawQuery.length > 1 && rawQuery != "youtube" && rawQuery != "song" && rawQuery != "music") {
                return ParsedCommandResult(JarvisCommand.PlayYouTube(rawQuery), 0.95f, "YOUTUBE_PLAY")
            }
        }

        // YouTube Search: "search on youtube [query]" or "search [query] on youtube" or "search [query] video"
        val ytSearchPattern1 = Regex("$prefix(?:search\\s+on\\s+youtube|search\\s+in\\s+youtube|search\\s+youtube\\s+for|youtube\\s+pe\\s+search\\s+karo)\\s+(.+)$", RegexOption.IGNORE_CASE).find(clean)
        val ytSearchPattern2 = Regex("$prefix(?:search\\s+for|search)\\s+(.+?)\\s+(?:on|in)\\s+youtube$", RegexOption.IGNORE_CASE).find(clean)
        val ytSearchPattern3 = Regex("^(.+?)\\s+(?:youtube\\s+pe\\s+search\\s+karo|youtube\\s+search\\s+karo)$", RegexOption.IGNORE_CASE).find(clean)
        val ytSearchMatch = ytSearchPattern1 ?: ytSearchPattern2 ?: ytSearchPattern3
        if (ytSearchMatch != null) {
            val query = ytSearchMatch.groupValues[1].trim()
                .replace(Regex("(?i)\\s+(on\\s+youtube|in\\s+youtube|pe|par|search\\s+karo)$"), "")
                .trim()
            if (query.isNotBlank()) {
                return ParsedCommandResult(JarvisCommand.SearchYouTube(query), 0.96f, "YOUTUBE_SEARCH")
            }
        }

        // 10. Multi-Website and Web URL Navigation
        val cleanForDomain = clean
            .replace(Regex("\\s+dot\\s+"), ".")
            .replace(Regex("\\bdot\\s+(com|org|net|in|io|co|ai|edu|gov|app|dev|me)\\b"), ".$1")
            .replace("twenty first", "21st")
            .replace("twenty-first", "21st")

        val hasExplicitOpenVerb = cleanForDomain.startsWith("open ") ||
                cleanForDomain.startsWith("launch ") ||
                cleanForDomain.startsWith("go to ") ||
                cleanForDomain.startsWith("browse ") ||
                cleanForDomain.contains("website") ||
                cleanForDomain.contains("tab") ||
                cleanForDomain.contains("in chrome") ||
                cleanForDomain.contains("in browser")

        // Check for opening multiple websites: "open vercel.com and github.com", "open vercel, github and twitter"
        val multiUrls = DomainNormalizer.extractMultipleUrls(cleanForDomain)
        if (hasExplicitOpenVerb && multiUrls.size > 1) {
            val hasWebIntent = multiUrls.isNotEmpty() && (
                DomainNormalizer.hasExplicitDomain(cleanForDomain) ||
                    cleanForDomain.contains("website") ||
                    cleanForDomain.contains("site") ||
                    cleanForDomain.contains("wersel") ||
                    cleanForDomain.contains("vercel") ||
                    cleanForDomain.contains("github") ||
                    cleanForDomain.contains("chatgpt") ||
                    cleanForDomain.contains("21st")
                )
            if (hasWebIntent) {
                return ParsedCommandResult(JarvisCommand.OpenWebUrls(multiUrls), 0.98f, "OPEN_MULTIPLE_URLS")
            }
        }

        // Single Domain / Web URL check (supports subdomains like docs.google.com, m.youtube.com, 21st.dev)
        val rawDomain = DomainNormalizer.extractFirstExplicitDomain(cleanForDomain)
        if (rawDomain != null && hasExplicitOpenVerb && !clean.contains("message") && !clean.contains("whatsapp")) {
            val normalizedUrl = DomainNormalizer.normalizeToUrl(rawDomain)
            return ParsedCommandResult(JarvisCommand.OpenWebUrls(listOf(normalizedUrl)), 0.98f, "WEB_URL")
        }

        // Phonetic Domain / Spoken tech websites: "open wersel", "open varsel", "open vercel", "open 21st dev", "open website vercel", "open flipkart website"
        if (cleanForDomain.startsWith("open ") || cleanForDomain.startsWith("launch ") || cleanForDomain.startsWith("go to ") || cleanForDomain.startsWith("browse ")) {
            val target = cleanForDomain.replace(Regex("(?i)^(open|launch|go to|browse)\\s+(the\\s+)?"), "")
                .replace(Regex("(?i)^(the\\s+)?(website|site|web)\\s+"), "")
                .replace(Regex("(?i)\\s+(website|site|web|in browser|in chrome)$"), "")
                .trim()
            val isExplicitWeb = cleanForDomain.contains("website") || cleanForDomain.contains("site") ||
                    cleanForDomain.contains("in browser") || cleanForDomain.contains("in chrome") ||
                    DomainNormalizer.isKnownWebAlias(target)
            if (isExplicitWeb && target.isNotBlank()) {
                val normalizedUrl = DomainNormalizer.normalizeToUrl(target)
                return ParsedCommandResult(JarvisCommand.OpenWebUrls(listOf(normalizedUrl)), 0.97f, "WEB_KNOWN_ALIAS")
            }
        }

        // Web Search (Google in browser) - Must explicitly have search or google intent
        val searchWebRegex = Regex("$prefix(?:search\\s+on\\s+google|search\\s+the\\s+web\\s+for|search\\s+google\\s+for|search\\s+for|search|google)\\s+(.+?)(?:\\s+(?:on\\s+google|on\\s+the\\s+web|online|in\\s+browser))?$", RegexOption.IGNORE_CASE)
        val searchHinglish = Regex("^(.+?)\\s+(?:search\\s+karo|search\\s+kardo|google\\s+karo|google\\s+pe\\s+search\\s+karo)$", RegexOption.IGNORE_CASE)
        val searchWebMatch = searchWebRegex.find(clean) ?: searchHinglish.find(clean)
        if (searchWebMatch != null && !clean.contains("youtube")) {
            val query = searchWebMatch.groupValues[1]
                .replace(Regex("(?i)\\s*(on google|on the web|on the internet|online|on browser|pe search karo|search karo|please)$"), "")
                .trim()
            // Ignore casual speech like "search me", "search here"
            if (query.isNotBlank() && query.length > 1 && !listOf("me", "here", "it", "this", "that").contains(query.lowercase(Locale.ROOT))) {
                return ParsedCommandResult(JarvisCommand.SearchWeb(query), 0.95f, "WEB_SEARCH")
            }
        }

        // 10b. Go To Home Screen (Navigates to Android Home Launcher while keeping Jarvis active)
        if (clean.matches(Regex("$prefix(?:go\\s+to\\s+(?:the\\s+)?home\\s*screen|go\\s+home|go\\s+to\\s+home|open\\s+home\\s*screen|navigate\\s+to\\s+home\\s*screen|take\\s+me\\s+to\\s+(?:the\\s+)?home\\s*screen|return\\s+to\\s+home\\s*screen|home\\s*screen\\s+(?:par|pe|per|mein|me)\\s+(?:chale\\s+jao|chalo|jao|le\\s+chalo|aao)|home\\s+(?:par|pe|per)\\s+(?:chale\\s+jao|chalo|jao)|phone\\s+ke\\s+home\\s*screen\\s+(?:par|pe|per)\\s+(?:chale\\s+jao|chalo|jao)|home\\s*screen\\s+dikhao|home\\s*screen\\s+kholo)$", RegexOption.IGNORE_CASE))) {
            return ParsedCommandResult(JarvisCommand.GoToHomeScreen, 1.0f, "GO_TO_HOME_SCREEN")
        }

        // 10c. Go To Background / Standby (Puts assistant into background wake-word standby)
        if (clean.matches(Regex("$prefix(?:go\\s+to\\s+background|go\\s+background|go\\s+in\\s+background|go\\s+in\\s+the\\s+background|minimize|background\\s+(?:me|mein|par|pe|per)\\s+(?:chale\\s+jao|jao|chalo)|send\\s+to\\s+background|go\\s+to\\s+sleep|sleep\\s+(?:jarvis|friday|sara|venom)|enter\\s+standby|standby\\s+mode|so\\s+jao)$", RegexOption.IGNORE_CASE))) {
            return ParsedCommandResult(JarvisCommand.GoToBackground, 1.0f, "GO_TO_BACKGROUND")
        }

        // 11. Open Apps (Strict: Must start with open/launch, not casual words)
        val openAppRegex = Regex("$prefix(?:open|launch)\\s+(?:the\\s+)?([a-zA-Z0-9\\s]+)$", RegexOption.IGNORE_CASE)
        val openMatch = openAppRegex.find(clean)
        if (openMatch != null) {
            var app = openMatch.groupValues[1].trim()
            app = app.replace(Regex("(?i)\\s+(app|application|please|for me|now)$"), "").trim()
            val nonAppWords = listOf("door", "window", "gate", "bottle", "box", "bag", "something", "anything", "background", "tab", "website", "site")
            val isWebDomain = DomainNormalizer.hasExplicitDomain(app) || DomainNormalizer.isKnownWebAlias(app)
            if (app.isNotBlank() && !nonAppWords.contains(app.lowercase(Locale.ROOT)) && !isWebDomain) {
                return ParsedCommandResult(JarvisCommand.OpenApp(app), 0.95f, "OPEN_APP")
            }
        }

        return ParsedCommandResult(null, 0.0f)
    }

    private fun parseNumericLevel(token: String): Int? {
        val clean = token.lowercase(Locale.ROOT).trim()
        clean.toIntOrNull()?.let { return it.coerceIn(0, 100) }
        return when (clean) {
            "zero", "mute", "min", "minimum", "lowest", "silence", "nil", "off" -> 0
            "ten" -> 10
            "twenty" -> 20
            "twenty five", "quarter" -> 25
            "thirty" -> 30
            "forty" -> 40
            "fifty", "half" -> 50
            "sixty" -> 60
            "seventy" -> 70
            "seventy five" -> 75
            "eighty" -> 80
            "ninety" -> 90
            "hundred", "full", "max", "maximum", "highest" -> 100
            else -> null
        }
    }

    private fun normalizeSystemSetting(raw: String): String {
        val clean = raw.lowercase(Locale.ROOT).trim()
        return when {
            clean.contains("wi-fi") || clean.contains("wifi") || clean.contains("wlan") -> "wifi"
            clean.contains("bluetooth") -> "bluetooth"
            clean.contains("data") -> "mobile_data"
            clean.contains("hotspot") -> "hotspot"
            clean.contains("dnd") || clean.contains("disturb") -> "dnd"
            clean.contains("rotate") || clean.contains("rotation") -> "auto_rotate"
            clean.contains("location") || clean.contains("gps") -> "location"
            clean.contains("airplane") || clean.contains("flight") -> "airplane_mode"
            else -> clean.replace(Regex("\\s+"), "_")
        }
    }
}
