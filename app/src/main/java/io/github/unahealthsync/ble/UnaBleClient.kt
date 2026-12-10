package io.github.unahealthsync.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.util.UUID

private const val TAG = "UnaBle"
private const val CONNECT_TIMEOUT_MS = 20_000L
private const val OP_TIMEOUT_MS = 8_000L
private const val RESPONSE_TIMEOUT_MS = 5_000L
private const val REQUESTED_MTU = 247

/** Time without data after which a windowed read asks again from where it got to. */
private const val READ_IDLE_MS = 1_000L
private const val READ_MAX_STALLS = 8
private const val MAX_FILE_SIZE = 8 * 1024 * 1024

/**
 * Lists bonded devices. The caller must hold BLUETOOTH_CONNECT.
 */
@SuppressLint("MissingPermission")
fun bondedDevices(context: Context): List<BluetoothDevice> {
    val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
    if (!adapter.isEnabled) return emptyList()
    return adapter.bondedDevices
        .filter { it.type == BluetoothDevice.DEVICE_TYPE_LE || it.type == BluetoothDevice.DEVICE_TYPE_DUAL }
        .sortedByDescending { looksLikeUna(it) }
}

@SuppressLint("MissingPermission")
fun looksLikeUna(device: BluetoothDevice): Boolean =
    device.name?.contains("una", ignoreCase = true) == true

/**
 * A connected session with a UNA watch. Create with [UnaBleClient.connect], always [close].
 *
 * Two services are used over the one connection:
 *  - Custom Command Service: daily health totals and per-minute heart rate.
 *  - File Transfer Service: listing and downloading activity (.fit) files.
 *
 * Android allows only one outstanding GATT operation at a time, so every operation goes
 * through [opMutex] and waits for its callback before the next one starts.
 */
@SuppressLint("MissingPermission")
class UnaBleClient private constructor() : Closeable {

    private var gatt: BluetoothGatt? = null
    private lateinit var commandChar: BluetoothGattCharacteristic
    private var ftsRawChar: BluetoothGattCharacteristic? = null

    /** File Transfer protocol version (4 = classic, 5+ = windowed reads). 0 if unavailable. */
    var ftsVersion: Int = 0
        private set

    val supportsFileTransfer: Boolean get() = ftsRawChar != null

    private val opMutex = Mutex()
    // Set on the caller's coroutine, completed on the Binder thread that runs GATT callbacks.
    @Volatile private var pendingOp: CompletableDeferred<Int>? = null // completes with a GATT status
    @Volatile private var lastReadValue: ByteArray = ByteArray(0)
    private val connected = CompletableDeferred<Unit>()

    /** Notifications, one queue per characteristic we listen to. */
    private val channels: Map<UUID, Channel<ByteArray>> = mapOf(
        UnaProtocol.COMMAND_CHAR to Channel(Channel.UNLIMITED),
        FtsProtocol.RAW_CHAR to Channel(Channel.UNLIMITED),
    )

    @Volatile private var disconnected = false

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Log.d(TAG, "connection state=$newState status=$status")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                disconnected = newState == BluetoothProfile.STATE_DISCONNECTED
                // Status 133/8 here usually means the watch is out of range or asleep.
                val err = IOException("Watch disconnected (status $status)")
                connected.completeExceptionally(err)
                pendingOp?.completeExceptionally(err)
                channels.values.forEach { it.close(err) }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.d(TAG, "MTU=$mtu status=$status")
            negotiatedMtu = mtu
            pendingOp?.complete(status)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            pendingOp?.complete(status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            pendingOp?.complete(status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            pendingOp?.complete(status)
        }

        // API 33+
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            lastReadValue = value.copyOf()
            pendingOp?.complete(status)
        }

