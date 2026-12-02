package gov.noaa.tides

import gov.noaa.tides.model.Station
import gov.noaa.tides.model.TideDomainLogic
import gov.noaa.tides.model.TideFormatters
import gov.noaa.tides.model.TidePoint
import gov.noaa.tides.model.WaterTempSource
import gov.noaa.tides.model.WaterTemperature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

class TideLogicTest {

    @Test
    fun searchStations_prioritizesExactIdPrefixAndNamePrefix() {
        val stations = listOf(
            Station(id = "9414290", name = "San Francisco", state = "CA"),
            Station(id = "8518750", name = "The Battery", state = "NY"),
            Station(id = "9410170", name = "San Diego", state = "CA")
        )

        val byId = TideDomainLogic.searchStations("8518", stations)
        assertEquals(1, byId.size)
        assertEquals("8518750", byId.first().id)

        val byName = TideDomainLogic.searchStations("San", stations)
        assertEquals(2, byName.size)
        assertEquals("San Diego", byName[0].name)
        assertEquals("San Francisco", byName[1].name)
    }

    @Test
    fun summarizeDays_groupsHourlyAndEventsByDay() {
        val day1 = LocalDate.of(2026, 11, 1)
        val hourly = listOf(
            TidePoint(time = LocalDateTime.of(2026, 11, 1, 1, 0), value = 1.2),
            TidePoint(time = LocalDateTime.of(2026, 11, 1, 6, 0), value = 5.8),
            TidePoint(time = LocalDateTime.of(2026, 11, 1, 12, 0), value = 0.4)
        )
        val events = listOf(
            TidePoint(time = LocalDateTime.of(2026, 11, 1, 6, 12), value = 5.85, kind = "H"),
            TidePoint(time = LocalDateTime.of(2026, 11, 1, 12, 45), value = 0.35, kind = "L")
        )

        val summaries = TideDomainLogic.summarizeDays(hourly, events)
        assertEquals(1, summaries.size)
        val summary = summaries.first()
        assertEquals(day1, summary.date)
        assertEquals(2, summary.events.size)
        assertNotNull(summary.min)
        assertNotNull(summary.max)
        assertEquals("0.40 ft", TideFormatters.formatHeight(summary.min?.value))
        assertEquals("5.80 ft", TideFormatters.formatHeight(summary.max?.value))
    }

    @Test
    fun findExtrema_findsHighsAndLowsInHourlySeries() {
        // Semidiurnal tide: 12.42 hour period, 3 ft amplitude, high at t = 2h.
        val start = LocalDateTime.of(2026, 12, 2, 0, 0)
        val period = 12.42
        val hourly = (0 until 48).map { h ->
            TidePoint(time = start.plusHours(h.toLong()), value = 3.0 * cos(2 * PI * (h - 2.0) / period))
        }

        val extrema = TideDomainLogic.findExtrema(hourly)

        // 48 hours of a 12.42 hour tide has about 7 turning points inside the window.
        assertTrue("expected 7 or 8, got ${extrema.size}", extrema.size in 7..8)
        val kinds = extrema.map { it.kind }
        for (i in 1 until kinds.size) {
            assertTrue("highs and lows should alternate", kinds[i] != kinds[i - 1])
        }
        val firstHigh = extrema.first { it.kind == "H" }
        assertEquals(start.plusHours(2), firstHigh.time)
        assertEquals(3.0, firstHigh.value, 0.01)
        val firstLow = extrema.first { it.kind == "L" }
        // Low lands between samples at 2 + 6.21 = 8.21 h, and interpolation should get within 10 minutes.
        val expectedLow = start.plusMinutes((8.21 * 60).toLong())
        assertTrue(abs(java.time.Duration.between(expectedLow, firstLow.time).toMinutes()) <= 10)
        assertEquals(-3.0, firstLow.value, 0.1)
    }

    @Test
    fun findExtrema_ignoresTinyWiggles() {
        val start = LocalDateTime.of(2026, 12, 2, 0, 0)
        val values = listOf(0.0, 1.0, 2.0, 1.98, 2.01, 1.0, 0.0, -1.0, 0.0)
        val points = values.mapIndexed { i, v -> TidePoint(start.plusHours(i.toLong()), v) }

        val extrema = TideDomainLogic.findExtrema(points)

        assertEquals(listOf("H", "L"), extrema.map { it.kind })
    }

    @Test
    fun waterTemperature_formatsBothUnitsAndSource() {
        val reading = WaterTemperature(
            fahrenheit = 52.2,
            observedAt = LocalDateTime.of(2026, 12, 1, 20, 0),
            source = WaterTempSource.NOAA_SENSOR
        )
        assertEquals("52.2°F", TideFormatters.formatWaterTemp(reading))
        assertEquals("11.2°C · NOAA sensor, 8:00 PM", TideFormatters.formatWaterTempCaption(reading))
        assertEquals("--", TideFormatters.formatWaterTemp(null))

        val modeled = reading.copy(source = WaterTempSource.MODEL)
        assertEquals("11.2°C · Satellite model", TideFormatters.formatWaterTempCaption(modeled))
    }

    @Test
    fun globalStation_labelLeavesOutSyntheticId() {
        val place = Station(
            id = "geo:50.828,-0.139",
            name = "Brighton",
            state = "England, United Kingdom",
            source = gov.noaa.tides.model.StationSource.GLOBAL
        )
        assertEquals("Brighton · England, United Kingdom", place.formatLabel())
    }
}
