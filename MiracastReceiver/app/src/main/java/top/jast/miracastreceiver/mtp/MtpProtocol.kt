package top.jast.miracastreceiver.mtp

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal interface BulkPipe : Closeable {
    val packetSize: Int
    fun write(command: ByteArray)
    fun read(bytes: ByteArray, offset: Int, count: Int): Int
}

internal fun ByteArray.littleEndian(): ByteBuffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
internal fun ByteBuffer.u16() = short.toInt() and 0xffff
internal fun ByteBuffer.u32() = int.toLong() and 0xffffffffL
internal fun ByteBuffer.mtpString(): String {
    val chars = get().toInt() and 0xff
    if (chars == 0) return ""
    val bytes = ByteArray(chars * 2)
    get(bytes)
    return String(bytes, 0, bytes.size - 2, Charsets.UTF_16LE)
}

/**
 * Read-only USB Still Image transport. Android's public MtpDevice has no getter for the
 * UINT64 ObjectSize property. Own a single session for both metadata and file data so
 * transaction IDs, handles and the two bulk endpoints stay together.
 */
internal class MtpProtocol(private val pipe: BulkPipe) : Closeable {
    private var nextId = 0
    private var opened = false
    private var broken = false
    private var firstFault: String? = null
    private val first = ByteArray(pipe.packetSize)
    val packetSize get() = first.size
    private var payloadLength = 0

    fun open(): Set<Int> {
        exchange(OPEN_SESSION, intArrayOf(1))
        opened = true
        val info = data(DEVICE_INFO)
        info.position(8)
        info.mtpString()
        info.u16()
        val count = info.int
        if (count !in 0..info.remaining() / 2) throw UsbIssue("Invalid operation count")
        return (0 until count).mapTo(mutableSetOf()) { info.u16() }
    }

    fun data(op: Int, vararg args: Int): ByteBuffer = exchange(op, args).littleEndian()

    @Synchronized
    fun partial(handle: Int, offset: Long, bytes: ByteArray, count: Int, extended: Boolean): Int {
        require(offset >= 0 && count in 1..bytes.size)
        if (extended) {
            exchange(PARTIAL64, intArrayOf(handle, offset.toInt(), (offset ushr 32).toInt(), count), bytes, count)
        } else {
            if (offset > 0xffffffffL) throw UsbIssue("64-bit MTP reads unavailable")
            exchange(PARTIAL, intArrayOf(handle, offset.toInt(), count), bytes, count)
        }
        return payloadLength
    }

    // One command, optional data phase, then exactly one response. A short packet can
    // separate a 12-byte header from its payload. ZLPs can follow a full-sized transfer.
    @Synchronized
    private fun exchange(
        op: Int, args: IntArray, destination: ByteArray? = null, maxLength: Int = 16 * 1024 * 1024
    ): ByteArray {
        if (broken) throw UsbIssue(firstFault?.let { "Session lost after $it" } ?: "USB session closed")
        val start = System.nanoTime()
        try {
            return transaction(op, args, destination, maxLength)
        } catch (e: MtpError) {
            // A valid error response completes the transaction and leaves the session usable.
            throw e
        } catch (e: Exception) {
            val ms = (System.nanoTime() - start) / 1_000_000
            val detail = "MTP ${hex(op)} • ${usbFailure(e)} • ${ms}ms"
            if (broken) firstFault = detail
            throw UsbIssue(detail, e)
        }
    }

    private fun transaction(op: Int, args: IntArray, destination: ByteArray?, maxLength: Int): ByteArray {
        val id = nextId++
        val command = ByteArray(12 + args.size * 4)
        val out = command.littleEndian()
        out.putInt(command.size).putShort(1).putShort(op.toShort()).putInt(id)
        args.forEach { out.putInt(it) }
        broken = true // Leave a desynchronized session unusable until the user reconnects.
        pipe.write(command)
        var data: ByteArray? = null
        payloadLength = 0
        while (true) {
            val received = receive(first, 0, first.size, if (data == null) "header" else "response")
            if (received < 12) throw UsbIssue("Short header $received/12")
            val header = first.littleEndian()
            val length = header.u32() - 12
            val type = header.u16()
            val code = header.u16()
            if (header.int != id) throw UsbIssue("Transaction mismatch")
            if (length < received - 12) throw UsbIssue("Frame length $length < ${received - 12}")
            if (type == 3) {
                if (length != (received - 12).toLong()) throw UsbIssue("Short response ${received - 12}/$length")
                broken = false
                if (code != OK) throw MtpError(code, op)
                if (data == null && op != OPEN_SESSION && op != CLOSE_SESSION) throw UsbIssue("Missing data phase")
                return data ?: byteArrayOf()
            }
            if (type != 2 || code != op || data != null) throw UsbIssue("Unexpected data header")
            if (length > maxLength) throw UsbIssue("Data length $length exceeds $maxLength")
            payloadLength = length.toInt()
            data = destination ?: ByteArray(payloadLength)
            first.copyInto(data, 0, 12, received)
            var copied = received - 12
            while (copied < payloadLength) {
                copied += receive(data, copied, payloadLength - copied, "payload")
            }
        }
    }

    private fun receive(bytes: ByteArray, offset: Int, count: Int, phase: String): Int {
        repeat(3) {
            val n = pipe.read(bytes, offset, count)
            if (n !in 0..count) throw UsbIssue("USB $phase result=$n at $offset/${offset + count}")
            if (n > 0) return n
        }
        throw UsbIssue("USB $phase empty 3 times at $offset/${offset + count}")
    }

    @Synchronized override fun close() {
        try {
            if (opened && !broken) runCatching { exchange(CLOSE_SESSION, intArrayOf()) }
        } finally {
            broken = true
            pipe.close()
        }
    }

    companion object {
        const val DEVICE_INFO = 0x1001
        const val OPEN_SESSION = 0x1002
        const val CLOSE_SESSION = 0x1003
        const val STORAGE_IDS = 0x1004
        const val STORAGE_INFO = 0x1005
        const val HANDLES = 0x1007
        const val OBJECT_INFO = 0x1008
        const val PARTIAL = 0x101b
        const val PARTIAL64 = 0x95c1
        const val OBJECT_PROPERTY = 0x9803
        const val OBJECT_SIZE = 0xdc04
        const val OK = 0x2001
    }
}
