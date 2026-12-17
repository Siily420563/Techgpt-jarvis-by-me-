package com.jarvis.assistant.vision

import android.graphics.PointF
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale
import kotlin.math.abs

/**
 * Structured representation of an interactive or visible UI element
 * extracted directly from the Android Accessibility Tree with exact pixel bounds.
 */
data class UiElementInfo(
    val id: Int,
    val text: String,
    val contentDescription: String,
    val className: String,
    val viewId: String,
    val bounds: Rect,
    val isClickable: Boolean,
    val isCheckable: Boolean,
    val isChecked: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean
) {
    val center: PointF
        get() = PointF(bounds.exactCenterX(), bounds.exactCenterY())

    val primaryLabel: String
        get() = when {
            text.isNotBlank() -> text
            contentDescription.isNotBlank() -> contentDescription
            viewId.isNotBlank() -> viewId.substringAfterLast("/")
            else -> className.substringAfterLast(".")
        }

    fun isSwitchOrToggle(): Boolean {
        return isCheckable || className.contains("Switch", ignoreCase = true) ||
                className.contains("CheckBox", ignoreCase = true) ||
                className.contains("ToggleButton", ignoreCase = true)
    }

    val hasTextOrDesc: Boolean
        get() = text.isNotBlank() || contentDescription.isNotBlank()

    val isImageOrThumbnail: Boolean
        get() {
            val simpleClass = className.substringAfterLast(".").lowercase(Locale.ROOT)
            val simpleVid = viewId.substringAfterLast("/").lowercase(Locale.ROOT)
            val lbl = primaryLabel.lowercase(Locale.ROOT)

            val isImgClass = simpleClass.contains("image") || simpleClass.contains("photo") || simpleClass.contains("thumb") || simpleClass.contains("picture")
            val isImgVid = simpleVid.contains("thumb") || simpleVid.contains("image") || simpleVid.contains("photo") || simpleVid.contains("pic") || simpleVid.contains("icon_thumbnail")
            val isImgLabel = lbl.endsWith(".jpg") || lbl.endsWith(".jpeg") || lbl.endsWith(".png") || lbl.endsWith(".webp") ||
                    lbl.startsWith("img_") || lbl.startsWith("pxl_") || lbl.startsWith("photo") || lbl == "image" || lbl == "photo"

            return (isImgClass || isImgVid || isImgLabel) && bounds.width() >= 60 && bounds.height() >= 60
        }

    val isGenericContainer: Boolean
        get() {
            if (hasTextOrDesc) return false
            if (isImageOrThumbnail) return false
            val simple = className.substringAfterLast(".").lowercase(Locale.ROOT)
            return simple in GENERIC_CONTAINERS
        }

    companion object {
        val GENERIC_CONTAINERS = setOf(
            "framelayout", "linearlayout", "relativelayout", "viewgroup",
            "view", "viewpager", "recyclerview", "scrollview", "nestedscrollview",
            "cardview", "coordinatorlayout", "constraintlayout"
        )
    }
}

/**
 * Dual-Anchor UI Grounding Engine.
 * Traverses Android's native Accessibility hierarchy and maps high-level
 * visual intents and spoken targets directly to hardware-accurate pixel bounding boxes.
 */
class UiGroundingEngine {

    companion object {
        private const val TAG = "UiGroundingEngine"

        private fun logI(msg: String) {
            try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
        }

        private fun logE(msg: String) {
            try { Log.e(TAG, msg) } catch (_: RuntimeException) {}
        }

        fun buildScreenFingerprintFromParts(
            pkg: String,
            title: String,
            focusedSig: String,
            items: List<String>
        ): String {
            return buildString {
                append(pkg.trim().lowercase(Locale.ROOT)).append('|')
                append(title.trim().lowercase(Locale.ROOT)).append('|')
                append(focusedSig.trim()).append('|')
                append(items.size).append('|')
                items.forEach { append(it).append(';') }
            }
        }
    }

