package top.jast.miracastreceiver.mtp

import java.io.Closeable
import java.net.ConnectException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import org.junit.Assert.*
import org.junit.Test

class LoopbackFtpTest {
    private val boundary = 1L shl 32
    private val movie = "MTP_1234abcd/空 白.mkv"
    private val size = boundary + 115
    private val source = RemoteFile("空 白.mkv", size) { offset, bytes, requested ->
        val n = minOf(requested, 8192) // a short, valid USB read
        for (i in 0 until n) bytes[i] = ((offset + i) % 251).toByte()
        n
    }
    private val root = Directory("/") {
        listOf(Directory("MTP_1234abcd") {
            listOf(source, RemoteFile("subs.ass", 5) { _, bytes, n ->
                bytes.fill(33, 0, n)
                n
            })
        }, Directory("MTP_89abcdef") { emptyList() })
    }

    private class Client(port: Int) : Closeable {
        private val socket = Socket(localhost, port).apply { soTimeout = 5000 }
        private val reader = socket.getInputStream().bufferedReader()
        init { expect(220) }
        fun expect(code: Int, cmd: String? = null): String {
            if (cmd != null) socket.getOutputStream().write((cmd + "\r\n").toByteArray())
            val s = reader.readLine()
            assertTrue("Expected $code for $cmd, got $s", s?.startsWith("$code ") == true)
            return s
        }
        fun login() {
            expect(331, "USER anonymous")
            expect(230, "PASS test@localhost")
            expect(200, "TYPE I")
        }
        fun get(cmd: String): ByteArray {
            val host = expect(227, "PASV").substringAfter('(').substringBefore(')').split(',')
            assertEquals(listOf("127", "0", "0", "1"), host.take(4))
            val data = Socket(localhost, 256 * host[4].toInt() + host[5].toInt())
            return data.use {
                it.soTimeout = 5000
                expect(150, cmd)
                val bytes = it.getInputStream().readBytes()
                expect(226)
                bytes
            }
        }
        fun expectClosed() {
            socket.soTimeout = 1000
            try {
                assertNull(reader.readLine())
            } catch (_: SocketException) {
                // Reset and EOF both indicate that the control connection was closed.
            }
        }
        override fun close() = socket.close()
    }

    private fun assertListenerClosed(port: Int) {
        // The JVM may finish closing a descriptor as its blocked accept() unwinds.
        // Even a connection in that window must receive zero bytes, then be refused.
        val deadline = System.nanoTime() + 1_000_000_000L
        do {
            val peer = try {
                Socket(localhost, port)
            } catch (_: ConnectException) {
                return
            } catch (_: SocketException) {
                // A reset can arrive during connect. Still require a final refusal.
                continue
            }
            peer.use {
                it.soTimeout = 1000
                try {
                    assertEquals(-1, it.getInputStream().read())
                } catch (_: SocketException) {
                    // Closed with a reset.
                }
            }
        } while (System.nanoTime() < deadline)
        fail("FTP listener still accepts connections after shutdown")
    }

    @Test fun browsesMultipleDevicesUtf8AndLargeFilesReadOnly() {
        LoopbackFtp(root, listOf(0)).use { ftp ->
            Client(ftp.port).use { client ->
                client.expect(530, "LIST")
                client.expect(530, "USER admin")
                client.login()
                client.expect(502, "STOR movie")
                client.expect(502, "DELE movie")
                client.expect(502, "PORT 127,0,0,1,1,1")
                client.expect(550, "CWD /../../storage")
                client.expect(425, "NLST")
                val devices = String(client.get("NLST"))
                assertEquals("MTP_1234abcd\r\nMTP_89abcdef\r\n", devices)
                client.expect(250, "CWD MTP_1234abcd")
                assertTrue(String(client.get("LIST -la")).contains("$size Jan 01  2000 空 白.mkv"))
                assertTrue(String(client.get("MLSD")).contains("type=file;size=$size;perm=r; 空 白.mkv"))
                assertEquals("213 $size", client.expect(213, "SIZE 空 白.mkv"))
                client.expect(501, "REST -1")
                client.expect(501, "REST 9223372036854775808")
                client.expect(350, "REST ${size + 1}")
                client.expect(551, "RETR 空 白.mkv")
                client.expect(350, "REST ${boundary + 5}")
                val bytes = client.get("RETR 空 白.mkv")
                assertArrayEquals(ByteArray(110) { ((boundary + 5 + it) % 251).toByte() }, bytes)
                assertEquals("!!!!!", String(client.get("RETR subs.ass")))
                client.expect(250, "CDUP")
                client.expect(350, "REST ${boundary - 100}")
                assertArrayEquals(ByteArray(215) { ((boundary - 100 + it) % 251).toByte() },
                    client.get("RETR /$movie"))
                client.expect(350, "REST $size")
                assertTrue(client.get("RETR $movie").isEmpty())
            }
        }
    }

