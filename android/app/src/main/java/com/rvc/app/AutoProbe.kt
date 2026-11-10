package com.rvc.app

import android.util.Log
import java.io.File

/**
 * 启动自检（无需点 UI 即可验证）。
 *
 * 触发方式：filesDir 下存在 `autorun_probe` 文件（外部 `touch` 出来）。
 * 结果写 `filesDir/probe_result.txt` + logcat（tag=RVC_PROBE）。
 *
 * 为什么这样做：UI 自动化/无障碍在本机不稳定，用文件开关可以纯命令行驱动，
 * 也方便后续自动化回归。
 */
object AutoProbe {

    private const val TAG = "RVC_PROBE"

    fun maybeRun(filesDir: File, nativeLibDir: String) {
        val flag = File(filesDir, "autorun_probe")
        if (!flag.isFile) return
        flag.delete()   // 一次性，避免每次启动都跑

        val out = File(filesDir, "probe_result.txt")
        val sb = StringBuilder()
        fun emit(s: String) {
            Log.i(TAG, s)
            sb.append(s).append('\n')
            runCatching { out.writeText(sb.toString()) }
        }

        emit("=== RVC QNN 探针 " + System.currentTimeMillis() + " ===")
        emit("soc=" + RoleManager.effectiveSoc() + " abi=" + android.os.Build.SUPPORTED_ABIS.joinToString())

        val provs = runCatching {
            ai.onnxruntime.OrtEnvironment.getAvailableProviders().map { it.name }
        }.getOrElse { listOf("ERR:" + it.message) }
        emit("providers=" + provs)

        val modelDir = OrtQnnProbe.findModelDir(filesDir)
        emit("modelDir=" + (modelDir?.absolutePath ?: "未找到 hutao.onnx"))
        if (modelDir == null) {
            emit("!! 跳过推理测试")
            return
        }

        // 显式 dlopen 诊断（Termux 里会失败，App 里应成功）
        emit("--- 显式 dlopen 诊断 ---")
        listOf(
            "libQnnSystem.so", "libQnnHtp.so",
            "libQnnHtp" + OrtQnnProbe.socSuffix() + "Stub.so",
            "libQnnHtpNetRunExtensions.so",
        ).forEach { n ->
            val p = File(nativeLibDir, n)
            if (!p.isFile) { emit("$n : 不存在"); return@forEach }
            val res = runCatching { System.load(p.absolutePath); "OK" }
                .getOrElse { "FAIL " + (it.message ?: it.javaClass.simpleName) }
            emit("$n : $res")
        }

        // 参数扫描（CPU vs 多种 QNN 配置）
        val cacheDir = File(filesDir, "qnncache").apply { mkdirs() }
        emit(OrtQnnProbe.sweep(modelDir, nativeLibDir, cacheDir))

        emit("=== done ===")
    }

