package com.jarvis.assistant.automation.whatsapp

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.contacts.ContactInfo
import com.jarvis.assistant.automation.contacts.ContactResolutionResult
import com.jarvis.assistant.automation.contacts.ContactResolver
import com.jarvis.assistant.util.ActivityLauncherHelper
import java.net.URLEncoder

data class PendingWhatsAppDraft(
    val contactName: String,
    val phoneNumber: String?,
    val message: String,
    val timestamp: Long = System.currentTimeMillis()
)

class WhatsAppAssistant(
    private val context: Context,
    private val contactResolver: ContactResolver
) {
    companion object {
        private const val TAG = "WhatsAppAssistant"
        private const val WHATSAPP_PACKAGE = "com.whatsapp"
    }

    private var pendingDraft: PendingWhatsAppDraft? = null
    private var disambiguationCandidates: List<ContactInfo>? = null
    private var pendingDisambiguationMessage: String = ""

    private fun activeUserTitle(): String {
        return try {
            val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
            com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(prefs.personality, prefs.userName)
        } catch (_: Exception) {
            "Boss"
        }
    }

    fun hasPendingDraft(): Boolean = pendingDraft != null

    fun isAwaitingDisambiguation(): Boolean = !disambiguationCandidates.isNullOrEmpty()

    fun createDraft(targetContact: String, messageText: String): String {
        val cleanContact = targetContact.trim()
        val cleanMessage = messageText.trim()

        if (cleanContact.isBlank()) {
            return "Who would you like to message on WhatsApp, ${activeUserTitle()}?"
        }
        if (cleanMessage.isBlank()) {
            return "What message would you like to send to $cleanContact?"
        }

        val resolution = contactResolver.resolveContact(cleanContact)
        when (resolution) {
            is ContactResolutionResult.SingleMatch -> {
                disambiguationCandidates = null
                pendingDisambiguationMessage = ""
                val contact = resolution.contact
                val smartMsg = com.jarvis.assistant.util.SmartReplyFormatter.formatSmartReply(cleanMessage, contact.name)
                pendingDraft = PendingWhatsAppDraft(
                    contactName = contact.name,
                    phoneNumber = contact.phoneNumber,
                    message = smartMsg
                )
                return "Draft ready for ${contact.name}: \"$smartMsg\". Should I send it?"
            }
            is ContactResolutionResult.MultipleMatches -> {
                disambiguationCandidates = resolution.candidates
                pendingDisambiguationMessage = cleanMessage
                val names = resolution.candidates.take(3).joinToString(" or ") { it.name }
                return "Which $cleanContact? I found $names."
            }
            is ContactResolutionResult.NoMatch -> {
                disambiguationCandidates = null
                pendingDisambiguationMessage = ""
                val isPhoneNumber = cleanContact.replace(Regex("[^0-9+]"), "").length >= 7
                val phone = if (isPhoneNumber) cleanContact.replace(Regex("[^0-9+]"), "") else null
                val smartMsg = com.jarvis.assistant.util.SmartReplyFormatter.formatSmartReply(cleanMessage, cleanContact)
                pendingDraft = PendingWhatsAppDraft(
                    contactName = cleanContact,
                    phoneNumber = phone,
                    message = smartMsg
                )
                return "Draft ready for $cleanContact: \"$smartMsg\". Should I send it?"
            }
            is ContactResolutionResult.PermissionDenied -> {
                disambiguationCandidates = null
                pendingDisambiguationMessage = ""
                val smartMsg = com.jarvis.assistant.util.SmartReplyFormatter.formatSmartReply(cleanMessage, cleanContact)
                pendingDraft = PendingWhatsAppDraft(
                    contactName = cleanContact,
                    phoneNumber = null,
                    message = smartMsg
                )
                return "Draft ready for $cleanContact. Note: Contacts permission is needed for automatic phone resolution. Should I send it?"
            }
        }
    }

    fun handleDisambiguationChoice(userChoice: String, pendingMessage: String = ""): String {
        val candidates = disambiguationCandidates ?: return "No contact disambiguation in progress."
        val cleanChoice = userChoice.trim()
        val chosen = candidates.firstOrNull {
            it.name.equals(cleanChoice, ignoreCase = true)
        } ?: candidates.firstOrNull {
            cleanChoice.isNotBlank() && (
                it.name.contains(cleanChoice, ignoreCase = true) ||
                    cleanChoice.contains(it.name, ignoreCase = true)
            )
        }

        if (chosen == null) {
            val options = candidates.take(3).joinToString(" or ") { it.name }
            return "I couldn't tell which contact you meant. Please choose one of: $options."
        }

        val resolvedMsg = pendingMessage.ifBlank { pendingDisambiguationMessage }.trim()
        disambiguationCandidates = null
        pendingDisambiguationMessage = ""

        if (resolvedMsg.isBlank()) {
            return "Got it — ${chosen.name}. What message should I send?"
        }

        val formatted = com.jarvis.assistant.util.SmartReplyFormatter.formatSmartReply(resolvedMsg, chosen.name)
        pendingDraft = PendingWhatsAppDraft(
            contactName = chosen.name,
            phoneNumber = chosen.phoneNumber,
            message = formatted
        )
        return "Draft ready for ${chosen.name}: \"$formatted\". Should I send it?"
    }

    fun sendMessageDirectly(targetContact: String, messageText: String): String {
        val cleanContact = targetContact.trim()
        val cleanMessage = messageText.trim()
        if (cleanContact.isBlank()) return "Who would you like to message on WhatsApp, ${activeUserTitle()}?"
        if (cleanMessage.isBlank()) return "What message would you like to send to $cleanContact?"

        val draftResult = createDraft(cleanContact, cleanMessage)
        return if (hasPendingDraft()) {
            confirmAndSend()
        } else {
            draftResult
        }
    }

    fun confirmAndSend(): String {
        val draft = pendingDraft ?: return "There is no draft waiting to be sent."
        val message = draft.message
        val phone = draft.phoneNumber

        return try {
            val encodedMessage = URLEncoder.encode(message, "UTF-8")
            val rawDigits = phone?.replace(Regex("[^0-9]"), "") ?: ""
            val cleanPhone = when {
                rawDigits.length == 10 -> "91$rawDigits"
                rawDigits.length == 11 && rawDigits.startsWith("0") -> "91${rawDigits.substring(1)}"
                else -> rawDigits
            }

            val targetPkg = resolveWhatsAppPackage()

            val intent = if (cleanPhone.isNotBlank()) {
                Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=$cleanPhone&text=$encodedMessage")).apply {
                    setPackage(targetPkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, message)
                    setPackage(targetPkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }

            // Arm accessibility service BEFORE launching WhatsApp so it's ready to click immediately
            JarvisAccessibilityService.triggerWhatsAppSend(message)

            val launched = ActivityLauncherHelper.startActivitySafely(context, intent)
            if (!launched) {
                JarvisAccessibilityService.cancelWhatsAppTasks()
                pendingDraft = null
                return "Failed to open WhatsApp. Please ensure WhatsApp is installed."
            }

            val recipient = draft.contactName
            pendingDraft = null
            "Sending WhatsApp message to $recipient."
        } catch (e: Exception) {
            JarvisAccessibilityService.cancelWhatsAppTasks()
            Log.e(TAG, "Failed to send WhatsApp message: ${e.message}", e)
            pendingDraft = null
            "Failed to open WhatsApp. Please ensure WhatsApp is installed."
        }
    }

    private fun resolveWhatsAppPackage(): String {
        return when {
            isPackageInstalled(WHATSAPP_PACKAGE) -> WHATSAPP_PACKAGE
            isPackageInstalled("com.whatsapp.w4b") -> "com.whatsapp.w4b"
            else -> WHATSAPP_PACKAGE
        }
    }

    private fun isPackageInstalled(pkgName: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(pkgName, 0) != null
        } catch (_: Exception) {
            false
        }
    }

    fun cancelDraft(): String {
        return if (pendingDraft != null) {
            val name = pendingDraft?.contactName
            pendingDraft = null
            "Draft cancelled for $name. I did not send it."
        } else {
            "No active draft to cancel."
        }
    }

    fun makeCall(targetContact: String, isVideo: Boolean): String {
        val cleanContact = targetContact.trim()
        if (cleanContact.isBlank()) {
            return "Who would you like to call on WhatsApp?"
        }

        val resolution = contactResolver.resolveContact(cleanContact)
        val contact = when (resolution) {
            is ContactResolutionResult.SingleMatch -> resolution.contact
            is ContactResolutionResult.MultipleMatches -> {
                disambiguationCandidates = resolution.candidates
                val names = resolution.candidates.take(3).map { it.name }.joinToString(" and ")
                return "Which $cleanContact? I found $names."
            }
            else -> null
        }

        val callType = if (isVideo) "video call" else "voice call"

        if (contact == null || contact.phoneNumber.isBlank()) {
            return "I couldn't find a phone number for $cleanContact to initiate a WhatsApp $callType."
        }

        val rawDigits = contact.phoneNumber.replace(Regex("[^0-9]"), "")
        val cleanPhone = when {
            rawDigits.length == 10 -> "91$rawDigits"
            rawDigits.length == 11 && rawDigits.startsWith("0") -> "91${rawDigits.substring(1)}"
            else -> rawDigits
        }

        return try {
            val targetPkg = resolveWhatsAppPackage()
            // Arm accessibility service to click top action bar call icon & confirm prompt
            JarvisAccessibilityService.triggerWhatsAppCall(isVideo)

            val mimeType = if (isVideo) {
                "vnd.android.cursor.item/vnd.com.whatsapp.video.call"
            } else {
                "vnd.android.cursor.item/vnd.com.whatsapp.voip.call"
            }

            val callDataUri = getWhatsAppCallDataUri(contact.id, mimeType)
            val intent = if (callDataUri != null) {
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(callDataUri, mimeType)
                    setPackage(targetPkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=$cleanPhone")).apply {
                    setPackage(targetPkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }

            val launched = ActivityLauncherHelper.startActivitySafely(context, intent)
            if (launched) {
                "Starting WhatsApp $callType to ${contact.name}."
            } else {
                JarvisAccessibilityService.cancelWhatsAppTasks()
                "Could not open WhatsApp to start $callType."
            }
        } catch (e: Exception) {
            JarvisAccessibilityService.cancelWhatsAppTasks()
            Log.e(TAG, "Failed to start WhatsApp call: ${e.message}", e)
            "Could not initiate WhatsApp call."
        }
    }

    /**
     * Deletes the most recent message in a WhatsApp chat.
     * - If [targetContact] is given, opens that contact's chat first (via the WhatsApp
     *   deep link, same as sending a message) then arms the accessibility service to
     *   long-press the last bubble and pick the delete option.
     * - If [targetContact] is blank/null, it operates on whichever WhatsApp chat is
     *   already open on screen (e.g. right after sending a message and saying
     *   "delete that message").
     */
    fun deleteLastMessage(targetContact: String?, forEveryone: Boolean): String {
        val cleanContact = targetContact?.trim().orEmpty()
        val callType = if (forEveryone) "for everyone" else "for me"

        if (cleanContact.isBlank()) {
            return try {
                val targetPkg = resolveWhatsAppPackage()
                val launchIntent = context.packageManager.getLaunchIntentForPackage(targetPkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                } ?: return "Could not open WhatsApp to delete the message."

                // Arm accessibility BEFORE bringing WhatsApp to the foreground so it's
                // ready to act on whatever chat is currently visible.
                JarvisAccessibilityService.triggerWhatsAppDelete(forEveryone)
                val launched = ActivityLauncherHelper.startActivitySafely(context, launchIntent)
                if (launched) {
                    "Deleting the last message $callType."
                } else {
                    JarvisAccessibilityService.cancelWhatsAppTasks()
                    "Could not open WhatsApp to delete the message."
                }
            } catch (e: Exception) {
                JarvisAccessibilityService.cancelWhatsAppTasks()
                Log.e(TAG, "Failed to delete WhatsApp message: ${e.message}", e)
                "Could not open WhatsApp to delete the message."
            }
        }

        val resolution = contactResolver.resolveContact(cleanContact)
        val phoneCandidate = when (resolution) {
            is ContactResolutionResult.SingleMatch -> resolution.contact.phoneNumber
            is ContactResolutionResult.MultipleMatches -> {
                disambiguationCandidates = resolution.candidates
                val names = resolution.candidates.take(3).map { it.name }.joinToString(" and ")
                return "Which $cleanContact? I found $names."
            }
            else -> null
        }

        val rawDigits = (phoneCandidate ?: cleanContact).replace(Regex("[^0-9]"), "")
        if (rawDigits.isBlank()) {
            return "I couldn't find a phone number for $cleanContact to open that chat."
        }
        val cleanPhone = when {
            rawDigits.length == 10 -> "91$rawDigits"
            rawDigits.length == 11 && rawDigits.startsWith("0") -> "91${rawDigits.substring(1)}"
            else -> rawDigits
        }

        return try {
            val targetPkg = resolveWhatsAppPackage()
            JarvisAccessibilityService.triggerWhatsAppDelete(forEveryone)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=$cleanPhone")).apply {
                setPackage(targetPkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val launched = ActivityLauncherHelper.startActivitySafely(context, intent)
            if (launched) {
                "Deleting the last message $callType in the chat with $cleanContact."
            } else {
                JarvisAccessibilityService.cancelWhatsAppTasks()
                "Could not open the chat with $cleanContact to delete the message."
            }
        } catch (e: Exception) {
            JarvisAccessibilityService.cancelWhatsAppTasks()
            Log.e(TAG, "Failed to open chat to delete WhatsApp message: ${e.message}", e)
            "Could not open the chat with $cleanContact to delete the message."
        }
    }

    private fun getWhatsAppCallDataUri(contactId: String, mimeType: String): Uri? {
        return try {
            val cursor = context.contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.Data._ID),
                "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                arrayOf(contactId, mimeType),
                null
            )
            cursor?.use {
                if (it.moveToFirst()) {
                    val idIdx = it.getColumnIndex(ContactsContract.Data._ID)
                    if (idIdx >= 0) {
                        val rowId = it.getLong(idIdx)
                        return Uri.withAppendedPath(ContactsContract.Data.CONTENT_URI, rowId.toString())
                    }
                }
            }
            null
        } catch (e: Exception) {
            null
        }
    }
}
