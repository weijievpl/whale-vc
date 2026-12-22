/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.soundboard

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.tanh

/** Shared post-sum soft limiter for every BGM/effect path. */
internal object BgmSoftLimiter {
    const val LIMIT = .95f
    fun limitInPlace(samples: FloatArray) = limitInPlace(samples, samples.size)
    fun limitInPlace(samples: FloatArray, length: Int) {
        val n = length.coerceIn(0, samples.size)
        for (i in 0 until n) samples[i] = (LIMIT * tanh(samples[i].toDouble() / LIMIT)).toFloat()
    }
}

enum class SoundboardMode { OVERLAY, DUCK }

/** Fixed-slot, allocation-free playback mixer. Control methods are invoked off rvc-playback. */
class SoundboardMixer(val slotCount: Int = 4, private val sampleRate: Int = 48_000) {
    private class Slot {
        @Volatile var pcm: FloatArray? = null
        @Volatile var mode: SoundboardMode = SoundboardMode.OVERLAY
        @Volatile var loop = false
        @Volatile var volume = 1f
        @Volatile var duckLevel = .1f
        @Volatile var playing = false
        @Volatile var stopping = false
        var playPos = 0
        var fadeInPos = 0
        var fadeOutPos = -1
    }
    private val slots: Array<Slot>
    @Volatile private var duckTarget = 1f
    @Volatile private var duckStart = 1f
    @Volatile private var duckFadePos = FADE_SAMPLES
    @Volatile private var duckLevelTarget = .1f

    init { require(slotCount in 1..16); require(sampleRate > 0); slots = Array(slotCount) { Slot() } }

    fun install(index: Int, pcm48kMono: FloatArray, volume: Float = 1f) {
        require(index in slots.indices)
        val slot = slots[index]
        stop(index)
        slot.pcm = pcm48kMono
        slot.volume = volume.coerceIn(0f, 2f)
    }

    fun play(index: Int, mode: SoundboardMode = SoundboardMode.OVERLAY, loop: Boolean = false, duckLevel: Float = .1f) {
        require(index in slots.indices)
        val slot = slots[index]
        val installed=slot.pcm
        if (installed == null || installed.isEmpty()) return
        slot.playPos = 0
        slot.fadeInPos = 0
        slot.fadeOutPos = -1
        slot.stopping = false
        slot.mode = mode
        slot.loop = loop
        slot.duckLevel = duckLevel.coerceIn(0f, 1f)
        slot.playing = true
        if (mode == SoundboardMode.DUCK) beginDuck(slot.duckLevel)
    }

    fun stop(index: Int) {
        if (index !in slots.indices) return
        val slot = slots[index]
        if (slot.playing) { slot.stopping = true; slot.fadeOutPos = 0 }
    }

    fun stopAll() { for (i in slots.indices) stop(i) }
    fun setVolume(index: Int, volume: Float) { if (index in slots.indices) slots[index].volume = volume.coerceIn(0f, 2f) }
    fun activeCount(): Int { var n = 0; for (slot in slots) if (slot.playing) n++; return n }
    /** 正在响的槽，按位表示；给界面低频轮询用，不发布状态。 */
    fun playingMask(): Int { var mask = 0; for (i in slots.indices) if (slots[i].playing) mask = mask or (1 shl i); return mask }
    /** 槽里那段 48 kHz 单声道样本（只读）：没开变声时本机试听直接用它，不再读一遍盘。 */
    fun clip(index: Int): FloatArray? = slots.getOrNull(index)?.pcm?.takeIf { it.isNotEmpty() }

    /** Sole-writer mixing hook. Does not allocate, perform IO, or publish state. */
    fun mixInPlace(playBuf: FloatArray, length: Int = playBuf.size) {
        val n = length.coerceIn(0, playBuf.size)
        for (i in 0 until n) {
            advanceDuck()
            var effect = 0f
            var hasDucking = false
            for (slot in slots) {
                if (!slot.playing) continue
                val pcm = slot.pcm ?: continue
                if (slot.mode == SoundboardMode.DUCK) hasDucking = true
                if (slot.playPos >= pcm.size) {
                    if (slot.loop && pcm.isNotEmpty()) slot.playPos %= pcm.size
                    else { slot.playing = false; slot.stopping = false; continue }
                }
                val fadeIn = if (slot.fadeInPos < FADE_SAMPLES) {
                    val f = slot.fadeInPos.toFloat() / FADE_SAMPLES
                    slot.fadeInPos++
                    .5f - .5f * cos(PI * f).toFloat()
                } else 1f
                var fadeOut = 1f
                if (slot.stopping) {
                    val p = slot.fadeOutPos
                    fadeOut = .5f + .5f * cos(PI * (p.toFloat() / FADE_SAMPLES)).toFloat()
                    slot.fadeOutPos = p + 1
                    if (slot.fadeOutPos >= FADE_SAMPLES) { slot.playing = false; slot.stopping = false; fadeOut = 0f }
                }
                effect += pcm[slot.playPos++] * slot.volume * fadeIn * fadeOut
            }
            val voice = if (hasDucking || duckFadePos < FADE_SAMPLES) playBuf[i] * duckGainAtCurrent() else playBuf[i]
            playBuf[i] = voice + effect
        }
        var activeDuck = false
        for (slot in slots) if (slot.playing && slot.mode == SoundboardMode.DUCK) { activeDuck = true; break }
        if (!activeDuck && duckTarget != 1f) beginDuck(1f)
    }

    private fun beginDuck(target: Float) {
        duckStart = duckGainAtCurrent()
        duckLevelTarget = target
        duckTarget = target
        duckFadePos = 0
    }
    private fun advanceDuck() { if (duckFadePos < FADE_SAMPLES) duckFadePos++ }
    private fun duckGainAtCurrent(): Float {
        if (duckFadePos >= FADE_SAMPLES) return duckTarget
        val f = duckFadePos.toFloat() / FADE_SAMPLES
        val w = .5f + .5f * cos(PI * f).toFloat()
        return duckLevelTarget + (duckStart - duckLevelTarget) * w
    }

    companion object { const val FADE_SAMPLES = 960 }
}
