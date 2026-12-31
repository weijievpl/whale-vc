/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.fitting

import com.rvc.app.ModelPreset
import com.rvc.app.VoiceAutoCalibrator
import com.rvc.app.audio.VoiceCalibrationLevel
import com.rvc.app.audio.WaveformRing
import com.rvc.app.nativeengine.LiveVoiceParams
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 一套穿法：哪个音色、怎么调。数值都落在滑杆的刻度上，调回原样就还是同一套，算过的不用再算。 */
internal data class Look(
    val voice: String,
    val pitch: Int,
    val formant: Float,
    val index: Float,
    val protect: Float,
    val rms: Float,
    /** T-217：这个音色存着的语调活力和共振峰补偿方式。试衣间里不调它们，但要照着算，听到的才和开了变声一样。 */
    val vitality: Int = 0,
    val formantExact: Boolean = false,
) {
    fun params(): LiveVoiceParams = LiveVoiceParams.clamped(pitch.toFloat(), index, rms, protect, formant, vitality, formantExact)

    /** 同一个音色换个调法。 */
    fun adjusted(pitch: Int = this.pitch, formant: Float = this.formant, index: Float = this.index): Look =
        of(voice, pitch, formant, index, protect, rms, vitality, formantExact)

    companion object {
        fun of(voice: String, pitch: Int, formant: Float, index: Float, protect: Float, rms: Float, vitality: Int = 0, formantExact: Boolean = false): Look =
            Look(voice, pitch, step(formant, 100), step(index, 100), step(protect, 100), step(rms, 100), vitality, formantExact)

        private fun step(value: Float, perUnit: Int): Float = (value * perUnit).roundToInt() / perUnit.toFloat()
    }
}

/** 录好的一段：[raw] 是原声，[clean] 收拾干净拿去变声。两份一样长，逐点对齐。 */
internal class Take(val raw: FloatArray, val clean: FloatArray) {
    val seconds: Float get() = raw.size / FittingPolicy.RATE.toFloat()
}

/** 说得清原因的失败，[message] 直接给用户看。 */
internal class FittingError(message: String) : Exception(message)

/** 试衣间的规矩（纯 JVM）：录多长、截哪一段、从哪个调起步。 */
internal object FittingPolicy {
    const val RATE = 48_000
    const val MIN_SECONDS = 3
    const val MAX_SECONDS = 8

    const val TOO_QUIET = "没听到说话声。手机拿近一点，再录一次"
    const val TOO_SHORT = "话太少了，多说两句，再录一次"

    private const val FRAME = RATE / 50
    /** 说话的响度取最响的那一成，偶尔碰一下手机不会把它顶高。 */
    private const val LOUD_SHARE = 0.9f
    private const val QUIET_DB = -50f
    private const val SPEECH_RANGE_DB = 30f
    private const val MIN_SPEECH_FRAMES = 50
    private const val PAD_BEFORE = RATE * 15 / 100
    private const val PAD_AFTER = RATE * 30 / 100
    private const val EDGE = RATE / 200

    private const val MIN_VOICED_FRAMES = 30
    private const val LEVELS = MAX_SECONDS * 1_000 / VoiceCalibrationLevel.CHUNK_MS

    /** 掐头去尾，只留说话的那一截，换音色时一点就能听到人声。没怎么说话就说明原因。 */
    fun trim(raw: FloatArray, clean: FloatArray): Take {
        require(raw.size == clean.size)
        val levels = FloatArray(clean.size / FRAME) { decibels(rms(clean, it * FRAME, FRAME)) }
        val loud = levels.sorted().getOrElse((levels.size * LOUD_SHARE).toInt()) { Float.NEGATIVE_INFINITY }
        if (loud < QUIET_DB) throw FittingError(TOO_QUIET)
        val spoken = levels.indices.filter { levels[it] > loud - SPEECH_RANGE_DB }
        if (spoken.size < MIN_SPEECH_FRAMES) throw FittingError(TOO_SHORT)
        val from = max(0, spoken.first() * FRAME - PAD_BEFORE)
        val to = min(clean.size, (spoken.last() + 1) * FRAME + PAD_AFTER)
        return Take(cut(raw, from, to), cut(clean, from, to))
    }

