package com.example.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class WeatherSnapshot(
    val locationLabel: String,
    val temperatureC: Double,
    val apparentTempC: Double,
    val windKmh: Double,
    val conditionLabel: String,
    val updatedAtMs: Long = System.currentTimeMillis()
)

class WeatherRepository(private val context: Context) {

    suspend fun fetchWeather(cityQuery: String? = null): Result<WeatherSnapshot> =
        withContext(Dispatchers.IO) {
            runCatching {
                val (lat, lon, label) = resolveCoordinates(cityQuery)
                val urlStr =
                    "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                        "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m" +
                        "&timezone=auto"
                val body = httpGet(urlStr)
                val root = JSONObject(body)
                val current = root.getJSONObject("current")
                val temp = current.getDouble("temperature_2m")
                val feelsLike = current.optDouble("apparent_temperature", temp)
                val wind = current.optDouble("wind_speed_10m", 0.0)
                val code = current.optInt("weather_code", 0)

                WeatherSnapshot(
                    locationLabel = label,
                    temperatureC = temp,
                    apparentTempC = feelsLike,
                    windKmh = wind,
                    conditionLabel = decodeWmoCode(code)
                )
            }
        }

    private fun resolveCoordinates(cityQuery: String?): Triple<Double, Double, String> {
        val cleaned = cityQuery?.trim().orEmpty()
        if (cleaned.isNotEmpty()) {
            return geocodeCity(cleaned)
        }

        // Try coarse device location if user granted permission
        val deviceLoc = readLastKnownCoarseLocation()
        if (deviceLoc != null) {
            return Triple(deviceLoc.first, deviceLoc.second, "LOCAL GPS")
        }

        // Fallback to IP-based approximate city via Open-Meteo geocoding default or San Francisco
        return geocodeCity("New Delhi")
    }

    @SuppressLint("MissingPermission")
    private fun readLastKnownCoarseLocation(): Pair<Double, Double>? {
        val granted = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return null

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        for (provider in providers) {
            val loc = runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
            if (loc != null) {
                return loc.latitude to loc.longitude
            }
        }
        return null
    }

    private fun geocodeCity(city: String): Triple<Double, Double, String> {
        val encoded = URLEncoder.encode(city, "UTF-8")
        val urlStr = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=1&language=en&format=json"
        val json = JSONObject(httpGet(urlStr))
        val results = json.optJSONArray("results")
        if (results != null && results.length() > 0) {
            val first = results.getJSONObject(0)
            val lat = first.getDouble("latitude")
            val lon = first.getDouble("longitude")
            val name = first.optString("name", city)
            val country = first.optString("country_code", "")
            val label = if (country.isNotBlank()) "$name, $country" else name
            return Triple(lat, lon, label.uppercase())
        }
        error("Could not find location \"$city\"")
    }

    private fun httpGet(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                error("Weather service returned HTTP $code")
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun decodeWmoCode(code: Int): String = when (code) {
        0 -> "CLEAR SKY"
        1, 2 -> "PARTLY CLOUDY"
        3 -> "OVERCAST"
        45, 48 -> "FOG / HAZE"
        51, 53, 55 -> "DRIZZLE"
        61, 63, 65 -> "RAIN"
        71, 73, 75 -> "SNOW"
        80, 81, 82 -> "SHOWERS"
        95, 96, 99 -> "THUNDERSTORM"
        else -> "CLEAR"
    }
}
