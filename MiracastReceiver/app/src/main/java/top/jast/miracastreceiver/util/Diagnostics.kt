package top.jast.miracastreceiver.util

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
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
