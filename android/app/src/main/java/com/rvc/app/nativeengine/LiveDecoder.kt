/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * T-189：每一段录音排在样本时钟的第几段，又属于哪一段连续的声音。只由投递录音的那条线程写。
 *
 * 引擎忙不过来没收下的那一段也占一个位置，所以丢了一段、块序号却照样连着的时候，位置对不上，旧的卷积历史就不会被接着用。
 */
internal class SampleClock(blockMs: Int) {
    private val stallNs = STALL_BLOCKS * blockMs * 1_000_000L
    private var lastAtNs = 0L

    var hop = -1L
        private set
    var stream = 0L
        private set

    /** 又到了一段录音，不管收不收得下。等得太久说明录音停过。 */
    fun tick(atNs: Long) {
        if (hop >= 0 && atNs - lastAtNs > stallNs) stream++
        lastAtNs = atNs
        hop++
    }

    /** 录音中间缺了一截：环写满了、跳过了旧的，或者换了一个麦克风。 */
    fun broken() {
        stream++
    }

    private companion object {
        /** 平时一段一到。隔了两段还没到，就是停过了。 */
        const val STALL_BLOCKS = 2L
    }
}

/**
 * T-189：按样本时钟决定这一块从哪一帧解起。接得上就从播出的第一帧接着上一块算；接不上就作废旧历史，
 * 和原来一样多解前面几帧垫着，从头算。只能由一条线程用。
 */
internal class SpanDecoder(
    private val decoder: NativeDecoder,
    private val tier: NativeEngineConfig.Tier,
    /** 特征一共几帧，最后一帧和录音窗口的末尾对齐。 */
    private val given: Int,
) : AutoCloseable {
    init {
        require(given >= tier.len) { "特征只有 $given 帧，这一档要 ${tier.len} 帧" }
    }

    /**
     * 特征先抄到这块直接内存再交给 C++。ORT 的 `OnnxTensor.getByteBuffer()` 给的是一份普通内存里的拷贝，
     * JNI 取不到它的地址（T-192：真机上因此一块都没解出来过）。开的时候分好，之后一直用这一块。
     */
    private val input = ByteBuffer.allocateDirect(Float.SIZE_BYTES * decoder.channels * given).order(ByteOrder.nativeOrder())

    /** [NativeEngineConfig.Tier.len] 帧的 48k 波形，下一块会覆盖。接着算的时候，开头要丢掉的那几帧是旧内容。 */
    val wave = FloatArray(tier.len * NativeRvcEngine.UPP)
    /** 刚才那一块是不是接着上一块算的。 */
    var continued = false
        private set
    val bytes: Long get() = decoder.bytes

    private var next = 0L
    private var stream = 0L
    private var warm = false

    /** [features] 是 [通道][given] 个本机字节序的 float，哪种内存都行，从头读到尾。 */
    fun decode(features: ByteBuffer, pitchf: FloatArray, hop: Long, stream: Long, phase: PhaseCarry) {
        val window = NativeRvcEngine.T
        val emitted = tier.emittedStart
        val at = hop * tier.block + emitted
        val first = if (warm && stream == this.stream && at == next) emitted else window - tier.len
        warm = false
        features.rewind()
        require(features.remaining() == input.capacity()) { "特征有 ${features.remaining()} 字节，应为 ${input.capacity()}" }
        input.clear()
        input.put(features)
        continued = decoder.decode(
            input, stride = given, from = first - (window - given), frames = window - first, keep = emitted + tier.block - first,
            pitch = pitchf, pitchAt = first, phase = phase.startPhase(pitchf, first, emitted),
            start = at - emitted + first, lineage = stream, out = wave, outAt = (first - (window - tier.len)) * NativeRvcEngine.UPP,
        )
        next = at + tier.block
        this.stream = stream
        warm = true
    }

    fun forget() {
        warm = false
        decoder.forget()
    }

    override fun close() = decoder.close()
}