    @Test fun benchmarkMeasuresPartialAndRandomReadsAcrossFourGiB() {
        LoopbackFtp(root, listOf(0)).use {
            val result = testSpeed(it.port, "/$movie", size)
            assertEquals(32L * BLOCK, result.count)
            assertTrue(result.nanos > 0)
            assertEquals(3, result.seekMillis.size)
            assertTrue(result.largeSeek)
            assertTrue(result.summary().contains("Mbps"))
        }
    }

    @Test fun nestedBracketsSpacesAndEncodedUrlsWorkWithLargeSeeks() {
        fun urlPart(name: String) = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20").replace("%2B", "+")
        val folder = "[Group] " + "Long folder name  ".repeat(12) + "[Season 1]"
        val title = "[字幕] " + "Long episode name ".repeat(11) + "[1080p][x264 10bit] [A+B].mkv"
        val file = RemoteFile(title, size) { offset, bytes, count ->
            for (i in 0 until count) bytes[i] = ((offset + i) % 251).toByte()
            count
        }
        val top = Directory("/") { listOf(Directory(folder) { listOf(file) }) }
        val escaped = urlPart(title)
        LoopbackFtp(top, listOf(0)).use { ftp ->
            Client(ftp.port).use { client ->
                client.login()
                assertTrue(String(client.get("LIST")).endsWith("$folder\r\n"))
                client.expect(250, "CWD " + urlPart(folder))
                assertEquals("257 \"/$folder\"", client.expect(257, "PWD"))
                assertEquals("$title\r\n", String(client.get("NLST")))
                for (path in listOf(title, escaped, "/$folder/$title", "/"+urlPart(folder)+"/$escaped")) {
                    assertEquals("213 $size", client.expect(213, "SIZE $path"))
                    val beyond = boundary + 7
                    client.expect(350, "REST $beyond")
                    assertArrayEquals(ByteArray(108) { ((beyond + it) % 251).toByte() }, client.get("RETR $path"))
                }
            }
            assertTrue(testSpeed(ftp.port, "/$folder/$title", size).largeSeek)
        }
    }

    @Test fun literalNamesTakePriorityAndEscapesCannotChangeDirectories() {
        val names = listOf("a b", "a%20b", "a+b", "[test]", "x%y", "safe", "other")
        val top = Directory("/") { names.map { Directory(it) { emptyList() } } }
        for (name in names) assertEquals(name, top.find(listOf(name))?.name)
        assertEquals("a%20b", top.find(listOf("a%2520b"))?.name)
        assertEquals("[test]", top.find(listOf("%5Btest%5d"))?.name)
        for (invalid in listOf("%255Btest%255D", "%", "%GG", "%2e%2e", "safe%2f..%2fother", "x%00y", "%FF")) {
            assertNull(top.find(listOf(invalid)))
        }
    }

    @Test fun stoppingWithPendingPassiveTransferClosesBothSockets() {
        LoopbackFtp(root, listOf(0)).use { ftp ->
            Client(ftp.port).use { client ->
                client.login()
                val port = client.expect(229, "EPSV").substringAfter("(|||").substringBefore('|').toInt()
                client.expect(150, "RETR $movie")
                ftp.close()
                client.expectClosed()
                assertListenerClosed(port)
                assertListenerClosed(ftp.port)
            }
        }
    }

    @Test fun earlyEndIsAnErrorAndOccupiedPortFallsBack() {
        val missing = RemoteFile("gone", 99) { _, _, _ -> 0 }
        assertThrows(java.io.IOException::class.java) { missing.read(1, ByteArray(100)) }
        ServerSocket(0, 1, localhost).use { occupied ->
            val ftp = LoopbackFtp(root, listOf(occupied.localPort, 0))
            val bound = ftp.port
            assertNotEquals(occupied.localPort, bound)
            assertEquals("ftp://127.0.0.1:$bound/", ftp.address)
            ftp.close()
            assertListenerClosed(bound)
        }
    }
}
