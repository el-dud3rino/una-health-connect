package io.github.unahealthsync.history

import android.content.Context
import io.github.unahealthsync.health.Metric
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/** One sync run: when, whether it worked, its message, and what it wrote. */
data class SyncLogEntry(
    val at: Instant,
    val ok: Boolean,
    val message: String,
    val sent: List<SentItem>,
)

/**
 * The record of what was sent to Health Connect, kept on the phone for [KEEP].
 *
 * One line per sync, appended, so a sync every 15 minutes doesn't rewrite the whole file.
 * Entries older than [KEEP] are dropped when the oldest one has expired.
 */
class SyncLog(private val file: File) {

    constructor(context: Context) : this(File(context.applicationContext.filesDir, FILE_NAME))

    @Synchronized
    fun append(entry: SyncLogEntry) {
        file.parentFile?.mkdirs()
        file.appendText(encode(entry) + "\n")
        prune(entry.at.minus(KEEP))
    }

    /** Newest first. Lines that don't decode (a crash mid-write) are skipped. */
    @Synchronized
    fun entries(): List<SyncLogEntry> =
        if (!file.exists()) emptyList()
        else file.readLines().mapNotNull { decode(it) }.sortedByDescending { it.at }

    @Synchronized
    fun clear() {
        file.delete()
    }

    private fun prune(cutoff: Instant) {
        val oldest = file.bufferedReader().use { it.readLine() }?.let { decode(it) } ?: return
        if (!oldest.at.isBefore(cutoff)) return
        val kept = file.readLines().filter { line -> decode(line)?.let { !it.at.isBefore(cutoff) } ?: false }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(kept.joinToString("") { it + "\n" })
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    companion object {
        const val FILE_NAME = "sync_history.log"
        val KEEP: Duration = Duration.ofDays(30)

        // Line: at <TAB> ok <TAB> message <TAB> items, items split by RS and fields by US.
        private const val TAB = '\t'
        private const val RS = '\u001e'
        private const val US = '\u001f'

        private fun clean(s: String) = s.map { if (it == TAB || it == RS || it == US || it == '\n' || it == '\r') ' ' else it }.joinToString("")

        fun encode(e: SyncLogEntry): String = listOf(
            e.at.toEpochMilli().toString(),
            if (e.ok) "1" else "0",
            clean(e.message),
            e.sent.joinToString(RS.toString()) { i ->
                listOf(i.date.toString(), i.metric.name, i.records.toString(), i.amount.toString(), clean(i.detail)).joinToString(US.toString())
            },
        ).joinToString(TAB.toString())

        fun decode(line: String): SyncLogEntry? = runCatching {
            val f = line.split(TAB)
            if (f.size != 4) return null
            val items = if (f[3].isEmpty()) emptyList() else f[3].split(RS).mapNotNull { raw ->
                val p = raw.split(US)
                // A metric a later version removed: drop the item, keep the entry.
                val metric = Metric.entries.firstOrNull { it.name == p.getOrNull(1) } ?: return@mapNotNull null
                SentItem(LocalDate.parse(p[0]), metric, p[2].toInt(), p[3].toLong(), p.getOrElse(4) { "" })
            }
            SyncLogEntry(Instant.ofEpochMilli(f[0].toLong()), f[1] == "1", f[2], items)
        }.getOrNull()
    }
}
