package io.github.unahealthsync.ble

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.UUID

/**
 * Wire format of the UNA File Transfer Service (Adafruit BLE File Transfer, version 4, plus
 * UNA's version-5 fast-transfer extensions).
 *
 * Source of truth: una-sdk/Docs/BLE-File-Transfer-Service.md
 *
 * Requests are written (without response) to [RAW_CHAR]; responses arrive as notifications
 * on the same characteristic. Paths are absolute, UTF-8, '/'-separated, and the root is the
 * watch's "2:" drive (so "/Apps/..." is "2:/Apps/..." on the watch).
 */
object FtsProtocol {
    val SERVICE: UUID = UUID.fromString("0000FEBB-0000-1000-8000-00805F9B34FB")
    val VERSION_CHAR: UUID = UUID.fromString("ADAF0001-4669-6C65-5472-616E73666572")
    val RAW_CHAR: UUID = UUID.fromString("ADAF0002-4669-6C65-5472-616E73666572")

    const val CMD_READ: Byte = 0x10
    const val CMD_READ_DATA: Byte = 0x11
    const val CMD_READ_PACING: Byte = 0x12
    const val CMD_LISTDIR: Byte = 0x50
    const val CMD_LISTDIR_ENTRY: Byte = 0x51

    const val STATUS_OK: Byte = 0x01
    /** The path doesn't exist. */
    const val STATUS_NO_FILE: Byte = 0x03

    const val READ_DATA_HEADER = 16
    const val LISTDIR_ENTRY_HEADER = 28

    /** Recommended window for version-5 windowed reads. */
    const val READ_WINDOW = 4096

    fun encodeListDir(path: String): ByteArray {
        val p = path.toByteArray(Charsets.UTF_8)
        return le(4 + p.size).put(CMD_LISTDIR).put(0).putShort(p.size.toShort()).put(p).array()
    }

    fun encodeRead(path: String, offset: Int, chunkSize: Int): ByteArray {
        val p = path.toByteArray(Charsets.UTF_8)
        return le(12 + p.size)
            .put(CMD_READ).put(0).putShort(p.size.toShort())
            .putInt(offset).putInt(chunkSize)
            .put(p).array()
    }

    fun encodeReadPacing(offset: Int, chunkSize: Int): ByteArray =
        le(12).put(CMD_READ_PACING).put(STATUS_OK).putShort(0).putInt(offset).putInt(chunkSize).array()

    /** Decodes one LISTDIR entry notification. */
    /**
     * The watch answers a listing it can't do (a missing folder, say) with two bytes:
     * the listing command itself and a status. Returns that status, or null if [packet]
     * is not such a reply.
     */
    fun listDirStatus(packet: ByteArray): Byte? =
        if (packet.size >= 2 && packet[0] == CMD_LISTDIR) packet[1] else null

    fun decodeListDirEntry(packet: ByteArray): ListDirEntry {
        if (packet.size < LISTDIR_ENTRY_HEADER || packet[0] != CMD_LISTDIR_ENTRY) {
            throw UnaProtocolException("Bad LISTDIR entry (${packet.size} bytes)")
        }
        val b = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        b.get() // command
        val status = b.get()
        val pathLength = b.short.toInt() and 0xFFFF
        val entryNumber = b.int
        val totalEntries = b.int
        val flags = b.int
        val mtimeNs = b.long
        val fileSize = b.int.toLong() and 0xFFFFFFFFL
        val nameLen = minOf(pathLength, packet.size - LISTDIR_ENTRY_HEADER)
        val name = String(packet, LISTDIR_ENTRY_HEADER, nameLen, Charsets.UTF_8)
        return ListDirEntry(
            status = status,
            entryNumber = entryNumber,
            totalEntries = totalEntries,
            isDirectory = flags and 1 != 0,
            modified = Instant.ofEpochSecond(0, mtimeNs.coerceAtLeast(0)),
            size = fileSize,
            name = name,
        )
    }

    /** Decodes one READ_DATA notification. */
    fun decodeReadData(packet: ByteArray): ReadChunk {
        if (packet.size < 2 || packet[0] != CMD_READ_DATA) {
            throw UnaProtocolException("Bad READ_DATA (${packet.size} bytes)")
        }
        val status = packet[1]
        if (status != STATUS_OK) return ReadChunk(status, 0, 0, ByteArray(0))
        if (packet.size < READ_DATA_HEADER) throw UnaProtocolException("Short READ_DATA (${packet.size} bytes)")
        val b = ByteBuffer.wrap(packet, 4, 12).order(ByteOrder.LITTLE_ENDIAN)
        val offset = b.int
        val total = b.int
        val chunkLength = b.int
        // Never trust chunkLength beyond what the notification actually carried.
        val len = minOf(chunkLength, packet.size - READ_DATA_HEADER).coerceAtLeast(0)
        return ReadChunk(status, offset, total, packet.copyOfRange(READ_DATA_HEADER, READ_DATA_HEADER + len))
    }

    private fun le(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
}

data class ListDirEntry(
    val status: Byte,
    val entryNumber: Int,
    val totalEntries: Int,
    val isDirectory: Boolean,
    val modified: Instant,
    val size: Long,
    val name: String,
) {
    /** The listing ends with an entry whose number equals the total, or on an error. */
    val isTerminator: Boolean get() = status != FtsProtocol.STATUS_OK || entryNumber >= totalEntries
}

class ReadChunk(val status: Byte, val offset: Int, val totalLength: Int, val data: ByteArray)

/**
 * Collects READ_DATA chunks into a file. Notifications arrive in order but the watch can
 * drop some, so only data that continues the contiguous end is kept. After a gap, the
 * caller asks again from [contiguous] (READ_PACING), as the protocol doc recommends.
 */
class ReadAssembler(private val maxSize: Int) {
    private var buffer: ByteArray? = null
    var contiguous = 0
        private set
    var total = -1
        private set

    val isComplete: Boolean get() = total >= 0 && contiguous >= total

    /** @return true if the chunk added new data. */
    fun accept(chunk: ReadChunk): Boolean {
        if (total < 0) {
            if (chunk.totalLength < 0 || chunk.totalLength > maxSize) {
                throw UnaProtocolException("File too large: ${chunk.totalLength} bytes")
            }
            total = chunk.totalLength
            buffer = ByteArray(total)
        }
        if (chunk.offset != contiguous || chunk.data.isEmpty()) return false
        val n = minOf(chunk.data.size, total - contiguous)
        System.arraycopy(chunk.data, 0, buffer!!, contiguous, n)
        contiguous += n
        return n > 0
    }

    fun result(): ByteArray {
        check(isComplete) { "Read incomplete: $contiguous / $total" }
        return buffer ?: ByteArray(0)
    }
}
