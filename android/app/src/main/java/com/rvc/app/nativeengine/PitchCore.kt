/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * T-218：一个开着的音高模型，连同它自己的前端、解码和清浊门槛。三样绑在一起开、一起换、一起关，
 * 不会出现「换了模型、还按上一种喂谱」。同一时间只许一条线程用。
 */
internal class PitchCore(val core: F0Core, private val env: OrtEnvironment, private val session: OrtSession) {
    private val net = if (core == F0Core.ASTRA) AstraOrt(env, session) else null
    private val astra = net?.let { AstraPitch(it) }
    /** RMVPE 的谱在相邻两块之间可以接着用；换了核就从头来。 */
    private val sliding = NativeMel.Sliding()
    private val ownPeak = if (core == F0Core.ASTRA) FloatArray(0) else FloatArray(MAX_PEAKS)
    private val closed = AtomicBoolean(false)

    /** 刚算完那一窗的逐帧峰值置信度，前 [peaks] 个有效；没要就是 0 个。 */
    val peak: FloatArray get() = astra?.peak ?: ownPeak
    var peaks = 0
        private set

    /** 刚算完那一窗判浊音用的门槛，[peak] 要和它比。 */
    var threshold = 0f
        private set

    /**
     * 16 kHz 的一窗 → 100 帧/秒的音高（Hz，0 = 清音），1.02 秒出 103 帧。返回的数组下一次调用会被覆盖。
     * [advance] > 0 是说这一窗比上一窗往前走了这么多样本。
     */
    fun run(x16: FloatArray, advance: Int, confidence: Boolean, fcpeThreshold: Float): FloatArray = when (core) {
        F0Core.RMVPE -> rmvpe(x16, advance, confidence)
        F0Core.FCPE -> fcpe(x16, confidence, fcpeThreshold)
        F0Core.ASTRA -> {
            threshold = AstraF0.THRESHOLD
            peaks = 0
            checkNotNull(astra).window(x16).also { peaks = if (confidence) AstraF0.FRAMES else 0 }
        }
    }

    /** 频谱是谁算的，给报告看；只有 AstraF0 有两种算法。 */
    fun spectrum(): String? = astra?.spectrum()

    /** 一整段录音，多长都行（校准用）。 */
    fun whole(pcm16k: FloatArray): FloatArray = astra?.whole(pcm16k) ?: run(pcm16k, 0, confidence = false, fcpeThreshold = Fcpe.THRESH)

    /** FCPE：Slaney 对数梅尔 [1,T,128] → 打分 [1,T,360] → local_argmax（门槛见声学开关：严格 0.02 / 旧 0.006）。 */
    private fun fcpe(x16: FloatArray, confidence: Boolean, thr: Float): FloatArray {
        val mel = FcpeMel.logMel(x16)
        val t = FcpeMel.frames(x16.size)
        OnnxTensor.createTensor(env, NativeFeatureInput.fill(mel), longArrayOf(1, t.toLong(), FcpeMel.N_MELS.toLong())).use { tin ->
            session.run(mapOf(session.inputNames.first() to tin)).use { res ->
                val o = res.get(0) as OnnxTensor
                val sh = (o.info as TensorInfo).shape
                val tt = sh[1].toInt()
                val d = sh[2].toInt()
                require(d == Fcpe.N_CLASS) { "FCPE 输出必须是 ${Fcpe.N_CLASS} 格" }
                val all = FloatArray(tt * d)
                o.floatBuffer.get(all)
                keep(all, tt, d, confidence, thr)
                return Fcpe.decode(all, tt, thr)
            }
        }
    }

    /** RMVPE：HTK 对数梅尔 [1,128,T] → 打分 [1,T,360] → 解码（门槛 0.03）。 */
    private fun rmvpe(x16: FloatArray, advance: Int, confidence: Boolean): FloatArray {
        val mel = if (advance > 0) sliding.logMel(x16, advance) else NativeMel.logMel(x16)
        val frames = mel[0].size
        val (flat, total) = Rmvpe.padMel(mel)
        OnnxTensor.createTensor(env, NativeFeatureInput.fill(flat), longArrayOf(1, mel.size.toLong(), total.toLong())).use { tin ->
            session.run(mapOf(session.inputNames.first() to tin)).use { res ->
                val o = res.get(0) as OnnxTensor
                val d = (o.info as TensorInfo).shape[2].toInt()
                val all = o.floatBuffer.takeCopiedFloats()
                require(all.size.toLong() >= total.toLong() * d) { "RMVPE 输出长度不足" }
                keep(all, frames, d, confidence, NativeRvcEngine.RMVPE_THRESHOLD)
                return Rmvpe.decode(all, frames, d)
            }
        }
    }

