package com.rvc.app

import kotlin.math.roundToInt
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import com.rvc.app.inject.BinderInjectSink
import com.rvc.app.inject.InjectMode
import com.rvc.app.inject.MicInjectSink
import com.rvc.app.inject.ShizukuPushWriter
import com.rvc.app.inject.TcpInjectSink
import com.rvc.app.inject.WhaleShizukuLauncher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 虚拟声卡注入引擎（真机验证版）。
 *
 * ===== 已在本机实测通过的机制（SDK36 / 小米 15 Pro / KernelSU）=====
 *
 * 关键点，全部来自 AOSP 源码 + 真机矩阵测试，不是猜的：
 *
 * 1. AudioMixingRule 的 rule 值
 *    RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET = 0x2（不是 0x1，0x1 是 USAGE，属玩家规则）
 *
 * 2. AudioMix.setRouteFlags 必须是 ROUTE_FLAG_LOOP_BACK(0x2)
 *    不能带 ROUTE_FLAG_RENDER(0x1)：
 *      - RENDER 要求必须指定 device，且对 MIX_TYPE_RECORDERS 直接抛异常
 *      - 带 LOOP_BACK 时系统自动把 device 设成 DEVICE_IN_REMOTE_SUBMIX
 *
 * 3. createAudioTrackSource 只接受 MIX_TYPE_RECORDERS(1)
 *    而 MIX_TYPE_RECORDERS 只能由 CAPTURE_PRESET 规则产生 —— 所以 1+2 是唯一组合。
 *
 * 4. 【最重要】CAPTURE_PRESET 的语义是「哪一类 AudioRecord 能收到注入」
 *    必须与目标 App 实际使用的 AudioSource 严格一致。实测：
 *      rule=MIC(1)      + AudioRecord(MIC)      → RMS 4936 ✅
 *      rule=MIC(1)      + AudioRecord(VR)       → RMS 49   ✗
 *      rule=VR(6)       + AudioRecord(VR)       → RMS 4936 ✅
 *      rule=SUBMIX(8)   + AudioRecord(SUBMIX)   → RMS 0    ✗
 *    所以微信/游戏/录音要分别覆盖时，必须为每个 preset 各建一条 mix。
 *
 * 5. 一个 AudioPolicy 可以 addMix 多条 AudioMix，一次注册全部生效。
 *
 * 注入内容为原始 PCM16，信号无损到达目标录音端（peak 与写入值一致）。
 *
 * ===== 与 RVC 输出对接 =====
 * RVC 输出是 float32 @ 40000Hz，注入通道要求 PCM16 @ 48000Hz。
 * [writeRvcOutput] 负责这两步转换，并做削波保护。
 */

/**
 * 【C4 / 实验开关】注入底噪（默认关）。
 * 语义参考 mobile-rvc ShellAudioService.ComfortNoise（MIT）：目标 App 把
 * "全零注入流"判为"麦克风被抢"而中止录音；垫一层 -60 dBFS RMS 的粉噪
 * （Paul Kellet economy 滤波 + xorshift 白噪源）可防止中断。
 * 仅注入通道使用；Debug 开关控制，默认关闭。
 */
class InjectComfortNoise(private val levelDb: Double = -60.0) {
    private var seed = 0x2F6E2B1
    private var b0 = 0f; private var b1 = 0f; private var b2 = 0f
    private val gain: Float

    init {
        var sum = 0.0
        val n = 48000
        repeat(n) { val v = raw(); sum += v.toDouble() * v }
        gain = (Math.pow(10.0, levelDb / 20.0) / Math.sqrt(sum / n)).toFloat()
    }

    private fun raw(): Float {
        var x = seed
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        seed = x
        val white = x * (1f / 2147483648f)
        b0 = 0.99765f * b0 + white * 0.0990460f
        b1 = 0.96300f * b1 + white * 0.2965164f
        b2 = 0.57000f * b2 + white * 1.0526913f
        return b0 + b1 + b2 + white * 0.1848f
    }

    /** 下一帧：已标定到 levelDb RMS 的粉噪样本（float，±1 满量程口径）。 */
    fun next(): Float = raw() * gain
}

object VirtualMicEngine {

    /**
     * 目标 App 常见的录音源。`defaultOn` 决定未保存 `vm_inject_targets` 的新配置默认覆盖范围。
     * M1 每条 CAPTURE_PRESET mix 只接管匹配该录音源的目标；默认包含 MIC(1)，让微信语音、
     * 系统录音机及其他使用 AudioSource.MIC 的应用也能收到变声。已存在的 prefs 集合代表
     * 用户手动选择，读取时原样保留，不因默认集合变化而覆盖。
     */
    enum class Target(val preset: Int, val label: String, val defaultOn: Boolean) {
        MIC(1, "普通麦克风（微信语音/录音机）", true),
        VOICE_RECOGNITION(6, "语音识别（多数游戏/语音助手）", true),
        VOICE_COMMUNICATION(7, "语音通话（电话/会议）", true),
        UNPROCESSED(9, "原始未处理", true),
        CAMCORDER(5, "摄像", true),
        VOICE_PERFORMANCE(10, "演出录音", true),
    }

    /** 默认覆盖的目标集合（含 MIC，覆盖全部 6 类常见录音源）。 */
    val DEFAULT_TARGETS: List<Target> = Target.entries.filter { it.defaultOn }

    /**
     * 构造传给 Shizuku AudioMixingRule 的 capture preset 列表：
     * 微信按住说话等场景使用 AudioSource.DEFAULT(0)，只要包含 MIC(1) 就必须同时带上 0，
     * 否则目标 App 会绕过虚拟麦直接录物理麦原声。
     */
    internal fun shizukuPresets(targets: List<Target>): IntArray {
        val effective = targets.ifEmpty { DEFAULT_TARGETS }
        return buildList {
            if (Target.MIC in effective) add(0)
            effective.forEach { add(it.preset) }
        }.distinct().toIntArray()
    }

    private const val RULE_MATCH_CAPTURE_PRESET = 0x2
    private const val ROUTE_FLAG_LOOP_BACK = 0x2

    /** 注入通道固定格式（与 AudioMix 里声明的保持一致）。 */
    const val INJECT_RATE = 48_000

    @Volatile private var tracks: List<AudioTrack> = emptyList()
    @Volatile private var registered = false
    @Volatile var lastError: String? = null
    /** 当前注入模式：默认 ROOT，保持 M1 合入前行为；可由用户显式切换。 */
    @Volatile var currentMode: InjectMode = InjectMode.ROOT
    @Volatile private var currentSink: MicInjectSink? = null
    @Volatile private var currentGen: Int = 0
    @Volatile private var cachedAppCtx: Context? = null

    /**
     * 注入通道是否**此刻真的**能把声音送到目标应用。
     *
     * 为什么不能只看 registered：
     * 真机实测（v42，20:13）出现过 registered=true 但 helper 已退出 95 秒的情况 ——
     * helper 因 stop 文件自杀，而 App 内存里的 registered 还是 true，
     * UI 一直显示「已注册，目标应用会收到变声后的声音」，实际目标应用听到的是静音。
     * 这是最坏的一种失败：用户以为在变声，对方什么都听不见。
     *
     * 判据加一条：写端 socket 必须活着。helper 一死，socket 会进入关闭状态，
     * 下一次写入立刻抛异常 → write() 会把 registered 置 false 并记录原因。
     * 这里只做零成本的内存判断（不碰 IO），可以放心在 UI 线程调用。
     */
    /** 【C4】注入底噪开关（Debug，默认关，重启引擎后仍为关）。 */
    @Volatile var comfortNoiseEnabled: Boolean = false
    private val comfortNoise: InjectComfortNoise = InjectComfortNoise(-60.0)

    /**
     * PR-D3C：注入重采样流。唯一写者是 rvc-playback（[writeRvcOutput]）；
     * 启动线程只 requestReset()，由 playback 线程在块边界应用，不再并发 reset()/process()。
     */
    private val injectResampler = RvcResampler.Stream()
    /** playback 线程独占的复用输出缓冲（只在遇到更大块时增长一次）。 */
    private var injectPcm = ShortArray(4096)
    /** ROOT（TCP）写出的复用字节缓冲；write() 可能被自检线程调用，故以专用锁串行化。 */
    private val rootWriteLock = Any()
    private var rootWriteBytes = ByteArray(4096 * 2)
    /** 注入写点调试 trace：实时线程只写无锁环，后台线程批量落盘（仅 Debug）。 */
    private val injectTraceRecorder = InjectTraceRecorder()
    @Volatile private var injectTraceFlusher: Thread? = null

    /** ROOT 判据由 TcpInjectSink.isRunning() -> isTcpReady() 读取，避免互调递归。 */
    internal fun isTcpReady(): Boolean = registered && sinkStream != null

    fun isRunning(): Boolean = registered && (currentSink?.isRunning() == true)

    /**
     * 实时线程可用：此刻存活注入会话的代际，0 = 没有注入在跑。
     * 只读 volatile 字段（不碰 lifecycleCleanupLock、不做 IPC），供采集熔断锁定「要关的是哪一代」。
     */
    fun runningGeneration(): Int {
        val g = currentGen
        return if (g != 0 && isRunning()) g else 0
    }

    /** 当前这一代盖得住谁、什么时候登记成功的。和 [registered] 在同一把锁里写。 */
    @Volatile private var route: InjectRoute? = null
    @Volatile private var routeOpenedNs = 0L

    /** 还活着的那条通道；没有就是 null。 */
    internal fun liveRoute(): InjectRoute? = route?.takeIf { it.gen == runningGeneration() }

    /** 当前这一代最近有没有真的写进去过声音。只读内存。 */
    internal fun delivery(): Delivery =
        Delivery.of(routeOpenedNs, currentSink?.deliveredAtNs ?: Delivery.NEVER, System.nanoTime())

    /** 最近一次自己断掉的是第几代（注入进程没了、写不进去、熔断）。主动关闭不算。断的那一刻就变，界面不用等下一次核对。 */
    private val _lostGen = MutableStateFlow(0)
    internal val lostGen: StateFlow<Int> = _lostGen.asStateFlow()

    /** 注入进程开始拒收、又重新收下，各变一次：绿灯跟着撤掉或恢复，不等下一次核对。 */
    private val _deliveryTurns = MutableStateFlow(0)
    internal val deliveryTurns: StateFlow<Int> = _deliveryTurns.asStateFlow()

    private fun binderLost(gen: Int) {
        val current = synchronized(this) {
            (registered && currentGen == gen).also { if (it && lastError == null) lastError = "Shizuku binder died" }
        }
        if (current) _lostGen.value = gen
    }

    /** 诊断日志：写到 filesDir/vmic_diag.log，外部 root 可直接 cat。 */
    private var diagDir: String? = null

