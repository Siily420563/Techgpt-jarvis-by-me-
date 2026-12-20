package com.jarvis.assistant.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import java.net.URLEncoder
import java.util.Locale

/**
 * Lets JARVIS open any app installed on the device by spoken name,
 * e.g. "open YouTube", "open camera", "launch WhatsApp".
 *
 * Supports Dual Apps / Cloned Apps / Multi-user profiles (e.g. Samsung Dual Messenger,
 * Xiaomi Dual Apps, OnePlus Parallel Apps, Android Work Profile) by querying LauncherApps
 * across all active UserHandles.
 */
object AppLauncher {

    data class InstalledApp(
        val label: String,
        val packageName: String,
        val userHandle: UserHandle? = null,
        val componentName: ComponentName? = null,
        val isDualOrWorkProfile: Boolean = false
    )

    sealed class OpenAppResult {
        data class Success(val app: InstalledApp) : OpenAppResult()
        data class MultipleFound(val appName: String, val matches: List<InstalledApp>) : OpenAppResult()
        data class NotFound(val appName: String) : OpenAppResult()
        object Failure : OpenAppResult()
    }

    data class DeepLinkRoute(
        val appKey: String,
        val primaryUri: String,
        val fallbackWebUrl: String? = null,
        val fallbackPackage: String? = null,
        val requiresContactSelection: Boolean = false,
        val description: String = ""
    )

    private val ALLOWED_DEEP_LINK_SCHEMES = setOf("https", "http", "tg", "instagram", "whatsapp")
    private const val PKG_TELEGRAM = "org.telegram.messenger"
    private const val PKG_INSTAGRAM = "com.instagram.android"
    private const val PKG_WHATSAPP = "com.whatsapp"

