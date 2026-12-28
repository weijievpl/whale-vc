/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import com.rvc.app.PreviewSession
import com.rvc.app.RvcDiagnostics
import com.rvc.app.pthimport.CalibrationMemory
import com.rvc.app.pthimport.PthImport
import com.rvc.app.pthimport.PthTemplateKit
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/** 开发者页面上的状态。 */
internal data class G0Ui(val running: Boolean = false, val step: String = "", val lines: List<String> = emptyList(), val refusal: String? = null) {
    val hint: String get() = when {
        running -> step
        refusal != null -> refusal
        else -> "拿当前音色比三种算法的快慢和误差，不改变声。先停下变声，跑完前别切走"
    }
    val action: String get() = if (running) "正在测…" else if (lines.isEmpty()) "测一次" else "再测一次"
}

internal sealed interface G0Outcome {
    class Done(val report: String) : G0Outcome
    class Refused(val why: String) : G0Outcome
}

/**
 * T-187 G0 测速桩：从当前音色里切出声码器最贵的一级，同一份权重、同一段真实输入，比 ORT 8 位、半精度逐点卷积和半精度快速卷积。
 * 只在开发者页面点了才跑，占着与变声互斥的租约；不改任何设置，也不碰实时变声的代码。
 */
internal object G0Bench {
    private const val FILE = "g0_bench.md"
    private const val CYCLES = 3
    private const val ROUNDS = 3
    private const val HELPERS = 4
    private const val PROFILED_RUNS = 4
    private const val KB = 1024
    private val BUDGETS = listOf(256 * KB, 512 * KB, 1024 * KB, 2048 * KB)