    private fun diag(msg: String) {
        try {
            val d = diagDir ?: return
            val f = java.io.File(d, "vmic_diag.log")
            if (f.length() > 128 * 1024) f.delete()
            f.appendText("[${System.currentTimeMillis() / 1000}] $msg\n")
        } catch (_: Throwable) {
        }
    }

    /**
     * 当前已创建的注入轨数量（= 生效的录音源类别数）。
     *
     * 【v0.4.11a / P1-D】必须区分两个来源：
     *   · `tracks`（Kotlin 侧）—— 本文件从不给它赋值，永远 0。
     *     真正建轨的是 helper 进程里的 createAudioTrackSource。
     *   · `trackCountReported` —— helper 在 status 里写的真实数字。
     *
     * 旧实现直接返回 `tracks.size`，于是 UI 恒显示「已注册 0 条注入轨」，
     * 用户据此判断"注入没建立"，可 AudioPolicy 明明已经注册成功
     * （dumpsys audio 里有 6 个 Mix）。这个假数字比不显示更糟。
     *
     * @return helper 报告的真实轨数；尚未报告时为 -1（UI 应显示"未知"而非 0）
     */
    fun trackCount(): Int = if (trackCountReported >= 0) trackCountReported else tracks.size

    /** helper 在 status 里报告的注入轨数。-1 = 还没有报告过。 */
    @Volatile private var trackCountReported: Int = -1

    // ============ Root helper 注入通道（v16）============
    // 【v15 三个 bug 的修正，全部真机取证过】
    // bug1 注入打不开: FIFO 原在 /data/local/tmp/vmic/（0755 root:root），
    //      App(u0_a344) 打开 → EACCES。改到 App 私有目录 filesDir/vmic。
    // bug2 卡住闪退: installHelper 在 Main 线程 Thread.sleep 轮询 READY，
    //      5s 输入超时 → ANR(Input dispatching timed out)。
    //      改为: 主线程零等待，轮询放后台线程。
    // bug3 helper 起不来: `su -c` 不继承 BOOTCLASSPATH(实测为空)，
    //      app_process 加载 framework 失败 → ClassNotFoundException → SIGABRT。
    //      启动前先 source env.sh(assets 带一份)。

    @Volatile private var helperProc: java.lang.Process? = null
    private var rootHelperLaunch: RootHelperLaunch? = null // guarded by lifecycleCleanupLock
    @Volatile private var sinkStream: java.io.OutputStream? = null
    @Volatile private var sinkPath: String? = null
    @Volatile private var helperDir: String = ""
    private val helperAssetsLock = Any() // stage dex/env outside lifecycleCleanupLock; serialize shared files

    // ============ 【v0.4.4 / P0-01】helper 生命周期代际号 ============
    //
    // 竞态（真机与可重复单测均已证实）：
    //   AppAudioPreview 的 worker 线程（"rvc-app-preview"，输入失效熔断/引擎失速时）
    //   会调 VirtualMicEngine.release()，而 startHelper() 在 UI 触发的后台线程执行。
    //   两条线程完全独立、原先无任何同步。于是：
    //
    //     T0  UI 线程: startHelper() → cleanupHelper() → 后台线程 A 开始清场
    //     T1  线程 A : 拿到 su、开始 22 秒就绪轮询（helper 已在跑）
    //     T2  worker : 熔断触发 release() → 线程 B 无条件 touch stop + 删 status
    //     T3  线程 A : 轮询读到空 status → 抛 "helper 未就绪"
    //                  （真正的死因永远是空的 —— 这正是"反复修不好"的机制）
    //
    //   P0-02 修好后这条链路更致命：诊断能跑了，但读到的是被自我清理删掉的文件。
    //
    // 修法：每次 startHelper 领一个**单调递增的代际号**；
    //   一切"停 helper / 删 status / 删 stop"的动作都必须携带发起时的代际号，
    //   只有当它仍等于 ownerGen（当前真实在跑的那一代）时才执行。
    //   旧代际的迟到请求一律丢弃 —— 它既不能杀新 helper，也不能碰新会话的文件。

    /**
     * 【v0.4.10a / P1-C】helper 生命周期状态机。
     *
     * 全部「谁有权停谁」的状态转换都委托给 [HelperGen] ——
     * 它是纯 Kotlin（无 Android 依赖），因此可以在 gate 里用 kotlinc 编一段
     * driver 反复跑，**直接测生产代码的调用顺序**，而不是测一个同构模型。
     * 上一轮 P0-01 的教训正在这里：模型测得再漂亮，也没覆盖到
     * 「begin 之后立刻 cleanup 会把自己作废」这条真实顺序。
     *
     * 注意：本类**只改状态、不碰资源**，锁内没有任何 IO；
     * 十几秒的 su 清场永远在锁外执行。
     */
    private val life = HelperGen()
    private val helperStartRequests = HelperStartRequestGate()
    /** Serializes owner claims against detached cleanup so a new start cannot race an older release. */
    private val lifecycleCleanupLock = Any()

    /**
     * 领一个新代际并成为 owner。
     *
     * 【P1-C】生产路径不再直接调用本函数 —— startHelper 走
     * [HelperGen.beginAfterCleanup]（先清场上一代、再领本代）。
     * 保留它供 [HelperGen] 内部与诊断使用。
     */
    private fun beginSession(): Int = life.begin()

    /**
     * 【P1-C 新增】原子地「让位」：返回当前 owner 代际，并把 owner 置 0。
     *
     * 与 [cleanupHelper] 的区别是这个函数**只改状态、不碰任何资源**，
     * 因此可以在锁内瞬时完成。让位之后：
     *   · 该代际的后台线程 isOwner(prev) → false，会自行退出
     *   · 并发的 release() 读到 ownerGen == 0 → 直接 no-op
     *     （不会把清理目标指到即将创建的新代际上）
     *   · 随后由 [cleanupDetached] 独占清理那一代，此时没有任何竞争者
     */
    private fun detachOwner(): Int = life.detach()

    /**
     * 判断某个代际是否仍有权操作 helper 生命周期。
     * 供 cleanupHelper / 失败路径 / 诊断使用。
     */
    private fun isOwner(gen: Int): Boolean = life.isOwner(gen)

    /**
     * 【P1-C 新增】启动请求的终态闸门：保证**每个请求只回调一次**。
     *
     * 规则：
     *   · 同一张票只允许 finish 一次（重复的那次一行 UI 都不许动）
     *   · 只有仍持有 owner 的代际才允许把错误写进 lastError，
     *     否则旧请求会覆盖新请求的真实错误
     *   · 成功但已被取代：必须回收本代 helper，否则留下孤儿进程
     *     占住系统唯一的 LOOP_BACK 策略槽位（之后谁都起不来）
     */
    private fun finishStart(
        gen: Int,
        ticket: HelperGen.StartTicket,
        ok: Boolean,
        err: String?,
        cancelled: Boolean,
        onState: (Boolean, String?, Boolean) -> Unit,
    ): StartOutcome {
        // 判定逻辑在 HelperGen.ticketOutcome 里 —— 生产与测试共用同一份实现
        val outcome = life.ticketOutcome(ticket, ok, err, cancelled)
        when (outcome) {
            StartOutcome.SUPPRESSED -> {
                diag("终态重复回调已抑制（gen=$gen）")
                return outcome
            }
            StartOutcome.DELIVER_CANCELLED -> {
                if (ok) {
                    // 成功瞬间已被取代：本代 helper 必须我们来收，
                    // 否则留下孤儿进程占住系统唯一的 LOOP_BACK 策略槽位。
                    diag("成功时已被取代，回收本代 helper（gen=$gen）")
                    cleanupHelper(gen, reason = "成功时已被取代")
                }
                onState(false, ERR_SUPERSEDED, true)
                return outcome
            }
            StartOutcome.DELIVER_FAIL -> {
                // 只有仍是 owner 的失败才配写 lastError，
                // 否则旧请求会覆盖新请求的真实错误。
                if (err != null && isOwner(gen)) lastError = err
                onState(false, err, false)
                return outcome
            }
            StartOutcome.DELIVER_OK -> {
                onState(true, null, false)
                return outcome
            }
        }
    }

    /** 被更新请求取代时的统一文案（生产与测试共用同一常量）。 */
    const val ERR_SUPERSEDED = "已被更新的启动请求取代"


    /** 注入数据通道端口（TCP loopback）。FIFO 会因零写者 EOF 让 helper 自退。 */
    private const val INJECT_PORT = 17321

    /**
     * 找到可用的 su 路径。**结果缓存**，且只在必要时探测。
     *
     * 【v0.3.8 关键修复：这是"注入通道时好时坏"的真凶之一】
     * 旧实现每次调用都会 `su -c id`，且 list 里有 5 个候选、每个 waitFor(3s)：
     *   · 最坏 15 秒阻塞（在后台线程，但会让用户等 22 秒超时后才看到失败）
     *   · 更要命的是：KernelSU/Magisk 在**非交互场景**下每次新起 `su` 都可能
     *     重新走授权判定。App 内反复调用 → 授权弹窗刷屏 / 某几次直接失败
     *   · startHelper() 里调一次、cleanupHelper() 里又调一次 —— 一次开关点下来
     *     可能发起两次探测
     *
     * 现在：
     *   · 结果缓存在 @Volatile 字段里，成功过就不再探测
     *   · 先按"最可能命中"的顺序挑（系统 su → 各家管理器的 su）
     *   · 超时从 3s 降到 1.5s
     */
    @Volatile private var suCached: String? = null

    private fun suPath(): String? {
        suCached?.let { return it }
        // 顺序调整：本机实测 /system/bin/su 是 KernelSU 的入口，
        // 而裸 "su" 依赖 PATH（App 进程的 PATH 往往不含 /system/bin）。
        val candidates = listOf(
            "/system/bin/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/magisk/su",
            "/system/xbin/su",
            "su",
        )
        for (p in candidates) {
            val hit = runCatching {
                val pp = ProcessBuilder(p, "-c", "id").start()
                val done = pp.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (!done) {
                    runCatching { pp.destroyForcibly() }
                    false
                } else {
                    pp.inputStream.bufferedReader().readText().contains("uid=0")
                }
            }.getOrDefault(false)
            if (hit) {
                suCached = p
                return p
            }
        }
        return null
    }

    /**
     * 生成传给 helper 的 preset 列表。新配置默认覆盖全部六类（含 MIC）；
     * 用户已保存的非空选择由调用方原样传入。空集合沿用兼容兜底 DEFAULT_TARGETS。
     */
    private fun presetList(targets: List<Target>): String = presetsOf(targets).joinToString(",")

    private fun presetsOf(targets: List<Target>): IntArray =
        targets.ifEmpty { DEFAULT_TARGETS }.map { it.preset }.distinct().toIntArray()

