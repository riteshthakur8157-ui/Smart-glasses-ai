package com.example.hardware

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.roundToInt

data class HudWeatherInfo(
    val tempC: Int,
    val condition: String,
    val fetchedAtMs: Long = System.currentTimeMillis()
) {
    val hudSummary: String get() = "${tempC}°C $condition"
}

/**
 * Fetches local weather from Open-Meteo (no API key required) when location permission is granted.
 * Always fails silently and never crashes if location permission is denied or network is offline.
 */
class OpenMeteoWeatherProvider(context: Context) {

    private val appContext = context.applicationContext

    suspend fun fetchWeatherSilently(): HudWeatherInfo? = withContext(Dispatchers.IO) {
        if (!PermissionHelper.snapshot(appContext).locationGranted) {
            return@withContext null
        }
        val location = getBestLastKnownLocation() ?: return@withContext null
        val lat = String.format(Locale.US, "%.4f", location.latitude)
        val lon = String.format(Locale.US, "%.4f", location.longitude)
        val urlString = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code&timezone=auto"

        runCatching {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6_000
                readTimeout = 6_000
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseOpenMeteoJson(body)
            } finally {
                conn.disconnect()
            }
        }.onFailure { err ->
            EvaLogger.warn("WEATHER", "open_meteo_silent_fail", throwable = err)
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun getBestLastKnownLocation(): Location? {
        if (!PermissionHelper.snapshot(appContext).locationGranted) return null
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOf(
            LocationManager.FUSED_PROVIDER,
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        var best: Location? = null
        for (provider in providers) {
            val loc = runCatching { lm.getLastKnownLocation(provider) }.getOrNull() ?: continue
            if (best == null || loc.time > best.time) {
                best = loc
            }
        }
        return best
    }

    companion object {
        fun parseOpenMeteoJson(jsonText: String): HudWeatherInfo? {
            return runCatching {
                val root = JSONObject(jsonText)
                val current = root.optJSONObject("current") ?: return null
                if (!current.has("temperature_2m")) return null
                val temp = current.optDouble("temperature_2m", Double.NaN)
                if (temp.isNaN()) return null
                val code = current.optInt("weather_code", -1)
                HudWeatherInfo(
                    tempC = temp.roundToInt(),
                    condition = wmoCodeToCondition(code)
                )
            }.getOrNull()
        }

        fun wmoCodeToCondition(code: Int): String = when (code) {
            0 -> "Clear"
            1 -> "Mainly Clear"
            2 -> "Partly Cloudy"
            3 -> "Overcast"
            45, 48 -> "Fog"
            51, 53, 55, 56, 57 -> "Drizzle"
            61, 63, 65, 66, 67 -> "Rain"
            71, 73, 75, 77 -> "Snow"
            80, 81, 82 -> "Showers"
            85, 86 -> "Snow Showers"
            95, 96, 99 -> "Thunderstorm"
            else -> "Fair"
        }
    }
}
