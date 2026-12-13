package com.jarvis.assistant.data.model

object GeminiConstants {
    // Engine mode: Auto-Best dynamically picks the highest-tier discovered Live model with smart failover
    const val ENGINE_MODE_AUTO_BEST = "auto_best"

    // Latest real Gemini Live API (v1beta BidiGenerateContent) multimodal models
    // Ordered from newest flagship multimodal Live models to proven native-audio fallbacks
    const val MODEL_GEMINI_4_LIVE = "models/gemini-4-live"
    const val MODEL_GEMINI_4_LIVE_TRANSLATE = "models/gemini-4-live-translate"
    const val MODEL_GEMINI_3_8_LIVE = "models/gemini-3.8-live"
    const val MODEL_GEMINI_3_8_LIVE_EXTENDED = "models/gemini-3.8-live-extended-thinking"
    const val MODEL_GEMINI_3_1_FLASH_LIVE = "models/gemini-3.1-flash-live-preview"
    const val MODEL_GEMINI_3_5_TRANSCRIBE_LIVE = "models/gemini-3.5-transcribe-live"
    const val MODEL_GEMINI_3_5_LIVE_TRANSLATE = "models/gemini-3.5-live-translate-preview"
    const val MODEL_GEMINI_2_5_NATIVE_AUDIO_LATEST = "models/gemini-2.5-flash-native-audio-latest"
    const val MODEL_GEMINI_2_5_NATIVE_AUDIO = "models/gemini-2.5-flash-native-audio-preview-12-2025"
    const val MODEL_GEMINI_2_5_NATIVE_AUDIO_FALLBACK = "models/gemini-2.5-flash-native-audio-preview-09-2025"

    const val DEFAULT_ENGINE_MODE = ENGINE_MODE_AUTO_BEST
    const val DEFAULT_MODEL = MODEL_GEMINI_4_LIVE

    // Priority order for Auto-Best general multimodal conversational Live engine
    val AUTO_BEST_RANKED_LIVE_MODELS = listOf(
        MODEL_GEMINI_4_LIVE,
        MODEL_GEMINI_3_8_LIVE,
        MODEL_GEMINI_3_8_LIVE_EXTENDED,
        MODEL_GEMINI_3_1_FLASH_LIVE,
        MODEL_GEMINI_2_5_NATIVE_AUDIO_LATEST,
        MODEL_GEMINI_2_5_NATIVE_AUDIO,
        MODEL_GEMINI_2_5_NATIVE_AUDIO_FALLBACK
    )

    val SUPPORTED_MODELS = listOf(
        MODEL_GEMINI_4_LIVE,
        MODEL_GEMINI_3_8_LIVE,
        MODEL_GEMINI_3_8_LIVE_EXTENDED,
        MODEL_GEMINI_3_1_FLASH_LIVE,
        MODEL_GEMINI_2_5_NATIVE_AUDIO_LATEST,
        MODEL_GEMINI_2_5_NATIVE_AUDIO,
        MODEL_GEMINI_2_5_NATIVE_AUDIO_FALLBACK,
        MODEL_GEMINI_4_LIVE_TRANSLATE,
        MODEL_GEMINI_3_5_TRANSCRIBE_LIVE,
        MODEL_GEMINI_3_5_LIVE_TRANSLATE
    )

