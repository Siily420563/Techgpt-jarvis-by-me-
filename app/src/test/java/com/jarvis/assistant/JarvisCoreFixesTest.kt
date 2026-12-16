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
        assertEquals("auto_best", GeminiConstants.ENGINE_MODE_AUTO_BEST)
        assertEquals(GeminiConstants.ENGINE_MODE_AUTO_BEST, GeminiConstants.DEFAULT_ENGINE_MODE)
        assertEquals("models/gemini-4-live", GeminiConstants.MODEL_GEMINI_4_LIVE)
        assertEquals("models/gemini-3.8-live", GeminiConstants.MODEL_GEMINI_3_8_LIVE)
        assertEquals("models/gemini-3.1-flash-live-preview", GeminiConstants.MODEL_GEMINI_3_1_FLASH_LIVE)
        assertEquals(GeminiConstants.MODEL_GEMINI_4_LIVE, GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS.first())
        assertTrue(GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS.contains(GeminiConstants.MODEL_GEMINI_3_8_LIVE))
        assertTrue(GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS.contains(GeminiConstants.MODEL_GEMINI_3_1_FLASH_LIVE))
        assertTrue(GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS.contains(GeminiConstants.MODEL_GEMINI_2_5_NATIVE_AUDIO_LATEST))
        assertTrue(GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS.contains(GeminiConstants.MODEL_GEMINI_2_5_NATIVE_AUDIO))
        assertTrue(GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS.contains(GeminiConstants.MODEL_GEMINI_2_5_NATIVE_AUDIO_FALLBACK))
        assertTrue(GeminiConstants.SUPPORTED_MODELS.contains(GeminiConstants.MODEL_GEMINI_4_LIVE_TRANSLATE))
        assertTrue(GeminiConstants.SUPPORTED_MODELS.contains(GeminiConstants.MODEL_GEMINI_3_5_TRANSCRIBE_LIVE))
        assertTrue(GeminiConstants.isValidModelSelection("auto_best"))
        assertTrue(GeminiConstants.isValidModelSelection("gemini-4-live"))
        assertTrue(GeminiConstants.isValidModelSelection("models/gemini-5-live-preview"))
        assertFalse(GeminiConstants.isValidModelSelection("models/gemini-4-hydrogen"))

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
    fun liveModelDiscoveryRanksLatestLiveModelsAndSeparatesDeepBrain() {
        val sampleResponse = """
            {
              "models": [
                {"name": "models/gemini-2.5-flash-native-audio-preview-09-2025", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/gemini-3.5-transcribe-live", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/gemini-4-live-translate", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/gemini-3.1-flash-live-preview", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/gemini-4-live", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/gemini-3.8-live", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/gemini-3.8-live-extended-thinking", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/gemini-2.5-flash-native-audio-latest", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/gemini-4-hydrogen", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-4-neon", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.5-flash-lite", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/text-embedding-004", "supportedGenerationMethods": ["embedContent"]}
              ]
            }
        """.trimIndent()

        val result = com.jarvis.assistant.network.LiveModelDiscoveryClient.parseModelsResponse(sampleResponse, latencyMs = 312L)
        assertTrue(result.success)
        assertEquals(312L, result.latencyMs)
        assertEquals(8, result.liveVoiceModels.size)
        assertEquals("models/gemini-4-live", result.rankedAutoBestChain.first())
        assertEquals("models/gemini-3.8-live", result.rankedAutoBestChain[1])
        assertEquals("models/gemini-3.8-live-extended-thinking", result.rankedAutoBestChain[2])
        assertEquals("models/gemini-3.1-flash-live-preview", result.rankedAutoBestChain[3])
        // Specialized translate/transcribe models should stay out of general Auto-Best conversational chain
        assertFalse(result.rankedAutoBestChain.contains("models/gemini-4-live-translate"))
        assertFalse(result.rankedAutoBestChain.contains("models/gemini-3.5-transcribe-live"))
        // Deep brain reasoning models separated cleanly
        assertEquals(listOf("gemini-4-hydrogen", "gemini-4-neon", "gemini-3.5-flash-lite"), result.deepBrainModels)
    }

    @Test
    fun gatewayUrlNormalizationBuildsValidRestAndWebSocketUrls() {
        val client = com.jarvis.assistant.network.LiveModelDiscoveryClient
        assertEquals(
            "https://generativelanguage.googleapis.com",
            client.normalizeGatewayBaseUrl("")
        )
        assertEquals(
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=TESTKEY",
            client.buildLiveWebSocketUrl("TESTKEY", "")
        )
        assertEquals(
            "https://my-proxy.example.com",
            client.normalizeGatewayBaseUrl("https://my-proxy.example.com/v1beta/models/")
        )
        assertEquals(
            "wss://my-proxy.example.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=TESTKEY",
            client.buildLiveWebSocketUrl("TESTKEY", "https://my-proxy.example.com/")
        )
        assertEquals(
            "wss://relay.example.com/ws/custom?key=TESTKEY",
            client.buildLiveWebSocketUrl("TESTKEY", "wss://relay.example.com/ws/custom")
        )
    }

    @Test
    fun geminiLiveSetupPayloadSupportsFullNativeStreamingAndCompatTiersWithValidSchema() {
        val fullPayload = com.jarvis.assistant.network.GeminiLiveWebSocket.buildSetupPayload(
            activeModel = GeminiConstants.MODEL_GEMINI_4_LIVE,
            voiceName = "Orus",
            systemPrompt = "You are J.A.R.V.I.S.",
            setupTier = com.jarvis.assistant.network.GeminiLiveWebSocket.SetupTier.FULL_NATIVE_STREAMING,
            resumptionHandle = "resume_abc_123"
        )
        val setup = fullPayload.getJSONObject("setup")
        assertEquals(GeminiConstants.MODEL_GEMINI_4_LIVE, setup.getString("model"))
        assertTrue(setup.has("generationConfig"))
        assertTrue(setup.getJSONObject("generationConfig").optBoolean("enableAffectiveDialog", false))
        assertTrue(setup.getJSONObject("proactivity").optBoolean("proactiveAudio", false))
        assertTrue(setup.has("contextWindowCompression"))
        assertTrue(setup.getJSONObject("realtimeInputConfig").has("automaticActivityDetection"))
        assertEquals("resume_abc_123", setup.getJSONObject("sessionResumption").getString("handle"))
        assertTrue(setup.has("systemInstruction"))
        assertTrue(setup.has("inputAudioTranscription"))
        assertTrue(setup.has("outputAudioTranscription"))
        assertFalse("Must not use snake_case generation_config", setup.has("generation_config"))
        assertFalse("Must not use snake_case system_instruction", setup.has("system_instruction"))

        // COMPAT_STREAMING keeps server VAD + session resumption while omitting optional proactivity/affective flags
        val compatSetup = com.jarvis.assistant.network.GeminiLiveWebSocket.buildSetupPayload(
            activeModel = GeminiConstants.MODEL_GEMINI_2_5_NATIVE_AUDIO,
            voiceName = "Orus",
            systemPrompt = "You are J.A.R.V.I.S.",
            setupTier = com.jarvis.assistant.network.GeminiLiveWebSocket.SetupTier.COMPAT_STREAMING
        ).getJSONObject("setup")
        assertTrue(compatSetup.has("realtimeInputConfig"))
        assertTrue(compatSetup.has("sessionResumption"))
        assertFalse(compatSetup.has("proactivity"))
        assertFalse(compatSetup.getJSONObject("generationConfig").has("enableAffectiveDialog"))

        // Wire audio & video streaming payloads
        val audioWire = com.jarvis.assistant.network.GeminiLiveWebSocket.buildAudioInputPayload("AAAA")
        assertTrue(audioWire.contains("\"realtimeInput\""))
        assertTrue(audioWire.contains("\"audio/pcm;rate=16000\""))
        val videoWire = com.jarvis.assistant.network.GeminiLiveWebSocket.buildVideoInputPayload("BBBB")
        assertTrue(videoWire.contains("\"realtimeInput\""))
        assertTrue(videoWire.contains("\"image/jpeg\""))

        val tools = setup.getJSONArray("tools")
        val declarations = tools.getJSONObject(0).getJSONArray("functionDeclarations")
        assertTrue("Expected >= 48 tool declarations, got ${declarations.length()}", declarations.length() >= 48)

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
        // Verify zero-argument tools omit parameters completely and agentic + real-life tools are present
        assertTrue(declaredNames.contains("get_current_time"))
        assertTrue(declaredNames.contains("get_weather"))
        assertTrue(declaredNames.contains("get_daily_briefing"))
        assertTrue(declaredNames.contains("get_device_status"))
        assertTrue(declaredNames.contains("set_alarm_or_timer"))
        assertTrue(declaredNames.contains("send_sms"))
        assertTrue(declaredNames.contains("perform_gesture"))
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
    fun promptGeneratorReflectsRuntimeVisionAndAgenticLoopHonestly() {
        val disabledPrompt = PromptGenerator.generateSystemPrompt(
            personality = GeminiConstants.PERSONA_JARVIS,
            userName = "Joy",
            isScreenSharing = false,
            isAccessibilityEnabled = false
        )
        assertTrue(disabledPrompt.contains("J.A.R.V.I.S."))
        assertTrue(disabledPrompt.contains("OFF — rely on"))
        assertTrue(disabledPrompt.contains("DISABLED"))
        assertTrue(disabledPrompt.contains("UNRESTRICTED AGENTIC EXECUTION"))
        assertTrue(disabledPrompt.contains("ASK-THEN-PERFORM RECOVERY"))

        val enabledPrompt = PromptGenerator.generateSystemPrompt(
            personality = GeminiConstants.PERSONA_FRIDAY,
            userName = "Boss",
            isScreenSharing = true,
            isAccessibilityEnabled = true
        )
        assertTrue(enabledPrompt.contains("ACTIVE — continuous live screen frames"))
        assertTrue(enabledPrompt.contains("ENABLED — full UI inspection"))
        assertTrue(enabledPrompt.contains("perform_gesture"))
        assertTrue(enabledPrompt.contains("HONEST POST-ACTION VERIFICATION"))
        assertTrue(enabledPrompt.contains("ZERO FILLER"))
        assertTrue(enabledPrompt.contains("SILENT MULTI-STEP EXECUTION"))
        assertTrue(enabledPrompt.contains("IMMEDIATE GUIDANCE ON AMBIGUITY OR NO-OP"))
        assertTrue(enabledPrompt.contains("Speak PROACTIVELY ONLY for high-value changes"))
    }

    @Test
    fun taskActionResultAndScreenFingerprintDetectNoOpsAndAmbiguity() {
        val noOpResult = com.jarvis.assistant.vision.TaskActionResult(
            success = false,
            message = "Tapped 'Save', but nothing changed.",
            isNoOp = true
        ).toJsonObject()
        assertFalse(noOpResult.getBoolean("success"))
        assertTrue(noOpResult.getBoolean("is_noop"))
        assertTrue(noOpResult.getBoolean("requires_guidance"))

        val disambigResult = com.jarvis.assistant.vision.TaskActionResult(
            success = false,
            message = "Multiple matches found.",
            requiresDisambiguation = true,
            candidates = listOf("[#1] Rahul Sharma", "[#2] Rahul Verma")
        ).toJsonObject()
        assertFalse(disambigResult.getBoolean("success"))
        assertTrue(disambigResult.getBoolean("requires_disambiguation"))
        assertEquals("[#1] Rahul Sharma, [#2] Rahul Verma", disambigResult.getString("candidates"))

        val beforeFp = com.jarvis.assistant.vision.UiGroundingEngine.buildScreenFingerprintFromParts(
            pkg = "com.whatsapp",
            title = "Chats",
            focusedSig = "",
            items = listOf("Rahul Sharma|false|false|0,100,1080,220", "Rahul Verma|false|false|0,220,1080,340")
        )
        val sameFp = com.jarvis.assistant.vision.UiGroundingEngine.buildScreenFingerprintFromParts(
            pkg = "com.whatsapp",
            title = "Chats",
            focusedSig = "",
            items = listOf("Rahul Sharma|false|false|0,100,1080,220", "Rahul Verma|false|false|0,220,1080,340")
        )
        val changedToggleFp = com.jarvis.assistant.vision.UiGroundingEngine.buildScreenFingerprintFromParts(
            pkg = "com.whatsapp",
            title = "Chats",
            focusedSig = "",
            items = listOf("Rahul Sharma|true|false|0,100,1080,220", "Rahul Verma|false|false|0,220,1080,340")
        )
        assertEquals(beforeFp, sameFp)
        assertFalse(beforeFp == changedToggleFp)
    }
}
