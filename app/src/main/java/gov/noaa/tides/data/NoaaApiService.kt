package gov.noaa.tides.data

import gov.noaa.tides.model.Station
import gov.noaa.tides.model.TideFormatters
import gov.noaa.tides.model.TidePoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import gov.noaa.tides.model.WaterTempSource
import gov.noaa.tides.model.WaterTemperature
import java.net.URLEncoder
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

class NoaaApiService {

    companion object {
        private const val BASE_URL = "https://api.tidesandcurrents.noaa.gov/api/prod/datagetter"
        private const val STATION_CATALOG_URL =
            "https://api.tidesandcurrents.noaa.gov/mdapi/prod/webapi/stations.json?type=tidepredictions"
        private val beginEndFormatter = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.US)
    }

    suspend fun fetchStationCatalog(): List<Station> = withContext(Dispatchers.IO) {
        val rawJson = HttpJson.get(STATION_CATALOG_URL, timeoutMs = 30_000)
        val root = JSONObject(rawJson)
        val stationsArray = root.optJSONArray("stations") ?: return@withContext emptyList()

        val result = ArrayList<Station>(stationsArray.length())
        for (i in 0 until stationsArray.length()) {
            val item = stationsArray.optJSONObject(i) ?: continue
            val station = normalizeStation(item)
            if (station.id.isNotEmpty() && station.name.isNotEmpty()) {
                result.add(station)
            }
        }

        result.sortedWith(
            compareBy<Station> { it.name.lowercase(Locale.US) }
                .thenBy { it.state.lowercase(Locale.US) }
                .thenBy { it.id }
        )
    }

    suspend fun fetchPredictions(
        stationId: String,
        interval: String,
        start: LocalDate,
        end: LocalDate
    ): List<TidePoint> = withContext(Dispatchers.IO) {
        val params = linkedMapOf(
            "product" to "predictions",
            "application" to "NOAA Tide Dashboard",
            "begin_date" to start.format(beginEndFormatter),
            "end_date" to end.format(beginEndFormatter),
            "datum" to "MLLW",
            "station" to stationId,
            "time_zone" to "lst_ldt",
            "units" to "english",
            "interval" to interval,
            "format" to "json"
        )

        val queryString = params.entries.joinToString("&") { (key, value) ->
            "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }

        val rawJson = HttpJson.get("$BASE_URL?$queryString", timeoutMs = 20_000)
        val root = JSONObject(rawJson)
        val predictionsArray = root.optJSONArray("predictions") ?: return@withContext emptyList()

        val points = ArrayList<TidePoint>(predictionsArray.length())
        for (i in 0 until predictionsArray.length()) {
            val entry = predictionsArray.optJSONObject(i) ?: continue
            parsePrediction(entry)?.let { points.add(it) }
        }
        points
    }

    /**
     * Latest reading from the station's water temperature sensor. Only some NOAA stations have one
     * (mostly the big harbor stations), so this returns null instead of throwing when there's no data.
     */
    suspend fun fetchLatestWaterTemp(stationId: String): WaterTemperature? = withContext(Dispatchers.IO) {
        val params = linkedMapOf(
            "product" to "water_temperature",
            "application" to "NOAA Tide Dashboard",
            "date" to "latest",
            "station" to stationId,
            "time_zone" to "lst_ldt",
            "units" to "english",
            "format" to "json"
        )
        val queryString = params.entries.joinToString("&") { (key, value) ->
            "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }
        try {
            val root = JSONObject(HttpJson.get("$BASE_URL?$queryString", timeoutMs = 15_000))
            val entry = root.optJSONArray("data")?.optJSONObject(0) ?: return@withContext null
            val value = entry.optString("v", "").toDoubleOrNull() ?: return@withContext null
            val observedAt = TideFormatters.parseNoaaTimestamp(entry.optString("t", ""))
            // Ignore stale readings from a sensor that's been offline for a while.
            if (observedAt != null && observedAt.isBefore(java.time.LocalDateTime.now().minusDays(2))) {
                return@withContext null
            }
            WaterTemperature(fahrenheit = value, observedAt = observedAt, source = WaterTempSource.NOAA_SENSOR)
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeStation(item: JSONObject): Station {
        val id = item.optString("id", "").trim()
        val name = item.optString("name", "").trim()
        val state = item.optString("state", "").trim()
        val lat = if (item.has("lat") && !item.isNull("lat")) item.optDouble("lat") else null
        val lng = if (item.has("lng") && !item.isNull("lng")) item.optDouble("lng") else null
        return Station(
            id = id,
            name = name,
            state = state,
            lat = lat?.takeIf { !it.isNaN() },
            lng = lng?.takeIf { !it.isNaN() }
        )
    }

    private fun parsePrediction(entry: JSONObject): TidePoint? {
        val rawTime = entry.optString("t", "")
        val rawValue = entry.optString("v", "")
        if (rawTime.isEmpty() || rawValue.isEmpty()) return null

        val parsedTime = TideFormatters.parseNoaaTimestamp(rawTime) ?: return null
        val parsedValue = rawValue.toDoubleOrNull() ?: return null
        val kind = if (entry.has("type") && !entry.isNull("type")) {
            entry.optString("type").takeIf { it.isNotBlank() }
        } else {
            null
        }
        return TidePoint(time = parsedTime, value = parsedValue, kind = kind)
    }
}
