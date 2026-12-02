package com.rvc.app

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File

/**
 * P1 抽取:RVC 业务核心(纯逻辑,不依赖 Activity/View)。
 *
 * 所有 Python/QNN 桥调用 + root/系统工具集中在此,
 * MainActivity(手写 View UI)与未来 Compose ViewModel 共用。
 *
 * 设计原则:
 * - 每个方法返回数据,不碰 UI(播放/进度/弹窗由调用方负责);
 * - Context 只取 applicationContext(防 Activity 泄漏);
 * - 行为与原 MainActivity 内联实现完全等价。
 */
class RvcCore(applicationContext: Context) {

    private val ctx = applicationContext.applicationContext

    companion object {
        /** 音色索引默认强度。实测（动态 ContentVec 整段口径，gamma/EQ 开）：
         *  0→0.8507 / 0.20→0.8870(最优) / 0.35→0.8854 / 0.50→0.8829 / 0.75 更差。
         *  4 万帧子集索引密度只有原始 23%，P9 官方的 0.75 在本机过冲。 */
        const val DEFAULT_INDEX_RATE = 0.2f
    }

    val prefs = ctx.getSharedPreferences("rvc_prefs", Context.MODE_PRIVATE)
    val appContext: Context get() = ctx
    val filesDir: File get() = ctx.filesDir

    // ---------------- Python 桥 ----------------

    fun ensurePy() {
        if (!Python.isStarted()) Python.start(AndroidPlatform(ctx))
    }

    private fun py() = Python.getInstance().getModule("rvc_api")

    private fun uid() = android.os.Process.myUid()

    fun nativeLibDir(): String =
        try { ctx.applicationInfo.nativeLibraryDir } catch (e: Exception) { "?" }

    /** 预载默认 fcpe 管线(hubert+fcpe+gen 常驻)。 */
    fun pyPreloadDefault() {
        ensurePy()
        py().callAttr("preload_default", nativeLibDir(), filesDir.absolutePath,
            uid(), false, RoleManager.effectiveSoc())
    }

    /** 现场加载 F0 提取器(rmvpe 等)。 */
    fun pyInitF0(m: String) {
        ensurePy()
        py().callAttr("init_f0", nativeLibDir(), filesDir.absolutePath,
            uid(), m, false, RoleManager.effectiveSoc())
    }

    /** 3 模型全检。返回结果文本。 */
    fun pySelfTestAll(profile: Boolean): String {
        ensurePy()
        return py().callAttr("self_test_all", nativeLibDir(), filesDir.absolutePath,
            uid(), profile, "/sdcard/rvc_exp").toString()
    }

    /** 全链路自检。返回结果文本。 */
    fun pySelfTestFull(profile: Boolean): String {
        ensurePy()
        return py().callAttr("self_test_full", nativeLibDir(), filesDir.absolutePath,
            uid(), profile, "/sdcard/rvc_exp").toString()
    }

    /** ② 拆分测速(z_producer + dec_short 滑窗)。 */
    fun pySelfTestRoute2(profile: Boolean): String {
        ensurePy()
        return py().callAttr("self_test_route2", nativeLibDir(), filesDir.absolutePath,
            uid(), profile, "/sdcard/rvc_exp").toString()
    }

    /** iSTFT dec 块级流式自测。 */
    fun pySelfTestRoute2Istft(profile: Boolean, f0m: String, br: Float): String {
        ensurePy()
        return py().callAttr("self_test_route2_istft", nativeLibDir(), filesDir.absolutePath,
            uid(), profile, "/sdcard/rvc_exp", f0m, br).toString()
    }

    /** 模拟实时:参考音频 → 实时链路,返回 40k PCM float 字节。 */
    fun pyProcessStreamV2Ref(
        profile: Boolean, key: Int, rms: Float, idx: Float, prot: Float, f0m: String,
    ): ByteArray {
        ensurePy()
        return py().callAttr("process_stream_v2_ref", nativeLibDir(), filesDir.absolutePath,
            uid(), profile, key, rms, idx, prot, f0m).toJava(ByteArray::class.java)
    }

    /** M2 内存链路验证。 */
    fun pySelfTestLiveIo(profile: Boolean): String {
        ensurePy()
        return py().callAttr("self_test_live_io", nativeLibDir(), filesDir.absolutePath,
            uid(), profile).toString()
    }

