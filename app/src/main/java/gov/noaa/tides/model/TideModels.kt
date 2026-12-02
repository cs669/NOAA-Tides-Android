package gov.noaa.tides.model

import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/** Where a location's tide data comes from. */
enum class StationSource {
    /** A NOAA CO-OPS tide station (US coasts and territories). */
    NOAA,

    /** Any coastal place worldwide, using Open-Meteo's modeled sea level. */
    GLOBAL;

    companion object {
        fun fromKey(key: String?): StationSource =
            entries.firstOrNull { it.name.equals(key, ignoreCase = true) } ?: NOAA
    }
}

data class Station(
    val id: String,
    val name: String,
    val state: String = "",
    val lat: Double? = null,
    val lng: Double? = null,
    val source: StationSource = StationSource.NOAA,
    /** IANA time zone for GLOBAL places, e.g. "Europe/London". */
    val timeZone: String? = null
) {
    val isGlobal: Boolean get() = source == StationSource.GLOBAL

    fun formatLabel(): String {
        val displayName = name.ifBlank { id.ifBlank { "Unknown station" } }
        return buildList {
            add(displayName)
            if (state.isNotBlank()) add(state)
            if (id.isNotBlank() && !isGlobal) add(id)
        }.joinToString(" · ")
    }
}

data class TidePoint(
    val time: LocalDateTime,
    val value: Double,
    val kind: String? = null
) {
    val displayKind: String
        get() = when (kind?.uppercase(Locale.US)) {
            "H" -> "High"
            "L" -> "Low"
            null, "" -> "Tide"
            else -> kind
        }
}

data class DaySummary(
    val date: LocalDate,
    val samples: List<TidePoint>,
    val events: List<TidePoint>,
    val min: TidePoint?,
    val max: TidePoint?
)

/** Where a water temperature reading came from. */
enum class WaterTempSource(val label: String) {
    NOAA_SENSOR("NOAA sensor"),
    MODEL("Satellite model")
}

data class WaterTemperature(
    val fahrenheit: Double,
    val observedAt: LocalDateTime?,
    val source: WaterTempSource
) {
    val celsius: Double get() = (fahrenheit - 32.0) * 5.0 / 9.0
}

data class StationData(
    val station: Station,
    val generatedAt: LocalDateTime,
    /** Vertical reference for the heights: "MLLW" for NOAA, "MSL" for global places. */
    val datum: String = "MLLW",
    val waterTemperature: WaterTemperature? = null,
    val hourly: List<TidePoint>,
    val events: List<TidePoint>,
    val days: List<DaySummary>,
    val minValue: Double?,
    val maxValue: Double?,
    val currentValue: Double?,
    val currentTime: LocalDateTime?
)

object TideFormatters {
    private val clockFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
    private val dayPrefixFormatter = DateTimeFormatter.ofPattern("EEE, MMM ", Locale.US)
    private val updatedFormatter = DateTimeFormatter.ofPattern("MMM dd, h:mm a", Locale.US)
    private val tooltipFormatter = DateTimeFormatter.ofPattern("EEE MMM dd, h:mm a", Locale.US)
    private val noaaEntryFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

    fun formatHeight(value: Double?): String =
        if (value == null) "--" else String.format(Locale.US, "%.2f ft", value)

    fun formatWaterTemp(value: WaterTemperature?): String =
        if (value == null) "--" else String.format(Locale.US, "%.1f°F", value.fahrenheit)

    /** Second line under the water temp, e.g. "11.2°C · NOAA sensor, 8:00 PM". */
    fun formatWaterTempCaption(value: WaterTemperature?): String {
        if (value == null) return "Not available here"
        val celsius = String.format(Locale.US, "%.1f°C", value.celsius)
        val time = if (value.source == WaterTempSource.NOAA_SENSOR && value.observedAt != null) {
            ", " + value.observedAt.format(clockFormatter)
        } else {
            ""
        }
        return "$celsius · ${value.source.label}$time"
    }

    fun formatDatum(datum: String): String = when (datum.uppercase(Locale.US)) {
        "MLLW" -> "Above mean lower low water"
        "MSL" -> "Vs. mean sea level (model)"
        else -> datum
    }

    fun formatClock(value: LocalDateTime): String =
        value.format(clockFormatter)

    fun formatDayLabel(value: LocalDate): String =
        value.format(dayPrefixFormatter) + value.dayOfMonth.toString()

    fun formatUpdated(value: LocalDateTime): String =
        value.format(updatedFormatter)

    fun formatTooltip(value: LocalDateTime): String =
        value.format(tooltipFormatter)

    fun parseNoaaTimestamp(raw: String): LocalDateTime? {
        val trimmed = raw.trim()
        return try {
            if ('T' in trimmed) {
                LocalDateTime.parse(trimmed)
            } else {
                LocalDateTime.parse(trimmed, noaaEntryFormatter)
            }
        } catch (_: Exception) {
            null
        }
    }
}

