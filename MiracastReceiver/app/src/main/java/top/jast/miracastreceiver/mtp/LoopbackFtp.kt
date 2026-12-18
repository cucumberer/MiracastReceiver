package top.jast.miracastreceiver.mtp

import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

internal val localhost: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
internal const val BLOCK = 1024 * 1024

/** Both control and data sockets are IPv4 loopback only. No outbound connections or writes. */
internal class LoopbackFtp(
    private val root: Directory,
    ports: List<Int> = listOf(21, 2121),
    private val trace: (String) -> Unit = {},
    private val onError: (String) -> Unit = {}
) : Closeable {
    private val server = ports.firstNotNullOfOrNull {
        try { ServerSocket(it, 6, localhost) } catch (_: IOException) { null }
    } ?: throw IOException("FTP ports unavailable")
    val port = server.localPort
    val address get() = if (port == 21) "ftp://127.0.0.1/" else "ftp://127.0.0.1:$port/"
    private val sessions = java.util.Collections.newSetFromMap(ConcurrentHashMap<Session, Boolean>())
    private val sequence = AtomicInteger()

    init {
        thread(name = "MTP FTP", isDaemon = true) {
            while (!server.isClosed) {
                try {
                    val host = server.accept()
                    val session = Session(host)
                    if (host.inetAddress != localhost || sessions.size >= 6) {
                        trace("FTP connection refused • ${sessions.size} active")
                        host.close()
                        continue
                    }
                    sessions.add(session)
                    if (server.isClosed) session.close()
                    thread(name = "MTP client", isDaemon = true) {
                        try {
                            session.serve()
                        } catch (e: IOException) {
                            if (!host.isClosed) trace("FTP control • ${usbFailure(e)}")
                        } finally {
                            session.close()
                            sessions.remove(session)
                        }
                    }
                } catch (e: IOException) {
                    if (!server.isClosed) onError("FTP accept • ${usbFailure(e)}")
                    break
                }
            }
        }
    }

    override fun close() {
        runCatching { server.close() }
        sessions.forEach { it.close() }
    }

    private inner class Session(private val control: Socket) : Closeable {
        private val tag = "FTP #${sequence.incrementAndGet()}"
        @Volatile private var passive: ServerSocket? = null
        @Volatile private var transfer: Socket? = null
        private var cwd = emptyList<String>()
        private var restart = 0L
        private var anonymous = false
        private var loggedIn = false

        override fun close() {
            runCatching { control.close() }
            runCatching { passive?.close() }
            runCatching { transfer?.close() }
        }

        private fun reply(message: String) {
            // Replies may contain paths. Only retain numeric rejection codes.
            if (message.startsWith('5') || message.startsWith("425")) trace("$tag • reply ${message.take(3)}")
            control.getOutputStream().write((message + "\r\n").toByteArray())
        }

        fun serve() {
            control.soTimeout = 300_000
            val reader = control.getInputStream().bufferedReader(Charsets.UTF_8)
            reply("220 TV USB files ready")
            while (!control.isClosed) {
                val line = reader.command() ?: return
                val verb = line.substringBefore(' ').uppercase()
                val arg = line.substringAfter(' ', "")
                try {
                    when (verb) {
                        "QUIT" -> { reply("221 Goodbye"); return }
                        "USER" -> {
                            anonymous = arg.lowercase() in listOf("anonymous", "ftp")
                            loggedIn = false
                            reply(if (anonymous) "331 Anonymous password" else "530 Use anonymous")
                        }
                        "PASS" -> {
                            loggedIn = anonymous
                            reply(if (loggedIn) "230 Read-only login" else "530 Use anonymous")
                        }
                        "SYST" -> reply("215 UNIX Type: L8")
                        "FEAT" -> reply("211-Features\r\n UTF8\r\n EPSV\r\n SIZE\r\n REST STREAM\r\n MLST type*;size*;perm*;\r\n211 End")
                        "OPTS" -> reply(if (arg.startsWith("UTF8", true)) "200 UTF8" else "501 Unsupported option")
                        "NOOP" -> reply("200 OK")
                        else -> if (loggedIn) dispatch(verb, arg) else reply("530 Login first")
                    }
                } catch (e: Exception) {
                    if (control.isClosed) return
                    if (e is SocketException) throw e
                    onError("$tag lookup • ${usbFailure(e)}")
                    reply("550 Cannot access USB item")
                }
            }
        }

        private fun dispatch(verb: String, arg: String) {
            when (verb) {
                "PWD", "XPWD" -> reply("257 \"/${cwd.joinToString("/").replace("\"", "\"\"")}\"")
                "TYPE", "STRU", "MODE" -> reply("200 OK")
                "CWD", "XCWD", "CDUP", "XCUP" -> {
                    val path = resolvePath(cwd, if (verb.endsWith("UP")) ".." else arg)
                    val canonical = mutableListOf<String>()
                    if (root.find(path, canonical) !is Directory) return reply("550 Unknown folder")
                    cwd = canonical
                    reply("250 Folder changed")
                }
                "SIZE" -> {
                    val file = root.find(resolvePath(cwd, arg)) as? RemoteFile
                    reply(if (file?.size == null) "550 Size unavailable" else "213 ${file.size}")
                }
                "REST" -> {
                    restart = 0
                    val offset = arg.toLongOrNull()?.takeIf { it >= 0 } ?: return reply("501 Invalid offset")
                    restart = offset
                    reply("350 Resume at $offset")
                }
                "PASV", "EPSV" -> {
                    passive?.close()
                    val listener = ServerSocket(0, 1, localhost)
                    passive = listener
                    if (control.isClosed) return listener.close()
                    listener.soTimeout = 15_000
                    val p = listener.localPort
                    if (verb == "EPSV") reply("229 Entering Extended Passive Mode (|||$p|)")
                    else reply("227 Entering Passive Mode (127,0,0,1,${p / 256},${p % 256})")
                }
                "MLST" -> {
                    val item = root.find(resolvePath(cwd, arg)) ?: return reply("550 Unknown item")
                    reply("250-Listing\r\n ${item.listing("MLSD")}\r\n250 End")
                }
                "LIST", "NLST", "MLSD" -> {
                    val path = if (verb == "LIST" && arg.startsWith("-")) arg.substringAfter(' ', "") else arg
                    val item = root.find(resolvePath(cwd, path)) ?: return reply("550 Unknown item")
                    val children = if (item is Directory) item.list() else listOf(item)
                    send("listing") { out ->
                        val writer = out.bufferedWriter(Charsets.UTF_8)
                        for (child in children) writer.write(child.listing(verb) + "\r\n")
                        writer.flush()
                    }
                }
                "RETR" -> {
                    val offset = restart
                    restart = 0
                    val file = root.find(resolvePath(cwd, arg)) as? RemoteFile
                    if (file == null) {
                        trace("$tag • file not found • ${arg.length} chars • percent sign ${'%' in arg}")
                        return reply("550 Unknown file")
                    }
                    if (file.problem != null || file.size == null) {
                        onError("$tag • ${file.problem ?: "Size unavailable"}")
                        return reply("550 File cannot be streamed")
                    }
                    trace("$tag • file @$offset of ${file.size}")
                    if (offset > file.size) return reply("551 Offset past end")
                    send("file @$offset") { out -> stream(file, offset, out) }
                }
                "ABOR" -> { passive?.close(); passive = null; restart = 0; reply("225 No transfer") }
                else -> reply("502 Read-only passive FTP")
            }
        }

        private fun send(label: String, block: (OutputStream) -> Unit) {
            val listener = passive ?: return reply("425 Use passive mode")
            reply("150 Opening data connection")
            val start = System.nanoTime()
            fun elapsed() = "${(System.nanoTime() - start) / 1_000_000}ms"
            try {
                listener.use {
                    val socket = it.accept()
                    transfer = socket
                    socket.use { data ->
                        if (control.isClosed || data.inetAddress != localhost) throw SocketException()
                        block(data.getOutputStream())
                    }
                }
                reply("226 Transfer complete")
                trace("$tag $label complete • ${elapsed()}")
            } catch (e: Exception) {
                if (control.isClosed) return
                when {
                    transfer == null -> onError("$tag data connect • ${usbFailure(e)} • ${elapsed()}")
                    // Players close the socket to seek. The speed test also stops at its sample limit.
                    e is SocketException -> trace("$tag $label • client closed • ${elapsed()}")
                    else -> onError("$tag $label • ${usbFailure(e)}")
                }
                if (!control.isClosed) reply("426 Data connection closed")
            } finally {
                passive = null
                transfer = null
            }
        }
    }
}

