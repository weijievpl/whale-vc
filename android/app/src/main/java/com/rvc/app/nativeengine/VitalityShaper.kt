/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.PitchRangeMapper
import com.rvc.app.audio.Prosody
import com.rvc.app.audio.VitalityPlan
import com.rvc.app.audio.VoicePro
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * T-217：把活力加到一块音高上（纯 JVM，特征线程单写者，稳态零分配，不多等一帧）。
 *
 * 每帧算两个数：不开活力时本来会是多少（C2 映射，或者 D1 的防破音），开了活力该到多少。只平滑两者之差，
 * 差值每帧最多动 [MAX_STEP] 半音；原来的声调一帧都不经过低通。差值要靠得住的浊音才给：
 * 轻声、气声、爆破、认不准的帧把差值慢慢撤掉，但音高还在；清音当场归零，下一个字从零开始。
 *
 * 窗口每块右移一段。已经播出的帧带着当时的差值留在前面，只作上文；只有这一块要播出的帧推进状态，
 * 后面几帧临时算一遍给接缝用，下一块重新算。差值全部回到零之后，输出和没有这个类时逐位相同。
 * T-236：句尾抬多少也加在这个差值里，和活力一起过软膝、一起平滑。
 */
internal class VitalityShaper(private val frames: Int = NativeRvcEngine.T) {
    /** 每帧在原来的映射之上抬了几个半音。 */
    private val lift = FloatArray(frames)
    private val clean = FloatArray(frames)
    private val tails = TailSense(frames)

    /** 逐帧能不能信，由 [FormantVoicing.targets] 写：1 才算靠得住的浊音。 */
    val trust = FloatArray(frames)

    private var prevSeq = NO_SEQ
    private var prevEpoch = 0L
    private var owner: Any? = null

    /** 上一块最后播出的那一帧：抬了多少、给了几成。 */
    private var rise = 0f
    private var weight = 0f

    /** 还有没撤完的差值：关掉以后也要再走几块，直到完全回到原来的样子。 */
    var settling = false
        private set

    /** 播出的帧里，被软膝收拢的有多少。 */
    @Volatile var gathered = 0L
        private set

    /** 算出来不是有限值、改用原音高的帧数。正常应该一直是 0。 */
    @Volatile var bypassed = 0L
        private set