    private fun keep(all: FloatArray, frames: Int, stride: Int, confidence: Boolean, thr: Float) {
        threshold = thr
        peaks = if (confidence) F0Confidence.peaks(all, frames, stride, ownPeak) else 0
    }

    /** 前端和缓冲区总是关掉；模型本身交给 [leave]，不给就一起关。 */
    fun close(leave: (OrtSession) -> Unit = { it.closeOwned() }) {
        if (!closed.compareAndSet(false, true)) return
        runCatching { astra?.close() }
        runCatching { net?.close() }
        runCatching { leave(session) }
    }

    private companion object {
        const val MAX_PEAKS = 512
    }
}

/** AstraF0 的固定输入输出：建会话时就备好，每次只拷数据进出。随会话一起关。 */
internal class AstraOrt(env: OrtEnvironment, private val session: OrtSession) : AstraNet, AutoCloseable {
    private val melIn = floats(AstraF0.MELS * AstraF0.FRAMES)
    private val logitsOut = floats(AstraF0.FRAMES * AstraF0.BINS)
    private val input: OnnxTensor
    private val output: OnnxTensor
    private val inputs: Map<String, OnnxTensor>
    private val outputs: Map<String, OnnxTensor>

    init {
        signatureProblem(session)?.let { throw NativeEngineException(it) }
        input = OnnxTensor.createTensor(env, melIn, MEL_SHAPE)
        output = try {
            OnnxTensor.createTensor(env, logitsOut, LOGITS_SHAPE)
        } catch (t: Throwable) {
            input.close()
            throw t
        }
        inputs = mapOf(AstraF0.INPUT to input)
        outputs = mapOf(AstraF0.OUTPUT to output)
    }

    override fun run(mel: FloatArray, logits: FloatArray) {
        melIn.clear()
        melIn.put(mel)
        melIn.rewind()
        // 结果直接写进 output 自己的内存；返回的那层壳不拥有它，关掉壳不影响。
        session.run(inputs, outputs).close()
        logitsOut.clear()
        logitsOut.get(logits)
        logitsOut.rewind()
    }

    override fun close() {
        input.close()
        output.close()
    }

    companion object {
        private val MEL_SHAPE = longArrayOf(1, AstraF0.MELS.toLong(), AstraF0.FRAMES.toLong())
        private val LOGITS_SHAPE = longArrayOf(1, AstraF0.FRAMES.toLong(), AstraF0.BINS.toLong())

        private fun floats(count: Int): FloatBuffer =
            ByteBuffer.allocateDirect(count * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()

        /** 名字、类型、每一维都要对上，差一样都不用。 */
        fun signatureProblem(session: OrtSession): String? {
            fun same(info: ai.onnxruntime.ValueInfo?, shape: LongArray) =
                info is TensorInfo && info.type == OnnxJavaType.FLOAT && info.shape.contentEquals(shape)
            if (session.inputInfo.size != 1 || !same(session.inputInfo[AstraF0.INPUT]?.info, MEL_SHAPE)) return "AstraF0 的输入接口对不上"
            if (session.outputInfo.size != 1 || !same(session.outputInfo[AstraF0.OUTPUT]?.info, LOGITS_SHAPE)) return "AstraF0 的输出接口对不上"
            return null
        }

        /** 下载或导入之后、装上之前：用随包的推理库在 CPU 上开起来，真的算两遍。null = 能用。 */
        fun fileProblem(file: File): String? {
            val env = OrtEnvironment.getEnvironment()
            return OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(1)
                env.createSession(file.absolutePath, options).use { session ->
                    AstraOrt(env, session).use { net ->
                        AstraCheck.problem(net) { android.util.Log.i("WhaleAstraF0", "装前自检：200 Hz 听成 $it Hz") }
                    }
                }
            }
        }
    }
}
