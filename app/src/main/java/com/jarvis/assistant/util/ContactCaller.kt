package com.jarvis.assistant.util

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

/**
 * Lets JARVIS place phone calls by spoken contact name or raw phone number.
 */
object ContactCaller {

    data class Contact(val name: String, val number: String)

    sealed class CallResult {
        data class Success(val contact: Contact) : CallResult()
        data class NoMatch(val query: String) : CallResult()
        data class MultipleMatches(val query: String, val matches: List<Contact>) : CallResult()
        object MissingPermission : CallResult()
        object CallFailed : CallResult()
    }

    private fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun cleanQueryString(raw: String): String {
        var q = raw.trim().lowercase()
        val prefixes = listOf(
            "message ", "send message to ", "send whatsapp to ", "whatsapp ", "open contact ", "open ",
            "call ", "phone ", "dial ", "contact ", "to ", "my ", "please ", "karo ", "lagao ", "bhejo "
        )
        val suffixes = listOf(
            " ko message bhejo", " ko whatsapp karo", " ko call karo", " ko call lagao", " ko phone karo",
            " ko message karo", " ko message", " ko whatsapp", " ko call", " ko phone", " ke paas",
            " ko", " ji", " bhai", " bhaiya", " sir", " beta", " madam", " didi", " uncle", " aunty"
        )
        var changed = true
        while (changed) {
            changed = false
            for (prefix in prefixes) {
                if (q.startsWith(prefix)) {
                    q = q.removePrefix(prefix).trim()
                    changed = true
                }
            }
            for (suffix in suffixes) {
                if (q.endsWith(suffix)) {
                    q = q.removeSuffix(suffix).trim()
                    changed = true
                }
            }
        }
        return q
    }

    /**
     * Looks up contacts stored on the device via ContactResolver (exact, numbered variants,
     * nicknames, prefix/word, Hinglish phonetic, fuzzy, and active Memory Core rules).
     */
    fun findMatches(context: Context, spokenName: String): List<Contact> {
        if (!hasPermission(context, Manifest.permission.READ_CONTACTS)) return emptyList()

        val cleanQuery = cleanQueryString(spokenName)
        if (cleanQuery.isEmpty()) return emptyList()

        return when (val result = com.jarvis.assistant.automation.contacts.ContactResolver(context).resolveContact(cleanQuery)) {
            is com.jarvis.assistant.automation.contacts.ContactResolutionResult.SingleMatch ->
                listOf(Contact(result.contact.name, result.contact.phoneNumber))
            is com.jarvis.assistant.automation.contacts.ContactResolutionResult.MultipleMatches ->
                result.candidates.map { Contact(it.name, it.phoneNumber) }
            else -> emptyList()
        }
    }

    /**
     * Places a call to whichever saved contact best matches [spokenName].
     */
    fun callContact(context: Context, spokenName: String): CallResult {
        val rawInput = spokenName.trim()
        if (rawInput.isEmpty()) return CallResult.NoMatch(spokenName)

        val digitsOnly = rawInput.filter { it.isDigit() || it == '+' }
        if (digitsOnly.length >= 3 && rawInput.all { it.isDigit() || it == '+' || it == ' ' || it == '-' || it == '(' || it == ')' }) {
            val numericDigits = digitsOnly.filter { it.isDigit() }
            val isEmergency = numericDigits in setOf("100", "101", "102", "108", "112", "1091", "1098", "911", "999")
            if (!isEmergency && !hasPermission(context, Manifest.permission.CALL_PHONE)) {
                return CallResult.MissingPermission
            }
            return placeCall(context, Contact(rawInput, digitsOnly))
        }

        if (!hasPermission(context, Manifest.permission.READ_CONTACTS) ||
            !hasPermission(context, Manifest.permission.CALL_PHONE)
        ) {
            return CallResult.MissingPermission
        }

        val matches = findMatches(context, spokenName)
        if (matches.isEmpty()) {
            return CallResult.NoMatch(spokenName)
        }

        val distinctNames = matches.map { it.name.lowercase() }.distinct()
        if (distinctNames.size > 1) {
            return CallResult.MultipleMatches(spokenName, matches)
        }

        return placeCall(context, matches.first())
    }

    private fun placeCall(context: Context, target: Contact): CallResult {
        return try {
            val raw = target.number.trim()
            val dialNumber = if (raw.length == 12 && raw.startsWith("91") && raw.all { it.isDigit() }) {
                "+$raw"
            } else {
                raw
            }
            val digitsOnly = dialNumber.filter { it.isDigit() }
            val isEmergency = digitsOnly in setOf("100", "101", "102", "108", "112", "1091", "1098", "911", "999")
            val intentAction = if (isEmergency) Intent.ACTION_DIAL else Intent.ACTION_CALL
            val intent = Intent(intentAction, Uri.parse("tel:${Uri.encode(dialNumber)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val launched = ActivityLauncherHelper.startActivitySafely(context, intent)
            if (launched) {
                CallResult.Success(target.copy(number = dialNumber))
            } else {
                CallResult.CallFailed
            }
        } catch (e: Exception) {
            android.util.Log.e("ContactCaller", "Failed to place call to ${target.name}", e)
            CallResult.CallFailed
        }
    }
}
