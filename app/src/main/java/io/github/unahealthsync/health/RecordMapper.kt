package io.github.unahealthsync.health

import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import io.github.unahealthsync.ble.DailyHealth
import io.github.unahealthsync.sync.Interval
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Turns UNA watch data into Health Connect records.
 *
 * Every record carries a stable clientRecordId (for example "una-steps-2026-12-08"), so
 * Health Connect replaces the record on each sync instead of adding duplicates.
 * [version] must grow with each sync, or Health Connect keeps the old copy; the sync
 * time in epoch millis is used.
 */
class RecordMapper(
    private val zone: ZoneId,
    private val device: Device = UNA_DEVICE,
) {

    /**
     * Daily records for one day: resting HR, plus whole-day steps and floors when
     * [includeTotals] is true. Set [includeTotals] to false for days covered by
     * [intervalRecords], or the steps would be counted twice. Days with no data give no records.
     */
    fun dailyRecords(
        date: LocalDate,
        health: DailyHealth,
        now: Instant,
        version: Long,
        includeTotals: Boolean = true,
    ): List<Record> {
        val window = dayWindow(date, now) ?: return emptyList()
        val (start, end) = window
        val startOffset = zone.rules.getOffset(start)
        val endOffset = zone.rules.getOffset(end)
        val out = mutableListOf<Record>()

        if (includeTotals && health.steps in 1..MAX_STEPS) {
            out += StepsRecord(
                startTime = start,
                startZoneOffset = startOffset,
                endTime = end,
                endZoneOffset = endOffset,
                count = health.steps,
                metadata = metadata("una-steps-$date", version),
            )
        }

        // The watch reports floors up + floors down combined over BLE.
        if (includeTotals && health.floors in 1..MAX_FLOORS) {
            out += FloorsClimbedRecord(
                startTime = start,
                startZoneOffset = startOffset,
                endTime = end,
                endZoneOffset = endOffset,
                floors = health.floors.toDouble(),
                metadata = metadata("una-floors-$date", version),
            )
        }

        if (health.restingHeartRate in MIN_BPM..MAX_BPM) {
            out += RestingHeartRateRecord(
                time = start,
                zoneOffset = startOffset,
                beatsPerMinute = health.restingHeartRate.toLong(),
                metadata = metadata("una-rhr-$date", version),
            )
        }
        return out
    }

    /**
     * Steps and floors for one sync-to-sync interval. The record ID includes the interval's
     * start time, so if a sync is repeated with the same start (for example after a failure
     * before the ledger was saved), the newer, larger count replaces the old one.
     */
    fun intervalRecords(interval: Interval, version: Long): List<Record> {
        val startOffset = zone.rules.getOffset(interval.start)
        val endOffset = zone.rules.getOffset(interval.end)
        val key = "${interval.date}-${interval.start.epochSecond}"
        val out = mutableListOf<Record>()
        if (interval.steps in 1..MAX_STEPS) {
            out += StepsRecord(
                startTime = interval.start,
                startZoneOffset = startOffset,
                endTime = interval.end,
                endZoneOffset = endOffset,
                count = interval.steps,
                metadata = metadata("una-steps-$key", version),
            )
        }
        if (interval.floors in 1..MAX_FLOORS) {
            out += FloorsClimbedRecord(
                startTime = interval.start,
                startZoneOffset = startOffset,
                endTime = interval.end,
                endZoneOffset = endOffset,
                floors = interval.floors.toDouble(),
                metadata = metadata("una-floors-$key", version),
            )
        }
        return out
    }

    /**
     * One heart-rate record for one hour, from the watch's 60 per-minute values
     * (0 = no sample). Returns null if the hour has no usable samples.
     */
    fun hourlyHeartRate(date: LocalDate, hour: Int, perMinute: IntArray, now: Instant, version: Long): HeartRateRecord? {
        require(perMinute.size == 60) { "expected 60 values, got ${perMinute.size}" }
        val hourStart = date.atTime(hour, 0).atZone(zone).toInstant()
        val hourEnd = minOf(hourStart.plus(Duration.ofHours(1)), now)
        if (!hourEnd.isAfter(hourStart)) return null

        val samples = perMinute.withIndex()
            .filter { (_, bpm) -> bpm in MIN_BPM..MAX_BPM }
            .map { (minute, bpm) -> HeartRateRecord.Sample(hourStart.plus(Duration.ofMinutes(minute.toLong())), bpm.toLong()) }
            .filter { it.time.isBefore(hourEnd) }
        if (samples.isEmpty()) return null

        return HeartRateRecord(
            startTime = hourStart,
            startZoneOffset = zone.rules.getOffset(hourStart),
            endTime = hourEnd,
            endZoneOffset = zone.rules.getOffset(hourEnd),
            samples = samples,
            metadata = metadata("una-hr-$date-%02d".format(hour), version),
        )
    }

    /** Midnight to midnight, or midnight to now for today. Null if the day hasn't started. */
    private fun dayWindow(date: LocalDate, now: Instant): Pair<Instant, Instant>? {
        val start = date.atStartOfDay(zone).toInstant()
        val end = minOf(date.plusDays(1).atStartOfDay(zone).toInstant(), now)
        return if (end.isAfter(start)) start to end else null
    }

    /** IDs of the whole-day steps and floors records for [date], from [dailyRecords]. */
    fun dailyTotalIds(date: LocalDate) = DailyTotalIds("una-steps-$date", "una-floors-$date")

    data class DailyTotalIds(val steps: String, val floors: String)

    private fun metadata(id: String, version: Long) =
        Metadata.autoRecorded(device = device, clientRecordId = id, clientRecordVersion = version)

    companion object {
        val UNA_DEVICE = Device(type = Device.TYPE_WATCH, manufacturer = "UNA", model = "UNA Watch")

        // Health Connect's accepted ranges.
        const val MAX_STEPS = 1_000_000L
        const val MAX_FLOORS = 1_000_000L
        const val MIN_BPM = 1
        const val MAX_BPM = 300
    }
}
