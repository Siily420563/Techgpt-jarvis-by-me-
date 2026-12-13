package com.jarvis.assistant.util

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Provides Indian Standard Time (IST - Asia/Kolkata), Indian Locale (en-IN),
 * Indian Calendar (National Holidays, Major Indian Festivals, Hindi Day/Month names, Vikram Samvat),
 * and date resolution for Indian festivals.
 */
object IndianCalendarHelper {

    val IST_TIME_ZONE: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")
    val INDIA_LOCALE: Locale = Locale("en", "IN")
    val HINDI_LOCALE: Locale = Locale("hi", "IN")

    data class IndianFestival(
        val name: String,
        val hindiName: String,
        val month: Int, // 1-based (1 = Jan, 12 = Dec)
        val day: Int,
        val type: String, // "National Holiday", "Major Festival", "Observance"
        val description: String,
        val year: Int = 0 // 0 = fixed every year
    )

    private val FIXED_ANNUAL_FESTIVALS: List<IndianFestival> = listOf(
        IndianFestival("New Year's Day", "Naya Saal", 1, 1, "Observance", "Start of the Gregorian New Year"),
        IndianFestival("Lohri", "Lohri", 1, 13, "Major Festival", "Punjabi harvest & bonfire festival"),
        IndianFestival("Makar Sankranti / Pongal", "Makar Sankranti", 1, 14, "Major Festival", "Harvest festival celebrated across India"),
        IndianFestival("Netaji Subhas Chandra Bose Jayanti", "Parakram Diwas", 1, 23, "National Observance", "Birth anniversary of Netaji"),
        IndianFestival("Republic Day", "Gantantra Diwas", 1, 26, "National Holiday", "India's Republic Day"),
        IndianFestival("Baisakhi / Ambedkar Jayanti", "Baisakhi & Ambedkar Jayanti", 4, 14, "National Holiday", "Harvest festival & Dr. B.R. Ambedkar Jayanti"),
        IndianFestival("Independence Day", "Swatantrata Diwas", 8, 15, "National Holiday", "India's Independence Day"),
        IndianFestival("Teachers' Day", "Shikshak Diwas", 9, 5, "Observance", "Birth anniversary of Dr. Sarvepalli Radhakrishnan"),
        IndianFestival("Gandhi Jayanti", "Gandhi Jayanti", 10, 2, "National Holiday", "Birth anniversary of Mahatma Gandhi"),
        IndianFestival("Children's Day", "Bal Diwas", 11, 14, "Observance", "Birth anniversary of Pandit Jawaharlal Nehru"),
        IndianFestival("Christmas", "Bada Din / Christmas", 12, 25, "National Holiday", "Christmas Day")
    )

