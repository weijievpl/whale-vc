/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.rvc.app.ui.design.WhaleDynamicPalettePolicy
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 背景照片里最暗和最亮的两种颜色（不透明 ARGB）。照片磨柔以后再取，一两个噪点不算。 */
internal data class PhotoTones(val darkest: Int, val lightest: Int)

/** 铺在页面底下的照片。 */
internal class ThemePhoto(val image: ImageBitmap, val tones: PhotoTones)

/**
 * 背景照片的处理（纯 JVM，可单测）。
 *
 * 液态玻璃的轻磨砂：照片在后台磨柔一次，存成一张小图铺满全屏，卡片只是盖在上面的一层半透明雾。
 * 滚动时没有任何模糊要算，每帧只多一次贴图，小图也只占两百多 KB。
 */
internal object BackdropPolicy {
    /** 磨柔后的短边像素。全屏宽约 400dp，一个像素合 2.5dp。 */
    const val SOFT_SIDE_PX = 160

    /** 每个点取左右（上下）各这么多个点的平均，来回 [PASSES] 遍：看上去约等于 8dp 的柔焦。 */
    const val RADIUS = 2
    const val PASSES = 2

    private const val SHARP_SIDE_PX = 1600
    private const val OPAQUE = 0xFF shl 24

    /** 缩小到短边 [SOFT_SIDE_PX]，本来就小的不放大。 */
    fun softSize(width: Int, height: Int): Pair<Int, Int> {
        val scale = minOf(1.0, SOFT_SIDE_PX / minOf(width, height).coerceAtLeast(1).toDouble())
        return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
    }

    /** 不磨柔的皮肤用原图，长边不超过 [SHARP_SIDE_PX]：缩到几分之一，只能是 2 的几次方。 */
    fun sharpSample(width: Int, height: Int): Int {
        var sample = 1
        while (maxOf(width, height) / sample > SHARP_SIDE_PX) sample *= 2
        return sample
    }

    /** 磨柔一张 [width]×[height] 的图。先横后竖各取一次平均，走 [passes] 遍；原数组不动。 */
    fun soften(pixels: IntArray, width: Int, height: Int, radius: Int = RADIUS, passes: Int = PASSES): IntArray {
        require(pixels.size == width * height) { "${pixels.size} != $width x $height" }
        var from = pixels.copyOf()
        var to = IntArray(pixels.size)
        repeat(passes * 2) { turn ->
            if (turn % 2 == 0) average(from, to, length = width, step = 1, lines = height, gap = width, radius)
            else average(from, to, length = height, step = width, lines = width, gap = 1, radius)
            from = to.also { to = from }
        }
        return from
    }

    /** 沿一个方向取平均：[lines] 条线，每条 [length] 个点。点与点隔 [step]，线与线隔 [gap]；出了边的拿最边上那个点补。 */
    private fun average(from: IntArray, to: IntArray, length: Int, step: Int, lines: Int, gap: Int, radius: Int) {
        val window = radius * 2 + 1
        for (line in 0 until lines) {
            val start = line * gap
            var red = 0
            var green = 0
            var blue = 0
            for (i in -radius..radius) {
                val pixel = from[start + i.coerceIn(0, length - 1) * step]
                red += pixel shr 16 and 0xFF
                green += pixel shr 8 and 0xFF
                blue += pixel and 0xFF
            }
            for (i in 0 until length) {
                val half = window / 2
                to[start + i * step] = OPAQUE or ((red + half) / window shl 16) or ((green + half) / window shl 8) or (blue + half) / window
                val gone = from[start + (i - radius).coerceIn(0, length - 1) * step]
                val next = from[start + (i + radius + 1).coerceIn(0, length - 1) * step]
                red += (next shr 16 and 0xFF) - (gone shr 16 and 0xFF)
                green += (next shr 8 and 0xFF) - (gone shr 8 and 0xFF)
                blue += (next and 0xFF) - (gone and 0xFF)
            }
        }
    }

    /** 一张图里最暗和最亮的颜色。 */
    fun tones(pixels: IntArray): PhotoTones {
        fun light(pixel: Int) = (pixel shr 16 and 0xFF) * 2126 + (pixel shr 8 and 0xFF) * 7152 + (pixel and 0xFF) * 722
        var darkest = pixels.first()
        var lightest = darkest
        for (pixel in pixels) {
            if (light(pixel) < light(darkest)) darkest = pixel
            if (light(pixel) > light(lightest)) lightest = pixel
        }
        return PhotoTones(darkest or OPAQUE, lightest or OPAQUE)
    }

    /**
     * 照片至少要向页面底色 [page] 淡去多少，正文色 [ink] 直接写在它最暗、最亮的地方才都有 4.5:1（按 1% 往上取）。
     * 深浅合适的照片是 0，一点都不用淡。
     */
    fun veilFloor(ink: Int, page: Int, tones: PhotoTones): Float =
        ((0..100).firstOrNull { percent ->
            listOf(tones.darkest, tones.lightest).all { back ->
                WhaleDynamicPalettePolicy.contrastRatio(ink, WhaleDynamicPalettePolicy.blendArgb(back, page, percent / 100f)) >= READS
            }
        } ?: 100) / 100f

    /** 比 4.5 多留一点：盖上去时每一层都要取整。 */
    private const val READS = WhaleDynamicPalettePolicy.TEXT_CONTRAST + .05

    /** 读出背景照片，[soft] 时是磨柔过的小图。没有照片、读不出来都是 null。 */
    suspend fun load(file: File?, soft: Boolean): ThemePhoto? = withContext(Dispatchers.IO) {
        if (file == null) return@withContext null
        runCatching {
            val rough = RoleAvatar.decodeScaled(file, SOFT_SIDE_PX) ?: return@runCatching null
            val (width, height) = softSize(rough.width, rough.height)
            val small = Bitmap.createScaledBitmap(rough, width, height, true)
            val pixels = IntArray(width * height)
            small.getPixels(pixels, 0, width, 0, 0, width, height)
            if (small !== rough) small.recycle()
            rough.recycle()
            val softened = soften(pixels, width, height)
            val image = if (soft) Bitmap.createBitmap(softened, width, height, Bitmap.Config.ARGB_8888) else sharp(file)
            image?.let { ThemePhoto(it.asImageBitmap(), tones(softened)) }
        }.getOrNull()
    }

    private fun sharp(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sharpSample(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.RGB_565
        })
    }
}
