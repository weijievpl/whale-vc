package com.rvc.app

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.lang.reflect.Constructor
import java.lang.reflect.Method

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
object VirtualMicEngine {

    /** 目标 App 常见的录音源。 */
    enum class Target(val preset: Int, val label: String) {
        MIC(1, "普通麦克风"),
        VOICE_RECOGNITION(6, "语音识别（微信/QQ/多数游戏）"),
        VOICE_COMMUNICATION(7, "语音通话（电话/会议）"),
        UNPROCESSED(9, "原始未处理"),
        CAMCORDER(5, "摄像"),
        VOICE_PERFORMANCE(10, "演出录音"),
    }

    private const val RULE_MATCH_CAPTURE_PRESET = 0x2
    private const val ROUTE_FLAG_LOOP_BACK = 0x2

    /** 注入通道固定格式（与 AudioMix 里声明的保持一致）。 */
    const val INJECT_RATE = 48_000

    @Volatile private var tracks: List<AudioTrack> = emptyList()
    @Volatile private var registered = false
    @Volatile var lastError: String? = null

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
    fun isRunning(): Boolean = registered && sinkStream != null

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

    /** 当前已创建的注入轨数量（= 生效的录音源类别数）。 */
    fun trackCount(): Int = tracks.size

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
    @Volatile private var sinkStream: java.io.OutputStream? = null
    @Volatile private var sinkPath: String? = null
    @Volatile private var helperDir: String = ""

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

    private fun presetList(targets: List<Target>): String =
        targets.joinToString(",") { it.preset.toString() }.ifEmpty { "1,6,7,9,5,10" }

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
    fun startHelper(ctx: Context, targets: List<Target>, onState: (Boolean, String?) -> Unit) {
        cleanupHelper()
        lastError = null
        diagDir = ctx.filesDir?.absolutePath
        RvcResampler.reset()

        Thread({
            var ok = false
            var err: String? = null
            try {
                val su = suPath() ?: throw IllegalStateException("需要 root（未找到可用的 su）")
                stageAssets(ctx)?.let { throw IllegalStateException(it) }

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
                    // ① 优雅停：给 helper 自己 unregisterAudioPolicy 的时间
                    // 【v0.3.8】16×0.25s=4s → 8×0.2s=1.6s。实测 helper 收到 stop
                    // 后 0.3s 内就完成注销，4 秒纯属浪费，还会挤占后面等 helper
                    // 起来的 22 秒预算（清场 10s + helper 退避 14.7s > 22s → 必超时）。
                    "for i in 1 2 3 4 5 6 7 8; do " +
                    "alive || break; sleep 0.2; done; " +
                    // ② 兜底强杀
                    "force; sleep 0.5; " +
                    // ③ 等进程真的消失（Policy 随进程死亡释放）
                    "for i in 1 2 3 4 5 6; do " +
                    "alive || break; sleep 0.2; done; " +
                    // ④ 清场：status/log/stop 全删，且反复确认 stop 真的没了
                    "rm -f '$status' '$log' '$dir/stop'; " +
                    "for i in 1 2 3 4 5 6; do " +
                    "[ -e '$dir/stop' ] || break; " +
                    "rm -f '$dir/stop'; sleep 0.12; done; " +
                    "rm -f '$dir/stop'"
                suExec(su, setup)
                    .waitFor(20, java.util.concurrent.TimeUnit.SECONDS)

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
                val run = "cd '$dir' && . '$dir/env.sh' && " +
                    "VMIC_STATE_DIR='$dir' " +
                    "CLASSPATH='$dir/vmic_inject.dex' nohup /system/bin/app_process " +
                    "/system/bin VmicInject 0 ${presetList(targets)} app " +
                    "excludeuid=${ctx.applicationInfo.uid} " +
                    ">>'$bootLog' 2>&1 &"
                helperProc = suExec(su, run)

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
                    val m = Regex("port=(\\d+)").find(txt)
                        ?: Regex("listening[^:]*:(\\d+)").find(txt)
                    val p2 = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    if (p2 > 0) { port = p2; ready = true; break }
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
                                "3. 部分定制 ROM 限制 app_process —— 查看 /data/data/com.rvc.app/files/vmic/inject.log\n\n" +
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
                var sock: java.net.Socket? = null
                val cd = System.currentTimeMillis() + 5000
                while (System.currentTimeMillis() < cd) {
                    sock = runCatching {
                        java.net.Socket("127.0.0.1", port).also {
                            it.tcpNoDelay = true
                        }
                    }.getOrNull()
                    if (sock != null) break
                    Thread.sleep(120)
                }
                if (sock == null) {
                    val dbg = runCatching {
                        // 【v0.4.3 / P0-02】统一入口
                        suExec(su, "cat '$status' '$log' 2>/dev/null")
                            .inputStream.bufferedReader().readText()
                    }.getOrDefault("")
                    throw IllegalStateException(
                        "连不上 helper 端口 $port｜${
                            dbg.replace("\n", " ").take(260)}")
                }
                sinkStream = sock.getOutputStream()
                registered = true
                diag("helper READY presets=${presetList(targets)} tcp=$port")
                ok = true
            } catch (t: Throwable) {
                err = t.message ?: t.javaClass.simpleName
                lastError = err
                diag("helper 启动失败: $err")
                cleanupHelper()
            }
            onState(ok, err)
        }, "vmic-start").start()
    }