    fun normalizeModelSelection(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals(ENGINE_MODE_AUTO_BEST, ignoreCase = true)) {
            return ENGINE_MODE_AUTO_BEST
        }
        return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
    }

    fun shortModelId(model: String?): String {
        val clean = model?.trim().orEmpty()
        if (clean.equals(ENGINE_MODE_AUTO_BEST, ignoreCase = true)) return ENGINE_MODE_AUTO_BEST
        return clean.removePrefix("models/")
    }

    fun isValidModelSelection(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        if (trimmed.equals(ENGINE_MODE_AUTO_BEST, ignoreCase = true)) return true
        val normalized = normalizeModelSelection(trimmed)
        if (SUPPORTED_MODELS.contains(normalized)) return true
        // Allow dynamically discovered Gemini Live models from /v1beta/models
        val shortName = shortModelId(normalized).lowercase()
        return shortName.startsWith("gemini-") &&
            (shortName.contains("live") || shortName.contains("native-audio") || shortName.contains("streaming"))
    }

    fun getModelDisplayName(model: String?): String = when (normalizeModelSelection(model)) {
        ENGINE_MODE_AUTO_BEST -> "Auto-Best Live Engine (Smart Failover)"
        MODEL_GEMINI_4_LIVE -> "gemini-4-live (Flagship Full-Duplex Multimodal)"
        MODEL_GEMINI_4_LIVE_TRANSLATE -> "gemini-4-live-translate (Real-Time Voice Translation)"
        MODEL_GEMINI_3_8_LIVE -> "gemini-3.8-live (Multimodal Live)"
        MODEL_GEMINI_3_8_LIVE_EXTENDED -> "gemini-3.8-live-extended-thinking (Deep Live Reasoning)"
        MODEL_GEMINI_3_1_FLASH_LIVE -> "gemini-3.1-flash-live-preview (Fast Multimodal Live)"
        MODEL_GEMINI_3_5_TRANSCRIBE_LIVE -> "gemini-3.5-transcribe-live (Live Audio Transcription)"
        MODEL_GEMINI_3_5_LIVE_TRANSLATE -> "gemini-3.5-live-translate-preview (Live Translation)"
        MODEL_GEMINI_2_5_NATIVE_AUDIO_LATEST -> "gemini-2.5-flash-native-audio-latest (Native Audio)"
        MODEL_GEMINI_2_5_NATIVE_AUDIO -> "gemini-2.5-flash-native-audio-preview-12-2025"
        MODEL_GEMINI_2_5_NATIVE_AUDIO_FALLBACK -> "gemini-2.5-flash-native-audio-preview-09-2025"
        else -> shortModelId(model).ifBlank { "Auto-Best Live Engine" }
    }

    const val DEFAULT_VOICE = "Orus"

    val SUPPORTED_VOICES = listOf(
        "Orus",
        "Aoede",
        "Kore",
        "Fenrir",
        "Charon",
        "Puck",
        "Leda",
        "Zephyr"
    )

    // 4 Living Personas
    const val PERSONA_JARVIS = "Jarvis"
    const val PERSONA_SARA = "Sara"
    const val PERSONA_FRIDAY = "Friday"
    const val PERSONA_VENOM = "Venom"

    const val DEFAULT_PERSONA = PERSONA_JARVIS

    const val PERSONALITY_GIRLFRIEND = "Girlfriend Mode"
    const val PERSONALITY_COMPANION = "Companion Mode"
    const val PERSONALITY_PROFESSIONAL = "Professional Mode"
    const val PERSONALITY_FOCUS = "Focus Mode"
    const val PERSONALITY_ASSISTANT = "Assistant Mode"

    val CORE_PERSONAS = listOf(
        PERSONA_JARVIS,
        PERSONA_SARA,
        PERSONA_FRIDAY,
        PERSONA_VENOM
    )

    val SUPPORTED_PERSONALITIES = listOf(
        PERSONA_JARVIS,
        PERSONA_SARA,
        PERSONA_FRIDAY,
        PERSONA_VENOM,
        PERSONALITY_ASSISTANT,
        PERSONALITY_COMPANION,
        PERSONALITY_FOCUS,
        PERSONALITY_GIRLFRIEND,
        PERSONALITY_PROFESSIONAL
    )

    fun normalizePersona(raw: String?): String {
        val clean = raw?.trim()?.lowercase() ?: return DEFAULT_PERSONA
        return when {
            clean.contains("jarvis") || clean.contains("j.a.r.v.i.s") -> PERSONA_JARVIS
            clean.contains("sara") || clean.contains("sarah") || clean.contains("companion") || clean.contains("girlfriend") || clean.contains("friend") -> PERSONA_SARA
            clean.contains("venom") || clean.contains("symbiote") || clean.contains("buddy") -> PERSONA_VENOM
            clean.contains("friday") || clean.contains("f.r.i.d.a.y") || clean.contains("assistant") || clean.contains("focus") || clean.contains("professional") -> PERSONA_FRIDAY
            else -> DEFAULT_PERSONA
        }
    }

    fun getDisplayNameForPersona(persona: String?): String {
        return when (normalizePersona(persona)) {
            PERSONA_JARVIS -> "J.A.R.V.I.S."
            PERSONA_SARA -> "Sara"
            PERSONA_FRIDAY -> "F.R.I.D.A.Y."
            PERSONA_VENOM -> "Venom"
            else -> "J.A.R.V.I.S."
        }
    }

    fun getVoiceForPersona(persona: String?): String {
        return when (normalizePersona(persona)) {
            PERSONA_JARVIS -> "Orus"    // Refined, poised, deeply warm & witty masculine AI voice
            PERSONA_SARA -> "Aoede"     // Emotionally expressive, warm, playful Hinglish female companion voice
            PERSONA_FRIDAY -> "Kore"    // Crisp, tactical, fiercely loyal female partner voice
            PERSONA_VENOM -> "Fenrir"   // Raw, gritty, chaotic-loyal symbiote voice
            else -> DEFAULT_VOICE
        }
    }

    fun getUserTitleForPersona(persona: String?, userName: String = ""): String {
        val cleanName = userName.trim()
        return when (normalizePersona(persona)) {
            PERSONA_JARVIS -> cleanName.ifBlank { "Sir" }
            PERSONA_SARA -> cleanName.ifBlank { "Yaar" }
            PERSONA_FRIDAY -> "Boss"
            PERSONA_VENOM -> "Host"
            else -> cleanName.ifBlank { "Sir" }
        }
    }

    const val DEFAULT_API_BASE_URL = "https://generativelanguage.googleapis.com"
    const val WS_PATH = "/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val WS_BASE_URL = "wss://generativelanguage.googleapis.com$WS_PATH"
    const val SESSION_RENEWAL_MS = 9 * 60 * 1000L // 9 minutes
}
