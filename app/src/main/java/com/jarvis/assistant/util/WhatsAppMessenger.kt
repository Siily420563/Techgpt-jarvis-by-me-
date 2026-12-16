package com.jarvis.assistant.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService

/**
 * Automates sending WhatsApp messages and placing WhatsApp voice/video calls hands-free,
 * including dual app (cloned WhatsApp) selection and call confirmation.
 */
object WhatsAppMessenger {

    sealed class SendResult {
        data class Success(val contactName: String, val phoneNumber: String, val appName: String) : SendResult()
        data class RequiresConfirmation(val contactName: String, val phoneNumber: String, val message: String) : SendResult()
        data class MultipleAppsFound(val contactName: String, val count: Int) : SendResult()
        data class ContactNotFound(val name: String) : SendResult()
        data class MultipleContactsFound(val name: String, val matches: List<String>) : SendResult()
        object MissingPermission : SendResult()
        data class Error(val reason: String) : SendResult()
    }

    sealed class CallResult {
        data class Success(val contactName: String, val callType: String, val appName: String) : CallResult()
        data class RequiresConfirmation(val contactName: String, val callType: String) : CallResult()
        data class MultipleAppsFound(val contactName: String, val count: Int) : CallResult()
        data class ContactNotFound(val name: String) : CallResult()
        data class MultipleContactsFound(val name: String, val matches: List<String>) : CallResult()
        object MissingPermission : CallResult()
        data class Error(val reason: String) : CallResult()
    }

