package io.github.unahealthsync.sync

import android.content.Context
import androidx.core.content.edit
import io.github.unahealthsync.activity.ActivitySync
import io.github.unahealthsync.health.Metric
import java.time.Instant
import java.time.LocalDate

/** Small persisted state: chosen watch, chosen metrics, last result, and days already fully synced. */
class SyncPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("una_sync", Context.MODE_PRIVATE)

    var deviceAddress: String?
        get() = prefs.getString(KEY_DEVICE, null)
        set(value) = prefs.edit { putString(KEY_DEVICE, value) }

    /** The metrics the user wants sent to Health Connect. All of them until they choose. */
    var chosenMetrics: Set<Metric>
        get() = prefs.getStringSet(KEY_METRICS, null)
            ?.mapNotNull { name -> Metric.entries.firstOrNull { it.name == name } }?.toSet()
            ?: Metric.entries.toSet()
        set(value) = prefs.edit { putStringSet(KEY_METRICS, value.map { it.name }.toSet()) }

    var lastSyncAtMillis: Long
        get() = prefs.getLong(KEY_LAST_AT, 0L)
        set(value) = prefs.edit { putLong(KEY_LAST_AT, value) }

    var lastSyncMessage: String
        get() = prefs.getString(KEY_LAST_MSG, "Not synced yet") ?: ""
        set(value) = prefs.edit { putString(KEY_LAST_MSG, value) }

    var lastSyncOk: Boolean
        get() = prefs.getBoolean(KEY_LAST_OK, false)
        set(value) = prefs.edit { putBoolean(KEY_LAST_OK, value) }

    /**
     * Past days that were synced after they ended. Their values can no longer change on the
     * watch, so later syncs skip them.
     */
    fun finalizedDays(): Set<LocalDate> =
        prefs.getStringSet(KEY_FINAL, emptySet()).orEmpty().mapNotNull { runCatching { LocalDate.parse(it) }.getOrNull() }.toSet()

    fun markFinalized(days: Collection<LocalDate>, keepAfter: LocalDate) {
        val merged = (finalizedDays() + days).filter { it.isAfter(keepAfter) }.map { it.toString() }.toSet()
        prefs.edit { putStringSet(KEY_FINAL, merged) }
    }

    /** Forget per-watch progress, for example after switching to a different watch. */
    fun clearFinalized() = prefs.edit {
        remove(KEY_FINAL).remove(KEY_LEDGER).remove(KEY_ACT_DONE).remove(KEY_ACT_BAD)
    }

    /** Activity files already imported (by [io.github.unahealthsync.activity.ActivityFile.key]). */
    fun syncedActivities(): Set<String> = prefs.getStringSet(KEY_ACT_DONE, emptySet()).orEmpty()

    /** Activity files that never decoded; not retried. */
    fun badActivities(): Set<String> = prefs.getStringSet(KEY_ACT_BAD, emptySet()).orEmpty()

    fun addSyncedActivity(key: String) = addTo(KEY_ACT_DONE, key)

    fun addBadActivity(key: String) = addTo(KEY_ACT_BAD, key)

    /** Drops entries for activities older than [cutoff]; those files are never looked at again anyway. */
    fun pruneActivities(cutoff: LocalDate) = prefs.edit {
        for (k in listOf(KEY_ACT_DONE, KEY_ACT_BAD)) {
            val kept = prefs.getStringSet(k, emptySet()).orEmpty().filter { key ->
                val started = ActivitySync.startTimeFromName(key)
                started == null || !started.toLocalDate().isBefore(cutoff)
            }.toSet()
            putStringSet(k, kept)
        }
    }

    private fun addTo(setKey: String, value: String) {
        // Copy: the set returned by getStringSet must not be modified.
        val updated = prefs.getStringSet(setKey, emptySet()).orEmpty().toMutableSet().apply { add(value) }
        prefs.edit { putStringSet(setKey, updated) }
    }

    /** Totals and time of the last sync, used to split the day into intervals. */
    var ledger: Ledger?
        get() = prefs.getString(KEY_LEDGER, null)?.let { raw ->
            runCatching {
                val (date, since, steps, floors) = raw.split('|')
                Ledger(LocalDate.parse(date), Instant.ofEpochMilli(since.toLong()), steps.toLong(), floors.toLong())
            }.getOrNull()
        }
        set(value) = prefs.edit {
            if (value == null) remove(KEY_LEDGER)
            else putString(KEY_LEDGER, "${value.date}|${value.since.toEpochMilli()}|${value.steps}|${value.floors}")
        }

    private companion object {
        const val KEY_DEVICE = "device_address"
        const val KEY_METRICS = "metrics_chosen"
        const val KEY_LAST_AT = "last_sync_at"
        const val KEY_LAST_MSG = "last_sync_msg"
        const val KEY_LAST_OK = "last_sync_ok"
        const val KEY_FINAL = "finalized_days"
        const val KEY_LEDGER = "interval_ledger"
        const val KEY_ACT_DONE = "activities_synced"
        const val KEY_ACT_BAD = "activities_bad"
    }
}