    /** 切口各淡 5 毫秒，不然会听到一声咔哒。 */
    private fun cut(pcm: FloatArray, from: Int, to: Int): FloatArray = pcm.copyOfRange(from, to).also {
        for (i in 0 until EDGE) {
            val gain = i / EDGE.toFloat()
            it[i] *= gain
            it[it.size - 1 - i] *= gain
        }
    }

    /** 画成 [count] 根柱子，高矮按响度，和录音时的波形同一把尺子。 */
    fun bars(pcm: FloatArray, count: Int): FloatArray = FloatArray(count) {
        val from = (pcm.size.toLong() * it / count).toInt()
        val to = (pcm.size.toLong() * (it + 1) / count).toInt()
        VoiceCalibrationLevel.barFraction(rms(pcm, from, to - from))
    }

    /** 录音时第 [slot] 根柱子多高：[count] 根正好铺满最长时长，听到第 [heard] 格就长到哪儿，后面的是 0。 */
    fun liveBar(ring: WaveformRing, heard: Int, slot: Int, count: Int): Float {
        val from = slot * LEVELS / count
        val to = min(heard, (slot + 1) * LEVELS / count)
        if (from >= to) return 0f
        var sum = 0f
        for (i in from until to) {
            val level = ring.at(i)
            sum += level * level
        }
        return VoiceCalibrationLevel.barFraction(sqrt(sum / (to - from)))
    }

    /** 这段话大概多高（赫兹），听不出来返回 null。只给移调定个起点，差一个半音以内就够用。 */
    fun pitchOf(pcm16k: FloatArray): Float? {
        val voiced = VoiceAutoCalibrator.estimateF0Frames(pcm16k).filter { it in 50f..600f }
        if (voiced.size < MIN_VOICED_FRAMES) return null
        val middle = VoiceAutoCalibrator.robustMedian(voiced)
        return VoiceAutoCalibrator.robustMedian(voiced.map { VoiceAutoCalibrator.foldTowards(it, middle) })
    }

    /**
     * 从哪个调起步。自己调过的最大；没标定过声纹时拿这段录音来算。
     * 换走一个音色时会把它当时的参数一起存下，存着的和默认值一样、又没有亲手选过（[picked]），就不算调过。
     */
    fun startingPitch(saved: Int?, picked: Boolean, preset: ModelPreset, byProfile: Int?, byTake: Int?): Int =
        saved?.takeIf { picked || it != preset.key } ?: preset.key.takeIf { preset.source == "user" } ?: byProfile ?: byTake ?: preset.key

    private fun rms(pcm: FloatArray, from: Int, count: Int): Float {
        if (count <= 0) return 0f
        var sum = 0.0
        for (i in from until from + count) sum += pcm[i].toDouble() * pcm[i]
        return sqrt(sum / count).toFloat()
    }

    private fun decibels(rms: Float): Float = 20f * log10(max(rms, 1e-7f))
}

/** 边算边播什么时候可以开口：照眼下的速度，后面每一块都要赶在播到它之前算完。 */
internal class HeadStart(private val total: Int) {
    private var firstReady = 0
    private var firstAt = 0L
    private var lastReady = 0

    /** 每算好一块调用一次；[ready] 是一共算好了多少样本。 */
    fun enough(ready: Int, nowMs: Long): Boolean {
        if (ready >= total) return true
        val block = ready - lastReady
        lastReady = ready
        if (firstReady == 0) {
            firstReady = ready
            firstAt = nowMs
            return false
        }
        // 算出一个样本的工夫，喇叭要播掉几个样本。
        val eaten = max(1L, nowMs - firstAt) * (FittingPolicy.RATE / 1_000f) / (ready - firstReady) * MARGIN
        // 声音是一块一块到的：等下一块时只有手里这些可播，等最后一块时只有它前面那些可播。
        return ready >= max(MIN_LEAD, block * eaten) && (total - ready) * eaten <= total - block
    }

    private companion object {
        /** 后面可能算得比开头慢，多留三成五。 */
        const val MARGIN = 1.35f
        const val MIN_LEAD = FittingPolicy.RATE * 0.35f
    }
}

/** 最近算好的几套成品，来回对比时一点就响。只在一条线程上用。 */
internal class Wardrobe(private val capacity: Int = 12) {
    private val worn = object : LinkedHashMap<Look, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Look, FloatArray>): Boolean = size > capacity
    }

    operator fun get(look: Look): FloatArray? = worn[look]

    operator fun set(look: Look, sound: FloatArray) {
        worn[look] = sound
    }

    fun clear() = worn.clear()
}
