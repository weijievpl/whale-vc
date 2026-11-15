package com.rvc.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Small, process-local crash/lifecycle flight recorder. It never controls audio or
 * inference; it only preserves evidence before Android kills this process.
 */
object RvcDiagnostics {
    private const val MAX_EVENTS = 200
    private val lock = ReentrantLock()
    private val events = ArrayDeque<String>(MAX_EVENTS)
    @Volatile private var app: Application? = null

    fun install(application: Application) {
        app = application
        record("Application.onCreate pid=${android.os.Process.myPid()}")
        exportHistoricalExitReasons(application)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            writeCrash("uncaught thread=${thread.name}", throwable)
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun record(event: String) {
        val line = "${stamp()} $event"
        lock.withLock {
            if (events.size == MAX_EVENTS) events.removeFirst()
            events.addLast(line)
        }
    }

    fun flushTimeline(reason: String) {
        val context = app ?: return
        val body = buildString {
            append("reason=").append(reason).append('\n')
            append(snapshot())
        }
        writeBoth(context, "lifecycle_timeline.txt", body)
    }

    fun latestExitSummary(context: Context): String {
        val file = File(context.filesDir, "exit_info.txt")
        return file.takeIf { it.isFile }?.readLines()?.firstOrNull()?.take(120) ?: "暂无历史退出记录"
    }

    private fun exportHistoricalExitReasons(application: Application) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val text = buildString {
            val am = application.getSystemService(ActivityManager::class.java)
            val entries = runCatching {
                am.getHistoricalProcessExitReasons(application.packageName, 0, 5)
            }.getOrDefault(emptyList())
            if (entries.isEmpty()) append("no historical process exit reasons\n")
            entries.forEachIndexed { index, info ->
                append("#").append(index)
                    .append(" reason=").append(info.reason)
                    .append(" subreason=").append(info.description ?: "")
                    .append(" status=").append(info.status)
                    .append(" timestamp=").append(info.timestamp)
                    .append('\n')
                runCatching {
                    info.traceInputStream?.bufferedReader()?.use { it.readText().take(4096) }
                }.getOrNull()?.takeIf { it.isNotBlank() }?.let {
                    append("trace:\n").append(it).append('\n')
                }
            }
        }
        writeBoth(application, "exit_info.txt", text)
    }

    private fun writeCrash(prefix: String, throwable: Throwable) {
        val context = app ?: return
        val text = buildString {
            append(prefix).append('\n')
            append(android.util.Log.getStackTraceString(throwable)).append('\n')
            append("timeline:\n").append(snapshot())
        }
        writeBoth(context, "last_crash.txt", text)
    }

    private fun snapshot(): String = lock.withLock { events.joinToString("\n", postfix = "\n") }
    private fun stamp(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

    private fun writeBoth(context: Context, name: String, body: String) {
        runCatching { File(context.filesDir, name).writeText(body) }
        runCatching {
            val out = File("/sdcard/RVC_UI_Audit/$name")
            out.parentFile?.mkdirs(); out.writeText(body)
        }
    }
}

class RvcApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        RvcDiagnostics.install(this)
    }
}
