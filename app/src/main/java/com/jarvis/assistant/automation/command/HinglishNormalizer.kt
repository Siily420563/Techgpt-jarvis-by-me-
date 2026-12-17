package com.jarvis.assistant.automation.command

import java.util.Locale

/**
 * Devanagari-to-Latin & Hinglish Phonetic Normalizer (0ms pure Kotlin).
 *
 * Handles:
 *  - Devanagari script transliteration (Unicode \u0900-\u097F + Devanagari numerals ०-९)
 *  - Common Hindi/Hinglish ASR spelling variants & contractions
 *    (e.g., "kr" -> "kar", "krdo/kardo" -> "kar do", "btao" -> "batao", "chalu" -> "chalu")
 *  - Phonetic signature folding for SemanticMemoryIndex fuzzy recall
 */
object HinglishNormalizer {

    private val DEVANAGARI_DIGITS = mapOf(
        '०' to '0', '१' to '1', '२' to '2', '३' to '3', '४' to '4',
        '५' to '5', '६' to '6', '७' to '7', '८' to '8', '९' to '9'
    )

    // High-frequency Devanagari Hindi & Hinglish words mapped to natural Romanized Hinglish
    private val DEVANAGARI_LEXICON: Map<String, String> = mapOf(
        "मैं" to "main", "मेरा" to "mera", "मेरी" to "meri", "मेरे" to "mere", "मुझे" to "mujhe",
        "हम" to "hum", "हमारा" to "hamara", "तुम" to "tum", "आप" to "aap", "आपका" to "aapka",
        "कर" to "kar", "करो" to "karo", "करदो" to "kar do", "करना" to "karna", "कीजिए" to "kijiye",
        "दो" to "do", "दे" to "de", "दीजिए" to "dijiye", "लो" to "lo", "जाओ" to "jao", "चलो" to "chalo",
        "आओ" to "aao", "रुको" to "ruko", "रोको" to "roko", "मत" to "mat", "नहीं" to "nahi", "हाँ" to "haan", "हां" to "haan",
        "को" to "ko", "से" to "se", "पर" to "par", "पे" to "pe", "में" to "mein", "का" to "ka", "की" to "ki", "के" to "ke",
        "और" to "aur", "या" to "ya", "कि" to "ki", "क्योंकि" to "kyunki", "अभी" to "abhi", "कल" to "kal", "आज" to "aaj",
        "सुबह" to "subah", "शाम" to "shaam", "रात" to "raat", "बजे" to "baje", "मिनट" to "minute", "सेकंड" to "second",
        "बढ़ाओ" to "badhao", "बढ़ा" to "badha", "कम" to "kam", "घटाओ" to "ghatao", "तेज" to "tez", "धीरे" to "dheere",
        "फुल" to "full", "बंद" to "band", "चालू" to "chalu", "शुरू" to "shuru", "ऑन" to "on", "ऑफ" to "off",
        "खोलो" to "kholo", "चलाओ" to "chalao", "बजाओ" to "bajao", "सुनाओ" to "sunao", "बताओ" to "batao",
        "दिखाओ" to "dikhao", "भेजो" to "bhejo", "लगाओ" to "lagao", "उठाओ" to "uthao", "काट" to "kaat",
        "बोलो" to "bolo", "बोल" to "bol", "लिखो" to "likho", "पढ़ो" to "padho", "सर्च" to "search",
        "याद" to "yaad", "रखो" to "rakho", "रखना" to "rakhna", "भूल" to "bhool", "डिलीट" to "delete", "हटाओ" to "hatao",
        "मेमोरी" to "memory", "पसंदीदा" to "favorite", "गाना" to "gana", "गाने" to "gane", "वीडियो" to "video",
        "कॉल" to "call", "फोन" to "phone", "मैसेज" to "message", "रिप्लाई" to "reply", "नोटिफिकेशन" to "notification",
        "व्हाट्सएप" to "whatsapp", "यूट्यूब" to "youtube", "इंस्टाग्राम" to "instagram", "टेलीग्राम" to "telegram",
        "फ्लैशलाइट" to "flashlight", "टॉर्च" to "torch", "वॉल्यूम" to "volume", "आवाज़" to "awaz", "आवाज" to "awaz",
        "ब्राइटनेस" to "brightness", "लाइट" to "light", "स्क्रीन" to "screen", "होम" to "home", "बैक" to "back",
        "वापस" to "wapas", "अलार्म" to "alarm", "टाइमर" to "timer", "रिमाइंडर" to "reminder", "मौसम" to "mausam",
        "बैटरी" to "battery", "स्टेटस" to "status", "शेयर" to "share", "विज़न" to "vision", "विजन" to "vision",
        "जार्विस" to "jarvis", "सारा" to "sara", "फ्राइडे" to "friday", "वेनम" to "venom",
        "बुलाओ" to "bulao", "स्पीकर" to "speaker", "वाईफाई" to "wifi", "ब्लूटूथ" to "bluetooth", "डेटा" to "data",
        "हॉटस्पॉट" to "hotspot", "लोकेशन" to "location", "साइलेंट" to "silent", "वाइब्रेट" to "vibrate",
        "जन्मदिन" to "birthday", "दोस्त" to "dost", "भाई" to "bhai", "मम्मी" to "mummy", "पापा" to "papa",
        "दीदी" to "didi", "हमेशा" to "hamesha", "जगह" to "jagah", "आगे" to "aage", "स्किप" to "skip", "बढ़ो" to "badho",
        "नाम" to "naam", "काम" to "kaam", "बात" to "baat", "यार" to "yaar"
    )

