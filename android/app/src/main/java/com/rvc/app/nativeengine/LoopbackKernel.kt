/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * T-142：声学回环的 C++ 入口，内核在 `cpp/whale_loopback_meter.hpp`，编进既有的 libwhale_dsp.so，不新增 .so。
 * 只在「用声音量延迟」时用，不在实时线程上；用之前先拿一段造出来的录音自检，不过关这项功能就不提供。
 */
internal object LoopbackKernel {
    const val RATE = 48_000
    const val TONE_SAMPLES = 24_000
    /** 录音最长多少个采样（2.6 秒）。 */
    const val MAX_RECORDING = (1 shl 17) - 4_800
    private const val SCRATCH_BYTES = 4 * 5 * (1 shl 17)

    /** 提示音从录音的第几个采样开始、三声里最不像的有多像（0..1）、比别处高几倍、三声位置差几个采样。 */
    class Found(val at: Float, val likeness: Float, val lead: Float, val spread: Int)

    @Volatile private var ready: Boolean? = null

    /** 加载 + 自检，全进程一次；false = 这台手机用不了。 */
    @Synchronized
    fun prepare(load: () -> Unit = { System.loadLibrary("whale_dsp") }): Boolean = ready ?: runCatching {
        load()
        selfCheck()
    }.getOrDefault(false).also { ready = it }

    /** 半秒提示音，峰值 [level]。 */
    fun tone(level: Float): FloatArray {
        val out = FloatArray(TONE_SAMPLES)
        check(nativeTone(out, level) == 0) { "提示音没有生成" }
        return out
    }

    /** 在 [recording] 的前 [count] 个采样里找提示音；录音太短、太长或有坏样本时返回 null。 */
    fun find(recording: FloatArray, count: Int): Found? {
        val scratch = ByteBuffer.allocateDirect(SCRATCH_BYTES).order(ByteOrder.nativeOrder())
        val heard = FloatArray(4)
        if (nativeFind(recording, count, scratch, heard) != 0) return null
        return Found(heard[0], heard[1], heard[2], heard[3].toInt())
    }

    /** 在已知位置放一段小声的提示音，加一点噪声：找得到、位置分毫不差才算过；没放的时候也不能说听到了。 */
    internal fun selfCheck(): Boolean {
        val tone = tone(0.5f)
        val room = FloatArray(60_000)
        var x = 17
        for (i in room.indices) {
            x = x * 1_103_515_245 + 12_345
            room[i] = (((x ushr 16) and 0x7FFF) / 16_384f - 1f) * 0.002f
        }
        val quiet = find(room, room.size) ?: return false
        for (i in tone.indices) room[SELF_CHECK_AT + i] += tone[i] * 0.05f
        val found = find(room, room.size) ?: return false
        return abs(found.at - SELF_CHECK_AT) < 1f && found.likeness > 0.8f && quiet.likeness < 0.1f
    }

    /** @return 0 = 完成；负数 = 参数不对，[out] 没有动过 */
    private external fun nativeTone(out: FloatArray, level: Float): Int

    /** @return 0 = 找完了（像不像看 [heard]）；负数 = 参数或录音不对 */
    private external fun nativeFind(recording: FloatArray, count: Int, scratch: ByteBuffer, heard: FloatArray): Int

    private const val SELF_CHECK_AT = 12_345
}