    /** 上次的结果，写进诊断报告。 */
    fun saved(filesDir: File): String? = File(filesDir, FILE).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }

    /** 在后台线程调用，跑完才返回。 */
    fun run(context: Context, roleDir: File, say: (String) -> Unit): G0Outcome {
        if (!G0Native.ready) return G0Outcome.Refused("这台手机载入不了测速代码")
        val lease = PreviewSession.acquireExclusiveLease(PreviewSession.G0_HOLDER)
            ?: return G0Outcome.Refused(PreviewSession.exclusiveHolder()?.let { "${it}还没结束，等它完成再测" } ?: "正在变声，先停下再测")
        return try {
            // 单开一条线程：绑核、优先级都只动它自己，跑完就没了。
            val task = FutureTask { measure(context.applicationContext, roleDir, say) }
            Thread(task, "whale-g0").start()
            val report = task.get().markdown()
            File(context.filesDir, FILE).writeText(report)
            RvcDiagnostics.record("G0 测速：${G0Result.headline(report).firstOrNull().orEmpty()}")
            G0Outcome.Done(report)
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            RvcDiagnostics.record("G0 测速没有完成：$cause")
            G0Outcome.Refused(
                when (cause) {
                    is OnnxPieces.Unfit -> "这个音色的结构和预期不同，换一个导入的音色再测"
                    is OutOfMemoryError -> "内存不够，关掉别的应用再测"
                    else -> "没有测成，原因记在诊断报告里"
                },
            )
        } finally {
            lease.close()
        }
    }

    /** 真实合成里这一级的输入，和 ORT 自己记的各部分用时。 */
    private class Captured(val input: FloatArray, val positions: Int, val profile: G0Profile?)

    private fun measure(context: Context, roleDir: File, say: (String) -> Unit): G0Result {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val env = OrtEnvironment.getEnvironment()
        val role = StreamQdqRole.open(roleDir)
        val generator = role.generatorFor(NativeEngineConfig.Tier.POWER_SAVE)
        val work = File(context.cacheDir, "g0-bench").apply { deleteRecursively(); mkdirs() }
        try {
            val cores = CpuTopology.readOnlineCores()
            val bigs = CpuTopology.bigCoreIdsByFrequencyDesc(cores).ifEmpty { listOf(0) }
            val one = bigs.take(1)
            val two = bigs.take(2)
            val helpers = cores.filter { it.id !in two }.sortedWith(compareBy({ it.maxFrequencyKHz ?: 0L }, { it.id })).take(HELPERS).map { it.id }
            val heatBefore = heat(context)

            say("正在读取音色…")
            val stage = G0Stage.cut(OnnxPieces(mapped(generator)))
            say("正在跑一遍完整合成，取真实输入…")
            val real = capture(context, env, role, generator, stage, two, work)
            val board = Board()

            say("正在算全精度的标准答案…")
            val floatModel = stage.floatModel(real.positions)
            val judged = OrtStage(env, floatModel, stage, real, one) {}.use { it.run(ROUNDS) }
            val truth = judged.output
            board.add(G0Way.ORT_FLOAT, G0Crew.ONE, judged, truth)
            // 顺手验一遍导入校准用的省内存设置：同一张图、同一份输入，结果必须逐比特一样。
            val leanSame = OrtStage(env, floatModel, stage, real, one) { CalibrationMemory.applyTo(it) }.use { it.run(1).output.contentEquals(truth) }

            G0Kernels(stage.channels, stage.taps, stage.dilations, stage.weight, stage.bias).use { kernels ->
                fun native(kind: Int, method: Int, crew: G0Crew, budget: Int, rounds: Int = ROUNDS): G0Kernels.Run {
                    val team = when (crew) { G0Crew.ONE -> one; G0Crew.TWO -> two; G0Crew.MIXED -> two + helpers }
                    return kernels.run(kind, method, real.input, real.positions, team, if (crew == G0Crew.MIXED) helpers.size else 0, budget, rounds)
                }
                kernels.compile(G0Native.FLOAT, G0Native.DIRECT)
                val full = native(G0Native.FLOAT, G0Native.DIRECT, G0Crew.ONE, BUDGETS[1])
                board.add(G0Way.FLOAT_DIRECT, G0Crew.ONE, full, truth)
                kernels.compile(G0Native.FLOAT, G0Native.FAST)
                board.add(G0Way.FLOAT_FAST, G0Crew.ONE, native(G0Native.FLOAT, G0Native.FAST, G0Crew.ONE, BUDGETS[1]), truth)

                val half = kernels.compile(G0Native.HALF, G0Native.DIRECT) != null
                val fastCompileNs = if (half) kernels.compile(G0Native.HALF, G0Native.FAST) ?: 0L else 0L
                val budgets = LinkedHashMap<Int, Double>()
                if (half) for (budget in BUDGETS) {
                    say("正在找最合适的块大小…")
                    budgets[budget] = settled(native(G0Native.HALF, G0Native.FAST, G0Crew.ONE, budget).timesNs).min()
                }
                val budget = budgets.minByOrNull { it.value }?.key ?: BUDGETS[1]

                val quantized = stage.quantizedModel(real.positions)
                OrtStage(env, quantized, stage, real, one) {}.use { single ->
                    OrtStage(env, quantized, stage, real, two) {}.use { pair ->
                        val crews = listOfNotNull(G0Crew.ONE, G0Crew.TWO.takeIf { two.size == 2 }, G0Crew.MIXED.takeIf { two.size == 2 && helpers.isNotEmpty() })
                        for (cycle in 1..CYCLES) {
                            say("正在比快慢，第 $cycle / $CYCLES 轮…")
                            for (crew in crews) {
                                if (crew == G0Crew.ONE) board.add(G0Way.ORT_INT8, crew, single.run(ROUNDS), truth)
                                if (crew == G0Crew.TWO) board.add(G0Way.ORT_INT8, crew, pair.run(ROUNDS), truth)
                                if (!half) continue
                                board.add(G0Way.HALF_DIRECT, crew, native(G0Native.HALF, G0Native.DIRECT, crew, budget), truth)
                                board.add(G0Way.HALF_FAST, crew, native(G0Native.HALF, G0Native.FAST, crew, budget), truth)
                            }
                        }
                    }
                }
                return G0Result(
                    device = "${Build.MANUFACTURER} ${Build.MODEL}（Android ${Build.VERSION.RELEASE}）",
                    chip = QnnPack.deviceSoc() ?: Build.HARDWARE,
                    cores = CpuTopology.describe(cores) + " | 测速用的大核=$two 小核=$helpers",
                    features = G0Native.nativeFeatures(),
                    voice = role.vid,
                    sampleRate = role.sr,
                    channels = stage.channels,
                    positions = real.positions,
                    timings = board.timings(),
                    budgets = budgets,
                    budgetBytes = budget,
                    referenceDb = snrDb(truth, full.output),
                    leanMemorySame = leanSame,
                    fastWeightBytes = kernels.weightBytes(G0Native.HALF, G0Native.FAST),
                    fastCompileMs = fastCompileNs / 1e6,
                    profile = real.profile,
                    heatBefore = heatBefore,
                    heatAfter = heat(context),
                )
            }
        } finally {
            work.deleteRecursively()
        }
    }

    /** 第一遍要现分配内存、把频率拉起来，不算。 */
    private fun settled(timesNs: LongArray): List<Double> = timesNs.drop(if (timesNs.size > 1) 1 else 0).map { it / 1e6 }

    private class Board {
        private val times = LinkedHashMap<Pair<G0Way, G0Crew>, ArrayList<Double>>()
        private val noise = HashMap<Pair<G0Way, G0Crew>, Double>()

        fun add(way: G0Way, crew: G0Crew, run: G0Kernels.Run, truth: FloatArray) {
            val key = way to crew
            times.getOrPut(key) { ArrayList() } += settled(run.timesNs)
            if (key !in noise) noise[key] = snrDb(truth, run.output)
        }

        fun timings(): List<G0Timing> = times.map { (key, each) ->
            val sorted = each.sorted()
            val middle = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
            G0Timing(key.first, key.second, middle, sorted.first(), noise.getValue(key))
        }.sortedWith(compareBy({ it.crew }, { it.way }))
    }

    /** 切出来的小图；会话设置和实时变声用的是同一份。[cores] 有几颗就开几个线程。 */
    private class OrtStage(
        private val env: OrtEnvironment, model: ByteArray, stage: G0Stage, private val real: Captured, private val cores: List<Int>,
        adjust: (OrtSession.SessionOptions) -> Unit,
    ) : AutoCloseable {
        private val shape = longArrayOf(1, stage.channels.toLong(), real.positions.toLong())
        private val session: OrtSession

        init {
            // ORT 的工作线程照抄建会话这条线程的绑核，所以先绑再建。
            AndroidCpuPin.pinCurrentThread(cores)
            session = cpuSessionOptions(cores.size).use { adjust(it); env.createSession(model, it) }
        }

        fun run(rounds: Int): G0Kernels.Run {
            AndroidCpuPin.pinCurrentThread(cores)
            val times = LongArray(rounds)
            var output = FloatArray(0)
            OnnxTensor.createTensor(env, FloatBuffer.wrap(real.input), shape).use { input ->
                for (round in 0 until rounds) {
                    val from = System.nanoTime()
                    session.run(mapOf(G0Stage.INPUT to input)).use { result ->
                        times[round] = System.nanoTime() - from
                        if (round == rounds - 1) output = floats(result.get(0) as OnnxTensor)
                    }
                }
            }
            return G0Kernels.Run(times, output)
        }

        override fun close() = session.close()
    }

    private fun capture(
        context: Context, env: OrtEnvironment, role: StreamQdqRole, generator: File, stage: G0Stage, cores: List<Int>, work: File,
    ): Captured {
        // 在图上多要一个输出：这一级的输入。音色文件本身不动。
        val graph = File(work, "whole.onnx")
        generator.copyTo(graph)
        FileOutputStream(graph, true).use { it.write(PthImport.outputMsg(G0Stage.INPUT)) }
        val calibration = PthTemplateKit.extractNeeded(context, "v2_40k", File(work, "kit"))?.calBin ?: throw IllegalStateException("安装包里没有校准语料")
        AndroidCpuPin.pinCurrentThread(cores)
        val session = cpuSessionOptions(cores.size).use {
            it.enableProfiling(File(work, "profile").path)
            env.createSession(graph.path, it)
        }
        return session.use {
            val width = (session.inputInfo["phone"]?.info as? TensorInfo)?.shape?.lastOrNull()?.toInt()?.takeIf { it == 256 || it == 768 } ?: role.embHint
            val speech = PthImport.readCal(calibration, width)
            val clip = speech.pitchf.indices.maxByOrNull { i -> speech.pitchf[i].count { it > 0f } } ?: 0
            val inputs = LinkedHashMap<String, OnnxTensor>()
            try {
                inputs["phone"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(speech.phone[clip]), longArrayOf(1, 100, width.toLong()))
                inputs["pitch"] = OnnxTensor.createTensor(env, LongBuffer.wrap(speech.pitch[clip]), longArrayOf(1, 100))
                inputs["pitchf"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(speech.pitchf[clip]), longArrayOf(1, 100))
                if ("ph0" in session.inputNames) inputs["ph0"] = OnnxTensor.createTensor(env, FloatBuffer.allocate(1), longArrayOf(1, 1, 1))
                var input = FloatArray(0)
                var shape = longArrayOf()
                repeat(PROFILED_RUNS) { round ->
                    session.run(inputs).use { result ->
                        if (round == 0) {
                            val tensor = result.get(G0Stage.INPUT).orElse(null) as? OnnxTensor ?: throw OnnxPieces.Unfit("取不到这一级的输入")
                            shape = tensor.info.shape
                            input = floats(tensor)
                        }
                    }
                }
                if (shape.size != 3 || shape[1] != stage.channels.toLong() || input.isEmpty()) throw OnnxPieces.Unfit("这一级的输入是 ${shape.joinToString("×")}")
                val log = File(session.endProfiling())
                Captured(input, shape[2].toInt(), runCatching { log.useLines { G0Profile.parse(it) } }.getOrNull())
            } finally {
                inputs.values.forEach { it.close() }
            }
        }
    }

    private fun floats(tensor: OnnxTensor): FloatArray = tensor.floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } }

    private fun mapped(file: File): ByteBuffer = RandomAccessFile(file, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length()) }

    private fun heat(context: Context): Int = context.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0
}
