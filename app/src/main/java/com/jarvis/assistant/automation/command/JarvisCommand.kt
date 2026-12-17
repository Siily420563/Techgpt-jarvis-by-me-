package com.jarvis.assistant.automation.command

sealed class JarvisCommand {
    data class PlayYouTube(val query: String) : JarvisCommand()
    data class SearchYouTube(val query: String) : JarvisCommand()
    data class OpenApp(val packageName: String) : JarvisCommand()
    data class WhatsAppMessage(val contact: String, val message: String) : JarvisCommand()
    data class WhatsAppCall(val contact: String, val video: Boolean) : JarvisCommand()
    data class WhatsAppDeleteMessage(val contact: String?, val forEveryone: Boolean) : JarvisCommand()
    object SubscribeChannel : JarvisCommand()
    object ToggleFullscreen : JarvisCommand()
    data class Brightness(val level: Int, val isRelative: Boolean = false, val delta: Int = 0) : JarvisCommand()
    data class Volume(val level: Int, val isRelative: Boolean = false, val delta: Int = 0) : JarvisCommand()
    data class Flash(val enabled: Boolean) : JarvisCommand()
    data class Remember(val text: String) : JarvisCommand()
    data class Forget(val query: String) : JarvisCommand()
    object WhatDoYouRemember : JarvisCommand()
    data class SearchWeb(val query: String) : JarvisCommand()
    data class OpenWebUrls(val urls: List<String>) : JarvisCommand()
    data class PhoneCall(val contactOrNumber: String) : JarvisCommand()
    object PauseMedia : JarvisCommand()
    object ResumeMedia : JarvisCommand()
    object NextMedia : JarvisCommand()
    object PreviousMedia : JarvisCommand()
    data class ConfirmAction(val confirmed: Boolean) : JarvisCommand()
    data class DisambiguationChoice(val choice: String) : JarvisCommand()
    object RecallBirthday : JarvisCommand()
    object RecallFavoriteSong : JarvisCommand()
    object RecallRoutine : JarvisCommand()
    object GoToBackground : JarvisCommand()
    object GoToHomeScreen : JarvisCommand()

    // Notification Intelligence & Voice Reply
    data class ReadNotifications(val appOrSenderFilter: String? = null) : JarvisCommand()
    data class ReplyNotification(val targetSenderOrApp: String, val message: String) : JarvisCommand()

    // Inbuilt Personal Schedule & Calendar
    data class AddScheduleItem(
        val title: String,
        val timeExpression: String? = null,
        val category: String = "Task",
        val recurrence: String = "ONCE"
    ) : JarvisCommand()
    data class ReadSchedule(val filter: String = "upcoming") : JarvisCommand()
    data class CompleteScheduleItem(val keyword: String) : JarvisCommand()

    // Saved-Contact Incoming Call Management
    data class AnswerIncomingCall(val onSpeaker: Boolean = false) : JarvisCommand()
    object RejectIncomingCall : JarvisCommand()
    data class RejectCallWithMessage(
        val customMessage: String? = null,
        val explicitChannel: String? = null
    ) : JarvisCommand()
    data class ConfirmCallRejectChannel(val channel: String) : JarvisCommand()

    // Live Persona Switching & Background System Toggles
    data class SwitchPersona(val targetPersona: String) : JarvisCommand()
    data class ToggleSystemSetting(val setting: String, val state: String = "on") : JarvisCommand()

    // Complete Real-Life Assistant Commands (Weather, Briefings, Diagnostics, Alarms/Timers, SMS)
    data class GetWeather(val city: String? = null) : JarvisCommand()
    data class GetDailyBriefing(val period: String = "auto") : JarvisCommand()
    object GetDeviceStatus : JarvisCommand()
    data class SetAlarmOrTimer(
        val mode: String,
        val hour: Int? = null,
        val minute: Int? = null,
        val durationMinutes: Int? = null,
        val durationSeconds: Int? = null,
        val label: String? = null
    ) : JarvisCommand()
    data class SendSms(val recipient: String, val message: String) : JarvisCommand()
    data class SetScreenVision(val enabled: Boolean) : JarvisCommand()
}

