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

    fun isRunning(): Boolean = registered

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

    private fun suPath(): String? =
        listOf("su", "/data/adb/ksu/bin/su", "/system/bin/su", "/system/xbin/su", "/sbin/su")
            .firstOrNull { p ->
                runCatching {
                    val pp = ProcessBuilder(p, "-c", "id").start()
                    pp.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) &&
                        pp.inputStream.bufferedReader().readText().contains("uid=0")
                }.getOrDefault(false)
            }

    private fun presetList(targets: List<Target>): String =
        targets.joinToString(",") { it.preset.toString() }.ifEmpty { "1,6,7,9,5,10" }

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
                val alive = "for p in /proc/[0-9]*; do " +
                    "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                    "case \"\$c\" in *VmicInject*) exit 0;; esac; done; exit 1"
                val force = "for p in /proc/[0-9]*; do " +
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
                val setup = "touch '$dir/stop' 2>/dev/null; " +
                    // ① 优雅停：给 helper 自己 unregisterAudioPolicy 的时间
                    "for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16; do " +
                    "sh -c '$alive' || break; sleep 0.25; done; " +
                    // ② 兜底强杀
                    "sh -c '$force'; sleep 0.8; " +
                    // ③ 等进程真的消失（Policy 随进程死亡释放）
                    "for i in 1 2 3 4 5 6 7 8; do " +
                    "sh -c '$alive' || break; sleep 0.25; done; " +
                    // ④ 清场：status/log/stop 全删，且反复确认 stop 真的没了
                    "rm -f '$status' '$log' '$dir/stop'; " +
                    "for i in 1 2 3 4 5 6 7 8 9 10; do " +
                    "[ -e '$dir/stop' ] || break; " +
                    "rm -f '$dir/stop'; sleep 0.15; done; " +
                    "rm -f '$dir/stop'"
                ProcessBuilder(su, "-c", setup).start()
                    .waitFor(20, java.util.concurrent.TimeUnit.SECONDS)

                // 启 helper：第一个参数是端口，传 0 = 由系统分配（动态端口）。
                // 【v0.2.2】固定端口 17321 一旦被别的进程占用，App 就永远
                // 「连不上 helper 端口」，而且用户完全看不出原因。
                // 必须先 source env.sh 才有 BOOTCLASSPATH。
                val run = "cd '$dir' && . '$dir/env.sh' && " +
                    "VMIC_STATE_DIR='$dir' " +
                    "CLASSPATH='$dir/vmic_inject.dex' nohup /system/bin/app_process " +
                    "/system/bin VmicInject 0 ${presetList(targets)} app " +
                    ">/dev/null 2>&1 &"
                helperProc = ProcessBuilder(su, "-c", run).start()

                // 【v0.2.9】启动后实证校验：16 秒内必须拿到 port。
                // 失败时把**真实原因**查出来告诉用户，而不是干巴巴的"未就绪"。
                // 实测确认的两类失败：
                //   ① dumpsys audio 里还挂着 6-AudioMix 的 LOOP_BACK 策略
                //      → 系统槽位被占，registerAudioPolicy 永远 rc=-1
                //   ② helper 进程根本没起来（dex/env/权限问题）
                val tStart = System.currentTimeMillis()
                val deadline = tStart + 12000
                var ready = false
                var port = 0
                while (System.currentTimeMillis() < deadline) {
                    val pb = runCatching {
                        ProcessBuilder(su, "-c", "cat '$status' 2>/dev/null").start()
                    }.getOrNull()
                    val txt = if (pb != null && pb.waitFor(2, java.util.concurrent.TimeUnit.SECONDS))
                        pb.inputStream.bufferedReader().readText() else ""
                    // 新 helper 会写 "phase=LISTEN tracks=N port=41299"
                    val m = Regex("port=(\\d+)").find(txt)
                    val p2 = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    if (p2 > 0) { port = p2; ready = true; break }
                    if (txt.contains("phase=ERROR")) throw IllegalStateException(txt.trim())
                    Thread.sleep(200)
                }
                if (!ready) {
                    // 【v0.2.9】失败时做三件事，把"未就绪"变成可操作的信息：
                    //   1. 读 status/log
                    //   2. 查进程是否还在
                    //   3. 查 audioserver 里是否还挂着 LOOP_BACK 策略（真正的元凶）
                    val diag = runCatching {
                        ProcessBuilder(su, "-c",
                            "echo '--status--'; cat '$status' 2>/dev/null; " +
                            "echo '--log--'; tail -20 '$log' 2>/dev/null; " +
                            "echo '--proc--'; for p in /proc/[0-9]*; do " +
                            "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                            "case \"\$c\" in *VmicInject*) echo \"alive \${p#/proc/}\";; " +
                            "esac; done; " +
                            "echo '--policy--'; dumpsys audio 2>/dev/null | " +
                            "grep -E '^[1-9] AudioMix' | head -3")
                            .start().inputStream.bufferedReader().readText()
                    }.getOrDefault("")
                    val dbg = diag.ifBlank {
                        runCatching {
                            ProcessBuilder(su, "-c", "cat '$status' '$log' 2>/dev/null").start()
                                .inputStream.bufferedReader().readText()
                        }.getOrDefault("")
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
                        ProcessBuilder(su, "-c", "cat '$status' '$log' 2>/dev/null").start()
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
            lastError = "fifo write: ${e.message}"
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
                val alive = "for p in /proc/[0-9]*; do " +
                    "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                    "case \"\$c\" in *VmicInject*) exit 0;; esac; done; exit 1"
                val force = "for p in /proc/[0-9]*; do " +
                    "c=\$(tr '\\0' ' ' < \$p/cmdline 2>/dev/null); " +
                    "case \"\$c\" in *VmicInject*) " +
                    "kill -9 \${p#/proc/} 2>/dev/null;; esac; done"
                runCatching {
                    ProcessBuilder(su, "-c",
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
                        .start().waitFor(12, java.util.concurrent.TimeUnit.SECONDS)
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
}