    /**
     * 原地改 [f0]：进来是后处理之后的音高，出去是移调之前的最终音高（Hz，0 = 清音）。
     *
     * @param seq 块序号；断开就当作重新开始
     * @param emittedStart 这一块第一个播出的帧；播出 [shiftFrames] 帧
     * @param plan null = 已经关了，只把剩下的差值撤完
     * @param owner 这一块属于哪个音色；换了就重新开始
     * @param epoch 见 [F0Track.epoch]
     * @param tail 一句话收尾时抬几个半音，[energy] 是逐帧均方能量；0 = 不管句尾
     */
    fun shape(
        f0: FloatArray, seq: Long, shiftFrames: Int, emittedStart: Int, shift: Float,
        plan: VitalityPlan?, range: PitchRangeMapper.Config?, driver: AdaptiveFrameDriver?, owner: Any, epoch: Long,
        tail: Float = 0f, energy: FloatArray? = null,
    ) {
        val n = min(frames, f0.size)
        System.arraycopy(f0, 0, clean, 0, n)
        if (range != null) PitchRangeMapper.apply(f0, n, range, shift) else driver?.applyPitch(f0)

        if (prevSeq != NO_SEQ && seq == prevSeq + 1 && owner === this.owner && epoch == prevEpoch && shiftFrames in 1 until n) {
            System.arraycopy(lift, shiftFrames, lift, 0, n - shiftFrames)
        } else {
            java.util.Arrays.fill(lift, 0f)
            rise = 0f
            weight = 0f
            tails.reset()
        }
        prevSeq = seq
        prevEpoch = epoch
        this.owner = owner

        val start = emittedStart.coerceIn(0, n)
        val end = min(n, start + shiftFrames)
        val ending = if (tail != 0f) energy else null
        if (ending != null) tails.read(ending, clean, start, end, n) else tails.reset()
        for (i in 0 until start) f0[i] = if (heard(clean[i])) raised(f0[i], lift[i], shift) else 0f
        var u = rise
        var w = weight
        for (i in start until n) {
            if (i == end) {
                rise = u
                weight = w
            }
            val f = clean[i]
            if (!heard(f)) {
                f0[i] = 0f
                lift[i] = 0f
                u = 0f
                w = 0f
                continue
            }
            val before = f0[i]
            val last = if (ending != null) tail * tails.amount[i] else 0f
            var aim = last
            if (plan != null) {
                val wide = plan.stretch(f) + last
                val kept = plan.fold(wide)
                aim = (kept - VitalityPlan.semitones(before) - shift).toFloat()
                if (i < end && kept != wide) gathered++
            }
            w += ((if (trust[i] == 1f) 1f else 0f) - w).coerceIn(-WEIGHT_STEP, WEIGHT_STEP)
            u += (w * aim - u).coerceIn(-MAX_STEP, MAX_STEP)
            val out = raised(before, u, shift)
            if (out > 0f && out.isFinite()) {
                f0[i] = out
                lift[i] = u
            } else {
                f0[i] = f
                lift[i] = 0f
                u = 0f
                w = 0f
                if (i < end) bypassed++
            }
        }
        if (end == n) {
            rise = u
            weight = w
        }
        settling = false
        for (i in min(shiftFrames, end) until end) if (lift[i] != 0f) {
            settling = true
            break
        }
    }

    /** 报告里的一句（报告生成时读）。 */
    fun describe(voice: RoleVoice?): String {
        val strength = voice?.params?.vitality ?: 0
        val plan = voice?.vitality
        val prosody = voice?.params?.prosody ?: Prosody.PLAIN
        val state = when {
            strength == 0 && prosody.plain -> "关"
            strength == 0 && !prosody.shapes -> "关（${VoicePro(prosody = prosody).say()}）"
            plan == null -> "$strength%（没有生效：${if (voice?.speakerHz == null) "没有声纹" else "移调没对准角色"}）"
            else -> String.format(java.util.Locale.US, "%d%%（起伏 ×%.2f · 中心 %.0f Hz）", strength, plan.gain, voice.speakerHz) +
                if (prosody.plain) "" else "（${VoicePro(prosody = prosody).say()}）"
        }
        return if (gathered == 0L && bypassed == 0L) state else "$state · 收拢 $gathered 帧 · 旁路 $bypassed 帧"
    }

    /** 非有限值比什么都是 false，一并当作清音。 */
    private fun heard(hz: Float): Boolean = hz >= F0Refiner.MIN_HZ && hz <= F0Refiner.MAX_HZ

    /** 抬 [by] 个半音，不越出 50–1100 Hz；本来就在外面的，不替它往回拉。[by] 是 0 就一位都不动。 */
    private fun raised(hz: Float, by: Float, shift: Float): Float {
        if (by == 0f) return hz
        val at = VitalityPlan.semitones(hz) + shift
        val to = (at + by).coerceIn(min(FLOOR, at), max(CEILING, at))
        return 2.0.pow((to - shift) / 12.0).toFloat()
    }

    companion object {
        private const val NO_SEQ = Long.MIN_VALUE

        /** 每帧（10 ms）差值最多动这么多半音。 */
        const val MAX_STEP = 0.5f

        /** 从不信到全信要 4 帧。 */
        const val WEIGHT_STEP = 0.25f
        private val FLOOR = 12.0 * log2(VitalityPlan.FLOOR_HZ.toDouble())
        private val CEILING = 12.0 * log2(VitalityPlan.CEILING_HZ.toDouble())
    }
}
