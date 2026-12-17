package com.jarvis.assistant.data.memory

import com.jarvis.assistant.automation.command.HinglishNormalizer
import kotlin.math.min

/**
 * Fast, 0ms on-device Hybrid Semantic + Hinglish Fuzzy/Phonetic Memory Index.
 *
 * Combines:
 *  1. Exact normalized token overlap (via [HinglishNormalizer.normalizeForMemoryIndex])
 *  2. Hinglish phonetic token signature matching (handles ASR variants like "Samir"/"Sameer", "f"/"ph")
 *  3. Character 3-gram Jaccard similarity for typos / partial stem matching
 *  4. Recency, access frequency, and confidence weighting
 *
 * Automatically excludes expired TTL memories ([MemoryEntity.isExpired]).
 */
object SemanticMemoryIndex {

    data class ScoredMemory(
        val entity: MemoryEntity,
        val score: Double
    )

    private val STOP_WORDS = setOf(
        "the", "is", "am", "are", "was", "were", "a", "an", "in", "on", "at", "to", "for",
        "of", "my", "me", "i", "you", "your", "user", "hai", "hain", "ho", "ka", "ki", "ke",
        "ko", "se", "mein", "pe", "par", "and", "aur", "ya", "or", "that", "this", "what",
        "when", "where", "how", "kya", "kab", "kahan", "kaise", "mera", "meri", "mere", "aapka"
    )

    fun buildSearchableText(entity: MemoryEntity): String {
        return buildString {
            append(entity.key).append(' ')
            append(entity.targetKey).append(' ')
            append(entity.preferredValue).append(' ')
            append(entity.value).append(' ')
            append(entity.rawText).append(' ')
            if (entity.normalizedTokens.isNotBlank()) {
                append(entity.normalizedTokens)
            }
        }
    }

    fun tokenize(text: String): Set<String> {
        val norm = HinglishNormalizer.normalizeForMemoryIndex(text)
        if (norm.isBlank()) return emptySet()
        return norm.split(' ')
            .map { it.trim() }
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .toSet()
    }

    fun trigramSet(text: String): Set<String> {
        val clean = HinglishNormalizer.normalizeForMemoryIndex(text)
            .replace(" ", "_")
        if (clean.length < 3) return if (clean.isNotBlank()) setOf(clean) else emptySet()
        val set = HashSet<String>(clean.length)
        for (i in 0..(clean.length - 3)) {
            set.add(clean.substring(i, i + 3))
        }
        return set
    }

    fun matchesQuery(
        entity: MemoryEntity,
        query: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        if (entity.isExpired(nowMillis)) return false
        val clean = query.trim()
        if (clean.isBlank()) return true

        val searchable = buildSearchableText(entity)
        if (searchable.contains(clean, ignoreCase = true)) return true

        val normQuery = HinglishNormalizer.normalizeForMemoryIndex(clean)
        val normHay = HinglishNormalizer.normalizeForMemoryIndex(searchable)
        if (normQuery.isNotBlank() && normHay.contains(normQuery)) return true

        return scoreCandidate(entity, clean, nowMillis) >= 0.28
    }

    fun scoreCandidate(
        entity: MemoryEntity,
        query: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Double {
        if (entity.isExpired(nowMillis)) return 0.0
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return 0.0

        val qTokens = tokenize(cleanQuery)
        val searchable = buildSearchableText(entity)
        val hTokens = tokenize(searchable)

        if (hTokens.isEmpty()) return 0.0

        val normQuery = HinglishNormalizer.normalizeForMemoryIndex(cleanQuery)
        val normHay = HinglishNormalizer.normalizeForMemoryIndex(searchable)

        // Direct substring signal
        val directSubstring = if (normQuery.length >= 3 && normHay.contains(normQuery)) 0.40 else 0.0

        // Exact token overlap
        val exactOverlap = if (qTokens.isNotEmpty()) {
            qTokens.count { hTokens.contains(it) }.toDouble() / qTokens.size.toDouble()
        } else 0.0

        // Phonetic signature matching per token
        val qPhoneticTokens = qTokens.map { HinglishNormalizer.phoneticSignature(it) }.filter { it.length >= 3 }.toSet()
        val hPhoneticTokens = hTokens.map { HinglishNormalizer.phoneticSignature(it) }.filter { it.length >= 3 }.toSet()
        val phoneticTokenOverlap = if (qPhoneticTokens.isNotEmpty() && hPhoneticTokens.isNotEmpty()) {
            qPhoneticTokens.count { qp ->
                hPhoneticTokens.any { hp -> hp == qp || (qp.length >= 4 && (hp.contains(qp) || qp.contains(hp))) }
            }.toDouble() / qPhoneticTokens.size.toDouble()
        } else 0.0

        // Whole-phrase phonetic bonus
        val qPhrasePhonetic = HinglishNormalizer.phoneticSignature(cleanQuery)
        val hPhrasePhonetic = HinglishNormalizer.phoneticSignature(searchable)
        val phrasePhoneticBonus = if (qPhrasePhonetic.length >= 4 && hPhrasePhonetic.contains(qPhrasePhonetic)) 0.25 else 0.0

        // Character 3-gram Jaccard similarity
        val qGrams = trigramSet(cleanQuery)
        val hGrams = trigramSet(searchable)
        val trigramJaccard = if (qGrams.isNotEmpty() && hGrams.isNotEmpty()) {
            val inter = qGrams.count { hGrams.contains(it) }.toDouble()
            val union = (qGrams.size + hGrams.size - inter).coerceAtLeast(1.0)
            inter / union
        } else 0.0

        val semanticScore =
            exactOverlap * 0.45 +
                phoneticTokenOverlap * 0.30 +
                trigramJaccard * 0.20 +
                directSubstring +
                phrasePhoneticBonus

        if (semanticScore <= 0.05) return 0.0

        // Recency + access + confidence + skill priority boost
        val ageDays = ((nowMillis - entity.timestamp).coerceAtLeast(0L)).toDouble() / (24.0 * 3_600_000.0)
        val recencyBoost = 1.0 / (1.0 + ageDays / 30.0) * 0.08
        val accessBoost = min(entity.accessCount, 20) * 0.004
        val confidenceMultiplier = entity.confidence.coerceIn(0.4f, 1.2f).toDouble()
        val rulePriorityBoost = when {
            entity.category == MemoryEntity.CATEGORY_SKILLS -> 0.12
            entity.ruleType == MemoryEntity.RULE_TYPE_APP_PREFERENCE ||
                entity.ruleType == MemoryEntity.RULE_TYPE_CONTACT_PREFERENCE -> 0.10
            else -> 0.0
        }

        return semanticScore * confidenceMultiplier + recencyBoost + accessBoost + rulePriorityBoost
    }

    fun search(
        query: String,
        candidates: List<MemoryEntity>,
        topK: Int = 8,
        includeSessionBridges: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): List<ScoredMemory> {
        val active = candidates.filter {
            !it.isExpired(nowMillis) &&
                (includeSessionBridges || it.category != MemoryEntity.CATEGORY_SESSION_BRIDGE)
        }
        if (active.isEmpty()) return emptyList()
        if (query.isBlank()) {
            return active
                .sortedByDescending { it.timestamp }
                .take(topK)
                .map { ScoredMemory(it, 1.0) }
        }

        return active
            .map { ScoredMemory(it, scoreCandidate(it, query, nowMillis)) }
            .filter { it.score >= 0.18 }
            .sortedByDescending { it.score }
            .take(topK)
    }
}