    /**
     * Extracts all interactive or descriptive elements currently visible on the screen.
     */
    fun scanScreen(root: AccessibilityNodeInfo?): List<UiElementInfo> {
        if (root == null) return emptyList()
        return scanRoots(listOf(root))
    }

    /**
     * Traverses multiple window roots (application, dialogs, bottom sheets, system overlays)
     * and returns a deduplicated, unified list of visible interactive and text elements.
     */
    fun scanRoots(roots: List<AccessibilityNodeInfo>): List<UiElementInfo> {
        if (roots.isEmpty()) return emptyList()
        val elements = mutableListOf<UiElementInfo>()
        val seenBoundsAndLabels = mutableSetOf<String>()
        var nextId = 1

        fun traverse(node: AccessibilityNodeInfo) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)

            var text = node.text?.toString()?.trim() ?: ""
            var desc = node.contentDescription?.toString()?.trim() ?: ""
            val cls = node.className?.toString() ?: ""
            val vid = node.viewIdResourceName ?: ""
            val isClickable = node.isClickable || node.parent?.isClickable == true
            val isCheckable = node.isCheckable
            val isEditable = node.isEditable || cls.contains("EditText", ignoreCase = true)
            val isScrollable = node.isScrollable

            // If a clickable row/card has no direct text, extract combined text from its descendants
            if (text.isBlank() && desc.isBlank() && node.childCount > 0 && isClickable) {
                val childTexts = collectNodeText(node)
                if (childTexts.isNotEmpty()) {
                    text = childTexts.joinToString(" • ")
                }
            }

            // Filter out 0-sized or offscreen invisible elements
            val isVisible = bounds.width() > 5 && bounds.height() > 5

            val isInteractiveOrMeaningful = isVisible && (
                isClickable || isCheckable || isEditable || isScrollable ||
                text.isNotBlank() || desc.isNotBlank()
            )

            if (isInteractiveOrMeaningful) {
                val label = if (text.isNotBlank()) text else desc
                val dedupKey = "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}:$label"
                if (!seenBoundsAndLabels.contains(dedupKey)) {
                    seenBoundsAndLabels.add(dedupKey)
                    elements.add(
                        UiElementInfo(
                            id = nextId++,
                            text = text,
                            contentDescription = desc,
                            className = cls,
                            viewId = vid,
                            bounds = bounds,
                            isClickable = isClickable,
                            isCheckable = isCheckable,
                            isChecked = node.isChecked,
                            isEditable = isEditable,
                            isScrollable = isScrollable
                        )
                    )
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                traverse(child)
            }
        }

        try {
            for (root in roots) {
                traverse(root)
            }
        } catch (e: Exception) {
            logE("Error traversing accessibility tree: ${e.message}")
        }