    /** M2 实时:16k 录音字节 → 变声,返回 40k PCM float 字节。 */
    fun pyProcessAudio(
        profile: Boolean, inBytes: ByteArray,
        key: Int, rms: Float, idx: Float, prot: Float, f0m: String,
    ): ByteArray {
        ensurePy()
        return py().callAttr("process_audio", nativeLibDir(), filesDir.absolutePath,
            uid(), inBytes, profile, key, rms, idx, prot, f0m).toJava(ByteArray::class.java)
    }

    /** 创建流式会话(测延迟/实时链路)。 */
    fun pyStreamCreate(
        profile: Boolean, key: Int, rms: Float, idx: Float, prot: Float,
        block: Int, nb: Int, roleDir: String? = RoleManager.currentRoleDir(filesDir, prefs),
    ) {
        ensurePy()
        // 【OPT-B】流式块长/前瞻可调（Debug prefs，默认 37/12=原版行为）
        val streamB = prefs.getInt("stream_b", 37)
        val streamFuture = if (nb == 12) prefs.getInt("stream_future", 12) else nb
        android.util.Log.i("RvcOptA", "pyStreamCreate B=" + streamB + " future=" + streamFuture)
        py().callAttr("stream_create", nativeLibDir(), filesDir.absolutePath,
            uid(), profile, key, rms, idx, prot, block, streamFuture,
            roleDir, RoleManager.effectiveSoc(), streamB)
    }

    /** App 内录音试听：48k fp32 输入块 → 40k fp32 输出块。 */
    fun pyStreamPush(audioBytes: ByteArray): ByteArray {
        ensurePy()
        return py().callAttr("stream_push", audioBytes).toJava(ByteArray::class.java)
    }

    /** 停止试听时释放 Python 侧流状态；不触碰系统音频或 HAL。 */
    fun pyStreamStop() {
        if (!Python.isStarted()) return
        py().callAttr("stream_reset")
    }

    /** 测稳态 T_proc,返回毫秒。 */
    fun pyStreamMeasureLatency(): Double {
        ensurePy()
        return py().callAttr("stream_measure_latency", 4).toDouble()
    }

    // ---------------- ONNX 角色后端（无需 QNN context binary） ----------------

    private fun pyOnnx() = Python.getInstance().getModule("onnx_role")

    /**
     * ONNX 角色模型目录。
     *
     * 【v0.3.1】优先用"当前选中的模型"（可能是 /sdcard/models/任意名字），
     * 没有再回落到硬编码的 /sdcard/models/胡桃。
     * 这样模型页点哪个，引擎就加载哪个 —— 之前两套路径不一致，
     * 会出现"界面显示 A、实际跑 B"的错配。
     */
    fun onnxModelDir(): File? {
        val id = RoleManager.currentRoleId(prefs)
        if (id != null) {
            val d = RoleManager.resolveRoleDir(filesDir, id)
            if (d != null && File(d, "hutao.onnx").isFile) return d
        }
        return OrtQnnProbe.findModelDir(filesDir)
    }

    /**
     * 【v0.4.18a / S3 重装自愈 + Android 11+ FUSE 修复】诊断外部模型存储的可达性。
     * Android 11+ 上仅靠 `File.canRead()` 会误判通过（FUSE 允许 stat/readdir 目录），
     * 但 C++ ONNX Runtime open(`.onnx`) 时仍会抛 `errno 13 (EACCES)`。
     * 因此当选中的模型位于外部存储（非应用私有 filesDir）时，必须显式校验
     * `Environment.isExternalStorageManager()` 并试读 1 字节。
     * 返回 null = 存储可读；否则返回给用户看的引导文案。
     */
    fun needsAllFilesAccess(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return false
        if (android.os.Environment.isExternalStorageManager()) return false
        val dir = onnxModelDir() ?: return true
        val inPrivate = runCatching {
            dir.canonicalPath.startsWith(filesDir.canonicalPath)
        }.getOrDefault(false)
        return !inPrivate
    }