    private val LUNAR_FESTIVALS_BY_YEAR: Map<Int, List<IndianFestival>> = mapOf(
        2025 to listOf(
            IndianFestival("Vasant Panchami / Saraswati Puja", "Basant Panchami", 2, 2, "Major Festival", "Festival of spring and Goddess Saraswati", 2025),
            IndianFestival("Maha Shivratri", "Maha Shivratri", 2, 26, "Major Festival", "Great Night of Lord Shiva", 2025),
            IndianFestival("Holika Dahan", "Holika Dahan", 3, 13, "Major Festival", "Eve of Holi bonfire", 2025),
            IndianFestival("Holi", "Rangwali Holi", 3, 14, "Major Festival", "Festival of Colors", 2025),
            IndianFestival("Gudi Padwa / Ugadi / Chaitra Navratri", "Chaitra Navratri & Hindu Nav Varsh", 3, 30, "Major Festival", "Hindu Lunar New Year & start of Chaitra Navratri", 2025),
            IndianFestival("Eid-ul-Fitr", "Eid Mubarak", 3, 31, "Major Festival", "Festival marking the end of Ramadan", 2025),
            IndianFestival("Ram Navami", "Ram Navami", 4, 6, "Major Festival", "Birth anniversary of Lord Rama", 2025),
            IndianFestival("Mahavir Jayanti", "Mahavir Jayanti", 4, 10, "Major Festival", "Birth anniversary of Lord Mahavira", 2025),
            IndianFestival("Buddha Purnima", "Buddha Purnima", 5, 12, "Major Festival", "Birth anniversary of Gautam Buddha", 2025),
            IndianFestival("Eid-ul-Adha (Bakrid)", "Bakrid", 6, 7, "Major Festival", "Festival of Sacrifice", 2025),
            IndianFestival("Rath Yatra", "Jagannath Rath Yatra", 6, 27, "Major Festival", "Chariot festival of Lord Jagannath", 2025),
            IndianFestival("Guru Purnima", "Guru Purnima", 7, 10, "Major Festival", "Day dedicated to spiritual and academic teachers", 2025),
            IndianFestival("Raksha Bandhan", "Rakhi", 8, 9, "Major Festival", "Festival celebrating brother-sister bond", 2025),
            IndianFestival("Janmashtami", "Shri Krishna Janmashtami", 8, 16, "Major Festival", "Birth anniversary of Lord Krishna", 2025),
            IndianFestival("Ganesh Chaturthi", "Ganesh Utsav", 8, 27, "Major Festival", "Arrival of Lord Ganesha", 2025),
            IndianFestival("Onam", "Onam", 9, 5, "Major Festival", "Harvest festival of Kerala", 2025),
            IndianFestival("Sharad Navratri Begins", "Navratri", 9, 22, "Major Festival", "Nine nights of Goddess Durga", 2025),
            IndianFestival("Dussehra / Vijayadashami", "Vijayadashami", 10, 2, "Major Festival", "Victory of good over evil", 2025),
            IndianFestival("Karwa Chauth", "Karwa Chauth", 10, 10, "Major Festival", "Fasting festival for married couples", 2025),
            IndianFestival("Dhanteras", "Dhanteras", 10, 18, "Major Festival", "First day of Diwali festivities", 2025),
            IndianFestival("Naraka Chaturdashi (Choti Diwali)", "Choti Diwali", 10, 19, "Major Festival", "Eve of Diwali", 2025),
            IndianFestival("Diwali / Deepavali", "Shubh Deepavali", 10, 20, "Major Festival", "Festival of Lights", 2025),
            IndianFestival("Govardhan Puja", "Govardhan Puja", 10, 21, "Major Festival", "Day after Diwali", 2025),
            IndianFestival("Bhai Dooj", "Bhai Dooj", 10, 22, "Major Festival", "Celebration of brother-sister bond", 2025),
            IndianFestival("Chhath Puja", "Chhath Parv", 10, 27, "Major Festival", "Ancient festival dedicated to Surya Dev", 2025),
            IndianFestival("Guru Nanak Jayanti", "Gurpurab", 11, 5, "Major Festival", "Birth anniversary of Guru Nanak Dev Ji", 2025)
        ),
        2026 to listOf(
            IndianFestival("Vasant Panchami / Saraswati Puja", "Basant Panchami", 1, 23, "Major Festival", "Festival of spring and Goddess Saraswati", 2026),
            IndianFestival("Maha Shivratri", "Maha Shivratri", 2, 15, "Major Festival", "Great Night of Lord Shiva", 2026),
            IndianFestival("Holika Dahan", "Holika Dahan", 3, 3, "Major Festival", "Eve of Holi bonfire", 2026),
            IndianFestival("Holi", "Rangwali Holi", 3, 4, "Major Festival", "Festival of Colors", 2026),
            IndianFestival("Gudi Padwa / Ugadi / Chaitra Navratri", "Chaitra Navratri & Hindu Nav Varsh", 3, 19, "Major Festival", "Hindu Lunar New Year & start of Chaitra Navratri", 2026),
            IndianFestival("Eid-ul-Fitr", "Eid Mubarak", 3, 21, "Major Festival", "Festival marking the end of Ramadan", 2026),
            IndianFestival("Ram Navami", "Ram Navami", 3, 26, "Major Festival", "Birth anniversary of Lord Rama", 2026),
            IndianFestival("Mahavir Jayanti", "Mahavir Jayanti", 3, 31, "Major Festival", "Birth anniversary of Lord Mahavira", 2026),
            IndianFestival("Buddha Purnima", "Buddha Purnima", 5, 1, "Major Festival", "Birth anniversary of Gautam Buddha", 2026),
            IndianFestival("Eid-ul-Adha (Bakrid)", "Bakrid", 5, 27, "Major Festival", "Festival of Sacrifice", 2026),
            IndianFestival("Rath Yatra", "Jagannath Rath Yatra", 7, 16, "Major Festival", "Chariot festival of Lord Jagannath", 2026),
            IndianFestival("Guru Purnima", "Guru Purnima", 7, 29, "Major Festival", "Day dedicated to spiritual and academic teachers", 2026),
            IndianFestival("Onam", "Onam", 8, 26, "Major Festival", "Harvest festival of Kerala", 2026),
            IndianFestival("Raksha Bandhan", "Rakhi", 8, 28, "Major Festival", "Festival celebrating brother-sister bond", 2026),
            IndianFestival("Janmashtami", "Shri Krishna Janmashtami", 9, 4, "Major Festival", "Birth anniversary of Lord Krishna", 2026),
            IndianFestival("Ganesh Chaturthi", "Ganesh Utsav", 9, 14, "Major Festival", "Arrival of Lord Ganesha", 2026),
            IndianFestival("Sharad Navratri Begins", "Navratri", 10, 11, "Major Festival", "Nine nights of Goddess Durga", 2026),
            IndianFestival("Dussehra / Vijayadashami", "Vijayadashami", 10, 20, "Major Festival", "Victory of good over evil", 2026),
            IndianFestival("Karwa Chauth", "Karwa Chauth", 10, 29, "Major Festival", "Fasting festival for married couples", 2026),
            IndianFestival("Dhanteras", "Dhanteras", 11, 6, "Major Festival", "First day of Diwali festivities", 2026),
            IndianFestival("Naraka Chaturdashi (Choti Diwali)", "Choti Diwali", 11, 7, "Major Festival", "Eve of Diwali", 2026),
            IndianFestival("Diwali / Deepavali", "Shubh Deepavali", 11, 8, "Major Festival", "Festival of Lights", 2026),
            IndianFestival("Govardhan Puja", "Govardhan Puja", 11, 9, "Major Festival", "Day after Diwali", 2026),
            IndianFestival("Bhai Dooj", "Bhai Dooj", 11, 11, "Major Festival", "Celebration of brother-sister bond", 2026),
            IndianFestival("Chhath Puja", "Chhath Parv", 11, 15, "Major Festival", "Ancient festival dedicated to Surya Dev", 2026),
            IndianFestival("Guru Nanak Jayanti", "Gurpurab", 11, 24, "Major Festival", "Birth anniversary of Guru Nanak Dev Ji", 2026)
        ),
        2027 to listOf(
            IndianFestival("Vasant Panchami / Saraswati Puja", "Basant Panchami", 2, 11, "Major Festival", "Festival of spring and Goddess Saraswati", 2027),
            IndianFestival("Maha Shivratri", "Maha Shivratri", 3, 6, "Major Festival", "Great Night of Lord Shiva", 2027),
            IndianFestival("Eid-ul-Fitr", "Eid Mubarak", 3, 10, "Major Festival", "Festival marking the end of Ramadan", 2027),
            IndianFestival("Holika Dahan", "Holika Dahan", 3, 21, "Major Festival", "Eve of Holi bonfire", 2027),
            IndianFestival("Holi", "Rangwali Holi", 3, 22, "Major Festival", "Festival of Colors", 2027),
            IndianFestival("Gudi Padwa / Ugadi / Chaitra Navratri", "Chaitra Navratri & Hindu Nav Varsh", 4, 7, "Major Festival", "Hindu Lunar New Year & start of Chaitra Navratri", 2027),
            IndianFestival("Ram Navami", "Ram Navami", 4, 15, "Major Festival", "Birth anniversary of Lord Rama", 2027),
            IndianFestival("Mahavir Jayanti", "Mahavir Jayanti", 4, 19, "Major Festival", "Birth anniversary of Lord Mahavira", 2027),
            IndianFestival("Eid-ul-Adha (Bakrid)", "Bakrid", 5, 17, "Major Festival", "Festival of Sacrifice", 2027),
            IndianFestival("Buddha Purnima", "Buddha Purnima", 5, 20, "Major Festival", "Birth anniversary of Gautam Buddha", 2027),
            IndianFestival("Rath Yatra", "Jagannath Rath Yatra", 7, 5, "Major Festival", "Chariot festival of Lord Jagannath", 2027),
            IndianFestival("Guru Purnima", "Guru Purnima", 7, 18, "Major Festival", "Day dedicated to spiritual and academic teachers", 2027),
            IndianFestival("Raksha Bandhan", "Rakhi", 8, 17, "Major Festival", "Festival celebrating brother-sister bond", 2027),
            IndianFestival("Janmashtami", "Shri Krishna Janmashtami", 8, 25, "Major Festival", "Birth anniversary of Lord Krishna", 2027),
            IndianFestival("Ganesh Chaturthi", "Ganesh Utsav", 9, 4, "Major Festival", "Arrival of Lord Ganesha", 2027),
            IndianFestival("Onam", "Onam", 9, 14, "Major Festival", "Harvest festival of Kerala", 2027),
            IndianFestival("Sharad Navratri Begins", "Navratri", 10, 1, "Major Festival", "Nine nights of Goddess Durga", 2027),
            IndianFestival("Dussehra / Vijayadashami", "Vijayadashami", 10, 9, "Major Festival", "Victory of good over evil", 2027),
            IndianFestival("Karwa Chauth", "Karwa Chauth", 10, 18, "Major Festival", "Fasting festival for married couples", 2027),
            IndianFestival("Dhanteras", "Dhanteras", 10, 27, "Major Festival", "First day of Diwali festivities", 2027),
            IndianFestival("Naraka Chaturdashi (Choti Diwali)", "Choti Diwali", 10, 28, "Major Festival", "Eve of Diwali", 2027),
            IndianFestival("Diwali / Deepavali", "Shubh Deepavali", 10, 29, "Major Festival", "Festival of Lights", 2027),
            IndianFestival("Govardhan Puja", "Govardhan Puja", 10, 30, "Major Festival", "Day after Diwali", 2027),
            IndianFestival("Bhai Dooj", "Bhai Dooj", 10, 31, "Major Festival", "Celebration of brother-sister bond", 2027),
            IndianFestival("Chhath Puja", "Chhath Parv", 11, 4, "Major Festival", "Ancient festival dedicated to Surya Dev", 2027),
            IndianFestival("Guru Nanak Jayanti", "Gurpurab", 11, 14, "Major Festival", "Birth anniversary of Guru Nanak Dev Ji", 2027)
        ),
        2028 to listOf(
            IndianFestival("Vasant Panchami / Saraswati Puja", "Basant Panchami", 2, 1, "Major Festival", "Festival of spring and Goddess Saraswati", 2028),
            IndianFestival("Maha Shivratri", "Maha Shivratri", 2, 23, "Major Festival", "Great Night of Lord Shiva", 2028),
            IndianFestival("Eid-ul-Fitr", "Eid Mubarak", 2, 27, "Major Festival", "Festival marking the end of Ramadan", 2028),
            IndianFestival("Holika Dahan", "Holika Dahan", 3, 10, "Major Festival", "Eve of Holi bonfire", 2028),
            IndianFestival("Holi", "Rangwali Holi", 3, 11, "Major Festival", "Festival of Colors", 2028),
            IndianFestival("Gudi Padwa / Ugadi / Chaitra Navratri", "Chaitra Navratri & Hindu Nav Varsh", 3, 27, "Major Festival", "Hindu Lunar New Year & start of Chaitra Navratri", 2028),
            IndianFestival("Ram Navami", "Ram Navami", 4, 4, "Major Festival", "Birth anniversary of Lord Rama", 2028),
            IndianFestival("Mahavir Jayanti", "Mahavir Jayanti", 4, 8, "Major Festival", "Birth anniversary of Lord Mahavira", 2028),
            IndianFestival("Eid-ul-Adha (Bakrid)", "Bakrid", 5, 5, "Major Festival", "Festival of Sacrifice", 2028),
            IndianFestival("Buddha Purnima", "Buddha Purnima", 5, 9, "Major Festival", "Birth anniversary of Gautam Buddha", 2028),
            IndianFestival("Rath Yatra", "Jagannath Rath Yatra", 6, 23, "Major Festival", "Chariot festival of Lord Jagannath", 2028),
            IndianFestival("Guru Purnima", "Guru Purnima", 7, 6, "Major Festival", "Day dedicated to spiritual and academic teachers", 2028),
            IndianFestival("Raksha Bandhan", "Rakhi", 8, 5, "Major Festival", "Festival celebrating brother-sister bond", 2028),
            IndianFestival("Janmashtami", "Shri Krishna Janmashtami", 8, 13, "Major Festival", "Birth anniversary of Lord Krishna", 2028),
            IndianFestival("Ganesh Chaturthi", "Ganesh Utsav", 8, 23, "Major Festival", "Arrival of Lord Ganesha", 2028),
            IndianFestival("Onam", "Onam", 9, 1, "Major Festival", "Harvest festival of Kerala", 2028),
            IndianFestival("Sharad Navratri Begins", "Navratri", 9, 19, "Major Festival", "Nine nights of Goddess Durga", 2028),
            IndianFestival("Dussehra / Vijayadashami", "Vijayadashami", 9, 27, "Major Festival", "Victory of good over evil", 2028),
            IndianFestival("Karwa Chauth", "Karwa Chauth", 10, 6, "Major Festival", "Fasting festival for married couples", 2028),
            IndianFestival("Dhanteras", "Dhanteras", 10, 15, "Major Festival", "First day of Diwali festivities", 2028),
            IndianFestival("Naraka Chaturdashi (Choti Diwali)", "Choti Diwali", 10, 16, "Major Festival", "Eve of Diwali", 2028),
            IndianFestival("Diwali / Deepavali", "Shubh Deepavali", 10, 17, "Major Festival", "Festival of Lights", 2028),
            IndianFestival("Govardhan Puja", "Govardhan Puja", 10, 18, "Major Festival", "Day after Diwali", 2028),
            IndianFestival("Bhai Dooj", "Bhai Dooj", 10, 19, "Major Festival", "Celebration of brother-sister bond", 2028),
            IndianFestival("Chhath Puja", "Chhath Parv", 10, 23, "Major Festival", "Ancient festival dedicated to Surya Dev", 2028),
            IndianFestival("Guru Nanak Jayanti", "Gurpurab", 11, 2, "Major Festival", "Birth anniversary of Guru Nanak Dev Ji", 2028)
        )
    )

