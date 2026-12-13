package com.jarvis.assistant.data.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class ChatTurn(
    val id: String = UUID.randomUUID().toString(),
    val userTranscript: String,
    val jarvisResponse: String,
    val timestamp: Long = System.currentTimeMillis()
) {
    val formattedTime: String
        get() = com.jarvis.assistant.util.IndianCalendarHelper.formatIst(
            timestamp,
            "hh:mm:ss a"
        )
}
