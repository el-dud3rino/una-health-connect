package io.github.unahealthsync.history

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.unahealthsync.health.Metric
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** What was sent to Health Connect, by day of data, by metric, or by sync run. */
class HistoryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { HistoryScreen(onBack = { finish() }) }
            }
        }
    }
}

private enum class View(val label: String) { BY_DATE("By date"), BY_CATEGORY("By category"), RUNS("Sync runs") }

/** One metric's data for one day, as one sync sent it. */
private data class Sent(val at: Instant, val item: SentItem)

private val dayFormat = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy")
private val timeFormat = DateTimeFormatter.ofPattern("HH:mm")
private val stampFormat = DateTimeFormatter.ofPattern("MMM d, HH:mm")

@Composable
private fun HistoryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val log = remember { SyncLog(context) }
    var version by remember { mutableStateOf(0) }
    val entries = remember(version) { log.entries() }
    val sent = remember(entries) { entries.flatMap { e -> e.sent.map { Sent(e.at, it) } } }
    val zone = remember { ZoneId.systemDefault() }

    var view by rememberSaveable { mutableStateOf(View.BY_DATE) }
    var metric by rememberSaveable { mutableStateOf(Metric.STEPS) }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Back") }
            Text("Sync history", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(enabled = entries.isNotEmpty(), onClick = { log.clear(); version++ }) { Text("Clear") }
        }
        Text(
            "What this app sent to Health Connect over the last ${SyncLog.KEEP.toDays()} days. " +
                "Heart rate and resting heart rate are re-sent on every sync, replacing the earlier copy.",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            View.entries.forEach { v -> FilterChip(selected = view == v, onClick = { view = v }, label = { Text(v.label) }) }
        }
        if (view == View.BY_CATEGORY) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Metric.entries.forEach { m -> FilterChip(selected = metric == m, onClick = { metric = m }, label = { Text(m.label) }) }
            }
        }

        if (entries.isEmpty()) {
            Text("Nothing yet. Each sync adds an entry here.", Modifier.padding(top = 16.dp))
            return@Column
        }
        when (view) {
            View.BY_DATE -> ByDate(sent, zone)
            View.BY_CATEGORY -> ByCategory(sent.filter { it.item.metric == metric }, zone)
            View.RUNS -> Runs(entries, zone)
        }
    }
}

@Composable
private fun ByDate(sent: List<Sent>, zone: ZoneId) {
    val days = remember(sent) { sent.groupBy { it.item.date }.toSortedMap(compareByDescending { it }) }
    if (days.isEmpty()) {
        Text("No data has been sent yet.", Modifier.padding(top = 16.dp))
        return
    }
    var open by remember { mutableStateOf<LocalDate?>(null) }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(days.entries.toList(), key = { it.key.toString() }) { (date, list) ->
            Card(Modifier.fillMaxWidth().clickable { open = if (open == date) null else date }) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(dayFormat.format(date), style = MaterialTheme.typography.titleMedium)
                    list.groupBy { it.item.metric }.toSortedMap(compareBy { it.ordinal }).forEach { (m, xs) ->
                        Text("${m.label}: ${dayTotal(m, xs)}", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (open == date) {
                        Text("Each sync", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                        list.sortedByDescending { it.at }.forEach { s ->
                            Text(
                                "${timeFormat.format(s.at.atZone(zone))}  ${s.item.metric.label}: ${s.item.detail}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    } else {
                        Text("Tap to see each sync", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

/**
 * One line for a metric on a day. Steps, floors and activities add up over the syncs;
 * heart rate is re-sent each time, so the latest sync says what Health Connect now has.
 */
private fun dayTotal(m: Metric, xs: List<Sent>): String {
    val syncs = xs.map { it.at }.distinct().size
    val records = xs.sumOf { it.item.records }
    val inSyncs = "in ${plural(syncs, "sync")}"
    return when (m) {
        Metric.STEPS -> "${"%,d".format(xs.sumOf { it.item.amount })} steps $inSyncs"
        Metric.FLOORS -> "${plural(xs.sumOf { it.item.amount }, "floor")} $inSyncs"
        Metric.ACTIVITIES -> "${plural(xs.sumOf { it.item.amount }, "activity", "activities")}, ${plural(records, "record")}"
        Metric.ROUTES -> "${"%,d".format(xs.sumOf { it.item.amount })} GPS points"
        Metric.HEART_RATE, Metric.RESTING_HEART_RATE -> "${xs.maxBy { it.at }.item.detail} (latest of ${plural(syncs, "sync")})"
    }
}

@Composable
private fun ByCategory(sent: List<Sent>, zone: ZoneId) {
    if (sent.isEmpty()) {
        Text("Nothing sent in this category.", Modifier.padding(top = 16.dp))
        return
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(sent.sortedByDescending { it.at }) { s ->
            Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                Text(
                    "Sent ${stampFormat.format(s.at.atZone(zone))}, data for ${dayFormat.format(s.item.date)}",
                    style = MaterialTheme.typography.labelMedium,
                )
                Text("${s.item.detail} (${plural(s.item.records, "record")})", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun Runs(entries: List<SyncLogEntry>, zone: ZoneId) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(entries) { e ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "${stampFormat.format(e.at.atZone(zone))}  ${if (e.ok) "OK" else "Failed"}",
                        style = MaterialTheme.typography.titleSmall,
                        color = if (e.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                    )
                    Text(e.message, style = MaterialTheme.typography.bodySmall)
                    e.sent.forEach { i ->
                        Text("${i.date}  ${i.metric.label}: ${i.detail}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

private fun plural(n: Number, one: String, many: String = one + "s") =
    "${"%,d".format(n.toLong())} ${if (n.toLong() == 1L) one else many}"