    fun storageAccessProblem(): String? {
        if (needsAllFilesAccess()) {
            return "缺少「所有文件访问」权限，无法读取外部模型文件（/sdcard/models）。请点击下方按钮前往授权后重试。"
        }
        val dir = onnxModelDir()
        if (dir != null) {
            val probe = listOf("rmvpe.onnx", "hutao.onnx")
                .map { File(dir, it) }
                .firstOrNull { it.isFile }
            if (probe != null) {
                val readable = runCatching {
                    probe.inputStream().use { it.read() }
                    true
                }.getOrDefault(false)
                if (!readable) {
                    return "无法读取模型文件 ${probe.name}（系统拒绝访问 EACCES）。请确认已开启「所有文件访问」权限后重试。"
                }
            }
        }
        val models = File(
            android.os.Environment.getExternalStorageDirectory(), "models")
        if (models.exists() && !models.canRead()) {
            return "模型目录 /sdcard/models 无法读取，请开启「所有文件访问」权限后重试。"
        }
        return null
    }

    /** 构造直达本应用「所有文件访问权限」设置页的 Intent（API 30+）。 */
    fun allFilesAccessIntent(): android.content.Intent =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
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

    /** 创建 ONNX 角色流（hubert/rmvpe 走 HTP，gen 走 ORT）。
     *  indexRate：音色索引强度，实测最优 0.2（见 onnx_role.py 注释）。
     *
     *  threads 默认 6：H5 实测（PRoot CPU EP，真实尺寸张量，warmup 后 7 次采样）
     *  intra-op 2/3/4/6/8 线程的三段合计 p50 = 704 / 881 / 737 / **524** / 800 ms。
     *  6 线程比原来的 4 线程快 29%（对应 docs/audit_evidence/h5_cpu_tuning.json）。
     *  8 线程反而变慢（大核只有 2 个，超订会争抢）。这条对 CPU 回退路径有效；
     *  HTP 路径下 ORT 只跑 sgen，影响可忽略。
     */
    fun pyOnnxCreate(
        useQnn: Boolean = true,
        pitch: Float = 0f,
        rmsMix: Float = 0.75f,
        indexRate: Float = DEFAULT_INDEX_RATE,
        threads: Int = 6,
        f0Backend: String = "cpu",
        blockSec: String = "0.64",
        experimentalRelativeGate: Boolean = false,
        experimentalIndex: Boolean = false,
    ) {
        ensurePy()
        val dir = onnxModelDir() ?: throw RuntimeException("未找到 hutao.onnx（/sdcard/models/胡桃）")
        // Python 用环境变量接收后端选择，保持 create 的既有 ABI；finally 恢复，
        // 防止离线 A/B 临时选择污染正式实时会话。
        val expGate = BuildConfig.DEBUG && experimentalRelativeGate
        val expIndex = BuildConfig.DEBUG && experimentalIndex
        try {
            // Android 不能可靠改 System.getenv；Python 侧提供 setter 更安全。
            pyOnnx().callAttr("set_f0_backend", f0Backend)
            // 诊断开关：prefs["gen_htp"]=false 时强制生成器走 ORT（HTP/ORT 音质 A/B 用）
            pyOnnx().callAttr("set_gen_htp", prefs.getBoolean("gen_htp", true))
            // 【OPT-E】hub/f0 并行（prefs parallel_f0，默认关，待实测后决定）
            pyOnnx().callAttr("set_parallel_f0", prefs.getBoolean("parallel_f0", false))
            // 【OPT-A】块长：0.64=原版全块 / 0.32=半块流式（set_block_sec 校验）
            android.util.Log.i("RvcOptA", "pyOnnxCreate blockSec=" + blockSec)
            pyOnnx().callAttr("set_block_sec", blockSec)
            android.util.Log.i("RvcOptA", "set_block_sec done")
            pyOnnx().callAttr("create", dir.absolutePath, nativeLibDir(), useQnn, threads, pitch, rmsMix,
                filesDir.absolutePath, RoleManager.effectiveSoc(),
                true, true, true, indexRate, expGate,
                if (expIndex) File(filesDir, "rvc_experiments/index_round13").absolutePath else null)
        } finally {
            // create 已把选择拷到 role；后续新建 role 会由 prefs/显式调用重新设定。
        }
    }

