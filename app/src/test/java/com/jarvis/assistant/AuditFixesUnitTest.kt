package com.jarvis.assistant

import com.jarvis.assistant.automation.command.CommandParser
import com.jarvis.assistant.automation.command.JarvisCommand
import com.jarvis.assistant.automation.phone.DomainNormalizer
import com.jarvis.assistant.data.schedule.ScheduleManager
import com.jarvis.assistant.util.IndianCalendarHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class AuditFixesUnitTest {

    @Test
    fun commandParserRoutesSilentVibrateNormalToRingerModeNotMediaMute() {
        val silent = CommandParser.parse("silent mode").command
        assertTrue(silent is JarvisCommand.ToggleSystemSetting)
        assertEquals("ringer_mode", (silent as JarvisCommand.ToggleSystemSetting).setting)
        assertEquals("silent", silent.state)

        val goSilent = CommandParser.parse("Hey Jarvis go silent").command
        assertTrue(goSilent is JarvisCommand.ToggleSystemSetting)
        assertEquals("silent", (goSilent as JarvisCommand.ToggleSystemSetting).state)

        val vibrate = CommandParser.parse("vibrate mode").command
        assertTrue(vibrate is JarvisCommand.ToggleSystemSetting)
        assertEquals("vibrate", (vibrate as JarvisCommand.ToggleSystemSetting).state)

        val ring = CommandParser.parse("ring mode").command
        assertTrue(ring is JarvisCommand.ToggleSystemSetting)
        assertEquals("normal", (ring as JarvisCommand.ToggleSystemSetting).state)

        val mediaMute = CommandParser.parse("mute volume").command
        assertTrue(mediaMute is JarvisCommand.Volume)
        assertEquals(0, (mediaMute as JarvisCommand.Volume).level)
    }

    @Test
    fun commandParserDoesNotHijackGoBackAsPreviousMedia() {
        val goBack = CommandParser.parse("go back").command
        assertFalse("go back should not parse as PreviousMedia", goBack is JarvisCommand.PreviousMedia)
        assertNull(goBack)

        val prev = CommandParser.parse("previous song").command
        assertTrue(prev is JarvisCommand.PreviousMedia)
    }

    @Test
    fun commandParserDistinguishesYouTubePlayVsSearchAndExtractsReminderCleanly() {
        val ytSearch = CommandParser.parse("open youtube and search lo-fi beats").command
        assertTrue("Expected SearchYouTube, got $ytSearch", ytSearch is JarvisCommand.SearchYouTube)
        assertEquals("lo-fi beats", (ytSearch as JarvisCommand.SearchYouTube).query)

        val ytPlay = CommandParser.parse("open youtube and play believer").command
        assertTrue("Expected PlayYouTube, got $ytPlay", ytPlay is JarvisCommand.PlayYouTube)
        assertEquals("believer", (ytPlay as JarvisCommand.PlayYouTube).query)

        val reminder = CommandParser.parse("Hey Jarvis remind me to take medicine tomorrow 8 am").command
        assertTrue("Expected AddScheduleItem, got $reminder", reminder is JarvisCommand.AddScheduleItem)
        val item = reminder as JarvisCommand.AddScheduleItem
        assertEquals("take medicine", item.title)
        assertEquals("tomorrow 8 am", item.timeExpression)
    }

    @Test
    fun domainNormalizerSupportsSubdomainsAndMultiUrlExtraction() {
        assertEquals("https://docs.google.com", DomainNormalizer.normalizeToUrl("docs.google.com"))
        assertEquals("https://m.youtube.com", DomainNormalizer.normalizeToUrl("m.youtube.com"))
        assertEquals("https://api.github.com/users", DomainNormalizer.normalizeToUrl("api.github.com/users"))
        assertEquals("https://helloworld.com", DomainNormalizer.normalizeToUrl("hello world"))

        val urls = DomainNormalizer.extractMultipleUrls("open docs.google.com and github.com")
        assertEquals(listOf("https://docs.google.com", "https://github.com"), urls)

        val parsed = CommandParser.parse("open docs.google.com").command
        assertTrue("Expected OpenWebUrls, got $parsed", parsed is JarvisCommand.OpenWebUrls)
        assertEquals(listOf("https://docs.google.com"), (parsed as JarvisCommand.OpenWebUrls).urls)
    }

    @Test
    fun scheduleManagerExplicitAmTakesPrecedenceOverEveningContext() {
        val baseCal = IndianCalendarHelper.getIstCalendar().apply {
            set(2026, Calendar.NOVEMBER, 17, 1, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val resolvedMillis = ScheduleManager.resolveNaturalTimeMillis(
            scheduledTimeText = "5 am",
            delayMinutes = null,
            fallbackContextText = "evening walk schedule at 5 am",
            nowMillis = baseCal.timeInMillis
        )
        val outCal = IndianCalendarHelper.getIstCalendar().apply {
            timeInMillis = resolvedMillis
        }
        assertEquals(5, outCal.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, outCal.get(Calendar.MINUTE))
    }
}
