/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** AI 降噪：GTCRN 流式网络。单线程推理，直接跑在采集线程上；48 kHz 的进出与对齐见 [GtcrnStream]。 */
class GtcrnDenoiser(model: File) : AutoCloseable {
    private val network = GtcrnOrtModel(model)
    private val stream = GtcrnStream(network)
    @Volatile private var closed = false

    /** 推理出过错的这一份不再用；重新打开 AI 降噪时会换新的。 */
    @Volatile var failed = false
        private set

    /** 处理一块采集数据。返回 false 表示没处理成：[output] 里是原样的输入，调用方应停用 AI 降噪。 */
    @Synchronized fun process48k(input: FloatArray, output: FloatArray, count: Int = input.size): Boolean {
        require(count in 0..input.size && count <= output.size)
        if (processAllowed(closed) && !failed) {
            try {
                stream.process(input, output, count)
                return true
            } catch (_: Throwable) {
                failed = true
            }
        }
        input.copyInto(output, 0, 0, count)
        return false
    }

    @Synchronized fun reset() { if (!closed) stream.reset() }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        network.close()
    }

    companion object {
        /** 输出比输入晚多少个 48 kHz 样本。 */
        const val LATENCY_SAMPLES = GtcrnStream.LATENCY_SAMPLES

        internal fun processAllowed(closed: Boolean): Boolean = !closed
    }
}

/**
 * 网络本体：一个 ORT 会话加一组固定的堆外内存。
 *
 * 每 16 ms 推理一次，光是网络的记忆就有 7 万多字节。以前每一帧都新建 4 个张量、再把 4 份输出拷回来，
 * 采集线程上每秒要新分配约 9 MB。现在 ORT 直接读写固定内存，两组记忆轮流当输入和输出，不搬数据；
 * 每帧只剩 ORT 接口自己的几个小数组。
 */
private class GtcrnOrtModel(model: File) : GtcrnFrameModel, AutoCloseable {
    /** 一块堆外内存，和包着它的张量。 */
    private class Block(env: OrtEnvironment, vararg shape: Long) {
        val data: FloatBuffer = ByteBuffer.allocateDirect(shape.fold(Float.SIZE_BYTES) { size, n -> size * n.toInt() })
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        val tensor: OnnxTensor = OnnxTensor.createTensor(env, data, shape)

        fun clear() { for (i in 0 until data.capacity()) data.put(i, 0f) }
    }

    private class Memory(env: OrtEnvironment) {
        val conv = Block(env, 2, 1, 16, 16, 33)
        val tra = Block(env, 2, 3, 1, 1, 16)
        val inter = Block(env, 2, 1, 33, 16)
        val blocks = listOf(conv, tra, inter)
    }

    private val env = OrtEnvironment.getEnvironment()
    private val session = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(1)
        env.createSession(model.absolutePath, options)
    }
    private val mix = Block(env, 1, 257, 1, 2)
    private val enh = Block(env, 1, 257, 1, 2)
    /** 这一帧读一组、写另一组，下一帧对调。 */
    private val memory = listOf(Memory(env), Memory(env))
    private val inputs = memory.map {
        mapOf("mix" to mix.tensor, "conv_cache" to it.conv.tensor, "tra_cache" to it.tra.tensor, "inter_cache" to it.inter.tensor)
    }
    private val sinks = memory.map {
        mapOf("enh" to enh, "conv_cache_out" to it.conv, "tra_cache_out" to it.tra, "inter_cache_out" to it.inter)
    }
    private val outputs = sinks.map { sink -> sink.mapValues { it.value.tensor } }
    private var turn = 0
    /** 让 ORT 直接写进固定内存；这份模型不接受时退回「拿到结果再拷」。 */
    private var writesInPlace = true

    init {
        // 在加载它的后台线程上先空跑两帧：第一次推理要建内存计划，不能留给采集线程；也顺便确认固定内存可用。
        try {
            val silence = FloatArray(mix.data.capacity())
            val ignored = FloatArray(enh.data.capacity())
            try {
                repeat(2) { enhance(silence, ignored) }
            } catch (_: OrtException) {
                writesInPlace = false
                repeat(2) { enhance(silence, ignored) }
            }
            reset()
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    override fun enhance(noisy: FloatArray, enhanced: FloatArray) {
        mix.data.clear()
        mix.data.put(noisy)
        val next = 1 - turn
        if (writesInPlace) {
            session.run(inputs[turn], outputs[next]).close()
        } else {
            session.run(inputs[turn]).use { result -> for ((name, block) in sinks[next]) copy(result, name, block) }
        }
        turn = next
        enh.data.clear()
        enh.data.get(enhanced)
    }

    private fun copy(result: OrtSession.Result, name: String, block: Block) {
        val value = result.get(name).orElseThrow { IllegalStateException("降噪网络缺少输出 $name") } as OnnxTensor
        val data = value.floatBuffer
        check(data.remaining() == block.data.capacity()) { "降噪网络的输出 $name 大小不对" }
        block.data.clear()
        block.data.put(data)
    }

    /** 只清下一帧要读的那一组，另一组会被整个覆盖。 */
    override fun reset() {
        for (block in memory[turn].blocks) block.clear()
    }

    override fun close() {
        runCatching { session.close() }
        for (block in listOf(mix, enh) + memory.flatMap { it.blocks }) runCatching { block.tensor.close() }
    }
}