object TideDomainLogic {
    fun searchStations(
        query: String,
        stations: List<Station>,
        limit: Int = 30
    ): List<Station> {
        val cleanedQuery = query.trim().lowercase(Locale.US)
        if (cleanedQuery.isEmpty()) {
            return stations.take(limit)
        }

        data class ScoredStation(val score: Int, val name: String, val station: Station)

        val scored = mutableListOf<ScoredStation>()
        for (station in stations) {
            val idLower = station.id.lowercase(Locale.US)
            val nameLower = station.name.lowercase(Locale.US)
            val stateLower = station.state.lowercase(Locale.US)
            val latLower = station.lat?.toString()?.lowercase(Locale.US).orEmpty()
            val lngLower = station.lng?.toString()?.lowercase(Locale.US).orEmpty()

            val haystack = "$idLower $nameLower $stateLower $latLower $lngLower"
            if (cleanedQuery !in haystack) continue

            val score = when {
                idLower.startsWith(cleanedQuery) -> 0
                nameLower.startsWith(cleanedQuery) -> 1
                cleanedQuery in nameLower -> 2
                else -> 3
            }
            scored.add(ScoredStation(score, station.name, station))
        }

        return scored
            .sortedWith(compareBy<ScoredStation> { it.score }.thenBy { it.name.lowercase(Locale.US) })
            .take(limit)
            .map { it.station }
    }

    fun summarizeDays(hourly: List<TidePoint>, events: List<TidePoint>): List<DaySummary> {
        val samplesByDate = linkedMapOf<LocalDate, MutableList<TidePoint>>()
        val eventsByDate = linkedMapOf<LocalDate, MutableList<TidePoint>>()
        val minByDate = mutableMapOf<LocalDate, TidePoint>()
        val maxByDate = mutableMapOf<LocalDate, TidePoint>()

        for (point in hourly) {
            val date = point.time.toLocalDate()
            samplesByDate.getOrPut(date) { mutableListOf() }.add(point)
            eventsByDate.putIfAbsent(date, mutableListOf())

            val currentMin = minByDate[date]
            if (currentMin == null || point.value < currentMin.value) {
                minByDate[date] = point
            }

            val currentMax = maxByDate[date]
            if (currentMax == null || point.value > currentMax.value) {
                maxByDate[date] = point
            }
        }

        for (event in events) {
            val date = event.time.toLocalDate()
            eventsByDate[date]?.add(event)
        }

        return samplesByDate.keys.sorted().map { date ->
            DaySummary(
                date = date,
                samples = samplesByDate[date].orEmpty(),
                events = eventsByDate[date].orEmpty(),
                min = minByDate[date],
                max = maxByDate[date]
            )
        }
    }

    fun findClosestPoint(points: List<TidePoint>, referenceTime: LocalDateTime): TidePoint? =
        points.minByOrNull { abs(Duration.between(it.time, referenceTime).seconds) }

    /**
     * Finds high and low tides in an evenly spaced series (like Open-Meteo's hourly sea level),
     * which doesn't come with hi/lo events the way NOAA does. Each turning point is refined with
     * a parabola through its two neighbors, so the time and height land between the hourly samples.
     */
    fun findExtrema(points: List<TidePoint>, minRange: Double = 0.1): List<TidePoint> {
        if (points.size < 3) return emptyList()

        data class Turn(val start: Int, val end: Int, val kind: String) {
            fun value(points: List<TidePoint>) = points[start].value
        }

        val turns = mutableListOf<Turn>()
        var i = 1
        while (i < points.size - 1) {
            val prev = points[i - 1].value
            val cur = points[i].value
            // Skip over flat stretches so a plateau counts as one turning point.
            var j = i
            while (j < points.size - 1 && points[j + 1].value == cur) j++
            if (j >= points.size - 1) break
            val next = points[j + 1].value
            when {
                cur > prev && cur > next -> turns.add(Turn(i, j, "H"))
                cur < prev && cur < next -> turns.add(Turn(i, j, "L"))
            }
            i = j + 1
        }

        // Drop tiny wiggles (model noise or slack water) that aren't real tides. A wiggle shows up as a
        // high and low only a hair apart, so both of them go. This runs on the raw samples, before the
        // curve fit, so the fit can't make a wiggle look bigger than it is.
        val cleaned = mutableListOf<Turn>()
        for (turn in turns) {
            val last = cleaned.lastOrNull()
            if (last != null && abs(turn.value(points) - last.value(points)) < minRange) {
                cleaned.removeAt(cleaned.lastIndex)
                continue
            }
            cleaned.add(turn)
        }
        return cleaned.map { refine(points, it.start, it.end, it.kind) }
    }

    private fun refine(points: List<TidePoint>, start: Int, end: Int, kind: String): TidePoint {
        if (start != end) {
            val mid = points[start].time.plusSeconds(
                Duration.between(points[start].time, points[end].time).seconds / 2
            )
            return TidePoint(time = mid, value = points[start].value, kind = kind)
        }
        val y0 = points[start - 1].value
        val y1 = points[start].value
        val y2 = points[start + 1].value
        val denom = y0 - 2 * y1 + y2
        if (denom == 0.0) return points[start].copy(kind = kind)
        val offset = (0.5 * (y0 - y2) / denom).coerceIn(-0.5, 0.5)
        val stepSeconds = Duration.between(points[start].time, points[start + 1].time).seconds
        val peakValue = y1 - 0.25 * (y0 - y2) * offset
        val peakTime = points[start].time.plusSeconds((offset * stepSeconds).toLong())
        return TidePoint(time = peakTime, value = peakValue, kind = kind)
    }
}
