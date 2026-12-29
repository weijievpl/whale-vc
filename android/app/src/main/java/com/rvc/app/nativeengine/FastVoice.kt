/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.rvc.app.pthimport.DecoderPack
import com.rvc.app.pthimport.FastDecoder
import com.rvc.app.pthimport.ModelCheck
import java.io.File
import kotlin.math.sqrt

/** 路由候选：另一张完整的生成器图，或者 [FastVoice]。 */
internal sealed class LiveCandidate : AutoCloseable {
    class Graph(val session: OrtSession) : LiveCandidate() {
        override fun close() = session.closeOwned()
    }
}

/** T-189：快速声码器。文本编码和流还是交给 ORT（[FrontGraph]），从特征到波形由 C++ 算。只能由一条线程用。 */
internal class FastVoice(private val front: OrtSession, private val decoder: SpanDecoder) : LiveCandidate() {
    /** 最近一块两半各用了多久。 */
    var frontNs = 0L
        private set
    var decodeNs = 0L
        private set
    val continued: Boolean get() = decoder.continued
    val bytes: Long get() = decoder.bytes

    /** 返回档位要的那几帧，下一块会覆盖。 */
    fun render(env: OrtEnvironment, phone: FloatArray, pitch: LongArray, pitchf: FloatArray, hop: Long, stream: Long, phase: PhaseCarry): FloatArray {
        val started = System.nanoTime()
        val input = RvcSynthInputs.fill(phone, pitch, pitchf)
        val frames = pitch.size.toLong()
        OnnxTensor.createTensor(env, input.phone, longArrayOf(1, frames, phone.size / frames)).use { a ->
            OnnxTensor.createTensor(env, input.pitch, longArrayOf(1, frames)).use { b ->
                front.run(mapOf("phone" to a, "pitch" to b)).use { result ->
                    val features = result.get(0) as? OnnxTensor ?: throw NativeEngineException("前半张图没有输出")
                    val between = System.nanoTime()
                    decoder.decode(features.byteBuffer, pitchf, hop, stream, phase)
                    frontNs = between - started
                    decodeNs = System.nanoTime() - between
                }
            }
        }
        return decoder.wave
    }

    class Trial(val problem: String?, val ms: Long, val loudness: Float)

    /** 拿固定的浊音样本试一次，不留历史。 */
    fun probe(env: OrtEnvironment, emb: Int): Trial {
        val (phone, pitch, pitchf) = ModelCheck.voicedProbe(emb)
        val started = System.nanoTime()
        val wave = render(env, phone, pitch, pitchf, hop = 0L, stream = -1L, phase = PhaseCarry())
        val ms = (System.nanoTime() - started) / 1_000_000L
        decoder.forget()
        val length = wave.size.toLong()
        return Trial(ModelCheck.checkAudio(longArrayOf(1, 1, length), wave, length).problem, ms, loudness(wave))
    }

    override fun close() {
        try {
            decoder.close()
        } finally {
            front.closeOwned()
        }
    }

    class Refused(reason: String) : IllegalStateException(reason)

    /** 开之前备好的东西；[memory] 是试跑结果存哪。 */
    class Source(val pack: DecoderPack.Opened, val front: FrontGraph.Ready, val memory: File)

    companion object {
        /** 找权重、切前半张图、核对是不是同一个音色。要读文件，只在后台线程调用；用不了就抛 [Refused]。 */
        fun prepare(role: StreamQdqRole, generator: File): Source {
            if (!DecoderNative.ready) throw Refused(FastDecoder.NO_HALF)
            val found = FastDecoder.find(role.dir)
            val pack = found.pack ?: throw Refused(found.reason ?: FastDecoder.OLD_VOICE)
            val sha = role.generatorSha256(generator) ?: throw Refused("这个音色的模型没有校验信息")
            val front = FrontGraph.prepare(generator, sha, pack.shape.features, role.generatorFrames(generator))
            if (front.voice != pack.voice) throw Refused("快速声码器的权重不是这个音色的，重新导入原来的 .pth 可以修好")
            return Source(pack, front, File(front.file.parentFile, front.file.name + ".fit"))
        }

        /** 前半张图出来的特征对不对得上声码器。 */
        fun checkFeatures(front: OrtSession, channels: Int, frames: Int) {
            val shape = (front.outputInfo.values.firstOrNull()?.info as? TensorInfo)?.shape
            if (shape == null || !shape.contentEquals(longArrayOf(1, channels.toLong(), frames.toLong()))) {
                throw Refused("前半张图的输出是 ${shape?.joinToString("×")}，应为 1×$channels×$frames")
            }
        }

        fun loudness(wave: FloatArray): Float {
            var sum = 0.0
            for (v in wave) sum += v.toDouble() * v
            return if (wave.isEmpty()) 0f else sqrt(sum / wave.size).toFloat()
        }
    }
}

/** T-189：快速声码器用不用得上（纯 JVM）。每个音色第一次用时和原来的模型比一次，结果存在音色文件夹里。 */
internal object FastAdmission {
    const val ROUNDS = 3
    /** 频域权重约 105 MB，再留出系统的余量；不够就不开，免得应用被清掉。 */
    const val FREE_BYTES = 384L shl 20
    private const val LOUDNESS_FACTOR = 4f
    private const val QUIET = 1e-4f
    private const val FAILED = "failed"

    data class Timing(val fastMs: Long, val baseMs: Long)
    /** 以前的结论：量过多快，或者变声中出过什么错。 */
    data class Memory(val timing: Timing?, val failure: String?)
    class Verdict(val reason: String?, val timing: Timing = Timing(0L, 0L))

