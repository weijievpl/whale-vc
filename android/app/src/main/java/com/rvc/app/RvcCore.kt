package com.rvc.app

import android.content.Context
import android.os.Build
import java.io.File

/** Application services shared by the UI and audio pipeline. */
class RvcCore(applicationContext: Context) {
    private val ctx = applicationContext.applicationContext

    companion object {
        const val DEFAULT_INDEX_RATE = 0.2f
    }

    val prefs = AppPrefs.of(ctx, PrefStore.MAIN)
    val appContext: Context get() = ctx
    val filesDir: File get() = ctx.filesDir

    /** Retain a single Android log entry point for audio and UI diagnostics. */
    fun logNative(msg: String) {
        android.util.Log.i("RvcGain", msg)
    }

    fun nativeLibDir(): String = try {
        ctx.applicationInfo.nativeLibraryDir
    } catch (_: Exception) {
        "?"
    }

    /** Resolve the currently selected legacy ONNX model for read-only storage diagnostics. */
    fun onnxModelDir(): File? {
        val id = RoleManager.currentRoleId(prefs)
        if (id != null) {
            val dir = RoleManager.resolveRoleDir(filesDir, id)
            if (dir != null && File(dir, "hutao.onnx").isFile) return dir
        }
        return OrtQnnProbe.findModelDir(filesDir)
    }

    fun needsAllFilesAccess(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        if (android.os.Environment.isExternalStorageManager()) return false
        val dir = onnxModelDir() ?: return true
        val inPrivate = runCatching { dir.canonicalPath.startsWith(filesDir.canonicalPath) }.getOrDefault(false)
        return !inPrivate
    }

    fun storageAccessProblem(): String? {
        if (needsAllFilesAccess()) {
            return "缺少「所有文件访问」权限，无法读取外部模型文件（/sdcard/models）。请点击下方按钮前往授权后重试。"
        }
        val dir = onnxModelDir()
        if (dir != null) {
            val probe = listOf("rmvpe.onnx", "hutao.onnx").map { File(dir, it) }.firstOrNull { it.isFile }
            if (probe != null) {
                val readable = runCatching { probe.inputStream().use { it.read() }; true }.getOrDefault(false)
                if (!readable) return "无法读取模型文件 ${probe.name}（系统拒绝访问 EACCES）。请确认已开启「所有文件访问」权限后重试。"
            }
        }
        val models = File(android.os.Environment.getExternalStorageDirectory(), "models")
        if (models.exists() && !models.canRead()) return "模型目录 /sdcard/models 无法读取，请开启「所有文件访问」权限后重试。"
        return null
    }

    fun allFilesAccessIntent(): android.content.Intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        android.content.Intent(
            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            android.net.Uri.parse("package:${ctx.packageName}"),
        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    } else {
        android.content.Intent(
            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            android.net.Uri.parse("package:${ctx.packageName}"),
        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun rnNoiseEnabled(): Boolean = prefs.getBoolean("rnnoise_enabled", true)

    /** 降噪档位。没选过时是 AI 档（模型没下载就先按轻度跑）；旧版里关掉过降噪的保持关闭。 */
    fun denoiseLevel(): DenoiseLevel = DenoiseLevel.saved(prefs.getString(DenoiseLevel.KEY, null), rnNoiseEnabled())

    fun tailGateEnabled(): Boolean = prefs.getBoolean(com.rvc.app.audio.TailGate.KEY, true)

    /** 「人声检测」和「环境音」存在哪里。 */
    internal val micHabits: MicHabits.Shelf = object : MicHabits.Shelf {
        override fun speechOnly() = prefs.getBoolean(MicHabits.KEY_SPEECH_ONLY, false)
        override fun ambient() = MicHabits.within(prefs.getFloat(MicHabits.KEY_AMBIENT, 0f))
        override fun saveSpeechOnly(on: Boolean) = prefs.edit().putBoolean(MicHabits.KEY_SPEECH_ONLY, on).apply()
        override fun saveAmbient(share: Float) = prefs.edit().putFloat(MicHabits.KEY_AMBIENT, share).apply()
    }

    /** 开着人声检测就把它的模型装好；装不上时先按音量判断。不在界面线程上调用。 */
    fun armSpeechDetector() {
        MicHabits.live.arm(micHabits) { com.rvc.app.nativeengine.NativeModelStore().resolveSileroVad(filesDir) }
            ?.let { RvcDiagnostics.record("人声检测没装上：${it.javaClass.simpleName}") }
    }

    /**
     * 按存下的档位把降噪备好，返回真正在用的那一档。AI 档头一次要读模型、建会话，不在界面线程和实时线程上调用。
     * 收麦这一头另外两项（人声检测、环境音）也在这时候放回总线：每次开始变声都会走到这里。
     */
    fun prepareDenoise(retry: Boolean = false): DenoiseLevel {
        MicHabits.live.restore(micHabits)
        armSpeechDetector()
        val wanted = denoiseLevel()
        val model = if (wanted == DenoiseLevel.AI) com.rvc.app.nativeengine.NativeModelStore().resolveGtcrn(filesDir) else null
        return AudioMixBus.applyDenoise(wanted, model, retry)
    }

    /** AudioSource is configurable for diagnostics; defaults to MIC. */
    fun captureAudioSource(): Int = prefs.getInt("capture_audio_source", android.media.MediaRecorder.AudioSource.MIC)
    fun setCaptureAudioSource(src: Int) { prefs.edit().putInt("capture_audio_source", src).apply() }
    fun captureEncoding(): Int = android.media.AudioFormat.ENCODING_PCM_16BIT

    /** 前级（采集线程）机架配置；【声学 B1】拆分时只含高通 + 门。 */
    fun rackJsonSafe(): String {
        return EchidnaRack.captureJson(EchidnaRack.fromPreferences(prefs))
    }

    /** 【声学 B1】后级（合成线程）机架配置。 */
    fun rackPostJsonSafe(): String = EchidnaRack.fromPreferences(prefs).toPostJson()

    fun appVersionName(): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0.0.0"
    } catch (_: Exception) {
        "0.0.0"
    }

    fun compareVersion(a: String, b: String): Int {
        val pa = a.split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    fun extract(src: String, dst: File) {
        if (!dst.exists()) dst.mkdirs()
        ctx.assets.list(src)?.forEach { name ->
            val full = "$src/$name"
            val child = File(dst, name)
            val isDir = try { ctx.assets.open(full).use { }; false } catch (_: Exception) { true }
            if (isDir) extract(full, child)
            else if (!child.exists()) ctx.assets.open(full).use { ins -> child.outputStream().use { ins.copyTo(it) } }
        }
    }
}
