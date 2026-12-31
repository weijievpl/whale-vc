/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.rvc.app.nativeengine.cpuSessionOptions
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.sin

/** 开着的比对模型。 */
internal interface OpenNet : SpeakerNet, AutoCloseable

/**
 * T-220：3D-Speaker 的 CAM++（Apache-2.0，见 THIRD_PARTY_NOTICES.md）。`x float32[1,148,80]` 进，`embedding float32[1,192]` 出。
 * 自己一个会话、一条线程，和变声的那几个模型互不相干；输入输出的内存建一次一直用。
 */
internal class CamPlusOrt(file: File) : OpenNet {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = cpuSessionOptions(1).use { env.createSession(file.absolutePath, it) }
    private val featuresIn = floats(KaldiFbank.FRAMES * KaldiFbank.BINS)
    private val embeddingOut = floats(VoicePrint.SIZE)
    private val input: OnnxTensor
    private val output: OnnxTensor

    init {
        val made = ArrayList<OnnxTensor>(2)
        try {
            signatureProblem(session)?.let { throw IllegalStateException(it) }
            made += OnnxTensor.createTensor(env, featuresIn, longArrayOf(1, KaldiFbank.FRAMES.toLong(), KaldiFbank.BINS.toLong()))
            made += OnnxTensor.createTensor(env, embeddingOut, longArrayOf(1, VoicePrint.SIZE.toLong()))
        } catch (t: Throwable) {
            made.forEach { it.close() }
            session.close()
            throw t
        }
        input = made[0]
        output = made[1]
    }

    private val inputs = mapOf(INPUT to input)
    private val outputs = mapOf(OUTPUT to output)

    override fun run(features: FloatArray, embedding: FloatArray) {
        featuresIn.clear()
        featuresIn.put(features)
        featuresIn.rewind()
        // 结果直接写进 output 自己的内存；返回的那层壳不拥有它，关掉壳不影响。
        session.run(inputs, outputs).close()
        embeddingOut.clear()
        embeddingOut.get(embedding)
        embeddingOut.rewind()
    }

    override fun close() {
        for (buffer in arrayOf(featuresIn, embeddingOut)) for (i in 0 until buffer.capacity()) buffer.put(i, 0f)
        input.close()
        output.close()
        session.close()
    }

    companion object {
        private const val INPUT = "x"
        private const val OUTPUT = "embedding"

        private fun floats(count: Int): FloatBuffer =
            ByteBuffer.allocateDirect(count * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()

        /** 名字、类型和固定的那几维都要对上；批数和帧数是活的，不比。 */
        private fun signatureProblem(session: OrtSession): String? {
            fun fits(info: ai.onnxruntime.ValueInfo?, rank: Int, last: Int) =
                info is TensorInfo && info.type == OnnxJavaType.FLOAT && info.shape.size == rank && info.shape.last() == last.toLong()
            if (session.inputInfo.size != 1 || !fits(session.inputInfo[INPUT]?.info, 3, KaldiFbank.BINS)) return "CAM++ 的输入接口对不上"
            if (!fits(session.outputInfo[OUTPUT]?.info, 2, VoicePrint.SIZE)) return "CAM++ 的输出接口对不上"
            return null
        }

        /** 装上之前真的算两遍：算得出正常的数、两遍一样才行。null = 能用。 */
        fun fileProblem(file: File): String? = CamPlusOrt(file).use(::problem)

        fun problem(net: SpeakerNet): String? {
            val hum = FloatArray(KaldiFbank.SAMPLES) { i ->
                val t = 2.0 * PI * i / KaldiFbank.RATE
                (0.2 * sin(150 * t) + 0.1 * sin(450 * t) + 0.05 * sin(2_400 * t)).toFloat()
            }
            val print = VoicePrint(net)
            val once = FloatArray(VoicePrint.SIZE)
            val again = FloatArray(VoicePrint.SIZE)
            if (!print.of(hum, 0, once) || !print.of(hum, 0, again)) return "算出来的数不能用"
            return if (VoicePrint.likeness(once, again) < 0.999f) "同一段声音两次算得不一样" else null
        }
    }
}