        // API 31-32
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                lastReadValue = c.value?.copyOf() ?: ByteArray(0)
                pendingOp?.complete(status)
            }
        }

        // API 33+
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            channels[c.uuid]?.trySend(value.copyOf())
        }

        // API 31-32
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                channels[c.uuid]?.trySend(c.value?.copyOf() ?: ByteArray(0))
            }
        }
    }

    @Volatile var negotiatedMtu: Int = 23
        private set

    private suspend fun open(context: Context, device: BluetoothDevice) {
        // The BluetoothGattConnectionSettings replacement only exists on API 37+; minSdk is 31.
        @Suppress("DEPRECATION")
        val g = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        gatt = g ?: throw IOException("connectGatt returned null")
        withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connected.await() }
            ?: throw IOException("Couldn't connect to the watch (out of range or Bluetooth busy)")

        // The HR response is 62 bytes, far over the 20-byte default payload.
        runOp("requestMtu") { it.requestMtu(REQUESTED_MTU) }
        if (negotiatedMtu < UnaProtocol.MIN_MTU) {
            throw IOException("MTU $negotiatedMtu is too small (need ${UnaProtocol.MIN_MTU})")
        }

        runOp("discoverServices") { it.discoverServices() }
        val service = gatt!!.getService(UnaProtocol.SERVICE)
            ?: throw IOException("UNA Custom Command Service not found. Is this a UNA watch?")
        commandChar = service.getCharacteristic(UnaProtocol.COMMAND_CHAR)
            ?: throw IOException("UNA command characteristic not found")

        // The watch drops commands unless notifications are enabled on the command characteristic.
        // Accessing it also makes Android encrypt the link using the stored bond.
        enableNotifications(commandChar)

        // File transfer is optional: daily health still works without it.
        gatt!!.getService(FtsProtocol.SERVICE)?.let { fts ->
            val raw = fts.getCharacteristic(FtsProtocol.RAW_CHAR) ?: return@let
            fts.getCharacteristic(FtsProtocol.VERSION_CHAR)?.let { ver ->
                val bytes = readCharacteristic(ver)
                if (bytes.size >= 4) ftsVersion = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int
            }
            enableNotifications(raw)
            ftsRawChar = raw
            Log.d(TAG, "File Transfer Service version $ftsVersion")
        }
    }

    // ---------------------------------------------------------------------------------------
    // Custom Command Service
    // ---------------------------------------------------------------------------------------

    /** Daily totals for [date]. Today's values come live from the watch's RAM. */
    suspend fun getDailyHealth(date: LocalDate): DailyHealth =
        UnaProtocol.decodeDailyHealth(
            commandRequest(UnaProtocol.encodeDailyHealthRequest(date), UnaProtocol.CMD_GET_DAILY_HEALTH)
        )

    /** Per-minute heart rate (60 values, 0 = no sample) for one hour of [date]. */
    suspend fun getHourlyHeartRate(date: LocalDate, hour: Int): IntArray =
        UnaProtocol.decodeDailyHealthHr(
            commandRequest(UnaProtocol.encodeDailyHealthHrRequest(date, hour), UnaProtocol.CMD_GET_DAILY_HEALTH_HR)
        )

    /**
     * Sends one command and waits for its response. Responses carry no request ID, so only
     * one command is ever in flight. Notifications for other commands (for example ones the
     * official UNA app sent over the same shared connection) are skipped.
     */
    private suspend fun commandRequest(payload: ByteArray, cmd: Byte): ByteArray = opMutex.withLock {
        val ch = channels.getValue(UnaProtocol.COMMAND_CHAR)
        drain(ch)
        writeLocked(commandChar, payload)
        withTimeoutOrNull(RESPONSE_TIMEOUT_MS) { receiveMatching(ch, cmd) }
            ?: throw IOException("No response to command 0x%02X".format(cmd))
    }

    // ---------------------------------------------------------------------------------------
    // File Transfer Service
    // ---------------------------------------------------------------------------------------

    /**
     * Lists a directory. Returns an empty list if it doesn't exist.
     * @param path absolute, e.g. "/Apps/Running/Activity"
     */
    suspend fun listDir(path: String): List<ListDirEntry> = opMutex.withLock {
        val raw = ftsRawChar ?: throw IOException("Watch has no File Transfer Service")
        val ch = channels.getValue(FtsProtocol.RAW_CHAR)
        drain(ch)
        writeLocked(raw, FtsProtocol.encodeListDir(path))
        val entries = mutableListOf<ListDirEntry>()
        withTimeoutOrNull(RESPONSE_TIMEOUT_MS * 2) {
            while (true) {
                val packet = receiveMatching(ch, FtsProtocol.CMD_LISTDIR_ENTRY, FtsProtocol.CMD_LISTDIR)
                // A missing folder gets an error reply, not entries: that is an empty folder.
                FtsProtocol.listDirStatus(packet)?.let { status ->
                    if (status == FtsProtocol.STATUS_NO_FILE) return@withTimeoutOrNull
                    throw IOException("Listing $path failed (status $status)")
                }
                val entry = FtsProtocol.decodeListDirEntry(packet)
                if (entry.isTerminator) return@withTimeoutOrNull
                entries += entry
            }
        } ?: throw IOException("Listing $path timed out")
        entries
    }

    /**
     * Downloads a whole file. On a version-5 watch this uses windowed reads (bursts of
     * [FtsProtocol.READ_WINDOW] bytes per request); on version 4 it asks for one
     * notification's worth at a time.
     */
    suspend fun readFile(path: String): ByteArray = opMutex.withLock {
        val raw = ftsRawChar ?: throw IOException("Watch has no File Transfer Service")
        val ch = channels.getValue(FtsProtocol.RAW_CHAR)
        drain(ch)

        val perNotification = (negotiatedMtu - 3 - FtsProtocol.READ_DATA_HEADER).coerceAtLeast(1)
        val window = if (ftsVersion >= 5) FtsProtocol.READ_WINDOW else perNotification
        val asm = ReadAssembler(MAX_FILE_SIZE)

        writeLocked(raw, FtsProtocol.encodeRead(path, 0, window))
        var windowEnd = window
        var progressAtLastRequest = 0
        var stalls = 0

        while (!asm.isComplete) {
            val packet = withTimeoutOrNull(if (asm.total < 0) RESPONSE_TIMEOUT_MS else READ_IDLE_MS) {
                receiveMatching(ch, FtsProtocol.CMD_READ_DATA)
            }
            if (packet != null) {
                val chunk = FtsProtocol.decodeReadData(packet)
                if (chunk.status == FtsProtocol.STATUS_NO_FILE) throw IOException("No such file: $path")
                if (chunk.status != FtsProtocol.STATUS_OK) throw IOException("Read failed (status ${chunk.status}): $path")
                asm.accept(chunk)
                if (asm.isComplete) break
                // Still inside the burst the watch is sending.
                if (chunk.offset + chunk.data.size < minOf(windowEnd, asm.total)) continue
            }
            // Burst finished, or data went missing: ask for the next window from where we got to.
            if (asm.contiguous == progressAtLastRequest && ++stalls > READ_MAX_STALLS) {
                throw IOException("Read stalled at ${asm.contiguous}/${asm.total}: $path")
            }
            if (asm.contiguous != progressAtLastRequest) stalls = 0
            progressAtLastRequest = asm.contiguous
            writeLocked(raw, FtsProtocol.encodeReadPacing(asm.contiguous, window))
            windowEnd = asm.contiguous + window
        }
        asm.result()
    }

    // ---------------------------------------------------------------------------------------
    // GATT plumbing
    // ---------------------------------------------------------------------------------------

    private fun drain(ch: Channel<ByteArray>) {
        // Drop anything stale from an earlier timed-out request.
        while (ch.tryReceive().isSuccess) { /* discard */ }
    }

    private suspend fun receiveMatching(ch: Channel<ByteArray>, vararg cmds: Byte): ByteArray {
        var packet = ch.receive()
        while (packet.isEmpty() || packet[0] !in cmds) {
            Log.d(TAG, "Skipping unrelated notification (${packet.size} bytes)")
            packet = ch.receive()
        }
        return packet
    }

    private suspend fun enableNotifications(c: BluetoothGattCharacteristic) {
        if (!gatt!!.setCharacteristicNotification(c, true)) {
            throw IOException("setCharacteristicNotification failed for ${c.uuid}")
        }
        val cccd = c.getDescriptor(UnaProtocol.CCCD) ?: throw IOException("${c.uuid} has no CCCD")
        runOp("enableNotifications") { g ->
            val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = value
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }
    }

    private suspend fun readCharacteristic(c: BluetoothGattCharacteristic): ByteArray {
        runOp("readCharacteristic") { it.readCharacteristic(c) }
        return lastReadValue
    }

    /** Must be called with [opMutex] held. */
    private suspend fun writeLocked(c: BluetoothGattCharacteristic, payload: ByteArray) {
        // Write Without Response still produces onCharacteristicWrite once the stack has
        // queued the packet, which tells us when the next GATT operation may start.
        startAndAwait("write ${c.uuid}") { g ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(c, payload, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                c.value = payload
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
        }
    }

    private suspend fun runOp(name: String, start: (BluetoothGatt) -> Boolean) =
        opMutex.withLock { startAndAwait(name, start) }

    /** Must be called with [opMutex] held. */
    private suspend fun startAndAwait(name: String, start: (BluetoothGatt) -> Boolean) {
        val g = gatt ?: throw IOException("Not connected")
        val op = CompletableDeferred<Int>()
        pendingOp = op
        try {
            if (!start(g)) throw IOException("$name could not start")
            val status = withTimeoutOrNull(OP_TIMEOUT_MS) { op.await() }
                ?: throw IOException("$name timed out")
            if (status != BluetoothGatt.GATT_SUCCESS) throw IOException("$name failed: status $status")
        } finally {
            pendingOp = null
        }
    }

    override fun close() {
        gatt?.let {
            if (!disconnected) it.disconnect()
            it.close()
        }
        gatt = null
        channels.values.forEach { it.close() }
    }

    companion object {
        /** Connects to [device] and prepares both services. Requires BLUETOOTH_CONNECT. */
        suspend fun connect(context: Context, device: BluetoothDevice): UnaBleClient {
            val client = UnaBleClient()
            try {
                client.open(context.applicationContext, device)
            } catch (t: Throwable) {
                client.close()
                throw t
            }
            return client
        }
    }
}
