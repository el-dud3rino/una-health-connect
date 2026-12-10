package io.github.unahealthsync.history

import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import io.github.unahealthsync.health.Metric
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

/**
 * What one sync wrote for one metric and one day of data.
 *
 * [amount] is the headline number: steps, floors, heart rate readings, resting bpm, activity
 * sessions or GPS points. [detail] says the same thing in words, for the history screen.
 */
data class SentItem(
    val date: LocalDate,
    val metric: Metric,
    val records: Int,
    val amount: Long,
    val detail: String,
)

/** Turns the records a sync wrote into [SentItem]s, one per metric and day. */
object SentSummary {
    private val hhmm = DateTimeFormatter.ofPattern("HH:mm")

    /**
     * Metrics whose amounts add up over a day: each sync sends new steps, floors or
     * activities. Heart rate and resting heart rate are sent again on every sync, so for
     * them only the latest sync for a day counts.
     */
    val ADDITIVE: Set<Metric> = setOf(Metric.STEPS, Metric.FLOORS, Metric.ACTIVITIES, Metric.ROUTES)

    fun summarize(records: List<Record>, zone: ZoneId): List<SentItem> {
        val out = mutableListOf<SentItem>()
        records.groupBy { Metric.of(it) to dateOf(it, zone) }.forEach { (key, rs) ->
            val (metric, date) = key
            if (metric != null && date != null) out += item(metric, date, rs, zone)
        }
        // GPS routes travel inside the activity session, but they are their own choice.
        records.filterIsInstance<ExerciseSessionRecord>()
            .mapNotNull { s ->
                val route = (s.exerciseRouteResult as? ExerciseRouteResult.Data)?.exerciseRoute ?: return@mapNotNull null
                dateOf(s, zone)?.let { it to route.route.size }
            }
            .groupBy({ it.first }, { it.second })
            .forEach { (date, points) ->
                val n = points.sum().toLong()
                out += SentItem(date, Metric.ROUTES, points.size, n, "${count(points.size, "route")}, ${num(n)} GPS points")
            }
        return out.sortedWith(compareBy({ it.date }, { it.metric.ordinal }))
    }

    /** Joins items for the same day and metric, for example two activities on one day. */
    fun merge(items: List<SentItem>): List<SentItem> =
        items.groupBy { it.date to it.metric }.map { (_, same) ->
            if (same.size == 1) same[0]
            else same[0].copy(
                records = same.sumOf { it.records },
                amount = same.sumOf { it.amount },
                detail = same.joinToString("; ") { it.detail },
            )
        }.sortedWith(compareBy({ it.date }, { it.metric.ordinal }))

    private fun item(metric: Metric, date: LocalDate, rs: List<Record>, zone: ZoneId): SentItem = when (metric) {
        Metric.STEPS -> {
            val steps = rs.filterIsInstance<StepsRecord>().sumOf { it.count }
            SentItem(date, metric, rs.size, steps, "${num(steps)} steps, ${span(rs, zone)}")
        }
        Metric.FLOORS -> {
            val floors = rs.filterIsInstance<FloorsClimbedRecord>().sumOf { it.floors }.roundToLong()
            SentItem(date, metric, rs.size, floors, "${count(floors, "floor")}, ${span(rs, zone)}")
        }
        Metric.HEART_RATE -> {
            val bpm = rs.filterIsInstance<HeartRateRecord>().flatMap { r -> r.samples.map { it.beatsPerMinute } }
            val range = if (bpm.isEmpty()) "" else ", ${bpm.min()}–${bpm.max()} bpm"
            SentItem(date, metric, rs.size, bpm.size.toLong(), "${count(bpm.size, "reading")}$range")
        }
        Metric.RESTING_HEART_RATE -> {
            val bpm = rs.filterIsInstance<RestingHeartRateRecord>().lastOrNull()?.beatsPerMinute ?: 0L
            SentItem(date, metric, rs.size, bpm, "$bpm bpm")
        }
        Metric.ACTIVITIES -> {
            val sessions = rs.filterIsInstance<ExerciseSessionRecord>()
            val km = rs.filterIsInstance<DistanceRecord>().sumOf { it.distance.inKilometers }
            val what = sessions.joinToString("; ") { s ->
                val title = s.title ?: "Activity"
                "$title at ${hhmm.format(s.startTime.atZone(zone))}, ${minutes(s.startTime, s.endTime)} min"
            }.ifEmpty { "Activity data" }
            val dist = if (km > 0) String.format(Locale.US, ", %.2f km", km) else ""
            SentItem(date, metric, rs.size, sessions.size.toLong(), what + dist)
        }
        // Routes are counted from the sessions above; no record type of their own.
        Metric.ROUTES -> SentItem(date, metric, rs.size, 0, "")
    }

    /**
     * Start and end of a record. Health Connect keeps its own interval/instant interfaces
     * internal, so this lists the types the app writes.
     */
    private fun times(r: Record): Pair<Instant, Instant>? = when (r) {
        is StepsRecord -> r.startTime to r.endTime
        is FloorsClimbedRecord -> r.startTime to r.endTime
        is HeartRateRecord -> r.startTime to r.endTime
        is RestingHeartRateRecord -> r.time to r.time
        is ExerciseSessionRecord -> r.startTime to r.endTime
        is DistanceRecord -> r.startTime to r.endTime
        is TotalCaloriesBurnedRecord -> r.startTime to r.endTime
        is ElevationGainedRecord -> r.startTime to r.endTime
        is SpeedRecord -> r.startTime to r.endTime
        else -> null
    }

    private fun dateOf(r: Record, zone: ZoneId): LocalDate? = times(r)?.first?.atZone(zone)?.toLocalDate()

    /** "09:00–09:15": earliest start to latest end. */
    private fun span(rs: List<Record>, zone: ZoneId): String {
        val iv = rs.mapNotNull { times(it) }
        if (iv.isEmpty()) return ""
        val start = iv.minOf { it.first }.atZone(zone)
        val end = iv.maxOf { it.second }.atZone(zone)
        // A window that ends at midnight reads better as 24:00 than as 00:00.
        val endText = if (end.toLocalDate() != start.toLocalDate() && end.toLocalTime().toSecondOfDay() == 0) "24:00" else hhmm.format(end)
        return "${hhmm.format(start)}–$endText"
    }

    private fun minutes(a: Instant, b: Instant) = Duration.between(a, b).toMinutes()

    private fun num(n: Long) = String.format(Locale.US, "%,d", n)

    private fun count(n: Number, noun: String) = "${num(n.toLong())} $noun${if (n.toLong() == 1L) "" else "s"}"
}