    // ============ 【v0.4.3 / P0-02】统一 Root Shell 执行入口 ============
    //
    // 问题（审计报告 P0-02，真机已复现）：
    //   Chaquopy 把 App 自己的 libc++_shared.so 目录注入 LD_LIBRARY_PATH，
    //   `su -c` 起的子进程继承它之后，**Android 原生 bionic 程序**（dumpsys/getprop）
    //   会优先加载到版本不匹配的 libc++ → 链接失败：
    //       CANNOT LINK EXECUTABLE "dumpsys": cannot locate symbol
    //       "_ZTVNSt3__118basic_stringstreamI..."
    //   而 toybox 程序（cat/tail/ls/id/su 自身）是静态/独立实现，不受影响 ——
    //   这就是为什么"注入能开，但 dumpsys 的诊断永远为空"。
    //
    // 真机对照实验（本轮实测，SM8750 / Android 16）：
    //   污染环境          → dumpsys 报 CANNOT LINK，getprop 报 CANNOT LINK
    //   `unset LD_LIBRARY_PATH LD_PRELOAD` → 两者都正常
    //   显式 export 系统路径 → 也正常，但**没有必要**
    //
    // 所以这里只做 unset，**不写死任何库路径**：
    //   · 保留系统默认的动态链接器搜索行为（任务要求 4、5）
    //   · 避免 "把某个 ROM 的 /system_ext/lib64 写死" 造成跨机型不兼容
    //   · LD_PRELOAD 一并清掉：它是另一个能让链接器行为错乱的入口
    //
    // 注意：本函数不改变调用方的 stdout 格式、超时与错误处理 ——
    //       只前置一段环境清理，原命令原样执行。
    private const val SHELL_ENV_CLEAN = "unset LD_LIBRARY_PATH LD_PRELOAD LD_DEBUG 2>/dev/null; "

    /**
     * 执行一段需要 Android 系统原生二进制（dumpsys/getprop/...）的 root 命令。
     *
     * 与裸 `ProcessBuilder(su,"-c",cmd)` 的唯一区别是：命令前面加了一段
     * `unset LD_LIBRARY_PATH LD_PRELOAD LD_DEBUG`。命令本身不做任何改写。
     *
     * @param su  已探测到的 su 路径
     * @param cmd 原始命令（调用方自己负责引号/变量；本函数不参与转义）
     * @param mergeStderr true = 把 stderr 并进 stdout（等价于旧的
     *        `redirectErrorStream(true)`，必须在 start 前设置，所以放在这里）
     * @return 起好的 [Process]，仍由调用方决定 waitFor 超时与读取方式
     */
    private fun suExec(
        su: String,
        cmd: String,
        mergeStderr: Boolean = false,
    ): Process = ProcessBuilder(su, "-c", SHELL_ENV_CLEAN + cmd)
        .also { if (mergeStderr) it.redirectErrorStream(true) }
        .start()


    /** 把 dex + env.sh 落到 App 私有目录（同一 uid，无权限问题；root 可读写）。 */
    private fun stageAssets(ctx: Context): String? {
        val dir = ctx.filesDir?.absolutePath ?: return "filesDir 不可用"
        helperDir = "$dir/vmic"
        return runCatching {
            val d = java.io.File(helperDir)
            if (!d.exists()) d.mkdirs()
            for ((assetName, outName) in listOf(
                "vmicinject/classes.dex" to "vmic_inject.dex",
                "vmicinject/env.sh" to "env.sh",
                // 【v0.4.1】自检探针：一次进程内测完所有 preset（修 ANR）。
                // 必须由**另一个 uid** 读 —— 注入策略排除了本 App 的 uid。
                "vmicinject/selftest.dex" to "selftest.dex",
            )) {
                val out = java.io.File(helperDir, outName)
                // 【v16.1 修】上一版对旧文件 chmod 444 → 第二次启动覆写直接 EACCES。
                // 覆写前先恢复写权限（属主是自己，总能改回来）。
                if (out.exists()) runCatching { out.setWritable(true, true) }
                ctx.assets.open(assetName).use { ins -> out.outputStream().use { ins.copyTo(it) } }
                // ART 拒绝 "Writable dex file ... is not allowed"，落盘后必须去掉写权限。
                // 这一步只影响「本次运行」，下次覆写前会再恢复，不会卡死。
                if (outName.endsWith(".dex")) {
                    out.setReadable(true, false)
                    out.setWritable(false, false)
                    out.setExecutable(false, false)
                }
            }
            sinkPath = INJECT_PORT.toString()
            null
        }.getOrElse { "helper 资源落盘失败: ${it.message}" }
    }