    private val DEVANAGARI_INDEPENDENT_VOWELS = mapOf(
        'अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee", 'उ' to "u", 'ऊ' to "oo",
        'ऋ' to "ri", 'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au", 'ऑ' to "o", 'ऍ' to "e"
    )

    private val DEVANAGARI_MATRAS = mapOf(
        'ा' to "a", 'ि' to "i", 'ी' to "ee", 'ु' to "u", 'ू' to "oo",
        'ृ' to "ri", 'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au",
        'ॉ' to "o", 'ॅ' to "e"
    )

    private val DEVANAGARI_CONSONANTS = mapOf(
        'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "ng",
        'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "ny",
        'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n",
        'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
        'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
        'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v",
        'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h"
    )

    private val CONSONANT_NUKTA_BASE = mapOf(
        'क' to "q", 'ख' to "kh", 'ग' to "gh", 'ज' to "z", 'ड' to "r", 'ढ' to "rh", 'फ' to "f", 'य' to "y"
    )

    private val COMMAND_TOKEN_REPLACEMENTS: List<Pair<Regex, String>> = listOf(
        Regex("\\bkrdo\\b", RegexOption.IGNORE_CASE) to "kar do",
        Regex("\\bkardo\\b", RegexOption.IGNORE_CASE) to "kar do",
        Regex("\\bkr\\s+do\\b", RegexOption.IGNORE_CASE) to "kar do",
        Regex("\\bkrde\\b", RegexOption.IGNORE_CASE) to "kar de",
        Regex("\\bkarde\\b", RegexOption.IGNORE_CASE) to "kar de",
        Regex("\\bkr\\s+de\\b", RegexOption.IGNORE_CASE) to "kar de",
        Regex("\\bkrna\\b", RegexOption.IGNORE_CASE) to "karna",
        Regex("\\bkro\\b", RegexOption.IGNORE_CASE) to "karo",
        Regex("\\bkr\\b", RegexOption.IGNORE_CASE) to "kar",
        Regex("\\bbhejdo\\b", RegexOption.IGNORE_CASE) to "bhej do",
        Regex("\\bbhejde\\b", RegexOption.IGNORE_CASE) to "bhej de",
        Regex("\\bbtado\\b", RegexOption.IGNORE_CASE) to "bata do",
        Regex("\\bbatao\\b", RegexOption.IGNORE_CASE) to "batao",
        Regex("\\bbtao\\b", RegexOption.IGNORE_CASE) to "batao",
        Regex("\\bchalado\\b", RegexOption.IGNORE_CASE) to "chala do",
        Regex("\\bbajado\\b", RegexOption.IGNORE_CASE) to "baja do",
        Regex("\\blagado\\b", RegexOption.IGNORE_CASE) to "laga do",
        Regex("\\bbadhado\\b", RegexOption.IGNORE_CASE) to "badha do",
        Regex("\\bbadhaao\\b", RegexOption.IGNORE_CASE) to "badhao",
        Regex("\\bbadao\\b", RegexOption.IGNORE_CASE) to "badhao",
        Regex("\\bghatado\\b", RegexOption.IGNORE_CASE) to "ghata do",
        Regex("\\bkarwao\\b", RegexOption.IGNORE_CASE) to "karao",
        Regex("\\bmei\\b", RegexOption.IGNORE_CASE) to "mein",
        Regex("\\bhua\\b", RegexOption.IGNORE_CASE) to "hua",
        Regex("\\bwhats\\s*app\\b", RegexOption.IGNORE_CASE) to "whatsapp",
        Regex("\\bwatsapp\\b", RegexOption.IGNORE_CASE) to "whatsapp",
        Regex("\\bwhatapp\\b", RegexOption.IGNORE_CASE) to "whatsapp",
        Regex("\\byoutoob\\b", RegexOption.IGNORE_CASE) to "youtube",
        Regex("\\byutube\\b", RegexOption.IGNORE_CASE) to "youtube",
        Regex("\\bflaslight\\b", RegexOption.IGNORE_CASE) to "flashlight",
        Regex("\\bbrightnes\\b", RegexOption.IGNORE_CASE) to "brightness",
        Regex("\\bvolum\\b", RegexOption.IGNORE_CASE) to "volume",
        Regex("\\bvol\\b", RegexOption.IGNORE_CASE) to "volume"
    )

    fun containsDevanagari(text: String): Boolean {
        for (ch in text) {
            if (ch in '\u0900'..'\u097F') return true
        }
        return false
    }

