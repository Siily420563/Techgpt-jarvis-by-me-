package com.jarvis.assistant.data.model

object GeminiConstants {
    // Verified, active public Gemini Live API (v1beta BidiGenerateContent) multimodal models
    // Ordered from latest flagship multimodal Live model to proven native-audio fallbacks
    const val MODEL_GEMINI_3_1_FLASH_LIVE = "models/gemini-3.1-flash-live-preview"
    const val MODEL_GEMINI_2_5_NATIVE_AUDIO = "models/gemini-2.5-flash-native-audio-preview-12-2025"
    const val MODEL_GEMINI_2_5_NATIVE_AUDIO_FALLBACK = "models/gemini-2.5-flash-native-audio-preview-09-2025"

    const val DEFAULT_MODEL = MODEL_GEMINI_3_1_FLASH_LIVE

    val SUPPORTED_MODELS = listOf(
        MODEL_GEMINI_3_1_FLASH_LIVE,
        MODEL_GEMINI_2_5_NATIVE_AUDIO,
        MODEL_GEMINI_2_5_NATIVE_AUDIO_FALLBACK
    )

    fun getModelDisplayName(model: String?): String = when (model) {
        MODEL_GEMINI_3_1_FLASH_LIVE -> "Gemini 3.1 Flash Live (Latest Multimodal)"
        MODEL_GEMINI_2_5_NATIVE_AUDIO -> "Gemini 2.5 Flash Native Audio (Dec 2025)"
        MODEL_GEMINI_2_5_NATIVE_AUDIO_FALLBACK -> "Gemini 2.5 Flash Native Audio (Sep 2025)"
        else -> "Gemini 3.1 Flash Live (Latest Multimodal)"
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

    const val WS_BASE_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val SESSION_RENEWAL_MS = 9 * 60 * 1000L // 9 minutes
}
