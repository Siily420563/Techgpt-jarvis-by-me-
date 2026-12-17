package com.jarvis.assistant.data.preferences

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.data.model.GeminiConstants

class AppPreferences(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    private val securePrefs: SharedPreferences = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            SECURE_PREF_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (e: Exception) {
        Log.e(TAG, "EncryptedSharedPreferences init failed, falling back to standard prefs: ${e.message}")
        prefs
    }
    private val gson = Gson()

    init {
        migrateLegacyApiKey()
        migrateUnsupportedModel()
    }

    private fun migrateLegacyApiKey() {
        try {
            val legacyKey = prefs.getString(KEY_API_KEY, "")?.trim().orEmpty()
            if (legacyKey.isNotEmpty()) {
                val secureKey = securePrefs.getString(KEY_API_KEY, "")?.trim().orEmpty()
                if (secureKey.isEmpty()) {
                    securePrefs.edit().putString(KEY_API_KEY, legacyKey).apply()
                }
                if (securePrefs !== prefs) {
                    prefs.edit().remove(KEY_API_KEY).apply()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Legacy API key migration notice: ${e.message}")
        }
    }

    private fun migrateUnsupportedModel() {
        try {
            val stored = prefs.getString(KEY_MODEL, null)
            if (stored != null && !GeminiConstants.isValidModelSelection(stored)) {
                Log.i(TAG, "Migrating unsupported model '$stored' -> '${GeminiConstants.DEFAULT_ENGINE_MODE}'")
                prefs.edit().putString(KEY_MODEL, GeminiConstants.DEFAULT_ENGINE_MODE).apply()
            }
        } catch (_: Exception) {}
    }

    companion object {
        private const val TAG = "AppPreferences"
        private const val PREF_NAME = "jarvis_prefs"
        private const val SECURE_PREF_NAME = "jarvis_secure_prefs"
        private const val KEY_API_KEY = "key_api_key"
        private const val KEY_MODEL = "key_model"
        private const val KEY_CUSTOM_GATEWAY_URL = "key_custom_gateway_url"
        private const val KEY_DISCOVERED_LIVE_MODELS = "key_discovered_live_models"
        private const val KEY_DISCOVERED_DEEP_BRAIN_MODELS = "key_discovered_deep_brain_models"
        private const val KEY_LAST_VERIFIED_MODEL = "key_last_verified_model"
        private const val KEY_LAST_PING_MS = "key_last_ping_ms"
        private const val KEY_LAST_DISCOVERY_TS = "key_last_discovery_ts"
        private const val KEY_PROACTIVE_SCREEN_VISION = "key_proactive_screen_vision"
        private const val KEY_VOICE = "key_voice"
        private const val KEY_PERSONALITY = "key_personality"
        private const val KEY_USER_NAME = "key_user_name"
        private const val KEY_MIC_MUTED = "key_mic_muted"
        private const val KEY_CHAT_HISTORY = "key_chat_history"
        private const val KEY_FAVORITE_SONG = "key_favorite_song"
        private const val KEY_FAVORITE_APP = "key_favorite_app"
        private const val KEY_PREFERRED_MEDIA_APP = "key_preferred_media_app"
        private const val KEY_ASSISTANT_VOICE_VOL = "key_assistant_voice_vol"
        private const val KEY_SONG_COUNTS = "key_song_counts"
        private const val KEY_SONG_DISPLAY_NAMES = "key_song_display_names"
        private const val KEY_USER_BIRTHDAY = "key_user_birthday"
        private const val KEY_USER_LOCATION = "key_user_location"
        private const val KEY_USER_AGE = "key_user_age"
        private const val KEY_DAILY_ROUTINE = "key_daily_routine"
        private const val KEY_CALL_MANAGEMENT_ENABLED = "key_call_management_enabled"
        private const val KEY_NOTIFICATION_VERBAL_ENABLED = "key_notification_verbal_enabled"
        private const val KEY_THEME_MODE = "key_theme_mode"

        // Proactive Briefing & Triage Preferences
        private const val KEY_DAILY_BRIEFING_ENABLED = "key_daily_briefing_enabled"
        private const val KEY_MORNING_BRIEFING_HOUR = "key_morning_briefing_hour"
        private const val KEY_EVENING_BRIEFING_HOUR = "key_evening_briefing_hour"
        private const val KEY_LAST_MORNING_BRIEFING_DATE = "key_last_morning_briefing_date"
        private const val KEY_LAST_EVENING_BRIEFING_DATE = "key_last_evening_briefing_date"
        private const val KEY_PROACTIVE_FOLLOW_UP_ENABLED = "key_proactive_follow_up_enabled"
        private const val KEY_QUIET_HOURS_ENABLED = "key_quiet_hours_enabled"
        private const val KEY_QUIET_HOURS_START = "key_quiet_hours_start"
        private const val KEY_QUIET_HOURS_END = "key_quiet_hours_end"
        private const val KEY_AUTO_MEMORY_LEARNING = "key_auto_memory_learning"
    }

    var themeMode: String
        get() = prefs.getString(KEY_THEME_MODE, "system") ?: "system"
        set(value) {
            val normalized = when (value.trim().lowercase()) {
                "light" -> "light"
                "dark" -> "dark"
                else -> "system"
            }
            prefs.edit().putString(KEY_THEME_MODE, normalized).apply()
        }

    var apiKey: String
        get() = securePrefs.getString(KEY_API_KEY, "") ?: ""
        set(value) = securePrefs.edit().putString(KEY_API_KEY, value.trim()).apply()

    var aiModel: String
        get() {
            val stored = prefs.getString(KEY_MODEL, GeminiConstants.DEFAULT_ENGINE_MODE)
                ?: GeminiConstants.DEFAULT_ENGINE_MODE
            return if (GeminiConstants.isValidModelSelection(stored)) {
                GeminiConstants.normalizeModelSelection(stored)
            } else {
                GeminiConstants.DEFAULT_ENGINE_MODE
            }
        }
        set(value) {
            val valid = if (GeminiConstants.isValidModelSelection(value)) {
                GeminiConstants.normalizeModelSelection(value)
            } else {
                GeminiConstants.DEFAULT_ENGINE_MODE
            }
            prefs.edit().putString(KEY_MODEL, valid).apply()
        }

    var customGatewayUrl: String
        get() = prefs.getString(KEY_CUSTOM_GATEWAY_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_GATEWAY_URL, value.trim()).apply()

    var lastVerifiedModel: String
        get() = prefs.getString(KEY_LAST_VERIFIED_MODEL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_VERIFIED_MODEL, value.trim()).apply()

    var lastPingMs: Int
        get() = prefs.getInt(KEY_LAST_PING_MS, 0)
        set(value) = prefs.edit().putInt(KEY_LAST_PING_MS, value.coerceAtLeast(0)).apply()

    var lastDiscoveryTimestampMs: Long
        get() = prefs.getLong(KEY_LAST_DISCOVERY_TS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_DISCOVERY_TS, value).apply()

    var isProactiveScreenVisionEnabled: Boolean
        get() = prefs.getBoolean(KEY_PROACTIVE_SCREEN_VISION, true)
        set(value) = prefs.edit().putBoolean(KEY_PROACTIVE_SCREEN_VISION, value).apply()

    fun getDiscoveredLiveModels(): List<String> {
        val json = prefs.getString(KEY_DISCOVERED_LIVE_MODELS, null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<String>>() {}.type
            gson.fromJson<List<String>>(json, type)?.filter { it.isNotBlank() } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun setDiscoveredLiveModels(models: List<String>) {
        prefs.edit()
            .putString(KEY_DISCOVERED_LIVE_MODELS, gson.toJson(models.distinct()))
            .putLong(KEY_LAST_DISCOVERY_TS, System.currentTimeMillis())
            .apply()
    }

    fun getDiscoveredDeepBrainModels(): List<String> {
        val json = prefs.getString(KEY_DISCOVERED_DEEP_BRAIN_MODELS, null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<String>>() {}.type
            gson.fromJson<List<String>>(json, type)?.filter { it.isNotBlank() } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun setDiscoveredDeepBrainModels(models: List<String>) {
        prefs.edit()
            .putString(KEY_DISCOVERED_DEEP_BRAIN_MODELS, gson.toJson(models.distinct()))
            .apply()
    }

    /**
     * Resolves the exact ordered failover chain for the active engine mode:
     * - If Auto-Best: prefers verified/discovered general Live models ranked best-first, then built-in ranked fallbacks.
     * - If user explicitly selected a model: puts that model first, followed by Auto-Best failover models.
     */
    fun resolveOrderedFailoverModels(): List<String> {
        val selected = aiModel
        val discoveredGeneral = getDiscoveredLiveModels()
            .map { GeminiConstants.normalizeModelSelection(it) }
            .filterNot { com.jarvis.assistant.network.LiveModelDiscoveryClient.isSpecializedLiveModel(it) }
            .sortedBy { com.jarvis.assistant.network.LiveModelDiscoveryClient.rankLiveModelPriority(it) }

        val chain = LinkedHashSet<String>()
        if (selected != GeminiConstants.ENGINE_MODE_AUTO_BEST) {
            chain.add(GeminiConstants.normalizeModelSelection(selected))
        } else if (lastVerifiedModel.isNotBlank() &&
            !com.jarvis.assistant.network.LiveModelDiscoveryClient.isSpecializedLiveModel(lastVerifiedModel)
        ) {
            val verifiedNorm = GeminiConstants.normalizeModelSelection(lastVerifiedModel)
            // Keep verified model near top if it is still top-ranked or discovered
            if (discoveredGeneral.isEmpty() || discoveredGeneral.firstOrNull() == verifiedNorm) {
                chain.add(verifiedNorm)
            }
        }
        chain.addAll(discoveredGeneral)
        chain.addAll(GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS)
        return chain.toList()
    }

    var voice: String
        get() {
            val currentPersona = personality
            val expectedVoice = GeminiConstants.getVoiceForPersona(currentPersona)
            val stored = prefs.getString(KEY_VOICE, expectedVoice) ?: expectedVoice
            return if (stored.isNotBlank() && GeminiConstants.SUPPORTED_VOICES.contains(stored)) stored else expectedVoice
        }
        set(value) = prefs.edit().putString(KEY_VOICE, value).apply()

    var personality: String
        get() {
            val raw = prefs.getString(KEY_PERSONALITY, GeminiConstants.DEFAULT_PERSONA) ?: GeminiConstants.DEFAULT_PERSONA
            return GeminiConstants.normalizePersona(raw)
        }
        set(value) {
            val normalized = GeminiConstants.normalizePersona(value)
            val matchedVoice = GeminiConstants.getVoiceForPersona(normalized)
            prefs.edit()
                .putString(KEY_PERSONALITY, normalized)
                .putString(KEY_VOICE, matchedVoice)
                .apply()
        }

    var userName: String
        get() = prefs.getString(KEY_USER_NAME, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_USER_NAME, value.trim()).apply()
        }

    var userBirthday: String
        get() = prefs.getString(KEY_USER_BIRTHDAY, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_USER_BIRTHDAY, value.trim()).apply()
        }

    var userLocation: String
        get() = prefs.getString(KEY_USER_LOCATION, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_USER_LOCATION, value.trim()).apply()
        }

    var userAge: String
        get() = prefs.getString(KEY_USER_AGE, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_USER_AGE, value.trim()).apply()
        }

    var dailyRoutine: String
        get() = prefs.getString(KEY_DAILY_ROUTINE, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_DAILY_ROUTINE, value.trim()).apply()
        }

    var favoriteSong: String
        get() = prefs.getString(KEY_FAVORITE_SONG, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_FAVORITE_SONG, value.trim()).apply()
        }

    var favoriteApp: String
        get() = prefs.getString(KEY_FAVORITE_APP, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_FAVORITE_APP, value.trim()).apply()
        }

    var preferredMediaApp: String
        get() = prefs.getString(KEY_PREFERRED_MEDIA_APP, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PREFERRED_MEDIA_APP, value.trim()).apply()
        }

    /**
     * Fixed comfortable voice volume percentage when waking up or speaking (default 55%, clamped 35..75%).
     */
    var assistantVoiceVolumePercent: Int
        get() = prefs.getInt(KEY_ASSISTANT_VOICE_VOL, 55).coerceIn(35, 75)
        set(value) {
            prefs.edit().putInt(KEY_ASSISTANT_VOICE_VOL, value.coerceIn(35, 75)).apply()
        }

    var isMicMuted: Boolean
        get() = prefs.getBoolean(KEY_MIC_MUTED, false)
        set(value) = prefs.edit().putBoolean(KEY_MIC_MUTED, value).apply()

    var isCallManagementEnabled: Boolean
        get() = prefs.getBoolean(KEY_CALL_MANAGEMENT_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_CALL_MANAGEMENT_ENABLED, value).apply()

    var isNotificationVerbalEnabled: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_VERBAL_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFICATION_VERBAL_ENABLED, value).apply()

    var isDailyBriefingEnabled: Boolean
        get() = prefs.getBoolean(KEY_DAILY_BRIEFING_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_DAILY_BRIEFING_ENABLED, value).apply()

    var morningBriefingHour: Int
        get() = prefs.getInt(KEY_MORNING_BRIEFING_HOUR, 8).coerceIn(5, 11)
        set(value) = prefs.edit().putInt(KEY_MORNING_BRIEFING_HOUR, value.coerceIn(5, 11)).apply()

    var eveningBriefingHour: Int
        get() = prefs.getInt(KEY_EVENING_BRIEFING_HOUR, 20).coerceIn(17, 23)
        set(value) = prefs.edit().putInt(KEY_EVENING_BRIEFING_HOUR, value.coerceIn(17, 23)).apply()

    var lastMorningBriefingDate: String
        get() = prefs.getString(KEY_LAST_MORNING_BRIEFING_DATE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_MORNING_BRIEFING_DATE, value.trim()).apply()

    var lastEveningBriefingDate: String
        get() = prefs.getString(KEY_LAST_EVENING_BRIEFING_DATE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_EVENING_BRIEFING_DATE, value.trim()).apply()

    var isProactiveFollowUpEnabled: Boolean
        get() = prefs.getBoolean(KEY_PROACTIVE_FOLLOW_UP_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_PROACTIVE_FOLLOW_UP_ENABLED, value).apply()

    var isQuietHoursEnabled: Boolean
        get() = prefs.getBoolean(KEY_QUIET_HOURS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_QUIET_HOURS_ENABLED, value).apply()

    var quietHoursStartHour: Int
        get() = prefs.getInt(KEY_QUIET_HOURS_START, 23).coerceIn(0, 23)
        set(value) = prefs.edit().putInt(KEY_QUIET_HOURS_START, value.coerceIn(0, 23)).apply()

    var quietHoursEndHour: Int
        get() = prefs.getInt(KEY_QUIET_HOURS_END, 7).coerceIn(0, 23)
        set(value) = prefs.edit().putInt(KEY_QUIET_HOURS_END, value.coerceIn(0, 23)).apply()

    var isAutoMemoryLearningEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_MEMORY_LEARNING, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_MEMORY_LEARNING, value).apply()

    fun isInQuietHours(currentHour24: Int): Boolean {
        if (!isQuietHoursEnabled) return false
        val start = quietHoursStartHour
        val end = quietHoursEndHour
        return if (start <= end) {
            currentHour24 in start until end
        } else {
            currentHour24 >= start || currentHour24 < end
        }
    }

    fun getSongPlayCounts(): MutableMap<String, Int> {
        val json = prefs.getString(KEY_SONG_COUNTS, null) ?: return mutableMapOf()
        return try {
            val type = object : TypeToken<MutableMap<String, Int>>() {}.type
            gson.fromJson(json, type) ?: mutableMapOf()
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    private fun getSongDisplayNames(): MutableMap<String, String> {
        val json = prefs.getString(KEY_SONG_DISPLAY_NAMES, null) ?: return mutableMapOf()
        return try {
            val type = object : TypeToken<MutableMap<String, String>>() {}.type
            gson.fromJson(json, type) ?: mutableMapOf()
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    fun recordSongPlay(rawSong: String): String {
        val cleanSong = rawSong.trim()
        if (cleanSong.isBlank()) return favoriteSong

        val lowerKey = cleanSong.lowercase()
        val counts = getSongPlayCounts()
        val currentCount = counts.getOrDefault(lowerKey, 0) + 1
        counts[lowerKey] = currentCount

        val displayNames = getSongDisplayNames()
        displayNames[lowerKey] = cleanSong

        prefs.edit()
            .putString(KEY_SONG_COUNTS, gson.toJson(counts))
            .putString(KEY_SONG_DISPLAY_NAMES, gson.toJson(displayNames))
            .apply()

        val topEntry = counts.maxByOrNull { it.value }
        val currentFav = favoriteSong
        if (currentFav.isBlank()) {
            favoriteSong = cleanSong
        } else if (topEntry != null && topEntry.value >= 2) {
            favoriteSong = displayNames[topEntry.key] ?: topEntry.key
        }
        return favoriteSong
    }

    fun loadChatHistory(): List<ChatTurn> {
        val json = prefs.getString(KEY_CHAT_HISTORY, null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<ChatTurn>>() {}.type
            gson.fromJson(json, type) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveChatHistory(history: List<ChatTurn>) {
        val json = gson.toJson(history)
        prefs.edit().putString(KEY_CHAT_HISTORY, json).apply()
    }

    fun clearChatHistory() {
        prefs.edit().remove(KEY_CHAT_HISTORY).apply()
    }
}