        return elements
    }

    sealed class GroundingResult {
        data class SingleMatch(val element: UiElementInfo) : GroundingResult()
        data class MultipleMatches(val query: String, val candidates: List<UiElementInfo>) : GroundingResult()
        object NotFound : GroundingResult()
    }

    /**
     * Resolves the target element with strict disambiguation:
     * returns SingleMatch, MultipleMatches (when >=2 distinct visible controls compete), or NotFound.
     */
    fun findTargetElementDetailed(
        elements: List<UiElementInfo>,
        targetName: String,
        isToggleIntent: Boolean = false,
        elementId: Int? = null
    ): GroundingResult {
        if (elementId != null && elementId > 0) {
            elements.firstOrNull { it.id == elementId }?.let { return GroundingResult.SingleMatch(it) }
        }

        val query = targetName.trim().lowercase(Locale.ROOT)
        if (query.isBlank()) return GroundingResult.NotFound

        val cleanQuery = query.replace("[^a-zA-Z0-9]".toRegex(), "")
        val strippedQuery = query
            .replace("\\b(channel|group|folder|chat|app|page|tab|telegram|whatsapp|file)\\b".toRegex(RegexOption.IGNORE_CASE), "")
            .trim()
        val cleanStrippedQuery = strippedQuery.replace("[^a-zA-Z0-9]".toRegex(), "")

        // Case 1: Toggle/Switch intent for a labeled item (e.g. "enable Wireless Debugging")
        if (isToggleIntent) {
            val labelMatches = deduplicateLogicalElements(elements.filter {
                val text = it.text.lowercase(Locale.ROOT)
                val desc = it.contentDescription.lowercase(Locale.ROOT)
                val cleanText = text.replace("[^a-zA-Z0-9]".toRegex(), "")
                text.contains(query) || desc.contains(query) ||
                    (cleanQuery.isNotEmpty() && cleanText.contains(cleanQuery)) ||
                    query.contains(text.takeIf { t -> t.length > 3 } ?: "____")
            }.sortedBy { abs(it.primaryLabel.length - query.length) })

            if (labelMatches.size > 1) {
                // Only disambiguate if top matches point to distinct toggle rows
                val topLen = labelMatches.first().primaryLabel.length
                val competing = labelMatches.filter { abs(it.primaryLabel.length - topLen) <= 4 }
                if (competing.size > 1 && competing.map { it.primaryLabel.lowercase(Locale.ROOT) }.distinct().size > 1) {
                    return GroundingResult.MultipleMatches(targetName, competing.take(5))
                }
            }

            val labelElement = labelMatches.firstOrNull()
            if (labelElement != null) {
                val adjacentSwitch = elements.filter {
                    it.isSwitchOrToggle() &&
                        abs(it.bounds.centerY() - labelElement.bounds.centerY()) < 150 &&
                        it.bounds.centerX() >= labelElement.bounds.centerX()
                }.minByOrNull {
                    abs(it.bounds.centerY() - labelElement.bounds.centerY())
                }

                if (adjacentSwitch != null) {
                    logI("Grounded toggle intent: matched adjacent switch ${adjacentSwitch.id} for label '${labelElement.text}'")
                    return GroundingResult.SingleMatch(adjacentSwitch)
                }

                if (labelElement.isClickable || labelElement.isCheckable) {
                    return GroundingResult.SingleMatch(labelElement)
                }
            }
        }

        // Case 2: Exact text or Normalized match (e.g. "TechGPTX" matches "TechGpt X")
        val exactMatches = deduplicateLogicalElements(elements.filter {
            val text = it.text.lowercase(Locale.ROOT)
            val desc = it.contentDescription.lowercase(Locale.ROOT)
            val cleanText = text.replace("[^a-zA-Z0-9]".toRegex(), "")
            val cleanDesc = desc.replace("[^a-zA-Z0-9]".toRegex(), "")

            text == query || desc == query ||
                (cleanQuery.isNotEmpty() && (cleanText == cleanQuery || cleanDesc == cleanQuery)) ||
                (cleanStrippedQuery.isNotEmpty() && (cleanText == cleanStrippedQuery || cleanDesc == cleanStrippedQuery))
        })
        if (exactMatches.size == 1) return GroundingResult.SingleMatch(exactMatches.first())
        if (exactMatches.size > 1) {
            return GroundingResult.MultipleMatches(targetName, exactMatches.take(5))
        }

        // Case 3: Normalized Substring Containment (e.g. "techgpt" inside "techgptx")
        val substringMatches = deduplicateLogicalElements(elements.filter {
            val text = it.text.lowercase(Locale.ROOT)
            val desc = it.contentDescription.lowercase(Locale.ROOT)
            val cleanText = text.replace("[^a-zA-Z0-9]".toRegex(), "")
            val cleanDesc = desc.replace("[^a-zA-Z0-9]".toRegex(), "")

            (cleanQuery.length >= 3 && (cleanText.contains(cleanQuery) || cleanDesc.contains(cleanQuery) ||
                cleanQuery.contains(cleanText.takeIf { t -> t.length >= 3 } ?: "____"))) ||
                (cleanStrippedQuery.length >= 3 && (cleanText.contains(cleanStrippedQuery) || cleanDesc.contains(cleanStrippedQuery) ||
                    cleanStrippedQuery.contains(cleanText.takeIf { t -> t.length >= 3 } ?: "____")))
        })
        if (substringMatches.size == 1) return GroundingResult.SingleMatch(substringMatches.first())
        if (substringMatches.size > 1) {
            val distinctLabels = substringMatches.map { it.primaryLabel.trim().lowercase(Locale.ROOT) }.distinct()
            if (distinctLabels.size > 1 || substringMatches.any { it.isClickable || it.isCheckable }) {
                return GroundingResult.MultipleMatches(targetName, substringMatches.take(5))
            }
            return GroundingResult.SingleMatch(substringMatches.first())
        }

        // Case 4: Token/Word Overlap (strictly restricted to interactive elements so random labels aren't clicked)
        val queryTokens = query.split("\\s+".toRegex()).filter { it.length > 2 }
        if (queryTokens.isNotEmpty()) {
            val interactiveElements = elements.filter { it.isClickable || it.isCheckable || it.isEditable }
            val requiredMatches = if (queryTokens.size >= 2) 2 else 1
            val scored = interactiveElements.mapNotNull { el ->
                val elText = el.primaryLabel.lowercase(Locale.ROOT)
                val count = queryTokens.count { token -> elText.contains(token) }
                if (count >= requiredMatches) el to count else null
            }
            if (scored.isNotEmpty()) {
                val maxScore = scored.maxOf { it.second }
                val topCandidates = deduplicateLogicalElements(
                    scored.filter { it.second == maxScore }
                        .sortedBy { it.first.primaryLabel.length }
                        .map { it.first }
                )
                if (topCandidates.size == 1) return GroundingResult.SingleMatch(topCandidates.first())
                if (topCandidates.size > 1) {
                    return GroundingResult.MultipleMatches(targetName, topCandidates.take(5))
                }
            }
        }

        // Case 5: Search input intent ("search", "find", "query")
        if (query.contains("search") || query.contains("type") || query.contains("find")) {
            val editables = deduplicateLogicalElements(elements.filter { it.isEditable })
            if (editables.size == 1) return GroundingResult.SingleMatch(editables.first())
            if (editables.size > 1) return GroundingResult.MultipleMatches(targetName, editables.take(5))
        }

        // Case 6: Spatial position or generic image matching (e.g. "image at top-center", "first photo", "photo at top right")
        val spatialTerms = listOf(
            "top-left", "top left", "top-center", "top center", "top-right", "top right",
            "mid-left", "mid left", "mid-center", "mid center", "mid-right", "mid right",
            "bottom-left", "bottom left", "bottom-center", "bottom center", "bottom-right", "bottom right"
        )
        val dynamicWidth = (elements.maxOfOrNull { it.bounds.right } ?: 1080).coerceAtLeast(720)
        val dynamicHeight = (elements.maxOfOrNull { it.bounds.bottom } ?: 2400).coerceAtLeast(1280)
        val combinedText = "$query $cleanStrippedQuery".lowercase(Locale.ROOT)
        for (spatial in spatialTerms) {
            if (combinedText.contains(spatial)) {
                val normSpatial = spatial.replace(" ", "-")
                val matched = elements.filter { it.isImageOrThumbnail }.firstOrNull { el ->
                    val elSpatial = getSpatialPosition(el.bounds, dynamicWidth, dynamicHeight).lowercase(Locale.ROOT)
                    elSpatial == normSpatial
                }
                if (matched != null) return GroundingResult.SingleMatch(matched)
            }
        }

        if (query == "image" || query == "photo" || query == "thumbnail" || query == "picture" ||
            query.contains("first photo") || query.contains("first image")
        ) {
            elements.firstOrNull { it.isImageOrThumbnail }?.let { return GroundingResult.SingleMatch(it) }
        }

        // Case 7: Phonetic Indian/Hinglish fallback for voice ASR spelling drift (e.g., "Samir" vs "Sameer")
        val phoneticQueryTokens = com.jarvis.assistant.automation.command.HinglishNormalizer
            .normalizeForMemoryIndex(targetName)
            .split(Regex("\\s+"))
            .filter { it.length >= 3 }
            .map { com.jarvis.assistant.automation.command.HinglishNormalizer.phoneticSignature(it) }
            .filter { it.length >= 3 }
        if (phoneticQueryTokens.isNotEmpty()) {
            val interactive = elements.filter { (it.isClickable || it.isCheckable || it.isEditable) && it.hasTextOrDesc }
            val phoneticMatches = deduplicateLogicalElements(interactive.filter { el ->
                val elTokens = el.primaryLabel.lowercase(Locale.ROOT)
                    .split(Regex("[^a-z0-9]+"))
                    .filter { it.length >= 3 }
                    .map { com.jarvis.assistant.automation.command.HinglishNormalizer.phoneticSignature(it) }
                phoneticQueryTokens.all { qPhon -> elTokens.any { it == qPhon || it.contains(qPhon) } }
            })
            if (phoneticMatches.size == 1) return GroundingResult.SingleMatch(phoneticMatches.first())
            if (phoneticMatches.size > 1) return GroundingResult.MultipleMatches(targetName, phoneticMatches.take(5))
        }

        return GroundingResult.NotFound
    }

    /**
     * Detects active spinners, progress bars, or "Loading..." banners so automation loops
     * can wait patiently before classifying a screen update as a no-op.
     */
    fun hasActiveLoadingIndicator(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        var found = false
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (found || depth > 14) return
            val cls = node.className?.toString()?.lowercase(Locale.ROOT) ?: ""
            if (cls.contains("progressbar") || cls.contains("progress") && node.isVisibleToUser) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 8 && rect.height() > 8) {
                    found = true
                    return
                }
            }
            val label = "${node.text ?: ""} ${node.contentDescription ?: ""}".trim().lowercase(Locale.ROOT)
            if (node.isVisibleToUser && label.length in 5..50 &&
                (label.contains("loading") || label.contains("please wait") || label.contains("fetching") || label.contains("connecting"))
            ) {
                found = true
                return
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
                if (found) return
            }
        }
        try {
            walk(root, 0)
        } catch (_: Exception) {}
        return found
    }

    /**
     * Resolves an editable input field strictly without silent wrong-field fallback.
     */
    fun findEditableInputDetailed(
        elements: List<UiElementInfo>,
        targetInputName: String?
    ): GroundingResult {
        val editables = deduplicateLogicalElements(elements.filter { it.isEditable })
        if (editables.isEmpty()) return GroundingResult.NotFound

        val requested = targetInputName?.trim().orEmpty()
        if (requested.isBlank()) {
            return if (editables.size == 1) {
                GroundingResult.SingleMatch(editables.first())
            } else {
                GroundingResult.MultipleMatches("input field", editables.take(5))
            }
        }

        val query = requested.lowercase(Locale.ROOT)
        val cleanQuery = query.replace("[^a-zA-Z0-9]".toRegex(), "")
        val directMatches = deduplicateLogicalElements(editables.filter { el ->
            val label = "${el.text} ${el.contentDescription} ${el.viewId}".lowercase(Locale.ROOT)
            val cleanLabel = label.replace("[^a-zA-Z0-9]".toRegex(), "")
            label.contains(query) || (cleanQuery.length >= 2 && cleanLabel.contains(cleanQuery))
        })

        if (directMatches.size == 1) return GroundingResult.SingleMatch(directMatches.first())
        if (directMatches.size > 1) return GroundingResult.MultipleMatches(requested, directMatches.take(5))

        // Match via nearby non-editable label on the same form row
        val labelEl = elements.firstOrNull { !it.isEditable && it.primaryLabel.lowercase(Locale.ROOT).contains(query) }
        if (labelEl != null) {
            val rowEditable = editables.minByOrNull { abs(it.bounds.centerY() - labelEl.bounds.centerY()) }
            if (rowEditable != null && abs(rowEditable.bounds.centerY() - labelEl.bounds.centerY()) <= 160) {
                return GroundingResult.SingleMatch(rowEditable)
            }
        }
        return GroundingResult.NotFound
    }

    /**
     * Legacy convenience wrapper returning the single element or first match.
     */
    fun findTargetElement(
        elements: List<UiElementInfo>,
        targetName: String,
        isToggleIntent: Boolean = false,
        elementId: Int? = null
    ): UiElementInfo? {
        return when (val res = findTargetElementDetailed(elements, targetName, isToggleIntent, elementId)) {
            is GroundingResult.SingleMatch -> res.element
            is GroundingResult.MultipleMatches -> res.candidates.firstOrNull()
            is GroundingResult.NotFound -> null
        }
    }

    /**
     * Merges nested parent+child nodes that represent the same visual button/row
     * while preserving distinct items on different rows/columns.
     */
    private fun deduplicateLogicalElements(candidates: List<UiElementInfo>): List<UiElementInfo> {
        if (candidates.size <= 1) return candidates
        val sorted = candidates.sortedWith(
            compareByDescending<UiElementInfo> { it.isClickable || it.isCheckable || it.isEditable }
                .thenBy { it.bounds.top }
                .thenBy { it.bounds.left }
        )
        val unique = mutableListOf<UiElementInfo>()
        for (item in sorted) {
            val itemLabel = item.primaryLabel.trim().lowercase(Locale.ROOT)
            val duplicatesExisting = unique.any { kept ->
                val keptLabel = kept.primaryLabel.trim().lowercase(Locale.ROOT)
                val sameBox = Rect.intersects(kept.bounds, item.bounds) &&
                    abs(kept.bounds.centerY() - item.bounds.centerY()) < 48 &&
                    abs(kept.bounds.centerX() - item.bounds.centerX()) < 140
                val sameRowSameLabel = itemLabel.isNotBlank() && keptLabel == itemLabel &&
                    abs(kept.bounds.centerY() - item.bounds.centerY()) < 60
                sameBox || sameRowSameLabel
            }
            if (!duplicatesExisting) {
                unique.add(item)
            }
        }
        return unique
    }

    /**
     * Builds a deterministic fingerprint of the current UI tree for before/after no-op detection.
     */
    fun buildScreenFingerprint(
        root: AccessibilityNodeInfo?,
        elements: List<UiElementInfo>
    ): String {
        val (pkg, title) = extractScreenContext(root, elements)
        val focusedBounds = Rect()
        val focusedNode = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        focusedNode?.getBoundsInScreen(focusedBounds)
        val focusedSig = if (focusedNode != null) {
            "${focusedNode.viewIdResourceName ?: ""}:${focusedNode.text ?: ""}@${focusedBounds.left},${focusedBounds.top}"
        } else ""

        return buildScreenFingerprintFromParts(
            pkg = pkg,
            title = title,
            focusedSig = focusedSig,
            items = elements.take(45).map {
                "${it.primaryLabel.trim()}|${it.isChecked}|${it.isEditable}|${it.bounds.left},${it.bounds.top},${it.bounds.right},${it.bounds.bottom}"
            }
        )
    }

    fun extractScreenContext(root: AccessibilityNodeInfo?, elements: List<UiElementInfo>): Pair<String, String> {
        val pkg = root?.packageName?.toString() ?: ""
        val titleCandidate = elements
            .filter { it.text.isNotBlank() && it.bounds.top in 60..380 && it.bounds.height() in 20..220 && it.text.length in 3..60 }
            .minByOrNull { it.bounds.top }
            ?.text ?: ""
        return Pair(pkg, titleCandidate)
    }

    private fun collectNodeText(node: AccessibilityNodeInfo, depth: Int = 0): List<String> {
        if (depth > 3) return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val ct = child.text?.toString()?.trim() ?: child.contentDescription?.toString()?.trim() ?: ""
            if (ct.isNotBlank() && !list.contains(ct)) {
                list.add(ct)
            }
            if (child.childCount > 0) {
                list.addAll(collectNodeText(child, depth + 1))
            }
        }
        return list
    }

    fun getSpatialPosition(bounds: Rect, screenWidth: Int, screenHeight: Int): String {
        val cx = bounds.centerX()
        val cy = bounds.centerY()

        val vPos = when {
            cy < screenHeight * 0.35f -> "Top"
            cy < screenHeight * 0.65f -> "Mid"
            else -> "Bottom"
        }

        val hPos = when {
            cx < screenWidth * 0.33f -> "Left"
            cx < screenWidth * 0.67f -> "Center"
            else -> "Right"
        }

        return "$vPos-$hPos"
    }

    /**
     * Compact summary of visible interactive elements to attach to prompt or context.
     */
    fun formatElementsSummary(elements: List<UiElementInfo>, root: AccessibilityNodeInfo? = null): String {
        val sb = StringBuilder()
        val (pkg, title) = extractScreenContext(root, elements)
        if (pkg.isNotBlank()) sb.append("App: $pkg | ")
        if (title.isNotBlank()) sb.append("Screen Title: \"$title\"\n") else if (pkg.isNotBlank()) sb.append("\n")

        sb.append("Visible Elements:\n")
        val meaningful = elements.filter {
            (it.text.isNotBlank() || it.contentDescription.isNotBlank() || it.isEditable || it.isCheckable || (it.isClickable && it.isImageOrThumbnail)) &&
            !it.isGenericContainer
        }.sortedWith(
            compareByDescending<UiElementInfo> { it.isClickable || it.isCheckable || it.isEditable }
                .thenBy { it.bounds.top }
                .thenBy { it.bounds.left }
        )

        val screenBounds = Rect()
        root?.getBoundsInScreen(screenBounds)
        val screenWidth = if (screenBounds.width() > 0) screenBounds.width() else elements.maxOfOrNull { it.bounds.right } ?: 1080
        val screenHeight = if (screenBounds.height() > 0) screenBounds.height() else elements.maxOfOrNull { it.bounds.bottom } ?: 2400

        for (el in meaningful.take(75)) {
            val label = if (el.isImageOrThumbnail && (el.primaryLabel.isBlank() || el.primaryLabel.contains("ImageView", ignoreCase = true))) {
                "Image Thumbnail"
            } else {
                el.primaryLabel
            }

            sb.append("[#${el.id}] $label")
            if (el.isSwitchOrToggle()) {
                sb.append(" (Switch: ${if (el.isChecked) "ON" else "OFF"})")
            } else if (el.isEditable) {
                sb.append(" (InputField)")
            } else if (el.isImageOrThumbnail) {
                val spatial = getSpatialPosition(el.bounds, screenWidth, screenHeight)
                sb.append(" (Position: $spatial, bounds=[${el.bounds.left},${el.bounds.top},${el.bounds.right},${el.bounds.bottom}])")
            }
            sb.append("\n")
        }

        // Add extracted on-screen readable text section for accurate screen reading
        val readableLines = extractReadableLines(elements)
        if (readableLines.isNotEmpty()) {
            sb.append("\nReadable Screen Text Content:\n")
            for (line in readableLines.take(30)) {
                sb.append("- ").append(line).append("\n")
            }
        }

        return sb.toString().trim()
    }

    /**
     * Extracts reading text from the screen in natural top-to-bottom reading order.
     */
    fun extractReadableLines(elements: List<UiElementInfo>): List<String> {
        return elements
            .filter { it.text.isNotBlank() && !it.isGenericContainer }
            .sortedWith(compareBy({ it.bounds.top / 40 }, { it.bounds.left }))
            .map { it.text.trim() }
            .filter { it.length > 1 }
            .distinct()
    }
}
