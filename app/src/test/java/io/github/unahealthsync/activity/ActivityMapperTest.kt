package io.github.unahealthsync.activity

import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ActivityMapperTest {
    private val zone = ZoneId.of("America/Chicago")
    private val mapper = ActivityMapper(zone)
    private val start = Instant.parse("2026-12-08T13:00:00Z")

    private fun mapRun(seconds: Int, withGps: Boolean = true, sport: Sport = Sport.RUNNING, sub: SubSport = SubSport.GENERIC) =
        mapper.records("Running-activity_20261208T070000", FitActivityParser.parse(FitTestFiles.run(start, seconds, sport, sub, withGps)))

    @Test
    fun runBecomesSessionWithTotalsLapsAndRoute() {
        val records = mapRun(40 * 60)
        val session = records.filterIsInstance<ExerciseSessionRecord>().single()
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, session.exerciseType)
        assertEquals("UNA Run", session.title)
        assertEquals(start, session.startTime)
        assertEquals(start.plusSeconds(2400), session.endTime)
        assertEquals("una-act-Running-activity_20261208T070000", session.metadata.clientRecordId)
        assertEquals(2, session.laps.size)
        val route = (session.exerciseRouteResult as androidx.health.connect.client.records.ExerciseRouteResult.Data).exerciseRoute
        assertEquals(2400, route.route.size)

        assertEquals(7200.0, records.filterIsInstance<DistanceRecord>().single().distance.inMeters, 0.01)
        assertEquals(240.0, records.filterIsInstance<TotalCaloriesBurnedRecord>().single().energy.inKilocalories, 0.01)
        assertEquals(12.0, records.filterIsInstance<ElevationGainedRecord>().single().elevation.inMeters, 0.01)
    }

    @Test
    fun heartRateAndSpeedAreSplitIntoFifteenMinutePieces() {
        val records = mapRun(40 * 60) // 40 min → 15 + 15 + 10
        val hr = records.filterIsInstance<HeartRateRecord>()
        assertEquals(3, hr.size)
        assertEquals(listOf(900, 900, 600), hr.map { it.samples.size })
        assertEquals(2400, hr.sumOf { it.samples.size })
        assertEquals(listOf("-hr-0", "-hr-1", "-hr-2"), hr.map { it.metadata.clientRecordId!!.takeLast(5) })
        hr.forEach { r -> assertTrue(r.samples.all { !it.time.isBefore(r.startTime) && it.time.isBefore(r.endTime) }) }

        assertEquals(3, records.filterIsInstance<SpeedRecord>().size)
    }

    @Test
    fun routeLeftOffWhenNotWanted() {
        val parsed = FitActivityParser.parse(FitTestFiles.run(start, 600, Sport.RUNNING, SubSport.GENERIC, true))
        val records = mapper.records("Running-activity_20261208T070000", parsed, includeRoute = false)
        val session = records.filterIsInstance<ExerciseSessionRecord>().single()
        assertTrue(session.exerciseRouteResult is androidx.health.connect.client.records.ExerciseRouteResult.NoData)
        // Everything else is still there.
        assertEquals(1, records.filterIsInstance<DistanceRecord>().size)
        assertTrue(records.filterIsInstance<HeartRateRecord>().isNotEmpty())
    }

    @Test
    fun workoutWithoutGpsHasNoRoute() {
        val session = mapRun(600, withGps = false, sport = Sport.TRAINING).filterIsInstance<ExerciseSessionRecord>().single()
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT, session.exerciseType)
        assertEquals("UNA Workout", session.title)
        assertTrue(session.exerciseRouteResult is androidx.health.connect.client.records.ExerciseRouteResult.NoData)
    }

    @Test
    fun mapsSportsToExerciseTypes() {
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL, ActivityMapper.exerciseType(Sport.RUNNING, SubSport.TREADMILL))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, ActivityMapper.exerciseType(Sport.RUNNING, SubSport.TRACK))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_BIKING, ActivityMapper.exerciseType(Sport.CYCLING, SubSport.GENERIC))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY, ActivityMapper.exerciseType(Sport.CYCLING, SubSport.INDOOR_CYCLING))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_HIKING, ActivityMapper.exerciseType(Sport.HIKING, SubSport.GENERIC))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_WALKING, ActivityMapper.exerciseType(Sport.WALKING, SubSport.GENERIC))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT, ActivityMapper.exerciseType(Sport.GENERIC, SubSport.GENERIC))
        assertEquals("Treadmill run", ActivityMapper.title(Sport.RUNNING, SubSport.TREADMILL))
    }

    @Test
    fun fileNamesGiveStartTimeAndFoldersArePruned() {
        val t = ActivitySync.startTimeFromName("activity_20261208T071530.fit")!!
        assertEquals("2026-12-08T07:15:30", t.toString())
        assertNull(ActivitySync.startTimeFromName("summary.json"))

        val cutoff = java.time.LocalDate.of(2026, 11, 8)
        assertTrue(ActivitySync.folderMayBeRecent("202611", cutoff))
        assertTrue(ActivitySync.folderMayBeRecent("202612", cutoff))
        assertTrue(!ActivitySync.folderMayBeRecent("202610", cutoff))
        assertTrue(!ActivitySync.folderMayBeRecent("2025", cutoff))
        assertTrue(ActivitySync.folderMayBeRecent("misc", cutoff))
    }
}
