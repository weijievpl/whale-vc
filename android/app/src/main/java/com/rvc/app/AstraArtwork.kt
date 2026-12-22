/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.res.Resources
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * T-119（插画出自 Astra 的 T-112 提案）：11 张原创透明 WebP。
 * 只用于没有封面的音色、机架场景与变声工坊，绝不写进用户的模型目录。[glass] 是底板配色的序号。
 */
internal enum class AstraArt(val image: Int, val glass: Int) {
    Whale(R.drawable.whale_astra_whale, 0),
    Jelly(R.drawable.whale_astra_jelly, 1),
    Shell(R.drawable.whale_astra_shell, 2),
    Star(R.drawable.whale_astra_star, 3),
    Ray(R.drawable.whale_astra_ray, 4),
    Turtle(R.drawable.whale_astra_turtle, 5),
    Note(R.drawable.whale_astra_note, 5),
    Planet(R.drawable.whale_astra_planet, 1),
    Mic(R.drawable.whale_astra_mic, 2),
    Game(R.drawable.whale_astra_game, 0),
    Tape(R.drawable.whale_astra_tape, 0);

    companion object {
        private val marine = listOf(Whale, Jelly, Shell, Star, Ray, Turtle)

        /** 同一个音色在总线、速切栏、模型库和迷你条里永远是同一只；还没选音色时是鲸鱼。 */
        fun forVoice(name: String): AstraArt {
            // 有的页面传原始文件名、有的传整理过的显示名，先统一再取，免得同一音色两张图。
            val shown = voiceDisplayName(name)
            return if (shown.isBlank() || shown == "?") Whale else marine[shown.hashCode().mod(marine.size)]
        }
    }
}

/**
 * 插画的内存缓存：最多留 4 MB 像素（11 张全部解开约 9.3 MB），冷解码排队在后台线程做。
 * 淘汰只放掉引用、不 recycle：Compose 可能还在画它。
 */
private object ArtworkCache {
    private const val MAX_BYTES = 4 * 1024 * 1024

    private val images = object : LruCache<Int, ImageBitmap>(MAX_BYTES) {
        override fun sizeOf(key: Int, value: ImageBitmap): Int = value.width * value.height * 4
    }

    private val decoder = Dispatchers.IO.limitedParallelism(1)

    fun peek(id: Int): ImageBitmap? = images.get(id)

    suspend fun load(resources: Resources, id: Int): ImageBitmap? = withContext(decoder) {
        peek(id) ?: BitmapFactory.decodeResource(resources, id)?.asImageBitmap()?.also {
            it.prepareToDraw()
            images.put(id, it)
        }
    }
}

/**
 * 一张插画。[plate] = true 时带琉璃底板（封面、场景卡），false 时直接浮在卡片上（总线主卡）。
 * 纯装饰，不占读屏焦点；圆角与裁剪由调用方决定。
 */
@Composable
internal fun AstraArtwork(art: AstraArt, modifier: Modifier, plate: Boolean = true) {
    val resources = LocalContext.current.resources
    key(art) {
        val bitmap by produceState(ArtworkCache.peek(art.image)) {
            if (value == null) value = ArtworkCache.load(resources, art.image)
        }
        Box(modifier.artworkStage(art, plate)) {
            bitmap?.let {
                Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
        }
    }
}

/** 封面还没解码好时的占位：只有底板，不先闪一只鲸鱼再换成照片。 */
@Composable
internal fun ArtworkPlate(name: String, modifier: Modifier) {
    Spacer(modifier.artworkStage(AstraArt.forVoice(name), plate = true))
}

/** 底板渐变、两圈轨道光与脚下的投影。画笔只在尺寸或主题变化时重建，静止时没有逐帧开销。 */
private fun Modifier.artworkStage(art: AstraArt, plate: Boolean): Modifier = (if (plate) clipToBounds() else this).drawWithCache {
    val w = size.width
    val h = size.height
    val (from, to) = GlassPalette.sculptureColors(art.glass)
    val ground = Brush.linearGradient(listOf(from, to), end = Offset(.84f * w, h))
    val edge = GlassPalette.artEdge()
    val stroke = Stroke(width = .8.dp.toPx())
    val shadow = GlassPalette.artShadow()
    val pool = Brush.radialGradient(listOf(shadow, shadow.copy(alpha = 0f)), Offset(.50f * w, .81f * h), (.36f * w).coerceAtLeast(1f))
    val sparkles = w >= 70.dp.toPx()
    onDrawBehind {
        if (plate) drawRect(ground)
        rotate(-21f) {
            drawOval(edge, Offset(-.04f * w, .24f * h), Size(1.08f * w, .52f * h), style = stroke)
            if (plate) {
                drawOval(edge.copy(alpha = edge.alpha * .68f), Offset(-.20f * w, .14f * h), Size(1.40f * w, .72f * h), style = stroke)
            }
        }
        if (sparkles) {
            drawCircle(edge, 2.dp.toPx(), Offset(w * .86f, h * .21f))
            drawCircle(edge, 1.dp.toPx(), Offset(w * .12f, h * .63f))
        }
        drawOval(pool, Offset(w * .13f, h * .73f), Size(w * .74f, h * .16f))
    }
}

/** 总线页头的鲸尾标志，配色与桌面图标同一组蓝，不随强调色变化。名字由旁边的标题说明，这里不重复朗读。 */
@Composable
internal fun WhaleTailMark(modifier: Modifier = Modifier) {
    Spacer(modifier.size(32.dp).drawWithCache {
        val unit = size.minDimension / 40f
        val fin = Path().apply {
            moveTo(unit, 9 * unit)
            cubicTo(10 * unit, 9 * unit, 17 * unit, 12 * unit, 20 * unit, 21 * unit)
            cubicTo(22 * unit, 13 * unit, 27 * unit, 7 * unit, 39 * unit, 5 * unit)
            cubicTo(38 * unit, 16 * unit, 33 * unit, 23 * unit, 25 * unit, 24 * unit)
            cubicTo(19 * unit, 25 * unit, 16 * unit, 34 * unit, 8 * unit, 34 * unit)
            cubicTo(14 * unit, 29 * unit, 15 * unit, 25.5f * unit, 14 * unit, 24 * unit)
            cubicTo(7 * unit, 23 * unit, 2 * unit, 18 * unit, unit, 9 * unit)
            close()
        }
        val crest = Path().apply {
            moveTo(20 * unit, 21 * unit)
            cubicTo(22 * unit, 13 * unit, 27 * unit, 7 * unit, 39 * unit, 5 * unit)
            cubicTo(37 * unit, 14.5f * unit, 29 * unit, 19 * unit, 20 * unit, 21 * unit)
            close()
        }
        val blue = GlassPalette.brandBlue()
        val teal = GlassPalette.brandTeal()
        onDrawBehind {
            drawPath(fin, blue)
            drawPath(crest, teal)
            drawCircle(blue, 3 * unit, Offset(17.5f * unit, 8 * unit))
            drawCircle(teal, 1.6f * unit, Offset(23.8f * unit, 3.6f * unit))
        }
    })
}