    /** 【OPT-I 热切换】构建新角色实例（不碰当前 push 流程）。 */
    fun pyOnnxPrepareRole(
        pitch: Float = 0f,
        rmsMix: Float = 0.25f,
        indexRate: Float = DEFAULT_INDEX_RATE,
    ): Boolean {
        val dir = onnxModelDir() ?: throw RuntimeException("未找到 hutao.onnx")
        ensurePy()
        // 【正确性修复】fromhar HTP ctx 是按胡桃权重编译的（正弦源 l_linear
        // 是每模型专属）——非胡桃角色禁用 gen HTP，否则正弦源用错模型的权重。
        // use_qnn=false → gen 走 ORT（慢但正确）；胡桃正式路径不受影响。
        val isHutao = dir.absolutePath.contains("胡桃")
        pyOnnx().callAttr(
            "prepare_role",
            dir.absolutePath,
            nativeLibDir(),
            isHutao,
            6,
            pitch,
            rmsMix,
            filesDir.absolutePath,
            RoleManager.effectiveSoc(),
            indexRate,
        )
        return true
    }

    /** 【OPT-I 热切换】原子换入新角色。 */
    fun pyOnnxSwapRole(): Boolean =
        pyOnnx().callAttr("swap_role").toJava(Boolean::class.java)

    /** 【v0.3.1】把 Kotlin 侧诊断写进 rvc_py.log（与 Python 日志同一文件）。 */
    fun logToPy(msg: String) {
        runCatching { pyOnnx().callAttr("klog", msg) }
            .onFailure { runCatching { android.util.Log.i("RvcGain", msg) } }
    }

    /** 48k fp32 输入块 → 40k fp32 输出块（可能为空）。 */
    fun pyOnnxPush(audioBytes: ByteArray): ByteArray {
        ensurePy()
        return try {
            pyOnnx().callAttr("push", audioBytes).toJava(ByteArray::class.java)
        } catch (t: Throwable) {
            // Chaquopy 只给一行消息，把完整堆栈也写进 py 日志方便定位
            runCatching {
                pyOnnx().callAttr("log_traceback", t.toString())
            }
            throw t
        }
    }

    fun pyOnnxFlush(): ByteArray {
        ensurePy()
        return pyOnnx().callAttr("flush").toJava(ByteArray::class.java)
    }

    fun pyOnnxReset() {
        if (!Python.isStarted()) return
        pyOnnx().callAttr("reset")
    }

    fun pyOnnxInfo(): String {
        ensurePy()
        return pyOnnx().callAttr("info").toString()
    }

    /**
     * 【v223.3 / M1】逐块耗时的 JSON 字符串（`[[块号, ms], ...]`），仅 Debug 调用。
     *
     * 只读：不参与任何数值计算。由 ViewModel 落盘到
     * `/sdcard/RVC_UI_Audit/block_timings.jsonl`，用户跑 2 分钟后可直接读
     * p50/p95 与劣化曲线。
     */
    fun pyOnnxBlockTimingsJson(): String {
        ensurePy()
        return try {
            pyOnnx().callAttr("block_timings_json").toString()
        } catch (t: Throwable) {
            "[]"
        }
    }

    /**
     * 【v224 / Q5+R1】离线跑 N 块：固定 wav → 不经过麦克风/注入 → 逐级耗时。
     *
     * 用途：在不占用麦克风、不需要前台、不依赖注入通道的前提下，
     * 确认 App 内是否真的走 HTP，并给出"容器 vs App"的差值归因所需的
     * 逐级数字（含 Python/Chaquopy 与前后处理）。
     *
     * 必须在后台线程调用（单块 0.3~1.5 s，N=60 要 20~90 s）。
     *
     * @return Python 侧 `offline_run()` 返回的 JSON 字符串；失败时返回
     *         一个含 `{"ok":false,"error":...}` 的最小 JSON。
     */
    fun pyOnnxOfflineRun(
        wavPath: String,
        nBlocks: Int = 60,
        useQnn: Boolean = true,
    ): String {
        ensurePy()
        val dir = onnxModelDir() ?: return """{"ok":false,"error":"未找到 hutao.onnx"}"""
        return try {
            pyOnnx().callAttr(
                "offline_run",
                wavPath, nBlocks, dir.absolutePath, nativeLibDir(),
                filesDir.absolutePath, useQnn, 0.0, 0.25, 0.0,
            ).toString()
        } catch (t: Throwable) {
            runCatching { pyOnnx().callAttr("log_traceback", t.toString()) }
            """{"ok":false,"error":"${t.toString().replace("\"", "'")}"}"""
        }
    }

