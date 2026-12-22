/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.res.Resources
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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

/** T-112 原画。只给无封面音色、场景和工坊使用，绝不写进模型目录。 */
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

        fun forVoice(name: String): AstraArt {
            // The mini bar uses a display name, while the bus receives the original model name.
            val key = name.replace('_', ' ').trim()
            return if (key.isEmpty() || key == "?") Whale
                else marine[(key.hashCode() and Int.MAX_VALUE) % marine.size]
        }
    }
}

/** App resources only. Limit retained pixels, serialize cold decodes off the main thread.
 * Eviction releases the cache reference, never recycle an image still being drawn by Compose. */
private object SculptureCache {
    private val cache = object : LruCache<Int, ImageBitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: ImageBitmap): Int = value.width * value.height * 4
    }

    private val decoder = Dispatchers.IO.limitedParallelism(1)

    fun peek(id: Int) = cache.get(id)

    suspend fun read(resources: Resources, id: Int): ImageBitmap? = withContext(decoder) {
        peek(id) ?: BitmapFactory.decodeResource(resources, id)?.asImageBitmap()?.also { cache.put(id, it) }
    }
}

@Composable
internal fun AstraArtwork(art: AstraArt, modifier: Modifier, plate: Boolean = true) {
    val resources = LocalContext.current.resources
    key(art) {
        val bitmap by produceState(SculptureCache.peek(art.image)) {
            if (value == null) value = SculptureCache.read(resources, art.image)
        }
        Box(modifier.sculpturePlate(art, plate)) {
            bitmap?.let {
                Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
        }
    }
}

/** The orbits and body of light are clipped locally. Only the image changes on decode. */
private fun Modifier.sculpturePlate(art: AstraArt, plate: Boolean) = clip(WhaleRadius.Small).drawWithCache {
    val w = size.width
    val h = size.height
    val (a, b) = GlassPalette.sculptureColors(art.glass)
    val ground = Brush.linearGradient(listOf(a, b), end = Offset(.84f * w, h))
    val edge = GlassPalette.GlassEdge
    val stroke = Stroke(width = .8.dp.toPx())
    val shadow = GlassPalette.ArtShadow
    val foot = Offset(.50f * w, .81f * h)
    val pool = Brush.radialGradient(listOf(shadow, shadow.copy(alpha = 0f)), foot, (.36f * w).coerceAtLeast(1f))
    onDrawBehind {
        if (plate) drawRect(ground)
        rotate(-21f) {
            drawOval(edge, Offset(-.10f * w, .22f * h), Size(1.20f * w, .56f * h), style = stroke)
            drawOval(edge.copy(alpha = edge.alpha * .68f), Offset(-.20f * w, .14f * h),
                Size(1.40f * w, .72f * h), style = stroke)
        }
        if (w >= 70.dp.toPx()) {
            drawCircle(edge, 2.dp.toPx(), Offset(w * .86f, h * .21f))
            drawCircle(edge, 1.dp.toPx(), Offset(w * .12f, h * .63f))
        }
        drawOval(pool, Offset(w * .13f, h * .73f), Size(w * .74f, h * .16f))
    }
}

/** One bounded hero, with the brightest colors confined to the illustration side. */
internal fun Modifier.astraHero(): Modifier {
    val shape = RoundedCornerShape(GlassPalette.heroRadius().dp)
    val base = GlassPalette.HeroBase
    val lake = GlassPalette.HeroLake
    val arc = GlassPalette.HeroArc
    return clip(shape)
        .background(Brush.verticalGradient(listOf(base, GlassPalette.Surface)))
        .drawWithCache {
            val point = Offset(size.width, 0f)
            val prism = Brush.radialGradient(listOf(arc, lake, lake.copy(alpha = 0f)), point,
                (size.width * .64f).coerceAtLeast(1f))
            onDrawBehind { drawRect(prism) }
        }
        .border(1.dp, Brush.linearGradient(listOf(GlassPalette.GlassEdge, GlassPalette.LineStrong)), shape)
}

/** The mark uses the same 40-unit drawing as the prototype. The adjacent title names it. */
@Composable
internal fun WhaleTailMark() {
    Box(Modifier.size(32.dp).drawWithCache {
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
        val blue = GlassPalette.WaveOutput
        val teal = GlassPalette.WaveInput
        onDrawBehind {
            drawPath(fin, blue)
            drawPath(crest, teal)
            drawCircle(blue, 3 * unit, Offset(17.5f * unit, 8 * unit))
            drawCircle(teal, 1.6f * unit, Offset(23.8f * unit, 3.6f * unit))
        }
    })
}
