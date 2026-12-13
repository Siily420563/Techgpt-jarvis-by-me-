package com.jarvis.assistant.automation.learning

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.data.memory.MemoryEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class RecordedTaskStep(
    val stepNumber: Int,
    val actionType: String, // "OPEN_APP", "CLICK", "LONG_CLICK", "TYPE", "SCROLL", "VOICE_NOTE"
    val packageName: String = "",
    val appName: String = "",
    val screenTitle: String = "",
    val targetLabel: String = "",
    val viewId: String = "",
    val typedText: String = "",
    val scrollDirection: String = "",
    var voiceExplanation: String = "",
    val timestamp: Long = System.currentTimeMillis()
) {
    fun toPromptStepString(): String {
        val voiceNote = if (voiceExplanation.isNotBlank()) " [User Note: \"$voiceExplanation\"]" else ""
        return when (actionType) {
            "OPEN_APP" -> "open_app(app_name=\"${appName.ifBlank { packageName }}\")$voiceNote"
            "CLICK" -> {
                val target = targetLabel.ifBlank { viewId.substringAfterLast("/") }
                val screenCtx = if (screenTitle.isNotBlank()) " (on '$screenTitle' in $appName)" else if (appName.isNotBlank()) " (in $appName)" else ""
                "click_ui_element(target_name=\"$target\")$screenCtx$voiceNote"
            }
            "LONG_CLICK" -> {
                val target = targetLabel.ifBlank { viewId.substringAfterLast("/") }
                "click_ui_element(target_name=\"$target\", description=\"long press\")$voiceNote"
            }
            "TYPE" -> {
                val field = if (targetLabel.isNotBlank() && !targetLabel.equals(typedText, ignoreCase = true)) {
                    ", target_input_name=\"$targetLabel\""
                } else ""
                "type_text(text=\"$typedText\"$field)$voiceNote"
            }
            "SCROLL" -> {
                val dir = scrollDirection.ifBlank { "down" }
                "scroll_screen(direction=\"$dir\")$voiceNote"
            }
            "VOICE_NOTE" -> {
                "Voice Instruction: \"$voiceExplanation\""
            }
            else -> "$actionType: $targetLabel $voiceNote"
        }
    }

    fun toHumanReadableLine(): String {
        val noteSuffix = if (voiceExplanation.isNotBlank()) " — (Voice: \"$voiceExplanation\")" else ""
        return when (actionType) {
            "OPEN_APP" -> "Open app '${appName.ifBlank { packageName }}'$noteSuffix"
            "CLICK" -> "Tap '${targetLabel.ifBlank { viewId.substringAfterLast("/") }}'${if (appName.isNotBlank()) " in $appName" else ""}$noteSuffix"
            "LONG_CLICK" -> "Long-press '${targetLabel.ifBlank { viewId.substringAfterLast("/") }}'$noteSuffix"
            "TYPE" -> "Type \"$typedText\"${if (targetLabel.isNotBlank() && targetLabel != typedText) " into '$targetLabel'" else ""}$noteSuffix"
            "SCROLL" -> "Scroll ${scrollDirection.ifBlank { "down" }} in ${appName.ifBlank { "screen" }}$noteSuffix"
            "VOICE_NOTE" -> "Spoken Rule: \"$voiceExplanation\""
            else -> "$actionType $targetLabel$noteSuffix"
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("stepNumber", stepNumber)
        put("actionType", actionType)
        put("packageName", packageName)
        put("appName", appName)
        put("screenTitle", screenTitle)
        put("targetLabel", targetLabel)
        put("viewId", viewId)
        put("typedText", typedText)
        put("scrollDirection", scrollDirection)
        put("voiceExplanation", voiceExplanation)
        put("timestamp", timestamp)
    }
}

/**
 * Manages "Teach Mode" (Learn by Demonstration — Voice + Touch).
 * Observes the user's real-time UI touches via AccessibilityService AND spoken instructions
 * during a teaching session, then synthesizes and saves a reusable Few-Shot Skill Example
 * into the Memory Core (`MemoryEntity.CATEGORY_SKILLS`).
 */
class TaskLearningManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "TaskLearningManager"

        @Volatile
        private var instance: TaskLearningManager? = null

        fun getInstance(context: Context): TaskLearningManager {
            return instance ?: synchronized(this) {
                instance ?: TaskLearningManager(context.applicationContext).also { instance = it }
            }
        }

        private val IGNORED_PACKAGES = setOf(
            "com.jarvis.assistant",
            "com.android.systemui",
            "com.google.android.inputmethod.latin",
            "com.samsung.android.honeyboard",
            "com.touchtype.swiftkey",
            "com.miui.securitycenter"
        )
    }

    private val _isTeaching = MutableStateFlow(false)
    val isTeaching: StateFlow<Boolean> = _isTeaching.asStateFlow()

    private val _currentTaskName = MutableStateFlow("")
    val currentTaskName: StateFlow<String> = _currentTaskName.asStateFlow()

    private val recordedSteps = mutableListOf<RecordedTaskStep>()
    private val pendingVoiceNotes = mutableListOf<String>()
    private var lastRecordedPackage: String = ""
    private var lastScrollRecordTime: Long = 0L
    private var lastClickSignature: String = ""
    private var lastClickTime: Long = 0L
    private var sessionStartTime: Long = 0L

    @Synchronized
    fun startTeaching(taskName: String): String {
        val cleanName = taskName
            .replace(Regex("(?i)^(hey jarvis|jarvis|please|main tumhe sikhata hoon|dekho|learn how to|teach mode for)\\s*"), "")
            .trim()
            .ifBlank { "Custom Taught Task" }

        recordedSteps.clear()
        pendingVoiceNotes.clear()
        lastRecordedPackage = ""
        lastScrollRecordTime = 0L
        lastClickSignature = ""
        lastClickTime = 0L
        sessionStartTime = System.currentTimeMillis()
        _currentTaskName.value = cleanName
        _isTeaching.value = true

        val userTitle = try {
            val prefs = JarvisApp.instance.preferences
            com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(prefs.personality, prefs.userName)
        } catch (_: Exception) {
            "Boss"
        }
        Log.i(TAG, "Started Teach Mode (Voice + Touch) for task: '$cleanName'")
        return "$userTitle, Teach Mode chalu ho gaya hai ('$cleanName' ke liye). Ab aap phone par wo kaam karke dikhaiye aur saath mein bolkar bhi samjha sakte hain. Jab poora ho jaye, to boliyega 'Jarvis, save kar lo'."
    }

    @Synchronized
    fun cancelTeaching(): String {
        val wasTeaching = _isTeaching.value
        val name = _currentTaskName.value
        _isTeaching.value = false
        _currentTaskName.value = ""
        recordedSteps.clear()
        pendingVoiceNotes.clear()
        val userTitle = try {
            val prefs = JarvisApp.instance.preferences
            com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(prefs.personality, prefs.userName)
        } catch (_: Exception) {
            "Boss"
        }
        Log.i(TAG, "Cancelled Teach Mode for '$name'")
        return if (wasTeaching) {
            "$userTitle, maine '$name' ka Teach Mode cancel kar diya hai aur koi step save nahi kiya."
        } else {
            "$userTitle, abhi koi Teach Mode active nahi hai."
        }
    }

    /**
     * Records spoken explanation from the user while Teach Mode is active.
     * Links the spoken instruction to the most recent touch step (if within 4 seconds)
     * or queues it for the next touch action / standalone voice step.
     */
    @Synchronized
    fun onUserSpeechDuringTeaching(userSpeech: String) {
        if (!_isTeaching.value) return
        val clean = userSpeech.trim()
        if (clean.isBlank() || clean.length < 3) return

        // Ignore stop/save/cancel commands here (handled by caller)
        if (isStopAndSaveTeachingPhrase(clean) || isCancelTeachingPhrase(clean)) return

        val now = System.currentTimeMillis()
        val lastStep = recordedSteps.lastOrNull()

        if (lastStep != null && (now - lastStep.timestamp) <= 4500L && lastStep.voiceExplanation.isBlank()) {
            lastStep.voiceExplanation = clean
            Log.i(TAG, "Attached voice explanation to step #${lastStep.stepNumber}: '$clean'")
        } else {
            pendingVoiceNotes.add(clean)
            Log.i(TAG, "Queued voice explanation during teaching: '$clean'")
        }
    }

    /**
     * Called from JarvisAccessibilityService.onAccessibilityEvent when Teach Mode is active.
     */
    @Synchronized
    fun onAccessibilityEvent(event: AccessibilityEvent, rootNode: AccessibilityNodeInfo?) {
        if (!_isTeaching.value) return
        val pkg = event.packageName?.toString() ?: return
        if (IGNORED_PACKAGES.contains(pkg)) return
        if (pkg.contains("inputmethod", ignoreCase = true) || pkg.contains("keyboard", ignoreCase = true)) return

        val now = System.currentTimeMillis()
        if (now - sessionStartTime < 400L) return

        val appLabel = resolveAppLabel(pkg)
        val screenTitle = extractScreenTitle(rootNode)

        // 1. Detect App Switch / Launch
        if (pkg != lastRecordedPackage && ! isLauncherPackage(pkg)) {
            lastRecordedPackage = pkg
            val voiceNote = consumePendingVoiceNotes()
            val stepNum = recordedSteps.size + 1
            val openStep = RecordedTaskStep(
                stepNumber = stepNum,
                actionType = "OPEN_APP",
                packageName = pkg,
                appName = appLabel,
                screenTitle = screenTitle,
                targetLabel = appLabel,
                voiceExplanation = voiceNote,
                timestamp = now
            )
            recordedSteps.add(openStep)
            Log.i(TAG, "Recorded Teach Step #$stepNum: OPEN_APP ($appLabel / $pkg)")
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                val source = event.source
                val label = extractBestLabel(event, source)
                val viewId = source?.viewIdResourceName ?: ""
                if (label.isBlank() && viewId.isBlank()) return

                val actionType = if (event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) "LONG_CLICK" else "CLICK"
                val sig = "$actionType|$pkg|$label|$viewId"
                if (sig == lastClickSignature && (now - lastClickTime) < 600L) {
                    return // Debounce duplicate click event
                }
                lastClickSignature = sig
                lastClickTime = now

                val voiceNote = consumePendingVoiceNotes()
                val stepNum = recordedSteps.size + 1
                val step = RecordedTaskStep(
                    stepNumber = stepNum,
                    actionType = actionType,
                    packageName = pkg,
                    appName = appLabel,
                    screenTitle = screenTitle,
                    targetLabel = label.ifBlank { viewId.substringAfterLast("/") },
                    viewId = viewId,
                    voiceExplanation = voiceNote,
                    timestamp = now
                )
                recordedSteps.add(step)
                Log.i(TAG, "Recorded Teach Step #$stepNum: $actionType '${step.targetLabel}' in $appLabel")
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val typed = event.text?.joinToString(" ") { it.toString() }?.trim() ?: ""
                if (typed.isBlank()) return
                val source = event.source
                val fieldHint = source?.hintText?.toString()?.trim()
                    ?: source?.contentDescription?.toString()?.trim()
                    ?: source?.viewIdResourceName?.substringAfterLast("/")
                    ?: "input field"

                // Coalesce consecutive TYPE events in the same package/field so typing "Rahul"
                // produces a single TYPE "Rahul" step instead of 5 partial steps!
                val last = recordedSteps.lastOrNull()
                if (last != null && last.actionType == "TYPE" && last.packageName == pkg) {
                    val updatedVoice = if (last.voiceExplanation.isNotBlank()) {
                        last.voiceExplanation
                    } else {
                        consumePendingVoiceNotes()
                    }
                    recordedSteps[recordedSteps.lastIndex] = last.copy(
                        typedText = typed,
                        voiceExplanation = updatedVoice,
                        timestamp = now
                    )
                    Log.d(TAG, "Updated coalesced Teach TYPE step #${last.stepNumber}: '$typed'")
                } else {
                    val voiceNote = consumePendingVoiceNotes()
                    val stepNum = recordedSteps.size + 1
                    val step = RecordedTaskStep(
                        stepNumber = stepNum,
                        actionType = "TYPE",
                        packageName = pkg,
                        appName = appLabel,
                        screenTitle = screenTitle,
                        targetLabel = fieldHint,
                        typedText = typed,
                        voiceExplanation = voiceNote,
                        timestamp = now
                    )
                    recordedSteps.add(step)
                    Log.i(TAG, "Recorded Teach Step #$stepNum: TYPE '$typed' into '$fieldHint'")
                }
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (now - lastScrollRecordTime < 1800L) return
                lastScrollRecordTime = now
                val last = recordedSteps.lastOrNull()
                if (last != null && last.actionType == "SCROLL" && last.packageName == pkg) {
                    return // Avoid cluttering with repeated scrolls on same screen
                }
                val dir = if (event.scrollDeltaY < 0) "up" else "down"
                val voiceNote = consumePendingVoiceNotes()
                val stepNum = recordedSteps.size + 1
                val step = RecordedTaskStep(
                    stepNumber = stepNum,
                    actionType = "SCROLL",
                    packageName = pkg,
                    appName = appLabel,
                    screenTitle = screenTitle,
                    scrollDirection = dir,
                    voiceExplanation = voiceNote,
                    timestamp = now
                )
                recordedSteps.add(step)
                Log.i(TAG, "Recorded Teach Step #$stepNum: SCROLL $dir in $appLabel")
            }
        }
    }

    /**
     * Stops Teach Mode, combines touch steps + voice explanations + optional AI summary,
     * and persists the learned skill in MemoryDatabase under `MemoryEntity.CATEGORY_SKILLS`.
     */
    suspend fun finishTeachingAndSave(
        overrideTaskName: String? = null,
        aiSummaryOrSteps: String? = null
    ): Pair<Boolean, String> {
        val activeName = overrideTaskName?.trim()?.takeIf { it.isNotBlank() }
            ?: _currentTaskName.value.ifBlank { "Custom Taught Task" }

        // Flush any remaining voice notes as VOICE_NOTE steps
        synchronized(this) {
            while (pendingVoiceNotes.isNotEmpty()) {
                val note = pendingVoiceNotes.removeAt(0)
                recordedSteps.add(
                    RecordedTaskStep(
                        stepNumber = recordedSteps.size + 1,
                        actionType = "VOICE_NOTE",
                        voiceExplanation = note
                    )
                )
            }
        }

        val stepsSnapshot = synchronized(this) { recordedSteps.toList() }
        _isTeaching.value = false
        _currentTaskName.value = ""

        val userTitle = try {
            val prefs = JarvisApp.instance.preferences
            com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(prefs.personality, prefs.userName)
        } catch (_: Exception) {
            "Boss"
        }

        if (stepsSnapshot.isEmpty() && aiSummaryOrSteps.isNullOrBlank()) {
            return Pair(
                false,
                "$userTitle, mujhe koi touch ya voice steps nahi mile. Aap dobara 'Jarvis, main tumhe sikhata hoon' bolkar steps karke dikha sakte hain."
            )
        }

        val formattedSkillText = buildFormattedSkillExample(
            taskName = activeName,
            steps = stepsSnapshot,
            aiExtraNotes = aiSummaryOrSteps
        )

        val stepsJson = JSONArray().apply {
            stepsSnapshot.forEach { put(it.toJson()) }
        }.toString()

        val stepCount = if (stepsSnapshot.isNotEmpty()) stepsSnapshot.size else 1
        val repo = JarvisApp.instance.memoryRepository
        val skillKey = "skill_${activeName.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").take(35)}"

        // Replace existing skill with the same key if user re-taught it
        repo.deleteMemoryByKey(skillKey)
        repo.saveMemory(
            rawText = formattedSkillText,
            category = MemoryEntity.CATEGORY_SKILLS,
            key = skillKey,
            value = stepsJson.ifBlank { formattedSkillText },
            temporalType = MemoryEntity.TEMPORAL_RECURRING,
            resolvedTime = "Steps: $stepCount | Voice+Touch"
        )

        Log.i(TAG, "Saved Taught Skill '$activeName' with $stepCount steps to Memory Core:\n$formattedSkillText")
        return Pair(
            true,
            "$userTitle, maine '$activeName' ke saare $stepCount steps (aapke touch aur voice instructions ke saath) apne Memory Core ke Learned Skills mein save kar liye hain! Agli baar jab aap ye kaam bolenge, main bilkul aise hi karunga."
        )
    }

    /**
     * Allows saving a skill directly when the user explains a workflow verbally or via UI
     * even without a separate multi-turn recording session.
     */
    suspend fun saveVerbalOrManualSkill(
        taskName: String,
        stepsDescription: String
    ): Pair<Boolean, String> {
        val cleanName = taskName.trim().ifBlank { "Custom Taught Task" }
        val cleanSteps = stepsDescription.trim()
        if (cleanSteps.isBlank()) {
            return Pair(false, "Please provide the steps for the skill.")
        }

        val formatted = buildString {
            append("Task: \"$cleanName\"\n")
            append("Workflow Steps: $cleanSteps")
        }

        val repo = JarvisApp.instance.memoryRepository
        val skillKey = "skill_${cleanName.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").take(35)}"
        repo.deleteMemoryByKey(skillKey)
        repo.saveMemory(
            rawText = formatted,
            category = MemoryEntity.CATEGORY_SKILLS,
            key = skillKey,
            value = cleanSteps,
            temporalType = MemoryEntity.TEMPORAL_RECURRING,
            resolvedTime = "Learned Skill (Voice/Manual)"
        )

        val userTitle = try {
            val prefs = JarvisApp.instance.preferences
            com.jarvis.assistant.data.model.GeminiConstants.getUserTitleForPersona(prefs.personality, prefs.userName)
        } catch (_: Exception) {
            "Boss"
        }

        return Pair(
            true,
            "$userTitle, maine '$cleanName' ka tarika apne Learned Skills mein save kar liya hai! Agli baar main ise isi example ke hisaab se karunga."
        )
    }

    private fun buildFormattedSkillExample(
        taskName: String,
        steps: List<RecordedTaskStep>,
        aiExtraNotes: String?
    ): String {
        val sb = StringBuilder()
        sb.append("Task: \"$taskName\"\n")
        if (steps.isNotEmpty()) {
            val humanChain = steps.mapIndexed { idx, step ->
                "${idx + 1}. ${step.toHumanReadableLine()}"
            }.joinToString("\n")
            val toolChain = steps.joinToString(" -> ") { it.toPromptStepString() } + " -> task_completed"
            sb.append("Demonstrated Steps:\n$humanChain\n")
            sb.append("Tool Execution Sequence: $toolChain")
        }
        if (!aiExtraNotes.isNullOrBlank()) {
            if (steps.isNotEmpty()) sb.append("\n")
            sb.append("Notes: ${aiExtraNotes.trim()}")
        }
        return sb.toString()
    }

    private fun consumePendingVoiceNotes(): String {
        if (pendingVoiceNotes.isEmpty()) return ""
        val combined = pendingVoiceNotes.joinToString("; ")
        pendingVoiceNotes.clear()
        return combined
    }

    private fun extractBestLabel(event: AccessibilityEvent, source: AccessibilityNodeInfo?): String {
        val eventText = event.text?.joinToString(" ") { it.toString().trim() }?.trim() ?: ""
        val eventDesc = event.contentDescription?.toString()?.trim() ?: ""
        val nodeText = source?.text?.toString()?.trim() ?: ""
        val nodeDesc = source?.contentDescription?.toString()?.trim() ?: ""

        val primary = when {
            nodeText.isNotBlank() && nodeText.length <= 60 -> nodeText
            nodeDesc.isNotBlank() && nodeDesc.length <= 60 -> nodeDesc
            eventText.isNotBlank() && eventText.length <= 60 -> eventText
            eventDesc.isNotBlank() && eventDesc.length <= 60 -> eventDesc
            else -> findChildLabel(source)
        }
        return primary.replace("\n", " ").trim()
    }

    private fun findChildLabel(node: AccessibilityNodeInfo?, depth: Int = 0): String {
        if (node == null || depth > 3) return ""
        val t = node.text?.toString()?.trim() ?: ""
        if (t.isNotBlank() && t.length <= 50) return t
        val d = node.contentDescription?.toString()?.trim() ?: ""
        if (d.isNotBlank() && d.length <= 50) return d
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val res = findChildLabel(child, depth + 1)
            if (res.isNotBlank()) return res
        }
        return ""
    }

    private fun extractScreenTitle(root: AccessibilityNodeInfo?): String {
        if (root == null) return ""
        val candidates = mutableListOf<String>()
        collectTopHeaders(root, candidates, 0)
        return candidates.firstOrNull { it.length in 2..40 } ?: ""
    }

    private fun collectTopHeaders(node: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int) {
        if (node == null || depth > 4 || out.size >= 3) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.top in 0..320) {
            val txt = node.text?.toString()?.trim() ?: ""
            if (txt.length in 2..40 && !node.isEditable) {
                out.add(txt)
            }
        }
        for (i in 0 until node.childCount) {
            collectTopHeaders(node.getChild(i), out, depth + 1)
        }
    }

    private fun resolveAppLabel(packageName: String): String {
        return try {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            packageName.substringAfterLast(".")
                .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
        }
    }

    private fun isLauncherPackage(pkg: String): Boolean {
        val lower = pkg.lowercase(Locale.ROOT)
        return lower.contains("launcher") || lower.contains("trebuchet") ||
            lower.contains("nexuslauncher") || lower == "com.sec.android.app.launcher" ||
            lower == "com.miui.home"
    }

    fun isStartTeachingPhrase(input: String): Boolean {
        val lower = input.lowercase(Locale.ROOT).trim()
        return lower.contains("main tumhe sikhata") ||
            lower.contains("mai tumhe sikhata") ||
            lower.contains("main sikhata hoon") ||
            lower.contains("mai sikhata hu") ||
            lower.contains("mujhe sikhane do") ||
            lower.contains("start teach mode") ||
            lower.contains("teach mode start") ||
            lower.contains("teach mode on") ||
            lower.contains("learn this task") ||
            lower.contains("let me teach you") ||
            lower.contains("i will teach you") ||
            lower.contains("dekho main kaise kar") ||
            lower.contains("dekho mai kaise kr") ||
            lower.contains("tumhe ek kaam sikhana") ||
            lower.contains("ek kaam sikhata")
    }

    fun extractTaskNameFromStartPhrase(input: String): String {
        val cleaned = input
            .replace(Regex("(?i)^(hey jarvis|hi jarvis|jarvis|ok jarvis)[,\\s]*"), "")
            .replace(
                Regex("(?i)(main tumhe sikhata hoon|mai tumhe sikhata hu|main sikhata hoon|mai sikhata hu|start teach mode|teach mode on|learn this task|let me teach you|i will teach you|dekho main kaise kar raha hoon|dekho mai kaise kr rha hu|\\bki\\b|\\bhow to\\b|\\bfor\\b)"),
                ""
            )
            .replace(Regex("(?i)(kaise karte hain|kaise krte hai|kaise karna hai|kaise krna hai)$"), "")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        return cleaned.ifBlank { "Custom Taught Task" }
    }

    fun isStopAndSaveTeachingPhrase(input: String): Boolean {
        val lower = input.lowercase(Locale.ROOT).trim()
        return lower.contains("save this task") ||
            lower.contains("save taught task") ||
            lower.contains("stop teach mode") ||
            lower.contains("finish teaching") ||
            lower.contains("ise save kar lo") ||
            lower.contains("isko save kar lo") ||
            lower.contains("task save kar lo") ||
            lower.contains("ho gaya save kar") ||
            lower.contains("bas ho gaya") ||
            lower.contains("seekh liya") ||
            ( _isTeaching.value && (
                lower == "save kar lo" ||
                lower == "save karo" ||
                lower == "done save it" ||
                lower == "ho gaya" ||
                lower == "save it"
            ))
    }

    fun isCancelTeachingPhrase(input: String): Boolean {
        val lower = input.lowercase(Locale.ROOT).trim()
        return _isTeaching.value && (
            lower.contains("cancel teach mode") ||
            lower.contains("stop without saving") ||
            lower.contains("mat save karo") ||
            lower.contains("save mat karo") ||
            lower.contains("teach mode band karo")
        )
    }
}