    /**
     * 【v239】与 [pyOnnxOfflineRun] 使用同一条生产推理链，但在 Python 内部真实
     * 捕获每一个后处理边界的 float32 WAV。只供 Debug 取证，绝不启动麦克风/播放/注入。
     */
    fun pyOnnxStageProbe(wavPath: String, nBlocks: Int = 60): String {
        ensurePy()
        val dir = onnxModelDir() ?: return """{"ok":false,"error":"未找到 hutao.onnx"}"""
        val out = File("/sdcard/RVC_UI_Audit/stage_probe").apply {
            deleteRecursively()
            mkdirs()
        }
        return try {
            pyOnnx().callAttr(
                "offline_run",
                wavPath, nBlocks, dir.absolutePath, nativeLibDir(),
                filesDir.absolutePath, true, 0.0, 0.25, 0.0, out.absolutePath,
            ).toString()
        } catch (t: Throwable) {
            runCatching { pyOnnx().callAttr("log_traceback", t.toString()) }
            """{"ok":false,"error":"${t.toString().replace("\"", "'")}"}"""
        }
    }

    /** 【v240】同一真实录音只切 gamma 开/关的双跑；不动实时引擎配置。 */
    fun pyOnnxGammaAbProbe(wavPath: String, nBlocks: Int = 60): String {
        ensurePy()
        val dir = onnxModelDir() ?: return """{"ok":false,"error":"未找到 hutao.onnx"}"""
        val out = File("/sdcard/RVC_UI_Audit/gamma_ab").apply {
            deleteRecursively()
            mkdirs()
        }
        return try {
            pyOnnx().callAttr(
                "gamma_ab_probe", wavPath, nBlocks, dir.absolutePath, nativeLibDir(),
                filesDir.absolutePath, out.absolutePath,
            ).toString()
        } catch (t: Throwable) {
            runCatching { pyOnnx().callAttr("log_traceback", t.toString()) }
            """{"ok":false,"error":"${t.toString().replace("\"", "'")}"}"""
        }
    }

    /** 【v241】导出生产 generator 调用边界的真实输入/输出张量；不录音、不播放。 */
    fun pyOnnxGenContractProbe(wavPath: String, nBlocks: Int = 60): String {
        ensurePy()
        val dir = onnxModelDir() ?: return """{"ok":false,"error":"未找到 hutao.onnx"}"""
        val out = File("/sdcard/RVC_UI_Audit/gen_contract").apply {
            deleteRecursively()
            mkdirs()
        }
        return try {
            pyOnnx().callAttr(
                "gen_contract_probe", wavPath, nBlocks, dir.absolutePath, nativeLibDir(),
                filesDir.absolutePath, out.absolutePath,
            ).toString()
        } catch (t: Throwable) {
            runCatching { pyOnnx().callAttr("log_traceback", t.toString()) }
            """{"ok":false,"error":"${t.toString().replace("\"", "'")}"}"""
        }
    }

    /**
     * 【v237 / R1】在 App 进程内执行 rmvpe HTP↔CPU 原始张量对拍。
     *
     * 不能用 Termux：QNN ctx 需要 App 的 nativeLibraryDir、SELinux 上下文与
     * DSP stub。Python 侧只 dump 实际张量及运行时 bytes/type 元数据；不修改
     * 推理参数，也不启动麦克风、播放或注入。
     */
    fun pyOnnxF0AbDumpRaw(wavPath: String, blockIndices: IntArray): String {
        ensurePy()
        val dir = onnxModelDir() ?: return """{"ok":false,"error":"未找到 hutao.onnx"}"""
        val blocks = blockIndices.joinToString(",")
        return try {
            // Chaquopy 的 Python list 由字符串 JSON 在 Python 端解，避免把
            // Kotlin IntArray 的 jarray 类型再次引入跨语言边界实验。
            pyOnnx().callAttr(
                "f0_ab_dump_raw", wavPath, blocks, dir.absolutePath,
                nativeLibDir(), filesDir.absolutePath,
            ).toString()
        } catch (t: Throwable) {
            runCatching { pyOnnx().callAttr("log_traceback", t.toString()) }
            """{"ok":false,"error":"${t.toString().replace("\"", "'")}"}"""
        }
    }

