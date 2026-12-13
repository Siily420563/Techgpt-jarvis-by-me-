package com.jarvis.assistant

import com.jarvis.assistant.audio.AudioUtils
import com.jarvis.assistant.automation.safety.ExecutionSafetyGate
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.util.PromptGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class JarvisCoreFixesTest {

    @Before
    fun setUp() {
        ExecutionSafetyGate.clearPendingConfirmation()
    }

    private fun generateSinePcm16(amplitude: Int, freqHz: Double = 440.0, sampleRate: Int = 16000, samples: Int = 320): ByteArray {
        val bytes = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val sample = (amplitude * sin(2.0 * PI * freqHz * i / sampleRate)).toInt().coerceIn(-32767, 32767)
            bytes[i * 2] = (sample and 0xFF).toByte()
            bytes[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    @Test
    fun verifiedMultimodalLiveModelsAndFourPersonasAreConfigured() {
        assertEquals("models/gemini-3.1-flash-live-preview", GeminiConstants.MODEL_GEMINI_3_1_FLASH_LIVE)
        assertEquals(GeminiConstants.MODEL_GEMINI_3_1_FLASH_LIVE, GeminiConstants.DEFAULT_MODEL)
        assertEquals(GeminiConstants.MODEL_GEMINI_3_1_FLASH_LIVE, GeminiConstants.SUPPORTED_MODELS.first())
        assertTrue(GeminiConstants.SUPPORTED_MODELS.contains(GeminiConstants.MODEL_GEMINI_2_5_NATIVE_AUDIO))
        assertTrue(GeminiConstants.SUPPORTED_MODELS.contains(GeminiConstants.MODEL_GEMINI_2_5_NATIVE_AUDIO_FALLBACK))

        // No fake / non-existent model IDs may exist in SUPPORTED_MODELS
        assertTrue(GeminiConstants.SUPPORTED_MODELS.none {
            it.contains("hydrogen", ignoreCase = true) ||
                it.contains("gemini-4", ignoreCase = true) ||
                it.contains("gemini-3.8", ignoreCase = true)
        })

        // 4 living personas with distinct voices
        assertEquals(GeminiConstants.PERSONA_JARVIS, GeminiConstants.DEFAULT_PERSONA)
        assertEquals("Orus", GeminiConstants.getVoiceForPersona("Jarvis"))
        assertEquals("Aoede", GeminiConstants.getVoiceForPersona("Sara"))
        assertEquals("Kore", GeminiConstants.getVoiceForPersona("Friday"))
        assertEquals("Fenrir", GeminiConstants.getVoiceForPersona("Venom"))
        assertEquals("Jarvis", GeminiConstants.normalizePersona("J.A.R.V.I.S."))
        assertEquals("Friday", GeminiConstants.normalizePersona("F.R.I.D.A.Y."))
    }

    @Test
    fun geminiLiveSetupPayloadUsesStrictV1BetaCamelCaseAndZeroEmptyPropertiesObjects() {
        val payload = com.jarvis.assistant.network.GeminiLiveWebSocket.buildSetupPayload(
            activeModel = GeminiConstants.DEFAULT_MODEL,
            voiceName = "Orus",
            systemPrompt = "You are J.A.R.V.I.S.",
            minimalMode = false
        )
        val setup = payload.getJSONObject("setup")
        assertEquals(GeminiConstants.DEFAULT_MODEL, setup.getString("model"))
        assertTrue(setup.has("generationConfig"))
        assertTrue(setup.has("systemInstruction"))
        assertTrue(setup.has("inputAudioTranscription"))
        assertTrue(setup.has("outputAudioTranscription"))
        assertFalse("Must not use snake_case generation_config", setup.has("generation_config"))
        assertFalse("Must not use snake_case system_instruction", setup.has("system_instruction"))

        val tools = setup.getJSONArray("tools")
        val declarations = tools.getJSONObject(0).getJSONArray("functionDeclarations")
        assertTrue("Expected >= 40 tool declarations, got ${declarations.length()}", declarations.length() >= 40)

        val declaredNames = mutableSetOf<String>()
        for (i in 0 until declarations.length()) {
            val decl = declarations.getJSONObject(i)
            val name = decl.getString("name")
            declaredNames.add(name)
            if (decl.has("parameters")) {
                val params = decl.getJSONObject("parameters")
                if (params.optString("type") == "OBJECT") {
                    val props = params.optJSONObject("properties")
                    assertTrue(
                        "Tool '$name' declares OBJECT parameters with empty properties (causes Gemini Live 1007 rejection)",
                        props != null && props.length() > 0
                    )
                }
            }
        }
        // Verify zero-argument tools omit parameters completely and new real-life tools are present
        assertTrue(declaredNames.contains("get_current_time"))
        assertTrue(declaredNames.contains("get_weather"))
        assertTrue(declaredNames.contains("get_daily_briefing"))
        assertTrue(declaredNames.contains("get_device_status"))
        assertTrue(declaredNames.contains("set_alarm_or_timer"))
        assertTrue(declaredNames.contains("send_sms"))
    }

    @Test
    fun notificationTriagePrioritizesOtpAndVipWhileFilteringPromos() {
        val otpLevel = com.jarvis.assistant.automation.notification.JarvisNotificationManager.classifyNotificationPriority(
            appName = "Messages",
            packageName = "com.google.android.apps.messaging",
            senderTitle = "VM-HDFCBK",
            messageText = "Your OTP for UPI login is 482910",
            canReplyInline = false
        )
        assertEquals(
            com.jarvis.assistant.automation.notification.JarvisNotificationManager.TriageLevel.CRITICAL,
            otpLevel
        )

        val momLevel = com.jarvis.assistant.automation.notification.JarvisNotificationManager.classifyNotificationPriority(
            appName = "WhatsApp",
            packageName = "com.whatsapp",
            senderTitle = "Mom",
            messageText = "Khana kha liya?",
            canReplyInline = true
        )
        assertEquals(
            com.jarvis.assistant.automation.notification.JarvisNotificationManager.TriageLevel.CRITICAL,
            momLevel
        )

        val friendLevel = com.jarvis.assistant.automation.notification.JarvisNotificationManager.classifyNotificationPriority(
            appName = "WhatsApp",
            packageName = "com.whatsapp",
            senderTitle = "Rahul",
            messageText = "Bro gym chal raha hai?",
            canReplyInline = true
        )
        assertEquals(
            com.jarvis.assistant.automation.notification.JarvisNotificationManager.TriageLevel.NORMAL,
            friendLevel
        )

        val promoLevel = com.jarvis.assistant.automation.notification.JarvisNotificationManager.classifyNotificationPriority(
            appName = "Messages",
            packageName = "com.google.android.apps.messaging",
            senderTitle = "AD-MYNTRA",
            messageText = "Flash Sale! Flat 50% off + cashback coupon. Shop now!",
            canReplyInline = false
        )
        assertEquals(
            com.jarvis.assistant.automation.notification.JarvisNotificationManager.TriageLevel.NOISE,
            promoLevel
        )
    }

    @Test
    fun audioRmsNormalizationLeavesHeadroomBetweenBleedAndDirectSpeech() {
        val silence = ByteArray(640)
        assertEquals(0f, AudioUtils.calculateRmsNormalized(silence, silence.size), 0.0001f)

        // Typical speaker bleed (~1500 peak -> ~1060 RMS): should stay well below 0.30f (not saturate)
        val speakerBleed = generateSinePcm16(amplitude = 1500)
        val bleedAmp = AudioUtils.calculateRmsNormalized(speakerBleed, speakerBleed.size)
        assertTrue("Speaker bleed amp=$bleedAmp should stay below 0.25f", bleedAmp in 0.05f..0.25f)

        // Direct near-field user speech (~9000 peak -> ~6364 RMS): clearly above bleed and below clip
        val directVoice = generateSinePcm16(amplitude = 9000)
        val voiceAmp = AudioUtils.calculateRmsNormalized(directVoice, directVoice.size)
        assertTrue("Direct voice amp=$voiceAmp should be > 0.70f", voiceAmp > 0.70f)

        val freq = AudioUtils.analyzeFrequency(directVoice, directVoice.size, 16000)
        assertTrue("Analyzed amplitude should match RMS", freq.amplitude > 0.70f)
        assertTrue("Analyzed pitch should be in voice band", freq.pitchHz in 300f..650f)
    }

    @Test
    fun executionSafetyGateConfirmsPaymentsSingleUseOnlyAndRejectsStrayYes() {
        // 1. Stray "yes" when nothing is pending must NOT pre-approve later payments
        assertFalse(ExecutionSafetyGate.hasPendingConfirmation())
        assertFalse(ExecutionSafetyGate.consumeMatchingConfirmation("yes"))

        // 2. Non-payment UI element is allowed immediately
        val (searchAllowed, searchWarning) = ExecutionSafetyGate.evaluateUiClickSafety("Search")
        assertTrue(searchAllowed)
        assertEquals(null, searchWarning)

        // 3. Payment / checkout UI targets must block and stage pending confirmation
        for (target in listOf("Pay ₹500", "Proceed to Pay", "UPI PIN", "Place Order")) {
            ExecutionSafetyGate.clearPendingConfirmation()
            val (allowed, warning) = ExecutionSafetyGate.evaluateUiClickSafety(target)
            assertFalse("Expected '$target' to require confirmation", allowed)
            assertTrue("Expected warning for '$target'", !warning.isNullOrBlank())
            assertTrue(ExecutionSafetyGate.hasPendingConfirmation())
        }

        // 4. Confirming once unlocks ONE matching click, then re-locks
        ExecutionSafetyGate.clearPendingConfirmation()
        assertFalse(ExecutionSafetyGate.evaluateUiClickSafety("Pay ₹500").first)
        assertTrue(ExecutionSafetyGate.consumeMatchingConfirmation("haan pay kar do"))
        assertTrue(ExecutionSafetyGate.evaluateUiClickSafety("Pay ₹500").first)
        // Token was single-use: clicking again must require fresh confirmation
        assertFalse(ExecutionSafetyGate.evaluateUiClickSafety("Pay ₹500").first)

        // 5. Rejection speech cancels pending confirmation and keeps payment blocked
        assertFalse(ExecutionSafetyGate.consumeMatchingConfirmation("nahi cancel karo"))
        assertFalse(ExecutionSafetyGate.hasPendingConfirmation())
        assertFalse(ExecutionSafetyGate.evaluateUiClickSafety("Pay ₹500").first)
    }

    @Test
    fun promptGeneratorReflectsRuntimeVisionAndAccessibilityCapabilitiesHonestly() {
        val disabledPrompt = PromptGenerator.generateSystemPrompt(
            personality = GeminiConstants.PERSONA_JARVIS,
            userName = "Joy",
            isScreenSharing = false,
            isAccessibilityEnabled = false
        )
        assertTrue(disabledPrompt.contains("J.A.R.V.I.S."))
        assertTrue(disabledPrompt.contains("OFF — rely only on"))
        assertTrue(disabledPrompt.contains("DISABLED"))
        assertFalse(disabledPrompt.contains("NEVER SAY \"I CAN'T\""))

        val enabledPrompt = PromptGenerator.generateSystemPrompt(
            personality = GeminiConstants.PERSONA_FRIDAY,
            userName = "Boss",
            isScreenSharing = true,
            isAccessibilityEnabled = true
        )
        assertTrue(enabledPrompt.contains("ACTIVE — you can see live screen frames"))
        assertTrue(enabledPrompt.contains("ENABLED — UI inspection"))
        assertTrue(enabledPrompt.contains("HONEST POST-ACTION VERIFICATION"))
    }
}
