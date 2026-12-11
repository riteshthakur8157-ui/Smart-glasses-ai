package com.example.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.coroutines.resume

data class WeatherSnapshot(
    val locationLabel: String,
    val temperatureC: Double,
    val apparentTempC: Double,
    val windKmh: Double,
    val conditionLabel: String,
    val isApproximateGps: Boolean = false,
    val updatedAtMs: Long = System.currentTimeMillis()
)

sealed interface WeatherOutcome {
    data class Success(val snapshot: WeatherSnapshot) : WeatherOutcome
    data object LocationPermissionRequired : WeatherOutcome
    data class LocationUnavailable(val reason: String) : WeatherOutcome
    data object NetworkOffline : WeatherOutcome
    data class Error(val message: String) : WeatherOutcome
}

interface WeatherDataSource {
    suspend fun fetchWeather(cityQuery: String? = null, isOnline: Boolean = true): WeatherOutcome
}

class WeatherRepository(private val context: Context) : WeatherDataSource {

    override suspend fun fetchWeather(cityQuery: String?, isOnline: Boolean): WeatherOutcome =
        withContext(Dispatchers.IO) {
            if (!isOnline) {
                EvaLogger.info("WEATHER", "skipped_offline")
                return@withContext WeatherOutcome.NetworkOffline
            }

            val cleanedCity = cityQuery?.trim().orEmpty()
            val resolved: ResolvedLocation = if (cleanedCity.isNotEmpty()) {
                when (val geo = geocodeCity(cleanedCity)) {
                    is GeocodeResult.Found -> geo.location
                    is GeocodeResult.Failed -> return@withContext WeatherOutcome.Error(geo.message)
                }
            } else {
                when (val loc = resolveDeviceCoordinates()) {
                    is DeviceLocationResult.Found -> loc.location
                    DeviceLocationResult.PermissionDenied -> {
                        EvaLogger.info("WEATHER", "location_permission_required")
                        return@withContext WeatherOutcome.LocationPermissionRequired
                    }
                    is DeviceLocationResult.Unavailable -> {
                        EvaLogger.warn("WEATHER", "device_location_unavailable", "reason" to loc.reason)
                        return@withContext WeatherOutcome.LocationUnavailable(loc.reason)
                    }
                }
            }

            try {
                val urlStr =
                    "https://api.open-meteo.com/v1/forecast?latitude=${resolved.lat}&longitude=${resolved.lon}" +
                        "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m" +
                        "&timezone=auto"
                val body = httpGet(urlStr)
                val root = JSONObject(body)
                val current = root.getJSONObject("current")
                val temp = current.getDouble("temperature_2m")
                val feelsLike = current.optDouble("apparent_temperature", temp)
                val wind = current.optDouble("wind_speed_10m", 0.0)
                val code = current.optInt("weather_code", 0)

                EvaLogger.info("WEATHER", "fetch_success", "isGps" to resolved.isDeviceGps)
                WeatherOutcome.Success(
                    WeatherSnapshot(
                        locationLabel = resolved.label,
                        temperatureC = temp,
                        apparentTempC = feelsLike,
                        windKmh = wind,
                        conditionLabel = decodeWmoCode(code),
                        isApproximateGps = resolved.isDeviceGps
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                EvaLogger.error("WEATHER", "fetch_failed", throwable = e)
                WeatherOutcome.Error(e.localizedMessage ?: "Unable to fetch live weather.")
            }
        }

    private data class ResolvedLocation(
        val lat: Double,
        val lon: Double,
        val label: String,
        val isDeviceGps: Boolean
    )

    private sealed interface DeviceLocationResult {
        data class Found(val location: ResolvedLocation) : DeviceLocationResult
        data object PermissionDenied : DeviceLocationResult
        data class Unavailable(val reason: String) : DeviceLocationResult
    }

    private sealed interface GeocodeResult {
        data class Found(val location: ResolvedLocation) : GeocodeResult
        data class Failed(val message: String) : GeocodeResult
    }

    @SuppressLint("MissingPermission")
    private suspend fun resolveDeviceCoordinates(): DeviceLocationResult {
        val coarseGranted = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val fineGranted = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!coarseGranted && !fineGranted) {
            return DeviceLocationResult.PermissionDenied
        }

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return DeviceLocationResult.Unavailable("Location service unavailable on this device.")

        val bestLast = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        ).mapNotNull { provider ->
            runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
        }.maxByOrNull { it.time }

        val freshLocation = bestLast?.takeIf {
            System.currentTimeMillis() - it.time <= 30 * 60 * 1000L
        } ?: requestSingleCurrentLocation(lm) ?: bestLast

        if (freshLocation == null) {
            return DeviceLocationResult.Unavailable(
                "No GPS or network fix available yet. Enable location services or enter a city below."
            )
        }

        val label = reverseGeocodeLabel(freshLocation.latitude, freshLocation.longitude)
        return DeviceLocationResult.Found(
            ResolvedLocation(
                lat = freshLocation.latitude,
                lon = freshLocation.longitude,
                label = label,
                isDeviceGps = true
            )
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestSingleCurrentLocation(lm: LocationManager): Location? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val provider = when {
            runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false) ->
                LocationManager.NETWORK_PROVIDER
            runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false) ->
                LocationManager.GPS_PROVIDER
            else -> return null
        }

        return withTimeoutOrNull(3_500L) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    lm.getCurrentLocation(
                        provider,
                        null,
                        ContextCompat.getMainExecutor(context)
                    ) { loc ->
                        if (cont.isActive) cont.resume(loc)
                    }
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    private fun reverseGeocodeLabel(lat: Double, lon: Double): String {
        val fallbackCoords = String.format(Locale.US, "GPS %.2f, %.2f", lat, lon)
        if (!Geocoder.isPresent()) return fallbackCoords
        return runCatching {
            val geocoder = Geocoder(context, Locale.getDefault())
            @Suppress("DEPRECATION")
            val addresses = geocoder.getFromLocation(lat, lon, 1)
            val first = addresses?.firstOrNull()
            val locality = first?.locality ?: first?.subAdminArea ?: first?.adminArea
            val country = first?.countryCode
            when {
                !locality.isNullOrBlank() && !country.isNullOrBlank() ->
                    "${locality.uppercase()}, ${country.uppercase()}"
                !locality.isNullOrBlank() -> locality.uppercase()
                else -> fallbackCoords
            }
        }.getOrDefault(fallbackCoords)
    }

    private fun geocodeCity(city: String): GeocodeResult {
        return try {
            val encoded = URLEncoder.encode(city, "UTF-8")
            val urlStr =
                "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=1&language=en&format=json"
            val json = JSONObject(httpGet(urlStr))
            val results = json.optJSONArray("results")
            if (results != null && results.length() > 0) {
                val first = results.getJSONObject(0)
                val lat = first.getDouble("latitude")
                val lon = first.getDouble("longitude")
                val name = first.optString("name", city)
                val country = first.optString("country_code", "")
                val label = if (country.isNotBlank()) "$name, $country" else name
                GeocodeResult.Found(
                    ResolvedLocation(
                        lat = lat,
                        lon = lon,
                        label = label.uppercase(),
                        isDeviceGps = false
                    )
                )
            } else {
                GeocodeResult.Failed("City \"$city\" not found. Check spelling and retry.")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            EvaLogger.error("WEATHER", "geocode_failed", throwable = e)
            GeocodeResult.Failed(e.localizedMessage ?: "City lookup failed.")
        }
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