    /** R5：在 App 进程中导出 ContentVec HTP/CPU 原始 embedding。 */
    fun pyOnnxContentVecAbDumpRaw(wavPath: String): String {
        ensurePy()
        val dir = onnxModelDir() ?: return """{"ok":false,"error":"未找到 hutao.onnx"}"""
        return try {
            pyOnnx().callAttr(
                "contentvec_ab_dump_raw", wavPath, dir.absolutePath,
                nativeLibDir(), filesDir.absolutePath,
            ).toString()
        } catch (t: Throwable) {
            runCatching { pyOnnx().callAttr("log_traceback", t.toString()) }
            """{"ok":false,"error":"${t.toString().replace("\"", "'")}"}"""
        }
    }

    /**
     * Debug-only public benchmark bridge. It loads the current selected model
     * through the same resolution logic as the live App and delegates actual
     * inference to packaged Debug Python, which in turn calls production
     * onnx_role.create/push/flush/reset.
     */
    fun pyBenchmarkRun(idsJson: String, taskId: String, gatePolicy: String = "current"): String {
        ensurePy()
        val dir = onnxModelDir() ?: return """{"ok":false,"error":"未找到 hutao.onnx"}"""
        return try {
            Python.getInstance().getModule("benchmark_runner").callAttr(
                "run", idsJson, dir.absolutePath, nativeLibDir(), filesDir.absolutePath,
                taskId, gatePolicy,
            ).toString()
        } catch (t: Throwable) {
            runCatching { pyOnnx().callAttr("log_traceback", t.toString()) }
            """{"ok":false,"error":"${t.toString().replace("\"", "'")}"}"""
        }
    }

    /** Debug-only: run only the frozen 116-sample development partition. */
    fun pyBenchmarkDevelopmentRun(taskId: String, gatePolicy: String = "current"): String {
        ensurePy()
        val dir = onnxModelDir() ?: return """{"ok":false,"error":"未找到 hutao.onnx"}"""
        return try {
            Python.getInstance().getModule("benchmark_runner").callAttr(
                "run_development", dir.absolutePath, nativeLibDir(), filesDir.absolutePath,
                taskId, gatePolicy,
            ).toString()
        } catch (t: Throwable) {
            runCatching { pyOnnx().callAttr("log_traceback", t.toString()) }
            """{"ok":false,"error":"${t.toString().replace("\"", "'")}"}"""
        }
    }

    // App 内预览不包含 root、HAL、Magisk、重启或系统分区操作。

    /** RNNoise 轻降噪开关（prefs），默认关。 */
    fun rnNoiseEnabled(): Boolean = prefs.getBoolean("rnnoise_enabled", false)

    /**
     * 【v232】采集用的 AudioSource，默认 MIC=1。
     *
     * 【为什么必须是 MIC，而不是 VOICE_RECOGNITION】
     * 真机证据（2026-11-16 21:11，同一台机器、同一分钟、同一支麦克风）：
     *
     *   com.android.soundrecorder  src:MIC               → 你的真实人声
     *     rms=0.076 谱平坦度=0.448 峰度=23.28 基音=228.6Hz(ac=0.509) 100ms能量起伏=1.14
     *
     *   com.rvc.app                src:VOICE_RECOGNITION → 稳态噪声
     *     rms=0.257 谱平坦度=0.727 峰度=2.84  基音=1000Hz(ac=0.231)  100ms能量起伏=0.30
     *
     * VOICE_RECOGNITION 本该是"最干净"的源（AOSP CDD 要求该源默认关闭
     * NS/AGC，且给出 100Hz–4kHz ±3dB 的平坦响应目标），但这台 HyperOS
     * 设备上它返回的是近似高斯的宽带噪声：没有音节包络、没有基音、
     * 全程无一帧静音。RVC 的 F0/ContentVec 拿这种输入判不出基频，
     * 生成器只能靠先验编音 —— 这就是用户听到的"爆炸声/全是高音"。
     *
     * 改成 MIC 后与系统录音机完全同源，才可能拿到同样的信号。
     * 保留 prefs 覆盖，方便调试页做 A/B 实测再定案。
     */
    fun captureAudioSource(): Int = prefs.getInt(
        "capture_audio_source", android.media.MediaRecorder.AudioSource.MIC,
    )

