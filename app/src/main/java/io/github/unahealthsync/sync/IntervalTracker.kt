package io.github.unahealthsync.sync

import io.github.unahealthsync.ble.DailyHealth
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The watch only reports running totals for the current day. Each sync reads that total;
 * the difference from the previous sync is what happened in between. The [Ledger] remembers
 * the totals and time of the last sync so the next one can work out that difference.
 */
data class Ledger(
    val date: LocalDate,
    /** Start of the next interval: the time of the last sync, or midnight. */
    val since: Instant,
    val steps: Long,
    val floors: Long,
)

/** Steps and floors counted between [start] and [end] on [date]. */
data class Interval(
    val date: LocalDate,
    val start: Instant,
    val end: Instant,
    val steps: Long,
    val floors: Long,
)

object IntervalTracker {

    /**
     * Moves today's ledger forward to [now] using the watch's current totals.
     *
     * @return the interval since the last sync (null if nothing was counted), and the new ledger.
     *         The ledger moves to [now] even when nothing was counted, so a quiet period is kept
     *         as zero instead of being blended into the next active one.
     */
    fun advance(ledger: Ledger?, today: LocalDate, now: Instant, zone: ZoneId, totals: DailyHealth): Pair<Interval?, Ledger> {
        val base = ledger?.takeIf { it.date == today }
            ?: Ledger(today, today.atStartOfDay(zone).toInstant(), 0, 0)
        val next = Ledger(today, maxOf(now, base.since), totals.steps, totals.floors)
        return interval(base, now, totals) to next
    }

    /**
     * Closes a ledger day that has ended. Uses that day's final totals, so the steps between
     * the last sync and midnight are kept.
     */
    fun closeDay(ledger: Ledger, finalTotals: DailyHealth, zone: ZoneId): Interval? =
        interval(ledger, ledger.date.plusDays(1).atStartOfDay(zone).toInstant(), finalTotals)

    private fun interval(base: Ledger, end: Instant, totals: DailyHealth): Interval? {
        if (!end.isAfter(base.since)) return null
        // A total below the last one means the watch's counter was reset. Count nothing for
        // this window and start again from the new value.
        val steps = (totals.steps - base.steps).coerceAtLeast(0)
        val floors = (totals.floors - base.floors).coerceAtLeast(0)
        if (steps == 0L && floors == 0L) return null
        return Interval(base.date, base.since, end, steps, floors)
    }
}