    val INDIAN_FESTIVALS: List<IndianFestival>
        get() = getFestivalsForYear(getIstCalendar().get(Calendar.YEAR))

    fun getFestivalsForYear(year: Int): List<IndianFestival> {
        val fixedForYear = FIXED_ANNUAL_FESTIVALS.map { it.copy(year = year) }
        val lunarForYear = LUNAR_FESTIVALS_BY_YEAR[year].orEmpty()
        return (fixedForYear + lunarForYear).sortedWith(compareBy({ it.month }, { it.day }))
    }

    fun applyIndianDefaultsToProcess() {
        try {
            TimeZone.setDefault(IST_TIME_ZONE)
            Locale.setDefault(INDIA_LOCALE)
        } catch (_: Exception) {
        }
    }

    fun getIstCalendar(): Calendar {
        return Calendar.getInstance(IST_TIME_ZONE, INDIA_LOCALE)
    }

    fun formatIst(timestampMillis: Long, pattern: String = "EEE, dd MMM yyyy • hh:mm a"): String {
        val sdf = SimpleDateFormat(pattern, INDIA_LOCALE)
        sdf.timeZone = IST_TIME_ZONE
        return sdf.format(Date(timestampMillis))
    }

    fun getCurrentIstDateTimeString(): String {
        val cal = getIstCalendar()
        val sdf = SimpleDateFormat("EEEE, dd MMMM yyyy, hh:mm:ss a 'IST (UTC+05:30)'", INDIA_LOCALE)
        sdf.timeZone = IST_TIME_ZONE
        val hindiDay = getHindiDayName(cal.get(Calendar.DAY_OF_WEEK))
        val vikramSamvat = cal.get(Calendar.YEAR) + 57
        return "${sdf.format(cal.time)} | Hindi Vaar: $hindiDay | Vikram Samvat: $vikramSamvat"
    }

