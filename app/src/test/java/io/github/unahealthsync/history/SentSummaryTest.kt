package io.github.unahealthsync.history

import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Length
import io.github.unahealthsync.health.Metric
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class SentSummaryTest {
    private val zone = ZoneId.of("America/Chicago")
    private val off = ZoneOffset.ofHours(-6)
    private val md = Metadata.manualEntry()
    private val day = LocalDate.of(2026, 12, 9)
    private fun at(h: Int, m: Int = 0): Instant = day.atTime(h, m).atZone(zone).toInstant()

    @Test
    fun oneItemPerMetricAndDay() {
        val items = SentSummary.summarize(
            listOf(
                StepsRecord(at(9), off, at(9, 15), off, 450, md),
                StepsRecord(at(9, 15), off, at(9, 30), off, 50, md),
                FloorsClimbedRecord(at(9), off, at(9, 15), off, 1.0, md),
                HeartRateRecord(at(10), off, at(11), off, listOf(HeartRateRecord.Sample(at(10), 61), HeartRateRecord.Sample(at(10, 1), 140)), md),
                RestingHeartRateRecord(at(0), off, 55, md),
            ),
            zone,
        )
        assertEquals(listOf(Metric.STEPS, Metric.FLOORS, Metric.HEART_RATE, Metric.RESTING_HEART_RATE), items.map { it.metric })
        assertEquals(listOf(day), items.map { it.date }.distinct())

        val steps = items[0]
        assertEquals(2, steps.records)
        assertEquals(500L, steps.amount)
        assertEquals("500 steps, 09:00–09:30", steps.detail)
        assertEquals("1 floor, 09:00–09:15", items[1].detail)
        assertEquals("2 readings, 61–140 bpm", items[2].detail)
        assertEquals("55 bpm", items[3].detail)
    }

    @Test
    fun dateIsTheLocalDayOfTheData() {
        // 23:30 local is already the next day in UTC; the history must use the watch's day.
        val items = SentSummary.summarize(listOf(StepsRecord(at(23, 30), off, at(23, 45), off, 10, md)), zone)
        assertEquals(day, items.single().date)
    }

    @Test
    fun wholeDayEndsAt2400() {
        val end = day.plusDays(1).atStartOfDay(zone).toInstant()
        val items = SentSummary.summarize(listOf(StepsRecord(at(0), off, end, off, 9000, md)), zone)
        assertEquals("9,000 steps, 00:00–24:00", items.single().detail)
    }

    @Test
    fun activityWithRouteGivesActivityAndRouteItems() {
        val route = ExerciseRoute(
            listOf(
                ExerciseRoute.Location(at(7), 41.0, -87.0),
                ExerciseRoute.Location(at(7, 1), 41.001, -87.0),
            ),
        )
        val session = ExerciseSessionRecord(
            at(7), off, at(7, 40), off, md, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, title = "UNA Run", exerciseRoute = route,
        )
        val items = SentSummary.summarize(listOf<Record>(session, DistanceRecord(at(7), off, at(7, 40), off, Length.meters(7200.0), md)), zone)
        assertEquals(listOf(Metric.ACTIVITIES, Metric.ROUTES), items.map { it.metric })
        assertEquals("UNA Run at 07:00, 40 min, 7.20 km", items[0].detail)
        assertEquals(1L, items[0].amount)
        assertEquals(2, items[0].records)
        assertEquals("1 route, 2 GPS points", items[1].detail)
    }

    @Test
    fun mergeJoinsSameDayAndMetric() {
        val a = SentItem(day, Metric.ACTIVITIES, 3, 1, "UNA Run")
        val b = SentItem(day, Metric.ACTIVITIES, 2, 1, "UNA Ride")
        val c = SentItem(day, Metric.STEPS, 1, 100, "100 steps")
        val merged = SentSummary.merge(listOf(a, c, b))
        assertEquals(listOf(Metric.STEPS, Metric.ACTIVITIES), merged.map { it.metric })
        assertEquals(SentItem(day, Metric.ACTIVITIES, 5, 2, "UNA Run; UNA Ride"), merged[1])
    }
}

class SyncLogTest {
    private val day = LocalDate.of(2026, 12, 9)
    private fun tmp(): File = Files.createTempDirectory("synclog").toFile().resolve(SyncLog.FILE_NAME)

    @Test
    fun encodeDecodeRoundTrips() {
        val e = SyncLogEntry(
            Instant.ofEpochMilli(1_796_900_000_000), true, "Synced 2 day(s)",
            listOf(SentItem(day, Metric.STEPS, 2, 500, "500 steps, 09:00–09:30"), SentItem(day, Metric.ROUTES, 1, 2400, "")),
        )
        assertEquals(e, SyncLog.decode(SyncLog.encode(e)))
        val failed = SyncLogEntry(Instant.ofEpochMilli(5), false, "Bluetooth permission not granted", emptyList())
        assertEquals(failed, SyncLog.decode(SyncLog.encode(failed)))
    }

    @Test
    fun separatorsInTextCannotBreakALine() {
        val e = SyncLogEntry(Instant.ofEpochMilli(5), false, "bad\tthing\nhappened", listOf(SentItem(day, Metric.STEPS, 1, 1, "a\u001eb\u001fc")))
        val back = SyncLog.decode(SyncLog.encode(e))!!
        assertEquals("bad thing happened", back.message)
        assertEquals("a b c", back.sent.single().detail)
    }

    @Test
    fun garbageAndUnknownMetricsAreSkipped() {
        assertEquals(null, SyncLog.decode("not a log line"))
        val line = SyncLog.encode(SyncLogEntry(Instant.ofEpochMilli(5), true, "ok", listOf(SentItem(day, Metric.STEPS, 1, 1, "x"))))
        val renamed = line.replace("STEPS", "SOMETHING_REMOVED")
        assertEquals(emptyList<SentItem>(), SyncLog.decode(renamed)!!.sent)
    }

    @Test
    fun appendKeepsNewestFirstAndDropsExpired() {
        val log = SyncLog(tmp())
        val now = Instant.parse("2026-12-10T12:00:00Z")
        val old = SyncLogEntry(now.minus(SyncLog.KEEP).minusSeconds(60), true, "old", emptyList())
        val mid = SyncLogEntry(now.minusSeconds(3600), true, "mid", emptyList())
        log.append(old)
        log.append(mid)
        assertEquals(listOf("mid", "old"), log.entries().map { it.message })
        log.append(SyncLogEntry(now, false, "new", emptyList()))
        assertEquals(listOf("new", "mid"), log.entries().map { it.message })
        log.clear()
        assertEquals(emptyList<SyncLogEntry>(), log.entries())
    }
}
