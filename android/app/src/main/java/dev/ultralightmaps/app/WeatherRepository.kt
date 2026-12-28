package dev.ultralightmaps.app

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class HourlyWeather(
    val timeUnix: Long,
    val cloudCover: Int?,
    val cloudLow: Int?,
    val cloudMid: Int?,
    val cloudHigh: Int?,
    val temperatureC: Double?,
    val windSpeedMs: Double?,
    val precipitationProbability: Int?,
)

data class WeatherForecast(
    val lat: Double,
    val lon: Double,
    val fetchedAtUnix: Long,
    val hours: List<HourlyWeather>,
)

/**
 * Точечный почасовой прогноз Open-Meteo (облачность по слоям, температура, ветер, осадки).
 * Загружается только по кнопке; результат кэшируется в filesDir/weather_cache.json и
 * доступен офлайн с отметкой времени получения.
 */
object WeatherRepository {
    private const val CACHE_NAME = "weather_cache.json"
    private const val API_URL = "https://api.open-meteo.com/v1/forecast"

    private val client = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun loadCache(context: Context, lat: Double, lon: Double): WeatherForecast? {
        val file = File(context.filesDir, CACHE_NAME)
        if (!file.exists()) return null
        val forecast = try {
            val wrapper = JSONObject(file.readText())
            val response = wrapper.getJSONObject("response")
            val parsed = parseResponse(response, wrapper.getLong("fetched_at_unix"))
            parsed.copy(
                lat = wrapper.optDouble("request_lat", parsed.lat),
                lon = wrapper.optDouble("request_lon", parsed.lon),
            )
        } catch (_: Throwable) {
            return null
        }
        if (abs(forecast.lat - lat) > 0.02 || abs(forecast.lon - lon) > 0.02) return null
        return forecast
    }

    fun fetchAndSave(context: Context, lat: Double, lon: Double): WeatherForecast {
        val url = String.format(
            Locale.US,
            "%s?latitude=%.4f&longitude=%.4f&hourly=cloud_cover,cloud_cover_low,cloud_cover_mid,cloud_cover_high,temperature_2m,wind_speed_10m,precipitation_probability&timezone=UTC&forecast_days=7&wind_speed_unit=ms",
            API_URL,
            lat,
            lon,
        )
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "ultralight-maps-android/0.1 (photo weather)")
            .build()
        client.newCall(request).execute().use { response ->
            val code = response.code
            if (code != 200) {
                throw IllegalStateException("Open-Meteo HTTP $code")
            }
            val body = response.body?.string() ?: throw IllegalStateException("пустой ответ Open-Meteo")
            val root = JSONObject(body)
            val fetchedAt = System.currentTimeMillis() / 1000L
            // Open-Meteo «привязывает» координаты к сетке модели (~0.04°), поэтому
            // для кэша сохраняем запрошенные координаты точки наблюдения.
            val forecast = parseResponse(root, fetchedAt).copy(lat = lat, lon = lon)
            val wrapper = JSONObject()
                .put("fetched_at_unix", fetchedAt)
                .put("request_lat", lat)
                .put("request_lon", lon)
                .put("response", root)
            File(context.filesDir, CACHE_NAME).writeText(wrapper.toString())
            return forecast
        }
    }

    fun hourAt(forecast: WeatherForecast, timeUnix: Double): HourlyWeather? {
        val hourMs = Math.floorDiv(timeUnix.toLong(), 3600L) * 3600L * 1000L
        return forecast.hours.firstOrNull { it.timeUnix == hourMs }
    }

    private fun parseResponse(root: JSONObject, fetchedAt: Long): WeatherForecast {
        val hourly = root.getJSONObject("hourly")
        val times = hourly.getJSONArray("time")
        val cloud = hourly.optJSONArray("cloud_cover")
        val cloudLow = hourly.optJSONArray("cloud_cover_low")
        val cloudMid = hourly.optJSONArray("cloud_cover_mid")
        val cloudHigh = hourly.optJSONArray("cloud_cover_high")
        val temp = hourly.optJSONArray("temperature_2m")
        val wind = hourly.optJSONArray("wind_speed_10m")
        val precip = hourly.optJSONArray("precipitation_probability")

        val hours = ArrayList<HourlyWeather>(times.length())
        for (i in 0 until times.length()) {
            val timeUnixMs = LocalDateTime.parse(times.getString(i)).toEpochSecond(ZoneOffset.UTC) * 1000L
            hours.add(
                HourlyWeather(
                    timeUnix = timeUnixMs,
                    cloudCover = intAt(cloud, i),
                    cloudLow = intAt(cloudLow, i),
                    cloudMid = intAt(cloudMid, i),
                    cloudHigh = intAt(cloudHigh, i),
                    temperatureC = doubleAt(temp, i),
                    windSpeedMs = doubleAt(wind, i),
                    precipitationProbability = intAt(precip, i),
                )
            )
        }
        return WeatherForecast(
            lat = root.optDouble("latitude", Double.NaN),
            lon = root.optDouble("longitude", Double.NaN),
            fetchedAtUnix = fetchedAt,
            hours = hours,
        )
    }

    private fun intAt(array: JSONArray?, index: Int): Int? {
        if (array == null || array.isNull(index)) return null
        return array.optDouble(index).takeIf { !it.isNaN() }?.toInt()
    }

    private fun doubleAt(array: JSONArray?, index: Int): Double? {
        if (array == null || array.isNull(index)) return null
        val v = array.optDouble(index)
        return if (v.isNaN()) null else v
    }
}
