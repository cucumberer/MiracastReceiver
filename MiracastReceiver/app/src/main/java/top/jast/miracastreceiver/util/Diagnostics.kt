package top.jast.miracastreceiver.util

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.AtomicFile
import androidx.core.util.writeText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.jast.miracastreceiver.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Explicit events only. Never copy logcat, exception messages, peer IDs, SSIDs, PINs or keys. */
object Diagnostics {
    private val events = ArrayDeque<String>()
    private fun time(ms: Long = System.currentTimeMillis()) =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(ms))

    @Synchronized fun log(event: String) {
        if (events.size >= 80) events.removeFirst()
        events.addFirst("${time()}  $event")
    }

    @Synchronized fun recent() = events.joinToString("\n")

    private val reports = listOf("receiver.crash", "nearby.crash")
    private fun file(context: Context, name: String) = File(context.noBackupFilesDir, name)

    // Keep only the newest summary. Serialize writes, reads and deletion across activity changes.
    private val playbackIO = Dispatchers.IO.limitedParallelism(1)
    private val writer = CoroutineScope(SupervisorJob() + playbackIO)

    // USB errors can occur while only the player and foreground service are visible.
    // Confine history and disk access to the serial writer, including reads and Clear.
    private val usbEvents = ArrayDeque<String>()
    private var usbLoaded = false
    private var usbPending = false
    private fun usbFile(context: Context) = AtomicFile(file(context, "usb-history.txt"))

    private fun loadUsb(context: Context) {
        if (usbLoaded) return
        usbLoaded = true
        runCatching {
            usbFile(context).openRead().bufferedReader().useLines { lines ->
                lines.take(48).forEach { usbEvents.addLast(it.take(320)) }
            }
        }
    }

    internal fun usb(context: Context, event: String, failure: Boolean = false, trace: Boolean = false) {
        val app = context.applicationContext
        val entry = event.replace('\n', ' ').take(290)
        if (!trace) log("USB • $entry")
        val timestamp = System.currentTimeMillis()
        writer.launch {
            loadUsb(app)
            usbEvents.addFirst("${if (failure) "! " else ""}${time(timestamp)}  $entry")
            while (usbEvents.size > 48) usbEvents.removeLast()
            // A player may open and abandon many connections when seeking.
            if (usbPending) return@launch
            usbPending = true
            delay(500)
            usbPending = false
            if (usbEvents.isNotEmpty()) runCatching {
                usbFile(app).writeText(usbEvents.joinToString("\n"))
            }.onFailure { log("Could not save USB log") }
        }
    }

    internal suspend fun usbLog(context: Context): String = withContext(playbackIO) {
        loadUsb(context)
        usbEvents.joinToString("\n")
    }

    internal suspend fun clearUsb(context: Context) = withContext(playbackIO) {
        usbLoaded = true
        usbEvents.clear()
        usbFile(context).delete()
    }

    private fun playbackFile(context: Context) = AtomicFile(file(context, "last-playback.txt"))

    fun savePlayback(context: Context, summary: String) {
        val app = context.applicationContext
        val timestamp = System.currentTimeMillis()
        writer.launch {
            runCatching { playbackFile(app).writeText("${time(timestamp)}\n$summary") }
                .onFailure { log("Could not save playback summary") }
        }
    }

    suspend fun lastPlayback(context: Context): String? = withContext(playbackIO) {
        runCatching { playbackFile(context).readFully().toString(Charsets.UTF_8) }.getOrNull()
    }

    fun clearPlayback(context: Context) {
        val app = context.applicationContext
        writer.launch { runCatching { playbackFile(app).delete() } }
    }

    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return
        val nearby = Build.VERSION.SDK_INT >= 28 && Application.getProcessName().endsWith(":castplus_nearby")
        val role = if (nearby) "Nearby" else "Receiver"
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                runCatching {
                    val report = "${time()} $role ${BuildConfig.VERSION_NAME}\n" +
                        crashFrames(error) + "\n" + recent()
                    file(app, reports[if (nearby) 1 else 0]).writeText(report.take(24000))
                }
            } finally {
                previous.uncaughtException(thread, error)
            }
        }
        log("$role started • Android ${Build.VERSION.SDK_INT} • ${Build.MODEL} • ${BuildConfig.VERSION_NAME}")
    }

    fun hasReport(context: Context) = reports.any { file(context, it).exists() }
    fun clear(context: Context) = reports.forEach { file(context, it).delete() }

    /** Android also records native crashes and ANRs that cannot reach a JVM handler. */
    fun history(context: Context): String = buildString {
        for (name in reports) {
            val report = runCatching { file(context, name).readText() }.getOrNull() ?: continue
            appendLine(report)
        }
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            val manager = context.getSystemService(ActivityManager::class.java)
            manager.getHistoricalProcessExitReasons(context.packageName, 0, 10).forEach {
                val reason = when (it.reason) {
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
                    ApplicationExitInfo.REASON_CRASH -> "JVM crash"
                    ApplicationExitInfo.REASON_ANR -> "ANR"
                    else -> return@forEach
                }
                appendLine("Android history • ${time(it.timestamp)} ${it.processName} $reason (${it.status})")
            }
        }
    }.ifBlank { "No recorded crash." }
}

internal fun crashFrames(error: Throwable): String = buildString {
    generateSequence(error) { it.cause }.take(6).forEach {
        appendLine(it.javaClass.name)
        it.stackTrace.take(16).forEach { frame -> appendLine("  $frame") }
    }
}