private fun BufferedReader.command(): String? {
    val line = StringBuilder()
    while (line.length < 8192) {
        when (val c = read()) {
            -1, 0 -> return null
            10 -> return line.toString().removeSuffix("\r")
            else -> line.append(c.toChar())
        }
    }
    throw UsbIssue("FTP command too long")
}

private fun Item.listing(verb: String): String {
    val bytes = (this as? RemoteFile)?.size ?: 0
    return when (verb) {
        "NLST" -> name
        "MLSD" -> when {
            this is Directory -> "type=dir;perm=el; $name"
            this is RemoteFile && size == null -> "type=file; $name"
            else -> "type=file;size=$bytes;perm=r; $name"
        }
        else -> {
            val mode = if (this is Directory) "dr-xr-xr-x" else "-r--r--r--"
            "$mode 1 usb usb $bytes Jan 01  2000 $name"
        }
    }
}

// Overlap one MTP read with the socket write, retaining at most two blocks per player.
private fun stream(file: RemoteFile, start: Long, out: OutputStream) = runBlocking {
    var position = start
    var buffer = ByteArray(BLOCK)
    var spare = ByteArray(BLOCK)
    var n = file.read(position, buffer)
    while (n > 0) {
        position += n
        val next = async(Dispatchers.IO) { file.read(position, spare) }
        out.write(buffer, 0, n)
        n = next.await()
        val previous = buffer
        buffer = spare
        spare = previous
    }
}
