package com.jarvis.assistant.ui.orb

import android.annotation.SuppressLint
import android.graphics.Color
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.data.model.ConversationState
import org.json.JSONArray
import org.json.JSONObject

class OrbHelper(
    private val webView: WebView,
    private val listener: OrbListener? = null
) {

    interface OrbListener {
        fun onOrbClicked()
        fun onMicClicked()
        fun onPowerClicked()
        fun onSettingsClicked()
        fun onHistoryClicked()
        fun onScreenShareClicked()
    }

    private var isLoaded = false
    private var pendingState: ConversationState? = null
    private var pendingAudioLevel: Float? = null
    private var pendingTime: String? = null
    private var pendingStatus: String? = null
    private var pendingPower: Boolean? = null
    private var pendingMicMuted: Boolean? = null
    private var pendingTurns: List<ChatTurn>? = null
    private var pendingScreenShare: Boolean? = null
    private var pendingPersona: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun setup() {
        webView.setBackgroundColor(Color.TRANSPARENT)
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
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(webView.context))
            .build()

        // Add JavaScript Interface for Native-Web Bridge
        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun onOrbClicked() {
                webView.post { listener?.onOrbClicked() }
            }

            @JavascriptInterface
            fun onMicClicked() {
                webView.post { listener?.onMicClicked() }
            }

            @JavascriptInterface
            fun onPowerClicked() {
                webView.post { listener?.onPowerClicked() }
            }

            @JavascriptInterface
            fun onSettingsClicked() {
                webView.post { listener?.onSettingsClicked() }
            }

            @JavascriptInterface
            fun onHistoryClicked() {
                webView.post { listener?.onHistoryClicked() }
            }

            @JavascriptInterface
            fun onScreenShareClicked() {
                webView.post { listener?.onScreenShareClicked() }
            }

            @JavascriptInterface
            fun onThemeToggleClicked() {
                webView.post {
                    (webView.context as? android.app.Activity)?.let { act ->
                        com.jarvis.assistant.ui.theme.LiquidGlassSystemUi.toggleTheme(act, webView)
                    }
                }
            }

            @JavascriptInterface
            fun setThemeMode(mode: String) {
                webView.post {
                    (webView.context as? android.app.Activity)?.let { act ->
                        com.jarvis.assistant.ui.theme.LiquidGlassSystemUi.setThemeMode(act, webView, mode)
                    }
                }
            }
        }, "JarvisBridge")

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
                isLoaded = false
                android.util.Log.w("OrbHelper", "WebView render process exited cleanly (crashed=${detail?.didCrash()})")
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isLoaded = true

                (webView.context as? android.app.Activity)?.let { act ->
                    com.jarvis.assistant.ui.theme.LiquidGlassSystemUi.applySystemBarsAndWebViewTheme(act, webView)
                }

                pendingTime?.let { updateLiveTime(it) }
                pendingStatus?.let { updateConnectionStatus(it) }
                pendingPower?.let { updatePowerState(it) }
                pendingMicMuted?.let { updateMicMuted(it) }
                pendingScreenShare?.let { updateScreenShareState(it) }
                pendingPersona?.let { updatePersona(it) }
                pendingState?.let { updateState(it, pendingAudioLevel ?: 0f) }
                pendingTurns?.let { updateChatTurns(it) }

                pendingTime = null
                pendingStatus = null
                pendingPower = null
                pendingMicMuted = null
                pendingScreenShare = null
                pendingPersona = null
                pendingState = null
                pendingAudioLevel = null
                pendingTurns = null
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: android.webkit.ConsoleMessage?): Boolean {
                android.util.Log.d("JarvisHudWebView", "${message?.message()} -- line ${message?.lineNumber()}")
                return true
            }
        }

        com.jarvis.assistant.JarvisApp.ensureWebViewCacheDirs(webView.context)
        webView.loadUrl("https://appassets.androidplatform.net/assets/hud/index.html")
    }

    fun updateState(state: ConversationState, audioLevel: Float = 0f) {
        if (!isLoaded) {
            pendingState = state
            pendingAudioLevel = audioLevel
            return
        }
        val orbKey = state.orbKey
        val level = audioLevel.coerceIn(0f, 1f)
        val js = "javascript:if(window.setOrbState){window.setOrbState('$orbKey', $level);}"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun updateAudioLevel(level: Float) {
        if (!isLoaded) return
        val clamped = level.coerceIn(0f, 1f)
        val js = "javascript:if(window.setAudioLevel){window.setAudioLevel($clamped);}"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun updateAudioFrequency(amp: Float, pitchHz: Float, bass: Float, mid: Float, high: Float) {
        if (!isLoaded) return
        val clampedAmp = amp.coerceIn(0f, 1f)
        val clampedPitch = pitchHz.coerceIn(0f, 4000f)
        val clampedBass = bass.coerceIn(0f, 1f)
        val clampedMid = mid.coerceIn(0f, 1f)
        val clampedHigh = high.coerceIn(0f, 1f)
        val js = "javascript:if(window.setAudioFrequency){window.setAudioFrequency($clampedAmp,$clampedPitch,$clampedBass,$clampedMid,$clampedHigh);}"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun updateScreenShareState(isSharing: Boolean) {
        if (!isLoaded) {
            pendingScreenShare = isSharing
            return
        }
        val js = "javascript:if(window.setScreenShareState){window.setScreenShareState($isSharing);}"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun updateLiveTime(time: String) {
        if (!isLoaded) {
            pendingTime = time
            return
        }
        val quoted = JSONObject.quote(time)
        val js = "javascript:if(window.setLiveTime){window.setLiveTime($quoted);}"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun updateConnectionStatus(status: String) {
        if (!isLoaded) {
            pendingStatus = status
            return
        }
        val quoted = JSONObject.quote(status)
        val js = "javascript:if(window.setConnectionStatus){window.setConnectionStatus($quoted);}"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun updatePowerState(isOn: Boolean) {
        if (!isLoaded) {
            pendingPower = isOn
            return
        }
        val js = "javascript:if(window.setPowerState){window.setPowerState($isOn);}"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun updateMicMuted(isMuted: Boolean) {
        if (!isLoaded) {
            pendingMicMuted = isMuted
            return
        }
        val js = "javascript:if(window.setMicMuted){window.setMicMuted($isMuted);}"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun updatePersona(persona: String) {
        if (!isLoaded) {
            pendingPersona = persona
            return
        }
        val quoted = JSONObject.quote(persona)
        val js = "javascript:if(window.setPersona){window.setPersona($quoted);}"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun updateChatTurns(turns: List<ChatTurn>) {
        if (!isLoaded) {
            pendingTurns = turns
            return
        }
        try {
            val jsonArray = JSONArray()
            for (turn in turns) {
                val obj = JSONObject()
                obj.put("userTranscript", turn.userTranscript)
                obj.put("jarvisResponse", turn.jarvisResponse)
                obj.put("formattedTime", turn.formattedTime)
                jsonArray.put(obj)
            }
            val quotedJson = JSONObject.quote(jsonArray.toString())
            val js = "javascript:if(window.syncChatTurns){window.syncChatTurns($quotedJson);}"
            webView.post {
                webView.evaluateJavascript(js, null)
            }
        } catch (e: Exception) {
            android.util.Log.e("OrbHelper", "Failed to update chat turns in HUD", e)
        }
    }

    fun updateLiveUserTranscript(text: String) {
        if (!isLoaded) return
        val quoted = JSONObject.quote(text)
        val js = "javascript:if(window.updateLiveUserTranscript){window.updateLiveUserTranscript($quoted);}"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun updateLiveAssistantResponse(text: String) {
        if (!isLoaded) return
        val quoted = JSONObject.quote(text)
        val js = "javascript:if(window.updateLiveAssistantResponse){window.updateLiveAssistantResponse($quoted);}"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun finalizeLiveTurn() {
        if (!isLoaded) return
        val js = "javascript:if(window.finalizeLiveTurn){window.finalizeLiveTurn();}"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }
}
