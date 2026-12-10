package io.github.unahealthsync.health

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Length
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class MetricTest {
    private val all = Metric.entries.toSet()
    private val t0 = Instant.parse("2026-12-08T13:00:00Z")
    private val t1 = t0.plusSeconds(900)
    private val z = ZoneOffset.UTC
    private val md = Metadata.manualEntry()

    private fun granted(vararg ms: Metric) = ms.flatMap { it.permissions }.toSet()

    private fun sample(): List<Record> = listOf(
        StepsRecord(t0, z, t1, z, 100, md),
        FloorsClimbedRecord(t0, z, t1, z, 2.0, md),
        HeartRateRecord(t0, z, t1, z, listOf(HeartRateRecord.Sample(t0, 70)), md),
        RestingHeartRateRecord(t0, z, 55, md),
        ExerciseSessionRecord(t0, z, t1, z, md, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING),
        DistanceRecord(t0, z, t1, z, Length.meters(1000.0), md),
    )

    @Test
    fun everyPermissionBelongsToOneMetric() {
        val perms = Metric.entries.flatMap { it.permissions }
        assertEquals(perms.size, perms.toSet().size)
        assertTrue(HealthPermission.PERMISSION_WRITE_EXERCISE_ROUTE in Metric.ALL_PERMISSIONS)
    }

    @Test
    fun effectiveNeedsChoiceAndEveryPermission() {
        assertEquals(all, Metric.effective(all, Metric.ALL_PERMISSIONS))
        assertEquals(setOf(Metric.STEPS), Metric.effective(setOf(Metric.STEPS), Metric.ALL_PERMISSIONS))
        assertEquals(setOf(Metric.STEPS), Metric.effective(all, granted(Metric.STEPS)))
        // One of the activity permissions missing: activities are not written at all.
        val partial = granted(Metric.ACTIVITIES) - HealthPermission.getWritePermission(DistanceRecord::class)
        assertEquals(emptySet<Metric>(), Metric.effective(setOf(Metric.ACTIVITIES), partial))
        assertEquals(emptySet<Metric>(), Metric.effective(emptySet(), Metric.ALL_PERMISSIONS))
    }

    @Test
    fun routesNeedActivities() {
        assertEquals(emptySet<Metric>(), Metric.effective(setOf(Metric.ROUTES), Metric.ALL_PERMISSIONS))
        assertEquals(
            setOf(Metric.STEPS),
            Metric.effective(setOf(Metric.STEPS, Metric.ACTIVITIES, Metric.ROUTES), granted(Metric.STEPS, Metric.ROUTES)),
        )
        assertEquals(
            setOf(Metric.ACTIVITIES, Metric.ROUTES),
            Metric.effective(setOf(Metric.ACTIVITIES, Metric.ROUTES), granted(Metric.ACTIVITIES, Metric.ROUTES)),
        )
    }

    @Test
    fun missingPermissionsOnlyForChosen() {
        assertEquals(Metric.STEPS.permissions, Metric.missingPermissions(setOf(Metric.STEPS, Metric.FLOORS), granted(Metric.FLOORS)))
        assertEquals(emptySet<String>(), Metric.missingPermissions(emptySet(), emptySet()))
    }

    @Test
    fun filterKeepsOnlyChosenRecordTypes() {
        assertEquals(sample(), Metric.filter(sample(), all))
        assertEquals(emptyList<Record>(), Metric.filter(sample(), emptySet()))
        val kept = Metric.filter(sample(), setOf(Metric.STEPS, Metric.ACTIVITIES))
        assertEquals(listOf(StepsRecord::class, ExerciseSessionRecord::class, DistanceRecord::class), kept.map { it::class })
        // Heart rate follows its own switch, including heart rate recorded during activities.
        assertEquals(listOf(HeartRateRecord::class), Metric.filter(sample(), setOf(Metric.HEART_RATE)).map { it::class })
    }
}
