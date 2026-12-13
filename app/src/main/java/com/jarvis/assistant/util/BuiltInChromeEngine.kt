package com.jarvis.assistant.util

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Built-in Chrome background search engine for JARVIS.
 * Allows JARVIS to conduct invisible background web research on topics, questions,
 * or websites without interrupting the user's active screen.
 */
object BuiltInChromeEngine {

    private const val TAG = "BuiltInChromeEngine"
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    data class NewsItem(
        val title: String,
        val source: String,
        val pubDate: String
    )

    /**
     * Fetches real, serious, rooted top headlines from Google News RSS feeds for India & World,
     * or for a specific topic/query if requested.
     */
    suspend fun fetchTopNewsHeadlines(
        categoryOrTopic: String? = null,
        customQuery: String? = null
    ): String = withContext(Dispatchers.IO) {
        try {
            val cleanTopic = (customQuery?.takeIf { it.isNotBlank() } ?: categoryOrTopic ?: "")
                .trim()
                .lowercase()
                .replace(Regex("\\b(news|headlines|khabar|khabrein|taaza|latest|today|aaj|ki|ke|ka|batao|sunao|tell|me|top|real|rooted|serious)\\b"), "")
                .trim()

            val isGeneralIndiaAndWorld = cleanTopic.isBlank() ||
                cleanTopic in listOf("all", "general", "india", "world", "india and world", "world and india", "bharat", "duniya", "international", "national", "top_india_and_world")

            if (isGeneralIndiaAndWorld) {
                val indiaUrl = "https://news.google.com/rss/headlines/section/topic/NATION?hl=en-IN&gl=IN&ceid=IN:en"
                val worldUrl = "https://news.google.com/rss/headlines/section/topic/WORLD?hl=en-IN&gl=IN&ceid=IN:en"
                val topUrl = "https://news.google.com/rss?hl=en-IN&gl=IN&ceid=IN:en"

                val indiaItems = fetchRssItems(indiaUrl, maxItems = 5).ifEmpty { fetchRssItems(topUrl, maxItems = 5) }
                val worldItems = fetchRssItems(worldUrl, maxItems = 5)

                if (indiaItems.isNotEmpty() || worldItems.isNotEmpty()) {
                    val sb = StringBuilder()
                    sb.append("LIVE SERIOUS TOP NEWS HEADLINES (Fetched in Real-Time):\n")
                    if (indiaItems.isNotEmpty()) {
                        sb.append("\n[INDIA TOP HEADLINES]:\n")
                        indiaItems.forEachIndexed { idx, item ->
                            val src = if (item.source.isNotBlank()) " [${item.source}]" else ""
                            val time = if (item.pubDate.isNotBlank()) " (${item.pubDate})" else ""
                            sb.append("${idx + 1}. ${item.title}$src$time\n")
                        }
                    }
                    if (worldItems.isNotEmpty()) {
                        sb.append("\n[WORLD TOP HEADLINES]:\n")
                        worldItems.forEachIndexed { idx, item ->
                            val src = if (item.source.isNotBlank()) " [${item.source}]" else ""
                            val time = if (item.pubDate.isNotBlank()) " (${item.pubDate})" else ""
                            sb.append("${idx + 1}. ${item.title}$src$time\n")
                        }
                    }
                    sb.append("\nINSTRUCTION FOR JARVIS: Read out the top India and World headlines above clearly, seriously, and naturally in Hinglish right now. DO NOT ask the user which field or category they want!")
                    return@withContext sb.toString().trim()
                }
            } else {
                // Topic-specific or custom query news
                val sectionTopic = when {
                    cleanTopic.contains("tech") || cleanTopic.contains("ai") || cleanTopic.contains("software") -> "TECHNOLOGY"
                    cleanTopic.contains("business") || cleanTopic.contains("economy") || cleanTopic.contains("market") || cleanTopic.contains("stock") || cleanTopic.contains("finance") -> "BUSINESS"
                    cleanTopic.contains("science") || cleanTopic.contains("space") || cleanTopic.contains("isro") || cleanTopic.contains("nasa") -> "SCIENCE"
                    cleanTopic.contains("sport") || cleanTopic.contains("cricket") || cleanTopic.contains("football") || cleanTopic.contains("ipl") -> "SPORTS"
                    cleanTopic.contains("health") || cleanTopic.contains("medical") -> "HEALTH"
                    else -> null
                }

                val rssUrl = if (sectionTopic != null && cleanTopic.split(Regex("\\s+")).size <= 2) {
                    "https://news.google.com/rss/headlines/section/topic/$sectionTopic?hl=en-IN&gl=IN&ceid=IN:en"
                } else {
                    val encoded = URLEncoder.encode("$cleanTopic news", "UTF-8")
                    "https://news.google.com/rss/search?q=$encoded+when:2d&hl=en-IN&gl=IN&ceid=IN:en"
                }

                val items = fetchRssItems(rssUrl, maxItems = 6)
                if (items.isNotEmpty()) {
                    val sb = StringBuilder()
                    sb.append("LIVE TOP NEWS HEADLINES FOR '${cleanTopic.uppercase()}' (Fetched in Real-Time):\n\n")
                    items.forEachIndexed { idx, item ->
                        val src = if (item.source.isNotBlank()) " [${item.source}]" else ""
                        val time = if (item.pubDate.isNotBlank()) " (${item.pubDate})" else ""
                        sb.append("${idx + 1}. ${item.title}$src$time\n")
                    }
                    sb.append("\nINSTRUCTION FOR JARVIS: Read out these headlines clearly and seriously in Hinglish right now. DO NOT ask follow-up category questions!")
                    return@withContext sb.toString().trim()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching RSS news headlines", e)
        }

        // Fallback to general web search if RSS fails
        return@withContext searchWebSnippets(customQuery ?: categoryOrTopic ?: "top news headlines India and World today")
    }

    private fun fetchRssItems(rssUrl: String, maxItems: Int = 5): List<NewsItem> {
        val list = mutableListOf<NewsItem>()
        try {
            val request = Request.Builder()
                .url(rssUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/rss+xml, application/xml, text/xml;q=0.9, */*;q=0.8")
                .build()

            httpClient.newCall(request).execute().use { response ->
                val xml = response.body?.string() ?: return emptyList()
                val itemMatcher = Pattern.compile("<item>(.*?)</item>", Pattern.DOTALL).matcher(xml)
                while (itemMatcher.find() && list.size < maxItems) {
                    val itemXml = itemMatcher.group(1) ?: continue
                    val rawTitle = extractXmlTag(itemXml, "title")
                    val rawSource = extractXmlTag(itemXml, "source")
                    val rawPubDate = extractXmlTag(itemXml, "pubDate")

                    var cleanTitle = stripHtmlTags(rawTitle).trim()
                    var cleanSource = stripHtmlTags(rawSource).trim()

                    // Google News titles often end with " - Source Name"
                    if (cleanSource.isNotBlank() && cleanTitle.endsWith(" - $cleanSource")) {
                        cleanTitle = cleanTitle.removeSuffix(" - $cleanSource").trim()
                    } else if (cleanSource.isBlank() && cleanTitle.contains(" - ")) {
                        val lastDash = cleanTitle.lastIndexOf(" - ")
                        if (lastDash > 15) {
                            cleanSource = cleanTitle.substring(lastDash + 3).trim()
                            cleanTitle = cleanTitle.substring(0, lastDash).trim()
                        }
                    }

                    val shortDate = rawPubDate.replace(" GMT", "").replace(Regex("^\\w+,\\s*"), "").take(17).trim()
                    if (cleanTitle.length > 15) {
                        list.add(NewsItem(title = cleanTitle, source = cleanSource, pubDate = shortDate))
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed parsing RSS from $rssUrl: ${e.message}")
        }
        return list
    }

    private fun extractXmlTag(xml: String, tag: String): String {
        val m = Pattern.compile("<$tag[^>]*>(.*?)</$tag>", Pattern.DOTALL).matcher(xml)
        if (!m.find()) return ""
        val content = m.group(1) ?: ""
        return content.replace("<![CDATA[", "").replace("]]>", "").trim()
    }

    suspend fun searchAndExtract(query: String): String = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext "Empty search query provided."

        val lower = query.lowercase()
        val isNewsQuery = lower.contains("news") ||
            lower.contains("headline") ||
            lower.contains("khabar") ||
            lower.contains("khabrein") ||
            lower.contains("samachar") ||
            lower.contains("current affairs")

        if (isNewsQuery) {
            return@withContext fetchTopNewsHeadlines(customQuery = query)
        }

        return@withContext searchWebSnippets(query)
    }

    private fun searchWebSnippets(query: String): String {
        try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")

            // Try DuckDuckGo Lite / HTML API for fast, reliable search results
            val searchUrl = "https://html.duckduckgo.com/html/?q=$encodedQuery"
            val request = Request.Builder()
                .url(searchUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()

            httpClient.newCall(request).execute().use { response ->
                val html = response.body?.string() ?: ""
                val snippets = parseDuckDuckGoHtml(html)
                if (snippets.isNotEmpty()) {
                    return "Search Results for '$query':\n\n" + snippets.joinToString("\n\n")
                }
            }

            // Fallback: Google News RSS search for live factual events
            val rssSearchUrl = "https://news.google.com/rss/search?q=$encodedQuery&hl=en-IN&gl=IN&ceid=IN:en"
            val rssItems = fetchRssItems(rssSearchUrl, maxItems = 5)
            if (rssItems.isNotEmpty()) {
                return "Latest Verified Information for '$query':\n\n" +
                    rssItems.mapIndexed { i, item -> "${i + 1}. ${item.title} [${item.source}]" }.joinToString("\n")
            }

            // Fallback: Google HTML Search parsing
            val googleUrl = "https://www.google.com/search?q=$encodedQuery&hl=en"
            val googleReq = Request.Builder()
                .url(googleUrl)
                .header("User-Agent", USER_AGENT)
                .build()
            httpClient.newCall(googleReq).execute().use { googleResp ->
                val googleHtml = googleResp.body?.string() ?: ""
                val googleSnippets = parseGoogleHtml(googleHtml)
                if (googleSnippets.isNotEmpty()) {
                    return "Search Results for '$query':\n\n" + googleSnippets.joinToString("\n\n")
                }
            }

            return "No direct web snippets found for '$query'. Answer using your knowledge without asking repetitive clarifying questions."
        } catch (e: Exception) {
            Log.e(TAG, "Search failed for '$query'", e)
            return "Web research failed: ${e.message}"
        }
    }

    private fun parseDuckDuckGoHtml(html: String): List<String> {
        val results = mutableListOf<String>()
        try {
            val resultPattern = Pattern.compile("<a class=\"result__snippet\"[^>]*>(.*?)</a>", Pattern.DOTALL)
            val matcher = resultPattern.matcher(html)
            var count = 0
            while (matcher.find() && count < 4) {
                val rawText = matcher.group(1) ?: ""
                val cleanText = stripHtmlTags(rawText).trim()
                if (cleanText.length > 20) {
                    results.add("${count + 1}. $cleanText")
                    count++
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing DDG HTML", e)
        }
        return results
    }

    private fun parseGoogleHtml(html: String): List<String> {
        val results = mutableListOf<String>()
        try {
            val snippetPattern = Pattern.compile("<div[^>]*class=\"[^\"]*VwiC3b[^\"]*\"[^>]*>(.*?)</div>", Pattern.DOTALL)
            val matcher = snippetPattern.matcher(html)
            var count = 0
            while (matcher.find() && count < 4) {
                val rawText = matcher.group(1) ?: ""
                val cleanText = stripHtmlTags(rawText).trim()
                if (cleanText.length > 20) {
                    results.add("${count + 1}. $cleanText")
                    count++
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing Google HTML", e)
        }
        return results
    }

    private fun stripHtmlTags(html: String): String {
        return html.replace(Regex("<[^>]*>"), "")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace(Regex("\\s+"), " ")
    }
}
