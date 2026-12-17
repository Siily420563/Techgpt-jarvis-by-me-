package com.jarvis.assistant.network

import android.util.Base64
import android.util.Log
import com.jarvis.assistant.data.model.GeminiConstants
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GeminiLiveWebSocket(
    private val apiKey: String,
    private val model: String,
    private val voiceName: String,
    @Volatile private var systemPrompt: String,
    private val listener: Listener,
    private val fallbackModels: List<String> = emptyList(),
    private val customGatewayUrl: String = ""
) {
    enum class SetupTier {
        FULL_NATIVE_STREAMING,
        COMPAT_STREAMING,
        MINIMAL
    }

    data class ConnectionDiagnosticResult(
        val success: Boolean,
        val activeModel: String,
        val pingMs: Long,
        val liveVoiceModels: List<String>,
        val deepBrainModels: List<String>,
        val message: String
    )

    interface Listener {
        fun onConnectionStateChanged(status: String)
        fun onAudioDataReceived(pcmData: ByteArray)
        fun onAssistantTextReceived(textChunk: String)
        fun onUserTextReceived(textChunk: String)
        fun onInterrupted()
        fun onTurnCompleted()
        fun onError(message: String)
        fun onToolCall(callId: String, name: String, args: JSONObject)
        fun onActiveModelVerified(modelName: String, setupTier: SetupTier) {}
        fun onBeforeSessionRenewal() {}
    }

    companion object {
        private const val TAG = "GeminiLiveWebSocket"
        private const val MAX_TRANSIENT_RETRIES = 5
        private const val SETUP_ACK_TIMEOUT_MS = 8_000L

        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .connectTimeout(12, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        private fun prop(type: String, description: String, enumValues: List<String>? = null): JSONObject =
            JSONObject().apply {
                put("type", type)
                put("description", description)
                if (!enumValues.isNullOrEmpty()) {
                    put("enum", JSONArray().apply { enumValues.forEach { put(it) } })
                }
            }

        private fun arrayProp(itemType: String, description: String): JSONObject =
            JSONObject().apply {
                put("type", "ARRAY")
                put("description", description)
                put("items", JSONObject().put("type", itemType))
            }

        /**
         * Builds a valid Gemini Live API (v1beta) function declaration.
         * CRITICAL: Zero-argument tools MUST NOT include `"parameters": { "type": "OBJECT", "properties": {} }`
         * because Gemini Live strictly rejects empty `properties` on `OBJECT` types with WebSocket close `1007`.
         */
        private fun func(
            name: String,
            description: String,
            properties: Map<String, JSONObject> = emptyMap(),
            required: List<String> = emptyList()
        ): JSONObject = JSONObject().apply {
            put("name", name)
            put("description", description)
            if (properties.isNotEmpty()) {
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        properties.forEach { (k, v) -> put(k, v) }
                    })
                    if (required.isNotEmpty()) {
                        put("required", JSONArray().apply { required.forEach { put(it) } })
                    }
                })
            }
        }

        /**
         * Builds the canonical pure-camelCase v1beta BidiGenerateContentSetup payload.
         * Supports 3-tier capability negotiation:
         * - FULL_NATIVE_STREAMING: continuous full-duplex server VAD, proactiveAudio, affective dialog,
         *   sliding-window context compression, session resumption, and dual transcriptions.
         * - COMPAT_STREAMING: continuous server VAD, session resumption, and transcriptions without
         *   experimental flags that older models may reject.
         * - MINIMAL: baseline AUDIO + voice + tools fallback.
         */
        fun buildSetupPayload(
            activeModel: String,
            voiceName: String,
            systemPrompt: String,
            minimalMode: Boolean = false,
            setupTier: SetupTier = if (minimalMode) SetupTier.MINIMAL else SetupTier.FULL_NATIVE_STREAMING,
            resumptionHandle: String? = null
        ): JSONObject {
            val refreshedPrompt = try {
                val freshIstTime = com.jarvis.assistant.util.IndianCalendarHelper.getCurrentIstDateTimeString()
                systemPrompt.replace(
                    Regex("- Current Indian Standard Time \\(IST - Asia/Kolkata, UTC\\+05:30\\): .*"),
                    "- Current Indian Standard Time (IST - Asia/Kolkata, UTC+05:30): $freshIstTime"
                )
            } catch (_: Exception) {
                systemPrompt
            }

            return JSONObject().apply {
                put("setup", JSONObject().apply {
                    put("model", activeModel)
                    put("systemInstruction", JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", refreshedPrompt)))
                    })
                    put("generationConfig", JSONObject().apply {
                        put("responseModalities", JSONArray().put("AUDIO"))
                        put("speechConfig", JSONObject().apply {
                            put("voiceConfig", JSONObject().apply {
                                put("prebuiltVoiceConfig", JSONObject().apply {
                                    put("voiceName", voiceName.ifBlank { GeminiConstants.DEFAULT_VOICE })
                                })
                            })
                        })
                        if (setupTier != SetupTier.MINIMAL) {
                            put("temperature", 0.65)
                        }
                        if (setupTier == SetupTier.FULL_NATIVE_STREAMING) {
                            put("enableAffectiveDialog", true)
                        }
                    })
                    if (setupTier == SetupTier.FULL_NATIVE_STREAMING) {
                        put("proactivity", JSONObject().apply {
                            put("proactiveAudio", true)
                        })
                        put("contextWindowCompression", JSONObject().apply {
                            put("slidingWindow", JSONObject())
                        })
                    }
                    if (setupTier != SetupTier.MINIMAL) {
                        put("realtimeInputConfig", JSONObject().apply {
                            put("automaticActivityDetection", JSONObject().apply {
                                put("disabled", false)
                                put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                                put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                                put("prefixPaddingMs", 120)
                                put("silenceDurationMs", 420)
                            })
                        })
                        put("sessionResumption", JSONObject().apply {
                            if (!resumptionHandle.isNullOrBlank()) {
                                put("handle", resumptionHandle)
                            }
                        })
                        put("inputAudioTranscription", JSONObject())
                        put("outputAudioTranscription", JSONObject())
                    }
                    put("tools", JSONArray().put(JSONObject().apply {
                        put("functionDeclarations", buildFunctionDeclarations())
                    }))
                })
            }
        }

        fun buildAudioInputPayload(base64Audio: String): String =
            "{\"realtimeInput\":{\"audio\":{\"mimeType\":\"audio/pcm;rate=16000\",\"data\":\"$base64Audio\"}}}"

        fun buildVideoInputPayload(base64Image: String): String =
            "{\"realtimeInput\":{\"video\":{\"mimeType\":\"image/jpeg\",\"data\":\"$base64Image\"}}}"

        fun buildFunctionDeclarations(): JSONArray = JSONArray().apply {
            // 1. open_app
            put(func(
                name = "open_app",
                description = "Opens an installed Android app (e.g. YouTube, WhatsApp, Camera, Settings). Use app_number (1 or 2) for dual/cloned apps.",
                properties = mapOf(
                    "app_name" to prop("STRING", "Name of the app to open."),
                    "app_number" to prop("INTEGER", "Optional 1 or 2 for dual/cloned app instance.")
                ),
                required = listOf("app_name")
            ))

            // 2. open_website
            put(func(
                name = "open_website",
                description = "Opens one or more websites/URLs in Chrome in separate tabs.",
                properties = mapOf(
                    "urls" to arrayProp("STRING", "Website URLs or domain names to open in separate tabs."),
                    "query" to prop("STRING", "Optional single website URL or domain query.")
                )
            ))

            // 3. search_in_chrome
            put(func(
                name = "search_in_chrome",
                description = "Opens Google Chrome and searches a topic or opens a website URL.",
                properties = mapOf(
                    "query" to prop("STRING", "Search query or URL for Chrome.")
                ),
                required = listOf("query")
            ))

            // 4. search_and_play_youtube
            put(func(
                name = "search_and_play_youtube",
                description = "Plays a requested song or video immediately on YouTube (or the user's preferred music app). Use ONLY on an explicit play command; never during casual chat.",
                properties = mapOf(
                    "query" to prop("STRING", "Song or video query to play immediately.")
                ),
                required = listOf("query")
            ))

            // 5. search_youtube
            put(func(
                name = "search_youtube",
                description = "Searches YouTube and shows search results WITHOUT auto-playing. Use only when user explicitly asks to search without playing.",
                properties = mapOf(
                    "query" to prop("STRING", "Topic to search on YouTube.")
                ),
                required = listOf("query")
            ))

            // 6. youtube_accessibility_action
            put(func(
                name = "youtube_accessibility_action",
                description = "Performs an in-app YouTube action: skip_ad, like, subscribe, open_channel, fullscreen, or click_first.",
                properties = mapOf(
                    "action" to prop("STRING", "YouTube action to perform.", listOf("skip_ad", "like", "subscribe", "open_channel", "fullscreen", "click_first"))
                ),
                required = listOf("action")
            ))

            // 7. media_playback_control
            put(func(
                name = "media_playback_control",
                description = "Controls active media playback: play, pause, next, previous, or stop.",
                properties = mapOf(
                    "action" to prop("STRING", "Playback control action.", listOf("play", "pause", "next", "previous", "stop"))
                ),
                required = listOf("action")
            ))

            // 8. send_whatsapp_message
            put(func(
                name = "send_whatsapp_message",
                description = "Sends a WhatsApp message hands-free to a contact. Compose the message in natural 1st-person addressed directly to the recipient (never 3rd-person or filler like 'bol de ki').",
                properties = mapOf(
                    "recipient_name" to prop("STRING", "Contact name as spoken."),
                    "message" to prop("STRING", "Natural 1st-person message addressed directly to recipient."),
                    "app_number" to prop("INTEGER", "Optional 1 or 2 for dual WhatsApp."),
                    "confirmed" to prop("BOOLEAN", "True if user already confirmed an ambiguous recipient.")
                ),
                required = listOf("recipient_name", "message")
            ))

            // 9. whatsapp_call
            put(func(
                name = "whatsapp_call",
                description = "Places a WhatsApp voice or video call to a saved contact.",
                properties = mapOf(
                    "recipient_name" to prop("STRING", "Contact name to call."),
                    "call_type" to prop("STRING", "Call type: voice or video.", listOf("voice", "video")),
                    "app_number" to prop("INTEGER", "Optional 1 or 2 for dual WhatsApp."),
                    "confirmed" to prop("BOOLEAN", "True if user already confirmed.")
                ),
                required = listOf("recipient_name", "call_type")
            ))

            // 10. call_contact
            put(func(
                name = "call_contact",
                description = "Places a standard cellular phone call to a saved contact by name.",
                properties = mapOf(
                    "contact_name" to prop("STRING", "Saved contact name to call.")
                ),
                required = listOf("contact_name")
            ))

            // 11. send_sms
            put(func(
                name = "send_sms",
                description = "Sends a standard SMS text message to a saved contact by name (resolves contact and asks confirmation if ambiguous).",
                properties = mapOf(
                    "recipient_name" to prop("STRING", "Contact name or phone number."),
                    "message" to prop("STRING", "Natural 1st-person SMS message text.")
                ),
                required = listOf("recipient_name", "message")
            ))

            // 12. set_volume
            put(func(
                name = "set_volume",
                description = "Adjusts device media volume: increase, decrease, set, mute, unmute, or max.",
                properties = mapOf(
                    "action" to prop("STRING", "Volume action.", listOf("increase", "decrease", "set", "mute", "unmute", "max")),
                    "percentage" to prop("INTEGER", "Target volume percentage (0-100) when action is set.")
                ),
                required = listOf("action")
            ))

            // 13. set_brightness
            put(func(
                name = "set_brightness",
                description = "Adjusts screen brightness: increase, decrease, or set.",
                properties = mapOf(
                    "action" to prop("STRING", "Brightness action.", listOf("increase", "decrease", "set")),
                    "percentage" to prop("INTEGER", "Target brightness percentage (0-100) when action is set.")
                ),
                required = listOf("action")
            ))

            // 14. builtin_chrome_search
            put(func(
                name = "builtin_chrome_search",
                description = "Performs fast invisible background web research for live facts, scores, prices, or current events.",
                properties = mapOf(
                    "query" to prop("STRING", "Search query to look up on the web.")
                ),
                required = listOf("query")
            ))

            // 15. go_to_background (ZERO-ARG — no parameters block!)
            put(func(
                name = "go_to_background",
                description = "Puts the assistant into background wake-word standby mode when user says go to background, sleep, so jao, or standby. Never use for 'go to home screen' (use press_key home)."
            ))

            // 16. set_flashlight
            put(func(
                name = "set_flashlight",
                description = "Turns the phone's torch/flashlight on or off.",
                properties = mapOf(
                    "enabled" to prop("BOOLEAN", "True to turn torch on, false to turn it off.")
                ),
                required = listOf("enabled")
            ))

            // 17. click_ui_element
            put(func(
                name = "click_ui_element",
                description = "Clicks, long-presses, or toggles a visible UI button, chat, contact, link, tab, switch, or image thumbnail on screen.",
                properties = mapOf(
                    "target_name" to prop("STRING", "Visible label, text, or icon description to tap."),
                    "element_id" to prop("INTEGER", "Optional 1-based element ID from inspect_screen."),
                    "is_toggle" to prop("BOOLEAN", "True when flipping a switch or checkbox."),
                    "long_press" to prop("BOOLEAN", "True to long-press the target instead of a single tap."),
                    "description" to prop("STRING", "Optional visual context.")
                ),
                required = listOf("target_name")
            ))

            // 18. type_text
            put(func(
                name = "type_text",
                description = "Types text into a chat input, note, or search bar. Keep submit=false and clear_existing=false when drafting text unless user explicitly commands to send or replace.",
                properties = mapOf(
                    "text" to prop("STRING", "Text to type."),
                    "target_input_name" to prop("STRING", "Optional input field label/hint."),
                    "submit" to prop("BOOLEAN", "True only when submitting a search or user explicitly asked to send."),
                    "clear_existing" to prop("BOOLEAN", "Default false; true only when replacing existing text.")
                ),
                required = listOf("text")
            ))

            // 19. scroll_screen
            put(func(
                name = "scroll_screen",
                description = "Scrolls the active screen in a direction to inspect offscreen content.",
                properties = mapOf(
                    "direction" to prop("STRING", "Scroll direction.", listOf("down", "up", "left", "right")),
                    "distance" to prop("STRING", "Scroll step size.", listOf("small", "medium", "large"))
                ),
                required = listOf("direction")
            ))

            // 20. press_key
            put(func(
                name = "press_key",
                description = "Executes system navigation: back, home (keeps assistant active), or recents.",
                properties = mapOf(
                    "key" to prop("STRING", "Navigation key.", listOf("back", "home", "recents"))
                ),
                required = listOf("key")
            ))

            // 21. task_completed
            put(func(
                name = "task_completed",
                description = "Marks a multi-step UI task complete ONLY after the final goal is visibly achieved.",
                properties = mapOf(
                    "summary" to prop("STRING", "Concise summary of what was completed.")
                ),
                required = listOf("summary")
            ))

            // 22. inspect_screen (ZERO-ARG — no parameters block!)
            put(func(
                name = "inspect_screen",
                description = "Inspects the current phone screen in real time, returning foreground app, title, and visible UI elements with IDs."
            ))

            // 23. extract_fact
            put(func(
                name = "extract_fact",
                description = "Saves a personal fact, preference, habit, routine, or upcoming plan about the user to long-term Memory Core.",
                properties = mapOf(
                    "fact" to prop("STRING", "Clear concise fact to remember."),
                    "temporalType" to prop("STRING", "Temporal class.", listOf("Upcoming", "Past", "Recurring", "General")),
                    "resolvedTime" to prop("STRING", "Optional resolved absolute date/time."),
                    "topic" to prop("STRING", "Topic key (e.g. music_artist, beverage, profession, exam, birthday, location, routine_wake_up, general).")
                ),
                required = listOf("fact")
            ))

            // 24. read_notifications
            put(func(
                name = "read_notifications",
                description = "Reads recent triaged device notifications (WhatsApp, Telegram, SMS, Gmail, OTPs, etc.).",
                properties = mapOf(
                    "app_or_sender_filter" to prop("STRING", "Optional app or sender filter, or 'all'."),
                    "unread_only" to prop("BOOLEAN", "True for unread notifications only.")
                )
            ))

            // 25. stage_notification_reply
            put(func(
                name = "stage_notification_reply",
                description = "Stages an inline voice reply to a notification sender. Read back the reply and ask confirmation before calling confirm_notification_reply.",
                properties = mapOf(
                    "target_sender_or_app" to prop("STRING", "Sender name, app name, or 'last'."),
                    "reply_message" to prop("STRING", "Natural 1st-person reply message.")
                ),
                required = listOf("target_sender_or_app", "reply_message")
            ))

            // 26. confirm_notification_reply
            put(func(
                name = "confirm_notification_reply",
                description = "Dispatches (confirmed=true) or cancels (confirmed=false) the staged inline notification reply.",
                properties = mapOf(
                    "confirmed" to prop("BOOLEAN", "True to send now, false to cancel.")
                ),
                required = listOf("confirmed")
            ))

            // 27. add_schedule_item
            put(func(
                name = "add_schedule_item",
                description = "Adds a task, goal, event, or reminder to the personal calendar with a spoken voice reminder.",
                properties = mapOf(
                    "title" to prop("STRING", "Short title of the task, goal, event, or reminder."),
                    "description" to prop("STRING", "Optional details."),
                    "category" to prop("STRING", "Item type.", listOf("Task", "Goal", "Event", "Reminder")),
                    "scheduled_time" to prop("STRING", "ISO 8601 date-time or natural time phrase."),
                    "delay_minutes" to prop("INTEGER", "Optional relative minutes from now."),
                    "recurrence" to prop("STRING", "Recurrence pattern.", listOf("ONCE", "DAILY", "WEEKLY"))
                ),
                required = listOf("title")
            ))

            // 28. get_schedule_items
            put(func(
                name = "get_schedule_items",
                description = "Gets the user's scheduled tasks, goals, events, and reminders.",
                properties = mapOf(
                    "filter" to prop("STRING", "Filter window.", listOf("today", "upcoming"))
                )
            ))

            // 29. update_schedule_item
            put(func(
                name = "update_schedule_item",
                description = "Marks a scheduled task/goal as completed or deletes it.",
                properties = mapOf(
                    "action" to prop("STRING", "Update action.", listOf("complete", "delete")),
                    "keyword_or_id" to prop("STRING", "Item ID or title keyword.")
                ),
                required = listOf("action", "keyword_or_id")
            ))

            // 30. set_alarm_or_timer
            put(func(
                name = "set_alarm_or_timer",
                description = "Sets a real Android system alarm (hour/minute) or countdown timer (duration_minutes).",
                properties = mapOf(
                    "mode" to prop("STRING", "Clock mode: alarm or timer.", listOf("alarm", "timer")),
                    "hour" to prop("INTEGER", "24-hour clock hour (0-23) for alarm."),
                    "minute" to prop("INTEGER", "Minute (0-59) for alarm."),
                    "duration_minutes" to prop("INTEGER", "Countdown duration in minutes for timer."),
                    "duration_seconds" to prop("INTEGER", "Optional countdown seconds for short timers."),
                    "label" to prop("STRING", "Optional label for the alarm or timer.")
                ),
                required = listOf("mode")
            ))

            // 31. manage_incoming_call
            put(func(
                name = "manage_incoming_call",
                description = "Answers or rejects an incoming call, or rejects and automatically replies via WhatsApp (falling back to SMS if needed).",
                properties = mapOf(
                    "action" to prop(
                        "STRING",
                        "Call handling action.",
                        listOf("answer_normal", "answer_speaker", "reject", "reject_with_message", "send_reject_message_whatsapp", "send_reject_message_sms")
                    ),
                    "custom_message" to prop("STRING", "Optional natural 1st-person message to send to caller.")
                ),
                required = listOf("action")
            ))

            // 32. get_current_time (ZERO-ARG — no parameters block!)
            put(func(
                name = "get_current_time",
                description = "Returns exact real-time Indian Standard Time (IST), date, Hindi weekday, and Vikram Samvat year from the device clock. Always call when asked the time or date."
            ))

            // 33. get_weather
            put(func(
                name = "get_weather",
                description = "Fetches real-time live weather (temperature, feels-like, condition, rain probability, humidity, high/low) for a city or the user's saved location.",
                properties = mapOf(
                    "city" to prop("STRING", "Optional city name (defaults to user's saved location or automatic city detection).")
                )
            ))

            // 34. get_daily_briefing
            put(func(
                name = "get_daily_briefing",
                description = "Compiles a personalized morning or evening briefing with live weather, IST date/festivals, today's/tomorrow's schedule, active goal follow-ups, and priority unread alerts.",
                properties = mapOf(
                    "period" to prop("STRING", "Briefing period: auto, morning, or evening.", listOf("auto", "morning", "evening"))
                )
            ))

            // 35. get_device_status (ZERO-ARG — no parameters block!)
            put(func(
                name = "get_device_status",
                description = "Returns real live phone status: battery percentage, charging state, Wi-Fi/mobile network, ringer mode, volume, and screen brightness."
            ))

            // 36. get_latest_news
            put(func(
                name = "get_latest_news",
                description = "Fetches real-time top headlines from India and World (or a specific topic) immediately without asking the user to pick a category.",
                properties = mapOf(
                    "category" to prop("STRING", "Category: top_india_and_world (default), india, world, technology, business, science, sports, health."),
                    "query" to prop("STRING", "Optional specific topic query.")
                )
            ))

            // 37. start_teaching_task
            put(func(
                name = "start_teaching_task",
                description = "Starts Teach Mode to record the user's touch steps and voice commentary for a custom task.",
                properties = mapOf(
                    "task_name" to prop("STRING", "Name/trigger phrase of the task being taught.")
                ),
                required = listOf("task_name")
            ))

            // 38. stop_and_save_taught_task
            put(func(
                name = "stop_and_save_taught_task",
                description = "Stops Teach Mode and saves the demonstrated task into Memory Core.",
                properties = mapOf(
                    "task_name" to prop("STRING", "Optional updated task name."),
                    "ai_refined_steps_summary" to prop("STRING", "Optional combined summary of steps.")
                )
            ))

            // 39. cancel_teaching_task (ZERO-ARG — no parameters block!)
            put(func(
                name = "cancel_teaching_task",
                description = "Cancels Teach Mode without saving."
            ))

            // 40. save_taught_task_example
            put(func(
                name = "save_taught_task_example",
                description = "Saves a custom workflow verbally taught by the user in one go.",
                properties = mapOf(
                    "task_name" to prop("STRING", "Name or trigger of the task."),
                    "step_by_step_guide" to prop("STRING", "Step-by-step instructions for executing the task.")
                ),
                required = listOf("task_name", "step_by_step_guide")
            ))

            // 41. switch_persona
            put(func(
                name = "switch_persona",
                description = "Hot-swaps the active AI persona and voice immediately: Jarvis (Orus), Sara (Aoede), Friday (Kore), or Venom (Fenrir).",
                properties = mapOf(
                    "target_persona" to prop("STRING", "Target persona to activate.", listOf("Jarvis", "Sara", "Friday", "Venom"))
                ),
                required = listOf("target_persona")
            ))

            // 42. toggle_system_setting
            put(func(
                name = "toggle_system_setting",
                description = "Toggles device settings in background: bluetooth, wifi, mobile_data, hotspot, dnd, auto_rotate, location, airplane_mode, flashlight, silent, vibrate, normal_sound.",
                properties = mapOf(
                    "setting" to prop("STRING", "Setting key to toggle."),
                    "state" to prop("STRING", "Target state: on, off, toggle, silent, vibrate, normal.")
                ),
                required = listOf("setting")
            ))

            // 43. save_memory_rule
            put(func(
                name = "save_memory_rule",
                description = "Saves an enforceable Active Memory Rule (CONTACT_PREFERENCE, APP_PREFERENCE, FOLLOW_UP_PLAN, or FACT).",
                properties = mapOf(
                    "rule_type" to prop("STRING", "Rule type.", listOf("CONTACT_PREFERENCE", "APP_PREFERENCE", "FOLLOW_UP_PLAN", "FACT")),
                    "target_key" to prop("STRING", "Lookup key (e.g. 'sameer', 'media', or topic)."),
                    "preferred_value" to prop("STRING", "Enforced preferred target or goal summary."),
                    "raw_text" to prop("STRING", "Full readable rule or memory statement."),
                    "follow_up_delay_minutes" to prop("INTEGER", "Optional minutes until proactive follow-up (default 120).")
                ),
                required = listOf("rule_type", "target_key", "preferred_value")
            ))

            // 44. edit_memory
            put(func(
                name = "edit_memory",
                description = "Updates an existing saved memory or preference rule in Memory Core.",
                properties = mapOf(
                    "target_id_or_query" to prop("STRING", "Memory ID or search keyword."),
                    "new_text" to prop("STRING", "Updated memory statement."),
                    "new_preferred_value" to prop("STRING", "Optional updated preferred target.")
                ),
                required = listOf("target_id_or_query", "new_text")
            ))

            // 45. delete_memory
            put(func(
                name = "delete_memory",
                description = "Deletes a saved memory or rule from Memory Core. If multiple memories match, ask user confirmation and re-call with confirmed=true or a specific numeric ID.",
                properties = mapOf(
                    "target_id_or_query" to prop("STRING", "Memory ID or keyword to delete."),
                    "confirmed" to prop("BOOLEAN", "Optional confirmation flag (true only after user confirmed multi-match deletion).")
                ),
                required = listOf("target_id_or_query")
            ))

            // 46. search_memories
            put(func(
                name = "search_memories",
                description = "Searches saved facts, contact rules, app preferences, and follow-up plans in Memory Core.",
                properties = mapOf(
                    "query" to prop("STRING", "Keyword to search, or 'all' to list active rules and recent memories.")
                ),
                required = listOf("query")
            ))

            // 47. resume_previous_task (ZERO-ARG — no parameters block!)
            put(func(
                name = "resume_previous_task",
                description = "Resumes the most recently paused task from TaskContextStack after an interruption or topic switch."
            ))

            // 48. set_assistant_voice_volume
            put(func(
                name = "set_assistant_voice_volume",
                description = "Sets the assistant's comfortable speaking/wake volume percentage (35 to 75).",
                properties = mapOf(
                    "percentage" to prop("INTEGER", "Target assistant speaking volume percentage between 35 and 75.")
                ),
                required = listOf("percentage")
            ))

            // 49. perform_gesture
            put(func(
                name = "perform_gesture",
                description = "Performs a direct screen touch gesture (tap, double_tap, long_press, or swipe) using normalized 0-1000 screen coordinates when a UI element has no text label.",
                properties = mapOf(
                    "action" to prop("STRING", "Gesture action type.", listOf("tap", "double_tap", "long_press", "swipe")),
                    "x" to prop("INTEGER", "Start X coordinate normalized from 0 (left) to 1000 (right)."),
                    "y" to prop("INTEGER", "Start Y coordinate normalized from 0 (top) to 1000 (bottom)."),
                    "end_x" to prop("INTEGER", "End X coordinate (0-1000) for swipe gestures."),
                    "end_y" to prop("INTEGER", "End Y coordinate (0-1000) for swipe gestures."),
                    "duration_ms" to prop("INTEGER", "Optional gesture duration in milliseconds.")
                ),
                required = listOf("action", "x", "y")
            ))

            // 50. execute_autonomous_task
            put(func(
                name = "execute_autonomous_task",
                description = "Plans and silently executes complex multi-step UI/app tasks autonomously with closed-loop screen verification, automatic whole-screen Vision, and Circuit Breaker safety.",
                properties = mapOf(
                    "goal" to prop("STRING", "Natural-language Hinglish or English goal to execute autonomously.")
                ),
                required = listOf("goal")
            ))

            // 51. toggle_screen_vision
            put(func(
                name = "toggle_screen_vision",
                description = "Turns whole-screen Screen Vision ON or OFF when requested by the user or needed to visually inspect the phone screen.",
                properties = mapOf(
                    "enabled" to prop("BOOLEAN", "True to turn Screen Vision ON, false to turn it OFF.")
                ),
                required = listOf("enabled")
            ))
        }

        private suspend fun probeLiveHandshake(
            apiKey: String,
            targetModel: String,
            customGatewayUrl: String
        ): Triple<Boolean, Long, String> = withContext(Dispatchers.IO) {
            val startMs = System.currentTimeMillis()
            val result = CompletableDeferred<Triple<Boolean, Long, String>>()
            val url = LiveModelDiscoveryClient.buildLiveWebSocketUrl(apiKey, customGatewayUrl)
            val request = Request.Builder().url(url).build()

            val socket = sharedClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val minimalSetup = JSONObject().apply {
                        put("setup", JSONObject().apply {
                            put("model", targetModel)
                            put("generationConfig", JSONObject().apply {
                                put("responseModalities", JSONArray().put("AUDIO"))
                            })
                        })
                    }
                    webSocket.send(minimalSetup.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleTestFrame(webSocket, text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    handleTestFrame(webSocket, bytes.utf8())
                }

                private fun handleTestFrame(ws: WebSocket, raw: String) {
                    try {
                        val json = JSONObject(raw)
                        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                        if (json.has("setupComplete")) {
                            result.complete(Triple(true, elapsed, "Verified ${GeminiConstants.shortModelId(targetModel)}"))
                            ws.close(1000, "Diagnostic complete")
                        } else if (json.has("error")) {
                            val msg = json.optJSONObject("error")?.optString("message").orEmpty()
                            result.complete(Triple(false, elapsed, msg.ifBlank { "Gemini rejected the setup request." }))
                            ws.close(1000, "Diagnostic error")
                        }
                    } catch (_: Exception) {}
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!result.isCompleted) {
                        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                        result.complete(Triple(false, elapsed, "Rejected ($code): ${reason.ifBlank { "Check API key or selected model." }}"))
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!result.isCompleted) {
                        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                        val code = response?.code ?: -1
                        val msg = when (code) {
                            401, 403 -> "Invalid or unauthorized API key (HTTP $code)."
                            404 -> "Model not available for this key (HTTP 404)."
                            429 -> "Rate limit / quota reached (HTTP 429)."
                            else -> t.message ?: response?.message ?: "Network error connecting to Gemini."
                        }
                        result.complete(Triple(false, elapsed, msg))
                    }
                }
            })

            val outcome = withTimeoutOrNull(8_000L) { result.await() }
                ?: Triple(false, System.currentTimeMillis() - startMs, "Connection timed out after 8s.")
            try { socket.cancel() } catch (_: Exception) {}
            outcome
        }

        /**
         * Discovers real Live Voice + Deep Brain models from /v1beta/models and verifies a live
         * BidiGenerateContent WebSocket handshake with measured latency.
         */
        suspend fun testConnectionAndLatency(
            apiKey: String,
            selectedModelOrAuto: String,
            customGatewayUrl: String = ""
        ): ConnectionDiagnosticResult {
            val cleanKey = apiKey.trim()
            if (cleanKey.isBlank()) {
                return ConnectionDiagnosticResult(
                    success = false,
                    activeModel = "",
                    pingMs = 0L,
                    liveVoiceModels = emptyList(),
                    deepBrainModels = emptyList(),
                    message = "API key is empty. Paste your Gemini API key first."
                )
            }

            val discovery = LiveModelDiscoveryClient.discoverModels(cleanKey, customGatewayUrl)
            val normalizedSelection = GeminiConstants.normalizeModelSelection(selectedModelOrAuto)

            val candidateChain = LinkedHashSet<String>()
            if (normalizedSelection != GeminiConstants.ENGINE_MODE_AUTO_BEST) {
                candidateChain.add(normalizedSelection)
            }
            candidateChain.addAll(discovery.rankedAutoBestChain)
            candidateChain.addAll(GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS)

            val candidates = candidateChain.take(4)
            var lastFailure = discovery.errorMessage ?: "Unable to connect to Gemini Live."
            var lastLatency = discovery.latencyMs

            for (candidate in candidates) {
                val (ok, wsPingMs, msg) = probeLiveHandshake(cleanKey, candidate, customGatewayUrl)
                lastLatency = wsPingMs
                if (ok) {
                    val totalLatency = if (wsPingMs > 0) wsPingMs else discovery.latencyMs
                    return ConnectionDiagnosticResult(
                        success = true,
                        activeModel = candidate,
                        pingMs = totalLatency,
                        liveVoiceModels = discovery.liveVoiceModels.ifEmpty { listOf(candidate) },
                        deepBrainModels = discovery.deepBrainModels,
                        message = "VERIFIED • ${GeminiConstants.shortModelId(candidate)}"
                    )
                }
                lastFailure = msg
                // Stop immediately on auth error rather than probing fallback models
                if (msg.contains("Invalid", ignoreCase = true) || msg.contains("401") || msg.contains("403")) {
                    break
                }
            }

            return ConnectionDiagnosticResult(
                success = false,
                activeModel = candidates.firstOrNull().orEmpty(),
                pingMs = lastLatency,
                liveVoiceModels = discovery.liveVoiceModels,
                deepBrainModels = discovery.deepBrainModels,
                message = lastFailure
            )
        }

        /**
         * Backward-compatible connection check wrapper.
         */
        suspend fun testConnection(apiKey: String, model: String, customGatewayUrl: String = ""): Pair<Boolean, String> {
            val diag = testConnectionAndLatency(apiKey, model, customGatewayUrl)
            return diag.success to if (diag.success) {
                "${diag.message} (${diag.pingMs}ms)"
            } else {
                diag.message
            }
        }
    }

    private val orderedFailoverChain: List<String> = buildList {
        val normalizedPrimary = GeminiConstants.normalizeModelSelection(model)
        if (normalizedPrimary != GeminiConstants.ENGINE_MODE_AUTO_BEST && GeminiConstants.isValidModelSelection(normalizedPrimary)) {
            add(normalizedPrimary)
        }
        fallbackModels
            .map { GeminiConstants.normalizeModelSelection(it) }
            .filter { it != GeminiConstants.ENGINE_MODE_AUTO_BEST && it.isNotBlank() }
            .forEach { if (!contains(it)) add(it) }
        GeminiConstants.AUTO_BEST_RANKED_LIVE_MODELS.forEach { if (!contains(it)) add(it) }
    }

    private var activeModel: String = orderedFailoverChain.firstOrNull() ?: GeminiConstants.DEFAULT_MODEL
    private var currentSetupTier: SetupTier = SetupTier.FULL_NATIVE_STREAMING
    private val triedModels = mutableSetOf<String>()
    private val consecutiveNetworkFailures = AtomicInteger(0)

    @Volatile
    private var latestResumptionHandle: String? = null

    private val socketLock = Any()

    @Volatile
    private var webSocket: WebSocket? = null
    private val isConnected = AtomicBoolean(false)
    private val isSetupComplete = AtomicBoolean(false)
    private val isManuallyStopped = AtomicBoolean(false)
    private val turnCompletionDispatched = AtomicBoolean(false)
    private var coroutineScope: CoroutineScope? = null

    private var sessionRenewalJob: Job? = null
    private var reconnectJob: Job? = null
    private var setupTimeoutJob: Job? = null

    fun isSessionReady(): Boolean = isConnected.get() && isSetupComplete.get()
    fun getActiveModel(): String = activeModel
    fun getCurrentSetupTier(): SetupTier = currentSetupTier
    fun updateSystemPrompt(newPrompt: String) {
        if (newPrompt.isNotBlank()) {
            systemPrompt = newPrompt
        }
    }

    fun connect(scope: CoroutineScope) {
        coroutineScope = scope
        isManuallyStopped.set(false)
        triedModels.clear()
        activeModel = orderedFailoverChain.firstOrNull() ?: GeminiConstants.DEFAULT_MODEL
        currentSetupTier = SetupTier.FULL_NATIVE_STREAMING
        consecutiveNetworkFailures.set(0)
        initiateConnection()
    }

    private fun tryFallbackOnSetupRejection(reason: String, skipTierDowngrade: Boolean = false): Boolean {
        // Step 1: Negotiate setup tier on current model (FULL_NATIVE_STREAMING -> COMPAT_STREAMING -> MINIMAL)
        if (!skipTierDowngrade) {
            val nextTier = when (currentSetupTier) {
                SetupTier.FULL_NATIVE_STREAMING -> SetupTier.COMPAT_STREAMING
                SetupTier.COMPAT_STREAMING -> SetupTier.MINIMAL
                SetupTier.MINIMAL -> null
            }
            if (nextTier != null) {
                Log.w(TAG, "Setup rejected on $activeModel tier=$currentSetupTier ($reason). Negotiating -> $nextTier")
                currentSetupTier = nextTier
                latestResumptionHandle = null
                listener.onConnectionStateChanged("RECONNECTING...")
                scheduleReconnect(delayMs = 150L)
                return true
            }
        }

        // Step 2: Advance to next model in ordered Auto-Best failover chain
        triedModels.add(activeModel)
        val nextModel = orderedFailoverChain.firstOrNull { !triedModels.contains(it) }
        if (nextModel != null) {
            Log.w(TAG, "Model $activeModel unavailable ($reason). Smart-failing over -> $nextModel")
            activeModel = nextModel
            currentSetupTier = SetupTier.FULL_NATIVE_STREAMING
            latestResumptionHandle = null
            listener.onConnectionStateChanged("RECONNECTING...")
            scheduleReconnect(delayMs = 150L)
            return true
        }
        return false
    }

    private fun isApiKeyAuthError(httpCode: Int, reason: String): Boolean {
        val r = reason.lowercase()
        return httpCode == 401 ||
            r.contains("api key not valid") ||
            r.contains("api_key_invalid") ||
            r.contains("invalid api key") ||
            r.contains("unauthenticated") ||
            (httpCode == 403 && (r.contains("key") || r.contains("forbidden") || r.contains("permission")))
    }

    private fun isQuotaError(httpCode: Int, reason: String): Boolean {
        val r = reason.lowercase()
        return httpCode == 429 ||
            r.contains("resource_exhausted") ||
            r.contains("quota") ||
            r.contains("rate limit") ||
            r.contains("too many requests")
    }

    private fun isModelOrSetupRejection(httpCode: Int, reason: String): Boolean {
        val r = reason.lowercase()
        return httpCode in listOf(400, 404) ||
            r.contains("bidigeneratecontent") ||
            r.contains("not found") ||
            r.contains("not supported") ||
            r.contains("unsupported") ||
            r.contains("does not exist") ||
            r.contains("is not enabled") ||
            r.contains("invalid argument") ||
            r.contains("invalid_argument") ||
            r.contains("modality") ||
            r.contains("should be non-empty") ||
            r.contains("unknown name") ||
            r.contains("model")
    }

    private fun initiateConnection() {
        if (isManuallyStopped.get()) return
        if (apiKey.isBlank()) {
            listener.onError("Gemini API Key missing. Add your key in Settings.")
            listener.onConnectionStateChanged("OFFLINE")
            return
        }

        val previousSocket = synchronized(socketLock) {
            val prev = webSocket
            webSocket = null
            prev
        }
        if (previousSocket != null) {
            try { previousSocket.cancel() } catch (_: Exception) {}
        }

        isConnected.set(false)
        isSetupComplete.set(false)
        turnCompletionDispatched.set(false)
        listener.onConnectionStateChanged("CONNECTING...")

        try {
            val url = LiveModelDiscoveryClient.buildLiveWebSocketUrl(apiKey, customGatewayUrl)
            val request = Request.Builder()
                .url(url)
                .build()

            val wsListener = object : WebSocketListener() {
                private fun isCurrentSocket(socket: WebSocket): Boolean =
                    synchronized(socketLock) { socket === webSocket }

                override fun onOpen(socket: WebSocket, response: Response) {
                    if (!isCurrentSocket(socket)) return
                    Log.d(TAG, "WebSocket connected to Gemini Live (model=$activeModel, tier=$currentSetupTier)")
                    isConnected.set(true)
                    sendSetupMessage(socket)

                    setupTimeoutJob?.cancel()
                    setupTimeoutJob = coroutineScope?.launch(Dispatchers.Main) {
                        delay(SETUP_ACK_TIMEOUT_MS)
                        val isStillActive = synchronized(socketLock) { socket === webSocket }
                        if (isConnected.get() && !isManuallyStopped.get() && isStillActive &&
                            !isSetupComplete.get()
                        ) {
                            Log.w(TAG, "Setup ack timeout after ${SETUP_ACK_TIMEOUT_MS}ms (model=$activeModel)")
                            synchronized(socketLock) {
                                if (webSocket === socket) webSocket = null
                            }
                            stopTimers()
                            isConnected.set(false)
                            isSetupComplete.set(false)
                            try {
                                socket.close(1000, "Setup timeout")
                            } catch (_: Exception) {
                                try { socket.cancel() } catch (_: Exception) {}
                            }
                            if (!tryFallbackOnSetupRejection("Setup ack timeout")) {
                                listener.onError("Gemini Live did not respond to setup. Tap mic to retry.")
                                listener.onConnectionStateChanged("OFFLINE")
                            }
                        }
                    }

                    startSessionRenewal()
                }

                override fun onMessage(socket: WebSocket, text: String) {
                    if (!isCurrentSocket(socket)) return
                    handleIncomingMessage(text)
                }

                override fun onMessage(socket: WebSocket, bytes: ByteString) {
                    if (!isCurrentSocket(socket)) return
                    handleIncomingMessage(bytes.utf8())
                }

                override fun onClosing(socket: WebSocket, code: Int, reason: String) {
                    if (!isCurrentSocket(socket)) return
                    Log.d(TAG, "WebSocket closing: $code / $reason")
                    socket.close(1000, null)
                }

                override fun onClosed(socket: WebSocket, code: Int, reason: String) {
                    val wasCurrent = synchronized(socketLock) {
                        val match = socket === webSocket
                        if (match) webSocket = null
                        match
                    }
                    if (!wasCurrent) return
                    val wasReady = isSetupComplete.get()
                    Log.d(TAG, "WebSocket closed: $code / $reason (model=$activeModel, wasReady=$wasReady)")
                    isConnected.set(false)
                    isSetupComplete.set(false)
                    stopTimers()

                    if (isManuallyStopped.get()) {
                        listener.onConnectionStateChanged("OFFLINE")
                        return
                    }

                    if (isApiKeyAuthError(-1, reason)) {
                        listener.onError("Invalid Gemini API key. Check your key in Settings.")
                        listener.onConnectionStateChanged("OFFLINE")
                        return
                    }

                    if (isQuotaError(-1, reason)) {
                        if (tryFallbackOnSetupRejection("Quota: $reason", skipTierDowngrade = true)) return
                        listener.onError("Gemini API quota reached. Try again in a minute.")
                        listener.onConnectionStateChanged("OFFLINE")
                        return
                    }

                    if (!wasReady && (code in listOf(1003, 1007, 1008) || isModelOrSetupRejection(-1, reason))) {
                        val isMissingModel = reason.contains("not found", ignoreCase = true) ||
                            reason.contains("does not exist", ignoreCase = true) ||
                            reason.contains("not supported for bidi", ignoreCase = true)
                        if (tryFallbackOnSetupRejection("code=$code: $reason", skipTierDowngrade = isMissingModel)) return
                        listener.onError("Gemini rejected setup: ${reason.ifBlank { "code $code" }}")
                        listener.onConnectionStateChanged("OFFLINE")
                        return
                    }

                    // Normal session renewal or mid-session drop
                    if (code == 1000 && (reason.contains("renewal", ignoreCase = true) || reason.contains("GoAway", ignoreCase = true))) {
                        listener.onConnectionStateChanged("RECONNECTING...")
                        scheduleReconnect(delayMs = 250L)
                        return
                    }

                    handleTransientReconnect("Closed ($code): ${reason.ifBlank { "connection dropped" }}")
                }

                override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) {
                    val wasCurrent = synchronized(socketLock) {
                        val match = socket === webSocket
                        if (match) webSocket = null
                        match
                    }
                    if (!wasCurrent) return
                    val httpCode = response?.code ?: -1
                    val errorMsg = t.message ?: response?.message ?: "WebSocket connection failure"
                    Log.e(TAG, "WebSocket failure (http=$httpCode, model=$activeModel): $errorMsg", t)
                    isConnected.set(false)
                    isSetupComplete.set(false)
                    stopTimers()

                    if (isManuallyStopped.get()) {
                        listener.onConnectionStateChanged("OFFLINE")
                        return
                    }

                    if (isApiKeyAuthError(httpCode, errorMsg)) {
                        listener.onError("Invalid Gemini API key (HTTP $httpCode). Update it in Settings.")
                        listener.onConnectionStateChanged("OFFLINE")
                        return
                    }

                    if (isQuotaError(httpCode, errorMsg)) {
                        if (tryFallbackOnSetupRejection("HTTP $httpCode quota", skipTierDowngrade = true)) return
                        listener.onError("Gemini API quota exceeded (HTTP 429). Please wait and retry.")
                        listener.onConnectionStateChanged("OFFLINE")
                        return
                    }

                    if (isModelOrSetupRejection(httpCode, errorMsg)) {
                        if (tryFallbackOnSetupRejection("HTTP $httpCode: $errorMsg", skipTierDowngrade = httpCode == 404)) return
                        listener.onError("Model unavailable (HTTP $httpCode). Check Settings.")
                        listener.onConnectionStateChanged("OFFLINE")
                        return
                    }

                    handleTransientReconnect(errorMsg)
                }
            }

            synchronized(socketLock) {
                if (!isManuallyStopped.get()) {
                    webSocket = sharedClient.newWebSocket(request, wsListener)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating WebSocket connection: ${e.message}", e)
            listener.onError("Connection failed: ${e.message}")
            listener.onConnectionStateChanged("OFFLINE")
        }
    }

    private fun handleTransientReconnect(reason: String) {
        val attempt = consecutiveNetworkFailures.incrementAndGet()
        if (attempt > MAX_TRANSIENT_RETRIES) {
            Log.e(TAG, "Exceeded max reconnect attempts ($MAX_TRANSIENT_RETRIES): $reason")
            listener.onError("Connection unavailable ($reason). Tap mic to retry.")
            listener.onConnectionStateChanged("OFFLINE")
            return
        }
        val backoffMs = (1000L * (1 shl (attempt - 1).coerceAtMost(4))).coerceAtMost(15_000L)
        Log.w(TAG, "Transient connection drop (attempt $attempt/$MAX_TRANSIENT_RETRIES). Retrying in ${backoffMs}ms...")
        listener.onConnectionStateChanged("RECONNECTING...")
        scheduleReconnect(delayMs = backoffMs)
    }

    private fun sendSetupMessage(ws: WebSocket) {
        val setup = buildSetupPayload(
            activeModel = activeModel,
            voiceName = voiceName,
            systemPrompt = systemPrompt,
            setupTier = currentSetupTier,
            resumptionHandle = latestResumptionHandle
        )
        val json = setup.toString()
        Log.d(TAG, "Sending v1beta BidiSetup (model=$activeModel, tier=$currentSetupTier, bytes=${json.length}, resumable=${!latestResumptionHandle.isNullOrBlank()})")
        ws.send(json)
    }

    private fun handleIncomingMessage(jsonText: String) {
        try {
            val json = JSONObject(jsonText)

            // 0. Server-side error frame
            val errorObj = json.optJSONObject("error")
            if (errorObj != null) {
                val errMsg = errorObj.optString("message", "Unknown Gemini Live error")
                val errCode = errorObj.optInt("code", -1)
                Log.e(TAG, "Gemini server error ($errCode, model=$activeModel, tier=$currentSetupTier): $errMsg")

                if (isApiKeyAuthError(errCode, errMsg)) {
                    stopTimers()
                    closeCurrentSocket("Auth error")
                    listener.onError("Invalid Gemini API key: $errMsg")
                    listener.onConnectionStateChanged("OFFLINE")
                    return
                }

                if (!isSetupComplete.get() && (isModelOrSetupRejection(errCode, errMsg) || isQuotaError(errCode, errMsg))) {
                    stopTimers()
                    closeCurrentSocket("Switching model")
                    val skipTier = isQuotaError(errCode, errMsg) || errCode == 404
                    if (tryFallbackOnSetupRejection(errMsg, skipTierDowngrade = skipTier)) return
                }
                listener.onError("Gemini error: $errMsg")
                return
            }

            // 0a. Session Resumption handle updates (keep live conversation state seamlessly across drops)
            val resumptionUpdate = json.optJSONObject("sessionResumptionUpdate")
            if (resumptionUpdate != null) {
                val newHandle = resumptionUpdate.optString("newHandle", "").trim()
                val resumable = resumptionUpdate.optBoolean("resumable", false)
                if (newHandle.isNotEmpty() && (resumable || !resumptionUpdate.has("resumable"))) {
                    latestResumptionHandle = newHandle
                    Log.d(TAG, "Updated Live session resumption handle (${newHandle.take(12)}...)")
                }
            }

            // 0b. setupComplete handshake confirmation
            if (json.has("setupComplete")) {
                setupTimeoutJob?.cancel()
                setupTimeoutJob = null
                consecutiveNetworkFailures.set(0)
                Log.i(TAG, "Received setupComplete from Gemini Live (model=$activeModel, tier=$currentSetupTier)")
                if (isSetupComplete.compareAndSet(false, true)) {
                    val verifiedModel = activeModel
                    val verifiedTier = currentSetupTier
                    coroutineScope?.launch(Dispatchers.Main) {
                        listener.onActiveModelVerified(verifiedModel, verifiedTier)
                        listener.onConnectionStateChanged("LIVE")
                    }
                }
                return
            }

            // 0c. Server goAway warning
            if (json.has("goAway")) {
                Log.i(TAG, "Received goAway from Gemini Live -> proactively renewing connection with session resumption")
                listener.onBeforeSessionRenewal()
                webSocket?.close(1000, "GoAway renewal")
                return
            }

            // 0d. Tool call cancellation (barge-in cancelled pending tool execution)
            val toolCallCancel = json.optJSONObject("toolCallCancellation")
            if (toolCallCancel != null) {
                Log.d(TAG, "Server cancelled toolCall(s): ${toolCallCancel.optJSONArray("ids")}")
                turnCompletionDispatched.set(false)
                listener.onInterrupted()
                return
            }

            // 1. Top-level toolCall
            val topToolCall = json.optJSONObject("toolCall")
            if (topToolCall != null) {
                dispatchFunctionCalls(topToolCall)
                return
            }

            // 2. serverContent
            val serverContent = json.optJSONObject("serverContent")
            if (serverContent != null) {
                val scToolCall = serverContent.optJSONObject("toolCall")
                if (scToolCall != null) {
                    dispatchFunctionCalls(scToolCall)
                    return
                }

                val inputTrans = serverContent.optJSONObject("inputTranscription")
                if (inputTrans != null) {
                    val userText = extractTranscriptionText(inputTrans).trim()
                    if (userText.isNotBlank()) {
                        turnCompletionDispatched.set(false)
                        listener.onUserTextReceived(userText)
                    }
                }

                var hasOutputTranscriptionText = false
                val outputTrans = serverContent.optJSONObject("outputTranscription")
                if (outputTrans != null) {
                    val outText = extractTranscriptionText(outputTrans)
                    if (outText.isNotEmpty()) {
                        hasOutputTranscriptionText = true
                        turnCompletionDispatched.set(false)
                        listener.onAssistantTextReceived(outText)
                    }
                }

                if (serverContent.optBoolean("interrupted", false)) {
                    Log.d(TAG, "Server signaled turn interrupted")
                    turnCompletionDispatched.set(false)
                    listener.onInterrupted()
                }

                val modelTurn = serverContent.optJSONObject("modelTurn")
                if (modelTurn != null) {
                    val parts = modelTurn.optJSONArray("parts")
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val part = parts.getJSONObject(i)
                            // Skip internal model thought summaries if flagged
                            if (part.optBoolean("thought", false)) continue

                            val text = part.optString("text", "")
                            if (text.isNotEmpty() && !hasOutputTranscriptionText) {
                                turnCompletionDispatched.set(false)
                                listener.onAssistantTextReceived(text)
                            }

                            val inlineData = part.optJSONObject("inlineData")
                            if (inlineData != null) {
                                val mimeType = inlineData.optString("mimeType", "")
                                val base64Data = inlineData.optString("data", "")
                                if (base64Data.isNotBlank() && (mimeType.isEmpty() || mimeType.startsWith("audio/"))) {
                                    val pcmBytes = Base64.decode(base64Data, Base64.DEFAULT)
                                    turnCompletionDispatched.set(false)
                                    listener.onAudioDataReceived(pcmBytes)
                                }
                            }
                        }
                    }
                }

                val hasExplicitTurnComplete = serverContent.optBoolean("turnComplete", false) ||
                    serverContent.optBoolean("endOfTurn", false)
                val hasGenerationComplete = serverContent.optBoolean("generationComplete", false)
                if ((hasExplicitTurnComplete || hasGenerationComplete) &&
                    turnCompletionDispatched.compareAndSet(false, true)
                ) {
                    Log.d(TAG, "Server signaled turn completion (turnComplete=$hasExplicitTurnComplete, generationComplete=$hasGenerationComplete)")
                    listener.onTurnCompleted()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing incoming server JSON: ${e.message}", e)
        }
    }

    private fun dispatchFunctionCalls(toolCallObj: JSONObject) {
        turnCompletionDispatched.set(false)
        val functionCalls = toolCallObj.optJSONArray("functionCalls") ?: return
        for (i in 0 until functionCalls.length()) {
            val call = functionCalls.getJSONObject(i)
            val name = call.optString("name", "")
            val id = call.optString("id", "")
            val args = call.optJSONObject("args") ?: JSONObject()
            if (name.isNotEmpty()) {
                Log.i(TAG, "Gemini invoked toolCall: $name (id=$id)")
                listener.onToolCall(id, name, args)
            }
        }
    }

    private fun extractTranscriptionText(obj: JSONObject): String {
        val direct = obj.optString("text", "")
        if (direct.isNotEmpty()) return direct
        val parts = obj.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (p in 0 until parts.length()) {
            sb.append(parts.optJSONObject(p)?.optString("text", "") ?: "")
        }
        return sb.toString()
    }

    private fun closeCurrentSocket(reason: String) {
        isConnected.set(false)
        isSetupComplete.set(false)
        val socketToClose = synchronized(socketLock) {
            val s = webSocket
            webSocket = null
            s
        }
        try { socketToClose?.close(1000, reason) } catch (_: Exception) {}
    }

    fun sendToolResponse(callId: String, functionName: String, result: JSONObject) {
        if (!isConnected.get() || !isSetupComplete.get()) return
        try {
            val msg = JSONObject().apply {
                put("toolResponse", JSONObject().apply {
                    put("functionResponses", JSONArray().put(JSONObject().apply {
                        put("id", callId)
                        put("name", functionName)
                        put("response", result)
                    }))
                })
            }
            webSocket?.send(msg.toString())
            Log.d(TAG, "Sent toolResponse for $functionName")
        } catch (e: Exception) {
            Log.e(TAG, "sendToolResponse failed: ${e.message}", e)
        }
    }

    fun sendAudioChunk(pcm16k: ByteArray) {
        if (!isConnected.get() || !isSetupComplete.get() || pcm16k.isEmpty()) return
        try {
            val base64Audio = Base64.encodeToString(pcm16k, Base64.NO_WRAP)
            webSocket?.send(buildAudioInputPayload(base64Audio))
        } catch (e: Exception) {
            Log.e(TAG, "Error sending audio chunk: ${e.message}")
        }
    }

    private var mediaChunksSent = 0

    fun sendMediaChunk(jpegBytes: ByteArray) {
        if (!isConnected.get() || !isSetupComplete.get() || jpegBytes.isEmpty()) return
        try {
            val base64Image = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            val sent = webSocket?.send(buildVideoInputPayload(base64Image)) ?: false
            mediaChunksSent++
            if (mediaChunksSent % 10 == 1) {
                Log.i(TAG, "Sent video frame #$mediaChunksSent to Gemini Live (sent=$sent, size=${jpegBytes.size / 1024} KB)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sending media chunk: ${e.message}")
        }
    }

    fun sendAudioStreamEnd() {
        if (!isConnected.get() || !isSetupComplete.get()) return
        try {
            webSocket?.send("{\"realtimeInput\":{\"audioStreamEnd\":true}}")
        } catch (e: Exception) {
            Log.e(TAG, "Error sending audio stream end: ${e.message}")
        }
    }

    fun sendClientContent(text: String) {
        if (!isConnected.get() || !isSetupComplete.get() || text.isBlank()) return
        try {
            val msg = JSONObject().apply {
                put("clientContent", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().apply {
                            put("text", text)
                        }))
                    }))
                    put("turnComplete", true)
                })
            }
            webSocket?.send(msg.toString())
            Log.d(TAG, "Sent clientContent (${text.length} chars)")
        } catch (e: Exception) {
            Log.e(TAG, "sendClientContent failed: ${e.message}", e)
        }
    }

    private fun startSessionRenewal() {
        sessionRenewalJob?.cancel()
        sessionRenewalJob = coroutineScope?.launch(Dispatchers.IO) {
            delay(GeminiConstants.SESSION_RENEWAL_MS)
            if (isActive && !isManuallyStopped.get()) {
                Log.d(TAG, "9-minute session threshold reached. Saving bridge & renewing session...")
                listener.onBeforeSessionRenewal()
                delay(450L)
                webSocket?.close(1000, "Session renewal")
            }
        }
    }

    private fun scheduleReconnect(delayMs: Long = 2000L) {
        reconnectJob?.cancel()
        reconnectJob = coroutineScope?.launch(Dispatchers.IO) {
            delay(delayMs)
            if (!isManuallyStopped.get()) {
                Log.d(TAG, "Attempting auto-reconnect (model=$activeModel)...")
                initiateConnection()
            }
        }
    }

    private fun stopTimers() {
        sessionRenewalJob?.cancel()
        sessionRenewalJob = null
        setupTimeoutJob?.cancel()
        setupTimeoutJob = null
    }

    fun disconnect(emitOffline: Boolean = true) {
        isManuallyStopped.set(true)
        stopTimers()
        reconnectJob?.cancel()
        reconnectJob = null
        isConnected.set(false)
        isSetupComplete.set(false)
        turnCompletionDispatched.set(false)

        val currentSocket = synchronized(socketLock) {
            val s = webSocket
            webSocket = null
            s
        }
        try {
            currentSocket?.close(1000, "Client stopped session")
        } catch (e: Exception) {
            Log.e(TAG, "Error closing webSocket: ${e.message}")
        }
        if (emitOffline) {
            listener.onConnectionStateChanged("OFFLINE")
        }
    }
}
