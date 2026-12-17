package com.jarvis.assistant.data.memory

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "memories")
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val category: String,
    val key: String,
    val value: String,
    val rawText: String,
    val timestamp: Long = System.currentTimeMillis(),
    val temporalType: String = TEMPORAL_GENERAL,
    val resolvedTime: String? = null,
    val ruleType: String = RULE_TYPE_FACT,
    val targetKey: String = "",
    val preferredValue: String = "",
    val followUpAt: Long? = null,
    val isResolved: Boolean = false,
    val expiresAt: Long? = null,
    val lastAccessedAt: Long = System.currentTimeMillis(),
    val accessCount: Int = 0,
    val confidence: Float = 1.0f,
    val normalizedTokens: String = ""
) {
    companion object {
        const val CATEGORY_SKILLS = "Skills"
        const val CATEGORY_PERSONAL = "Personal"
        const val CATEGORY_PREFERENCES = "Preferences"
        const val CATEGORY_CONTACTS = "Contacts"
        const val CATEGORY_ROUTINES = "Routines"
        const val CATEGORY_NOTES = "Notes"
        const val CATEGORY_SESSION_BRIDGE = "SessionBridge"

        const val TEMPORAL_UPCOMING = "Upcoming"
        const val TEMPORAL_PAST = "Past"
        const val TEMPORAL_RECURRING = "Recurring"
        const val TEMPORAL_GENERAL = "General"

        const val RULE_TYPE_FACT = "FACT"
        const val RULE_TYPE_CONTACT_PREFERENCE = "CONTACT_PREFERENCE"
        const val RULE_TYPE_APP_PREFERENCE = "APP_PREFERENCE"
        const val RULE_TYPE_FOLLOW_UP_PLAN = "FOLLOW_UP_PLAN"

        val ALL_CATEGORIES = listOf(
            CATEGORY_SKILLS,
            CATEGORY_PERSONAL,
            CATEGORY_PREFERENCES,
            CATEGORY_CONTACTS,
            CATEGORY_ROUTINES,
            CATEGORY_NOTES
        )

        val ALL_TEMPORAL_TYPES = listOf(
            TEMPORAL_UPCOMING,
            TEMPORAL_PAST,
            TEMPORAL_RECURRING,
            TEMPORAL_GENERAL
        )
    }

    fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean {
        return expiresAt != null && expiresAt <= nowMillis
    }

    val formattedDate: String
        get() = com.jarvis.assistant.util.IndianCalendarHelper.formatIst(
            timestamp,
            "dd MMM yyyy • hh:mm a 'IST'"
        )
}
