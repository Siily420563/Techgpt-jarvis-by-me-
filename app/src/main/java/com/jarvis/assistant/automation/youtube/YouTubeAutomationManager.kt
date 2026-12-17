package com.jarvis.assistant.automation.youtube

import android.content.Context
import android.util.Log
import com.jarvis.assistant.data.preferences.YouTubePreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

class YouTubeAutomationManager(
    private val context: Context,
    private val preferences: YouTubePreferences
) {
    companion object {
        private const val TAG = "YouTubeManager"
        private const val YOUTUBE_PACKAGE = "com.google.android.youtube"
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    suspend fun playVideo(query: String): String = withContext(Dispatchers.IO) {
        val playResult = YouTubeController.searchAndPlay(context, query, preferences.youtubeApiKey)
        playResult.message ?: (if (playResult.success) "Playing on YouTube." else "Failed to play on YouTube.")
    }

    suspend fun searchYouTube(query: String): String = withContext(Dispatchers.IO) {
        val searchResult = YouTubeController.searchYouTube(context, query)
        searchResult.message ?: "Opening YouTube search."
    }

    fun scrapeFirstVideoId(query: String): String? {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://www.youtube.com/results?search_query=$encoded"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Cookie", "CONSENT=YES+1; PREF=tz=UTC")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val html = response.body?.string() ?: return null

                val queryWords = query.split(Regex("\\s+"))
                    .map { it.lowercase(Locale.ROOT) }
                    .filter { it.length > 1 && !listOf("song", "video", "gana", "track", "music", "play", "part").contains(it) }

                // Extract videoId and title from videoRenderer JSON objects
                val pattern = Regex(""""videoRenderer"\s*:\s*\{"videoId"\s*:\s*"([a-zA-Z0-9_-]{11})".*?"title"\s*:\s*\{"runs"\s*:\s*\[\{"text"\s*:\s*"([^"]+)"""")
                val matches = pattern.findAll(html).take(12).toList()

                var bestVid: String? = null
                var bestScore = -1

                for (m in matches) {
                    val vid = m.groupValues[1]
                    val title = m.groupValues[2].lowercase(Locale.ROOT)

                    var score = queryWords.count { title.contains(it) }
                    if (title.contains("1 hour") || title.contains("jukebox") || title.contains("playlist")) {
                        score -= 1
                    }
                    if (score > bestScore) {
                        bestScore = score
                        bestVid = vid
                    }
                }

                // If we found a title matching at least one keyword, return it
                if (bestScore > 0 && bestVid != null) {
                    Log.i(TAG, "Smart scraper found best match vid=$bestVid with score=$bestScore")
                    return bestVid
                }

                // If no specific keyword had highest score or query words were varied,
                // return the #1 ranked videoRenderer result directly so the video ALWAYS plays
                if (matches.isNotEmpty()) {
                    val fallbackVid = matches[0].groupValues[1]
                    Log.i(TAG, "Smart scraper using top ranked search result vid=$fallbackVid")
                    return fallbackVid
                }

                // Generic videoRenderer fallback
                val genericPattern = Regex(""""videoRenderer"\s*:\s*\{[^}]*"videoId"\s*:\s*"([a-zA-Z0-9_-]{11})"""")
                val genericMatch = genericPattern.find(html)
                if (genericMatch != null) {
                    val genericVid = genericMatch.groupValues[1]
                    Log.i(TAG, "Smart scraper matched generic videoRenderer vid=$genericVid")
                    return genericVid
                }

                Log.w(TAG, "No videoRenderer found for '$query'")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error scraping YouTube: ${e.message}")
            null
        }
    }

    // -------------------------------------------------------------
    // Channel & Player UI Actions (Subscribe / Fullscreen)
    // -------------------------------------------------------------

    fun subscribeToChannel(): String {
        if (!com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.isRunning()) {
            return "Could not subscribe: Accessibility service is disabled. Please enable JARVIS Accessibility Service."
        }
        com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.triggerYouTubeSubscribe()
        return "Subscribing to this channel."
    }

    fun toggleFullscreen(): String {
        if (!com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.isRunning()) {
            return "Could not toggle fullscreen: Accessibility service is disabled. Please enable JARVIS Accessibility Service."
        }
        com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.triggerYouTubeFullscreen()
        return "Switching to full screen."
    }

    // -------------------------------------------------------------
    // Media Playback Controls
    // -------------------------------------------------------------

    fun pausePlayback(): String {
        return if (YouTubeController.sendMediaKey(context, "pause")) {
            "Playback paused."
        } else {
            "Could not pause playback."
        }
    }

    fun resumePlayback(): String {
        return if (YouTubeController.sendMediaKey(context, "play")) {
            "Playback resumed."
        } else {
            "Could not resume playback."
        }
    }

    fun nextMedia(): String {
        return if (YouTubeController.sendMediaKey(context, "next")) {
            "Skipped to next track."
        } else {
            "Could not skip to next track."
        }
    }

    fun previousMedia(): String {
        return if (YouTubeController.sendMediaKey(context, "previous")) {
            "Went to previous track."
        } else {
            "Could not go to previous track."
        }
    }

    suspend fun validateApiKey(apiKey: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val key = apiKey.trim()
        if (key.isBlank()) {
            return@withContext Pair(false, "API Key is empty")
        }

        try {
            val url = "https://www.googleapis.com/youtube/v3/search?part=snippet&type=video&maxResults=1&q=test&key=$key"
            val request = Request.Builder().url(url).build()
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    Pair(true, "Key is valid and active!")
                } else {
                    val code = response.code
                    Pair(false, "Validation failed with HTTP $code. Check key & quota.")
                }
            }
        } catch (e: Exception) {
            Pair(false, "Validation error: ${e.message}")
        }
    }
}