    /**
     * Attempts to send a WhatsApp message to [recipientName].
     */
    fun sendMessage(
        context: Context,
        recipientName: String,
        message: String,
        appNumber: Int? = null,
        confirmed: Boolean = false,
        explicitPhoneNumber: String? = null
    ): SendResult {
        var resolvedName = recipientName.trim()
        var rawNumber = explicitPhoneNumber?.filter { it.isDigit() || it == '+' }.orEmpty()

        // 1. Resolve contact if explicitPhoneNumber wasn't provided
        if (rawNumber.isEmpty()) {
            val matches = ContactCaller.findMatches(context, recipientName)
            if (matches.isEmpty()) {
                return SendResult.ContactNotFound(recipientName)
            }
            if (matches.size > 1) {
                val distinctEntries = matches.map {
                    "${it.name.lowercase().trim()}:${it.number.filter { ch -> ch.isDigit() }.takeLast(10)}"
                }.distinct()
                if (distinctEntries.size > 1) {
                    return SendResult.MultipleContactsFound(recipientName, matches.map { "${it.name} (${it.number})" })
                }
            }
            val targetContact = matches.first()
            resolvedName = targetContact.name
            rawNumber = targetContact.number.filter { it.isDigit() || it == '+' }
        }

        var phoneDigits = rawNumber.filter { it.isDigit() }

        if (phoneDigits.isEmpty()) {
            return SendResult.Error("No valid phone number digits for $resolvedName.")
        }

        if (phoneDigits.length == 10) {
            phoneDigits = "91$phoneDigits"
        } else if (phoneDigits.startsWith("0") && phoneDigits.length == 11) {
            phoneDigits = "91" + phoneDigits.substring(1)
        }

        // Format message using SmartReplyFormatter so 3rd-person commands ("bol de ki I will talk to him later")
        // are always cleaned into natural 1st-person Hinglish before sending
        val cleanMessage = SmartReplyFormatter.formatSmartReply(
            rawInput = message,
            recipientName = resolvedName,
            defaultFallback = message.trim()
        )

        // 2. Contact Identity Confirmation Step
        if (!confirmed) {
            return SendResult.RequiresConfirmation(resolvedName, phoneDigits, cleanMessage)
        }

        // 3. Try 100% silent background reply via active WhatsApp notification RemoteInput if available
        val sentSilentlyInBg = try {
            com.jarvis.assistant.automation.notification.JarvisNotificationManager
                .getInstance(context)
                .sendDirectSilentReplyIfAvailable(resolvedName, "whatsapp", cleanMessage)
        } catch (_: Exception) {
            false
        }
        if (sentSilentlyInBg) {
            return SendResult.Success(resolvedName, phoneDigits, "WhatsApp (Background)")
        }

        // 4. Check WhatsApp installation & dual app availability; fallback to background SMS if WhatsApp is not installed
        val appMatches = AppLauncher.findMatchingApps(context, "WhatsApp")
        if (appMatches.isEmpty()) {
            return try {
                val fallbackContact = com.jarvis.assistant.automation.contacts.ContactInfo(
                    id = "",
                    name = resolvedName,
                    phoneNumber = phoneDigits
                )
                com.jarvis.assistant.JarvisApp.instance.callManager.sendSmsMessage(
                    contact = fallbackContact,
                    message = cleanMessage,
                    autoFallbackFromWhatsApp = true
                )
                SendResult.Success(resolvedName, phoneDigits, "SMS (Background Fallback)")
            } catch (e: Exception) {
                SendResult.Error("WhatsApp is not installed and SMS fallback failed: ${e.message}")
            }
        }
        val isDual = appMatches.size >= 2 || (appMatches.isNotEmpty() && AppLauncher.isDualAppEnabled(context, appMatches[0].packageName))

        if (isDual && appNumber == null && explicitPhoneNumber == null) {
            return SendResult.MultipleAppsFound(resolvedName, if (appMatches.size >= 2) appMatches.size else 2)
        }

        // 5. Construct WhatsApp deep-link URL & arm fallback to background SMS if number is not on WhatsApp
        val encodedMessage = Uri.encode(cleanMessage)
        val deepLinkUrl = "https://api.whatsapp.com/send?phone=$phoneDigits&text=$encodedMessage"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLinkUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val targetIndex = (appNumber ?: 1) - 1
        val targetApp = if (appMatches.isNotEmpty() && targetIndex in appMatches.indices) {
            appMatches[targetIndex]
        } else {
            appMatches.firstOrNull()
        }

        val chosenPackage = targetApp?.packageName ?: if (appNumber == 2) "com.whatsapp.w4b" else "com.whatsapp"
        intent.setPackage(chosenPackage)

        if ((appNumber ?: 1) == 2 || (targetApp != null && targetApp.isDualOrWorkProfile)) {
            intent.putExtra("multi_user_id", 999)
            intent.putExtra("userId", 999)
            intent.putExtra("clone_id", 1)
            intent.putExtra("vivo_clone_id", 1)
            intent.putExtra("is_clone_app", true)
            intent.putExtra("is_clone", true)
            intent.putExtra("clone_app", true)
        }

        JarvisAccessibilityService.setWhatsAppFallbackToSms(
            contactName = resolvedName,
            phoneNumber = phoneDigits,
            message = cleanMessage
        ) {
            val fallbackContact = com.jarvis.assistant.automation.contacts.ContactInfo(
                id = "",
                name = resolvedName,
                phoneNumber = phoneDigits
            )
            com.jarvis.assistant.JarvisApp.instance.callManager.sendSmsMessage(
                contact = fallbackContact,
                message = cleanMessage,
                autoFallbackFromWhatsApp = true
            )
        }

        return try {
            val a11yReady = JarvisAccessibilityService.isRunning()
            if (a11yReady) {
                JarvisAccessibilityService.triggerWhatsAppSend(cleanMessage)
            }
            var launched = ActivityLauncherHelper.startActivitySafely(context, intent)
            if (!launched) {
                val fallbackIntent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLinkUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                launched = ActivityLauncherHelper.startActivitySafely(context, fallbackIntent)
            }
            if (!launched) {
                JarvisAccessibilityService.cancelWhatsAppTasks()
                return SendResult.Error("Could not launch WhatsApp. Please ensure WhatsApp is installed.")
            }
            if (!a11yReady) {
                JarvisAccessibilityService.clearWhatsAppFallbackToSms()
                return SendResult.Error("Opened WhatsApp chat draft for $resolvedName, but Accessibility Service is disabled so I cannot auto-tap Send.")
            }
            val targetAppName = targetApp?.label ?: if (chosenPackage.contains("w4b")) "WhatsApp Business" else "WhatsApp"
            SendResult.Success(resolvedName, phoneDigits, targetAppName)
        } catch (e: Exception) {
            JarvisAccessibilityService.cancelWhatsAppTasks()
            SendResult.Error("Could not launch WhatsApp: ${e.message ?: "unknown error"}")
        }
    }

