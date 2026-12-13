package com.jarvis.assistant.automation.contacts

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.min

class ContactResolver(private val context: Context) {

    companion object {
        private const val TAG = "ContactResolver"

        private val NICKNAME_MAP = mapOf(
            "mom" to listOf("mom", "mother", "mummy", "maa", "ammi", "aai", "mata"),
            "mummy" to listOf("mom", "mother", "mummy", "maa", "ammi", "aai"),
            "maa" to listOf("mom", "mother", "mummy", "maa", "ammi", "aai"),
            "ammi" to listOf("mom", "mother", "mummy", "maa", "ammi"),
            "dad" to listOf("dad", "father", "papa", "daddy", "abbu", "baba", "pitaji"),
            "papa" to listOf("dad", "father", "papa", "daddy", "abbu", "baba"),
            "abbu" to listOf("dad", "father", "papa", "daddy", "abbu"),
            "bro" to listOf("brother", "bro", "bhai", "bhaiya", "bhau"),
            "bhai" to listOf("brother", "bro", "bhai", "bhaiya", "bhau"),
            "bhaiya" to listOf("brother", "bro", "bhai", "bhaiya"),
            "sis" to listOf("sister", "sis", "didi", "behen", "baji", "api"),
            "didi" to listOf("sister", "sis", "didi", "behen", "baji"),
            "wife" to listOf("wife", "biwi", "darling", "jaan", "begum"),
            "biwi" to listOf("wife", "biwi", "darling", "jaan", "begum"),
            "husband" to listOf("husband", "hubby", "pati", "shohar"),
            "boss" to listOf("boss", "sir", "manager"),
            "bestie" to listOf("bestie", "best friend", "yaar")
        )

        fun normalizePhonetic(input: String): String {
            var s = input.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
            if (s.length < 3) return s
            s = s.replace("ph", "f")
                .replace("sh", "s")
                .replace("chh", "ch")
                .replace("bh", "b")
                .replace("dh", "d")
                .replace("kh", "k")
                .replace("gh", "g")
                .replace("th", "t")
                .replace("v", "w")
                .replace("z", "j")
                .replace("ee", "i")
                .replace("oo", "u")
                .replace("aa", "a")
            // Collapse consecutive duplicate characters (e.g. "sameer" -> "samer", "rahulll" -> "rahul")
            val sb = StringBuilder()
            for (ch in s) {
                if (sb.isEmpty() || sb[sb.length - 1] != ch || ch.isDigit()) {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }
    }

    fun hasPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun resolveWithMemoryRule(cleanQuery: String, candidates: List<ContactInfo>): ContactInfo? {
        if (candidates.size <= 1) return candidates.firstOrNull()
        val preferred = try {
            com.jarvis.assistant.JarvisApp.instance.memoryManager.resolvePreferredContact(cleanQuery)
        } catch (_: Exception) {
            null
        } ?: return null

        val prefLower = preferred.trim().lowercase(Locale.ROOT)
        val prefDigits = preferred.replace(Regex("[^0-9]"), "")

        // 1. Exact name match with preferred contact rule
        candidates.firstOrNull { it.name.trim().lowercase(Locale.ROOT) == prefLower }?.let { return it }
        // 2. Phone number tail match
        if (prefDigits.length >= 4) {
            candidates.firstOrNull { it.phoneNumber.endsWith(prefDigits) }?.let { return it }
        }
        // 3. Partial match if preferred has a specific qualifier
        return candidates.firstOrNull { it.name.lowercase(Locale.ROOT).contains(prefLower) }
    }

    fun resolveContact(query: String): ContactResolutionResult {
        if (!hasPermission()) {
            Log.w(TAG, "Cannot resolve contacts: READ_CONTACTS permission not granted")
            return ContactResolutionResult.PermissionDenied
        }

        val cleanQuery = query.trim().lowercase(Locale.ROOT)
        if (cleanQuery.isBlank()) {
            return ContactResolutionResult.NoMatch
        }

        val allContacts = loadAllContacts()
        if (allContacts.isEmpty()) {
            return ContactResolutionResult.NoMatch
        }

        // 0. Check if user has an explicit active memory rule for this query first
        val preferredTarget = try {
            com.jarvis.assistant.JarvisApp.instance.memoryManager.resolvePreferredContact(cleanQuery)
        } catch (_: Exception) {
            null
        }
        if (!preferredTarget.isNullOrBlank()) {
            val prefLower = preferredTarget.trim().lowercase(Locale.ROOT)
            val ruleExact = allContacts.filter { it.name.trim().lowercase(Locale.ROOT) == prefLower }
            if (ruleExact.size == 1) {
                Log.i(TAG, "Active Memory Rule enforced: '$cleanQuery' -> '${ruleExact.first().name}'")
                return ContactResolutionResult.SingleMatch(ruleExact.first())
            }
        }

        // 0b. Check numbered variants (e.g. "Sameer" and "Sameer 2") so disambiguation triggers cleanly
        val numberedVariants = allContacts.filter { c ->
            val lower = c.name.lowercase(Locale.ROOT).trim()
            lower == cleanQuery || lower.matches(Regex("^${Regex.escape(cleanQuery)}\\s+\\d+$"))
        }
        if (numberedVariants.size > 1) {
            resolveWithMemoryRule(cleanQuery, numberedVariants)?.let {
                return ContactResolutionResult.SingleMatch(it)
            }
            return ContactResolutionResult.MultipleMatches(numberedVariants)
        }

        // 1. Exact Name Matches (case-insensitive)
        val exactMatches = allContacts.filter { it.name.lowercase(Locale.ROOT) == cleanQuery }
        if (exactMatches.size == 1) {
            return ContactResolutionResult.SingleMatch(exactMatches.first())
        } else if (exactMatches.size > 1) {
            resolveWithMemoryRule(cleanQuery, exactMatches)?.let {
                return ContactResolutionResult.SingleMatch(it)
            }
            return ContactResolutionResult.MultipleMatches(exactMatches)
        }

        // 2. Nickname resolution
        val nicknameAliases = NICKNAME_MAP[cleanQuery]
        if (nicknameAliases != null) {
            val nicknameMatches = allContacts.filter { contact ->
                val lowerName = contact.name.lowercase(Locale.ROOT)
                val tokens = lowerName.split(" ", ".", "_", "-")
                nicknameAliases.any { alias -> lowerName == alias || tokens.contains(alias) || lowerName.contains(alias) }
            }
            if (nicknameMatches.size == 1) {
                return ContactResolutionResult.SingleMatch(nicknameMatches.first())
            } else if (nicknameMatches.size > 1) {
                resolveWithMemoryRule(cleanQuery, nicknameMatches)?.let {
                    return ContactResolutionResult.SingleMatch(it)
                }
                return ContactResolutionResult.MultipleMatches(nicknameMatches)
            }
        }

        // 3. Prefix or Word Boundary matches (e.g. "Sameer" matching "Sameer" and "Sameer 2")
        val wordMatches = allContacts.filter { contact ->
            val lowerName = contact.name.lowercase(Locale.ROOT)
            val tokens = lowerName.split(" ", ".", "_", "-")
            tokens.any { token -> token == cleanQuery || token.startsWith(cleanQuery) }
        }
        if (wordMatches.size == 1) {
            return ContactResolutionResult.SingleMatch(wordMatches.first())
        } else if (wordMatches.size > 1) {
            resolveWithMemoryRule(cleanQuery, wordMatches)?.let {
                Log.i(TAG, "Active Memory Rule disambiguated '$cleanQuery' -> '${it.name}'")
                return ContactResolutionResult.SingleMatch(it)
            }
            return ContactResolutionResult.MultipleMatches(wordMatches)
        }

        // 4. Hinglish phonetic match (e.g. "Samir" vs "Sameer", "Faisal" vs "Phaisal", "Waseem" vs "Vaseem")
        val phoneticQuery = normalizePhonetic(cleanQuery)
        if (phoneticQuery.length >= 3) {
            val phoneticMatches = allContacts.filter { contact ->
                val lowerName = contact.name.lowercase(Locale.ROOT)
                val tokens = lowerName.split(" ", ".", "_", "-")
                normalizePhonetic(lowerName) == phoneticQuery ||
                    tokens.any { token -> normalizePhonetic(token) == phoneticQuery }
            }
            if (phoneticMatches.size == 1) {
                return ContactResolutionResult.SingleMatch(phoneticMatches.first())
            } else if (phoneticMatches.size > 1) {
                resolveWithMemoryRule(cleanQuery, phoneticMatches)?.let {
                    return ContactResolutionResult.SingleMatch(it)
                }
                return ContactResolutionResult.MultipleMatches(phoneticMatches)
            }
        }

        // 5. Fuzzy Levenshtein matching
        val scored = allContacts.map { contact ->
            val score = calculateSimilarity(cleanQuery, contact.name.lowercase(Locale.ROOT))
            Pair(contact, score)
        }.filter { it.second >= 0.70 }
            .sortedByDescending { it.second }

        return when {
            scored.isEmpty() -> ContactResolutionResult.NoMatch
            scored.size == 1 -> ContactResolutionResult.SingleMatch(scored.first().first)
            scored.first().second - (scored.getOrNull(1)?.second ?: 0f) > 0.15f -> {
                // Clear top winner
                ContactResolutionResult.SingleMatch(scored.first().first)
            }
            else -> {
                val topCandidates = scored.take(3).map { it.first }
                resolveWithMemoryRule(cleanQuery, topCandidates)?.let {
                    return ContactResolutionResult.SingleMatch(it)
                }
                ContactResolutionResult.MultipleMatches(topCandidates)
            }
        }
    }

    /**
     * Strictly checks if an incoming caller (by phone number or display name) exists
     * in the device's saved Contacts. Returns the matched ContactInfo or null if unsaved.
     */
    fun findSavedContactByNumberOrName(rawNumber: String?, rawName: String?): ContactInfo? {
        if (!hasPermission()) return null
        val allContacts = loadAllContacts()
        if (allContacts.isEmpty()) return null

        val cleanRawNumber = rawNumber?.replace(Regex("[\\p{Cf}]"), "")?.trim() ?: ""
        val cleanRawName = rawName?.replace(Regex("[\\p{Cf}]"), "")?.trim() ?: ""

        // 1. Match by phone number (compare last 10 digits for reliable Indian +91 / 0 / raw matching)
        val digits = cleanRawNumber.replace(Regex("[^0-9]"), "")
        if (digits.length >= 10) {
            val tail10 = digits.takeLast(10)
            val matchedByNum = allContacts.firstOrNull { contact ->
                val contactDigits = contact.phoneNumber.replace(Regex("[^0-9]"), "")
                contactDigits.length >= 10 && contactDigits.takeLast(10) == tail10
            }
            if (matchedByNum != null) return matchedByNum
        }

        // 2. Match by saved contact name (for WhatsApp or Dialer incoming calls where notification shows caller's name)
        val cleanName = cleanRawName
            .replace(Regex("(?i)\\s*(incoming\\s+(voice|video)?\\s*call|whatsapp\\s+(voice|video)?\\s*call|आने वाली कॉल|इनकमिंग कॉल).*"), "")
            .replace(Regex("(?i)\\s*\\((mobile|home|work|main|other)\\)$"), "")
            .trim()

        if (cleanName.isNotBlank() && !cleanName.equals("incoming call", ignoreCase = true) && !cleanName.equals("whatsapp", ignoreCase = true)) {
            // Check if cleanName itself contains a 10+ digit phone number
            val nameDigits = cleanName.replace(Regex("[^0-9]"), "")
            if (nameDigits.length >= 10) {
                val tail10 = nameDigits.takeLast(10)
                val matchedByNumInTitle = allContacts.firstOrNull { contact ->
                    val contactDigits = contact.phoneNumber.replace(Regex("[^0-9]"), "")
                    contactDigits.length >= 10 && contactDigits.takeLast(10) == tail10
                }
                return matchedByNumInTitle
            }

            val lowerName = cleanName.lowercase(Locale.ROOT)
            val exact = allContacts.firstOrNull {
                it.name.replace(Regex("[\\p{Cf}]"), "").trim().lowercase(Locale.ROOT) == lowerName
            }
            if (exact != null) return exact

            // Prefix/full token match if saved contact name matches
            val tokenMatch = allContacts.firstOrNull { contact ->
                val cLower = contact.name.replace(Regex("[\\p{Cf}]"), "").trim().lowercase(Locale.ROOT)
                cLower == lowerName || cLower.startsWith("$lowerName ") || lowerName.startsWith("$cLower ")
            }
            if (tokenMatch != null) return tokenMatch
        }

        return null
    }

    private fun loadAllContacts(): List<ContactInfo> {
        val contacts = mutableListOf<ContactInfo>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY
        )

        try {
            val cursor = context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
            )

            cursor?.use {
                val idIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val nameIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val keyIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY)

                val seenNumbers = mutableSetOf<String>()

                while (it.moveToNext()) {
                    val id = if (idIdx >= 0) it.getString(idIdx) ?: "" else ""
                    val name = if (nameIdx >= 0) it.getString(nameIdx) ?: "" else ""
                    val number = if (numIdx >= 0) it.getString(numIdx) ?: "" else ""
                    val lookupKey = if (keyIdx >= 0) it.getString(keyIdx) ?: "" else ""

                    val digitsOnly = number.replace(Regex("[^0-9]"), "")
                    val cleanNum = when {
                        digitsOnly.length == 10 -> "91$digitsOnly"
                        digitsOnly.length == 11 && digitsOnly.startsWith("0") -> "91${digitsOnly.substring(1)}"
                        else -> digitsOnly
                    }
                    if (name.isNotBlank() && cleanNum.isNotBlank() && !seenNumbers.contains(cleanNum)) {
                        seenNumbers.add(cleanNum)
                        contacts.add(ContactInfo(id = id, name = name, phoneNumber = cleanNum, lookupKey = lookupKey))
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error querying contacts: ${e.message}", e)
        }

        return contacts
    }

    private fun calculateSimilarity(s1: String, s2: String): Float {
        val longer = if (s1.length > s2.length) s1 else s2
        val shorter = if (s1.length > s2.length) s2 else s1
        if (longer.isEmpty()) return 1.0f

        val dist = levenshteinDistance(longer, shorter)
        return (longer.length - dist).toFloat() / longer.length.toFloat()
    }

    private fun levenshteinDistance(lhs: CharSequence, rhs: CharSequence): Int {
        var cost = IntArray(lhs.length + 1) { it }
        var newCost = IntArray(lhs.length + 1) { 0 }

        for (i in 1..rhs.length) {
            newCost[0] = i
            for (j in 1..lhs.length) {
                val match = if (lhs[j - 1] == rhs[i - 1]) 0 else 1
                val costReplace = cost[j - 1] + match
                val costInsert = cost[j] + 1
                val costDelete = newCost[j - 1] + 1
                newCost[j] = min(min(costInsert, costDelete), costReplace)
            }
            val swap = cost
            cost = newCost
            newCost = swap
        }
        return cost[lhs.length]
    }

    /**
     * Checks whether WhatsApp is installed on the device and the contact has a valid phone number.
     *
     * Note: Android's ContactsContract.Data sync table often leaves SIM/Google contacts unmerged
     * from WhatsApp RawContacts, which previously caused false negatives where valid WhatsApp
     * contacts were routed to SMS. When WhatsApp is installed on the device, we always prefer
     * WhatsApp first (and if a number truly isn't registered on WhatsApp, JarvisAccessibilityService
     * detects the dialog and immediately falls back to background SMS).
     */
    fun hasWhatsAppAccount(contact: ContactInfo): Boolean {
        if (!isWhatsAppInstalled()) return false
        val digits = contact.phoneNumber.replace(Regex("[^0-9]"), "")
        return digits.length >= 10
    }

    fun isWhatsAppInstalled(): Boolean {
        val pm = context.packageManager
        for (pkg in listOf("com.whatsapp", "com.whatsapp.w4b")) {
            try {
                pm.getPackageInfo(pkg, 0)
                return true
            } catch (_: Exception) {}
        }
        return false
    }
}
