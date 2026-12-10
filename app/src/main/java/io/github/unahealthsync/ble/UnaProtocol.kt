package io.github.unahealthsync.ble

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.util.UUID

/**
 * Wire format of the UNA Watch "Custom Command Service" (CCS).
 *
 * Source of truth: una-kernel-public,
 * Software/Libs/Header/Components/External/BLE/Services/CustomCommandService.hpp
 *
 * All structs are packed and little-endian. Requests are written (without response)
 * to [COMMAND_CHAR]; the watch answers with a notification on the same characteristic
 * whose first byte echoes the command ID. The watch ignores commands until notifications
 * are enabled on [COMMAND_CHAR].
 */
object UnaProtocol {
    val SERVICE: UUID = UUID.fromString("554E4100-A2CF-4DF8-0000-7E1E48595106")
    val COMMAND_CHAR: UUID = UUID.fromString("554E4100-A2CF-4DF8-0001-7E1E48595106")
    val EVENT_CHAR: UUID = UUID.fromString("554E4100-A2CF-4DF8-0002-7E1E48595106")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    const val CMD_GET_DAILY_HEALTH: Byte = 0x10
    const val CMD_GET_DAILY_HEALTH_HR: Byte = 0x14

    const val STATUS_OK: Byte = 0x01

    /** DailyHealthRsp: cmd, status, then 5 x uint32. */
    const val DAILY_HEALTH_RSP_LEN = 2 + 5 * 4

    /** DailyHealthHrRsp: cmd, status, then 60 x uint8. */
    const val DAILY_HEALTH_HR_RSP_LEN = 2 + 60

    /** Largest response we expect; the MTU must leave room for it (ATT payload = MTU - 3). */
    const val MIN_MTU = DAILY_HEALTH_HR_RSP_LEN + 3

    /** DailyHealthReq: { u8 cmd, u8 reserved, u16 year, u8 month, u8 day } = 6 bytes. */
    fun encodeDailyHealthRequest(date: LocalDate): ByteArray =
        le(6)
            .put(CMD_GET_DAILY_HEALTH)
            .put(0)
            .putShort(date.year.toShort())
            .put(date.monthValue.toByte())
            .put(date.dayOfMonth.toByte())
            .array()

    /** DailyHealthHrReq: { u8 cmd, u8 reserved, u16 year, u8 month, u8 day, u8 hour } = 7 bytes. */
    fun encodeDailyHealthHrRequest(date: LocalDate, hour: Int): ByteArray {
        require(hour in 0..23) { "hour out of range: $hour" }
        return le(7)
            .put(CMD_GET_DAILY_HEALTH_HR)
            .put(0)
            .putShort(date.year.toShort())
            .put(date.monthValue.toByte())
            .put(date.dayOfMonth.toByte())
            .put(hour.toByte())
            .array()
    }

    /**
     * Parses a GET_DAILY_HEALTH response.
     * @throws UnaProtocolException if the watch reported an error or the packet is malformed.
     */
    fun decodeDailyHealth(packet: ByteArray): DailyHealth {
        checkHeader(packet, CMD_GET_DAILY_HEALTH, DAILY_HEALTH_RSP_LEN)
        val b = ByteBuffer.wrap(packet, 2, packet.size - 2).order(ByteOrder.LITTLE_ENDIAN)
        return DailyHealth(
            steps = b.int.toUInt().toLong(),
            floors = b.int.toUInt().toLong(),
            activeMinutes = b.int.toUInt().toLong(),
            restingHeartRate = b.int.toUInt().toInt(),
            averageHeartRate = b.int.toUInt().toInt(),
        )
    }

    /**
     * Parses a GET_DAILY_HEALTH_HR response into 60 per-minute values (bpm, 0 = no sample).
     * @throws UnaProtocolException if the watch reported an error or the packet is malformed.
     */
    fun decodeDailyHealthHr(packet: ByteArray): IntArray {
        checkHeader(packet, CMD_GET_DAILY_HEALTH_HR, DAILY_HEALTH_HR_RSP_LEN)
        return IntArray(60) { packet[2 + it].toInt() and 0xFF }
    }

    private fun checkHeader(packet: ByteArray, cmd: Byte, expectedLen: Int) {
        if (packet.isEmpty() || packet[0] != cmd) {
            throw UnaProtocolException("Unexpected response for command 0x%02X".format(cmd))
        }
        // Errors come back as a 2-byte { cmd, status } packet.
        if (packet.size >= 2 && packet[1] != STATUS_OK) {
            throw UnaProtocolException("Watch returned status %d for command 0x%02X".format(packet[1], cmd))
        }
        if (packet.size < expectedLen) {
            throw UnaProtocolException("Short response for 0x%02X: ${packet.size} < $expectedLen".format(cmd))
        }
    }

    private fun le(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
}

/**
 * One day's totals as reported by the watch.
 *
 * Note: [floors] is floors up + floors down combined (the firmware sums them in
 * Backend::onReadDailyHealth). There is no separate "up" value on the BLE protocol.
 */
data class DailyHealth(
    val steps: Long,
    val floors: Long,
    val activeMinutes: Long,
    val restingHeartRate: Int,
    val averageHeartRate: Int,
) {
    /** A past day with no stored file comes back as all zeros. */
    val isEmpty: Boolean
        get() = steps == 0L && floors == 0L && activeMinutes == 0L &&
            restingHeartRate == 0 && averageHeartRate == 0
}

class UnaProtocolException(message: String) : Exception(message)
