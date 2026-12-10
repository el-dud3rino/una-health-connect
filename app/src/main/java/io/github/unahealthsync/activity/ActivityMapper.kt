package io.github.unahealthsync.activity

import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseLap
import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Velocity
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import io.github.unahealthsync.health.RecordMapper
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * Turns a parsed activity into Health Connect records:
 *  - ExerciseSessionRecord, with laps and the GPS route when the watch recorded one
 *  - DistanceRecord, TotalCaloriesBurnedRecord, ElevationGainedRecord from the session totals
 *  - HeartRateRecord and SpeedRecord from the per-second samples, in 15-minute pieces
 *
 * Steps aren't written here: steps taken during the activity are already in the daily step
 * windows, and writing them again would count them twice.
 *
 * Every record ID starts with "una-act-[key]", where [key] identifies the file, so re-importing
 * the same file replaces its records.
 */
class ActivityMapper(
    private val zone: ZoneId,
    private val device: Device = RecordMapper.UNA_DEVICE,
) {

    /** Records for one activity. [includeRoute] false leaves the GPS route off the session. */
    fun records(key: String, a: ParsedActivity, version: Long = 1L, includeRoute: Boolean = true): List<Record> {
        val start = a.start
        val end = a.end
        val so = zone.rules.getOffset(start)
        val eo = zone.rules.getOffset(end)
        val id = "una-act-$key"
        // Health Connect rejects samples and route points outside the session.
        val inside = a.samples.filter { !it.time.isBefore(start) && it.time.isBefore(end) }

        val out = mutableListOf<Record>()
        out += ExerciseSessionRecord(
            startTime = start,
            startZoneOffset = so,
            endTime = end,
            endZoneOffset = eo,
            metadata = metadata(id, version),
            exerciseType = exerciseType(a.sport, a.subSport),
            title = "UNA ${title(a.sport, a.subSport)}",
            laps = laps(a, start, end),
            exerciseRoute = if (includeRoute) route(inside) else null,
        )

        a.distanceMeters?.takeIf { it in 0.0..MAX_DISTANCE_M }?.let {
            out += DistanceRecord(start, so, end, eo, Length.meters(it), metadata("$id-distance", version))
        }
        a.totalCalories?.takeIf { it in 1..MAX_KCAL }?.let {
            out += TotalCaloriesBurnedRecord(start, so, end, eo, Energy.kilocalories(it.toDouble()), metadata("$id-calories", version))
        }
        a.ascentMeters?.takeIf { it in 1..MAX_ASCENT_M }?.let {
            out += ElevationGainedRecord(start, so, end, eo, Length.meters(it.toDouble()), metadata("$id-ascent", version))
        }

        // Per-second series, split into pieces so no single record gets too large.
        chunks(start, end).forEachIndexed { i, (cs, ce) ->
            val piece = inside.filter { !it.time.isBefore(cs) && it.time.isBefore(ce) }
            val hr = piece.mapNotNull { s -> s.heartRate?.takeIf { it in 1..300 }?.let { HeartRateRecord.Sample(s.time, it.toLong()) } }
            if (hr.isNotEmpty()) {
                out += HeartRateRecord(cs, zone.rules.getOffset(cs), ce, zone.rules.getOffset(ce), hr, metadata("$id-hr-$i", version))
            }
            val speed = piece.mapNotNull { s -> s.speedMps?.takeIf { it in 0.0..MAX_SPEED_MPS }?.let { SpeedRecord.Sample(s.time, Velocity.metersPerSecond(it)) } }
            if (speed.isNotEmpty()) {
                out += SpeedRecord(cs, zone.rules.getOffset(cs), ce, zone.rules.getOffset(ce), speed, metadata("$id-speed-$i", version))
            }
        }
        return out
    }

    private fun laps(a: ParsedActivity, start: Instant, end: Instant): List<ExerciseLap> {
        // A single lap covering the whole activity adds nothing.
        if (a.laps.size < 2) return emptyList()
        val out = mutableListOf<ExerciseLap>()
        var cursor = start
        for (lap in a.laps) {
            // Clamp into the session and keep laps from overlapping, as Health Connect requires.
            val ls = maxOf(lap.start, cursor)
            val le = minOf(lap.end, end)
            if (!le.isAfter(ls)) continue
            out += ExerciseLap(ls, le, lap.distanceMeters?.takeIf { it in 0.0..MAX_DISTANCE_M }?.let { Length.meters(it) })
            cursor = le
        }
        return out
    }

    private fun route(samples: List<ParsedSample>): ExerciseRoute? {
        val points = samples.mapNotNull { s ->
            val lat = s.latitude ?: return@mapNotNull null
            val lon = s.longitude ?: return@mapNotNull null
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return@mapNotNull null
            ExerciseRoute.Location(
                time = s.time,
                latitude = lat,
                longitude = lon,
                altitude = s.altitudeMeters?.takeIf { it in -1000.0..10000.0 }?.let { Length.meters(it) },
            )
        }
        return if (points.isEmpty()) null else ExerciseRoute(points)
    }

    private fun chunks(start: Instant, end: Instant): List<Pair<Instant, Instant>> {
        val out = mutableListOf<Pair<Instant, Instant>>()
        var cs = start
        while (cs.isBefore(end)) {
            val ce = minOf(cs.plus(CHUNK), end)
            out += cs to ce
            cs = ce
        }
        return out
    }

    private fun metadata(id: String, version: Long) =
        Metadata.autoRecorded(device = device, clientRecordId = id, clientRecordVersion = version)

    companion object {
        private val CHUNK: Duration = Duration.ofMinutes(15)
        private const val MAX_DISTANCE_M = 1_000_000.0
        private const val MAX_KCAL = 100_000
        private const val MAX_ASCENT_M = 100_000
        private const val MAX_SPEED_MPS = 200.0

        fun exerciseType(sport: Sport, sub: SubSport): Int = when (sport) {
            Sport.RUNNING -> when (sub) {
                SubSport.TREADMILL -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL
                else -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
            }
            Sport.CYCLING -> when (sub) {
                SubSport.INDOOR_CYCLING, SubSport.SPIN, SubSport.VIRTUAL_ACTIVITY -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY
                else -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING
            }
            Sport.WALKING -> ExerciseSessionRecord.EXERCISE_TYPE_WALKING
            Sport.HIKING -> ExerciseSessionRecord.EXERCISE_TYPE_HIKING
            Sport.SWIMMING -> when (sub) {
                SubSport.LAP_SWIMMING -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL
                else -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER
            }
            Sport.ROWING -> ExerciseSessionRecord.EXERCISE_TYPE_ROWING
            Sport.TRAINING -> when (sub) {
                SubSport.STRENGTH_TRAINING -> ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING
                SubSport.YOGA -> ExerciseSessionRecord.EXERCISE_TYPE_YOGA
                SubSport.PILATES -> ExerciseSessionRecord.EXERCISE_TYPE_PILATES
                else -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
            }
            else -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
        }

        fun title(sport: Sport, sub: SubSport): String = when (sport) {
            Sport.RUNNING -> when (sub) {
                SubSport.TREADMILL -> "Treadmill run"
                SubSport.TRACK -> "Track run"
                else -> "Run"
            }
            Sport.CYCLING -> "Ride"
            Sport.WALKING -> "Walk"
            Sport.HIKING -> "Hike"
            Sport.SWIMMING -> "Swim"
            Sport.ROWING -> "Row"
            else -> "Workout"
        }
    }
}