    /**
     * Attempts to place a WhatsApp Voice or Video Call to [recipientName].
     * If [confirmed] is false, requires user confirmation.
     */
    fun placeCall(
        context: Context,
        recipientName: String,
        callType: String = "voice", // "voice" or "video"
        appNumber: Int? = null,
        confirmed: Boolean = false
    ): CallResult {
        // 1. Resolve contact
        val matches = ContactCaller.findMatches(context, recipientName)
        if (matches.isEmpty()) {
            return CallResult.ContactNotFound(recipientName)
        }
        if (matches.size > 1) {
            val distinctEntries = matches.map {
                "${it.name.lowercase().trim()}:${it.number.filter { ch -> ch.isDigit() }.takeLast(10)}"
            }.distinct()
            if (distinctEntries.size > 1) {
                return CallResult.MultipleContactsFound(recipientName, matches.map { "${it.name} (${it.number})" })
            }
        }

        val targetContact = matches.first()
        val rawNumber = targetContact.number.filter { it.isDigit() || it == '+' }
        var phoneDigits = rawNumber.filter { it.isDigit() }

        if (phoneDigits.isEmpty()) {
            return CallResult.Error("No valid phone number digits for ${targetContact.name}.")
        }

        if (phoneDigits.length == 10) {
            phoneDigits = "91$phoneDigits"
        } else if (phoneDigits.startsWith("0") && phoneDigits.length == 11) {
            phoneDigits = "91" + phoneDigits.substring(1)
        }

        // 2. Check WhatsApp dual app availability
        val appMatches = AppLauncher.findMatchingApps(context, "WhatsApp")
        val isDual = appMatches.size >= 2 || (appMatches.isNotEmpty() && AppLauncher.isDualAppEnabled(context, appMatches[0].packageName))

        if (isDual && appNumber == null) {
            return CallResult.MultipleAppsFound(targetContact.name, if (appMatches.size >= 2) appMatches.size else 2)
        }

        // 3. Confirmation Step
        val normalizedType = if (callType.lowercase().contains("video")) "video" else "voice"
        if (!confirmed) {
            return CallResult.RequiresConfirmation(targetContact.name, normalizedType)
        }

        val targetIndex = (appNumber ?: 1) - 1
        val targetApp = if (appMatches.isNotEmpty() && targetIndex in appMatches.indices) {
            appMatches[targetIndex]
        } else {
            appMatches.firstOrNull()
        }

        val chosenPackage = targetApp?.packageName ?: if (appNumber == 2) "com.whatsapp.w4b" else "com.whatsapp"
        val targetAppName = targetApp?.label ?: if (chosenPackage.contains("w4b")) "WhatsApp Business" else "WhatsApp"

        // Reliable User Confirmed Architecture: Chat Deep-Link + Accessibility Auto-Tap Voice/Video Call Icon
        // This avoids deprecated / non-functional ContactsContract.Data sync adapter issues on Android 11+
        val deepLinkUrl = "https://api.whatsapp.com/send?phone=$phoneDigits"
        val callIntent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLinkUrl)).apply {
            setPackage(chosenPackage)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        if ((appNumber ?: 1) == 2 || (targetApp != null && targetApp.isDualOrWorkProfile)) {
            callIntent.putExtra("multi_user_id", 999)
            callIntent.putExtra("userId", 999)
            callIntent.putExtra("clone_id", 1)
            callIntent.putExtra("vivo_clone_id", 1)
            callIntent.putExtra("is_clone_app", true)
            callIntent.putExtra("is_clone", true)
            callIntent.putExtra("clone_app", true)
        }

        return try {
            val a11yService = JarvisAccessibilityService.instance
            a11yService?.scheduleWhatsAppCallAutoTap(normalizedType)

            var launched = ActivityLauncherHelper.startActivitySafely(context, callIntent)
            if (!launched) {
                val genericIntent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLinkUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                launched = ActivityLauncherHelper.startActivitySafely(context, genericIntent)
            }

            if (!launched) {
                JarvisAccessibilityService.cancelWhatsAppTasks()
                return CallResult.Error("Could not launch WhatsApp to start $normalizedType call to ${targetContact.name}.")
            }

            if (a11yService == null) {
                return CallResult.Error("Opened WhatsApp chat for ${targetContact.name}, but Accessibility Service is disabled so I cannot auto-tap the $normalizedType call button.")
            }

            a11yService.scheduleWhatsAppCallAutoTap(normalizedType)
            CallResult.Success(targetContact.name, normalizedType, targetAppName)
        } catch (e: Exception) {
            JarvisAccessibilityService.cancelWhatsAppTasks()
            CallResult.Error("Could not connect WhatsApp $normalizedType call to ${targetContact.name}.")
        }
    }

    private fun findWhatsAppContactDataId(context: Context, phoneDigits: String, mimeType: String): Long? {
        val resolver = context.contentResolver
        val projection = arrayOf(ContactsContract.Data._ID, ContactsContract.Data.DATA1)
        val selection = "${ContactsContract.Data.MIMETYPE} = ?"
        val selectionArgs = arrayOf(mimeType)

        return try {
            resolver.query(
                ContactsContract.Data.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                null
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(ContactsContract.Data._ID)
                val data1Idx = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA1)
                val last10 = if (phoneDigits.length >= 10) phoneDigits.takeLast(10) else phoneDigits
                while (cursor.moveToNext()) {
                    val data1 = cursor.getString(data1Idx) ?: continue
                    val cleanData1 = data1.filter { it.isDigit() }
                    if (cleanData1.contains(last10)) {
                        return cursor.getLong(idIdx)
                    }
                }
                null
            }
        } catch (e: Exception) {
            null
        }
    }
}
