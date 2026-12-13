package com.jarvis.assistant.ui.theme

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.webkit.WebView
import androidx.core.view.WindowCompat

/**
 * Standalone helper for the modular Liquid Glass UI theme.
 * Automatically synchronizes the phone's system Light / Dark mode with Android
 * system bars (status bar & navigation bar) and the HUD / Settings WebViews.
 *
 * To remove the Liquid Glass theme, simply remove calls to [LiquidGlassSystemUi]
 * and the <link>/<script> references in the HTML assets.
 */
object LiquidGlassSystemUi {

    fun isSystemInDarkMode(activity: Activity): Boolean {
        val nightModeFlags = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return nightModeFlags == Configuration.UI_MODE_NIGHT_YES
    }

    fun getSavedThemeMode(): String {
        return try {
            com.jarvis.assistant.JarvisApp.instance.preferences.themeMode
        } catch (_: Exception) {
            "system"
        }
    }

    fun isDarkThemeActive(activity: Activity): Boolean {
        return when (getSavedThemeMode()) {
            "dark" -> true
            "light" -> false
            else -> isSystemInDarkMode(activity)
        }
    }

    fun toggleTheme(activity: Activity, webView: WebView?): String {
        val currentlyDark = isDarkThemeActive(activity)
        val nextMode = if (currentlyDark) "light" else "dark"
        try {
            com.jarvis.assistant.JarvisApp.instance.preferences.themeMode = nextMode
        } catch (_: Exception) {
        }
        applySystemBarsAndWebViewTheme(activity, webView)
        return nextMode
    }

    fun setThemeMode(activity: Activity, webView: WebView?, mode: String): String {
        val cleanMode = when (mode.trim().lowercase()) {
            "light" -> "light"
            "dark" -> "dark"
            else -> "system"
        }
        try {
            com.jarvis.assistant.JarvisApp.instance.preferences.themeMode = cleanMode
        } catch (_: Exception) {
        }
        applySystemBarsAndWebViewTheme(activity, webView)
        return cleanMode
    }

    fun applySystemBarsAndWebViewTheme(activity: Activity, webView: WebView?) {
        val isDark = isDarkThemeActive(activity)
        val themePref = getSavedThemeMode()
        val bgColor = if (isDark) Color.parseColor("#0B0E14") else Color.parseColor("#FAF5F2")

        try {
            activity.window.statusBarColor = bgColor
            activity.window.navigationBarColor = bgColor
            activity.window.decorView.setBackgroundColor(bgColor)

            val insetsController = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            insetsController.isAppearanceLightStatusBars = !isDark
            insetsController.isAppearanceLightNavigationBars = !isDark
        } catch (_: Exception) {
        }

        webView?.let { wv ->
            wv.setBackgroundColor(bgColor)
            val scheme = if (isDark) "dark" else "light"
            wv.post {
                wv.evaluateJavascript(
                    "javascript:(function(){document.documentElement.setAttribute('data-theme','$scheme');document.documentElement.setAttribute('data-theme-mode','$themePref');if(window.setSystemColorScheme){window.setSystemColorScheme('$scheme','$themePref');}})();",
                    null
                )
            }
        }
    }
}
