package io.github.unahealthsync

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.unahealthsync.ble.bondedDevices
import io.github.unahealthsync.health.HealthConnectGateway
import io.github.unahealthsync.health.Metric
import io.github.unahealthsync.history.HistoryActivity
import io.github.unahealthsync.sync.SyncEngine
import io.github.unahealthsync.sync.SyncPrefs
import io.github.unahealthsync.sync.SyncWorker
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SyncWorker.schedule(this)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { MainScreen() }
            }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun MainScreen() {
    val context = LocalContext.current
    val prefs = remember { SyncPrefs(context) }
    val scope = rememberCoroutineScope()

    // Bumped whenever something outside Compose may have changed (permissions, sync result).
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        refresh++
        onPauseOrDispose { }
    }

    val hcStatus = remember(refresh) { HealthConnectGateway.sdkStatus(context) }
    var granted by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(refresh, hcStatus) {
        if (hcStatus == HealthConnectClient.SDK_AVAILABLE) {
            granted = HealthConnectGateway.grantedPermissions(context)
        }
    }
    var chosen by remember { mutableStateOf(prefs.chosenMetrics) }
    val missingHc = Metric.missingPermissions(chosen, granted)
    val btGranted = remember(refresh) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }
    val devices = remember(refresh, btGranted) { if (btGranted) bondedDevices(context) else emptyList() }
    var selected by remember(refresh) { mutableStateOf(prefs.deviceAddress) }
    var syncing by remember { mutableStateOf(false) }

    val btLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    val hcLauncher = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { refresh++ }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("UNA Health Sync", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Copies steps, floors, heart rate and your recorded activities (runs, rides, hikes, workouts) from your UNA watch into Health Connect every 15 minutes.",
            style = MaterialTheme.typography.bodyMedium,
        )

        Section("1. Health Connect") {
            when (hcStatus) {
                HealthConnectClient.SDK_AVAILABLE ->
                    if (chosen.isEmpty()) {
                        Text("Choose at least one metric to send, below.")
                    } else if (missingHc.isEmpty()) {
                        Text("Permissions granted for everything you chose to send.")
                    } else {
                        Text("Allow this app to write the data you chose to send, below.")
                        Button(onClick = { hcLauncher.launch(missingHc) }) { Text("Grant permissions") }
                    }
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> {
                    Text("Health Connect needs to be installed or updated.")
                    Button(onClick = {
                        val uri = Uri.parse("market://details?id=com.google.android.apps.healthdata&url=healthconnect%3A%2F%2Fonboarding")
                        context.startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage("com.android.vending"))
                    }) { Text("Open Play Store") }
                }
                else -> Text("Health Connect is not supported on this phone.")
            }
        }

        Section("2. What to send") {
            Text(
                "Only what's switched on here is sent to Health Connect, and from there to Google Fit and other apps. Switching something off stops new data; anything already sent stays in Health Connect until you delete it there.",
                style = MaterialTheme.typography.bodySmall,
            )
            Metric.entries.forEach { m ->
                val on = m in chosen
                // Routes belong to activities: without them there is nothing to attach a route to.
                val usable = m != Metric.ROUTES || Metric.ACTIVITIES in chosen
                val allowed = granted.containsAll(m.permissions)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(m.label, style = MaterialTheme.typography.bodyLarge)
                        Text(m.detail, style = MaterialTheme.typography.bodySmall)
                        if (on && usable && !allowed && hcStatus == HealthConnectClient.SDK_AVAILABLE) {
                            Text(
                                "Not allowed in Health Connect, so not sent",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    Switch(
                        checked = on,
                        enabled = usable,
                        onCheckedChange = { checked ->
                            chosen = if (checked) chosen + m else chosen - m
                            prefs.chosenMetrics = chosen
                            if (checked && !allowed && hcStatus == HealthConnectClient.SDK_AVAILABLE) {
                                hcLauncher.launch(m.permissions - granted)
                            }
                        },
                    )
                }
            }
        }

        Section("3. Watch") {
            if (!btGranted) {
                Text("Allow Bluetooth access to talk to your paired watch.")
                Button(onClick = { btLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT) }) { Text("Allow Bluetooth") }
            } else if (devices.isEmpty()) {
                Text("No paired Bluetooth LE devices. Pair your UNA watch (in Android Bluetooth settings or the UNA app), then come back.")
            } else {
                Text("Choose your watch:")
                devices.forEach { d ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = selected == d.address, onClick = {
                            selected = d.address
                            if (prefs.deviceAddress != d.address) prefs.clearFinalized()
                            prefs.deviceAddress = d.address
                        })
                        Text("${d.name ?: "Unknown"}  (${d.address})")
                    }
                }
            }
        }

        Section("4. Sync") {
            val last = prefs.lastSyncAtMillis.takeIf { it > 0 }?.let {
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it))
            }
            // Read inside a refresh-keyed block so the text updates after each sync.
            val message = remember(refresh) { prefs.lastSyncMessage }
            Text(if (last != null) "Last sync: $last" else "Never synced")
            Text(message, style = MaterialTheme.typography.bodySmall)
            Button(
                enabled = !syncing,
                onClick = {
                    syncing = true
                    scope.launch {
                        SyncEngine(context).sync()
                        syncing = false
                        refresh++
                    }
                },
            ) { Text(if (syncing) "Syncing…" else "Sync now") }
            OutlinedButton(onClick = { context.startActivity(Intent(context, HistoryActivity::class.java)) }) {
                Text("History: what was sent")
            }
        }

        Section("5. Avoid double-counting") {
            Text(
                "Your phone also counts steps. In Health Connect, open Data and access → Steps → Data sources, and move UNA Health Sync to the top. Do the same for Heart rate and Floors climbed.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(
                enabled = hcStatus == HealthConnectClient.SDK_AVAILABLE,
                onClick = { context.startActivity(HealthConnectClient.getHealthConnectManageDataIntent(context)) },
            ) { Text("Open Health Connect") }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}
