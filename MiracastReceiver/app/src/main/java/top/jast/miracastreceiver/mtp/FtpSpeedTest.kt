package top.jast.miracastreceiver.mtp

import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

internal data class SpeedResult(val count: Long, val nanos: Long, val seekMillis: List<Long>, val largeSeek: Boolean) {
    fun summary(): String {
        val mb = count.toDouble() * 1000 / nanos.coerceAtLeast(1)
        val rate = String.format(Locale.US, "%.1f MB/s  •  %.1f Mbps  •  %.1f MiB read", mb, mb * 8, count.toDouble() / BLOCK)
        val seeks = if (seekMillis.isEmpty()) "File too small to test seeking"
            else "Seek to first byte  •  ${seekMillis.joinToString(" / ")} ms"
        return "$rate\n$seeks" + if (largeSeek) "\nRead at 4 GiB succeeded" else ""
    }
}

/** Measure the actual anonymous FTP path. Only read the selected samples, never save a copy. */
internal fun testSpeed(
    port: Int, path: String, size: Long, progress: (String) -> Unit = {}
): SpeedResult {
    require(size > 0 && '\r' !in path && '\n' !in path)
    val buffer = ByteArray(64 * 1024)
    fun socket(p: Int) = Socket().apply {
        soTimeout = 30_000
        connect(InetSocketAddress(localhost, p), 3000)
    }
    fun sample(offset: Long, length: Long): Pair<Long, Long> = socket(port).use { control ->
        val replies = control.getInputStream().bufferedReader()
        fun expect(code: Int, command: String? = null): String {
            if (command != null) control.getOutputStream().write((command + "\r\n").toByteArray())
            val line = replies.readLine() ?: throw EOFException()
            if (!line.startsWith("$code ")) throw IOException("FTP request failed")
            return line
        }
        expect(220)
        expect(331, "USER anonymous")
        expect(230, "PASS ")
        expect(200, "TYPE I")
        val passive = expect(229, "EPSV").substringAfter("(|||").substringBefore('|').toInt()
        socket(passive).use { data ->
            data.setSoLinger(true, 0)
            if (offset > 0) expect(350, "REST $offset")
            val start = System.nanoTime()
            expect(150, "RETR $path")
            val input = data.getInputStream()
            var total = 0L
            var firstByte = 0L
            while (total < length) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val n = input.read(buffer, 0, minOf(length - total, buffer.size.toLong()).toInt())
                if (n <= 0) throw EOFException()
                if (total == 0L) firstByte = System.nanoTime() - start
                total += n
            }
            val elapsed = System.nanoTime() - start
            if (offset + total == size) expect(226)
            elapsed to firstByte
        }
    }

    val count = minOf(size, 32L * BLOCK)
    progress("Reading up to 32 MiB through FTP…")
    val time = sample(0, count).first
    val boundary = 1L shl 32
    val offsets = listOf(size - buffer.size, size / 3, boundary).filter { it in 1 until size }.distinct()
    val times = offsets.mapIndexed { i, offset ->
        progress("Testing seek ${i + 1} of ${offsets.size}…")
        sample(offset, minOf(buffer.size.toLong(), size - offset)).second / 1_000_000L
    }
    return SpeedResult(count, time, times, boundary in offsets)
}
