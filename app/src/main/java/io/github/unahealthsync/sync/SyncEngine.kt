package io.github.unahealthsync.sync

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.health.connect.client.records.Record
import io.github.unahealthsync.activity.ActivitySync
import io.github.unahealthsync.ble.UnaBleClient
import io.github.unahealthsync.ble.bondedDevices
import io.github.unahealthsync.ble.looksLikeUna
import io.github.unahealthsync.health.HealthConnectGateway
import io.github.unahealthsync.health.Metric
import io.github.unahealthsync.history.SentItem
import io.github.unahealthsync.history.SentSummary
import io.github.unahealthsync.history.SyncLog
import io.github.unahealthsync.history.SyncLogEntry
import io.github.unahealthsync.health.RecordMapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

private const val TAG = "UnaSync"

/** How far back to look. Days already synced in full are skipped, so this is cheap after the first run. */
const val BACKFILL_DAYS = 30L

data class SyncResult(val ok: Boolean, val message: String)

/**
 * One sync pass: connect to the watch, read every day that isn't final yet, and write it
 * to Health Connect.
 */
class SyncEngine(
    context: Context,
    private val clock: Clock = Clock.systemDefaultZone(),
) {
    private val context = context.applicationContext
    private val prefs = SyncPrefs(this.context)

    suspend fun sync(): SyncResult = lock.withLock {
        // What was actually written, for the history. Filled as each write succeeds, so a
        // sync that fails partway still records what it sent before failing.
        val sent = mutableListOf<SentItem>()
        val result = try {
            runSync(sent)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Sync failed", t)
            SyncResult(false, "Sync failed: ${t.message ?: t.javaClass.simpleName}")
        }
        prefs.lastSyncAtMillis = clock.millis()
        prefs.lastSyncMessage = result.message
        prefs.lastSyncOk = result.ok
        runCatching {
            SyncLog(context).append(SyncLogEntry(clock.instant(), result.ok, result.message, SentSummary.merge(sent)))
        }.onFailure { Log.w(TAG, "Could not write sync history", it) }
        result
    }

    @SuppressLint("MissingPermission")
    private suspend fun runSync(sent: MutableList<SentItem>): SyncResult {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return SyncResult(false, "Bluetooth permission not granted")
        }
        if (!HealthConnectGateway.isAvailable(context)) {
            return SyncResult(false, "Health Connect is not available on this phone")
        }
        // Only what the user chose, and only what Health Connect lets us write.
        val chosen = prefs.chosenMetrics
        val metrics = Metric.effective(chosen, HealthConnectGateway.grantedPermissions(context))
        if (metrics.isEmpty()) {
            return SyncResult(
                false,
                if (chosen.isEmpty()) "Nothing to sync: every metric is turned off"
                else "Missing Health Connect permissions for every chosen metric",
            )
        }
        val notAllowed = chosen - metrics
        val device = resolveDevice() ?: return SyncResult(false, "No paired UNA watch found. Pair it in Bluetooth settings, then choose it here.")

        val zone: ZoneId = clock.zone
        val now: Instant = clock.instant()
        val nowLocal = ZonedDateTime.ofInstant(now, zone)
        val today = nowLocal.toLocalDate()
        val finalized = prefs.finalizedDays()
        val days = (BACKFILL_DAYS downTo 0)
            .map { today.minusDays(it) }
            .filter { it == today || it !in finalized }

        val mapper = RecordMapper(zone)
        val version = now.toEpochMilli()
        val newlyFinal = mutableListOf<LocalDate>()
        var todaySteps = 0L
        var recordCount = 0
        val oldLedger = prefs.ledger
        var newLedger = oldLedger
        var activitySummary = ""

        UnaBleClient.connect(context, device).use { watch ->
            for (date in days) {
                val health = watch.getDailyHealth(date)
                val records = mutableListOf<Record>()

                // Steps and floors: today, and the day the ledger was tracking, are split into
                // sync-to-sync intervals. Any other day (backfill, days the phone missed
                // completely) only has its final total, so it gets one whole-day record.
                val intervalDay = date == today || date == oldLedger?.date
                if (date == today) {
                    val (interval, ledger) = IntervalTracker.advance(oldLedger, today, now, zone, health)
                    interval?.let { records += mapper.intervalRecords(it, version) }
                    newLedger = ledger
                } else if (oldLedger != null && date == oldLedger.date) {
                    IntervalTracker.closeDay(oldLedger, health, zone)?.let { records += mapper.intervalRecords(it, version) }
                }
                if (intervalDay && (Metric.STEPS in metrics || Metric.FLOORS in metrics)) {
                    HealthConnectGateway.deleteDailyTotals(context, mapper.dailyTotalIds(date))
                }

                if (!health.isEmpty || date == today) {
                    records += mapper.dailyRecords(date, health, now, version, includeTotals = !intervalDay)
                    // 24 BLE reads a day: skip them when heart rate isn't wanted.
                    val lastHour = if (Metric.HEART_RATE !in metrics) -1 else if (date == today) nowLocal.hour else 23
                    for (hour in 0..lastHour) {
                        val perMinute = watch.getHourlyHeartRate(date, hour)
                        mapper.hourlyHeartRate(date, hour, perMinute, now, version)?.let { records += it }
                    }
                }

                // Write each day as soon as it's read, so a dropped connection keeps earlier days.
                val wanted = Metric.filter(records, metrics)
                HealthConnectGateway.upsert(context, wanted)
                sent += SentSummary.summarize(wanted, zone)
                recordCount += wanted.size
                if (date == today) todaySteps = health.steps else newlyFinal += date
                Log.d(TAG, "$date: steps=${health.steps} floors=${health.floors} rhr=${health.restingHeartRate} -> ${wanted.size} records")
            }

            // Saved only after every daily write succeeded. If a sync fails partway, the next one
            // starts from the same ledger; interval IDs are keyed by start time, so it replaces
            // rather than duplicates what was already written.
            prefs.ledger = newLedger
            prefs.markFinalized(newlyFinal, keepAfter = today.minusDays(BACKFILL_DAYS + 1))

            // Activities use the file transfer service over the same connection. A failure here
            // doesn't undo the daily data above; unfinished files are retried next sync.
            // Files are only marked imported when they are written, so turning Activities on
            // later still picks up the last BACKFILL_DAYS of them.
            activitySummary = if (Metric.ACTIVITIES !in metrics) "" else try {
                val r = ActivitySync(context, prefs, zone, metrics) { sent += SentSummary.summarize(it, zone) }.run(watch, nowLocal.toLocalDateTime(), today.minusDays(BACKFILL_DAYS))
                buildString {
                    append("Activities: ${r.imported} new")
                    if (r.pending > 0) append(", ${r.pending} waiting")
                    if (r.failed > 0) append(", ${r.failed} unreadable")
                    r.note?.let { append(" ($it)") }
                    append('.')
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Activity sync failed", t)
                "Activities failed: ${t.message ?: t.javaClass.simpleName}"
            }
        }

        val steps = if (Metric.STEPS in metrics) " Today: $todaySteps steps." else ""
        val skipped = if (notAllowed.isEmpty()) "" else
            " Not allowed in Health Connect, skipped: ${notAllowed.sortedBy { it.ordinal }.joinToString { it.label }}."
        return SyncResult(true, "Synced ${days.size} day(s), $recordCount record(s).$steps $activitySummary$skipped".trim())
    }

    @SuppressLint("MissingPermission")
    private fun resolveDevice(): BluetoothDevice? {
        val bonded = bondedDevices(context)
        prefs.deviceAddress?.let { addr -> bonded.firstOrNull { it.address == addr }?.let { return it } }
        // No choice saved yet: pick the paired UNA watch if there is exactly one.
        val candidates = bonded.filter { looksLikeUna(it) }
        return candidates.singleOrNull()?.also { prefs.deviceAddress = it.address }
    }

    private companion object {
        /** The worker and the "Sync now" button must not open two BLE sessions at once. */
        val lock = Mutex()
    }
}
