package com.jarvis.assistant

import android.app.Application
import com.jarvis.assistant.security.SecurityManager
import com.jarvis.assistant.audio.VoskModelManager
import com.jarvis.assistant.automation.command.CommandExecutor
import com.jarvis.assistant.automation.contacts.ContactResolver
import com.jarvis.assistant.automation.phone.PhoneControlManager
import com.jarvis.assistant.automation.whatsapp.WhatsAppAssistant
import com.jarvis.assistant.automation.youtube.YouTubeAutomationManager
import com.jarvis.assistant.data.memory.MemoryDatabase
import com.jarvis.assistant.data.memory.MemoryManager
import com.jarvis.assistant.data.memory.MemoryRepository
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.data.preferences.YouTubePreferences
import com.jarvis.assistant.data.repository.ChatRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class JarvisApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var preferences: AppPreferences
        private set

    lateinit var chatRepository: ChatRepository
        private set

    lateinit var memoryDatabase: MemoryDatabase
        private set

    lateinit var memoryRepository: MemoryRepository
        private set

    lateinit var memoryManager: MemoryManager
        private set

    lateinit var sessionBridgeManager: com.jarvis.assistant.data.memory.SessionBridgeManager
        private set

    lateinit var backgroundMemoryObserver: com.jarvis.assistant.data.memory.BackgroundMemoryObserver
        private set

    lateinit var scheduleRepository: com.jarvis.assistant.data.schedule.ScheduleRepository
        private set

    lateinit var scheduleManager: com.jarvis.assistant.data.schedule.ScheduleManager
        private set

    lateinit var notificationManager: com.jarvis.assistant.automation.notification.JarvisNotificationManager
        private set

    lateinit var youTubePreferences: YouTubePreferences
        private set

    lateinit var youTubeAutomationManager: YouTubeAutomationManager
        private set

    lateinit var contactResolver: ContactResolver
        private set

    lateinit var phoneControlManager: PhoneControlManager
        private set

    lateinit var callManager: com.jarvis.assistant.automation.phone.JarvisCallManager
        private set

    lateinit var whatsAppAssistant: WhatsAppAssistant
        private set

    lateinit var taskLearningManager: com.jarvis.assistant.automation.learning.TaskLearningManager
        private set

    lateinit var voiceVolumeGuard: com.jarvis.assistant.audio.VoiceVolumeGuard
        private set

    val taskContextStack = com.jarvis.assistant.automation.context.TaskContextStack()

    lateinit var proactiveBriefingManager: com.jarvis.assistant.automation.proactive.ProactiveBriefingManager
        private set

    lateinit var commandExecutor: CommandExecutor
        private set

    override fun onCreate() {
        super.onCreate()
        ensureWebViewCacheDirs(this)
        com.jarvis.assistant.util.IndianCalendarHelper.applyIndianDefaultsToProcess()
        try {
            SecurityManager.verify(this)
        } catch (e: Throwable) {
            android.util.Log.e("JarvisApp", "Security verification notice: ${e.message}")
        }
        instance = this
        preferences = AppPreferences(this)
        voiceVolumeGuard = com.jarvis.assistant.audio.VoiceVolumeGuard(this, preferences)
        chatRepository = ChatRepository(preferences)

        // Memory & Schedule Systems
        memoryDatabase = MemoryDatabase.getInstance(this)
        memoryRepository = MemoryRepository(memoryDatabase.memoryDao())
        scheduleRepository = com.jarvis.assistant.data.schedule.ScheduleRepository(memoryDatabase.scheduleDao())
        scheduleManager = com.jarvis.assistant.data.schedule.ScheduleManager(this, scheduleRepository, chatRepository, appScope)
        notificationManager = com.jarvis.assistant.automation.notification.JarvisNotificationManager.getInstance(this)
        taskLearningManager = com.jarvis.assistant.automation.learning.TaskLearningManager.getInstance(this)

        sessionBridgeManager = com.jarvis.assistant.data.memory.SessionBridgeManager(
            repository = memoryRepository,
            taskContextStack = taskContextStack
        )
        memoryManager = MemoryManager(
            repository = memoryRepository,
            preferences = preferences,
            chatRepository = chatRepository,
            scope = appScope,
            scheduleManager = scheduleManager,
            notificationManager = notificationManager,
            sessionBridgeManager = sessionBridgeManager
        )
        backgroundMemoryObserver = com.jarvis.assistant.data.memory.BackgroundMemoryObserver(
            repository = memoryRepository,
            memoryManager = memoryManager,
            scope = appScope,
            isAutoLearningEnabled = { preferences.isAutoMemoryLearningEnabled }
        )

        // Automation Systems
        youTubePreferences = YouTubePreferences(this)
        youTubeAutomationManager = YouTubeAutomationManager(this, youTubePreferences)
        contactResolver = ContactResolver(this)
        phoneControlManager = PhoneControlManager(this, contactResolver)
        callManager = com.jarvis.assistant.automation.phone.JarvisCallManager.getInstance(this).also {
            it.startMonitoring()
        }
        whatsAppAssistant = WhatsAppAssistant(this, contactResolver)

        // Proactive Briefings & Follow-Up Coordinator
        proactiveBriefingManager = com.jarvis.assistant.automation.proactive.ProactiveBriefingManager(
            preferences = preferences,
            scheduleManager = scheduleManager,
            memoryRepository = memoryRepository,
            notificationManager = notificationManager,
            scope = appScope
        )

        // Command Engine
        commandExecutor = CommandExecutor(
            phoneManager = phoneControlManager,
            youtubeManager = youTubeAutomationManager,
            whatsappAssistant = whatsAppAssistant,
            memoryManager = memoryManager,
            notificationManager = notificationManager,
            scheduleManager = scheduleManager,
            callManager = callManager
        )

        VoskModelManager.init(this, CoroutineScope(Dispatchers.Default))

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
            override fun onActivityStarted(activity: android.app.Activity) {}
            override fun onActivityResumed(activity: android.app.Activity) {
                currentResumedActivity = activity
            }
            override fun onActivityPaused(activity: android.app.Activity) {
                if (currentResumedActivity === activity) {
                    currentResumedActivity = null
                }
            }
            override fun onActivityStopped(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {
                if (currentResumedActivity === activity) {
                    currentResumedActivity = null
                }
            }
        })
    }

    var currentResumedActivity: android.app.Activity? = null
        private set

    fun moveAppToBack(): Boolean {
        val act = currentResumedActivity ?: return false
        return try {
            act.moveTaskToBack(true)
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        lateinit var instance: JarvisApp
            private set

        private const val TAG = "JarvisApp"

        private val WEBVIEW_CACHE_SUBDIRS = arrayOf(
            "WebView",
            "WebView/Default",
            "WebView/Default/HTTP Cache",
            "WebView/Default/HTTP Cache/Code Cache",
            "WebView/Default/HTTP Cache/Code Cache/js",
            "WebView/Default/HTTP Cache/Code Cache/wasm"
        )

        /**
         * Ensures Chromium's Simple Cache directories exist and are readable/writable
         * before WebView initializes, preventing `simple_backend_impl.cc` errors when
         * directories are missing, stale, or inaccessible after install/update.
         */
        fun ensureWebViewCacheDirs(context: android.content.Context) {
            try {
                val baseCacheDir = context.cacheDir ?: return
                if (!baseCacheDir.exists()) {
                    baseCacheDir.mkdirs()
                }
                for (relativePath in WEBVIEW_CACHE_SUBDIRS) {
                    val dir = java.io.File(baseCacheDir, relativePath)
                    if (dir.exists() && (!dir.isDirectory || !dir.canRead() || !dir.canWrite() || !dir.canExecute() || dir.list() == null)) {
                        dir.deleteRecursively()
                    }
                    if (!dir.exists()) {
                        dir.mkdirs()
                    }
                    if (dir.isDirectory) {
                        dir.setReadable(true, true)
                        dir.setWritable(true, true)
                        dir.setExecutable(true, true)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Unable to prepare WebView cache dirs: ${e.message}")
            }
        }
    }
}

