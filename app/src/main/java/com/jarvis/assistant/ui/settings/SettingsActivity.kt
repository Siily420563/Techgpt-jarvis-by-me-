package com.jarvis.assistant.ui.settings

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.databinding.ActivitySettingsBinding
import com.jarvis.assistant.ui.memory.MemoryActivity
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val preferences by lazy { JarvisApp.instance.preferences }
    private val youTubePrefs by lazy { JarvisApp.instance.youTubePreferences }
    private val youTubeManager by lazy { JarvisApp.instance.youTubeAutomationManager }
    private val memoryRepo by lazy { JarvisApp.instance.memoryRepository }
    private val memoryManager by lazy { JarvisApp.instance.memoryManager }
    private val sessionBridgeManager by lazy { JarvisApp.instance.sessionBridgeManager }

    private var isWebPageLoaded = false

    private val requestMicLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        updatePermissionsInWeb()
    }

    private val requestNotificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        updatePermissionsInWeb()
    }

    private val requestContactsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        updatePermissionsInWeb()
    }

    private val requestCallPermsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        JarvisApp.instance.callManager.refreshTelephonyListener()
        updatePermissionsInWeb()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                finish()
            }
        })

        setupWebView()
    }

    override fun onResume() {
        super.onResume()
        com.jarvis.assistant.ui.theme.LiquidGlassSystemUi.applySystemBarsAndWebViewTheme(this, binding.webViewSettings)
        if (isWebPageLoaded) {
            val quoted = JSONObject.quote(getInitialSettingsJson())
            binding.webViewSettings.evaluateJavascript("if(window.initSettings) { window.initSettings($quoted); }", null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val webView = binding.webViewSettings
        com.jarvis.assistant.ui.theme.LiquidGlassSystemUi.applySystemBarsAndWebViewTheme(this, webView)
        webView.setLayerType(WebView.LAYER_TYPE_HARDWARE, null)

        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false
        settings.safeBrowsingEnabled = false
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.cacheMode = WebSettings.LOAD_NO_CACHE

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.webChromeClient = WebChromeClient()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                isWebPageLoaded = false
                android.util.Log.w("SettingsActivity", "WebView render process exited cleanly (crashed=${detail?.didCrash()})")
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isWebPageLoaded = true
                com.jarvis.assistant.ui.theme.LiquidGlassSystemUi.applySystemBarsAndWebViewTheme(this@SettingsActivity, webView)
                val quoted = JSONObject.quote(getInitialSettingsJson())
                webView.evaluateJavascript("if(window.initSettings) { window.initSettings($quoted); }", null)
            }
        }

        webView.addJavascriptInterface(SettingsWebBridge(), "JarvisSettingsBridge")
        JarvisApp.ensureWebViewCacheDirs(this)
        webView.loadUrl("https://appassets.androidplatform.net/assets/settings/settings.html")
    }

    private fun getPermissionsJsonObject(): JSONObject {
        return JSONObject().apply {
            put("mic", PermissionHelper.hasRecordAudioPermission(this@SettingsActivity))
            put("notification", PermissionHelper.hasNotificationPermission(this@SettingsActivity))
            put("battery", PermissionHelper.hasBatteryOptimizationPermission(this@SettingsActivity))
            put("contacts", PermissionHelper.hasContactsPermission(this@SettingsActivity))
            put("call", PermissionHelper.hasCallManagementPermissions(this@SettingsActivity))
            put("settings", PermissionHelper.hasWriteSettingsPermission(this@SettingsActivity))
            put("accessibility", PermissionHelper.isAccessibilityServiceEnabled(this@SettingsActivity))
            put("notificationListener", PermissionHelper.isNotificationListenerEnabled(this@SettingsActivity))
        }
    }

    private fun getInitialSettingsJson(): String {
        val root = JSONObject().apply {
            put("apiKey", preferences.apiKey)
            put("model", preferences.aiModel)
            put("customGatewayUrl", preferences.customGatewayUrl)
            put("lastVerifiedModel", GeminiConstants.shortModelId(preferences.lastVerifiedModel))
            put("lastPingMs", preferences.lastPingMs)
            put("discoveredLiveModels", JSONArray().apply {
                preferences.getDiscoveredLiveModels().forEach { put(GeminiConstants.shortModelId(it)) }
            })
            put("discoveredDeepBrainModels", JSONArray().apply {
                preferences.getDiscoveredDeepBrainModels().forEach { put(GeminiConstants.shortModelId(it)) }
            })
            put("voice", preferences.voice)
            put("personality", preferences.personality)
            put("userName", preferences.userName)
            put("userLocation", preferences.userLocation)
            put("themeMode", preferences.themeMode)
            put("callManagementEnabled", preferences.isCallManagementEnabled)
            put("notificationVerbalEnabled", preferences.isNotificationVerbalEnabled)
            put("dailyBriefingEnabled", preferences.isDailyBriefingEnabled)
            put("proactiveFollowUpEnabled", preferences.isProactiveFollowUpEnabled)
            put("proactiveScreenVisionEnabled", preferences.isProactiveScreenVisionEnabled)
            put("quietHoursEnabled", preferences.isQuietHoursEnabled)
            put("autoMemoryLearningEnabled", preferences.isAutoMemoryLearningEnabled)
            put("multiAgentStatus", "ACTIVE • Orchestrator + 5 Workers")
            put("youtubeEnabled", youTubePrefs.isYouTubeEnabled)
            put("youtubeApiKey", youTubePrefs.youtubeApiKey)
            put("permissions", getPermissionsJsonObject())
        }
        return root.toString()
    }

    private fun updatePermissionsInWeb() {
        val quoted = JSONObject.quote(getPermissionsJsonObject().toString())
        binding.webViewSettings.post {
            binding.webViewSettings.evaluateJavascript("if(window.updatePermissions) { window.updatePermissions($quoted); }", null)
        }
    }

    private fun handleRequestPermission(type: String) {
        when (type.lowercase()) {
            "mic" -> {
                if (PermissionHelper.hasRecordAudioPermission(this)) {
                    Toast.makeText(this, "Microphone access is already allowed", Toast.LENGTH_SHORT).show()
                } else {
                    requestMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
            "notification", "notifications" -> {
                if (PermissionHelper.hasNotificationPermission(this)) {
                    Toast.makeText(this, "Notification service is already allowed", Toast.LENGTH_SHORT).show()
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        requestNotificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        Toast.makeText(this, "Notifications are automatically granted on this device", Toast.LENGTH_SHORT).show()
                        updatePermissionsInWeb()
                    }
                }
            }
            "battery" -> {
                if (PermissionHelper.hasBatteryOptimizationPermission(this)) {
                    Toast.makeText(this, "Unrestricted battery access is already allowed", Toast.LENGTH_SHORT).show()
                } else {
                    PermissionHelper.requestBatteryOptimization(this)
                }
            }
            "contacts" -> {
                if (PermissionHelper.hasContactsPermission(this)) {
                    Toast.makeText(this, "Contacts access is already allowed", Toast.LENGTH_SHORT).show()
                } else {
                    requestContactsLauncher.launch(Manifest.permission.READ_CONTACTS)
                }
            }
            "call", "phone" -> {
                if (PermissionHelper.hasCallManagementPermissions(this)) {
                    Toast.makeText(this, "Phone & Call Control permissions are already allowed", Toast.LENGTH_SHORT).show()
                } else {
                    requestCallPermsLauncher.launch(PermissionHelper.getCallManagementPermissionsArray())
                }
            }
            "settings", "writesettings" -> {
                if (PermissionHelper.hasWriteSettingsPermission(this)) {
                    Toast.makeText(this, "System Settings permission is already allowed", Toast.LENGTH_SHORT).show()
                } else {
                    PermissionHelper.requestWriteSettings(this)
                }
            }
            "accessibility" -> {
                if (PermissionHelper.isAccessibilityServiceEnabled(this)) {
                    Toast.makeText(this, "Accessibility automation is active", Toast.LENGTH_SHORT).show()
                } else {
                    PermissionHelper.openAccessibilitySettings(this)
                }
            }
            "notificationlistener", "notification_listener" -> {
                if (PermissionHelper.isNotificationListenerEnabled(this)) {
                    Toast.makeText(this, "Notification reader & voice reply access is active", Toast.LENGTH_SHORT).show()
                } else {
                    PermissionHelper.openNotificationListenerSettings(this)
                }
            }
        }
    }

    private fun handleRequestAllPermissions() {
        val missingRuntime = PermissionHelper.getMissingRuntimePermissions(this)
        if (missingRuntime.isNotEmpty()) {
            requestCallPermsLauncher.launch(missingRuntime)
            return
        }
        if (!PermissionHelper.hasBatteryOptimizationPermission(this)) {
            PermissionHelper.requestBatteryOptimization(this)
            return
        }
        if (!PermissionHelper.hasWriteSettingsPermission(this)) {
            PermissionHelper.requestWriteSettings(this)
            return
        }
        if (!PermissionHelper.isAccessibilityServiceEnabled(this)) {
            PermissionHelper.openAccessibilitySettings(this)
            return
        }
        if (!PermissionHelper.isNotificationListenerEnabled(this)) {
            PermissionHelper.openNotificationListenerSettings(this)
            return
        }
        Toast.makeText(this, "All permissions are already granted", Toast.LENGTH_SHORT).show()
        updatePermissionsInWeb()
    }

    private fun getClipboardText(): String {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip
        return if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).text?.toString()?.trim() ?: ""
        } else {
            ""
        }
    }

    private fun showClearMemoriesDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear All Memories")
            .setMessage("Are you sure you want to permanently erase all facts, routines, and preferences from JARVIS?")
            .setPositiveButton("CLEAR ALL") { _, _ ->
                lifecycleScope.launch {
                    memoryRepo.clearAll()
                    memoryManager.clearShortTermMemory()
                    Toast.makeText(this@SettingsActivity, "Memory database cleared", Toast.LENGTH_SHORT).show()
                    binding.webViewSettings.evaluateJavascript("if(window.showToast){ window.showToast('Memory database cleared'); }", null)
                    binding.webViewSettings.evaluateJavascript("if(window.refreshInlineMemories){ window.refreshInlineMemories(); }", null)
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun showClearSessionBridgesDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear Session Bridges")
            .setMessage("Clear recent cross-session episodic summaries? Your permanent memories, routines, and skills will stay safe.")
            .setPositiveButton("CLEAR BRIDGES") { _, _ ->
                lifecycleScope.launch {
                    val count = sessionBridgeManager.clearSessionBridges()
                    val msg = "Cleared $count Session Bridge(s)"
                    Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_SHORT).show()
                    val quoted = JSONObject.quote(msg)
                    binding.webViewSettings.evaluateJavascript(
                        "if(window.onSessionBridgesCleared){ window.onSessionBridgesCleared($count, $quoted); }",
                        null
                    )
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    inner class SettingsWebBridge {

        @JavascriptInterface
        fun getInitialSettings(): String {
            return getInitialSettingsJson()
        }

        @JavascriptInterface
        fun onBackClicked() {
            runOnUiThread {
                finish()
            }
        }

        @JavascriptInterface
        fun setThemeMode(mode: String) {
            runOnUiThread {
                com.jarvis.assistant.ui.theme.LiquidGlassSystemUi.setThemeMode(
                    this@SettingsActivity,
                    binding.webViewSettings,
                    mode
                )
            }
        }

        @JavascriptInterface
        fun toggleTheme() {
            runOnUiThread {
                com.jarvis.assistant.ui.theme.LiquidGlassSystemUi.toggleTheme(
                    this@SettingsActivity,
                    binding.webViewSettings
                )
            }
        }

        @JavascriptInterface
        fun pasteApiKey() {
            runOnUiThread {
                val clipText = getClipboardText()
                if (clipText.isNotEmpty()) {
                    val quoted = JSONObject.quote(clipText)
                    binding.webViewSettings.evaluateJavascript("if(window.setApiKey){setApiKey($quoted);}", null)
                } else {
                    Toast.makeText(this@SettingsActivity, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun pasteYouTubeKey() {
            runOnUiThread {
                val clipText = getClipboardText()
                if (clipText.isNotEmpty()) {
                    val quoted = JSONObject.quote(clipText)
                    binding.webViewSettings.evaluateJavascript("if(window.setYouTubeKey){setYouTubeKey($quoted);}", null)
                } else {
                    Toast.makeText(this@SettingsActivity, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun requestPermission(type: String) {
            runOnUiThread {
                handleRequestPermission(type)
            }
        }

        @JavascriptInterface
        fun requestAllPermissions() {
            runOnUiThread {
                handleRequestAllPermissions()
            }
        }

        @JavascriptInterface
        fun clearMemories() {
            runOnUiThread {
                showClearMemoriesDialog()
            }
        }

        @JavascriptInterface
        fun clearSessionBridges() {
            runOnUiThread {
                showClearSessionBridgesDialog()
            }
        }

        @JavascriptInterface
        fun viewMemories() {
            runOnUiThread {
                val intent = Intent(this@SettingsActivity, MemoryActivity::class.java)
                startActivity(intent)
            }
        }

        @JavascriptInterface
        fun loadSettingsMemories(query: String, category: String) {
            lifecycleScope.launch {
                val now = System.currentTimeMillis()
                try { memoryRepo.deleteExpiredMemories(now) } catch (_: Exception) {}
                val all = memoryRepo.getAllMemories().filter { !it.isExpired(now) }
                val byCat = when {
                    category.equals("All", ignoreCase = true) || category.isBlank() ->
                        all.filter { it.category != com.jarvis.assistant.data.memory.MemoryEntity.CATEGORY_SESSION_BRIDGE || query.isNotBlank() }
                    else -> all.filter { it.category.equals(category, ignoreCase = true) }
                }
                val filtered = if (query.isBlank()) {
                    byCat.take(40)
                } else {
                    com.jarvis.assistant.data.memory.SemanticMemoryIndex.search(
                        query = query,
                        candidates = byCat,
                        topK = 40,
                        includeSessionBridges = true,
                        nowMillis = now
                    ).map { it.entity }
                }
                val bridgeCount = all.count {
                    it.category == com.jarvis.assistant.data.memory.MemoryEntity.CATEGORY_SESSION_BRIDGE
                }
                val arr = JSONArray()
                filtered.forEach { m ->
                    arr.put(JSONObject().apply {
                        put("id", m.id)
                        put("category", m.category)
                        put("rawText", m.rawText)
                        put("date", m.formattedDate)
                        put("isTemp", m.expiresAt != null)
                        put("resolvedTime", m.resolvedTime ?: "")
                    })
                }
                val payload = JSONObject().apply {
                    put("items", arr)
                    put("bridgeCount", bridgeCount)
                    put("totalCount", all.size)
                }
                val quoted = JSONObject.quote(payload.toString())
                binding.webViewSettings.post {
                    binding.webViewSettings.evaluateJavascript(
                        "if(window.onSettingsMemoriesLoaded){ window.onSettingsMemoriesLoaded($quoted); }",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun editMemoryFromSettings(id: Long, newText: String) {
            lifecycleScope.launch {
                val existing = memoryRepo.getMemoryById(id)
                if (existing != null && newText.isNotBlank()) {
                    memoryManager.editMemoryEntity(existing, newText.trim())
                }
                binding.webViewSettings.post {
                    binding.webViewSettings.evaluateJavascript(
                        "if(window.showToast){ window.showToast('Memory updated'); } if(window.refreshInlineMemories){ window.refreshInlineMemories(); }",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun deleteMemoryFromSettings(id: Long) {
            lifecycleScope.launch {
                memoryManager.deleteMemoryByIdSynced(id)
                binding.webViewSettings.post {
                    binding.webViewSettings.evaluateJavascript(
                        "if(window.showToast){ window.showToast('Memory deleted'); } if(window.refreshInlineMemories){ window.refreshInlineMemories(); }",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun validateYouTubeKey(key: String) {
            lifecycleScope.launch {
                val (isValid, msg) = youTubeManager.validateApiKey(key)
                if (isValid) {
                    youTubePrefs.youtubeApiKey = key
                }
                val quotedMsg = JSONObject.quote(msg)
                binding.webViewSettings.post {
                    binding.webViewSettings.evaluateJavascript(
                        "if(window.onYouTubeKeyValidated){onYouTubeKeyValidated($isValid, $quotedMsg);}",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun testGeminiConnection(key: String, model: String) {
            testGeminiConnectionWithGateway(key, model, preferences.customGatewayUrl)
        }

        @JavascriptInterface
        fun testGeminiConnectionWithGateway(key: String, model: String, customGatewayUrl: String) {
            lifecycleScope.launch {
                val diag = com.jarvis.assistant.network.GeminiLiveWebSocket.testConnectionAndLatency(
                    apiKey = key,
                    selectedModelOrAuto = model,
                    customGatewayUrl = customGatewayUrl
                )
                if (diag.liveVoiceModels.isNotEmpty()) {
                    preferences.setDiscoveredLiveModels(diag.liveVoiceModels)
                }
                if (diag.deepBrainModels.isNotEmpty()) {
                    preferences.setDiscoveredDeepBrainModels(diag.deepBrainModels)
                }
                if (diag.pingMs > 0) {
                    preferences.lastPingMs = diag.pingMs.toInt()
                }
                if (diag.success) {
                    preferences.apiKey = key.trim()
                    preferences.aiModel = model
                    preferences.customGatewayUrl = customGatewayUrl.trim()
                    if (diag.activeModel.isNotBlank()) {
                        preferences.lastVerifiedModel = diag.activeModel
                    }
                }
                val payload = JSONObject().apply {
                    put("success", diag.success)
                    put("activeModel", GeminiConstants.shortModelId(diag.activeModel))
                    put("pingMs", diag.pingMs)
                    put("liveVoiceModels", JSONArray().apply {
                        diag.liveVoiceModels.forEach { put(GeminiConstants.shortModelId(it)) }
                    })
                    put("deepBrainModels", JSONArray().apply {
                        diag.deepBrainModels.forEach { put(GeminiConstants.shortModelId(it)) }
                    })
                    put("message", diag.message)
                }
                val quotedPayload = JSONObject.quote(payload.toString())
                binding.webViewSettings.post {
                    binding.webViewSettings.evaluateJavascript(
                        "if(window.onGeminiConnectionTestedJson){onGeminiConnectionTestedJson($quotedPayload);}",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun saveSettings(payloadJson: String) {
            try {
                val json = JSONObject(payloadJson)
                val apiKey = json.optString("apiKey", "").trim()
                val model = json.optString("model", GeminiConstants.DEFAULT_ENGINE_MODE)
                val customGatewayUrl = json.optString("customGatewayUrl", "").trim()
                val rawPersonality = json.optString("personality", GeminiConstants.DEFAULT_PERSONA)
                val normalizedPersona = GeminiConstants.normalizePersona(rawPersonality)
                val voice = GeminiConstants.getVoiceForPersona(normalizedPersona)
                val userName = json.optString("userName", "").trim()
                val userLocation = json.optString("userLocation", "").trim()
                val themeMode = json.optString("themeMode", preferences.themeMode).trim()
                val callManagementEnabled = json.optBoolean("callManagementEnabled", true)
                val notificationVerbalEnabled = json.optBoolean("notificationVerbalEnabled", true)
                val dailyBriefingEnabled = json.optBoolean("dailyBriefingEnabled", true)
                val proactiveFollowUpEnabled = json.optBoolean("proactiveFollowUpEnabled", true)
                val proactiveScreenVisionEnabled = json.optBoolean("proactiveScreenVisionEnabled", true)
                val quietHoursEnabled = json.optBoolean("quietHoursEnabled", true)
                val autoMemoryLearningEnabled = json.optBoolean("autoMemoryLearningEnabled", true)
                val youtubeEnabled = json.optBoolean("youtubeEnabled", true)
                val youtubeApiKey = json.optString("youtubeApiKey", "").trim()

                val personaChanged = preferences.personality != normalizedPersona
                val sessionConfigChanged = preferences.apiKey != apiKey ||
                    preferences.aiModel != GeminiConstants.normalizeModelSelection(model) ||
                    preferences.customGatewayUrl != customGatewayUrl ||
                    preferences.userName != userName ||
                    preferences.userLocation != userLocation

                preferences.apiKey = apiKey
                preferences.aiModel = model
                preferences.customGatewayUrl = customGatewayUrl
                preferences.personality = normalizedPersona
                preferences.voice = voice
                preferences.userName = userName
                preferences.userLocation = userLocation
                preferences.themeMode = themeMode
                preferences.isCallManagementEnabled = callManagementEnabled
                preferences.isNotificationVerbalEnabled = notificationVerbalEnabled
                preferences.isDailyBriefingEnabled = dailyBriefingEnabled
                preferences.isProactiveFollowUpEnabled = proactiveFollowUpEnabled
                preferences.isProactiveScreenVisionEnabled = proactiveScreenVisionEnabled
                preferences.isQuietHoursEnabled = quietHoursEnabled
                preferences.isAutoMemoryLearningEnabled = autoMemoryLearningEnabled
                JarvisApp.instance.callManager.refreshTelephonyListener()

                youTubePrefs.isYouTubeEnabled = youtubeEnabled
                youTubePrefs.youtubeApiKey = youtubeApiKey

                if (personaChanged) {
                    com.jarvis.assistant.background.JarvisConversationService.switchPersonaLive(
                        targetPersona = normalizedPersona,
                        announceGreeting = false
                    )
                } else if (sessionConfigChanged) {
                    com.jarvis.assistant.background.JarvisConversationService.reloadActiveSessionConfig()
                }

                runOnUiThread {
                    Toast.makeText(
                        this@SettingsActivity,
                        "Configuration saved (${GeminiConstants.getDisplayNameForPersona(normalizedPersona)} • $voice)",
                        Toast.LENGTH_SHORT
                    ).show()
                    finish()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this@SettingsActivity, "Failed to save settings: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
