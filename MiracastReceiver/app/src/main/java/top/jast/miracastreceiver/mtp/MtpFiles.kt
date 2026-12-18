package top.jast.miracastreceiver.mtp

import java.net.URLDecoder
import java.security.MessageDigest

internal fun isMtpInterface(type: Int, subclass: Int, protocol: Int, name: String?) =
    (type == 6 && subclass == 1 && protocol == 1) ||
        (type == 255 && subclass == 255 && protocol == 0 && name.equals("MTP", ignoreCase = true))

internal fun driveName(vendor: Int, product: Int, serial: String?, connection: String): String {
    val key = if (serial.isNullOrBlank()) "port/$connection" else "serial/$serial"
    val hash = MessageDigest.getInstance("SHA-256").digest("$vendor/$product/$key".toByteArray())
    return hash.take(4).joinToString("", prefix = "MTP_") { "%02x".format(it) }
}

/** No path received via FTP is ever passed to the TV filesystem or a USB command. */
internal sealed class Item(val name: String)
internal class Directory(name: String, val list: () -> List<Item>) : Item(name)
internal class RemoteFile(
    name: String,
    val size: Long?,
    val problem: String? = null,
    private val fetch: (Long, ByteArray, Int) -> Int
) : Item(name) {
    fun read(offset: Long, buffer: ByteArray): Int {
        if (size == null || problem != null || offset !in 0..size) throw UsbIssue("Unavailable range @$offset")
        val request = minOf(buffer.size.toLong(), size - offset).toInt()
        if (request == 0) return 0
        val count = try {
            fetch(offset, buffer, request)
        } catch (e: Exception) {
            throw UsbIssue("Read @$offset +$request • ${usbFailure(e)}", e)
        }
        if (count !in 1..request) throw UsbIssue("Read @$offset • received $count/$request bytes")
        return count
    }
}

internal fun safeName(raw: String, used: MutableSet<String>): String {
    val base = raw.replace(Regex("""[\x00-\x1f\x7f/\\]"""), "_").trim()
        .takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "_"
    var candidate = base
    var i = 1
    while (!used.add(candidate)) candidate = "$base (${++i})"
    return candidate
}

internal fun resolvePath(cwd: List<String>, path: String): List<String> {
    val parts = if (path.startsWith('/')) mutableListOf() else cwd.toMutableList()
    for (part in path.split('/')) when (part) {
        "", "." -> Unit
        ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
        else -> {
            if (parts.size >= 128) throw UsbIssue("Path too long")
            parts.add(part)
        }
    }
    return parts
}

/** Some players forward URL escapes to FTP. Decode a single component only after
 * literal lookup fails. Never turn escaped data into navigation or separators. */
private fun decodedName(part: String): String? {
    if ('%' !in part) return null
    val name = try {
        // URLDecoder follows HTML forms. A literal plus in an FTP path is a plus.
        URLDecoder.decode(part.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (name == "." || name == ".." || name.any {
            it == '/' || it == '\\' || it == '\uFFFD' || it.isISOControl()
        }) return null
    return name
}

internal fun Directory.find(path: List<String>, canonical: MutableList<String>? = null): Item? {
    var item: Item = this
    for (part in path) {
        val dir = item as? Directory ?: return null
        val children = dir.list()
        item = children.firstOrNull { it.name == part } ?: run {
            val decoded = decodedName(part) ?: return null
            children.firstOrNull { it.name == decoded } ?: return null
        }
        canonical?.add(item.name)
    }
    return item
}