    fun setCaptureAudioSource(src: Int) {
        prefs.edit().putInt("capture_audio_source", src).apply()
    }

    /**
     * 【v233】采集编码格式，默认 PCM16。
     *
     * 【为什么必须改回 PCM16 —— 这是一次可复现的 A/B】
     * 同一台机、同一分钟、同一个 source，只换编码：
     *
     *   VOICE_RECOGNITION + PCM_16BIT  → rms=0.0040  pk=0.026  静音帧 100%
     *   VOICE_RECOGNITION + PCM_FLOAT  → rms=0.2571  pk=1.0585 静音帧  3.9%
     *                                    （平坦度0.727、峰度2.84 = 近高斯稳态噪声）
     *
     * 而 v232 的 6-source 探针全部用 PCM16，六个源都能录到人声：
     *   MIC 0.0461 / UNPROCESSED 0.0114 / VOICE_RECOGNITION 0.0040 …
     *
     * 硬件侧证据（dumpsys media.audio_policy）：
     *   内置麦克风 built_in_mic@bottom 的 input profile 只有
     *   PCM_16_BIT / PCM_24_BIT_PACKED / PCM_32_BIT —— **没有 PCM_FLOAT**。
     *   全系统仅 USB 输入/输出设备声明了 PCM_FLOAT。
     *
     * 也就是说：以 ENCODING_PCM_FLOAT 请求采集时，AudioFlinger 必须
     * 在 HAL 之上做一次格式转换。这台 ROM 上那条转换路径产出的不是
     * 麦克风信号，而是响亮、全天候无静音的稳态噪声 —— 正是用户听到的
     * "爆炸声/全是高音"的源头。
     *
     * 所以采集端固定用 PCM16（HAL 原生格式，零转换），在 Kotlin 侧
     * 再转 float 送进引擎。数值精度对此处的 RVC 输入完全够（16bit ≈ 96dB）。
     */
    fun captureEncoding(): Int = android.media.AudioFormat.ENCODING_PCM_16BIT

    /** 机架 JSON：从 prefs 组装（机架关闭返回 null）。 */
    fun rackJsonSafe(): String? {
        if (!prefs.getBoolean("rack_enabled", false)) return null
        val p = EchidnaRack.Params(
            gateOn = prefs.getBoolean("rack_gate_on", false),
            gateThresholdDb = prefs.getFloat("rack_gate_th", -50f),
            eqOn = prefs.getBoolean("rack_eq_on", false) || prefs.getBoolean("rack_hpf_on", true),
            eqGains = listOf(
                prefs.getFloat("rack_eq0", 0f), prefs.getFloat("rack_eq1", 0f),
                prefs.getFloat("rack_eq2", 0f), prefs.getFloat("rack_eq3", 0f),
                prefs.getFloat("rack_eq4", 0f)),
            compOn = prefs.getBoolean("rack_comp_on", false),
            compThresholdDb = prefs.getFloat("rack_comp_th", -24f),
            compRatio = prefs.getFloat("rack_comp_ratio", 3f),
            compMakeupDb = prefs.getFloat("rack_comp_makeup", 3f),
            highpassOn = prefs.getBoolean("rack_hpf_on", true),
            highpassHz = prefs.getFloat("rack_hpf_hz", 80f),
        )
        return p.toJson()
    }

    // ---------------- 纯工具 ----------------

    fun appVersionName(): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0.0.0"
    } catch (e: Exception) {
        "0.0.0"
    }

    /** 版本号 "a.b.c" 数值比较: a>b → 1, a<b → -1, 相等 → 0。 */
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

    /** 递归复制 assets 子目录到 filesDir,已存在跳过、缺失补拷。 */
    fun extract(src: String, dst: File) {
        if (!dst.exists()) dst.mkdirs()
        ctx.assets.list(src)?.forEach { name ->
            val full = "$src/$name"
            val child = File(dst, name)
            var isDir = false
            try { ctx.assets.open(full).use { } } catch (e: Exception) { isDir = true }
            if (isDir) extract(full, child)
            else if (!child.exists())
                ctx.assets.open(full).use { ins -> child.outputStream().use { ins.copyTo(it) } }
        }
    }
}
