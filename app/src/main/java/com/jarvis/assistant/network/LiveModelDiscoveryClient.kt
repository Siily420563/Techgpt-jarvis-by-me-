package com.jarvis.assistant.network

import com.jarvis.assistant.data.model.GeminiConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class LiveModelDiscoveryResult(
    val success: Boolean,
    val liveVoiceModels: List<String>,
    val deepBrainModels: List<String>,
    val rankedAutoBestChain: List<String>,
    val latencyMs: Long,
    val errorMessage: String? = null
)

object LiveModelDiscoveryClient {
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val preferredDeepBrainOrder = listOf(
        "gemini-4-hydrogen",
        "gemini-4-neon",
        "gemini-4-carbon",
        "gemini-3.5-flash-lite",
        "gemini-3-pro",
        "gemini-3-flash",
        "gemini-2.5-pro",
        "gemini-2.5-flash"
    )

    fun normalizeGatewayBaseUrl(customGatewayUrl: String?): String {
        val raw = customGatewayUrl?.trim().orEmpty()
        if (raw.isEmpty()) return GeminiConstants.DEFAULT_API_BASE_URL

        var normalized = raw
            .replace(Regex("^wss://", RegexOption.IGNORE_CASE), "https://")
            .replace(Regex("^ws://", RegexOption.IGNORE_CASE), "http://")

        if (!normalized.startsWith("http://", ignoreCase = true) &&
            !normalized.startsWith("https://", ignoreCase = true)
        ) {
            normalized = "https://$normalized"
        }

        // Strip accidental query strings or pasted endpoint paths
        val queryIdx = normalized.indexOf('?')
        if (queryIdx > 0) {
            normalized = normalized.substring(0, queryIdx)
        }
        val wsIdx = normalized.indexOf("/ws/", ignoreCase = true)
        if (wsIdx > 0) {
            normalized = normalized.substring(0, wsIdx)
        }
        normalized = normalized
            .replace(Regex("/v1beta/models/?$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("/v1beta/?$", RegexOption.IGNORE_CASE), "")
            .trimEnd('/')

        return normalized.ifBlank { GeminiConstants.DEFAULT_API_BASE_URL }
    }

    fun buildLiveWebSocketUrl(apiKey: String, customGatewayUrl: String? = null): String {
        val encodedKey = URLEncoder.encode(apiKey.trim(), "UTF-8")
        val rawCustom = customGatewayUrl?.trim().orEmpty()

        // If user pasted a full custom wss://.../ws/... relay URL, honor its path directly
        if ((rawCustom.startsWith("wss://", ignoreCase = true) ||
                rawCustom.startsWith("ws://", ignoreCase = true)) &&
            rawCustom.contains("/ws/", ignoreCase = true)
        ) {
            val cleaned = rawCustom.substringBefore("?key=").substringBefore("&key=")
            val sep = if (cleaned.contains("?")) "&" else "?"
            return "$cleaned${sep}key=$encodedKey"
        }

        val httpBase = normalizeGatewayBaseUrl(rawCustom)
        val wsBase = when {
            httpBase.startsWith("https://", ignoreCase = true) ->
                "wss://" + httpBase.substring("https://".length)
            httpBase.startsWith("http://", ignoreCase = true) ->
                "ws://" + httpBase.substring("http://".length)
            else -> "wss://$httpBase"
        }
        return "$wsBase${GeminiConstants.WS_PATH}?key=$encodedKey"
    }

    fun buildModelsRestUrl(apiKey: String, customGatewayUrl: String? = null): String {
        val encodedKey = URLEncoder.encode(apiKey.trim(), "UTF-8")
        val httpBase = normalizeGatewayBaseUrl(customGatewayUrl)
        return "$httpBase/v1beta/models?key=$encodedKey&pageSize=200"
    }

    fun rankLiveModelPriority(modelId: String): Int {
        val normalized = GeminiConstants.normalizeModelSelection(modelId)
        val explicitIdx = GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS.indexOf(normalized)
        if (explicitIdx >= 0) return explicitIdx

        val short = GeminiConstants.shortModelId(normalized).lowercase()
        return when {
            short.startsWith("gemini-4") && short.contains("live") && !isSpecializedLiveModel(short) -> 10
            short.startsWith("gemini-3.8") && short.contains("live") && !isSpecializedLiveModel(short) -> 15
            short.startsWith("gemini-3.5") && short.contains("live") && !isSpecializedLiveModel(short) -> 20
            short.startsWith("gemini-3") && short.contains("live") && !isSpecializedLiveModel(short) -> 25
            short.startsWith("gemini-2.5") && short.contains("native-audio") -> 30
            short.startsWith("gemini-2.5") && short.contains("live") -> 35
            !isSpecializedLiveModel(short) -> 50
            short.contains("translate") -> 80
            short.contains("transcribe") -> 85
            short.contains("robotics") -> 95
            else -> 99
        }
    }

    fun isSpecializedLiveModel(modelId: String): Boolean {
        val short = GeminiConstants.shortModelId(modelId).lowercase()
        return short.contains("translate") ||
            short.contains("transcribe") ||
            short.contains("robotics")
    }

    private fun rankDeepBrainPriority(shortName: String): Int {
        val lower = shortName.lowercase()
        preferredDeepBrainOrder.forEachIndexed { idx, prefix ->
            if (lower == prefix || lower.startsWith("$prefix-")) return idx
        }
        return 100
    }

    fun parseModelsResponse(jsonBody: String, latencyMs: Long = 0L): LiveModelDiscoveryResult {
        return try {
            val root = JSONObject(jsonBody)
            val modelsArr = root.optJSONArray("models")
                ?: return LiveModelDiscoveryResult(
                    success = false,
                    liveVoiceModels = emptyList(),
                    deepBrainModels = emptyList(),
                    rankedAutoBestChain = GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS,
                    latencyMs = latencyMs,
                    errorMessage = "No models array returned by endpoint"
                )

            val discoveredLive = LinkedHashSet<String>()
            val discoveredDeepBrain = LinkedHashSet<String>()

            for (i in 0 until modelsArr.length()) {
                val obj = modelsArr.optJSONObject(i) ?: continue
                val rawName = obj.optString("name", "").trim()
                if (rawName.isEmpty()) continue
                val normalized = GeminiConstants.normalizeModelSelection(rawName)
                val shortName = GeminiConstants.shortModelId(normalized)
                val lowerShort = shortName.lowercase()

                val methods = obj.optJSONArray("supportedGenerationMethods")
                var supportsBidi = false
                var supportsGenerate = false
                if (methods != null) {
                    for (m in 0 until methods.length()) {
                        when (methods.optString(m)) {
                            "bidiGenerateContent" -> supportsBidi = true
                            "generateContent" -> supportsGenerate = true
                        }
                    }
                }

                if (supportsBidi) {
                    discoveredLive.add(normalized)
                } else if (supportsGenerate && lowerShort.startsWith("gemini-")) {
                    val excluded = lowerShort.contains("embedding") ||
                        lowerShort.contains("tts") ||
                        lowerShort.contains("imagen") ||
                        lowerShort.contains("veo") ||
                        lowerShort.contains("aqa") ||
                        lowerShort.contains("robotics") ||
                        lowerShort.contains("image") ||
                        lowerShort.contains("audio") ||
                        lowerShort.contains("transcribe") ||
                        lowerShort.contains("translate")
                    if (!excluded && rankDeepBrainPriority(shortName) < 100) {
                        discoveredDeepBrain.add(shortName)
                    }
                }
            }

            val sortedLive = discoveredLive.sortedWith(
                compareBy<String> { rankLiveModelPriority(it) }.thenBy { it }
            )
            val sortedDeepBrain = discoveredDeepBrain.sortedWith(
                compareBy<String> { rankDeepBrainPriority(it) }.thenBy { it }
            )

            val generalAutoBest = sortedLive.filterNot { isSpecializedLiveModel(it) }
            val rankedChain = when {
                generalAutoBest.isNotEmpty() -> generalAutoBest
                sortedLive.isNotEmpty() -> sortedLive
                else -> GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS
            }

            LiveModelDiscoveryResult(
                success = sortedLive.isNotEmpty(),
                liveVoiceModels = sortedLive,
                deepBrainModels = sortedDeepBrain,
                rankedAutoBestChain = rankedChain,
                latencyMs = latencyMs,
                errorMessage = if (sortedLive.isEmpty()) "No bidiGenerateContent Live models enabled on this key" else null
            )
        } catch (e: Exception) {
            LiveModelDiscoveryResult(
                success = false,
                liveVoiceModels = emptyList(),
                deepBrainModels = emptyList(),
                rankedAutoBestChain = GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS,
                latencyMs = latencyMs,
                errorMessage = e.message ?: "Failed to parse models response"
            )
        }
    }

    suspend fun discoverModels(
        apiKey: String,
        customGatewayUrl: String? = null
    ): LiveModelDiscoveryResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext LiveModelDiscoveryResult(
                success = false,
                liveVoiceModels = emptyList(),
                deepBrainModels = emptyList(),
                rankedAutoBestChain = GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS,
                latencyMs = 0L,
                errorMessage = "API key is empty"
            )
        }

        val startMs = System.currentTimeMillis()
        try {
            val request = Request.Builder()
                .url(buildModelsRestUrl(cleanKey, customGatewayUrl))
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiErr = try {
                        JSONObject(body).optJSONObject("error")?.optString("message")
                    } catch (_: Exception) {
                        null
                    }
                    return@withContext LiveModelDiscoveryResult(
                        success = false,
                        liveVoiceModels = emptyList(),
                        deepBrainModels = emptyList(),
                        rankedAutoBestChain = GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS,
                        latencyMs = elapsed,
                        errorMessage = apiErr?.ifBlank { null } ?: "HTTP ${response.code}"
                    )
                }
                parseModelsResponse(body, elapsed)
            }
        } catch (e: Exception) {
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            LiveModelDiscoveryResult(
                success = false,
                liveVoiceModels = emptyList(),
                deepBrainModels = emptyList(),
                rankedAutoBestChain = GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS,
                latencyMs = elapsed,
                errorMessage = e.message ?: "Network error during model discovery"
            )
        }
    }
}
