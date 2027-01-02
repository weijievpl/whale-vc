package com.rvc.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Looper
import android.media.AudioManager
import android.content.Intent
import androidx.core.content.FileProvider
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
    private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "rvc-diagnostics-io").apply { isDaemon = true }
    }
    @Volatile private var app: Application? = null

    fun install(application: Application) {
        app = application
        record("Application.onCreate pid=${android.os.Process.myPid()}")
        ioExecutor.execute {
            // 上屏的话都翻成了人话，原话记在这里，诊断报告里查得到。翻译表的几十条正则也顺便在后台先建好。
            PlainWords.keepOriginal = { record("原话：$it") }
            runCatching { exportHistoricalExitReasons(application) }
                .onFailure { record("Historical exit export failed: ${it.javaClass.simpleName}") }
        }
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

    /** 最近的事件，旧的在前。 */
    fun recentEvents(): List<String> = lock.withLock { events.toList() }

    fun flushTimeline(reason: String) {
        val context = app ?: return
        val body = buildString {
            append("reason=").append(reason).append('\n')
            append(snapshot())
        }
        writeBoth(context, "lifecycle_timeline.txt", body)
    }

    fun latestExitSummary(context: Context): String {
        return runCatching { File(context.filesDir, "exit_info.txt").readLines().firstOrNull()?.take(120) }.getOrNull() ?: "暂无历史退出记录"
    }

    fun exportBundle(context: Context): Boolean = runCatching {
        val outDir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        val zip = File(outDir, "rvc_diagnostics.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            listOf("exit_info.txt", "last_crash.txt", "lifecycle_timeline.txt").forEach { name ->
                // 私有目录那份每次都会写；手机存储里那份没给权限就写不进去。
                val src = File(context.filesDir, name)
                zos.putNextEntry(ZipEntry(name))
                if (src.isFile) src.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        shareZip(context, zip)
    }.getOrDefault(false)

    /**
     * 【v224.2 / 一键自检】把任意 zip 用系统分享发出去。
     *
     * 抽出来是因为「导出诊断」只能发固定的三件套，而一键自检要把
     * 8 个文件（离线跑 / 设备 / 引擎 / 音频路径 / 环境快照）一起发。
     * 文件必须落在 cacheDir/diagnostics/ 下 —— 那是 FileProvider 唯一的授权路径
     * （见 res/xml/diagnostic_paths.xml），放别处会抛 IllegalArgumentException。
     */
    fun shareZip(context: Context, zip: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", zip)
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"; putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "导出诊断报告").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    /** Copy the Markdown telemetry report to clipboard, save under cache/external files, and share. */
    fun exportTelemetryMarkdown(context: Context, markdown: String): Boolean = runCatching {
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("鲸变诊断报告", markdown))
        val outDir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        val reportFile = File(outDir, "whalevc_diagnostics.md")
        reportFile.writeText(markdown, Charsets.UTF_8)
        runCatching {
            context.getExternalFilesDir(null)?.let { extDir ->
                File(extDir, "whalevc_diagnostics.md").writeText(markdown, Charsets.UTF_8)
            }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", reportFile)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "鲸变诊断报告")
            putExtra(Intent.EXTRA_TEXT, markdown)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(share, "分享诊断报告")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    }.getOrDefault(false)

    /** 每次回到前台记一笔。这两样要问系统的音频服务，它卡住时不能让主线程陪着等。 */
    fun recordAudioEnvironment(context: Context) = audioLane.run {
        val am = context.getSystemService(AudioManager::class.java)
        record("audio micMute=${am.isMicrophoneMute} mode=${am.mode}")
    }

    private val audioLane = AudioLane("whale-audio-note") { Looper.myLooper() == Looper.getMainLooper() }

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
                    info.traceInputStream?.use { BoundedStreams.readUpTo(it, 4096).toString(Charsets.UTF_8) }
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
        // 【性能 P4】最先触发启动期配置文件的后台读盘，避免随后 ViewModel 初始化在主线程同步等盘。
        AppPrefs.warmUp(this)
        RvcDiagnostics.install(this)
        // 音效槽在后台线程从私有目录恢复，灵动岛与设置页立即看到真实槽位。
        com.rvc.app.soundboard.SoundboardLibrary.restoreInBackground(this)
        // RoleManager.scanRoles performs the same recovery under recoveryLock on Dispatchers.IO;
        // do not repeat filesystem recovery on Android's main application-start thread.
    }
    override fun onTrimMemory(level: Int) {
        RvcDiagnostics.record("Application.onTrimMemory level=$level")
        // 界面看不见了：放掉不在屏幕上的图片，内存留给变声引擎；正在显示的由界面自己拿着，回来不用重新解码。
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            RoleCovers.clear()
            AuthorFaces.clear()
        }
        // 光是切到别的应用不算：用户多半就在那边跟 AI 说话。真的缺内存才把试变声留着的模型放掉。
        if (level != android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) com.rvc.app.nativeengine.WarmShelf.trial.drop()
        super.onTrimMemory(level)
    }
}
