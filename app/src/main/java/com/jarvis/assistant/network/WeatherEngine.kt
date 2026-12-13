package com.jarvis.assistant.network

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Zero-API-key real-time weather engine powered by Open-Meteo (Geocoding + Forecast APIs).
 * Caches weather reports per city for 10 minutes to keep briefings and voice queries instant.
 */
object WeatherEngine {

    private const val TAG = "WeatherEngine"
    private const val CACHE_TTL_MS = 10 * 60 * 1000L

    data class WeatherReport(
        val city: String,
        val region: String,
        val tempC: Int,
        val feelsLikeC: Int,
        val condition: String,
        val humidityPercent: Int,
        val windKmh: Int,
        val maxTempC: Int,
        val minTempC: Int,
        val rainChancePercent: Int,
        val fetchedAtMs: Long = System.currentTimeMillis()
    ) {
        fun toConciseSummary(): String {
            val loc = if (region.isNotBlank() && !region.equals(city, ignoreCase = true)) "$city, $region" else city
            val rainNote = if (rainChancePercent >= 25) ", rain chance $rainChancePercent%" else ""
            return "$loc: ${tempC}°C (feels like ${feelsLikeC}°C), $condition. High ${maxTempC}°C / Low ${minTempC}°C, humidity $humidityPercent%$rainNote."
        }
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val cache = ConcurrentHashMap<String, WeatherReport>()
    @Volatile
    private var cachedAutoCity: Pair<String, Long>? = null

    suspend fun fetchWeather(requestedCity: String = "", savedUserCity: String = ""): WeatherReport? =
        withContext(Dispatchers.IO) {
            try {
                val targetCity = requestedCity.trim()
                    .ifBlank { savedUserCity.trim() }
                    .ifBlank { detectCityByIp() }
                    .ifBlank { "New Delhi" }

                val cacheKey = targetCity.lowercase(Locale.ROOT)
                val cached = cache[cacheKey]
                if (cached != null && System.currentTimeMillis() - cached.fetchedAtMs < CACHE_TTL_MS) {
                    return@withContext cached
                }

                val geo = geocodeCity(targetCity) ?: return@withContext null
                val forecastUrl = "https://api.open-meteo.com/v1/forecast" +
                    "?latitude=${geo.lat}&longitude=${geo.lon}" +
                    "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m" +
                    "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                    "&timezone=Asia%2FKolkata&forecast_days=1"

                val body = httpGet(forecastUrl) ?: return@withContext null
                val json = JSONObject(body)
                val current = json.optJSONObject("current") ?: return@withContext null
                val daily = json.optJSONObject("daily")

                val temp = current.optDouble("temperature_2m", Double.NaN)
                if (temp.isNaN()) return@withContext null

                val feels = current.optDouble("apparent_temperature", temp)
                val humidity = current.optInt("relative_humidity_2m", 0)
                val wind = current.optDouble("wind_speed_10m", 0.0)
                val weatherCode = current.optInt("weather_code", 0)

                val maxArr = daily?.optJSONArray("temperature_2m_max")
                val minArr = daily?.optJSONArray("temperature_2m_min")
                val rainArr = daily?.optJSONArray("precipitation_probability_max")

                val maxT = if (maxArr != null && maxArr.length() > 0) maxArr.optDouble(0, temp) else temp
                val minT = if (minArr != null && minArr.length() > 0) minArr.optDouble(0, temp) else temp
                val rainChance = if (rainArr != null && rainArr.length() > 0) rainArr.optInt(0, 0) else 0

                val report = WeatherReport(
                    city = geo.name,
                    region = geo.admin1,
                    tempC = temp.roundToInt(),
                    feelsLikeC = feels.roundToInt(),
                    condition = describeWmoCode(weatherCode),
                    humidityPercent = humidity,
                    windKmh = wind.roundToInt(),
                    maxTempC = maxT.roundToInt(),
                    minTempC = minT.roundToInt(),
                    rainChancePercent = rainChance
                )
                cache[cacheKey] = report
                cache[geo.name.lowercase(Locale.ROOT)] = report
                report
            } catch (e: Exception) {
                Log.w(TAG, "Weather fetch failed: ${e.message}")
                null
            }
        }

    private data class GeoResult(val name: String, val admin1: String, val lat: Double, val lon: Double)

    private fun geocodeCity(city: String): GeoResult? {
        val encoded = URLEncoder.encode(city, "UTF-8")
        val url = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=3&language=en&format=json"
        val body = httpGet(url) ?: return null
        val json = JSONObject(body)
        val results = json.optJSONArray("results") ?: return null
        if (results.length() == 0) return null

        // Prefer Indian match when user didn't specify another country
        var chosen = results.getJSONObject(0)
        for (i in 0 until results.length()) {
            val item = results.getJSONObject(i)
            if (item.optString("country_code", "").equals("IN", ignoreCase = true)) {
                chosen = item
                break
            }
        }
        return GeoResult(
            name = chosen.optString("name", city),
            admin1 = chosen.optString("admin1", ""),
            lat = chosen.optDouble("latitude", 28.6139),
            lon = chosen.optDouble("longitude", 77.2090)
        )
    }

    private fun detectCityByIp(): String {
        val cached = cachedAutoCity
        if (cached != null && System.currentTimeMillis() - cached.second < 60 * 60 * 1000L) {
            return cached.first
        }
        return try {
            val body = httpGet("https://ipwho.is/?fields=city,success") ?: return ""
            val json = JSONObject(body)
            if (json.optBoolean("success", false)) {
                val city = json.optString("city", "").trim()
                if (city.isNotBlank()) {
                    cachedAutoCity = city to System.currentTimeMillis()
                    return city
                }
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun httpGet(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "JarvisAndroidAssistant/2.0")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            return resp.body?.string()
        }
    }

    fun describeWmoCode(code: Int): String = when (code) {
        0 -> "Clear sky"
        1 -> "Mainly clear"
        2 -> "Partly cloudy"
        3 -> "Overcast"
        45, 48 -> "Foggy / Misty"
        51, 53, 55 -> "Light drizzle"
        56, 57 -> "Freezing drizzle"
        61 -> "Light rain"
        63 -> "Moderate rain"
        65 -> "Heavy rain"
        66, 67 -> "Freezing rain"
        71, 73, 75, 77 -> "Snowfall"
        80, 81, 82 -> "Rain showers"
        85, 86 -> "Snow showers"
        95 -> "Thunderstorm"
        96, 99 -> "Thunderstorm with hail"
        else -> "Pleasant"
    }
}
