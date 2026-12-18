package top.jast.miracastreceiver.mtp

import java.io.IOException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import org.junit.Assert.*
import org.junit.Test

class MtpDriveTest {
    private val boundary = 1L shl 32

    /** Scripted Android responder with one storage, a directory and an MKV. */
    private class Tablet(
        val size: Long, val supports64: Boolean = true, val sizeProperty: Boolean = true,
        val folder: String = "Movies", val movie: String = "字幕 test.mkv"
    ) : BulkPipe {
        override val packetSize = 64
        val offsets = mutableListOf<Long>()
        val pending = ArrayDeque<ByteArray>()
        var failId = false
        var closed = false
        var closeSent = false

        private fun ByteBuffer.text(s: String) {
            put((s.length + 1).toByte())
            put(s.toByteArray(Charsets.UTF_16LE))
            putShort(0)
        }

        override fun write(command: ByteArray) {
            assertTrue(pending.isEmpty())
            val c = command.littleEndian()
            assertEquals(command.size, c.int)
            assertEquals(1, c.u16())
            val op = c.u16()
            val id = c.int
            val data = ByteArray(1024).littleEndian()
            var status = 0x2001
            when (op) {
                0x1002 -> { assertEquals(0, id); assertEquals(1, c.int) }
                0x1003 -> closeSent = true
                0x1001 -> {
                    data.position(8)
                    data.text("android")
                    data.putShort(0).putInt(2).putShort(0x9803.toShort())
                    data.putShort(if (supports64) 0x95c1.toShort() else 0x101b.toShort())
                }
                0x1004 -> data.putInt(1).putInt(123)
                0x1005 -> { data.position(26); data.text("Tablet") }
                0x1007 -> {
                    assertEquals(123, c.int)
                    assertEquals(0, c.int)
                    val parent = c.int
                    assertTrue(parent == -1 || parent == 1)
                    data.putInt(1).putInt(if (parent == -1) 1 else 2)
                }
                0x1008 -> {
                    val dir = c.int == 1
                    data.putInt(123).putShort(if (dir) 0x3001 else 0x3000).putShort(0)
                    data.putInt(if (dir) 0 else size.coerceAtMost(0xffffffffL).toInt())
                    data.position(52)
                    data.text(if (dir) folder else movie)
                }
                0x9803 -> {
                    assertEquals(2, c.int)
                    assertEquals(0xdc04, c.int)
                    if (sizeProperty) data.putLong(size) else status = 0x2005
                }
                0x101b, 0x95c1 -> {
                    assertEquals(supports64, op == 0x95c1)
                    assertEquals(2, c.int)
                    val low = c.u32()
                    val offset = if (supports64) low or (c.u32() shl 32) else low
                    offsets.add(offset)
                    val count = c.int
                    assertTrue(offset + count <= size)
                    repeat(minOf(count, 193)) { data.put(((offset + it) % 251).toByte()) }
                }
                else -> error("Unexpected USB command")
            }
            fun header(type: Int, code: Int, n: Int): ByteArray = ByteArray(12).apply {
                littleEndian().putInt(12 + n).putShort(type.toShort()).putShort(code.toShort())
                    .putInt(if (failId) id + 1 else id)
            }
            if (data.position() > 0) {
                val n = data.position()
                val packet = header(2, op, n) + data.array().copyOf(n)
                val first = if (op == 0x1001) 12 else minOf(packet.size, packetSize)
                pending.add(packet.copyOf(first))
                if (packet.size > first) pending.add(packet.copyOfRange(first, packet.size))
                pending.add(ByteArray(0))
            }
            pending.add(header(3, status, 0))
        }

        override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
            val packet = pending.remove()
            assertTrue(packet.size <= count)
            packet.copyInto(bytes, offset)
            return packet.size
        }
        override fun close() { closed = true }
    }

    private fun MtpDrive.movie() = root.find(listOf("Tablet", "Movies", "字幕 test.mkv")) as RemoteFile

    @Test fun longMtpNamesSurviveSplitMetadataAndRealFtpSpeedTest() {
        // MTP strings contain a single-byte UTF-16 unit count including the final NUL.
        val folder = "[Series]  ".padEnd(243, 'A') + " [Season 1]"
        val movie = "[字幕] Long episode  ".padEnd(242, 'B') + " [1080p].mkv"
        assertEquals(254, folder.length)
        assertEquals(254, movie.length)
        val tablet = Tablet(4096, folder = folder, movie = movie)
        MtpDrive("MTP_12345678", MtpProtocol(tablet)).use { drive ->
            val root = Directory("/") { listOf(drive.root) }
            val path = "/MTP_12345678/Tablet/$folder/$movie"
            val item = root.find(resolvePath(emptyList(), path)) as RemoteFile
            assertEquals(movie, item.name)
            LoopbackFtp(root, listOf(0)).use {
                assertEquals(tablet.size, testSpeed(it.port, path, tablet.size).count)
            }
        }
    }

    @Test fun objectSizeAndPartialReadsUseBothWordsAndRespectEndOfFile() {
        val tablet = Tablet(boundary + 987)
        MtpDrive("MTP_12345678", MtpProtocol(tablet)).use {
            val file = it.movie()
            assertEquals(boundary + 987, file.size)
            val bytes = ByteArray(1024)
            assertEquals(193, file.read(boundary + 8, bytes))
            assertEquals(((boundary + 8) % 251).toByte(), bytes[0])
            assertEquals(3, file.read(boundary + 984, bytes))
            assertEquals(0, file.read(boundary + 987, bytes))
            assertEquals(listOf(boundary + 8, boundary + 984), tablet.offsets)
        }
        assertTrue(tablet.closeSent && tablet.closed)
    }

    @Test fun ordinaryResponderCanReadPastSignedIntLimitWithStandardOp() {
        val tablet = Tablet(3L * 1024 * BLOCK, supports64 = false, sizeProperty = false)
        MtpDrive("MTP", MtpProtocol(tablet)).use {
            assertEquals(1, it.movie().read(tablet.size - 1, ByteArray(3)))
            assertEquals(listOf(tablet.size - 1), tablet.offsets)
        }
    }

    @Test fun unknownLargeSizeAndMissing64BitSupportFailWithoutWrapping() {
        for (tablet in listOf(Tablet(boundary + 73, sizeProperty = false), Tablet(boundary + 12, false))) {
            MtpDrive("MTP", MtpProtocol(tablet)).use {
                val file = it.movie()
                assertNotNull(file.problem)
                if (!tablet.sizeProperty) assertTrue(file.problem!!.contains("0x9803 • response 0x2005"))
                assertThrows(IOException::class.java) { file.read(0, ByteArray(5)) }
                assertTrue(tablet.offsets.isEmpty())
            }
        }
    }

    @Test fun wrongTransactionDisablesFurtherCommands() {
        val tablet = Tablet(42).also { it.failId = true }
        MtpProtocol(tablet).use {
            assertThrows(IOException::class.java) { it.open() }
            assertThrows(IOException::class.java) { it.open() }
        }
        assertTrue(tablet.closed)
        assertFalse(tablet.closeSent)
    }

    @Test fun devicesAndNamesAreIsolated() {
        assertTrue(isMtpInterface(6, 1, 1, null))
        assertTrue(isMtpInterface(255, 255, 0, "MTP"))
        assertFalse(isMtpInterface(255, 255, 0, "Other"))
        assertFalse(isMtpInterface(8, 6, 80, "USB"))
        val label = driveName(1, 2, "private", "one")
        assertTrue(label.matches(Regex("MTP_[a-f0-9]{8}")))
        assertEquals(label, driveName(1, 2, "private", "two"))
        assertNotEquals(driveName(1, 2, null, "one"), driveName(1, 2, null, "two"))
        val used = mutableSetOf<String>()
        assertEquals("_", safeName("..", used))
        assertEquals("_ (2)", safeName("/", used))
        assertEquals("a__b", safeName("a\r\nb", used))
        assertEquals(listOf("movie"), resolvePath(listOf("folder"), "../../../../movie"))
    }
}
