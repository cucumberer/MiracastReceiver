package top.jast.miracastreceiver.mtp

import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/** Short cache for players that issue CWD, SIZE, REST and RETR separately for every seek. */
private fun folder(name: String, load: () -> List<Item>): Directory {
    val lock = Any()
    var cached: List<Item>? = null
    var stamp = 0L
    return Directory(name) {
        synchronized(lock) {
            if (cached == null || System.nanoTime() - stamp > TimeUnit.SECONDS.toNanos(20)) {
                cached = load()
                stamp = System.nanoTime()
            }
            cached!!
        }
    }
}

private fun ByteBuffer.ids(): IntArray {
    val n = int
    if (n !in 0..minOf(remaining() / 4, 200_000)) throw UsbIssue("Invalid MTP count")
    return IntArray(n) { int }
}

internal class MtpDrive(name: String, private val protocol: MtpProtocol) : Closeable {
    private val ops = protocol.open()
    private val extended = MtpProtocol.PARTIAL64 in ops
    val capability = when {
        extended -> "64-bit reads"
        MtpProtocol.PARTIAL in ops -> "32-bit reads only"
        else -> "No partial reads"
    }
    val diagnostics get() = "$capability • packet ${protocol.packetSize} • size query ${MtpProtocol.OBJECT_PROPERTY in ops}"
    @Volatile private var closed = false
    val root = folder(name) {
        val used = mutableSetOf<String>()
        protocol.data(MtpProtocol.STORAGE_IDS).ids().mapIndexed { index, id ->
            val info = protocol.data(MtpProtocol.STORAGE_INFO, id)
            info.position(26)
            val label = info.mtpString().ifBlank { "Storage ${index + 1}" }
            folder(safeName(label, used)) { children(id, -1) }
        }
    }

    private fun children(storage: Int, parent: Int): List<Item> {
        val used = mutableSetOf<String>()
        // 0 would recursively enumerate every object on the tablet. -1 means the storage root.
        val handles = protocol.data(MtpProtocol.HANDLES, storage, 0, parent).ids()
        return handles.asIterable().mapNotNull { handle ->
            if (closed || Thread.currentThread().isInterrupted) throw UsbIssue("USB disconnected")
            val info = try {
                protocol.data(MtpProtocol.OBJECT_INFO, handle)
            } catch (e: MtpError) {
                if (e.code == 0x2009) return@mapNotNull null // Deleted between enumeration and lookup.
                throw e
            }
            info.position(4)
            val format = info.u16()
            info.u16()
            val compressedSize = info.u32()
            info.position(52)
            val name = safeName(info.mtpString(), used)
            if (format == 0x3001) folder(name) { children(storage, handle) }
            else file(name, handle, compressedSize)
        }.sortedWith(compareByDescending<Item> { it is Directory }.thenBy { it.name.lowercase() })
    }

    private fun file(name: String, handle: Int, compressedSize: Long): RemoteFile {
        // Some devices truncate ObjectInfo to the low word. Prefer ObjectSize on capable devices.
        var sizeFailure: String? = null
        val size64 = if (MtpProtocol.OBJECT_PROPERTY in ops || compressedSize == 0xffffffffL) try {
            val value = protocol.data(MtpProtocol.OBJECT_PROPERTY, handle, MtpProtocol.OBJECT_SIZE)
            if (value.remaining() == 8) value.long.takeIf { it >= 0 } else null
        } catch (e: MtpError) {
            sizeFailure = e.detail
            null
        } else null
        val size = size64 ?: compressedSize.takeUnless { it == 0xffffffffL }
        val error = when {
            size == null -> "No 64-bit file size" + (sizeFailure?.let { " • $it" } ?: "")
            !extended && size > 0xffffffffL -> "This device lacks 64-bit MTP reads"
            !extended && MtpProtocol.PARTIAL !in ops -> "Device lacks partial MTP reads"
            else -> null
        }
        return RemoteFile(name, size, error) { offset, bytes, count ->
            if (closed) throw UsbIssue("USB disconnected")
            protocol.partial(handle, offset, bytes, count, extended)
        }
    }

    override fun close() {
        closed = true
        protocol.close()
    }
}