    /**
     * Converts Devanagari text to clean Romanized Hinglish, leaving Latin text intact.
     */
    fun transliterateDevanagariToLatin(input: String): String {
        if (input.isBlank()) return ""
        val mappedDigits = buildString(input.length) {
            for (ch in input) {
                append(DEVANAGARI_DIGITS[ch] ?: ch)
            }
        }
        if (!containsDevanagari(mappedDigits)) return mappedDigits

        // Process word-by-word to leverage lexicon accuracy and preserve spacing/punctuation
        val tokens = mappedDigits.split(Regex("(?<=\\s)|(?=\\s)"))
        val out = StringBuilder(mappedDigits.length + 16)
        for (token in tokens) {
            if (token.isEmpty()) continue
            if (!containsDevanagari(token)) {
                out.append(token)
                continue
            }
            // Split leading/trailing punctuation around a Devanagari word
            val leading = token.takeWhile { !it.isLetterOrDigit() && it !in '\u0900'..'\u097F' }
            val trailing = token.takeLastWhile { !it.isLetterOrDigit() && it !in '\u0900'..'\u097F' }
            val core = token.removePrefix(leading).removeSuffix(trailing)
            val converted = DEVANAGARI_LEXICON[core] ?: transliterateDevanagariWord(core)
            out.append(leading).append(converted).append(trailing)
        }
        return out.toString()
    }

    private fun transliterateDevanagariWord(word: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < word.length) {
            val ch = word[i]
            if (ch !in '\u0900'..'\u097F') {
                sb.append(ch)
                i++
                continue
            }
            if (ch == '्' || ch == '़') {
                i++
                continue
            }
            if (ch == 'ं' || ch == 'ँ') {
                sb.append("n")
                i++
                continue
            }
            if (ch == 'ः') {
                sb.append("h")
                i++
                continue
            }
            DEVANAGARI_INDEPENDENT_VOWELS[ch]?.let { v ->
                sb.append(v)
                i++
                continue
            }
            DEVANAGARI_MATRAS[ch]?.let { m ->
                sb.append(m)
                i++
                continue
            }

            // Consonant check (+ optional nukta)
            var base = DEVANAGARI_CONSONANTS[ch]
            if (base != null) {
                var advance = 1
                if (i + 1 < word.length && word[i + 1] == '़') {
                    base = CONSONANT_NUKTA_BASE[ch] ?: base
                    advance = 2
                }
                sb.append(base)
                val nextIdx = i + advance
                val nextCh = if (nextIdx < word.length) word[nextIdx] else null
                when {
                    nextCh == '्' -> {
                        // Halant suppresses inherent 'a'
                        i = nextIdx + 1
                    }
                    nextCh != null && DEVANAGARI_MATRAS.containsKey(nextCh) -> {
                        sb.append(DEVANAGARI_MATRAS[nextCh])
                        i = nextIdx + 1
                    }
                    nextCh == null || nextCh == ' ' -> {
                        // Word-final schwa deletion in modern Hindi/Hinglish (e.g., कमल -> kamal, राहुल -> rahul)
                        i = nextIdx
                    }
                    else -> {
                        sb.append('a')
                        i = nextIdx
                    }
                }
                continue
            }

            i++
        }
        return sb.toString()
    }

    /**
     * Normalizes voice/text input for CommandParser while preserving original word boundaries
     * and avoiding unwanted rewrites inside English sentences (e.g., "call me").
     */
    fun normalizeForCommand(input: String): String {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return ""
        var normalized = transliterateDevanagariToLatin(trimmed)
        for ((pattern, replacement) in COMMAND_TOKEN_REPLACEMENTS) {
            normalized = pattern.replace(normalized, replacement)
        }
        return normalized.replace(Regex("\\s{2,}"), " ").trim()
    }

    /**
     * Produces normalized lowercase tokens + phonetic variants for SemanticMemoryIndex.
     */
    fun normalizeForMemoryIndex(input: String): String {
        return normalizeForCommand(input)
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
    }

    /**
     * Computes a compact phonetic skeleton of an Indian/Hinglish/English token
     * so ASR spelling differences ("Sameer" vs "Samir", "Rohan" vs "Ruhan", "ph" vs "f", "v" vs "w")
     * still match during fuzzy recall.
     */
    fun phoneticSignature(token: String): String {
        var s = token.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
        if (s.length <= 2) return s
        s = s.replace("ph", "f")
            .replace("bh", "b")
            .replace("dh", "d")
            .replace("gh", "g")
            .replace("jh", "j")
            .replace("kh", "k")
            .replace("sh", "s")
            .replace("th", "t")
            .replace("w", "v")
            .replace("z", "j")
            .replace("q", "k")
            .replace("c", "k")
            .replace("ee", "i")
            .replace("oo", "u")
            .replace("aa", "a")
        // Collapse consecutive duplicate characters (e.g., "aa" -> "a", "ll" -> "l")
        val collapsed = StringBuilder(s.length)
        var prev = '\u0000'
        for (ch in s) {
            if (ch != prev) {
                collapsed.append(ch)
                prev = ch
            }
        }
        return collapsed.toString()
    }
}
