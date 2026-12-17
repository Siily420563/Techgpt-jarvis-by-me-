package com.jarvis.assistant.automation.command

import android.util.Log
import com.jarvis.assistant.automation.notification.JarvisNotificationManager
import com.jarvis.assistant.automation.phone.PhoneControlManager
import com.jarvis.assistant.automation.whatsapp.WhatsAppAssistant
import com.jarvis.assistant.automation.youtube.YouTubeAutomationManager
import com.jarvis.assistant.data.memory.MemoryManager
import com.jarvis.assistant.data.schedule.ScheduleManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class CommandExecutor(
    private val phoneManager: PhoneControlManager,
    private val youtubeManager: YouTubeAutomationManager,
    private val whatsappAssistant: WhatsAppAssistant,
    private val memoryManager: MemoryManager,
    private val notificationManager: JarvisNotificationManager? = null,
    private val scheduleManager: ScheduleManager? = null,
    private val callManager: com.jarvis.assistant.automation.phone.JarvisCallManager? = null
) {
    companion object {
        private const val TAG = "CommandExecutor"
    }

    suspend fun execute(command: JarvisCommand): String = withContext(Dispatchers.Main) {
        Log.i(TAG, "Executing command: $command")
        when (command) {
            // YouTube
            is JarvisCommand.PlayYouTube -> {
                val resolvedSong = memoryManager.resolveSongQuery(command.query)
                memoryManager.trackSongPlay(resolvedSong)
                youtubeManager.playVideo(resolvedSong)
            }
            is JarvisCommand.SearchYouTube -> youtubeManager.searchYouTube(command.query)
            is JarvisCommand.PauseMedia -> youtubeManager.pausePlayback()
            is JarvisCommand.ResumeMedia -> youtubeManager.resumePlayback()
            is JarvisCommand.NextMedia -> youtubeManager.nextMedia()
            is JarvisCommand.PreviousMedia -> youtubeManager.previousMedia()
            is JarvisCommand.SubscribeChannel -> youtubeManager.subscribeToChannel()
            is JarvisCommand.ToggleFullscreen -> youtubeManager.toggleFullscreen()

            // Phone Controls
            is JarvisCommand.Flash -> phoneManager.setFlashlight(command.enabled)
            is JarvisCommand.Brightness -> {
                if (command.isRelative) {
                    phoneManager.adjustBrightness(command.delta > 0)
                } else {
                    phoneManager.setBrightnessPercent(command.level)
                }
            }
            is JarvisCommand.Volume -> {
                try {
                    com.jarvis.assistant.JarvisApp.instance.voiceVolumeGuard.onUserExplicitVolumeChange()
                } catch (_: Exception) {}
                if (command.isRelative) {
                    phoneManager.adjustVolume(command.delta > 0)
                } else {
                    phoneManager.setVolumePercent(command.level)
                }
            }
            is JarvisCommand.OpenApp -> phoneManager.openApp(command.packageName)
            is JarvisCommand.OpenWebUrls -> phoneManager.openMultipleUrls(command.urls)
            is JarvisCommand.PhoneCall -> phoneManager.makePhoneCall(command.contactOrNumber)
            is JarvisCommand.SearchWeb -> phoneManager.searchWeb(command.query)

            // WhatsApp & Notification Reply Confirmation
            is JarvisCommand.WhatsAppMessage -> whatsappAssistant.sendMessageDirectly(command.contact, command.message)
            is JarvisCommand.WhatsAppCall -> whatsappAssistant.makeCall(command.contact, command.video)
            is JarvisCommand.WhatsAppDeleteMessage -> whatsappAssistant.deleteLastMessage(command.contact, command.forEveryone)
            is JarvisCommand.ConfirmAction -> {
                if (notificationManager?.hasPendingReply() == true) {
                    if (command.confirmed) {
                        notificationManager.confirmAndSendReply().second
                    } else {
                        notificationManager.cancelPendingReply()
                    }
                } else {
                    if (command.confirmed) {
                        whatsappAssistant.confirmAndSend()
                    } else {
                        whatsappAssistant.cancelDraft()
                    }
                }
            }
            is JarvisCommand.DisambiguationChoice -> whatsappAssistant.handleDisambiguationChoice(command.choice)

            // Memory
            is JarvisCommand.Remember -> memoryManager.rememberFact(command.text)
            is JarvisCommand.Forget -> memoryManager.forgetFact(command.query)
            is JarvisCommand.WhatDoYouRemember -> memoryManager.getWhatDoYouRemember()
            is JarvisCommand.RecallBirthday -> memoryManager.getBirthdayResponse()
            is JarvisCommand.RecallFavoriteSong -> memoryManager.getFavoriteSongResponse()
            is JarvisCommand.RecallRoutine -> memoryManager.getRoutineResponse()
            is JarvisCommand.GoToBackground -> "Going to background."
            is JarvisCommand.GoToHomeScreen -> phoneManager.goToHomeScreen()

            // Notification Intelligence & Confirmed Voice Reply
            is JarvisCommand.ReadNotifications -> {
                notificationManager?.getNotificationsSummary(command.appOrSenderFilter)
                    ?: "Notification manager is not available."
            }
            is JarvisCommand.ReplyNotification -> {
                notificationManager?.stageVoiceReply(command.targetSenderOrApp, command.message)?.second
                    ?: "Notification reply service is not available."
            }

            // Inbuilt Personal Schedule & Calendar
            is JarvisCommand.AddScheduleItem -> {
                val mgr = scheduleManager ?: return@withContext "Schedule service is not available."
                val saved = withContext(Dispatchers.IO) {
                    mgr.addScheduleItem(
                        title = command.title,
                        category = command.category,
                        scheduledIsoOrText = command.timeExpression,
                        recurrence = command.recurrence
                    )
                }
                val userTitle = try {
                    val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
                    com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(prefs.personality, prefs.userName)
                } catch (_: Exception) {
                    "Boss"
                }
                "Done $userTitle! I have marked '${saved.title}' (${saved.category}) in your schedule for ${saved.formattedScheduledTime}."
            }
            is JarvisCommand.ReadSchedule -> {
                val mgr = scheduleManager ?: return@withContext "Schedule service is not available."
                withContext(Dispatchers.IO) {
                    mgr.getScheduleSummary(command.filter)
                }
            }
            is JarvisCommand.CompleteScheduleItem -> {
                val mgr = scheduleManager ?: return@withContext "Schedule service is not available."
                withContext(Dispatchers.IO) {
                    mgr.completeScheduleItem(command.keyword)
                }
            }

            // Saved-Contact Incoming Call Management
            is JarvisCommand.AnswerIncomingCall -> {
                callManager?.answerIncomingCall(onSpeaker = command.onSpeaker)
                    ?: "Call manager is not available."
            }
            is JarvisCommand.RejectIncomingCall -> {
                callManager?.rejectIncomingCall()
                    ?: "Call manager is not available."
            }
            is JarvisCommand.RejectCallWithMessage -> {
                callManager?.rejectCallWithMessage(
                    customMessage = command.customMessage,
                    explicitChannel = command.explicitChannel
                ) ?: "Call manager is not available."
            }
            is JarvisCommand.ConfirmCallRejectChannel -> {
                callManager?.confirmRejectMessageChannel(command.channel)
                    ?: "Call manager is not available."
            }

            // Live Persona Switching & Background System Toggles
            is JarvisCommand.SwitchPersona -> {
                com.jarvis.assistant.background.JarvisConversationService.switchPersonaLive(
                    targetPersona = command.targetPersona,
                    announceGreeting = true
                )
                "Switched persona to ${command.targetPersona}."
            }
            is JarvisCommand.ToggleSystemSetting -> {
                val res = withContext(Dispatchers.IO) {
                    com.jarvis.assistant.automation.phone.WifiAndTileBackgroundToggler.toggleSystemSettingInBackground(
                        context = com.jarvis.assistant.JarvisApp.instance,
                        phoneControlManager = phoneManager,
                        setting = command.setting,
                        state = command.state
                    )
                }
                res.message
            }

            // Complete Real-Life Assistant Commands
            is JarvisCommand.GetWeather -> {
                val savedCity = try { com.jarvis.assistant.JarvisApp.instance.preferences.userLocation } catch (_: Exception) { "" }
                val report = withContext(Dispatchers.IO) {
                    com.jarvis.assistant.network.WeatherEngine.fetchWeather(command.city.orEmpty(), savedCity)
                }
                report?.toConciseSummary() ?: "Could not fetch live weather right now."
            }
            is JarvisCommand.GetDailyBriefing -> {
                withContext(Dispatchers.IO) {
                    com.jarvis.assistant.JarvisApp.instance.proactiveBriefingManager.buildDailyBriefing(command.period)
                }
            }
            is JarvisCommand.GetDeviceStatus -> {
                phoneManager.getDeviceStatus()
            }
            is JarvisCommand.SetAlarmOrTimer -> {
                phoneManager.setAlarmOrTimer(
                    mode = command.mode,
                    hour = command.hour,
                    minute = command.minute,
                    durationMinutes = command.durationMinutes,
                    durationSeconds = command.durationSeconds,
                    label = command.label
                ).second
            }
            is JarvisCommand.SendSms -> {
                phoneManager.sendSms(command.recipient, command.message).second
            }
            is JarvisCommand.SetScreenVision -> {
                val ok = com.jarvis.assistant.background.JarvisConversationService.requestAutoScreenVisionSuspending(command.enabled)
                if (command.enabled) {
                    if (ok) "Screen Vision is now active." else "Screen capture consent is required to start Screen Vision."
                } else {
                    "Screen Vision turned off."
                }
            }
        }
    }
}

