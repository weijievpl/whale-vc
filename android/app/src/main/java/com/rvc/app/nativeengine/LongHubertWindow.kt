/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.LoadFuse
import kotlin.math.roundToInt

/**
 * T-133 高音质档给 HuBERT 的输入：平时的 1.02 秒，再带上前面半秒。HuBERT 认一个音要看前后文，窗口开头的几行最缺前文；
 * 半秒正好是它的 25 行，多出来的行只用来垫底，留下的 50 行和平时逐行对齐。
 *
 * [append] 归提交线程，其余归特征线程；稳态零分配。
 */
internal class LongHubertWindow(maxInFlight: Int, live: Boolean) {
    val health = Health(live)
    private val history = NativeCaptureWindow(SAMPLES)
    private val pool = FeatureWindowPool(maxInFlight, SAMPLES)
    private val decimator = LiveDecimator()

    /** 记下这一块，交出到此刻为止的整段（48 kHz）。 */
    fun append(pcm48: FloatArray): FloatArray {
        history.append(pcm48)
        return history.snapshotInto(pool.next())
    }

    /** 降到 16 kHz，可以直接喂给 HuBERT；已经退回平时的长度就返回 null。 */
    fun input(window48: FloatArray, advance: Int): FloatArray? =
        if (health.shortened) null else decimator.process(window48, advance)

    /** 开始变声前用 [infer] 试一次：这份 HuBERT 不收更长的输入，就整场都用平时的长度。 */
    fun accepted(infer: (FloatArray) -> Unit): Boolean = try {
        infer(FloatArray(SAMPLES / 3))
        true
    } catch (e: Exception) {
        health.shorten("这份模型不收更长的输入")
        false
    }

    /**
     * 还在不在用长输入、为什么。单独一个小对象：诊断报告会一直拿着它，不能把整窗缓冲也留在内存里。
     * 两种缩短：跟不上就整场都用平时的长度（[shorten]）；手机发烫时只是先省着，凉下来还回来（[ease]，T-142）。
     */
    class Health(private val live: Boolean) : HeatLever {
        private val load = LoadFuse(LOAD_LIMIT, seconds = 3)
        @Volatile private var reason: String? = null
        @Volatile private var eased = false
        val shortened: Boolean get() = reason != null || eased

        override val label = "HuBERT 少听半秒前文"
        override fun applies(): Boolean = live && reason == null
        override fun ease(on: Boolean) {
            eased = on
        }

        fun shorten(why: String) {
            reason = why
        }

        /**
         * 特征这一段花了 [costNs]。长期超过块长的 85% 就退回平时的长度，先保证不断音；刚退回的那一次返回 true。
         * 离线转换不赶时间，不退。
         */
        fun onBlock(costNs: Long, samples: Int): Boolean {
            if (!live || reason != null) return false
            if (eased) {
                // 省着的时候本来就快，还回来以后从头量。
                load.reset()
                return false
            }
            if (!load.onBlock(costNs, samples)) return false
            shorten("特征占到块长的 ${(load.share * 100).roundToInt()}%")
            return true
        }

        fun describe(): String = reason?.let { "HuBERT 听 1.02 秒（$it）" }
            ?: if (eased) "HuBERT 听 1.02 秒（手机发热，先省着）" else "HuBERT 听 1.52 秒"
    }

    companion object {
        const val SAMPLES = NativeRvcEngine.WIN48 + NativeRvcEngine.SR / 2
        private const val LOAD_LIMIT = 0.85f
    }
}
