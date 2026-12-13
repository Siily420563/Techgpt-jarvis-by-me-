package com.jarvis.assistant.util

import java.util.Locale

/**
 * Intelligent 1st-Person Hinglish Reply Rewriter ("Using His Brain").
 *
 * When the user gives a voice command to reply to a call, WhatsApp message, or notification—
 * such as:
 *   - "call cut kr de aur bol de ki like I will talk to him later"
 *   - "usko bol do ki main abhi class me hu baad me baat karunga"
 *   - "tell him that he can call me after 5 pm"
 *   - "bol de abhi busy hai thodi der me call karega"
 *
 * This engine strips out command wrappers/filler ("like", "bol de ki", "tell him that", etc.),
 * converts indirect 3rd-person pronouns ("him", "her", "usko", "unhe") and 3rd-person verbs
 * ("karega", "baat karega") into natural, polite 1st-person Hinglish addressed directly to
 * the recipient (respecting honorifics like "Ji", "Sir", "Mom", "Papa", "Didi", "Bhaiya").
 */
object SmartReplyFormatter {

    private val RESPECTFUL_NAME_TOKENS = setOf(
        "ji", "sir", "ma'am", "mam", "madam", "boss", "papa", "dad", "father", "abbu",
        "mom", "mother", "mummy", "maa", "ammi", "uncle", "aunty", "tau", "chacha",
        "mama", "mami", "dada", "dadi", "nana", "nani", "bhaiya", "didi", "bhabhi", "professor", "dr"
    )

    fun isRespectfulContact(recipientName: String?): Boolean {
        if (recipientName.isNullOrBlank()) return false
        val tokens = recipientName.lowercase(Locale.ROOT)
            .split(Regex("[\\s._-]+"))
            .filter { it.isNotBlank() }
        return tokens.any { RESPECTFUL_NAME_TOKENS.contains(it) } ||
            recipientName.lowercase(Locale.ROOT).endsWith("ji")
    }

