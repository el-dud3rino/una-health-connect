package io.github.unahealthsync.health

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord

/**
 * What the user can choose to send to Health Connect. Each one needs its own write
 * permissions; a metric that is off, or whose permissions were not granted, is not written.
 */
enum class Metric(val label: String, val detail: String, val permissions: Set<String>) {
    STEPS(
        "Steps", "Steps through the day",
        setOf(HealthPermission.getWritePermission(StepsRecord::class)),
    ),
    FLOORS(
        "Floors climbed", "Floors through the day",
        setOf(HealthPermission.getWritePermission(FloorsClimbedRecord::class)),
    ),
    HEART_RATE(
        "Heart rate", "All day, and during activities",
        setOf(HealthPermission.getWritePermission(HeartRateRecord::class)),
    ),
    RESTING_HEART_RATE(
        "Resting heart rate", "One value per day",
        setOf(HealthPermission.getWritePermission(RestingHeartRateRecord::class)),
    ),
    ACTIVITIES(
        "Activities", "Runs, rides, hikes and workouts, with distance, calories, elevation and speed",
        setOf(
            HealthPermission.getWritePermission(ExerciseSessionRecord::class),
            HealthPermission.getWritePermission(DistanceRecord::class),
            HealthPermission.getWritePermission(TotalCaloriesBurnedRecord::class),
            HealthPermission.getWritePermission(ElevationGainedRecord::class),
            HealthPermission.getWritePermission(SpeedRecord::class),
        ),
    ),
    ROUTES(
        "Activity GPS routes", "The map of where each activity went. Needs Activities.",
        setOf(HealthPermission.PERMISSION_WRITE_EXERCISE_ROUTE),
    );

    companion object {
        val ALL_PERMISSIONS: Set<String> = entries.flatMap { it.permissions }.toSet()

        /** Permissions still needed for [metrics]. */
        fun missingPermissions(metrics: Set<Metric>, granted: Set<String>): Set<String> =
            metrics.flatMap { it.permissions }.toSet() - granted

        /**
         * The metrics that will actually be written: chosen, with every permission granted.
         * Routes are part of an activity, so they also need [ACTIVITIES].
         */
        fun effective(chosen: Set<Metric>, granted: Set<String>): Set<Metric> {
            val ok = chosen.filter { granted.containsAll(it.permissions) }.toSet()
            return if (ACTIVITIES in ok) ok else ok - ROUTES
        }

        /** The metric a record belongs to. Heart rate during an activity counts as [HEART_RATE]. */
        fun of(record: Record): Metric? = when (record) {
            is StepsRecord -> STEPS
            is FloorsClimbedRecord -> FLOORS
            is HeartRateRecord -> HEART_RATE
            is RestingHeartRateRecord -> RESTING_HEART_RATE
            is ExerciseSessionRecord, is DistanceRecord, is TotalCaloriesBurnedRecord,
            is ElevationGainedRecord, is SpeedRecord -> ACTIVITIES
            else -> null
        }

        /** Keeps only the records whose metric is in [metrics]. */
        fun filter(records: List<Record>, metrics: Set<Metric>): List<Record> =
            records.filter { r -> of(r)?.let { it in metrics } ?: false }
    }
}