    /**
     * 真实麦克风端到端自检：AudioRecord → onnx_role.push → AudioTrack。
     * 跑 6 秒，统计输入/输出样本数、峰值、每块耗时。
     */
    fun runMicSelfTest(ctx: android.content.Context, core: RvcCore): String {
        val sb = StringBuilder()
        fun emit(s: String) {
            Log.i(TAG, s)
            sb.append(s).append('\n')
        }
        emit("--- 麦克风端到端 ---")
        runCatching {
            val perm = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
            emit("RECORD_AUDIO=" + (perm == android.content.pm.PackageManager.PERMISSION_GRANTED))
            if (perm != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                emit("!! 缺麦克风权限，跳过")
                return sb.toString()
            }

            // ============ 【P1-A】诊断事务独占 Python 全局 ============
            // 旧实现从这里起裸调 create/push/reset，绕过 pyLock：
            //   · create 重建 _ROLE，正在 push 的生产 worker 读到半初始化状态
            //   · 结尾无条件 reset 把生产 worker 的 _ROLE 清成 None → 直接静音
            //
            // 现在整笔（create → 6 秒 push → info → reset）在**一个诊断租约**内。
            // 租约的检查与置位在同一个 gateLock 临界区里完成 —— 不存在
            // "检查 isRunning() 通过、随后生产会话又 begin()" 的窗口。
            // 生产引擎正在跑时直接跳过，绝不为了跑诊断而破坏用户正在用的变声。
            val lease = PreviewSession.acquireDiagLease()
            if (lease == null) {
                emit("!! 生产引擎正在运行，本次诊断整笔跳过（不触碰 Python 全局）")
                return sb.toString()
            }
            // revoked：租约在事务中途被生产会话夺走（P1-A2 的持锁后复核会拦下）。
            // 一旦置位，本事务必须立刻停手 —— 此时 Python 全局已归生产所有，
            // 任何残留的 push/reset 都会把它的 _ROLE 清掉（就是"变声突然没声"）。
            var revoked = false
            try {
                lease.py { core.pyOnnxCreate(useQnn = true, pitch = 0f, rmsMix = 0.75f) }
                lease.py { core.pyOnnxInfo() }?.let { emit("引擎: " + it) }

                val inRate = 48000
                val outRate = 40000
                val blk = 960
                val rec = android.media.AudioRecord.Builder()
                    .setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setAudioFormat(
                        android.media.AudioFormat.Builder()
                            .setSampleRate(inRate)
                            .setChannelMask(android.media.AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(android.media.AudioFormat.ENCODING_PCM_FLOAT)
                            .build()
                    )
                    .setBufferSizeInBytes(blk * 4 * 8)
                    .build()
                if (rec.state != android.media.AudioRecord.STATE_INITIALIZED) {
                    emit("!! AudioRecord 初始化失败")
                    return sb.toString()
                }
                val track = android.media.AudioTrack.Builder()
                    .setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        android.media.AudioFormat.Builder()
                            .setSampleRate(outRate)
                            .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(android.media.AudioFormat.ENCODING_PCM_FLOAT)
                            .build()
                    )
                    .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(outRate * 4)
                    .build()

                rec.startRecording()
                track.play()
                val buf = FloatArray(blk)
                var inSamples = 0
                var outSamples = 0
                var inPeak = 0f
                var outPeak = 0f
                var blocks = 0
                var dropped = 0

                // 录音线程独立读，避免推理阻塞 AudioRecord 导致丢帧（实测 6.3s 只录到 1.44s）
                val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>(64)
                var reading = java.util.concurrent.atomic.AtomicBoolean(true)
                val reader = Thread {
                    val rb = FloatArray(blk)
                    while (reading.get()) {
                        val n = rec.read(rb, 0, rb.size, android.media.AudioRecord.READ_BLOCKING)
                        if (n <= 0) continue
                        inSamples += n
                        for (i in 0 until n) {
                            val a = kotlin.math.abs(rb[i])
                            if (a > inPeak) inPeak = a
                        }
                        val b = ByteArray(n * 4)
                        java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                            .asFloatBuffer().put(rb, 0, n)
                        if (!queue.offer(b)) dropped++
                    }
                }
                reader.start()

                val t0 = System.currentTimeMillis()
                while (System.currentTimeMillis() - t0 < 6000) {
                    val bytes = queue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                    // 【P1-A2】lease.py 现在会复核租约与 ownerSession，失效时返回 null
                    // （= 一个字节都没执行）。此时必须立刻中止整笔诊断，
                    // 绝不能拿 null 继续跑 —— 那意味着生产已经接管 Python 全局。
                    val out = lease.py { core.pyOnnxPush(bytes) }
                    if (out == null) {
                        revoked = true
                        emit("!! 诊断租约已失效（生产会话已接管 Python 全局），本次诊断中止")
                        break
                    }
                    if (out.isNotEmpty()) {
                        val s = FloatArray(out.size / 4)
                        java.nio.ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                            .asFloatBuffer().get(s)
                        for (v in s) {
                            val a = kotlin.math.abs(v)
                            if (a > outPeak) outPeak = a
                        }
                        outSamples += s.size
                        track.write(s, 0, s.size, android.media.AudioTrack.WRITE_BLOCKING)
                        blocks++
                    }
                }
                reading.set(false)
                reader.join(500)
                val dur = (System.currentTimeMillis() - t0) / 1000.0
                runCatching { rec.stop() }; runCatching { rec.release() }
                runCatching { track.pause() }; runCatching { track.release() }

                emit("时长 %.1fs 输入 %d 样本(%.2fs) 峰值 %.4f 队列丢弃 %d"
                    .format(dur, inSamples, inSamples / 48000.0, inPeak, dropped))
                emit("输出 %d 样本(%.2fs) 峰值 %.4f 段数 %d"
                    .format(outSamples, outSamples / 40000.0, outPeak, blocks))
                emit("输入/输出 时长比 %.2f（应≈1.0）"
                    .format((outSamples / 40000.0) / kotlin.math.max(1e-6, inSamples / 48000.0)))
                emit("实时比 %.2f（<1 表示跟不上）"
                    .format((outSamples / 40000.0) / dur))
                // 租约若已失效，绝不能再 reset —— 那会把生产会话的 _ROLE 清成 None
                if (!revoked) {
                    lease.py { core.pyOnnxInfo() }?.let { emit(it) }
                    lease.py { core.pyOnnxReset() }
                }
            } finally {
                // 必须无条件释放：即使中途抛异常，也不能让 diagActive 永久为 true
                // （否则以后每次诊断都被自己挡住，生产 start 也永远等不到干净状态）
                lease.close()
            }
        }.onFailure { emit("失败: " + it.message) }
        return sb.toString()
    }

