/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.graphics.Bitmap
import androidx.compose.ui.graphics.toArgb
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.pow

/**
 * T-239：调出来的音色的默认头像：选了哪几个颜色、各占多少，就晕染成什么样。自己算出来的渐变，不是画。
 * 每个颜色从它在轮盘上的位置晕开，占得多的盖得大。
 */
internal object BlendCover {
    /** [side] 见方的一张图，每个像素是 ARGB。在线性光里混色，中间不会发灰。 */
    fun pixels(side: Int, shares: List<Double>, colours: List<Int>): IntArray {
        require(side > 0 && shares.size == colours.size && shares.isNotEmpty())
        val rim = BlendWheel.rim(shares.size)
        val light = colours.map { c -> doubleArrayOf(linear(c shr 16 and 0xff), linear(c shr 8 and 0xff), linear(c and 0xff)) }
        return IntArray(side * side) { at ->
            val x = (at % side + 0.5) / side * 2 - 1
            val y = (at / side + 0.5) / side * 2 - 1
            var sum = 0.0
            var red = 0.0
            var green = 0.0
            var blue = 0.0
            for (i in rim.indices) {
                val dx = x - rim[i].x
                val dy = y - rim[i].y
                val weight = shares[i] / (dx * dx + dy * dy + SOFT).pow(1.5)
                sum += weight
                red += weight * light[i][0]
                green += weight * light[i][1]
                blue += weight * light[i][2]
            }
            (0xff shl 24) or (shown(red / sum) shl 16) or (shown(green / sum) shl 8) or shown(blue / sum)
        }
    }

    /** 按份额把几个颜色混成一个。 */
    fun mixed(shares: List<Double>, colours: List<Int>): Int {
        var argb = 0xff shl 24
        for (shift in SHIFTS) {
            var light = 0.0
            for (i in shares.indices) light += shares[i] * linear(colours[i] shr shift and 0xff)
            argb = argb or (shown(light) shl shift)
        }
        return argb
    }

    /** 画好、压成 WebP，放进 [dir]。 */
    fun paint(dir: File, shares: List<Double>) {
        val side = CustomCoverPolicy.MAX_PX
        val picture = Bitmap.createBitmap(pixels(side, shares, shares.indices.map { GlassPalette.blendCover(it).toArgb() }), side, side, Bitmap.Config.ARGB_8888)
        try {
            val out = ByteArrayOutputStream()
            check(picture.compress(Bitmap.CompressFormat.WEBP_LOSSY, CustomCoverPolicy.QUALITIES.first(), out) && out.size() in 1..CustomCoverPolicy.MAX_BYTES) { "头像没能压好" }
            File(dir, CustomCoverPolicy.FILE_NAME).writeBytes(out.toByteArray())
        } finally {
            picture.recycle()
        }
    }

    private fun linear(channel: Int): Double = (channel / 255.0).pow(GAMMA)
    private fun shown(light: Double): Int = Math.round(light.coerceIn(0.0, 1.0).pow(1 / GAMMA) * 255).toInt()

    private val SHIFTS = intArrayOf(16, 8, 0)
    private const val GAMMA = 2.2
    private const val SOFT = 0.12
}