    /**
     * Returns every user-launchable app across all user profiles (main user + dual app profiles).
     */
    fun getLaunchableApps(context: Context): List<InstalledApp> {
        val apps = mutableListOf<InstalledApp>()
        val pm = context.packageManager

        // 1. Query LauncherApps across all user profiles (handles Dual Apps / Cloned Apps / Work Profile)
        val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager

        if (launcherApps != null && userManager != null) {
            try {
                val profiles: List<UserHandle> = userManager.userProfiles ?: listOf(Process.myUserHandle())
                val myUser = Process.myUserHandle()
                for (profile in profiles) {
                    val isDualOrWork = profile != myUser
                    val activityList = launcherApps.getActivityList(null, profile)
                    for (item in activityList) {
                        val pkg = item.applicationInfo.packageName
                        val label = item.label.toString()
                        apps.add(
                            InstalledApp(
                                label = label,
                                packageName = pkg,
                                userHandle = profile,
                                componentName = item.componentName,
                                isDualOrWorkProfile = isDualOrWork
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("AppLauncher", "LauncherApps query failed", e)
            }
        }

        // 2. Fallback / supplement with PackageManager for current user if LauncherApps returned nothing
        if (apps.isEmpty()) {
            val intent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val resolveInfos = try {
                pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            } catch (e: Exception) {
                android.util.Log.e("AppLauncher", "queryIntentActivities failed", e)
                emptyList()
            }
            for (ri in resolveInfos) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (!ri.activityInfo.enabled) continue
                if (pm.getLaunchIntentForPackage(pkg) == null) continue
                val label = ri.loadLabel(pm).toString()
                val component = ComponentName(pkg, ri.activityInfo.name)
                apps.add(
                    InstalledApp(
                        label = label,
                        packageName = pkg,
                        userHandle = null,
                        componentName = component,
                        isDualOrWorkProfile = false
                    )
                )
            }
        }

        // De-duplicate by combination of package name and user profile
        return apps
            .distinctBy { Pair(it.packageName, it.userHandle) }
            .sortedWith(compareBy({ it.label.lowercase() }, { it.isDualOrWorkProfile }))
    }

    internal val SPOKEN_ALIASES: Map<String, List<String>> = mapOf(
        "google pay" to listOf("gpay", "google pay"),
        "gpay" to listOf("gpay", "google pay"),
        "phone pay" to listOf("phonepe"),
        "phonepay" to listOf("phonepe"),
        "pubg" to listOf("bgmi", "pubg mobile", "pubg"),
        "pubg mobile" to listOf("bgmi", "pubg mobile", "pubg"),
        "free fire" to listOf("free fire max", "free fire"),
        "ff" to listOf("free fire max", "free fire"),
        "insta" to listOf("instagram"),
        "whats app" to listOf("whatsapp"),
        "telegram" to listOf("telegram"),
        "tg" to listOf("telegram"),
        "tele" to listOf("telegram"),
        "snap chat" to listOf("snapchat"),
        "snap" to listOf("snapchat"),
        "fb" to listOf("facebook"),
        "yt" to listOf("youtube"),
        "photos" to listOf("photos", "google photos"),
        "google photos" to listOf("photos", "google photos"),
        "google photo" to listOf("photos", "google photos"),
        "photo" to listOf("photos", "google photos"),
        "play store" to listOf("play store", "google play store", "google play"),
        "google play" to listOf("play store", "google play store", "google play"),
        "google play store" to listOf("play store", "google play store", "google play")
    )

    /**
     * Pure-JVM helper resolving spoken aliases (e.g. "tg" -> ["telegram"]).
     */
    fun resolveAliasCandidates(spokenName: String): List<String> {
        val clean = spokenName.trim().lowercase(Locale.ROOT)
        return SPOKEN_ALIASES[clean].orEmpty()
    }

    private fun encodeQueryParam(value: String): String {
        return try {
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        } catch (_: Exception) {
            value
        }
    }

    /**
     * Resolves mainstream messaging/social deep links ONLY (WhatsApp, Telegram, Instagram).
     * Never hardcodes open-source or user-custom apps (those remain dynamically learned via memory).
     */
    fun resolveMainstreamDeepLink(
        targetOrQuery: String,
        message: String = "",
        preferAppHint: String = ""
    ): DeepLinkRoute? {
        val raw = targetOrQuery.trim()
        val lower = raw.lowercase(Locale.ROOT)
        val hintLower = preferAppHint.trim().lowercase(Locale.ROOT)
        val encodedMsg = message.trim().takeIf { it.isNotEmpty() }?.let(::encodeQueryParam)

        // 1. Direct mainstream deep-link / web URLs
        if (lower.startsWith("tg://")) {
            val domain = Regex("""(?i)[?&]domain=([a-zA-Z0-9_]+)""").find(raw)?.groupValues?.getOrNull(1)
            return DeepLinkRoute(
                appKey = "telegram",
                primaryUri = raw,
                fallbackWebUrl = domain?.let { "https://t.me/$it" },
                fallbackPackage = PKG_TELEGRAM,
                description = "Open Telegram deep link"
            )
        }
        val tMeMatch = Regex("""(?i)(?:https?://)?(?:www\.)?t\.me/([a-zA-Z0-9_]+)""").find(raw)
        if (tMeMatch != null) {
            val domain = tMeMatch.groupValues[1]
            return DeepLinkRoute(
                appKey = "telegram",
                primaryUri = "tg://resolve?domain=$domain",
                fallbackWebUrl = "https://t.me/$domain",
                fallbackPackage = PKG_TELEGRAM,
                description = "Open Telegram @$domain"
            )
        }
        if (lower.startsWith("instagram://")) {
            val user = Regex("""(?i)[?&]username=([a-zA-Z0-9._]+)""").find(raw)?.groupValues?.getOrNull(1)
            val isInbox = lower.contains("direct-inbox") || lower.contains("direct/inbox")
            return DeepLinkRoute(
                appKey = "instagram",
                primaryUri = raw,
                fallbackWebUrl = when {
                    user != null -> "https://instagram.com/$user"
                    isInbox -> "https://instagram.com/direct/inbox/"
                    else -> "https://instagram.com/"
                },
                fallbackPackage = PKG_INSTAGRAM,
                description = "Open Instagram deep link"
            )
        }
        val instaUrlMatch = Regex("""(?i)(?:https?://)?(?:www\.)?instagram\.com/([a-zA-Z0-9._/]+)""").find(raw)
        if (instaUrlMatch != null) {
            val path = instaUrlMatch.groupValues[1].trim('/')
            return if (path.startsWith("direct", ignoreCase = true)) {
                DeepLinkRoute(
                    appKey = "instagram",
                    primaryUri = "instagram://direct-inbox",
                    fallbackWebUrl = "https://instagram.com/direct/inbox/",
                    fallbackPackage = PKG_INSTAGRAM,
                    description = "Open Instagram Direct Inbox"
                )
            } else {
                val username = path.substringBefore('/').takeIf { it.isNotBlank() }
                if (username != null && username.lowercase(Locale.ROOT) !in setOf("p", "reel", "reels", "stories", "explore")) {
                    DeepLinkRoute(
                        appKey = "instagram",
                        primaryUri = "instagram://user?username=$username",
                        fallbackWebUrl = "https://instagram.com/$username",
                        fallbackPackage = PKG_INSTAGRAM,
                        description = "Open Instagram @$username"
                    )
                } else {
                    DeepLinkRoute(
                        appKey = "instagram",
                        primaryUri = "https://instagram.com/$path",
                        fallbackWebUrl = "https://instagram.com/$path",
                        fallbackPackage = PKG_INSTAGRAM,
                        description = "Open Instagram link"
                    )
                }
            }
        }
        val waUrlMatch = Regex("""(?i)(?:https?://)?wa\.me/(\d+)""").find(raw)
        if (waUrlMatch != null) {
            val digits = waUrlMatch.groupValues[1]
            val fullUrl = if (raw.startsWith("http", ignoreCase = true)) raw else {
                if (encodedMsg != null) "https://wa.me/$digits?text=$encodedMsg" else "https://wa.me/$digits"
            }
            return DeepLinkRoute(
                appKey = "whatsapp",
                primaryUri = fullUrl,
                fallbackWebUrl = fullUrl,
                fallbackPackage = PKG_WHATSAPP,
                description = "Open WhatsApp chat $digits"
            )
        }
        if (lower.startsWith("whatsapp://")) {
            return DeepLinkRoute(
                appKey = "whatsapp",
                primaryUri = raw,
                fallbackWebUrl = "https://wa.me/",
                fallbackPackage = PKG_WHATSAPP,
                description = "Open WhatsApp deep link"
            )
        }

        // 2. Natural-language / structured hint routing for Telegram
        val isTelegram = hintLower in setOf("telegram", "tg", "tele") ||
            Regex("""(?i)\b(telegram|tg|tele)\b""").containsMatchIn(raw)
        if (isTelegram) {
            val handleMatch = Regex("""@([a-zA-Z0-9_]{3,})""").find(raw)
            if (handleMatch != null) {
                val domain = handleMatch.groupValues[1]
                return DeepLinkRoute(
                    appKey = "telegram",
                    primaryUri = "tg://resolve?domain=$domain",
                    fallbackWebUrl = "https://t.me/$domain",
                    fallbackPackage = PKG_TELEGRAM,
                    description = "Open Telegram chat @$domain"
                )
            }
            val uri = if (encodedMsg != null) "tg://msg?text=$encodedMsg" else "tg://msg"
            return DeepLinkRoute(
                appKey = "telegram",
                primaryUri = uri,
                fallbackWebUrl = "https://t.me/",
                fallbackPackage = PKG_TELEGRAM,
                requiresContactSelection = true,
                description = if (encodedMsg != null) {
                    "Open Telegram chat picker with prefilled message"
                } else {
                    "Open Telegram chats"
                }
            )
        }

        // 3. Natural-language / structured hint routing for Instagram
        val isInstagram = hintLower in setOf("instagram", "insta", "ig") ||
            Regex("""(?i)\b(instagram|insta)\b""").containsMatchIn(raw)
        if (isInstagram) {
            val handleMatch = Regex("""@([a-zA-Z0-9._]{2,})""").find(raw)
            if (handleMatch != null) {
                val username = handleMatch.groupValues[1]
                return DeepLinkRoute(
                    appKey = "instagram",
                    primaryUri = "instagram://user?username=$username",
                    fallbackWebUrl = "https://instagram.com/$username",
                    fallbackPackage = PKG_INSTAGRAM,
                    description = "Open Instagram profile @$username"
                )
            }
            val wantsDirect = lower.contains("dm") || lower.contains("direct") ||
                lower.contains("inbox") || lower.contains("message") ||
                lower.contains("msg") || lower.contains("chat") ||
                lower.contains("bol de") || lower.contains("bhej") ||
                !message.isBlank()
            if (wantsDirect) {
                return DeepLinkRoute(
                    appKey = "instagram",
                    primaryUri = "instagram://direct-inbox",
                    fallbackWebUrl = "https://instagram.com/direct/inbox/",
                    fallbackPackage = PKG_INSTAGRAM,
                    requiresContactSelection = true,
                    description = "Open Instagram Direct Inbox"
                )
            }
            return null
        }

        // 4. WhatsApp numeric shortcut when explicitly hinted
        if (hintLower in setOf("whatsapp", "wa")) {
            val digits = raw.filter { it.isDigit() }
            if (digits.length >= 10) {
                val uri = if (encodedMsg != null) "https://wa.me/$digits?text=$encodedMsg" else "https://wa.me/$digits"
                return DeepLinkRoute(
                    appKey = "whatsapp",
                    primaryUri = uri,
                    fallbackWebUrl = uri,
                    fallbackPackage = PKG_WHATSAPP,
                    description = "Open WhatsApp chat $digits"
                )
            }
        }

        return null
    }

    /**
     * Opens a validated deep-link URI safely, falling back to [fallbackPackage] launch intent
     * and optionally [fallbackWebUrl] when the native app scheme is unavailable.
     */
    fun openDeepLink(
        context: Context,
        uri: String,
        fallbackPackage: String? = null,
        fallbackWebUrl: String? = null
    ): Boolean {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return false
        val scheme = trimmed.substringBefore(":", "").lowercase(Locale.ROOT)
        if (scheme !in ALLOWED_DEEP_LINK_SCHEMES) return false

        val primaryIntent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!fallbackPackage.isNullOrBlank() && scheme !in setOf("http", "https")) {
                setPackage(fallbackPackage)
            }
        }
        if (ActivityLauncherHelper.startActivitySafely(context, primaryIntent)) {
            return true
        }

        // Retry without explicit package restriction in case of alternate/official clone package
        if (!fallbackPackage.isNullOrBlank() && scheme !in setOf("http", "https")) {
            val unrestrictedIntent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (ActivityLauncherHelper.startActivitySafely(context, unrestrictedIntent)) {
                return true
            }
        }

        // Fallback to launching the target package directly
        if (!fallbackPackage.isNullOrBlank()) {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(fallbackPackage)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                if (ActivityLauncherHelper.startActivitySafely(context, launchIntent)) {
                    return true
                }
            }
        }

        // Final fallback to HTTPS web URL if provided
        if (!fallbackWebUrl.isNullOrBlank() && fallbackWebUrl != trimmed) {
            val webScheme = fallbackWebUrl.substringBefore(":", "").lowercase(Locale.ROOT)
            if (webScheme == "https" || webScheme == "http") {
                val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse(fallbackWebUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                return ActivityLauncherHelper.startActivitySafely(context, webIntent)
            }
        }

        return false
    }

    /**
     * Finds matching launchable apps for a spoken query.
     */
    fun findMatchingApps(context: Context, spokenName: String): List<InstalledApp> {
        val rawQuery = spokenName.trim().lowercase()
        if (rawQuery.isEmpty()) return emptyList()

        // Strip ordinal / index keywords like "1", "2", "first", "second", "1st", "2nd", "dual", "clone"
        val cleanQuery = rawQuery
            .replace(Regex("\\b(1|2|first|second|1st|2nd|dual|clone)\\b"), "")
            .trim()
            .ifEmpty { rawQuery }

        val apps = getLaunchableApps(context)

        SPOKEN_ALIASES[cleanQuery]?.let { candidates ->
            for (candidate in candidates) {
                val hit = apps.filter { it.label.lowercase() == candidate }
                if (hit.isNotEmpty()) return hit
            }
            for (candidate in candidates) {
                val hit = apps.filter { it.label.lowercase().contains(candidate) }
                if (hit.isNotEmpty()) return hit
            }
        }

        // Matching strategy
        val exactMatches = apps.filter { it.label.lowercase() == cleanQuery }
        if (exactMatches.isNotEmpty()) return exactMatches

        val startsWithMatches = apps.filter { it.label.lowercase().startsWith(cleanQuery) }
        if (startsWithMatches.isNotEmpty()) return startsWithMatches

        val containsMatches = apps.filter { it.label.lowercase().contains(cleanQuery) }
        if (containsMatches.isNotEmpty()) return containsMatches

        val pkgMatches = apps.filter { it.packageName.lowercase().contains(cleanQuery.replace(" ", "")) }
        if (pkgMatches.isNotEmpty()) return pkgMatches

        // Try rawQuery if cleanQuery didn't match
        if (cleanQuery != rawQuery) {
            val rawExact = apps.filter { it.label.lowercase() == rawQuery }
            if (rawExact.isNotEmpty()) return rawExact

            val rawContains = apps.filter { it.label.lowercase().contains(rawQuery) }
            if (rawContains.isNotEmpty()) return rawContains
        }

        return emptyList()
    }

    /**
     * Checks if dual app / app cloning is enabled specifically for [packageName] on this device.
     */
    fun isDualAppEnabled(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val pkgLower = packageName.lowercase()

        try {
            val cr = context.contentResolver
            val settingKeys = listOf(
                "double_app_start_list",
                "clone_app_list",
                "app_clone_list",
                "multi_app_installed_list",
                "dual_app_official_list",
                "clone_apps"
            )
            for (key in settingKeys) {
                val v1 = android.provider.Settings.Secure.getString(cr, key)
                if (!v1.isNullOrEmpty() && v1.lowercase().contains(pkgLower)) return true

                val v2 = android.provider.Settings.System.getString(cr, key)
                if (!v2.isNullOrEmpty() && v2.lowercase().contains(pkgLower)) return true

                val v3 = android.provider.Settings.Global.getString(cr, key)
                if (!v3.isNullOrEmpty() && v3.lowercase().contains(pkgLower)) return true
            }
        } catch (e: Exception) {
            // ignore
        }

        return false
    }

    /**
     * Attempts to open an app based on [spokenName] and optional [appNumber] (1 or 2).
     */
    fun openAppResult(context: Context, spokenName: String, appNumber: Int? = null): OpenAppResult {
        val matches = findMatchingApps(context, spokenName)
        if (matches.isEmpty()) return OpenAppResult.NotFound(spokenName)

        var targetIndex: Int? = appNumber?.let { it - 1 }
        if (targetIndex == null) {
            val rawLower = spokenName.lowercase()
            if (rawLower.contains(Regex("\\b(2|2nd|second|dual)\\b"))) {
                targetIndex = 1
            } else if (rawLower.contains(Regex("\\b(1|1st|first)\\b"))) {
                targetIndex = 0
            }
        }

        val isDual = matches.size >= 2 || isDualAppEnabled(context, matches[0].packageName)

        if (!isDual) {
            val success = launchInstalledApp(context, matches[0], 1)
            return if (success) OpenAppResult.Success(matches[0]) else OpenAppResult.Failure
        }

        if (targetIndex != null && targetIndex in matches.indices) {
            val targetNum = targetIndex + 1
            val selectedApp = matches[targetIndex]
            val success = launchInstalledApp(context, selectedApp, targetNum)
            return if (success) OpenAppResult.Success(selectedApp) else OpenAppResult.Failure
        }

        if (targetIndex != null && matches.size == 1) {
            val targetNum = targetIndex + 1
            val success = launchInstalledApp(context, matches[0], targetNum)
            return if (success) OpenAppResult.Success(matches[0]) else OpenAppResult.Failure
        }

        val displayMatches = if (matches.size >= 2) matches else listOf(
            matches[0],
            matches[0].copy(label = "${matches[0].label} 2", isDualOrWorkProfile = true)
        )
        return OpenAppResult.MultipleFound(spokenName, displayMatches)
    }

    fun openApp(context: Context, spokenName: String): InstalledApp? {
        return when (val res = openAppResult(context, spokenName, null)) {
            is OpenAppResult.Success -> res.app
            is OpenAppResult.MultipleFound -> {
                if (launchInstalledApp(context, res.matches[0], 1)) res.matches[0] else null
            }
            else -> null
        }
    }

    fun launchApp(context: Context, appName: String, appNumber: Int? = null): Boolean {
        return when (openAppResult(context, appName, appNumber)) {
            is OpenAppResult.Success -> true
            is OpenAppResult.MultipleFound -> false
            else -> false
        }
    }

    fun launchInstalledApp(context: Context, app: InstalledApp, appNumber: Int = 1): Boolean {
        return try {
            val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
            val profiles = try { userManager?.userProfiles ?: emptyList() } catch (e: Exception) { emptyList() }
            val secondaryProfile = profiles.firstOrNull { it != Process.myUserHandle() }

            if (appNumber == 2 && launcherApps != null && secondaryProfile != null && app.componentName != null) {
                launcherApps.startMainActivity(app.componentName, secondaryProfile, null, null)
                return true
            }

            val launchIntent = context.packageManager.getLaunchIntentForPackage(app.packageName)
                ?: return false

            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

            if (appNumber == 2) {
                launchIntent.putExtra("multi_user_id", 999)
                launchIntent.putExtra("userId", 999)
                launchIntent.putExtra("clone_id", 1)
                launchIntent.putExtra("is_clone_app", true)
                launchIntent.putExtra("is_clone", true)
                launchIntent.putExtra("clone_app", true)
                launchIntent.putExtra("vivo_clone_id", 1)
                launchIntent.putExtra("android.intent.extra.USER_HANDLE", 95)
            } else {
                launchIntent.putExtra("multi_user_id", 0)
                launchIntent.putExtra("userId", 0)
                launchIntent.putExtra("clone_id", 0)
                launchIntent.putExtra("is_clone_app", false)
                launchIntent.putExtra("is_clone", false)
                launchIntent.putExtra("clone_app", false)
                launchIntent.putExtra("vivo_clone_id", 0)
                launchIntent.putExtra("android.intent.extra.USER_HANDLE", 0)
            }

            val launched = ActivityLauncherHelper.startActivitySafely(context, launchIntent)
            if (launched) {
                return true
            }
            if (launcherApps != null && app.userHandle != null && app.componentName != null) {
                val targetUser = if (appNumber == 2 && secondaryProfile != null) secondaryProfile else app.userHandle
                try {
                    launcherApps.startMainActivity(app.componentName, targetUser, null, null)
                    true
                } catch (e: Exception) {
                    false
                }
            } else {
                false
            }
        } catch (e: Exception) {
            android.util.Log.e("AppLauncher", "Failed to launch ${app.packageName} (${app.userHandle})", e)
            false
        }
    }

    fun isAppInstalled(context: Context, spokenName: String): Boolean {
        return findMatchingApps(context, spokenName).isNotEmpty()
    }
}
