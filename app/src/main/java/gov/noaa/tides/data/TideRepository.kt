package gov.noaa.tides.data

import android.util.LruCache
import gov.noaa.tides.model.Station
import gov.noaa.tides.model.StationData
import gov.noaa.tides.model.TideDomainLogic
import gov.noaa.tides.model.WaterTemperature
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate
import java.time.LocalDateTime

class TideRepository(
    private val apiService: NoaaApiService,
    private val openMeteoService: OpenMeteoService,
    private val recentStationsStore: RecentStationsStore
) {
    @Volatile
    private var cachedCatalog: List<Station>? = null

    private val stationDataCache = LruCache<String, StationData>(8)

    suspend fun getStationCatalog(forceRefresh: Boolean = false): List<Station> {
        val existing = cachedCatalog
        if (!forceRefresh && !existing.isNullOrEmpty()) {
            return existing
        }
        val fetched = apiService.fetchStationCatalog()
        if (fetched.isNotEmpty()) {
            cachedCatalog = fetched
        }
        return fetched
    }

    fun getRecentStations(): List<Station> = recentStationsStore.loadRecentStations()

    fun rememberStation(station: Station): List<Station> =
        recentStationsStore.rememberStation(station)

    suspend fun searchWorldwide(query: String): List<Station> = openMeteoService.searchPlaces(query)

    suspend fun loadStationData(
        station: Station,
        forceRefresh: Boolean = false
    ): StationData {
        if (!forceRefresh) {
            stationDataCache.get(station.id)?.let { return it }
        }
        val data = if (station.isGlobal) loadGlobal(station) else loadNoaa(station)
        stationDataCache.put(station.id, data)
        return data
    }

    private suspend fun loadNoaa(selected: Station): StationData = coroutineScope {
        val stationId = selected.id
        val start = LocalDate.now()
        val end = start.plusDays(6)

        val station = cachedCatalog.orEmpty().firstOrNull { it.id == stationId } ?: selected

        val hourlyDeferred = async { apiService.fetchPredictions(stationId, "h", start, end) }
        val eventsDeferred = async { apiService.fetchPredictions(stationId, "hilo", start, end) }
        val waterTempDeferred = async { loadNoaaWaterTemp(station) }

        val hourly = hourlyDeferred.await()
        val events = eventsDeferred.await()
        val chartPoints = hourly.ifEmpty { events }
        val days = TideDomainLogic.summarizeDays(chartPoints, events)
        val now = LocalDateTime.now()
        val current = TideDomainLogic.findClosestPoint(chartPoints, now)

        StationData(
            station = station,
            generatedAt = now,
            datum = "MLLW",
            waterTemperature = waterTempDeferred.await(),
            hourly = chartPoints,
            events = events,
            days = days,
            minValue = chartPoints.minOfOrNull { it.value },
            maxValue = chartPoints.maxOfOrNull { it.value },
            currentValue = current?.value,
            currentTime = current?.time
        )
    }

    /** NOAA's own sensor when the station has one, otherwise the satellite model at its coordinates. */
    private suspend fun loadNoaaWaterTemp(station: Station): WaterTemperature? {
        apiService.fetchLatestWaterTemp(station.id)?.let { return it }
        val lat = station.lat ?: return null
        val lng = station.lng ?: return null
        return runCatching { openMeteoService.fetchMarineForecast(lat, lng, days = 1).latestWaterTemp }
            .getOrNull()
    }

    private suspend fun loadGlobal(station: Station): StationData {
        val lat = station.lat ?: throw IllegalStateException("Missing coordinates for ${station.name}")
        val lng = station.lng ?: throw IllegalStateException("Missing coordinates for ${station.name}")

        val forecast = openMeteoService.fetchMarineForecast(lat, lng)
        if (forecast.hourly.isEmpty()) {
            throw NoOceanDataException(station)
        }

        val hourly = forecast.hourly
        val events = TideDomainLogic.findExtrema(hourly)
        val days = TideDomainLogic.summarizeDays(hourly, events)
        val nowThere = nowIn(forecast.timeZone ?: station.timeZone)
        val current = TideDomainLogic.findClosestPoint(hourly, nowThere)

        return StationData(
            station = station.copy(timeZone = forecast.timeZone ?: station.timeZone),
            generatedAt = LocalDateTime.now(),
            datum = "MSL",
            waterTemperature = forecast.latestWaterTemp,
            hourly = hourly,
            events = events,
            days = days,
            minValue = hourly.minOfOrNull { it.value },
            maxValue = hourly.maxOfOrNull { it.value },
            currentValue = current?.value,
            currentTime = current?.time
        )
    }
}

/** The place is inland (or in a bay too small for the ocean model), so there's no sea level to show. */
class NoOceanDataException(val station: Station) :
    IllegalStateException("No ocean data near ${station.name}")
