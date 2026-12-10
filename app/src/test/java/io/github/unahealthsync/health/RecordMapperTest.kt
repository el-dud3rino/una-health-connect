package io.github.unahealthsync.health

import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.StepsRecord
import io.github.unahealthsync.ble.DailyHealth
import io.github.unahealthsync.sync.Interval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class RecordMapperTest {
    private val zone = ZoneId.of("America/Chicago")
    private val mapper = RecordMapper(zone)
    private val day = LocalDate.of(2026, 12, 7)
    private val dayStart = day.atStartOfDay(zone).toInstant()
    private val dayEnd = day.plusDays(1).atStartOfDay(zone).toInstant()
    private val later = Instant.parse("2026-12-20T00:00:00Z")

    @Test
    fun pastDayCoversMidnightToMidnight() {
        val records = mapper.dailyRecords(day, DailyHealth(8000, 10, 30, 55, 70), later, 1L)
        val steps = records.filterIsInstance<StepsRecord>().single()
        assertEquals(8000L, steps.count)
        assertEquals(dayStart, steps.startTime)
        assertEquals(dayEnd, steps.endTime)
        assertEquals("una-steps-2026-12-07", steps.metadata.clientRecordId)
        assertEquals(1L, steps.metadata.clientRecordVersion)

        assertEquals(10.0, records.filterIsInstance<FloorsClimbedRecord>().single().floors, 0.0)
        assertEquals(55L, records.filterIsInstance<RestingHeartRateRecord>().single().beatsPerMinute)
    }

    @Test
    fun todayEndsNow() {
        val now = ZonedDateTime.of(2026, 12, 7, 14, 30, 0, 0, zone).toInstant()
        val steps = mapper.dailyRecords(day, DailyHealth(3000, 0, 0, 0, 0), now, 1L)
        assertEquals(now, steps.filterIsInstance<StepsRecord>().single().endTime)
        assertEquals(1, steps.size) // zero floors and HR are skipped
    }

    @Test
    fun intervalDayLeavesOutWholeDayTotals() {
        val records = mapper.dailyRecords(day, DailyHealth(8000, 10, 30, 55, 70), later, 1L, includeTotals = false)
        assertEquals(listOf(RestingHeartRateRecord::class), records.map { it::class })
    }

    @Test
    fun intervalRecordsUseStartTimeInId() {
        val start = day.atTime(9, 0).atZone(zone).toInstant()
        val end = start.plusSeconds(900)
        val records = mapper.intervalRecords(Interval(day, start, end, 450, 1), 7L)
        val steps = records.filterIsInstance<StepsRecord>().single()
        assertEquals(450L, steps.count)
        assertEquals(start, steps.startTime)
        assertEquals(end, steps.endTime)
        assertEquals("una-steps-2026-12-07-${start.epochSecond}", steps.metadata.clientRecordId)
        assertEquals(1.0, records.filterIsInstance<FloorsClimbedRecord>().single().floors, 0.0)
    }

    @Test
    fun emptyDayGivesNoRecords() {
        assertTrue(mapper.dailyRecords(day, DailyHealth(0, 0, 0, 0, 0), later, 1L).isEmpty())
    }

    @Test
    fun dayNotStartedGivesNoRecords() {
        assertTrue(mapper.dailyRecords(day, DailyHealth(10, 0, 0, 0, 0), dayStart, 1L).isEmpty())
    }

    @Test
    fun hourlyHeartRateSkipsZeroMinutes() {
        val perMinute = IntArray(60).also { it[0] = 62; it[30] = 90; it[59] = 75 }
        val rec = mapper.hourlyHeartRate(day, 9, perMinute, later, 1L)!!
        val hourStart = day.atTime(9, 0).atZone(zone).toInstant()
        assertEquals(hourStart, rec.startTime)
        assertEquals(hourStart.plusSeconds(3600), rec.endTime)
        assertEquals(listOf(62L, 90L, 75L), rec.samples.map { it.beatsPerMinute })
        assertEquals(hourStart.plusSeconds(30 * 60), rec.samples[1].time)
        assertEquals("una-hr-2026-12-07-09", rec.metadata.clientRecordId)
    }

    @Test
    fun currentHourDropsFutureSamples() {
        val hourStart = day.atTime(9, 0).atZone(zone).toInstant()
        val now = hourStart.plusSeconds(10 * 60 + 5) // 09:10:05
        val perMinute = IntArray(60) { 70 }
        val rec = mapper.hourlyHeartRate(day, 9, perMinute, now, 1L)!!
        assertEquals(11, rec.samples.size) // minutes 0..10
        assertEquals(now, rec.endTime)
    }

    @Test
    fun hourWithNoSamplesIsNull() {
        assertNull(mapper.hourlyHeartRate(day, 3, IntArray(60), later, 1L))
    }
}
