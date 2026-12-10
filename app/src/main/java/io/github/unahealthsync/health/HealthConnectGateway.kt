package io.github.unahealthsync.health

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.StepsRecord

private const val TAG = "UnaHealthConnect"

object HealthConnectGateway {

    /** Every permission the app can use. Each [Metric] needs only its own. */
    val PERMISSIONS: Set<String> = Metric.ALL_PERMISSIONS

    fun sdkStatus(context: Context): Int = HealthConnectClient.getSdkStatus(context)

    fun isAvailable(context: Context): Boolean = sdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

    fun client(context: Context): HealthConnectClient = HealthConnectClient.getOrCreate(context)

    suspend fun grantedPermissions(context: Context): Set<String> =
        client(context).permissionController.getGrantedPermissions()

    /**
     * Inserts records. Records with a clientRecordId replace an earlier copy with the same ID
     * when their clientRecordVersion is higher, so this is an upsert.
     */
    suspend fun upsert(context: Context, records: List<Record>) {
        if (records.isEmpty()) return
        val hc = client(context)
        records.chunked(500).forEach { hc.insertRecords(it) }
    }

    /**
     * Removes a whole-day steps/floors record, if one exists. Needed when a day switches to
     * interval records (for example a day first backfilled by an older version), or the
     * day's steps would be counted twice.
     */
    suspend fun deleteDailyTotals(context: Context, ids: RecordMapper.DailyTotalIds) {
        val hc = client(context)
        runCatching { hc.deleteRecords(StepsRecord::class, emptyList(), listOf(ids.steps)) }
            .onFailure { Log.w(TAG, "Could not delete ${ids.steps}", it) }
        runCatching { hc.deleteRecords(FloorsClimbedRecord::class, emptyList(), listOf(ids.floors)) }
            .onFailure { Log.w(TAG, "Could not delete ${ids.floors}", it) }
    }
}
