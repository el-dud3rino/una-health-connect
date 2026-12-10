package io.github.unahealthsync.activity

import android.content.Context
import android.util.Log
import androidx.health.connect.client.records.Record
import io.github.unahealthsync.ble.UnaBleClient
import io.github.unahealthsync.health.HealthConnectGateway
import io.github.unahealthsync.health.Metric
import io.github.unahealthsync.sync.SyncPrefs
import java.io.IOException
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val TAG = "UnaActivity"

/** Upper bound per sync so a big first backfill can't run past WorkManager's time limit. */
private const val MAX_FILES_PER_SYNC = 20

/** A file that won't decode this soon after it started is probably still being recorded. */
private val RECORDING_GRACE: Duration = Duration.ofHours(12)

data class ActivitySyncResult(val imported: Int, val pending: Int, val failed: Int, val note: String? = null)

/** An activity file on the watch. */
data class ActivityFile(val app: String, val path: String, val name: String, val started: LocalDateTime?) {
    /** Unique and stable: the app folder plus the file name, which holds the start time. */
    val key: String get() = "$app-${name.removeSuffix(".fit").removeSuffix(".FIT")}"
}

/**
 * Finds activity files on the watch, downloads the new ones over the File Transfer Service,
 * and writes them to Health Connect.
 *
 * The UNA apps save activities as /Apps/<App>/Activity/YYYYMM/activity_YYYYMMDDTHHMMSS.fit
 * (local start time in the name). Imported files are remembered so each is downloaded once.
 */
class ActivitySync(
    private val context: Context,
    private val prefs: SyncPrefs,
    private val zone: ZoneId,
    /** What to write. The caller runs this only when [Metric.ACTIVITIES] is in it. */
    private val metrics: Set<Metric> = Metric.entries.toSet(),
    /** Called with the records of each activity once they are written. */
    private val onWritten: (List<Record>) -> Unit = {},
) {

    suspend fun run(watch: UnaBleClient, now: LocalDateTime, cutoff: LocalDate): ActivitySyncResult {
        if (!watch.supportsFileTransfer) {
            return ActivitySyncResult(0, 0, 0, "watch has no file transfer service")
        }
        val done = prefs.syncedActivities()
        val bad = prefs.badActivities()
        val (found, skippedApps) = findActivityFiles(watch, cutoff)
        val todo = found
            .filter { it.key !in done && it.key !in bad }
            .sortedBy { it.started }
        Log.d(TAG, "${todo.size} new activity file(s)")

        val mapper = ActivityMapper(zone)
        var imported = 0
        var pending = 0
        var failed = 0
        for (file in todo.take(MAX_FILES_PER_SYNC)) {
            val bytes = watch.readFile(file.path)
            val parsed = try {
                FitActivityParser.parse(bytes)
            } catch (e: FitParseException) {
                val recent = file.started == null || Duration.between(file.started, now) < RECORDING_GRACE
                if (recent) {
                    Log.d(TAG, "${file.path}: not readable yet (${e.message}), will retry")
                    pending++
                } else {
                    Log.w(TAG, "${file.path}: giving up (${e.message})")
                    prefs.addBadActivity(file.key)
                    failed++
                }
                continue
            }
            val records = mapper.records(file.key, parsed, includeRoute = Metric.ROUTES in metrics)
            val wanted = Metric.filter(records, metrics)
            HealthConnectGateway.upsert(context, wanted)
            onWritten(wanted)
            prefs.addSyncedActivity(file.key)
            imported++
            Log.d(TAG, "${file.path}: ${parsed.sport} ${parsed.start}..${parsed.end}, ${parsed.samples.size} samples")
        }
        pending += (todo.size - MAX_FILES_PER_SYNC).coerceAtLeast(0)
        prefs.pruneActivities(cutoff)
        val note = if (skippedApps.isEmpty()) null else "couldn't list ${skippedApps.joinToString()}"
        return ActivitySyncResult(imported, pending, failed, note)
    }

    /**
     * Activity files on the watch, and the apps whose folders couldn't be listed. One app
     * that can't be listed doesn't stop the others; its files are looked for again next sync.
     */
    private suspend fun findActivityFiles(watch: UnaBleClient, cutoff: LocalDate): Pair<List<ActivityFile>, List<String>> {
        val out = mutableListOf<ActivityFile>()
        val skipped = mutableListOf<String>()
        for (app in watch.listDir("/Apps").filter { it.isDirectory }) {
            val before = out.size
            try {
                walk(watch, app.name, "/Apps/${app.name}/Activity", depth = 0, cutoff, out)
            } catch (e: IOException) {
                Log.w(TAG, "Skipping ${app.name}: ${e.message}")
                while (out.size > before) out.removeAt(out.size - 1)
                skipped += app.name
            }
        }
        return out to skipped
    }

    /** Walks the Activity folder (month folders, or year/month), skipping folders older than [cutoff]. */
    private suspend fun walk(watch: UnaBleClient, app: String, dir: String, depth: Int, cutoff: LocalDate, out: MutableList<ActivityFile>) {
        for (e in watch.listDir(dir)) {
            val path = "$dir/${e.name}"
            if (e.isDirectory) {
                if (depth < 2 && folderMayBeRecent(e.name, cutoff)) walk(watch, app, path, depth + 1, cutoff, out)
            } else if (e.name.endsWith(".fit", ignoreCase = true)) {
                val started = startTimeFromName(e.name)
                if (started == null || !started.toLocalDate().isBefore(cutoff)) {
                    out += ActivityFile(app, path, e.name, started)
                }
            }
        }
    }

    companion object {
        private val NAME_TIME = Regex("""(\d{8}T\d{6})""")
        private val NAME_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

        /** "activity_20261208T071530.fit" → 2026-12-08T07:15:30 (local time). */
        fun startTimeFromName(name: String): LocalDateTime? =
            NAME_TIME.find(name)?.let { runCatching { LocalDateTime.parse(it.value, NAME_FORMAT) }.getOrNull() }

        /** "202612" (YYYYMM) or "2026" (YYYY) folders older than the cutoff can be skipped. */
        fun folderMayBeRecent(name: String, cutoff: LocalDate): Boolean = when {
            name.length == 6 && name.all(Char::isDigit) -> name >= "%04d%02d".format(cutoff.year, cutoff.monthValue)
            name.length == 4 && name.all(Char::isDigit) -> name.toInt() >= cutoff.year
            else -> true
        }
    }
}