    /**
     * Rewrites a raw spoken instruction or message draft into a natural 1st-person Hinglish reply.
     */
    fun formatSmartReply(
        rawInput: String?,
        recipientName: String? = null,
        defaultFallback: String = "Main abhi thoda busy hoon, thodi der mein baat karta hoon."
    ): String {
        if (rawInput.isNullOrBlank()) return defaultFallback

        val respectful = isRespectfulContact(recipientName)
        val youObj = if (respectful) "aapse" else "tumse"
        val youSubj = if (respectful) "aapko" else "tumhe"

        var text = rawInput.trim()

        // 1. Strip outer quotes and trailing punctuation noise
        text = text.removeSurrounding("\"").removeSurrounding("'").trim()

        // 2. Repeatedly strip leading command/filler wrappers ("call cut kr de aur", "bol de ki", "like", "tell him that", etc.)
        val leadingWrapperRegex = Regex(
            "^(?:" +
                "(?:please|jarvis|hey jarvis|ok jarvis|sun|suno|ek kaam kar|ek kaam karo)[,\\s]+|" +
                "(?:call|phone)\\s+(?:cut|reject|kaat|disconnect)\\s*(?:kar\\s*de|karde|kar\\s*do|kardo|karo|kar\\s*ke|karke)?\\s*(?:aur|and|then|phir|fir)?\\s*|" +
                "(?:whatsapp|sms|text|message)(?:\\s+app)?\\s*(?:pe|par|per|se|via|on|mein|me)?\\s*(?:reply|message|msg)?\\s*(?:bhej\\s*de|bhej\\s*do|bhejo|kar\\s*de|kar\\s*do|karo)?\\s*(?:ki|that|saying)?\\s*|" +
                "(?:usko|use|unhe|unko|him|her|them)\\s+(?:ye\\s+)?(?:bol\\s*de|bol\\s*do|bolo|bata\\s*de|bata\\s*do|keh\\s*de|keh\\s*do|reply\\s*kar\\s*de|reply\\s*kar\\s*do|reply\\s*karo|message\\s*kar\\s*de|message\\s*kar\\s*do|message\\s*bhej\\s*de|message\\s*bhej\\s*do|likh\\s*de|likh\\s*do)\\s*(?:ki|ke|that|saying)?\\s*|" +
                "(?:bol\\s*de|bol\\s*do|bolo|bata\\s*de|bata\\s*do|keh\\s*de|keh\\s*do|likh\\s*de|likh\\s*do|reply\\s*kar\\s*de|reply\\s*kar\\s*do|reply\\s*karo|send\\s*kar\\s*de|send\\s*kar\\s*do|message\\s*bhej\\s*de|message\\s*bhej\\s*do)\\s*(?:usko|use|unhe|unko)?\\s*(?:ki|ke|that|saying)?\\s*|" +
                "(?:tell|message|reply\\s+to|text|inform)\\s+(?:him|her|them|the\\s+caller|usko|unhe)\\s*(?:that|saying|ki|to)?\\s*|" +
                "(?:reply|saying|that)\\s+(?:that|ki)?\\s*|" +
                "(?:like|matlab|ki|ke|that|jaise\\s+ki|maan\\s+lo)\\s+" +
            ")+",
            RegexOption.IGNORE_CASE
        )

        var previous: String
        do {
            previous = text
            text = text.replaceFirst(leadingWrapperRegex, "").trim()
        } while (text != previous && text.isNotBlank())

        // Strip trailing channel/command suffixes ("... bhej de", "... on whatsapp", "... bol de")
        text = text
            .replace(
                Regex("(?i)\\s+(?:on\\s+whatsapp|via\\s+whatsapp|whatsapp\\s+(?:pe|par|se)|on\\s+sms|via\\s+sms|sms\\s+(?:pe|par|se)|bhej\\s*de|bhej\\s*do|send\\s*kar\\s*de|send\\s*kar\\s*do|bol\\s*de|bol\\s*do|likh\\s*de|likh\\s*do)$"),
                ""
            )
            .trim()
            .trimEnd('.', ',', '!', ';', ':')
            .trim()

        if (text.isBlank() ||
            text.equals("whatsapp", ignoreCase = true) ||
            text.equals("sms", ignoreCase = true) ||
            text.equals("reply", ignoreCase = true) ||
            text.equals("message", ignoreCase = true)
        ) {
            return defaultFallback
        }

        val lower = text.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()

        // 3. Smart Intent & Template Matching for Common English / Hinglish Call & Chat Replies
        //    Transforms English/3rd-person phrases directly into natural 1st-person Hinglish!

        // Pattern A: "I will talk to him/her/you later" / "talk to him later" / "baad me baat karunga"
        if (lower.matches(Regex("^(?:like\\s+)?(?:i\\s+will|i'll|i\\s+shall|will)?\\s*(?:talk|speak)\\s+(?:to|with)\\s+(?:him|her|them|you)\\s+later$")) ||
            lower.matches(Regex("^(?:talk|speak)\\s+later$")) ||
            lower.matches(Regex("^(?:usko\\s+|unhe\\s+|tumse\\s+|aapse\\s+)?baad\\s+(?:mein|me|m)\\s+baat\\s+(?:karunga|karta\\s+hoon|karta\\s+hu|karega|karenge)$"))
        ) {
            return if (respectful) {
                "Main abhi thoda busy hoon, aapse baad mein baat karunga."
            } else {
                "Main abhi thoda busy hoon, baad mein baat karunga."
            }
        }

        // Pattern B: "I will call him/her/you back (later)" / "call him later" / "call back later"
        if (lower.matches(Regex("^(?:like\\s+)?(?:i\\s+will|i'll|will)?\\s*call\\s+(?:him|her|them|you)?\\s*(?:back)?\\s*(?:later|soon|in\\s+a\\s+bit|shortly)?$")) ||
            lower.matches(Regex("^(?:usko\\s+|unhe\\s+)?(?:thodi\\s+der\\s+mein|baad\\s+mein|baad\\s+me)\\s+call\\s+(?:karunga|karta\\s+hoon|karta\\s+hu|karega|lagata\\s+hoon)$"))
        ) {
            return if (respectful) {
                "Main abhi thoda busy hoon, aapse thodi der mein call par baat karta hoon."
            } else {
                "Main abhi thoda busy hoon, thodi der mein call karta hoon."
            }
        }

        // Pattern C: "I am busy (right now) (and will talk/call later)"
        if (lower.matches(Regex("^(?:i\\s+am|i'm|im|am|main|mai|me)?\\s*(?:a\\s+bit\\s+|little\\s+|very\\s+|thoda\\s+)?busy\\s*(?:right\\s+now|now|abhi|at\\s+the\\s+moment)?$"))) {
            return if (respectful) {
                "Main abhi thoda busy hoon, aapse baad mein baat karta hoon."
            } else {
                "Main abhi thoda busy hoon, thodi der mein baat karta hoon."
            }
        }

        // Pattern D: "I am in class / meeting / gym / office / driving" (with optional "talk/call later")
        val contextActivityMatch = Regex(
            "^(?:i\\s+am|i'm|im|main|mai|abhi\\s+main|abhi\\s+mai|abhi)?\\s*(?:in\\s+(?:a\\s+|the\\s+)?|at\\s+(?:the\\s+)?)?(class|lecture|college|school|coaching|library|meeting|office|work|gym|workout|driving|traffic|market|hospital|exam|lunch|dinner)(?:\\s+(?:mein|me|m|par|pe)\\s*(?:hoon|hu|hun|hai)?)?(?:\\s*(?:right\\s+now|now|abhi))?(?:[,\\s]+(?:and\\s+|aur\\s+|phir\\s+)?(?:i\\s+will\\s+|i'll\\s+|will\\s+)?(?:talk|call|speak|baat|message).*)?$",
            RegexOption.IGNORE_CASE
        ).find(lower)
        if (contextActivityMatch != null) {
            val place = contextActivityMatch.groupValues[1].lowercase(Locale.ROOT)
            val placePhrase = when (place) {
                "driving" -> "abhi drive kar raha hoon"
                "workout" -> "abhi workout kar raha hoon"
                else -> "abhi $place mein hoon"
            }
            return if (respectful) {
                "Main $placePhrase, free hokar aapse baat karta hoon."
            } else {
                "Main $placePhrase, free hokar call karta hoon."
            }
        }

        // 4. General English-to-Hinglish & 3rd-Person-to-1st-Person Smart Transformation
        var rewritten = text

        // Strip stray leading "like " or "ki " if still present
        rewritten = rewritten.replace(Regex("(?i)^(?:like|ki|that|saying)\\s+"), "").trim()

        // Convert English common clauses into natural Hinglish when mixed or pure English
        rewritten = rewritten
            .replace(Regex("(?i)\\bi\\s+will\\s+talk\\s+to\\s+(?:him|her|them|you)\\s+later\\b"), "main baad mein baat karunga")
            .replace(Regex("(?i)\\bi'll\\s+talk\\s+to\\s+(?:him|her|them|you)\\s+later\\b"), "main baad mein baat karunga")
            .replace(Regex("(?i)\\btalk\\s+to\\s+(?:him|her|them|you)\\s+later\\b"), "baad mein baat karunga")
            .replace(Regex("(?i)\\bi\\s+will\\s+call\\s+(?:him|her|them|you)\\s+back\\s+later\\b"), "main baad mein call karunga")
            .replace(Regex("(?i)\\bi\\s+will\\s+call\\s+(?:him|her|them|you)\\s+later\\b"), "main baad mein call karunga")
            .replace(Regex("(?i)\\bi'll\\s+call\\s+(?:him|her|them|you)\\s+(?:back\\s+)?later\\b"), "main baad mein call karunga")
            .replace(Regex("(?i)\\bcall\\s+(?:him|her|them)\\s+(?:back\\s+)?later\\b"), "baad mein call karunga")
            .replace(Regex("(?i)\\bi\\s+am\\s+busy\\s+right\\s+now\\b"), "main abhi busy hoon")
            .replace(Regex("(?i)\\bi'm\\s+busy\\s+right\\s+now\\b"), "main abhi busy hoon")
            .replace(Regex("(?i)\\bi\\s+am\\s+busy\\b"), "main abhi busy hoon")
            .replace(Regex("(?i)\\bi'm\\s+busy\\b"), "main abhi busy hoon")
            .replace(Regex("(?i)\\bi\\s+am\\s+in\\s+a\\s+meeting\\b"), "main abhi meeting mein hoon")
            .replace(Regex("(?i)\\bi'm\\s+in\\s+a\\s+meeting\\b"), "main abhi meeting mein hoon")
            .replace(Regex("(?i)\\bi\\s+am\\s+in\\s+class\\b"), "main abhi class mein hoon")
            .replace(Regex("(?i)\\bi'm\\s+in\\s+class\\b"), "main abhi class mein hoon")
            .replace(Regex("(?i)\\bi\\s+am\\s+driving\\b"), "main abhi drive kar raha hoon")
            .replace(Regex("(?i)\\bi'm\\s+driving\\b"), "main abhi drive kar raha hoon")
            .replace(Regex("(?i)\\bi\\s+am\\s+on\\s+my\\s+way\\b"), "main raste mein hoon, aa raha hoon")
            .replace(Regex("(?i)\\bi'm\\s+on\\s+my\\s+way\\b"), "main raste mein hoon, aa raha hoon")
            .replace(Regex("(?i)\\bi\\s+will\\s+reach\\s+in\\s+(\\d+)\\s*(?:mins?|minutes?)\\b"), "main $1 minute mein pahunch raha hoon")

        // Convert remaining 3rd-person pronouns in Hinglish/English to 1st/2nd person
        rewritten = rewritten
            .replace(Regex("(?i)\\b(?:to|with)\\s+(?:him|her|them)\\b"), youObj)
            .replace(Regex("(?i)\\b(?:him|her|them)\\b"), youSubj)
            .replace(Regex("(?i)\\b(?:usko|use|unhe|unko)\\b"), youSubj)
            .replace(Regex("(?i)\\b(?:usse|unse)\\b"), youObj)
            // Convert 3rd-person Hindi verbs ("woh abhi busy hai, baad mein call karega") -> 1st-person ("main ... hoon, ... karunga")
            .replace(Regex("(?i)\\b(?:woh|wo|vo)\\s+abhi\\b"), "main abhi")
            .replace(Regex("(?i)\\bcall\\s+karega\\b"), "call karunga")
            .replace(Regex("(?i)\\bbaat\\s+karega\\b"), "baat karunga")
            .replace(Regex("(?i)\\baayega\\b"), "aaunga")
            .replace(Regex("(?i)\\bpahunchega\\b"), "pahunchunga")

        // Clean up duplicate spaces and capitalize first letter with a clean period
        rewritten = rewritten.replace(Regex("\\s+"), " ").trim()
        if (rewritten.isBlank()) return defaultFallback

        val capitalized = rewritten.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString()
        }
        return if (capitalized.endsWith(".") || capitalized.endsWith("!") || capitalized.endsWith("?")) {
            capitalized
        } else {
            "$capitalized."
        }
    }
}
