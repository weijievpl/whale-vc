/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.GtcrnDenoiser
import java.io.File
import kotlin.math.max
import kotlin.math.min

/** 给录好的声音用的一份降噪：一块进、一块出，出来的比进去的晚 [latency] 个样本。 */
internal abstract class LateDenoiser(val latency: Int) : AutoCloseable {
    /** 返回这次往 [output] 写了多少个样本，攒着没出声时是 0；坏了就返回负数或者抛异常。 */
    abstract fun step(input: FloatArray, output: FloatArray): Int

    companion object {
        /** 新开一份 [level] 档的，和混音总线上正在用的那一份没有关系。没有模型、开不起来时是 null 或者抛异常。 */
        fun open(level: DenoiseLevel, aiModel: File?): LateDenoiser? = when (level) {
            DenoiseLevel.OFF -> null
            DenoiseLevel.LIGHT -> RNNoiseDenoiser().takeIf { it.create() }?.let { net ->
                object : LateDenoiser(RNNoiseDenoiser.LATENCY_SAMPLES) {
                    override fun step(input: FloatArray, output: FloatArray) = net.process(input, output)
                    override fun close() = net.destroy()
                }
            }
            DenoiseLevel.AI -> aiModel?.let { GtcrnDenoiser(it) }?.let { net ->
                object : LateDenoiser(GtcrnDenoiser.LATENCY_SAMPLES) {
                    override fun step(input: FloatArray, output: FloatArray) = if (net.process48k(input, output, input.size)) input.size else -1
                    override fun close() = net.close()
                }
            }
        }
    }
}

/**
 * T-238：录好的 48 kHz 声音一段一段送进来，过一遍实时变声的降噪再交给 [next]：一共多少个样本不变，每个样本还在原来的时刻。
 *
 * - 降噪器晚出声的那一截在开头去掉；[finish] 补零把尾巴推出来，补的零不会交出去。
 * - 开不起来、半路坏了（报错、算出坏数、一直不出声）就换低一档，AI → 轻度 → 不降噪。还没交出去的原声都留着，
 *   换上的那一份从这里接着算，不缺也不重。最后用的是哪一档看 [used]。
 * - 每次自己建一份，用完 [close]。较慢，只在后台线程上用；只由一条线程叫。
 *
 * [next] 收到的缓冲会反复用，返回前要用完，可以就地改。它抛的异常原样往外抛，不算降噪坏了。
 */
internal class StreamDenoiser(
    wanted: DenoiseLevel,
    private val opener: (DenoiseLevel) -> LateDenoiser?,
    private val next: (FloatArray, Int) -> Unit,
) : AutoCloseable {
    /** 正在用、或者最后用的那一档。 */
    var used = DenoiseLevel.OFF
        private set
    private var net: LateDenoiser? = null
    /** 现在这一份开头还要丢掉多少。 */
    private var skip = 0
    /** 收下了、还没交出去的原声。 */
    private var held = FloatArray(0)
    private var waiting = 0
    /** [held] 从头数，有多少喂过现在这一份；收尾补零时会比 [waiting] 还多。 */
    private var fed = 0
    private val input = FloatArray(BLOCK)
    private val output = FloatArray(BLOCK * 2)

    init { settle(wanted) }

    fun push(pcm: FloatArray, count: Int) {
        if (net == null) return next(pcm, count)
        var at = 0
        while (at < count) {
            val n = min(BLOCK, count - at)
            if (held.size < waiting + n) held = held.copyOf(max(waiting + n, held.size * 2))
            pcm.copyInto(held, waiting, at, at + n)
            waiting += n
            at += n
            while (net != null && waiting - fed >= BLOCK) step()
            if (net == null) letGo()
        }
    }

    /** 没有声音了：把压着的都交出去。 */
    fun finish() {
        while (net != null && waiting > 0) step()
        letGo()
    }

    override fun close() {
        val gone = net ?: return
        net = null
        runCatching { gone.close() }
    }

    private fun step() {
        val now = net ?: return
        input.fill(0f)
        held.copyInto(input, 0, min(fed, waiting), min(fed + BLOCK, waiting))
        fed += BLOCK
        val n = try {
            now.step(input, output)
        } catch (_: Throwable) {
            -1
        }
        if (n !in 0..output.size || (0 until n).any { !output[it].isFinite() }) return replace()
        val drop = min(skip, n)
        skip -= drop
        val give = minOf(n - drop, waiting, fed)
        held.copyInto(held, 0, give, waiting)
        waiting -= give
        fed -= give
        if (give > 0) {
            output.copyInto(output, 0, drop, drop + give)
            next(output, give)
        }
        if (waiting > 0 && fed > now.latency + 2 * BLOCK) replace()
    }

    private fun replace() {
        close()
        settle(DenoiseLevel.entries[used.ordinal - 1])
    }

    /** 从 [from] 开始往下找，用第一个开得起来的；都不行就不降噪了。 */
    private fun settle(from: DenoiseLevel) {
        fed = 0
        used = from
        while (used != DenoiseLevel.OFF) {
            net = runCatching { opener(used) }.getOrNull()
            net?.let {
                skip = it.latency
                return
            }
            used = DenoiseLevel.entries[used.ordinal - 1]
        }
    }

    /** 没有降噪可用了，压着的原样交出去。 */
    private fun letGo() {
        var at = 0
        val all = waiting
        waiting = 0
        while (at < all) {
            val n = min(BLOCK, all - at)
            held.copyInto(input, 0, at, at + n)
            at += n
            next(input, n)
        }
    }

    private companion object {
        const val BLOCK = 960
    }
}
