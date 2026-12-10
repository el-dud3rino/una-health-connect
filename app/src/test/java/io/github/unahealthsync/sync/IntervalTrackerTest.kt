package io.github.unahealthsync.sync

import io.github.unahealthsync.ble.DailyHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class IntervalTrackerTest {
    private val zone = ZoneId.of("America/Chicago")
    private val today = LocalDate.of(2026, 12, 8)
    private val midnight = today.atStartOfDay(zone).toInstant()
    private fun at(h: Int, m: Int): Instant = today.atTime(h, m).atZone(zone).toInstant()
    private fun totals(steps: Long, floors: Long = 0) = DailyHealth(steps, floors, 0, 0, 0)

    @Test
    fun firstSyncOfDayStartsAtMidnight() {
        val (iv, ledger) = IntervalTracker.advance(null, today, at(9, 0), zone, totals(1200, 2))
        assertEquals(Interval(today, midnight, at(9, 0), 1200, 2), iv)
        assertEquals(Ledger(today, at(9, 0), 1200, 2), ledger)
    }

    @Test
    fun laterSyncRecordsOnlyTheDifference() {
        val prev = Ledger(today, at(9, 0), 1200, 2)
        val (iv, ledger) = IntervalTracker.advance(prev, today, at(9, 15), zone, totals(1650, 3))
        assertEquals(Interval(today, at(9, 0), at(9, 15), 450, 1), iv)
        assertEquals(Ledger(today, at(9, 15), 1650, 3), ledger)
    }

    @Test
    fun quietPeriodMovesLedgerForward() {
        val prev = Ledger(today, at(9, 0), 1200, 2)
        val (iv, ledger) = IntervalTracker.advance(prev, today, at(9, 15), zone, totals(1200, 2))
        assertNull(iv)
        // The next steps belong to 9:15 onward, not spread back to 9:00.
        assertEquals(at(9, 15), ledger.since)
    }

    @Test
    fun yesterdaysLedgerIsIgnoredForToday() {
        val yesterday = Ledger(today.minusDays(1), at(0, 0).minusSeconds(3600), 9000, 5)
        val (iv, ledger) = IntervalTracker.advance(yesterday, today, at(7, 0), zone, totals(300))
        assertEquals(Interval(today, midnight, at(7, 0), 300, 0), iv)
        assertEquals(today, ledger.date)
    }

    @Test
    fun counterResetCountsNothingAndRebases() {
        val prev = Ledger(today, at(9, 0), 5000, 4)
        val (iv, ledger) = IntervalTracker.advance(prev, today, at(9, 15), zone, totals(100, 0))
        assertNull(iv)
        assertEquals(Ledger(today, at(9, 15), 100, 0), ledger)

        // The next sync counts from the new value.
        val (next, _) = IntervalTracker.advance(ledger, today, at(9, 30), zone, totals(250, 0))
        assertEquals(150L, next!!.steps)
    }

    @Test
    fun closeDayAddsStepsBetweenLastSyncAndMidnight() {
        val lastSync = at(23, 40)
        val ledger = Ledger(today, lastSync, 9000, 5)
        val iv = IntervalTracker.closeDay(ledger, totals(9120, 5), zone)
        assertEquals(Interval(today, lastSync, today.plusDays(1).atStartOfDay(zone).toInstant(), 120, 0), iv)
    }

    @Test
    fun closeDayWithNoChangeIsNull() {
        assertNull(IntervalTracker.closeDay(Ledger(today, at(23, 40), 9000, 5), totals(9000, 5), zone))
    }

    @Test
    fun intervalsAddUpToTheDailyTotal() {
        var ledger: Ledger? = null
        var sum = 0L
        listOf(at(8, 0) to 500L, at(8, 15) to 900L, at(8, 30) to 900L, at(12, 0) to 4000L).forEach { (t, total) ->
            val (iv, next) = IntervalTracker.advance(ledger, today, t, zone, totals(total))
            sum += iv?.steps ?: 0
            ledger = next
        }
        sum += IntervalTracker.closeDay(ledger!!, totals(6100), zone)?.steps ?: 0
        assertEquals(6100L, sum)
    }
}
