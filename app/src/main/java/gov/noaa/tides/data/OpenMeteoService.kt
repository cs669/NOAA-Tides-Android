package gov.noaa.tides.data

import gov.noaa.tides.model.Station
import gov.noaa.tides.model.StationSource
import gov.noaa.tides.model.TidePoint
import gov.noaa.tides.model.WaterTempSource
import gov.noaa.tides.model.WaterTemperature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

/**
 * Worldwide data from Open-Meteo (https://open-meteo.com). Free for non-commercial use, no API key.
 *
 * - Geocoding turns a place name into coordinates.
 * - The Marine API gives modeled hourly sea level (tides plus surge, relative to mean sea level)
 *   and sea surface temperature for any ocean point. It's a ~8 km model, so it's less exact than a
 *   NOAA tide station right at the dock, and it isn't meant for navigation.
 */
class OpenMeteoService {

    companion object {
        private const val GEOCODING_URL = "https://geocoding-api.open-meteo.com/v1/search"
        private const val MARINE_URL = "https://marine-api.open-meteo.com/v1/marine"
        const val GLOBAL_ID_PREFIX = "geo:"
    }

    data class MarineForecast(
        val hourly: List<TidePoint>,
        val latestWaterTemp: WaterTemperature?,
        val timeZone: String?
    )

    suspend fun searchPlaces(query: String, limit: Int = 10): List<Station> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.length < 2) return@withContext emptyList()
        val url = "$GEOCODING_URL?name=${URLEncoder.encode(trimmed, "UTF-8")}" +
            "&count=$limit&language=en&format=json"
        val root = JSONObject(HttpJson.get(url, timeoutMs = 15_000))
        val results = root.optJSONArray("results") ?: return@withContext emptyList()

        val places = ArrayList<Station>(results.length())
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val lat = item.optDouble("latitude")
            val lng = item.optDouble("longitude")
            val name = item.optString("name", "").trim()
            if (name.isEmpty() || lat.isNaN() || lng.isNaN()) continue

            val region = listOf(item.optString("admin1", ""), item.optString("country", ""))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString(", ")

            places.add(
                Station(
                    id = GLOBAL_ID_PREFIX + String.format(Locale.US, "%.3f,%.3f", lat, lng),
                    name = name,
                    state = region,
                    lat = lat,
                    lng = lng,
                    source = StationSource.GLOBAL,
                    timeZone = item.optString("timezone", "").ifBlank { null }
                )
            )
        }
        places
    }

    /** Seven days of hourly sea level (feet, vs. mean sea level) plus the current sea surface temp. */
    suspend fun fetchMarineForecast(lat: Double, lng: Double, days: Int = 7): MarineForecast =
        withContext(Dispatchers.IO) {
            val url = String.format(
                Locale.US,
                "%s?latitude=%.4f&longitude=%.4f&hourly=sea_level_height_msl,sea_surface_temperature" +
                    "&timezone=auto&forecast_days=%d&length_unit=imperial&temperature_unit=fahrenheit",
                MARINE_URL, lat, lng, days
            )
            val root = JSONObject(HttpJson.get(url, timeoutMs = 20_000))
            val hourly = root.optJSONObject("hourly")
                ?: return@withContext MarineForecast(emptyList(), null, null)
            val times = hourly.optJSONArray("time") ?: JSONArray()
            val levels = hourly.optJSONArray("sea_level_height_msl") ?: JSONArray()
            val temps = hourly.optJSONArray("sea_surface_temperature") ?: JSONArray()
            val timeZone = root.optString("timezone", "").ifBlank { null }

            val points = ArrayList<TidePoint>(times.length())
            val tempSamples = ArrayList<Pair<LocalDateTime, Double>>()
            for (i in 0 until times.length()) {
                val time = runCatching { LocalDateTime.parse(times.optString(i)) }.getOrNull() ?: continue
                numberAt(levels, i)?.let { points.add(TidePoint(time = time, value = it)) }
                numberAt(temps, i)?.let { tempSamples.add(time to it) }
            }

            val nowThere = nowIn(timeZone)
            val closestTemp = tempSamples.minByOrNull {
                kotlin.math.abs(java.time.Duration.between(it.first, nowThere).seconds)
            }
            MarineForecast(
                hourly = points,
                latestWaterTemp = closestTemp?.let {
                    WaterTemperature(fahrenheit = it.second, observedAt = it.first, source = WaterTempSource.MODEL)
                },
                timeZone = timeZone
            )
        }

    private fun numberAt(array: JSONArray, index: Int): Double? {
        if (index >= array.length() || array.isNull(index)) return null
        return array.optDouble(index).takeIf { !it.isNaN() }
    }
}

/** Current wall-clock time in the given IANA zone, or the device's zone if it's missing or unknown. */
fun nowIn(timeZone: String?): LocalDateTime {
    val zone = timeZone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
    return LocalDateTime.now(zone)
}
