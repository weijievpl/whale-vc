/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.delay

/**
 * 声纹线的形状（纯 JVM，可单测）。
 *
 * 静止时的线由名字算出来：同一个音色在哪一页都是同一条，不同的音色不一样，好认。它是记号，不是测出来的声音；
 * 一开始放，线就换成真的：试听按播放进度走，实时变声画的是最近几秒真实的输出电平。
 */
internal object VoiceWave {
    /** 一根竖线连同它右边的空。 */
    const val STEP_DP = 4.5f
    const val BAR_DP = 2f
    const val LOWEST = .10f

    /** [count] 根竖线的高度（[LOWEST]..1）。只看显示名，下划线还是空格都算同一个音色。 */
    fun bars(name: String, count: Int): FloatArray {
        val seed = mix(voiceDisplayName(name).hashCode())
        // 两三个「字」的起伏，叠一点每根自己的高低，看着像一句话。
        val words = 2f + unit(seed, 1) * 2f
        val phase = unit(seed, 2)
        val lean = .6f + unit(seed, 3) * .8f
        return FloatArray(count.coerceAtLeast(0)) { i ->
            val at = if (count <= 1) .5f else i / (count - 1f)
            val phrase = abs(sin((at * words + phase) * PI.toFloat()))
            val edge = sin(PI.toFloat() * (.06f + .88f * at))
            val own = .45f + .55f * unit(seed, 16 + (at * GRAIN).toInt())
            (LOWEST + (1f - LOWEST) * phrase * edge * own * lean).coerceIn(LOWEST, 1f)
        }
    }

    fun countFor(widthDp: Float): Int = (widthDp / STEP_DP).toInt().coerceIn(1, MAX_BARS)

    /** 播放到 [percent]（0..100）时，前多少根算放过了。 */
    fun played(percent: Int, count: Int): Int = (count * percent.coerceIn(0, 100) + 50) / 100

    const val MAX_BARS = 96
    private const val GRAIN = 97

    private fun mix(h: Int): Int {
        var x = h * -1_640_531_527
        x = (x xor (x ushr 15)) * -2_048_144_777
        return x xor (x ushr 13)
    }

    private fun unit(seed: Int, salt: Int): Float = (mix(seed + salt * 7919) ushr 8) / 16_777_216f
}

/** 声纹线此刻画什么。 */
internal sealed interface VoiceMotion {
    /** 没在放：画名字算出来的那条。 */
    data object Rest : VoiceMotion

    /** 正在放一段录音：放过的部分换成主色。 */
    class Clip(val progress: () -> Float) : VoiceMotion

    /** 正在用这个音色实时变声：画真实的输出电平。 */
    data object Live : VoiceMotion
}

/** 播放进度多久取一次：一段试听十秒上下，走一格 1% 大约要一百毫秒。 */
private const val CLIP_POLL_MS = 50L

/**
 * 卡片上的声纹线。放着的时候每秒取二十次，只重画这一条，卡片不重组；界面看不见时帧时钟是停的，这里也跟着停。
 * 纯装饰，不占读屏焦点：在放还是没在放，播放键会说。
 */
@Composable
internal fun VoiceLine(name: String, motion: VoiceMotion, modifier: Modifier) {
    val tick = remember(motion) { mutableIntStateOf(0) }
    val history = remember(motion) { if (motion is VoiceMotion.Live) LiveLevelHistory(VoiceWave.MAX_BARS) else null }
    val calm = LocalGlassReduceMotion.current
    if (motion !is VoiceMotion.Rest) LaunchedEffect(motion, calm) {
        val every = if (calm) LiveLevelHistory.REDUCED_MOTION_INTERVAL_MS else LiveLevelHistory.SAMPLE_INTERVAL_MS
        while (true) {
            withFrameNanos { }
            when (motion) {
                is VoiceMotion.Clip -> tick.intValue = (motion.progress() * 100f).toInt()
                else -> {
                    history?.push(0f, AppAudioPreview.outputLevel)
                    tick.intValue++
                }
            }
            delay(if (motion is VoiceMotion.Clip) CLIP_POLL_MS else every)
        }
    }
    // 动着的时候自成一层，只重录自己，不带着整张卡一起重录。
    val layer = if (motion is VoiceMotion.Rest) modifier else modifier.isolateRedraw()
    Spacer(layer.drawCached(LineLook(name, GlassPalette.voiceLineRest(), GlassPalette.voiceLineLive(), tick, history), LineDraw))
}

private data class LineLook(val name: String, val rest: Color, val live: Color, val tick: IntState, val history: LiveLevelHistory?)

private val LineDraw: CacheDrawScope.(LineLook) -> DrawResult = { look ->
    val count = VoiceWave.countFor(size.width / density)
    val bars = VoiceWave.bars(look.name, count)
    val width = VoiceWave.BAR_DP.dp.toPx()
    onDrawBehind {
        val now = look.tick.intValue
        val history = look.history
        if (history != null) {
            // 最新的在最右边，一格一格往左走。
            val skip = history.points - count
            for (i in 0 until count) bar(i, count, LiveLevelHistory.meterLevel(history.outputAt(skip + i)).coerceAtLeast(VoiceWave.LOWEST), width, look.live)
        } else {
            val played = VoiceWave.played(now, count)
            for (i in 0 until count) bar(i, count, bars[i], width, if (i < played) look.live else look.rest)
        }
    }
}

/** 第 [i] 根：竖直居中、两头圆，左右铺满整条。 */
private fun DrawScope.bar(i: Int, count: Int, level: Float, width: Float, ink: Color) {
    val x = if (count <= 1) size.width / 2f else width / 2f + (size.width - width) * i / (count - 1f)
    val half = ((size.height - width) * level / 2f).coerceAtLeast(0f)
    drawLine(ink, Offset(x, size.height / 2f - half), Offset(x, size.height / 2f + half), width, cap = StrokeCap.Round)
}

/**
 * 音色的小记号：一块素底上几根声纹，和卡片上那条是同一个算法。用在头像大小的地方。
 * 名字旁边都写着，这里不重复朗读。
 */
@Composable
internal fun VoiceMark(name: String, modifier: Modifier, shape: Shape) {
    Spacer(modifier.clip(shape).background(GlassPalette.voiceMarkBg()).drawCached(MarkLook(name, GlassPalette.voiceMarkInk()), MarkDraw))
}

private data class MarkLook(val name: String, val ink: Color)

private val MarkDraw: CacheDrawScope.(MarkLook) -> DrawResult = { look ->
    val side = size.minDimension
    // 24dp 的胶囊里放 4 根，首页的大图放 13 根：再多就糊成一片。
    val count = (side / density / 8f).toInt().coerceIn(4, 13)
    val bars = VoiceWave.bars(look.name, count)
    val step = side * .56f / (count - 1)
    val width = step * .42f
    onDrawBehind {
        val left = (size.width - step * (count - 1)) / 2f
        for (i in 0 until count) {
            val half = side * .24f * bars[i].coerceAtLeast(.2f)
            val x = left + step * i
            drawLine(look.ink, Offset(x, size.height / 2f - half), Offset(x, size.height / 2f + half), width, cap = StrokeCap.Round)
        }
    }
}