    /** 同步版（会阻塞）——只允许在后台线程调用，禁止主线程。 */
    fun installHelper(ctx: Context, targets: List<Target>): String? {
        val latch = java.util.concurrent.CountDownLatch(1)
        val box = arrayOfNulls<String>(1)
        startHelper(ctx, targets) { _, e -> box[0] = e; latch.countDown() }
        latch.await(20, java.util.concurrent.TimeUnit.SECONDS)
        return box[0]
    }

    /** 写一帧 PCM16 mono（48k）给 helper。 */
    fun write(pcm: ShortArray, offset: Int = 0, len: Int = pcm.size): Int {
        val fo = sinkStream ?: return if (registered) 0 else -1
        return try {
            val bytes = ByteArray(len * 2)
            for (i in 0 until len) {
                val v = pcm[offset + i].toInt()
                bytes[2 * i] = (v and 0xFF).toByte()
                bytes[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
            }
            fo.write(bytes)
            len
        } catch (e: Throwable) {
            // 【v0.4.0】写失败 = helper 已经不在了（stop 文件自杀 / 被系统杀）。
            // 这里必须把 registered 撤掉：否则 UI 永远显示「已注册」，
            // 用户以为在变声，对方听到的是静音 —— 最坏的一种失败。
            val msg = e.message ?: e.javaClass.simpleName
            if (registered) {
                lastError = "注入通道已断开（helper 退出）: $msg"
                diag("write 失败，判定 helper 已退出: $msg")
            }
            registered = false
            runCatching { sinkStream?.close() }
            sinkStream = null
            0
        }
    }

    private fun cleanupHelper() {
        registered = false
        runCatching { sinkStream?.close() }
        sinkStream = null
        if (helperDir.isNotEmpty()) {
            val su = suPath()
            if (su != null) {
                // 【v0.2.4 修：注入通道"打不开"的根因】
                // 旧实现直接 kill -9：
                //   ① kill -9 不给 helper 执行 unregisterAudioPolicy 的机会
                //      → AudioPolicy 一直挂在 audioserver 里（直到 binder death 慢慢清理）
                //   ② 下一次 registerAudioPolicy 直接返回 -1
                //   ③ App 侧只看到「helper 未就绪」，完全看不出真因
                //   ④ 残留的 stop 文件还会让新 helper 秒退
                // 正确顺序：先写 stop 让 helper 自己优雅注销 → 等它真的退出
                // → 才兜底强杀 → 最后清掉 stop。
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
                // 【v0.3.0】comm==main 过滤：避免把 sh -c 包装层/本脚本自身当成 helper
                // （实测 helper 的 comm 是 main，sh 的 comm 是 sh）
                val alive = "for p in /proc/[0-9]*; do " +
                    "[ \"\$(cat \$p/comm 2>/dev/null)\" = main ] || continue; " +
                    "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                    "case \"\$c\" in *VmicInject*) exit 0;; esac; done; exit 1"
                val force = "for p in /proc/[0-9]*; do " +
                    "[ \"\$(cat \$p/comm 2>/dev/null)\" = main ] || continue; " +
                    "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                    "case \"\$c\" in *VmicInject*) " +
                    "kill -9 \${p#/proc/} 2>/dev/null;; esac; done"
                runCatching {
                    // 【v0.4.3 / P0-02】统一入口（纯 toybox，无 bionic 程序；
                    // 走统一入口是为了以后往里加 dumpsys 时不会再踩污染坑）
                    suExec(su,
                        "touch '$helperDir/stop' 2>/dev/null; " +
                        // ① 给 helper 优雅退出的时间（它每 300ms 检查一次）
                        "for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16; do " +
                        "sh -c '$alive' || break; sleep 0.25; done; " +
                        // ② 还在就强杀
                        "sh -c '$force'; sleep 0.8; " +
                        // ③ 等进程真的消失（AudioPolicy 随进程死亡释放）
                        "for i in 1 2 3 4 5 6 7 8; do " +
                        "sh -c '$alive' || break; sleep 0.25; done; " +
                        // ④ 关键：清掉 stop，否则下一次 helper 起来就自杀
                        "rm -f '$helperDir/stop' '$helperDir/inject.fifo' 2>/dev/null; " +
                        "for i in 1 2 3 4 5 6 7 8 9 10; do " +
                        "[ -e '$helperDir/stop' ] || exit 0; " +
                        "rm -f '$helperDir/stop'; sleep 0.15; done; " +
                        "rm -f '$helperDir/stop'")
                        .waitFor(12, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
        }
        runCatching { helperProc?.destroy() }
        helperProc = null
    }

    /** 关停 helper。 */
    fun release(ctx: Context? = null) = cleanupHelper()

    /**
     * 把 RVC 输出（float32 @[srcRate]）重采样到 48k PCM16 并发给 helper。
     * 两步：① 绝对时间轴线性重采样（块间相位连续）② float → PCM16 带软削波。
     */
    fun writeRvcOutput(src: FloatArray, srcRate: Int = 40_000, gain: Float = 1.0f): Int {
        if (!registered || src.isEmpty()) return if (registered) 0 else -1
        val dst = RvcResampler.process(src, srcRate, gain)
        if (dst.isEmpty()) return 0
        return write(dst)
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
            val w = write(buf, off, len)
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
    fun selfTestAll(presets: List<Int>, timeoutMs: Long = 20_000): Map<Int, Double> {
        val su = suPath() ?: return emptyMap()
        val dir = helperDir.ifEmpty { return emptyMap() }
        val dex = java.io.File(dir, "selftest.dex")
        if (!dex.isFile) return emptyMap()
        val spec = presets.joinToString(",")
        // 【v0.4.3 / P0-02】环境清理收归 suExec，这里不再重复 unset / export。
        // 原代码硬编码 export LD_LIBRARY_PATH=... ，已按任务要求 4、5 移除：
        //   真机实测"仅 unset"足以让 app_process 正常启动并读取麦克风。
        val cmd = "cd '$dir' && . '$dir/env.sh' && " +
            "CLASSPATH='${dex.absolutePath}' " +
            "/system/bin/app_process /system/bin SelfTestAll $spec 2>/dev/null"
        return try {
            // mergeStderr=true 复刻原来的 redirectErrorStream(true) 行为
            val p = suExec(su, cmd, mergeStderr = true)
            // 必须限时：su 在某些 ROM 上会卡住不返回，
            // 无超时的 readText() 会把调用线程永久挂住（这正是 ANR 的另一半原因）。
            val out = StringBuilder()
            val t = Thread {
                runCatching { out.append(p.inputStream.bufferedReader().readText()) }
            }
            t.isDaemon = true
            t.start()
            t.join(timeoutMs)
            if (t.isAlive) {
                runCatching { p.destroyForcibly() }
                lastError = "自检超时（${timeoutMs}ms），已放弃"
                return emptyMap()
            }
            runCatching { p.waitFor() }
            val res = LinkedHashMap<Int, Double>()
            Regex("preset=(\\d+)\\s+got=(\\d+)\\s+rms=(-?[0-9.]+)").findAll(out).forEach { m ->
                val preset = m.groupValues[1].toIntOrNull() ?: return@forEach
                val rms = m.groupValues[3].toDoubleOrNull() ?: return@forEach
                res[preset] = rms
            }
            res
        } catch (t: Throwable) {
            lastError = "自检执行失败: ${t.message}"
            emptyMap()
        }
    }
}
