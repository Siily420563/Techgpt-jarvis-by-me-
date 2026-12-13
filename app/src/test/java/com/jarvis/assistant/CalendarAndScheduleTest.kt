package com.jarvis.assistant

import com.jarvis.assistant.util.IndianCalendarHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class CalendarAndScheduleTest {

    @Test
    fun testIndianCalendarFestivalsAcross2025To2028() {
        val f2025 = IndianCalendarHelper.getFestivalsForYear(2025)
        val f2026 = IndianCalendarHelper.getFestivalsForYear(2026)
        val f2027 = IndianCalendarHelper.getFestivalsForYear(2027)
        val f2028 = IndianCalendarHelper.getFestivalsForYear(2028)

        val diwali2025 = f2025.first { it.name.contains("Diwali / Deepavali") }
        val diwali2026 = f2026.first { it.name.contains("Diwali / Deepavali") }
        val diwali2027 = f2027.first { it.name.contains("Diwali / Deepavali") }
        val diwali2028 = f2028.first { it.name.contains("Diwali / Deepavali") }

        assertEquals(10 to 20, diwali2025.month to diwali2025.day)
        assertEquals(11 to 8, diwali2026.month to diwali2026.day)
        assertEquals(10 to 29, diwali2027.month to diwali2027.day)
        assertEquals(10 to 17, diwali2028.month to diwali2028.day)

        val holi2026 = f2026.first { it.name == "Holi" }
        assertEquals(3 to 4, holi2026.month to holi2026.day)
    }

    @Test
    fun testResolveFestivalTimeUsesFutureYearDynamically() {
        val fixedNow = IndianCalendarHelper.getIstCalendar().apply {
            set(2026, Calendar.NOVEMBER, 15, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val resolved = IndianCalendarHelper.resolveFestivalTimeMillis("Diwali pe remind kar dena", fixedNow)
        assertNotNull(resolved)
        val (fest, _) = resolved!!
        assertEquals(2027, fest.year)
        assertEquals(10, fest.month)
        assertEquals(29, fest.day)
    }

    @Test
    fun testWordBoundaryScheduleMatchingDoesNotFalseTriggerKalOnKalka() {
        val wordTomorrow = Regex("\\b(tomorrow|kal)\\b", RegexOption.IGNORE_CASE)
        assertTrue("Expected 'kal 5 baje' to match", wordTomorrow.containsMatchIn("kal 5 baje"))
        assertTrue("Expected 'kalka mail' NOT to match 'kal'", !wordTomorrow.containsMatchIn("kalka mail"))
        assertTrue("Expected 'kalyan' NOT to match 'kal'", !wordTomorrow.containsMatchIn("kalyan"))
    }
}