    /** 这次用不用得上快速声码器。NPU 和高精度实验真的在用才让开；开了 NPU 却没用起来的，照样用它。 */
    fun barred(live: Boolean, npuInUse: Boolean, highPrecision: Boolean, phaseLocked: Boolean, sampleRate: Int): String? = when {
        !live -> "转换文件不用"
        npuInUse -> "这次用的是 NPU 加速"
        highPrecision -> "开着高精度实验"
        !phaseLocked -> "这个音色的模型没有相位接口"
        sampleRate != NativeRvcEngine.SR -> "这个音色的模型不是 48k 输出"
        else -> null
    }

    fun crowded(freeBytes: Long): String? =
        if (freeBytes < FREE_BYTES) "手机空闲内存不够（离系统清理后台还有 ${freeBytes shr 20} MB）" else null

    /** 用不了的原因；能用返回 null。比原来的快就用，哪怕还是算不完一段：退回更慢的那个只会更糟，跟不上由逐级退让去管。 */
    fun reject(problem: String?, timing: Timing, blockMs: Int, loudness: Float, reference: Float): String? = when {
        problem != null -> problem
        reference > QUIET && !(loudness > reference / LOUDNESS_FACTOR && loudness < reference * LOUDNESS_FACTOR) ->
            "试跑的响度和原来的模型差太多（$loudness 对 $reference）"
        timing.fastMs >= timing.baseMs && timing.fastMs > blockMs / 2 -> "算一段要 ${timing.fastMs} ms，没有原来的 ${timing.baseMs} ms 快"
        else -> null
    }

    fun remember(setup: String, timing: Timing): String = "${timing.fastMs}|${timing.baseMs}|$setup"
    fun rememberFailure(setup: String, why: String): String = "$FAILED|${why.replace('|', ' ').lineSequence().first()}|$setup"

    /** 换了手机、档位、线程数或应用版本，[setup] 就不同，旧结论不作数。 */
    fun recall(saved: String?, setup: String): Memory? {
        val parts = saved?.split('|', limit = 3) ?: return null
        if (parts.size != 3 || parts[2] != setup) return null
        if (parts[0] == FAILED) return Memory(null, parts[1])
        val fast = parts[0].toLongOrNull() ?: return null
        val base = parts[1].toLongOrNull() ?: return null
        return Memory(Timing(fast, base), null)
    }

    /**
     * 这一块慢了，该不该记在快速声码器头上。比原来的模型还慢才算：手机发烫时两个都会慢，换回更慢的那个只会断得更厉害，
     * 那种时候由「跟不上时逐级退让」去处理。单次卡住超过两块长、或者算错，不看这一条，照样立刻换回。
     */
    fun blames(synthMs: Float, baseMs: Long): Boolean = synthMs > baseMs
}

/** T-189：诊断报告里「声码器」那一行。结论由控制线程写，每块的数字由合成线程写，生成报告时才拼成文字。 */
internal class SynthReport {
    @Volatile var inUse = false
        private set
    @Volatile var timing = FastAdmission.Timing(0L, 0L)
        private set
    @Volatile private var reason = "还没开始变声"
    @Volatile private var crew = ""
    @Volatile private var frontMs = 0f
    @Volatile private var decodeMs = 0f
    @Volatile private var joined = 0L
    @Volatile private var fresh = 0L

    fun refused(why: String) {
        inUse = false
        reason = why
    }

    fun started(measured: FastAdmission.Timing, threads: String) {
        timing = measured
        crew = threads
        frontMs = 0f
        decodeMs = 0f
        joined = 0L
        fresh = 0L
        inUse = true
    }

    fun block(continued: Boolean, frontNs: Long, decodeNs: Long) {
        if (continued) joined++ else fresh++
        val share = if (joined + fresh == 1L) 1f else 0.1f
        frontMs += (frontNs / 1e6f - frontMs) * share
        decodeMs += (decodeNs / 1e6f - decodeMs) * share
    }

    fun describe(): String = buildString {
        if (inUse) append("FAST_CONV_FP16（半精度快速卷积，").append(crew).append("） · 接着上一块算：开")
        else append("QDQ_INT8（原来的 8 位模型） · 接着上一块算：关 · 没用快速声码器的原因：").append(reason)
        if (timing.fastMs > 0) append(" · 试跑一段：快速 ").append(timing.fastMs).append(" ms，原来 ").append(timing.baseMs).append(" ms")
        if (joined + fresh > 0) {
            append(" · 变声中平均：文本编码和流 ").append("%.1f".format(frontMs)).append(" ms + 声码器 ").append("%.1f".format(decodeMs))
            append(" ms，接上 ").append(joined).append(" 块，从头算 ").append(fresh).append(" 块")
        }
    }

    companion object {
        fun fallback(reason: RouteController.Reason?, trouble: String?): String = "变声中换回来了：" + when (reason) {
            RouteController.Reason.SLOW_COST -> "五块里有三块来不及算完"
            RouteController.Reason.LAG_GROWTH -> "越积越多，声音越来越晚"
            RouteController.Reason.WAIT_UNDERRUN -> "排队太久，断音了"
            RouteController.Reason.RUN_TIMEOUT -> "有一块算了两倍块长还没算完"
            RouteController.Reason.STUCK -> "有一块一直没算完"
            RouteController.Reason.HARD_ERROR -> "算错了（${trouble ?: "没有说明"}）"
            null -> "正在换音色"
        }
    }
}