    fun getHindiDayName(dayOfWeek: Int): String {
        return when (dayOfWeek) {
            Calendar.SUNDAY -> "Ravivaar (Sunday)"
            Calendar.MONDAY -> "Somvaar (Monday)"
            Calendar.TUESDAY -> "Mangalvaar (Tuesday)"
            Calendar.WEDNESDAY -> "Budhvaar (Wednesday)"
            Calendar.THURSDAY -> "Guruvaar (Thursday)"
            Calendar.FRIDAY -> "Shukravaar (Friday)"
            Calendar.SATURDAY -> "Shanivaar (Saturday)"
            else -> ""
        }
    }

    private fun toFestivalCalendarMillis(year: Int, month: Int, day: Int): Long {
        return getIstCalendar().apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, 9)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    /**
     * Returns today's Indian festival/holiday if any, plus the next upcoming festivals.
     */
    fun getIndianCalendarPromptSummary(): String {
        val nowCal = getIstCalendar()
        val nowMillis = nowCal.timeInMillis
        val currentMonth = nowCal.get(Calendar.MONTH) + 1
        val currentDay = nowCal.get(Calendar.DAY_OF_MONTH)
        val currentYear = nowCal.get(Calendar.YEAR)

        val currentYearFestivals = getFestivalsForYear(currentYear)
        val nextYearFestivals = getFestivalsForYear(currentYear + 1)

        val todayFestivals = currentYearFestivals.filter { it.month == currentMonth && it.day == currentDay }

        val upcoming = (currentYearFestivals + nextYearFestivals)
            .map { fest -> fest to toFestivalCalendarMillis(fest.year, fest.month, fest.day) }
            .filter { (_, millis) -> millis >= nowMillis - 12 * 3600_000L }
            .sortedBy { it.second }
            .distinctBy { "${it.first.name}_${it.first.year}" }
            .take(6)

        val sb = StringBuilder()
        sb.append("\n[INDIAN CALENDAR, IST TIMEZONE & BHARAT DEFAULTS]:\n")
        sb.append("- Default Timezone: Indian Standard Time (IST - Asia/Kolkata, UTC+05:30)\n")
        sb.append("- Default Country & Currency: India (Bharat), Indian Rupee (₹ / INR), Lakhs/Crores numbering\n")
        sb.append("- Default Conversational Language: Hinglish (Natural mix of Hindi + English in Latin script)\n")
        if (todayFestivals.isNotEmpty()) {
            val todayText = todayFestivals.joinToString(" & ") { "${it.name} (${it.hindiName})" }
            sb.append("- TODAY'S INDIAN FESTIVAL / OCCASION: $todayText!\n")
        }
        sb.append("- Upcoming Indian Calendar Festivals & Holidays:\n")
        val dateFmt = SimpleDateFormat("dd MMM yyyy", INDIA_LOCALE).apply { timeZone = IST_TIME_ZONE }
        for ((fest, millis) in upcoming) {
            sb.append("  * ${fest.name} (${fest.hindiName}) on ${dateFmt.format(Date(millis))} [${fest.type}]\n")
        }
        return sb.toString()
    }

