package io.github.unahealthsync.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class UnaProtocolTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun encodesDailyHealthRequestLittleEndian() {
        // 2026 = 0x07EA
        assertArrayEquals(
            bytes(0x10, 0x00, 0xEA, 0x07, 12, 8),
            UnaProtocol.encodeDailyHealthRequest(LocalDate.of(2026, 12, 8)),
        )
    }

    @Test
    fun encodesHrRequestWithHour() {
        assertArrayEquals(
            bytes(0x14, 0x00, 0xEA, 0x07, 1, 31, 23),
            UnaProtocol.encodeDailyHealthHrRequest(LocalDate.of(2026, 1, 31), 23),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBadHour() {
        UnaProtocol.encodeDailyHealthHrRequest(LocalDate.of(2026, 1, 1), 24)
    }

    @Test
    fun decodesDailyHealthResponse() {
        val packet = bytes(
            0x10, 0x01,
            0x10, 0x27, 0x00, 0x00, // steps 10000
            0x0C, 0x00, 0x00, 0x00, // floors 12
            0x2D, 0x00, 0x00, 0x00, // active 45
            0x3A, 0x00, 0x00, 0x00, // RHR 58
            0x48, 0x00, 0x00, 0x00, // AHR 72
        )
        assertEquals(DailyHealth(10_000, 12, 45, 58, 72), UnaProtocol.decodeDailyHealth(packet))
    }

    @Test
    fun decodesLargeStepCountAsUnsigned() {
        val packet = ByteArray(UnaProtocol.DAILY_HEALTH_RSP_LEN).apply {
            this[0] = 0x10; this[1] = 0x01
            this[2] = 0xFF.toByte(); this[3] = 0xFF.toByte(); this[4] = 0xFF.toByte(); this[5] = 0xFF.toByte()
        }
        assertEquals(4_294_967_295L, UnaProtocol.decodeDailyHealth(packet).steps)
    }

    @Test
    fun allZeroDayIsEmpty() {
        val packet = ByteArray(UnaProtocol.DAILY_HEALTH_RSP_LEN).apply { this[0] = 0x10; this[1] = 0x01 }
        assertTrue(UnaProtocol.decodeDailyHealth(packet).isEmpty)
    }

    @Test(expected = UnaProtocolException::class)
    fun errorStatusThrows() {
        UnaProtocol.decodeDailyHealth(bytes(0x10, 0x02))
    }

    @Test(expected = UnaProtocolException::class)
    fun wrongCommandThrows() {
        UnaProtocol.decodeDailyHealth(ByteArray(UnaProtocol.DAILY_HEALTH_RSP_LEN).apply { this[0] = 0x14; this[1] = 0x01 })
    }

    @Test(expected = UnaProtocolException::class)
    fun shortPacketThrows() {
        UnaProtocol.decodeDailyHealth(bytes(0x10, 0x01, 0x00))
    }

    @Test
    fun decodesHrMatrixAsUnsignedBytes() {
        val packet = ByteArray(UnaProtocol.DAILY_HEALTH_HR_RSP_LEN).apply {
            this[0] = 0x14; this[1] = 0x01
            this[2] = 60          // minute 0
            this[2 + 59] = 200.toByte() // minute 59, above 127
        }
        val hr = UnaProtocol.decodeDailyHealthHr(packet)
        assertEquals(60, hr.size)
        assertEquals(60, hr[0])
        assertEquals(0, hr[1])
        assertEquals(200, hr[59])
    }

    @Test
    fun mtuLeavesRoomForLargestResponse() {
        assertEquals(65, UnaProtocol.MIN_MTU)
    }
}