    /**
     * 启动注入通道。**非阻塞**：立即返回，后台线程完成 helper 拉起与字节流建立。
     * @param onState (running, errorMessage)，在后台线程回调。
     */
    fun startHelper(
        ctx: Context,
        targets: List<Target>,
        onState: (ok: Boolean, err: String?, cancelled: Boolean) -> Unit,
        presetsOverride: IntArray? = null,
    ) {
        // ============ 【v0.4.10a / P1-C】代际生命周期的正确顺序 ============
        //
        // 旧实现（v0.4.4 → v0.4.9a，100% 必现的死锁式 bug）：
        //     val gen = beginSession()                    // ownerGen = gen
        //     cleanupHelper(gen, "startHelper 前置清场")   // 认领成功 → ownerGen = 0
        //   cleanupHelper 的语义是「认领即让位」，于是上一步刚领到的号
        //   被自己这一步清掉了。后台线程随后 isOwner(gen) 恒为 false →
        //   三处 return@Thread 全部命中 → onState 永不回调 →
        //   _injectOpening 永不复位 → 开关永久禁用、文案永久"正在建立注入通道…"。
        //   真机 vmic_diag.log 里留下 8 条 "启动作废：…（gen=1）"。
        //
        // 正确顺序（三步，每步语义单一）：
        //   ① detachOwner()    —— 只做「让位」，不清理：old → ownerGen=0
        //   ② cleanupDetached  —— 清掉①让位出来的那一代（ownerGen==0，release 无法插手）
        //   ③ beginSession()   —— 领本请求的新代际号
        //
        // 为什么不能像旧注释担心的那样"先 cleanup 再领号会被 release 趁机停掉"：
        //   ①之后 ownerGen 已经是 0，并发的 release() 读到 0 直接 no-op（见 release 实现），
        //   根本不会把目标指到我们即将创建的新代际上。真正会误杀新代际的是
        //   「先领号再 cleanup」——那才是旧代码的写法。
        val startRequest = synchronized(lifecycleCleanupLock) { helperStartRequests.reserve() }
        Thread({
            RvcDiagnostics.record("VirtualMicEngine.startHelper targets=${targets.size}")
            cachedAppCtx = ctx.applicationContext
            val startSession = runCatching {
                synchronized(lifecycleCleanupLock) {
                    if (!helperStartRequests.isCurrent(startRequest)) {
                        null
                    } else {
                        val g = life.beginAfterCleanup { stale ->
                            val staleSink = currentSink
                            val staleBinder = if (currentMode == InjectMode.SHIZUKU) WhaleShizukuLauncher.currentBinderToken() else null
                            if (currentMode == InjectMode.SHIZUKU) runCatching { staleSink?.flushSilence() }
                            cleanupDetached(stale, reason = "startHelper 前置清场", expectedBinder = staleBinder)
                        }
                        synchronized(this) {
                            if (life.isOwner(g)) {
                                cachedAppCtx = ctx.applicationContext
                                lastError = null
                                diagDir = ctx.filesDir?.absolutePath
                                currentMode = InjectMode.ROOT
                                currentSink = null
                                currentGen = g
                                injectResampler.requestReset()
                            }
                        }
                        g to life.newTicket(g)
                    }
                }
            }.getOrElse { t ->
                val error = t.message ?: t.javaClass.simpleName
                lastError = error
                runCatching { onState(false, error, false) }
                return@Thread
            }
            val session = startSession ?: run {
                onState(false, ERR_SUPERSEDED, true)
                return@Thread
            }
            val gen = session.first
            val ticket = session.second
            var ok = false
            var err: String? = null
            // 取消 = 本请求被更新的请求（或 release）取代，既不是成功也不是失败。
            // UI 必须能把「建立中」复位，但不能用取消去覆盖新请求的提示语。
            var cancelled = false
            var pendingSocket: java.net.Socket? = null
            var startLaunch: RootHelperLaunch? = null
            fun cancelStart(phase: String) {
                err = "$ERR_SUPERSEDED（gen=$gen，阶段=$phase）"
                diag("启动作废：$err")
                cancelled = true
                cleanupHelper(gen, reason = "启动取消")
            }
            try {
                val su = suPath() ?: throw IllegalStateException("需要 root（未找到可用的 su）")
                // 【P0-01】落盘前确认自己仍是 owner：
                // 若期间又有人 startHelper，本次启动应立即作废，
                // 否则两个线程会同时 stageAssets + 抢同一个 dex/env.sh。
                val staged = synchronized(helperAssetsLock) {
                    val canStage = synchronized(lifecycleCleanupLock) {
                        helperStartRequests.isCurrent(startRequest) && isOwner(gen)
                    }
                    if (!canStage) false else {
                        stageAssets(ctx)?.let { throw IllegalStateException(it) }
                        true
                    }
                }
                if (!staged) {
                    cancelStart("落盘前")
                    return@Thread
                }

                val dir = helperDir
                val status = "$dir/inject_status.txt"
                val log = "$dir/inject.log"

                // 清场（TCP 模式不再需要 FIFO）
                // 【v0.1.5 修】必须确认 stop 真的被删掉：helper 主循环第一件事就是
                // `while (!new File(stopPath).exists())`，若上一轮 stop 残留，
                // helper 建好 ServerSocket 后立刻退出 → App 侧只看到「连不上端口」。
                // 【v0.1.5 修2】先写 stop 让旧 helper 走"干净注销"路径，
                // 再 pkill。历史坑：直接 kill -9 会让 AudioPolicy 悬挂，
                // 下一次 registerAudioPolicy 返回 -1（helper 侧表现为
                // phase=ERROR error=register rc=-1），App 侧表现为连不上端口。
                // 【v0.1.5 修3】清场必须等到「旧 helper 进程真的没了」。
                // 只发 stop 就往下走是错的：旧 helper 还活着 → 它的 AudioPolicy
                // 仍占着系统槽位 → 新 helper registerAudioPolicy 返回 -1 →
                // App 侧只看到「连不上端口」，完全看不出真因。
                // 策略：stop(优雅注销) → 轮询等进程消失(最多 6s) → pkill 兜底 →
                //      再轮询 → 确认 stop 文件已删。
                // 注意：不能用 pgrep/pkill 判断（本机 termux 的 pgrep 缺
                // libprocps.so，且部分 ROM 上 pkill -f 匹配不可靠）。
                // 用纯 /proc 遍历，最稳。
                // 匹配模式必须带 app_process 前缀：否则 `sh -c "...VmicInject..."`
                // 这条 shell 自身也会被命中，导致永远判定"还有残留"。
                // 【v0.2.9 关键修复：policy 槽位泄漏是所有"通道打不开"的总根因】
                // 实测证据（2026-11-09）：
                //   · dumpsys audio 里有一个 "6 AudioMix, route flags=0x2" 的策略
                //     一直挂着 —— 它的宿主是我上一次测试忘记停的 helper 进程
                //     (PID 21153)，进程活着 → audioserver 永远不会回收该策略。
                //   · 系统只允许一个这类 LOOP_BACK 策略，所以之后再怎么启动
                //     都会 registerAudioPolicy rc=-1，且 clearStalePolicies()
                //     在本 ROM 上拿不到 listAudioPolicies（cleared=-1）。
                //   · 旧匹配模式 "app_process*VmicInject*" 匹配的是 cmdline 的
                //     **第一个字段前缀**，而 cmdline 是 "\0" 分隔的：
                //     "/system/bin/app_process\0/system/bin\0VmicInject\0..."
                //     tr 成空格后是 " /system/bin/app_process /system/bin VmicInject"
                //     —— 开头有个空格，所以 app_process* 永远匹配不上！
                //     这就是"清了场但进程还在"的真正原因。
                // 正确匹配：直接用 *VmicInject* （VmicProbe/VmicLoop 等探针不受影响）。
                // 【v0.3.0 精确匹配：用 comm 而不是 cmdline】
                // 实测（2026-11-09）：helper（app_process 启动）的 /proc/PID/comm 是 "main"，
                // 而所有 sh -c 包装层/清理脚本自身的 comm 是 "sh"。
                // 只按 cmdline 含 "VmicInject" 匹配会把自己的 sh -c 也命中 ——
                // 结果是 force 把自己杀掉，后面的 `rm -f stop` 永远执行不到，
                // 于是 stop 残留 → 下一次 helper 起来就秒退（这才是反复失败的完整链条）。
                // 改用 "comm==main 且 cmdline 含 VmicInject" 双重判定，精确且不会自杀。
                val alive = "for p in /proc/[0-9]*; do " +
                    "[ \"\$(cat \$p/comm 2>/dev/null)\" = main ] || continue; " +
                    "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                    "case \"\$c\" in *VmicInject*) exit 0;; esac; done; exit 1"
                val force = "for p in /proc/[0-9]*; do " +
                    "[ \"\$(cat \$p/comm 2>/dev/null)\" = main ] || continue; " +
                    "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                    "case \"\$c\" in *VmicInject*) " +
                    "kill -9 \${p#/proc/} 2>/dev/null;; esac; done"
                // 【v0.2.4 重写：注入通道启动失败的完整根因链】
                // 旧顺序 touch stop → 等 → pkill → 再轮询 → rm stop，
                // 但 pkill -f 在本机（termux 缺 libprocps.so / 部分 ROM 不带 -f）
                // 经常什么都没杀，于是：
                //   · 旧 helper 还活着 → 它的 AudioPolicy 占着系统槽位
                //   · 新 helper registerAudioPolicy → rc=-1
                //   · App 只看到「helper 未就绪」
                // 这里改成纯 /proc 遍历（不依赖 pkill），并且**最后一定确认 stop 不存在**，
                // 因为新 helper 的主循环第一件事就是看 stop —— 残留 = 秒退。
                // 【v0.3.0 修】旧写法用 "sh -c '$alive'" 把整段脚本塞进单引号，
                // 而 $alive 自己内部就有单引号（tr '\0' ' '）→ 引号嵌套被破坏，
                // 实际执行的是被截断的残句，"杀进程"这一步从来没成功过。
                // 改法：把 alive/force 收进 shell 函数，同进程内直接调用，不套引号。
                val setup = "alive() { for p in /proc/[0-9]*; do " +
                    "[ \"\$(cat \$p/comm 2>/dev/null)\" = main ] || continue; " +
                    "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                    "case \"\$c\" in *VmicInject*) return 0;; esac; done; return 1; }; " +
                    "force() { for p in /proc/[0-9]*; do " +
                    "[ \"\$(cat \$p/comm 2>/dev/null)\" = main ] || continue; " +
                    "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                    "case \"\$c\" in *VmicInject*) kill -9 \${p#/proc/} 2>/dev/null;; " +
                    "esac; done; }; " +
                    "touch '$dir/stop' 2>/dev/null; " +
                    "if alive; then " +
                    // No residual helper at first check: skip both force() and its 0.5 s wait.
                    "for i in 1 2 3 4 5 6 7 8; do alive || break; sleep 0.2; done; " +
                    "if alive; then force; sleep 0.5; " +
                    "for i in 1 2 3 4 5 6; do alive || break; sleep 0.2; done; fi; fi; " +
                    "rm -f '$status' '$log' '$dir/stop'; " +
                    "for i in 1 2 3 4 5 6; do " +
                    "[ -e '$dir/stop' ] || break; " +
                    "rm -f '$dir/stop'; sleep 0.12; done; " +
                    "rm -f '$dir/stop'"

                // 启 helper：第一个参数是端口，传 0 = 由系统分配（动态端口）。
                // 【v0.2.2】固定端口 17321 一旦被别的进程占用，App 就永远
                // 「连不上 helper 端口」，而且用户完全看不出原因。
                // 必须先 source env.sh 才有 BOOTCLASSPATH。
                //
                // ★★★ 【v0.3.9 根因修复：LD_LIBRARY_PATH 污染 = 注入时好时坏的总根源】★★★
                //
                // 真机实拍到的崩溃（helper_boot.log）：
                //   CANNOT LINK EXECUTABLE "/system/bin/app_process":
                //   cannot locate symbol "_ZNSt3__122__libcpp_verbose_abortEPKcz"
                //   referenced by "/system/lib64/libandroid_runtime.so"
                //
                // 解码这个符号：std::__1::__libcpp_verbose_abort(char const*, ...)
                // 它是 **较新版 libc++** 才有的。而我们的 App 用 Chaquopy 跑
                // Python/ONNX，Chaquopy 会把 App 自己的 libc++_shared.so
                // 加进 LD_LIBRARY_PATH —— 那个版本更老，没有这个符号。
                //
                // 于是：App 通过 su -c 启动 helper 时，LD_LIBRARY_PATH 被**继承**，
                // app_process 的动态链接器优先找到了 App 的老 libc++，
                // 系统的 libandroid_runtime.so 要的新符号找不到 → 链接失败 → abort。
                //
                // 这也解释了"别人的 App 为什么能起来"：
                //   别人的 App 不跑 Chaquopy，进程里没有这个污染。
                // 也解释了"时好时坏、启动慢、经常崩"：
                //   取决于那一刻 Chaquopy 有没有把 Python 加载起来 ——
                //   引擎跑过 ONNX 之后 LD_LIBRARY_PATH 就被污染了，
                //   所以"先开变声再开注入"几乎必然崩，"冷启动直接开注入"偶尔能成。
                //
                // 修法：启动 helper 时**显式清空 LD_LIBRARY_PATH / LD_PRELOAD**，
                // 让它只用系统库。这是最关键的一行。
                //
                // 【v0.4.3 / P0-02】环境清理已收归 suExec()，此处不再重复拼接。
                // 同时**删掉**原先硬编码的
                //   export LD_LIBRARY_PATH=/system/lib64:/system_ext/lib64:/vendor/lib64
                // 理由（任务要求 4、5：不强制固定路径、保留系统默认搜索行为）：
                //   · env.sh 本身不设 LD_LIBRARY_PATH，unset 后就回到系统默认；
                //   · 真机实测"仅 unset / 显式 export 系统路径"两条路都能起 helper
                //     （phase=LISTEN tracks=2 port=39117, policy 2→3）；
                //   · 写死路径会把某个 ROM 的目录布局固化进代码，换机型可能反而找不到库。
                val bootLog = "$dir/helper_boot.log"
                // 【OPT-C.2 孤儿自愈】把本 App 的 pid 写进 vmic 目录：
                // helper 周期检查 /proc/<pid> 是否还在；App 被系统 LMK 杀死后
                // helper 会自我退出并释放 AudioPolicy（实测发现过孤儿 helper
                // 长期残留——root 进程不参与 LMK，必须自愈）。
                val run = "echo ${android.os.Process.myPid()} > '$dir/app_pid'; " +
                    "cd '$dir' || exit 125; . '$dir/env.sh' || exit 125; " +
                    "export VMIC_STATE_DIR='$dir' CLASSPATH='$dir/vmic_inject.dex'; " +
                    "exec /system/bin/app_process " +
                    "/system/bin VmicInject 0 ${presetsOverride?.distinct()?.joinToString(",") ?: presetList(targets)} app " +
                    "excludeuid=${ctx.applicationInfo.uid} " +
                    ">>'$bootLog' 2>&1"
                // 最后一次资格检查、发布取消许可、su 拉起和 PID 握手与 release 共用锁。
                // shell 必须先登记 PID 再检查许可；exec 保持 PID，禁止后台 fork 脱离清理。
                // Creating the private launch token is file I/O, so do it before taking the
                // lifecycle lock. If the request went stale, the unused token is removed below.
                val launch = RootHelperLaunch(java.io.File(dir), gen)
                val launched = helperStartRequests.runIfCurrent(startRequest, lifecycleCleanupLock) {
                    if (!isOwner(gen)) false else {
                        rootHelperLaunch = launch
                        startLaunch = launch
                        val proc = suExec(su, launch.command(setup + "; " + launch.preparedCommand() + launch.permissionCheck() + run))
                        helperProc = proc
                        val pidDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
                        while (!launch.hasPid() && proc.isAlive && System.nanoTime() < pidDeadline) Thread.sleep(20)
                        check(launch.hasPid()) { "Root helper 启动 PID 握手超时" }
                        true
                    }
                }
                if (!launched) {
                    runCatching { launch.cancel() }
                    launch.removePidFile()
                    cancelStart("fork 前")
                    return@Thread
                }

                // 清场完成前不能读共享 status/log，避免把上一代端口当成本代。
                val prepareDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20)
                while (isOwner(gen) && startLaunch?.isPrepared() != true && System.nanoTime() < prepareDeadline) Thread.sleep(20)
                if (!isOwner(gen)) {
                    cancelStart("清场握手")
                    return@Thread
                }
                check(startLaunch?.isPrepared() == true) { "Root helper 清场握手超时" }

                // 【v0.2.9】启动后实证校验：16 秒内必须拿到 port。
                // 失败时把**真实原因**查出来告诉用户，而不是干巴巴的"未就绪"。
                // 实测确认的两类失败：
                //   ① dumpsys audio 里还挂着 6-AudioMix 的 LOOP_BACK 策略
                //      → 系统槽位被占，registerAudioPolicy 永远 rc=-1
                //   ② helper 进程根本没起来（dex/env/权限问题）
                // 【v0.3.0 修：这就是"每次都说 helper 未就绪"的直接原因】
                // helper 在 registerAudioPolicy 失败时会做 6 次退避重试：
                //   700 + 1400 + 2100 + 2800 + 3500 + 4200 = 14700ms
                // 然后才写 status=RETRY / 或最终 READY。
                // 而 App 只等 12000ms —— 比 helper 早 2.7 秒判死，
                // 所以哪怕 helper 最终会成功，App 也永远先看到"未就绪"。
                // 实测（2026-11-09）：手动跑同一命令，8 秒就出 LISTEN；
                // 但在有 policy 残留时 helper 要走满 14.7s，App 直接超时。
                // 正确做法：等 22 秒（14.7s 重试 + 建轨 + 余量），
                // 并且每轮同时读 status 和 log —— 有些 ROM 上 status 写入失败
                // 但 log 里已经有 "listening port=NNNNN"。
                val tStart = System.currentTimeMillis()
                val deadline = tStart + 22000
                var ready = false
                var port = 0
                while (System.currentTimeMillis() < deadline) {
                    // 【P0-01】轮询期间随时可能被新会话取代（用户连点、熔断 release）。
                    // 一旦不是 owner 就必须立刻停手：继续读下去只会把**别人**的
                    // status/log 当自己的，然后抛出一个错误的"未就绪"。
                    if (!isOwner(gen)) {
                        cancelStart("轮询")
                        return@Thread
                    }
                    // 同时读 status 与 log：有些情况下 status 没写成（进程被杀在写之前），
                    // 但 log 里已有 "listening 127.0.0.1:NNNNN"，两个都认。
                    // 【v0.4.3 / P0-02】走 suExec —— 这里虽然只用了 cat/tail（toybox 不受污染影响），
                    // 但统一入口可以避免以后有人往这段命令里加 dumpsys 时又踩同一个坑。
                    val pb = runCatching {
                        suExec(su,
                            "cat '$status' 2>/dev/null; " +
                            "echo; echo '###'; tail -6 '$log' 2>/dev/null")
                    }.getOrNull()
                    val txt = if (pb != null && pb.waitFor(2, java.util.concurrent.TimeUnit.SECONDS))
                        pb.inputStream.bufferedReader().readText() else ""
                    // 【v0.4.18a / S2 修】取【最后一次】port= 匹配而不是第一个：
                    // status 可能是上一代的残留（真机实证 port=34037），而 log
                    // tail 里才是本代 helper 的最新 listening 端口。第一个匹配
                    // 会稳定读到旧端口。findAll + last = 时间上最新的值。
                    val m = Regex("port=(\\d+)").findAll(txt).lastOrNull()
                        ?: Regex("listening[^:]*:(\\d+)").findAll(txt).lastOrNull()
                    val p2 = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    if (p2 > 0) {
                        port = p2
                        ready = true
                        // 【v0.4.11a / P1-D】顺手把 helper 真实建成的注入轨数记下来。
                        // helper 的 status 里一直有 "tracks=N"（dex 里的
                        // "READY tracks=%d port=%d" 格式），但 Kotlin 侧从来没解析过，
                        // 导致 UI 恒显示「已注册 0 条注入轨」—— 用户看到这个数字
                        // 会以为注入根本没建立，而实际上 AudioPolicy 已经注册成功。
                        trackCountReported = Regex("tracks=(\\d+)")
                            .find(txt)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
                        break
                    }
                    if (txt.contains("phase=ERROR")) throw IllegalStateException(txt.trim())
                    Thread.sleep(250)
                }
                if (!ready) {
                    // 【v0.2.9】失败时做三件事，把"未就绪"变成可操作的信息：
                    //   1. 读 status/log
                    //   2. 查进程是否还在
                    //   3. 查 audioserver 里是否还挂着 LOOP_BACK 策略（真正的元凶）
                    //
                    // 【v0.4.3 / P0-02 关键修复】这一整段原先是裸 ProcessBuilder —— 
                    // 它内部调用 dumpsys audio，在 Chaquopy 污染下**必然** CANNOT LINK，
                    // 于是 `--policy--` 永远空，"系统槽位被占"这条最关键的诊断永远不成立，
                    // 用户只能看到无意义的 `helper 未就绪`。改走 suExec 后 dumpsys 才真的能跑。
                    val diag = runCatching {
                        suExec(su,
                            "echo '--status--'; cat '$status' 2>/dev/null; " +
                            "echo '--log--'; tail -20 '$log' 2>/dev/null; " +
                            // 【v0.3.8】这两份才是崩溃在 Java 之前的唯一线索
                            "echo '--bootlog--'; tail -30 '$dir/helper_boot.log' 2>/dev/null; " +
                            "echo '--dex--'; ls -l '$dir/vmic_inject.dex' 2>/dev/null; " +
                            "echo '--proc--'; for p in /proc/[0-9]*; do " +
                            "[ \"\$(cat \$p/comm 2>/dev/null)\" = main ] || continue; " +
                            "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                            "case \"\$c\" in *VmicInject*) echo \"alive \${p#/proc/}\";; " +
                            "esac; done; " +
                            "echo '--policy--'; dumpsys audio 2>/dev/null | " +
                            "grep -E '^[1-9] AudioMix' | head -3")
                            .inputStream.bufferedReader().readText()
                    }.getOrDefault("")
                    val dbg = diag.ifBlank {
                        runCatching {
                            // 【v0.4.3 / P0-02】统一入口
                            suExec(su, "cat '$status' '$log' 2>/dev/null")
                                .inputStream.bufferedReader().readText()
                        }.getOrDefault("")
                    }
                    // 【v0.3.7 修：诊断全空时用户什么也看不到】
                    // 真机截图出现：--status-- --log-- --proc-- --policy-- 四个标题
                    // 后面全空，等于把"失败"两个字翻成二十个字符。
                    // 原因：`su -c` 在部分 ROM/Shizuku 环境下对复合命令返回空，
                    // 而且没有兜底文案。
                    // 现在：真的拿不到任何信息时，给出**可能原因 + 可执行动作**，
                    // 而不是一串空标题。
                    if (dbg.isBlank() || dbg.replace(" ", "").replace("\n", "")
                            .matches(Regex("--status---log---proc---policy--.*"))) {
                        throw IllegalStateException(
                            "注入通道启动失败，且无法读取 helper 状态（su 执行返回空）。\n\n" +
                                "可能原因（按概率排序）：\n" +
                                "1. root 授权弹窗还没点确认 —— 请在 KernelSU/Magisk 里允许本应用\n" +
                                "2. 上一次注入没退干净，系统槽位仍被占用 —— 重启手机一次即可\n" +
                                "3. 部分定制 ROM 限制 app_process —— 查看 /data/data/${ctx.packageName}/files/vmic/inject.log\n\n" +
                                "已尝试: 清理旧 helper、删 stop、等待 22 秒\n" +
                                "诊断命令返回: ${if (dbg.isBlank()) "（空）" else dbg.take(200)}"
                        )
                    }
                    // 把 LOOP_BACK 策略残留翻译成人话
                    if (dbg.contains("AudioMix") && Regex("^[1-9] AudioMix", RegexOption.MULTILINE).containsMatchIn(dbg)) {
                        throw IllegalStateException(
                            "注入通道被占用：系统里还挂着一个未释放的路由策略。\n" +
                            "请【重启一次手机】即可彻底恢复（不需重装 App）。\n" +
                            "技术细节：dumpsys audio 里存在 >0 AudioMix 的 LOOP_BACK 策略，" +
                            "系统只允许一个，占住后 registerAudioPolicy 永远返回 -1。\n\n" + dbg)
                    }
                    throw IllegalStateException("helper 未就绪: ${dbg.take(300)}")
                }

                // 连 helper（重试：helper 可能还在 bind）
                // 【v0.4.18a / S2 修：端口竞态】真机实证（2026-11-11 02:56）：
                //   上一代 helper 的 status 里残留 port=34037，新 helper 实际
                //   listening 44345。App 从轮询读到旧端口 → 连 5 秒全失败 →
                //   报"连不上"→ cleanupHelper 把【已经健康的 helper】杀掉。
                //   修法两层：
                //   ① 连接失败时重读 status/log 取最新 port 再试一轮（helper
                //      的 status 写入晚于 listen，轮询窗口内可能拿到旧值）；
                //   ② 整个重试期间【不写 stop 文件、不杀进程】—— 端口连不上
                //      大概率是我们读错了端口，而不是 helper 坏了。
                var sock: java.net.Socket? = null
                val cd = System.currentTimeMillis() + 5000
                var refreshedOnce = false   // S2：是否已因旧端口重取过一次
                while (System.currentTimeMillis() < cd) {
                    sock = runCatching {
                        java.net.Socket("127.0.0.1", port).also {
                            it.tcpNoDelay = true
                        }
                    }.getOrNull()
                    if (sock != null) break
                    Thread.sleep(120)
                    // 5 秒窗口过半仍连不上 → 重读 status/log 拿最新端口。
                    if (!refreshedOnce && System.currentTimeMillis() > tStart + (deadline - tStart) / 2 + 5000) {
                        refreshedOnce = true
                        val txt2 = runCatching {
                            suExec(su, "cat '$status' 2>/dev/null; echo; tail -4 '$log' 2>/dev/null")
                                .inputStream.bufferedReader().readText()
                        }.getOrDefault("")
                        val m2 = Regex("port=(\\d+)").find(txt2)
                            ?: Regex("listening[^:]*:(\\d+)").find(txt2)
                        val pNew = m2?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                        if (pNew > 0 && pNew != port) {
                            diag("端口竞态：$port 连不上，status 现报 $pNew，改连新端口")
                            port = pNew
                            // 用新端口重置整个重试窗口
                            val cd2 = System.currentTimeMillis() + 5000
                            while (System.currentTimeMillis() < cd2 && sock == null) {
                                sock = runCatching {
                                    java.net.Socket("127.0.0.1", port).also { it.tcpNoDelay = true }
                                }.getOrNull()
                                if (sock == null) Thread.sleep(120)
                            }
                            break
                        }
                    }
                }
                if (sock == null) {
                    val dbg = runCatching {
                        // 【v0.4.3 / P0-02】统一入口
                        suExec(su, "cat '$status' '$log' 2>/dev/null")
                            .inputStream.bufferedReader().readText()
                    }.getOrDefault("")
                    // 【v0.4.18a / S2】失败信息里给出双端口对照，方便一眼看出
                    // "App 连的"和"helper 实际 listening"不一致。
                    val actual = Regex("listening[^:]*:(\\d+)").find(dbg)
                        ?.groupValues?.getOrNull(1)
                    throw IllegalStateException(
                        "连不上 helper 端口 $port" +
                            (actual?.let { "（helper 日志显示实际监听 $it）" } ?: "") +
                            "｜${dbg.replace("\n", " ").take(260)}")
                }
                pendingSocket = sock
                val output = sock.getOutputStream()
                // 【P1-G】必须发 VMIC 握手头，否则 helper 在读到第一个样本时就判
                // 「魔数不对（期望 VMIC）」并立即断连 —— 表现是 App 显示已注册、
                // 端口也连上了，但一帧数据都进不去，对方听到静音。
                // 协议：b"VMIC" + 1 字节版本号（helper 侧 MAGIC + VER=1）。
                runCatching {
                    output.write(byteArrayOf('V'.code.toByte(), 'M'.code.toByte(),
                        'I'.code.toByte(), 'C'.code.toByte(), 1))
                    output.flush()
                }.onFailure { throw IllegalStateException("VMIC 握手写失败: $it") }
                val committed = synchronized(lifecycleCleanupLock) {
                    if (!life.isOwner(gen) || !helperStartRequests.isCurrent(startRequest)) false else synchronized(this) {
                        sinkStream = output
                        currentSink = TcpInjectSink(gen)
                        currentGen = gen
                        currentMode = InjectMode.ROOT
                        route = InjectRoute(gen, uids = null, presets = (presetsOverride ?: presetsOf(targets)).toSet())
                        routeOpenedNs = System.nanoTime()
                        registered = true
                        true
                    }
                }
                if (!committed) throw IllegalStateException(ERR_SUPERSEDED)
                pendingSocket = null // ownership transferred to sinkStream
                diag("helper READY presets=${presetList(targets)} tcp=$port gen=$gen")
                WhaleVcTileService.requestSync(ctx)
                ok = true
            } catch (t: Throwable) {
                err = t.message ?: t.javaClass.simpleName
                cancelled = !isOwner(gen) || !helperStartRequests.isCurrent(startRequest)
                if (!cancelled) lastError = err
                diag("helper 启动失败: $err（gen=$gen）")
                // 【P0-01】失败清理必须带自己的代际号：
                // 如果期间已经有人启动新一代，这里的清理会被 isOwner 拦掉，
                // 不会把别人刚起来的 helper 停掉。
                cleanupHelper(gen, reason = "启动失败回滚")
            } finally {
                runCatching { pendingSocket?.close() }
                // 每条 return 和异常均经过终态票；cancelStart 已交付时会被抑制。
                finishStart(gen, ticket, ok, err, cancelled, onState)
            }
        }, "vmic-start").start()
    }

    /** Shizuku shell 注入入口；所有清场与代际领号通过 HelperGen.beginAfterCleanup 原子排序。 */
    fun startShizuku(
        ctx: Context,
        targets: List<Target>,
        uids: IntArray = IntArray(0),
        onState: (ok: Boolean, err: String?, cancelled: Boolean) -> Unit,
    ) {
        val appCtx = ctx.applicationContext
        cachedAppCtx = appCtx
        val startRequest = synchronized(lifecycleCleanupLock) { helperStartRequests.reserve() }
        Thread({
            var gen = 0
            try {
            gen = synchronized(lifecycleCleanupLock) {
                if (!helperStartRequests.isCurrent(startRequest)) {
                    0
                } else {
                    val g = life.beginAfterCleanup { stale ->
                        val staleSink = currentSink
                        val staleBinder = if (currentMode == InjectMode.SHIZUKU) WhaleShizukuLauncher.currentBinderToken() else null
                        if (currentMode == InjectMode.SHIZUKU) runCatching { staleSink?.flushSilence() }
                        cleanupDetached(stale, "startShizuku 前置清场", expectedBinder = staleBinder)
                    }
                    synchronized(this) {
                        if (life.isOwner(g)) {
                            currentSink = null
                            currentGen = g
                            currentMode = InjectMode.SHIZUKU
                            registered = false
                            lastError = null
                            injectResampler.requestReset()
                        }
                    }
                    g
                }
            }
            if (gen == 0) {
                onState(false, ERR_SUPERSEDED, true)
                return@Thread
            }

            val gateErr = WhaleShizukuLauncher.gateBlockedReason(appCtx)
            if (gateErr != null) {
                if (!cleanupHelper(gen, "Shizuku 记忆门拒绝")) {
                    onState(false, ERR_SUPERSEDED, true)
                    return@Thread
                }
                lastError = gateErr
                onState(false, gateErr, false)
                return@Thread
            }
            val latch = java.util.concurrent.CountDownLatch(1)
            val result = java.util.concurrent.atomic.AtomicReference<String?>("连接注入服务失败")
            WhaleShizukuLauncher.ensureBound(appCtx, onReady = { result.set(null); latch.countDown() }, onFail = { result.set(it); latch.countDown() })
            if (!latch.await(40, java.util.concurrent.TimeUnit.SECONDS)) result.set("注入服务连接超时")
            val bindErr = result.get()
            val boundToken = if (bindErr == null) WhaleShizukuLauncher.currentBinderToken() else null
            if (bindErr != null) {
                if (!cleanupHelper(gen, "Shizuku bind 失败")) {
                    stopBinderIfUnowned(gen, appCtx, boundToken)
                    onState(false, ERR_SUPERSEDED, true)
                    return@Thread
                }
                lastError = bindErr
                onState(false, bindErr, false)
                return@Thread
            }
            if (!life.isOwner(gen)) { onState(false, ERR_SUPERSEDED, true); return@Thread }
            if (boundToken == null) {
                if (!cleanupHelper(gen, "Shizuku Binder token 丢失")) {
                    onState(false, ERR_SUPERSEDED, true)
                    return@Thread
                }
                lastError = "注入服务连接已断开"
                onState(false, lastError, false)
                return@Thread
            }
            val auto = uids.isEmpty()
            val presets = shizukuPresets(targets)
            val armErr = WhaleShizukuLauncher.arm(uids, auto, 60_000L, presets, boundToken)
            if (armErr != null) {
                if (!cleanupHelper(gen, "Shizuku arm 失败")) {
                    onState(false, ERR_SUPERSEDED, true)
                    return@Thread
                }
                if (com.rvc.app.inject.ShellRouteGate.isRoutingErr(armErr)) WhaleShizukuLauncher.rememberShellNoRoute(appCtx)
                lastError = armErr
                onState(false, armErr, false)
                return@Thread
            }
            var ownerAfterArm = false
            val started = synchronized(lifecycleCleanupLock) {
                ownerAfterArm = life.isOwner(gen)
                if (!ownerAfterArm) false
                else synchronized(this) {
                    // PR-D3C：同步 Binder transact 只在独立 ShizukuPushWriter 线程执行，
                    // rvc-playback 只做有界入队；会话被取代（currentGen 变化）后排队块全部作废。
                    currentSink = ShizukuPushWriter(
                        inner = BinderInjectSink(WhaleShizukuLauncher, gen),
                        gen = gen,
                        stillCurrent = { currentGen == gen },
                        onWriterStart = { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) },
                        onDead = { binderLost(gen) },
                        onTurn = { if (currentGen == gen) _deliveryTurns.update { it + 1 } },
                    )
                    currentGen = gen
                    currentMode = InjectMode.SHIZUKU
                    route = InjectRoute.shizuku(gen, uids.toSet(), asked = presets.toSet())
                    routeOpenedNs = System.nanoTime()
                    registered = true
                    lastError = null
                    true
                }
            }
            if (!started) {
                stopBinderIfUnowned(gen, appCtx, boundToken)
                onState(false, ERR_SUPERSEDED, true)
                return@Thread
            }
            onState(true, null, false)
            } catch (t: Throwable) {
                val err = t.message ?: t.javaClass.simpleName
                lastError = err
                if (gen != 0) runCatching { cleanupHelper(gen, "Shizuku start uncaught exception") }
                runCatching { onState(false, err, false) }
            }
        }, "vmic-shizuku-start").apply { isDaemon = true; start() }
    }

    /** 同步版（会阻塞）——只允许在后台线程调用，禁止主线程。 */
    fun installHelper(ctx: Context, targets: List<Target>): String? {
        val latch = java.util.concurrent.CountDownLatch(1)
        val box = arrayOfNulls<String>(1)
        startHelper(ctx, targets, onState = { _, e, _ -> box[0] = e; latch.countDown() })
        latch.await(20, java.util.concurrent.TimeUnit.SECONDS)
        return box[0]
    }

    /** 写一帧 PCM16 mono（48k）给 helper。 */
    fun write(pcm: ShortArray, offset: Int = 0, len: Int = pcm.size): Int {
        val fo = sinkStream ?: return if (registered) 0 else -1
        return try {
            synchronized(rootWriteLock) {
                val need = len * 2
                if (rootWriteBytes.size < need) rootWriteBytes = ByteArray(need)
                val bytes = rootWriteBytes
                for (i in 0 until len) {
                    val v = pcm[offset + i].toInt()
                    bytes[2 * i] = (v and 0xFF).toByte()
                    bytes[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
                }
                fo.write(bytes, 0, need)
            }
            len
        } catch (e: Throwable) {
            // 【v0.4.0】写失败 = helper 已经不在了（stop 文件自杀 / 被系统杀）。
            // 这里必须把 registered 撤掉：否则 UI 永远显示「已注册」，
            // 用户以为在变声，对方听到的是静音 —— 最坏的一种失败。
            //
            // 【P0-01】但不能无条件撤：如果这条写失败的调用属于**旧代际**
            // （比如旧线程在 new 会话建立后才走到这里），无条件置 false 会把
            // 新会话的存活标志一起抹掉。改成只在写端仍是当前这个流时才清。
            val msg = e.message ?: e.javaClass.simpleName
            val current = synchronized(this) { fo === sinkStream }
            if (current) {
                if (registered) {
                    lastError = "注入通道已断开（helper 退出）: $msg"
                    diag("write 失败，判定 helper 已退出: $msg")
                }
                val gen = currentGen
                val wasOpen = registered
                registered = false
                runCatching { sinkStream?.close() }
                sinkStream = null
                if (wasOpen && gen != 0) _lostGen.value = gen
            } else {
                diag("write 失败但已非当前流（旧代际），忽略: $msg")
            }
            0
        }
    }

    /**
     * 清理 helper。**必须带代际号**。
     *
     * 【v0.4.4 / P0-01 核心】为什么必须带 gen：
     *   调用者来自两条互不相关的线程 ——
     *     · UI 触发的 startHelper 后台线程（"vmic-start"）
     *     · AppAudioPreview 的音频 worker（"rvc-app-preview"，熔断/失速时调 release）
     *   旧实现在这里**无条件** touch stop + rm status/log，于是旧任务的迟到清理
     *   会杀掉刚起来的新 helper、并删掉它的状态文件。单测已复现（用例 A）：
     *     helperAlive=false status=false 误杀=1
     *
     * 门禁规则（三条同时满足才允许动：
     *   ① gen == ownerGen            → 只有当前会话有权被清理
     *   ② ownerGen 被原子地置 0      → 重复 cleanup 自然幂等，不会二次执行
     *   ③ 所有文件操作都在这之后     → 旧代际连 rm 都走不到
     *
     * 【v0.4.10a / P1-C】本函数现在**只负责认领**，真正的清理搬到
     * [cleanupDetached]。这样"让位"与"清场"两个动作可以分开调用：
     * startHelper 需要「先让位、再清场、最后才领号」，而 release /
     * 失败回滚只需要「认领 + 一次清场」。
     *
     * @param gen    发起者捕获的代际号
     * @param reason 仅用于诊断日志
     * @return true = 真的执行了清理；false = 旧代际请求，已丢弃
     */
    private fun cleanupHelper(gen: Int, reason: String = ""): Boolean = synchronized(lifecycleCleanupLock) {
        // Claim and resource cleanup are serialized against beginAfterCleanup to prevent a
        // successor owner from being created before this generation finishes detached cleanup.
        if (!life.claim(gen)) {
            diag("cleanup 已丢弃（旧代际 gen=$gen owner=${life.currentOwner} ${reason}）")
            return@synchronized false
        }
        cleanupDetached(gen, reason)
        true
    }

    /**
     * 【P1-C 新增】清理一个**已经被让位**的代际。
     *
     * 前置条件：调用者已经通过 [detachOwner] 或 [cleanupHelper] 把 ownerGen
     * 置 0，因此此刻没有任何并发者能把清理目标指到自己身上。
     * 这里绝不再读 ownerGen 做判断 —— 那是竞态的入口。
     */
    private fun cleanupDetached(gen: Int, reason: String = "", expectedBinder: android.os.IBinder? = null) {
        // 从这里开始才是"当前会话独占"的清理区。
        val launch = rootHelperLaunch?.takeIf { it.generation == gen }
        if (launch != null && !launch.cancel()) {
            diag("Root helper 启动许可本地撤销失败（gen=$gen），改由 root 清场脚本撤销")
        }
        val wasRegistered = registered
        val streamToFlush = sinkStream
        val oldSink = currentSink
        val oldMode = if (currentGen == gen) currentMode else InjectMode.NORMAL
        registered = false
        if (currentGen == gen) { currentSink = null; currentGen = 0; currentMode = InjectMode.NORMAL }
        if (oldSink !is TcpInjectSink) runCatching { oldSink?.release(gen) }
        if (oldMode == InjectMode.SHIZUKU) {
            val appCtx = cachedAppCtx
            if (appCtx != null) {
                if (expectedBinder != null) runCatching { WhaleShizukuLauncher.stopIfSameBinder(appCtx, expectedBinder) }
                else runCatching { WhaleShizukuLauncher.stop(appCtx) }
            }
        }
        // 【P1-D】helper 一死，它报告的轨数就失效了。
        // 不重置的话，UI 会拿着上一轮的 "N 条注入轨" 继续显示，
        // 而实际一条都没有 —— 又是一个"假状态"。
        trackCountReported = -1
        // 【借鉴 mobile-rvc】停机冲刷（Submix flush）：在断开 TCP 注入流前写入 ~120ms 零静音，
        // 冲掉 AudioPolicy/Submix 残留尾帧，避免微信/游戏在断开瞬间复读残音或产生爆音。
        if (wasRegistered && streamToFlush != null) {
            runCatching {
                val silenceBytes = ByteArray((INJECT_RATE * 120 / 1000) * 2) // 120ms @48k PCM16
                streamToFlush.write(silenceBytes)
                streamToFlush.flush()
            }
        }
        runCatching { streamToFlush?.close() }
        sinkStream = null
        if (helperDir.isNotEmpty() && InjectModeCleanupPolicy.needsRootTeardown(oldMode)) {
            val su = suPath()
            if (su != null) {
                // 【根因修复】原实现用 `sh -c '$alive'` / `sh -c '$force'`，
                // 但内部含 `tr '\0' ' '` 单引号嵌套，导致 shell 截断、清场轮询和强杀失效，
                // 残留孤儿 helper 占住唯一 LOOP_BACK AudioPolicy 槽位。
                // 改为与 startHelper() 一致的同进程 shell 函数定义，彻底消除单引号嵌套。
                val teardown = "alive() { for p in /proc/[0-9]*; do " +
                    "[ \"\$(cat \$p/comm 2>/dev/null)\" = main ] || continue; " +
                    "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                    "case \"\$c\" in *VmicInject*) return 0;; esac; done; return 1; }; " +
                    "force() { for p in /proc/[0-9]*; do " +
                    "[ \"\$(cat \$p/comm 2>/dev/null)\" = main ] || continue; " +
                    "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                    "case \"\$c\" in *VmicInject*) kill -9 \${p#/proc/} 2>/dev/null;; " +
                    "esac; done; }; " +
                    (launch?.revokeCommand() ?: "") +
                    "touch '$helperDir/stop' 2>/dev/null; " +
                    // ① 给 helper 优雅注销 AudioPolicy 的时间（每 300ms 检查一次）
                    "for i in 1 2 3 4 5 6 7 8 9 10 11 12; do " +
                    "alive || break; sleep 0.25; done; " +
                    // ② 还在就兜底强杀
                    (launch?.stopCommand() ?: "") + "force; sleep 0.5; " +
                    // ③ 等进程彻底消失（AudioPolicy 随进程死亡释放）
                    "for i in 1 2 3 4 5 6; do " +
                    "alive || break; sleep 0.2; done; " +
                    // ④ 彻底清掉 stop，避免下一次 helper 启动秒退
                    "rm -f '$helperDir/stop' '$helperDir/inject.fifo' 2>/dev/null; " +
                    "for i in 1 2 3 4 5 6; do " +
                    "[ -e '$helperDir/stop' ] || exit 0; " +
                    "rm -f '$helperDir/stop'; sleep 0.12; done; " +
                    "rm -f '$helperDir/stop'"
                runCatching {
                    suExec(su, teardown)
                        .waitFor(12, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
        }
        if (launch != null && rootHelperLaunch === launch) {
            runCatching { helperProc?.destroy() }
            helperProc = null
            launch.removePidFile()
            rootHelperLaunch = null
        } else if (rootHelperLaunch == null) {
            runCatching { helperProc?.destroy() }
            helperProc = null
        }
        diag("cleanup 完成（gen=$gen ${reason}）")
    }

    /** 关停 helper（公开入口：只有"当前 owner 代际"才能真的停）。
     *
     * 【v0.4.4 / P0-01】release() 原先无参，任何线程随时调都能停 helper ——
     * 这正是音频 worker 熔断时误杀新会话的通道。现在它捕获**调用这一刻**的
     * ownerGen 并转交 cleanupHelper 做门禁：如果调用时本就是旧代际，
     * 传下去的号必然与 ownerGen 不符，清理自然被丢弃。
     */
    fun release(ctx: Context? = null) {
        RvcDiagnostics.record("VirtualMicEngine.release")
        // 【P0-01】必须**一次原子读取** ownerGen 并据此决定动作。
        // 旧写法是两步：先 synchronized 判断 ownerGen != 0，出了临界区再 synchronized
        // 读 ownerGen —— 中间那段窗口里新会话可能刚 beginSession()，于是第二次读到的
        // 是**新代际**，release 就会把刚起来的新 helper 杀掉。合并成一次读即消除该窗口。
        val g = synchronized(lifecycleCleanupLock) {
            helperStartRequests.invalidateAll()
            val cur = synchronized(this) {
                val owner = life.currentOwner
                if (owner == 0) {
                    registered = false
                    runCatching { sinkStream?.close() }
                    sinkStream = null
                }
                owner
            }
            if (cur == 0 && currentMode == InjectMode.SHIZUKU) {
                (ctx ?: cachedAppCtx)?.let { runCatching { WhaleShizukuLauncher.stop(it) } }
            }
            cur
        }
        if (g == 0) {
            diag("release 忽略（无存活会话）")
            if (ctx != null) WhaleVcTileService.requestSync(ctx)
            return
        }
        releaseIfOwner(g, ctx)
        if (ctx != null) WhaleVcTileService.requestSync(ctx)
    }

    /**
     * 采集熔断（麦克风全零 / 引擎饿死）专用的有代际释放。
     *
     * 旧实现直接调无参 [release]：① 迟到的熔断线程可能收掉仲裁器 / 用户刚建好的新会话；
     * ② 不写原因，ViewModel 的 `_injectRunning` 仍为 true，看门狗 3 秒后只能把主动熔断
     * 误报成「注入通道已断开：helper 已退出」。现在只收 [gen] 这一代，并把 [reason] 写进 [lastError]。
     */
    fun releaseGenerationForFuse(ctx: Context, gen: Int, reason: String): Boolean {
        if (gen == 0) return false
        RvcDiagnostics.record("VirtualMicEngine.releaseGenerationForFuse")
        synchronized(this) { if (currentGen == gen) lastError = reason }
        val released = releaseIfOwner(gen, ctx)
        if (released) _lostGen.value = gen
        WhaleVcTileService.requestSync(ctx)
        return released
    }

    /** Release only if this generation atomically claims the lifecycle owner. */
    fun releaseIfOwner(gen: Int, ctx: Context? = null): Boolean = synchronized(lifecycleCleanupLock) {
        val sink = currentSink
        val mode = currentMode
        if (currentGen != gen || !life.claim(gen)) {
            diag("releaseIfOwner 已丢弃（旧代际 gen=$gen owner=${life.currentOwner} currentGen=$currentGen）")
            return@synchronized false
        }
        if (mode == InjectMode.SHIZUKU) runCatching { sink?.flushSilence() }
        if (ctx != null) cachedAppCtx = ctx.applicationContext
        cleanupDetached(gen, "releaseIfOwner")
        if (currentSink === sink) { currentSink = null; currentGen = 0; currentMode = InjectMode.NORMAL }
        if (sink !is TcpInjectSink) runCatching { sink?.release(gen) }
        true
    }

    /** Only stop a captured Binder if nobody owns a successor generation; serialize with new starts. */
    private fun stopBinderIfUnowned(gen: Int, context: Context, expected: android.os.IBinder?) {
        synchronized(lifecycleCleanupLock) {
            if (com.rvc.app.inject.BinderStopPolicy.shouldStopCapturedBinder(
                    generation = gen,
                    activeOwner = life.currentOwner,
                    binderStillSame = expected != null && expected.isBinderAlive,
                )
            ) {
                WhaleShizukuLauncher.stopIfSameBinder(context, expected)
            }
        }
    }

    fun currentOwnerGen(): Int = life.currentOwner

    /**
     * 把 RVC 输出（float32 @[srcRate]）重采样到 48k PCM16 并发给 helper。
     * 两步：① 绝对时间轴重采样（默认三次插值，块间相位连续；审查 E05）② float → PCM16 带软削波。
     */
    fun writeRvcOutput(src: FloatArray, srcRate: Int = 40_000, gain: Float = 1.0f): Int {
        if (!registered || src.isEmpty()) return if (registered) 0 else -1
        // PR-D3C：零逐块分配 —— 复用 playback 线程独占的输出缓冲（只在更大块时增长一次）。
        val need = injectResampler.maxOutputFor(src.size, srcRate)
        if (injectPcm.size < need) injectPcm = ShortArray(need)
        val dst = injectPcm
        val count = injectResampler.processInto(src, src.size, srcRate, gain, dst)
        if (count == 0) return 0
        // 【C4】注入底噪（Debug 开关，默认关）：给注入流垫 -60 dBFS 粉噪，
        // 防"全零注入流被目标 App 判为麦克风被抢而中止"。有信号时叠加在信号之下。
        if (comfortNoiseEnabled && currentMode != InjectMode.SHIZUKU) {
            for (i in 0 until count) {
                val v = dst[i] + (comfortNoise.next() * 32767f)
                dst[i] = when {
                    v > 32767f -> 32767.toShort()
                    v < -32768f -> (-32768).toShort()
                    else -> v.roundToInt().toShort()
                }
            }
        }
        // 【v224 / C2】注入侧打点：write 前后各取一次 elapsedRealtimeNanos（仅 Debug）。
        // PR-D3C：实时线程只把数字写进无锁环（零分配、无 IO），后台线程每秒批量格式化落盘。
        val t0 = android.os.SystemClock.elapsedRealtimeNanos()
        val sink = currentSink
        val n = sink?.write(dst, 0, count) ?: if (registered) 0 else -1
        val t1 = android.os.SystemClock.elapsedRealtimeNanos()
        injectWriteSeq++
        if (com.rvc.app.BuildConfig.DEBUG && (injectWriteSeq and 0x7F == 1L || n <= 0)) {
            val sinkCode = when (sink) { null -> 0; is TcpInjectSink -> 2; else -> 1 }
            injectTraceRecorder.record(injectWriteSeq, count, n, t0, t1, sinkCode, currentMode.ordinal)
            if (injectTraceFlusher == null) startInjectTraceFlusher()
        }
        return n
    }

    /** 注入写点序号（诊断用，仅 playback 线程自增）。 */
    @Volatile private var injectWriteSeq: Long = 0L

    /**
     * 后台批量落盘 /sdcard/RVC_UI_Audit/inject_write.jsonl（仅 Debug，进程内只启动一次）。
     * 写失败一律吞掉：诊断绝不允许影响音频主路径。
     */
    private val injectTraceFlusherStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun startInjectTraceFlusher() {
        // CAS 而非 @Synchronized：不能让 playback 线程去抢 VirtualMicEngine 的生命周期锁。
        if (!injectTraceFlusherStarted.compareAndSet(false, true)) return
        injectTraceFlusher = Thread({
            val f = java.io.File("/sdcard/RVC_UI_Audit/inject_write.jsonl")
            val sinkNames = arrayOf("none", "binder", "tcp")
            val modes = InjectMode.values()
            while (true) {
                runCatching { Thread.sleep(1_000L) }
                val sb = StringBuilder()
                injectTraceRecorder.drain { seq, samples, written, t0, t1, sinkCode, modeCode ->
                    sb.append("{\"seq\":").append(seq).append(",\"samples\":").append(samples)
                        .append(",\"written\":").append(written).append(",\"t0\":").append(t0)
                        .append(",\"t1\":").append(t1).append(",\"durUs\":").append((t1 - t0) / 1000)
                        .append(",\"sink\":\"").append(sinkNames.getOrElse(sinkCode) { "?" })
                        .append("\",\"mode\":\"").append(modes.getOrNull(modeCode)?.name ?: "?").append("\"}\n")
                }
                if (sb.isNotEmpty()) runCatching {
                    f.parentFile?.mkdirs()
                    f.appendText(sb.toString())
                }
            }
        }, "inject-trace-flush").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    /**
     * 连通性自检：写入 0.5s 1kHz 正弦。
     * 需调用方自行打开 AudioRecord 验证是否被目标录音源读到。
     */
    fun feedTestTone(sampleRate: Int = INJECT_RATE, freqHz: Double = 1000.0, ms: Int = 500): Int {
        val n = sampleRate * ms / 1000
        val buf = ShortArray(n) { i ->
            (Math.sin(2.0 * Math.PI * freqHz * i / sampleRate) * 11000).toInt().toShort()
        }
        var sent = 0
        val chunk = 480
        var off = 0
        while (off < n) {
            val len = minOf(chunk, n - off)
            val w = currentSink?.write(buf, off, len) ?: -1
            if (w > 0) sent += w
            off += len
        }
        return sent
    }


    /**
     * 【v0.4.1 重写】一次性自检所有 preset。
     *
     * 为什么推倒重写 —— 真机 ANR 记录：
     *   Process: com.rvc.app v38 (0.4.0a)  Foreground: Yes
     *   53% cpu / 49% user / faults 204306 minor
     *   rvc-app-preview × 4 线程同时在跑
     * 旧实现是 Kotlin 侧 for 循环，每个 preset 起一次 `su -c app_process`：
     *   6 × (su 启动 ~0.4s + app_process 冷启动 ~1.2s + 录音 0.5s + su 回收)
     *   ≈ 12 秒以上，而且直接被 UI onClick 同步调用 → 必然 ANR，
     *   用户感知就是"点自检直接闪退"。
     *
     * 新版：一次 su、一次 app_process，进程内循环所有 preset，每个只读 0.3s，
     *      总耗时压到 ~2.5s，并且**必须**由调用方放到 IO 线程。
     *
     * 另一个实测结论（推翻了我上一轮的猜测）：
     *   本来怀疑"本 App 已占用麦克风导致探针读不到"，实测否定 ——
     *   有另一个客户端录音时探针照样读到 rms=4039（got=14400）。
     *   Android 允许多个 AudioRecord 客户端并存。
     *   所以自检不需要暂停采集，之前的全 0 纯粹是 ANR 没跑完。
     *
     * @return preset -> rms（负数表示失败），空 map 表示探针不可用
     */
    /** Copy the self-test dex through the authorized shell command channel in bounded base64 chunks. */
    private fun stageSelfTestDexForShizuku(ctx: Context): String? {
        val bytes = runCatching { ctx.assets.open("vmicinject/selftest.dex").use { it.readBytes() } }.getOrNull()
        if (bytes == null) {
            lastError = "自检 dex 资源缺失"
            return null
        }
        val remote = "/data/local/tmp/${ctx.packageName.replace(Regex("[^A-Za-z0-9_.-]"), "_")}_selftest.dex"
        fun commandOk(output: String): Boolean {
            if (output.startsWith("ERR ")) return false
            return Regex("__WVC_RC__=0\\s*$").containsMatchIn(output)
        }
        val init = WhaleShizukuLauncher.shellCmd("mkdir -p /data/local/tmp; : > '$remote' && chmod 644 '$remote'; echo __WVC_RC__=\$?")
        if (!commandOk(init)) { lastError = "Shizuku 无法准备 shell 可读自检 dex"; return null }
        val encoded = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        for (chunk in encoded.chunked(4096)) {
            val output = WhaleShizukuLauncher.shellCmd("printf '%s' '$chunk' | base64 -d >> '$remote'; echo __WVC_RC__=\$?")
            if (!commandOk(output)) {
                WhaleShizukuLauncher.shellCmd("rm -f '$remote'")
                lastError = "Shizuku 自检 dex 传输失败"
                return null
            }
        }
        val chmod = WhaleShizukuLauncher.shellCmd("chmod 444 '$remote'; echo __WVC_RC__=\$?")
        if (!commandOk(chmod)) {
            WhaleShizukuLauncher.shellCmd("rm -f '$remote'")
            lastError = "Shizuku 无法设置自检 dex 权限"
            return null
        }
        return remote
    }

    private fun parseSelfTestOutput(output: String): Map<Int, Double> {
        val result = LinkedHashMap<Int, Double>()
        Regex("preset=(\\d+)\\s+got=(\\d+)\\s+rms=(-?[0-9.]+)").findAll(output).forEach { match ->
            val preset = match.groupValues[1].toIntOrNull() ?: return@forEach
            val rms = match.groupValues[3].toDoubleOrNull() ?: return@forEach
            result[preset] = rms
        }
        return result
    }

    fun selfTestAll(ctx: Context, presets: List<Int>, timeoutMs: Long = 20_000): Map<Int, Double> {
        val spec = presets.joinToString(",")
        if (currentMode == InjectMode.SHIZUKU) {
            val remoteDex = stageSelfTestDexForShizuku(ctx) ?: return emptyMap()
            return try {
                val timeoutSec = ((timeoutMs.coerceAtLeast(1L) + 999L) / 1000L).coerceIn(1L, 30L)
                val cmd = "cd /data/local/tmp && CLASSPATH='$remoteDex' timeout $timeoutSec /system/bin/app_process /system/bin SelfTestAll $spec 2>&1; rc=\$?; echo __WVC_RC__=\$rc"
                val output = WhaleShizukuLauncher.shellCmd(cmd)
                if (output.startsWith("ERR ")) { lastError = output.take(512); return emptyMap() }
                val rc = Regex("__WVC_RC__=(-?\\d+)\\s*$").find(output)?.groupValues?.get(1)?.toIntOrNull()
                if (rc != 0) { lastError = "Shizuku 自检进程失败（rc=${rc ?: "unknown"}）"; emptyMap() }
                else parseSelfTestOutput(output.substringBeforeLast("__WVC_RC__="))
            } catch (t: Throwable) {
                lastError = "Shizuku 自检失败: ${t.message ?: t.javaClass.simpleName}"
                emptyMap()
            } finally {
                runCatching { WhaleShizukuLauncher.shellCmd("rm -f '$remoteDex'") }
            }
        }
        val su = suPath() ?: return emptyMap()
        val dir = helperDir.ifEmpty { return emptyMap() }
        val dex = java.io.File(dir, "selftest.dex")
        if (!dex.isFile) return emptyMap()
        val cmd = "cd '$dir' && . '$dir/env.sh' && CLASSPATH='${dex.absolutePath}' /system/bin/app_process /system/bin SelfTestAll $spec 2>/dev/null"
        return try {
            val p = suExec(su, cmd, mergeStderr = true)
            val out = StringBuilder()
            val reader = Thread { runCatching { out.append(p.inputStream.bufferedReader().readText()) } }
            reader.isDaemon = true
            reader.start()
            reader.join(timeoutMs)
            if (reader.isAlive) {
                runCatching { p.destroyForcibly() }
                runCatching { p.waitFor(150, java.util.concurrent.TimeUnit.MILLISECONDS) }
                lastError = "自检超时（${timeoutMs}ms），已放弃"
                return emptyMap()
            }
            runCatching { p.waitFor() }
            parseSelfTestOutput(out.toString())
        } catch (t: Throwable) {
            lastError = "自检执行失败: ${t.message}"
            emptyMap()
        }
    }

    /** Backwards-compatible root-mode entry; callers needing SHIZUKU must pass Context explicitly. */
    fun selfTestAll(presets: List<Int>, timeoutMs: Long = 20_000): Map<Int, Double> =
        cachedAppCtx?.let { selfTestAll(it, presets, timeoutMs) } ?: emptyMap()
}