    fun runOnnxDiag(core: RvcCore): String {
        val sb = StringBuilder()
        fun emit(s: String) {
            Log.i(TAG, s)
            sb.append(s).append('\n')
        }
        emit("--- ONNX QNN 路径诊断 ---")
        runCatching {
            core.ensurePy()
            val py = com.chaquo.python.Python.getInstance().getModule("onnx_epctx")
            emit(py.callAttr("main_text", core.nativeLibDir(),
                core.filesDir.absolutePath + "/epctx", 4).toString())
        }.onFailure { emit("失败: " + it.message) }
        return sb.toString()
    }

    /**
     * Python 侧 ONNX 角色链端到端自检（需 Chaquopy 已启动）。
     * 用一段合成音频推 4 块，检查输出非空且能量合理。
     */
    fun runOnnxRoleSelfTest(ctx: android.content.Context, core: RvcCore): String {
        val sb = StringBuilder()
        fun emit(s: String) {
            Log.i(TAG, s)
            sb.append(s).append('\n')
        }
        emit("--- Python ONNX 角色链 ---")
        runCatching {
            val dir = core.onnxModelDir() ?: throw RuntimeException("未找到模型目录")
            emit("modelDir=" + dir.absolutePath)

            // 【P1-A】同 runMicSelfTest：整笔诊断事务独占 Python 全局。
            val lease = PreviewSession.acquireDiagLease()
            if (lease == null) {
                emit("!! 生产引擎正在运行，本次诊断整笔跳过（不触碰 Python 全局）")
                return sb.toString()
            }
            var revoked = false
            try {
                val t0 = System.currentTimeMillis()
                lease.py { core.pyOnnxCreate(useQnn = true, pitch = 0f, rmsMix = 0.75f) }
                val inf0 = lease.py { core.pyOnnxInfo() } ?: ""
                emit("create %.2fs  %s".format(
                    (System.currentTimeMillis() - t0) / 1000.0, inf0))

                // 合成 0.7s 48k 正弦（440Hz）+ 噪声，模拟人声能量
                val n = 48000 * 7 / 10
                val pcm = FloatArray(n)
                for (i in 0 until n) {
                    val t = i.toDouble() / 48000.0
                    pcm[i] = (0.15 * kotlin.math.sin(2 * Math.PI * 220 * t)).toFloat()
                }
                val bytes = ByteArray(n * 4)
                java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .asFloatBuffer().put(pcm)

                // 推 2 次 0.7s（第一次可能只缓存不足一块）
                val t1 = System.currentTimeMillis()
                // 【P1-A2】每次 push 都可能因租约被夺而返回 null —— 必须立刻中止，
                // 否则拿 null 当 ByteArray 用，或继续 reset 清掉生产的 _ROLE。
                var out: ByteArray? = lease.py { core.pyOnnxPush(bytes) }
                if (out == null) {
                    revoked = true
                    emit("!! 诊断租约已失效（生产会话已接管 Python 全局），本次诊断中止")
                } else {
                    out = lease.py { core.pyOnnxPush(bytes) }
                    if (out == null) {
                        revoked = true
                        emit("!! 诊断租约已失效（生产会话已接管 Python 全局），本次诊断中止")
                    }
                }
                val ms = System.currentTimeMillis() - t1
                val res = out
                if (!revoked && res != null) {
                    emit("push 2×0.7s -> ${res.size} bytes 耗时 ${ms}ms")
                    if (res.size >= 4) {
                        val fb = java.nio.ByteBuffer.wrap(res)
                            .order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                        var peak = 0f
                        var sum = 0.0
                        while (fb.hasRemaining()) {
                            val v = fb.get()
                            if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v)
                            sum += v.toDouble() * v
                        }
                        val rms = kotlin.math.sqrt(sum / (res.size / 4))
                        emit("输出 峰值=%.4f RMS=%.4f".format(peak, rms))
                    } else {
                        emit("!! 输出为空（块不足 0.64s 属正常，多推几次）")
                    }
                }
                if (!revoked) {
                    lease.py { core.pyOnnxInfo() }?.let { emit(it) }
                    lease.py { core.pyOnnxReset() }
                }
            } finally {
                lease.close()
            }
        }.onFailure { emit("失败: " + it.message) }
        return sb.toString()
    }
}
