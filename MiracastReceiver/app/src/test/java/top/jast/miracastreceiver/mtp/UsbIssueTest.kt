package top.jast.miracastreceiver.mtp

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class UsbIssueTest {
    private val offset = (1L shl 32) + 123
    private val privateName = "private name.mkv"
    private val secret = "MTP_1234abcd"

    /** A real MTP transaction header, then either a device rejection or a failed bulk transfer. */
    private class FaultyPipe(val reject: Boolean) : BulkPipe {
        override val packetSize = 64
        var commands = 0
        var reads = 0
        override fun write(command: ByteArray) { commands++ }
        override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
            if (reject) {
                bytes.littleEndian().putInt(12).putShort(3).putShort(0x2005).putInt(commands - 1)
                return 12
            }
            if (reads++ != 0) return -1
            bytes.littleEndian().putInt(268).putShort(2).putShort(0x95c1.toShort()).putInt(commands - 1)
            return 64
        }
        override fun close() {}
    }

    @Test fun failedBulkReadKeepsFirstFaultWhenSessionIsLost() {
        val pipe = FaultyPipe(false)
        MtpProtocol(pipe).use { protocol ->
            val file = RemoteFile(privateName, offset + 256) { pos, bytes, count ->
                protocol.partial(42, pos, bytes, count, true)
            }
            val first = assertThrows(UsbIssue::class.java) { file.read(offset, ByteArray(256)) }.detail
            assertTrue(first, first.contains("Read @$offset +256"))
            assertTrue(first, first.contains("0x95c1") && first.contains("payload result=-1 at 52/256"))
            val next = assertThrows(UsbIssue::class.java) { file.read(0, ByteArray(256)) }.detail
            assertTrue(next, next.contains("Session lost") && next.contains("payload result=-1"))
            assertEquals(1, pipe.commands)
            assertFalse((first + next).contains(privateName))
        }
    }

    @Test fun validMtpErrorReportsBothCodesWithoutDisablingSession() {
        val pipe = FaultyPipe(true)
        MtpProtocol(pipe).use { protocol ->
            repeat(2) {
                val rejection = assertThrows(MtpError::class.java) { protocol.data(MtpProtocol.STORAGE_IDS) }
                assertEquals(0x2005, rejection.code)
                assertEquals("MTP 0x1004 • response 0x2005", usbFailure(rejection))
            }
            assertEquals(2, pipe.commands)
        }
    }

    @Test fun speedTestAndServerReportBothSidesOfEarlyEndWithoutLeakingNames() {
        val file = RemoteFile(privateName, 8192) { pos, _, _ ->
            if (pos == 0L) 1024 else throw IOException("secret password /$secret/$privateName")
        }
        val root = Directory("/") { listOf(Directory(secret) { listOf(file) }) }
        val events = CopyOnWriteArrayList<String>()
        val failures = LinkedBlockingQueue<String>()
        LoopbackFtp(root, listOf(0), trace = { events.add(it) }) { failures.add(it) }.use { ftp ->
            val error = assertThrows(UsbIssue::class.java) {
                testSpeed(ftp.port, "/$secret/$privateName", 8192)
            }
            assertTrue(error.detail, error.detail.contains("data @0") && error.detail.contains("/8192 bytes"))
            val server = checkNotNull(failures.poll(5, TimeUnit.SECONDS))
            assertTrue(server, server.contains("Read @1024 +7168") && server.contains("IOException"))
            val missing = assertThrows(UsbIssue::class.java) {
                testSpeed(ftp.port, "/$secret/secret password", 10)
            }
            assertTrue(missing.detail, missing.detail.contains("open file") && missing.detail.contains("FTP 550"))
            val log = events.joinToString() + server + error.detail + missing.detail
            assertTrue(log, log.contains("reply 550"))
            for (text in listOf(privateName, secret, "password", "anonymous", "RETR", "PASS")) {
                assertFalse(log, log.contains(text))
            }
        }
    }

    @Test fun partialSamplesAreNormalAndRealFailuresAreDistinct() {
        val file = RemoteFile(privateName, 34L * BLOCK) { _, _, n -> n }
        val failures = CopyOnWriteArrayList<String>()
        LoopbackFtp(Directory("/") { listOf(file) }, listOf(0)) { failures.add(it) }.use { ftp ->
            val result = testSpeed(ftp.port, "/$privateName", 34L * BLOCK)
            assertEquals(32L * BLOCK, result.count)
            assertTrue(failures.toString(), failures.isEmpty())
        }
        val short = RemoteFile(privateName, 90) { _, _, _ -> 0 }
        assertEquals("Read @9 • received 0/81 bytes",
            assertThrows(UsbIssue::class.java) { short.read(9, ByteArray(100)) }.detail)
    }
}
