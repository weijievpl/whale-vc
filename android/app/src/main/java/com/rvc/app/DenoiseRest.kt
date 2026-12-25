/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.HeatLever
import kotlin.math.max
import kotlin.math.sqrt

/**
 * T-142 手机发烫时让 AI 降噪歇一会儿，由轻度顶上。两种降噪的延迟差 13 毫秒，新接手的那个又要从头攒声音，
 * 在字中间换会断一下；所以先记下「想换」，等说话的间隙再换，等了 [GIVE_UP_S] 秒还没有间隙才硬换。
 *
 * [request] / [requestReset] 任意线程；[follow] 只由采集线程每块调一次，零分配。
 */
internal class DenoiseRest {
    @Volatile private var wanted = false
    @Volatile private var applied = false
    private val fresh = ResetRequest()

    private var loud = 0f
    private var quiet = 0
    private var waited = 0

    /** 给界面看：真的换过去了才算。 */
    val resting: Boolean get() = wanted && applied

    fun request(rest: Boolean) {
        wanted = rest
    }

    /** 会话边界：不带着上一次的状态，也不用等间隙。 */
    fun requestReset() {
        wanted = false
        fresh.request()
    }

    /** 这一块让 AI 降噪歇着吗。 */
    fun follow(pcm: FloatArray, samples: Int): Boolean {
        if (fresh.consume()) {
            applied = false
            forget()
        }
        val want = wanted
        if (want == applied) {
            forget()
            return applied
        }
        if (samples <= 0) return applied
        var power = 0f
        for (i in 0 until samples) power += pcm[i] * pcm[i]
        val level = sqrt(power / samples)
        // 坏样本不算数，也不能把「最响」毒成 NaN。
        if (level < Float.POSITIVE_INFINITY) {
            loud = max(level, loud * (1f - samples.toFloat() / LOUD_FADE))
            quiet = if (level <= max(SILENCE, loud * GAP)) quiet + samples else 0
        }
        waited += samples
        if (quiet >= QUIET_SAMPLES || waited >= GIVE_UP_S * SAMPLE_RATE) {
            applied = want
            forget()
        }
        return applied
    }

    private fun forget() {
        loud = 0f
        quiet = 0
        waited = 0
    }

    companion object {
        private const val SAMPLE_RATE = 48_000
        /** 连着 60 ms 比刚才的说话声低 20 dB（或低于 -55 dBFS）就是间隙。 */
        private const val QUIET_SAMPLES = SAMPLE_RATE * 60 / 1000
        private const val GAP = 0.1f
        private const val SILENCE = 0.00178f
        private const val LOUD_FADE = 4f * SAMPLE_RATE
        const val GIVE_UP_S = 30
    }
}

/** 发热调度用的那一步：AI 降噪先换轻度。 */
internal object AiDenoiseHeatLever : HeatLever {
    override val label = "AI 降噪先换轻度"
    override fun applies(): Boolean = AudioMixBus.gtcrnEnabled && !AudioMixBus.isDpdfActive()
    override fun ease(on: Boolean) = AudioMixBus.aiDenoiserRest.request(on)
}
