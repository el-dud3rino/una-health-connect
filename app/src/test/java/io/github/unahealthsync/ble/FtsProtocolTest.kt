package io.github.unahealthsync.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FtsProtocolTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun encodesListDir() {
        assertArrayEquals(bytes(0x50, 0, 5, 0, '/'.code, 'A'.code, 'p'.code, 'p'.code, 's'.code), FtsProtocol.encodeListDir("/Apps"))
    }

    @Test
    fun encodesReadAndPacing() {
        val read = FtsProtocol.encodeRead("/a", 0x0100, 4096)
        assertArrayEquals(bytes(0x10, 0, 2, 0, 0x00, 0x01, 0, 0, 0x00, 0x10, 0, 0, '/'.code, 'a'.code), read)
        assertArrayEquals(bytes(0x12, 0x01, 0, 0, 0xC8, 0, 0, 0, 0x00, 0x10, 0, 0), FtsProtocol.encodeReadPacing(200, 4096))
    }

    private fun entry(status: Int, n: Int, total: Int, dir: Boolean, size: Int, name: String): ByteArray {
        val nb = name.toByteArray()
        return ByteBuffer.allocate(28 + nb.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x51).put(status.toByte()).putShort(nb.size.toShort())
            .putInt(n).putInt(total).putInt(if (dir) 1 else 0)
            .putLong(1_765_000_000_000_000_000L).putInt(size).put(nb).array()
    }

    @Test
    fun decodesListDirEntries() {
        val e = FtsProtocol.decodeListDirEntry(entry(1, 0, 2, false, 12345, "activity_20261208T071530.fit"))
        assertEquals("activity_20261208T071530.fit", e.name)
        assertEquals(12345L, e.size)
        assertFalse(e.isDirectory)
        assertFalse(e.isTerminator)
        assertEquals(1_765_000_000L, e.modified.epochSecond)

        assertTrue(FtsProtocol.decodeListDirEntry(entry(1, 0, 2, true, 0, "202612")).isDirectory)
        assertTrue(FtsProtocol.decodeListDirEntry(entry(1, 2, 2, false, 0, "")).isTerminator)
        // Missing directory: error status ends the listing.
        assertTrue(FtsProtocol.decodeListDirEntry(entry(3, 0, 0, false, 0, "")).isTerminator)
    }

    private fun readData(offset: Int, total: Int, data: ByteArray, claimedLen: Int = data.size): ByteArray =
        ByteBuffer.allocate(16 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x11).put(1).putShort(0).putInt(offset).putInt(total).putInt(claimedLen).put(data).array()

    @Test
    fun decodesReadDataAndCapsClaimedLength() {
        val c = FtsProtocol.decodeReadData(readData(10, 100, bytes(1, 2, 3), claimedLen = 200))
        assertEquals(10, c.offset)
        assertEquals(100, c.totalLength)
        assertArrayEquals(bytes(1, 2, 3), c.data)
    }

    @Test
    fun listDirErrorReplyIsRecognised() {
        // A missing folder: the watch echoes the listing command with "no file".
        assertEquals(FtsProtocol.STATUS_NO_FILE, FtsProtocol.listDirStatus(bytes(0x50, 0x03)))
        assertEquals(0x04.toByte(), FtsProtocol.listDirStatus(bytes(0x50, 0x04)))
        // Entries and other packets are not error replies.
        assertEquals(null, FtsProtocol.listDirStatus(entry(1, 0, 1, false, 10, "a.fit")))
        assertEquals(null, FtsProtocol.listDirStatus(bytes(0x50)))
    }

    @Test
    fun noFileStatus() {
        assertEquals(FtsProtocol.STATUS_NO_FILE, FtsProtocol.decodeReadData(bytes(0x11, 0x03)).status)
    }

    @Test
    fun assemblerKeepsOnlyContiguousData() {
        val asm = ReadAssembler(1000)
        assertTrue(asm.accept(FtsProtocol.decodeReadData(readData(0, 6, bytes(1, 2)))))
        // Gap: offset 4 arrives before 2, so it's dropped and re-requested from 2.
        assertFalse(asm.accept(FtsProtocol.decodeReadData(readData(4, 6, bytes(5, 6)))))
        assertEquals(2, asm.contiguous)
        assertTrue(asm.accept(FtsProtocol.decodeReadData(readData(2, 6, bytes(3, 4)))))
        // Duplicate is ignored.
        assertFalse(asm.accept(FtsProtocol.decodeReadData(readData(2, 6, bytes(3, 4)))))
        assertTrue(asm.accept(FtsProtocol.decodeReadData(readData(4, 6, bytes(5, 6)))))
        assertTrue(asm.isComplete)
        assertArrayEquals(bytes(1, 2, 3, 4, 5, 6), asm.result())
    }

    @Test
    fun emptyFileCompletesImmediately() {
        val asm = ReadAssembler(1000)
        asm.accept(FtsProtocol.decodeReadData(readData(0, 0, ByteArray(0))))
        assertTrue(asm.isComplete)
        assertEquals(0, asm.result().size)
    }

    @Test(expected = UnaProtocolException::class)
    fun rejectsOversizedFile() {
        ReadAssembler(10).accept(FtsProtocol.decodeReadData(readData(0, 11, bytes(1))))
    }
}
