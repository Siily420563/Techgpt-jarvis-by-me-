package com.jarvis.assistant

import com.jarvis.assistant.automation.command.CommandParser
import com.jarvis.assistant.automation.command.JarvisCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandParserTest {

    @Test
    fun testBrightnessCommandsHindiAndEnglish() {
        val upQueries = listOf(
            "brightness badhao",
            "brightness badha do",
            "screen brightness badhao",
            "brightness up",
            "increase brightness",
            "light badhao",
            "thodi brightness badhao"
        )
        for (q in upQueries) {
            val res = CommandParser.parse(q)
            assertNotNull("Expected parsed command for '$q'", res.command)
            assertTrue("Expected Brightness command for '$q'", res.command is JarvisCommand.Brightness)
            val b = res.command as JarvisCommand.Brightness
            assertTrue("Expected relative increase for '$q'", b.isRelative && b.delta > 0)
        }

        val downQueries = listOf(
            "brightness kam karo",
            "brightness kam kar do",
            "brightness down",
            "decrease brightness",
            "light kam karo"
        )
        for (q in downQueries) {
            val res = CommandParser.parse(q)
            assertNotNull("Expected parsed command for '$q'", res.command)
            assertTrue("Expected Brightness command for '$q'", res.command is JarvisCommand.Brightness)
            val b = res.command as JarvisCommand.Brightness
            assertTrue("Expected relative decrease for '$q'", b.isRelative && b.delta < 0)
        }

        val exactSet = CommandParser.parse("brightness 75 percent")
        assertNotNull(exactSet.command)
        assertTrue(exactSet.command is JarvisCommand.Brightness)
        assertEquals(75, (exactSet.command as JarvisCommand.Brightness).level)
    }

    @Test
    fun testVolumeCommandsHindiAndEnglish() {
        val upQueries = listOf(
            "volume badhao",
            "volume badha do",
            "awaz badhao",
            "volume up",
            "increase volume",
            "sound badhao",
            "thoda volume badhao"
        )
        for (q in upQueries) {
            val res = CommandParser.parse(q)
            assertNotNull("Expected parsed command for '$q'", res.command)
            assertTrue("Expected Volume command for '$q'", res.command is JarvisCommand.Volume)
            val v = res.command as JarvisCommand.Volume
            assertTrue("Expected relative increase for '$q'", v.isRelative && v.delta > 0)
        }

        val downQueries = listOf(
            "volume kam karo",
            "volume kam kar do",
            "awaz kam karo",
            "volume down",
            "decrease volume"
        )
        for (q in downQueries) {
            val res = CommandParser.parse(q)
            assertNotNull("Expected parsed command for '$q'", res.command)
            assertTrue("Expected Volume command for '$q'", res.command is JarvisCommand.Volume)
            val v = res.command as JarvisCommand.Volume
            assertTrue("Expected relative decrease for '$q'", v.isRelative && v.delta < 0)
        }
    }

    @Test
    fun testWhatsAppCallVoiceAndVideo() {
        val voiceQueries = listOf(
            "whatsapp call rahul",
            "rahul ko whatsapp call lagao",
            "rahul ko whatsapp call karo",
            "whatsapp pe call lagao rahul",
            "rahul ko whatsapp pe call lagao"
        )
        for (q in voiceQueries) {
            val res = CommandParser.parse(q)
            assertNotNull("Expected parsed command for '$q'", res.command)
            assertTrue("Expected WhatsAppCall command for '$q'", res.command is JarvisCommand.WhatsAppCall)
            val call = res.command as JarvisCommand.WhatsAppCall
            assertEquals(false, call.video)
            assertTrue("Contact should match rahul for '$q'", call.contact.contains("rahul", ignoreCase = true))
        }

        val videoQueries = listOf(
            "whatsapp video call rahul",
            "rahul ko whatsapp video call lagao",
            "rahul ko whatsapp video call karo",
            "rahul ko whatsapp pe video call lagao",
            "video call rahul on whatsapp"
        )
        for (q in videoQueries) {
            val res = CommandParser.parse(q)
            assertNotNull("Expected parsed command for '$q'", res.command)
            assertTrue("Expected WhatsAppCall command for '$q'", res.command is JarvisCommand.WhatsAppCall)
            val call = res.command as JarvisCommand.WhatsAppCall
            assertEquals(true, call.video)
            assertTrue("Contact should match rahul for '$q'", call.contact.contains("rahul", ignoreCase = true))
        }
    }

    @Test
    fun testFlashlightCommands() {
        val onRes = CommandParser.parse("turn on flashlight")
        assertNotNull(onRes.command)
        assertTrue(onRes.command is JarvisCommand.Flash)
        assertEquals(true, (onRes.command as JarvisCommand.Flash).enabled)

        val offRes = CommandParser.parse("torch band karo")
        assertNotNull(offRes.command)
        assertTrue(offRes.command is JarvisCommand.Flash)
        assertEquals(false, (offRes.command as JarvisCommand.Flash).enabled)
    }

    @Test
    fun testHomeScreenVsBackgroundCommands() {
        val homeQueries = listOf(
            "go to home screen",
            "go home",
            "home screen par chale jao",
            "home screen pe chale jao",
            "home screen per chale jao",
            "home pe chalo",
            "navigate to home screen"
        )
        for (q in homeQueries) {
            val res = CommandParser.parse(q)
            assertNotNull("Expected parsed command for '$q'", res.command)
            assertTrue("Expected GoToHomeScreen for '$q', got ${res.command}", res.command is JarvisCommand.GoToHomeScreen)
        }

        val bgQueries = listOf(
            "go to background",
            "background me jao",
            "background mein jao",
            "go to sleep",
            "standby mode"
        )
        for (q in bgQueries) {
            val res = CommandParser.parse(q)
            assertNotNull("Expected parsed command for '$q'", res.command)
            assertTrue("Expected GoToBackground for '$q', got ${res.command}", res.command is JarvisCommand.GoToBackground)
        }
    }

    @Test
    fun testNotificationReplyCommands() {
        val lastReplyQueries = listOf(
            "reply kar do ki main abhi busy hoon",
            "usko reply karo ok",
            "reply bhej do main 5 minute mein aata hoon",
            "reply saying I am on my way"
        )
        for (q in lastReplyQueries) {
            val res = CommandParser.parse(q)
            assertNotNull("Expected ReplyNotification for '$q'", res.command)
            assertTrue("Expected ReplyNotification for '$q', got ${res.command}", res.command is JarvisCommand.ReplyNotification)
            val reply = res.command as JarvisCommand.ReplyNotification
            assertEquals("last", reply.targetSenderOrApp)
            assertTrue(reply.message.isNotBlank())
        }

        val namedReply = CommandParser.parse("Rahul ko reply kar do ki main raste mein hoon")
        assertNotNull(namedReply.command)
        assertTrue(namedReply.command is JarvisCommand.ReplyNotification)
        assertEquals("Rahul", (namedReply.command as JarvisCommand.ReplyNotification).targetSenderOrApp)
    }

    @Test
    fun testChatBoxTypingDoesNotTriggerWhatsAppSend() {
        val typingQueries = listOf(
            "message box mein hello likho",
            "chat area mein kuch likho",
            "message area mein type karo hello"
        )
        for (q in typingQueries) {
            val res = CommandParser.parse(q)
            assertTrue(
                "Typing query '$q' should NOT match WhatsAppMessage, got ${res.command}",
                res.command !is JarvisCommand.WhatsAppMessage
            )
        }
    }

    @Test
    fun testPersonaSwitchCommands() {
        val saraQueries = listOf(
            "Sara ko bulao",
            "Sara se baat karao",
            "switch to Sara",
            "call Sara"
        )
        for (q in saraQueries) {
            val res = CommandParser.parse(q)
            assertNotNull("Expected SwitchPersona for '$q'", res.command)
            assertTrue("Expected SwitchPersona for '$q', got ${res.command}", res.command is JarvisCommand.SwitchPersona)
            assertEquals("Sara", (res.command as JarvisCommand.SwitchPersona).targetPersona)
        }

        val venomQueries = listOf(
            "Venom ko bulao",
            "switch to Venom",
            "abhi Venom se baat karni hai"
        )
        for (q in venomQueries) {
            val res = CommandParser.parse(q)
            assertNotNull("Expected SwitchPersona for '$q'", res.command)
            assertTrue("Expected SwitchPersona for '$q', got ${res.command}", res.command is JarvisCommand.SwitchPersona)
            assertEquals("Venom", (res.command as JarvisCommand.SwitchPersona).targetPersona)
        }

        val fridayQueries = listOf(
            "Friday ko bulao",
            "Friday se baat karao",
            "switch to Friday"
        )
        for (q in fridayQueries) {
            val res = CommandParser.parse(q)
            assertNotNull("Expected SwitchPersona for '$q'", res.command)
            assertTrue("Expected SwitchPersona for '$q', got ${res.command}", res.command is JarvisCommand.SwitchPersona)
            assertEquals("Friday", (res.command as JarvisCommand.SwitchPersona).targetPersona)
        }
    }

    @Test
    fun testSystemSettingToggleCommands() {
        val btOn = CommandParser.parse("Bluetooth on karo")
        assertNotNull(btOn.command)
        assertTrue(btOn.command is JarvisCommand.ToggleSystemSetting)
        assertEquals("bluetooth", (btOn.command as JarvisCommand.ToggleSystemSetting).setting)
        assertEquals("on", (btOn.command as JarvisCommand.ToggleSystemSetting).state)

        val wifiOff = CommandParser.parse("turn off Wi-Fi")
        assertNotNull(wifiOff.command)
        assertTrue(wifiOff.command is JarvisCommand.ToggleSystemSetting)
        assertEquals("wifi", (wifiOff.command as JarvisCommand.ToggleSystemSetting).setting)
        assertEquals("off", (wifiOff.command as JarvisCommand.ToggleSystemSetting).state)

        val dataOff = CommandParser.parse("mobile data band karo")
        assertNotNull(dataOff.command)
        assertTrue(dataOff.command is JarvisCommand.ToggleSystemSetting)
        assertEquals("mobile_data", (dataOff.command as JarvisCommand.ToggleSystemSetting).setting)
        assertEquals("off", (dataOff.command as JarvisCommand.ToggleSystemSetting).state)
    }

    @Test
    fun testCallRejectWithSmartReplyAndHinglishFormatter() {
        val userCommand = "call cut kr de aur bol de ki like I will talk to him later"
        val res = CommandParser.parse(userCommand, hasIncomingCall = true)
        assertNotNull("Expected RejectCallWithMessage for '$userCommand'", res.command)
        assertTrue("Expected RejectCallWithMessage, got ${res.command}", res.command is JarvisCommand.RejectCallWithMessage)
        val cmd = res.command as JarvisCommand.RejectCallWithMessage
        assertNotNull(cmd.customMessage)
        val msg = cmd.customMessage!!
        assertTrue("Message should not contain 'like' or 'him', got: $msg", !msg.contains("like", ignoreCase = true) && !msg.contains("him", ignoreCase = true))
        assertTrue("Message should be natural 1st-person Hinglish, got: $msg", msg.contains("baad mein baat karunga", ignoreCase = true))

        // Test respectful honorific recipient ("Aashutosh Ji")
        val respectfulMsg = com.jarvis.assistant.util.SmartReplyFormatter.formatSmartReply(
            rawInput = "like I will talk to him later",
            recipientName = "Aashutosh Ji"
        )
        assertEquals("Main abhi thoda busy hoon, aapse baad mein baat karunga.", respectfulMsg)

        // Test class/meeting context
        val classMsg = com.jarvis.assistant.util.SmartReplyFormatter.formatSmartReply(
            rawInput = "bol de ki I am in class right now",
            recipientName = "Aashutosh Ji"
        )
        assertTrue("Expected Hinglish class message, got: $classMsg", classMsg.contains("class mein hoon", ignoreCase = true))
    }

    @Test
    fun testMultiPersonaWakePrefixesAndMultiWordWhatsApp() {
        val fridayFlash = CommandParser.parse("Hey Friday turn on flashlight")
        assertTrue("Expected Flash after stripping 'Hey Friday'", fridayFlash.command is JarvisCommand.Flash)
        assertEquals(true, (fridayFlash.command as JarvisCommand.Flash).enabled)

        val venomCall = CommandParser.parse("Hey Venom call Rahul Sharma")
        assertTrue("Expected PhoneCall after stripping 'Hey Venom'", venomCall.command is JarvisCommand.PhoneCall)
        assertTrue(
            "Rahul Sharma".equals((venomCall.command as JarvisCommand.PhoneCall).contactOrNumber, ignoreCase = true)
        )

        val saraWa = CommandParser.parse("Hey Sara send whatsapp message to Rahul Sharma saying I am busy")
        assertTrue("Expected WhatsAppMessage, got ${saraWa.command}", saraWa.command is JarvisCommand.WhatsAppMessage)
        val wa = saraWa.command as JarvisCommand.WhatsAppMessage
        assertTrue("Rahul Sharma".equals(wa.contact, ignoreCase = true))
        assertTrue("Expected Hinglish busy message, got '${wa.message}'", wa.message.contains("busy", ignoreCase = true))

        val hinglishWa = CommandParser.parse("Sara Priya Verma ko whatsapp message bhej de ki main aa raha hoon")
        assertTrue("Expected WhatsAppMessage for Hinglish, got ${hinglishWa.command}", hinglishWa.command is JarvisCommand.WhatsAppMessage)
        val wa2 = hinglishWa.command as JarvisCommand.WhatsAppMessage
        assertTrue("Priya Verma".equals(wa2.contact, ignoreCase = true))
        assertTrue("Expected 'main aa raha hoon', got '${wa2.message}'", wa2.message.contains("main aa raha hoon", ignoreCase = true))
    }

    @Test
    fun testPersonaSwitchAndNonTargetGuards() {
        val callFriday = CommandParser.parse("call Friday")
        assertTrue("Expected SwitchPersona for 'call Friday', got ${callFriday.command}", callFriday.command is JarvisCommand.SwitchPersona)
        assertEquals("Friday", (callFriday.command as JarvisCommand.SwitchPersona).targetPersona)

        val talkVenom = CommandParser.parse("abhi Venom ko lao")
        assertTrue("Expected SwitchPersona for 'abhi Venom ko lao', got ${talkVenom.command}", talkVenom.command is JarvisCommand.SwitchPersona)
        assertEquals("Venom", (talkVenom.command as JarvisCommand.SwitchPersona).targetPersona)
    }

    @Test
    fun testJarvisPersonaAndNewRealLifeAssistantCommands() {
        for (q in listOf("switch to Jarvis", "Jarvis ko bulao", "call Jarvis")) {
            val res = CommandParser.parse(q)
            assertTrue("Expected SwitchPersona for '$q', got ${res.command}", res.command is JarvisCommand.SwitchPersona)
            assertEquals("Jarvis", (res.command as JarvisCommand.SwitchPersona).targetPersona)
        }

        val weather = CommandParser.parse("what is the weather in Mumbai").command
        assertTrue("Expected GetWeather, got $weather", weather is JarvisCommand.GetWeather)
        assertEquals("mumbai", (weather as JarvisCommand.GetWeather).city?.lowercase())

        val briefing = CommandParser.parse("give me my morning briefing").command
        assertTrue("Expected GetDailyBriefing, got $briefing", briefing is JarvisCommand.GetDailyBriefing)
        assertEquals("morning", (briefing as JarvisCommand.GetDailyBriefing).period)

        val battery = CommandParser.parse("check my battery status").command
        assertTrue("Expected GetDeviceStatus, got $battery", battery is JarvisCommand.GetDeviceStatus)

        val timer = CommandParser.parse("set a timer for 10 minutes").command
        assertTrue("Expected SetAlarmOrTimer, got $timer", timer is JarvisCommand.SetAlarmOrTimer)
        assertEquals("timer", (timer as JarvisCommand.SetAlarmOrTimer).mode)
        assertEquals(10, timer.durationMinutes)

        val alarm = CommandParser.parse("set alarm for 6:30 am").command
        assertTrue("Expected SetAlarmOrTimer, got $alarm", alarm is JarvisCommand.SetAlarmOrTimer)
        assertEquals("alarm", (alarm as JarvisCommand.SetAlarmOrTimer).mode)
        assertEquals(6, alarm.hour)
        assertEquals(30, alarm.minute)

        val sms = CommandParser.parse("send sms to Rahul saying I will reach in 5 minutes").command
        assertTrue("Expected SendSms, got $sms", sms is JarvisCommand.SendSms)
        assertEquals("rahul", (sms as JarvisCommand.SendSms).recipient.lowercase())
        assertTrue(sms.message.contains("reach in 5 minutes", ignoreCase = true))
    }
}