    /**
     * Checks if a text mentions an Indian festival (e.g. "Diwali", "Holi", "Rakhi", "Independence Day")
     * and resolves its next occurrence timestamp in IST using multi-year lunar + fixed dates.
     */
    fun resolveFestivalTimeMillis(text: String, nowCal: Calendar = getIstCalendar()): Pair<IndianFestival, Long>? {
        val lower = text.lowercase(Locale.ROOT)
        val currentYear = nowCal.get(Calendar.YEAR)
        val nowMillis = nowCal.timeInMillis

        val candidateYears = listOf(currentYear, currentYear + 1, currentYear + 2)
        val matches = mutableListOf<Pair<IndianFestival, Long>>()

        for (year in candidateYears) {
            for (fest in getFestivalsForYear(year)) {
                val nameParts = fest.name.lowercase(Locale.ROOT).split("/", "(", ")").map { it.trim() }.filter { it.length >= 4 }
                val hindiParts = fest.hindiName.lowercase(Locale.ROOT).split("/", "&").map { it.trim() }.filter { it.length >= 4 }
                val isHit = (nameParts + hindiParts).any { part ->
                    Regex("\\b${Regex.escape(part)}\\b").containsMatchIn(lower)
                }
                if (isHit) {
                    val millis = toFestivalCalendarMillis(year, fest.month, fest.day)
                    if (millis > nowMillis) {
                        matches.add(fest to millis)
                    }
                }
            }
        }

        return matches.minByOrNull { it.second }
    }
}
