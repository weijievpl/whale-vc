/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.View
import android.view.Window
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import com.rvc.app.theme.CustomThemeStore
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 一整套外观：材质、深浅、强调色、材质档。四样永远一起换，不会出现换了一半的画面；只有强调色变了，就只流过去一个颜色。 */
internal data class WhaleLook(
    val skin: String,
    val mode: String,
    val accent: ThemeAccentTokens,
    val material: MaterialDecision,
)

/** 纯 JVM：换外观的过渡有多长。 */
internal object LookFadePolicy {
    const val DURATION_MS = 300

    /** 新外观第一次排版最重。等它画完再开始淡，不然过渡的前半段会被那几帧吞掉。 */
    const val SETTLE_FRAMES = 2

    /** 旧画面这么久还没拍到就不等了，直接换。 */
    const val CAPTURE_LIMIT_MS = 120L

    /** 旧画面还剩多浓：0 刚盖上，1 已经淡完。 */
    fun oldAlpha(progress: Float): Float = 1f - progress.coerceIn(0f, 1f)

    /** 淡到一半被打断又接着淡，只走剩下的那一段。 */
    fun leftMs(progress: Float): Int = (DURATION_MS * oldAlpha(progress)).toInt()
}

/**
 * 换外观的过程：拍下旧画面盖在最上面，底下整个换成新外观，再把旧画面淡掉。
 * 逐帧变化的只有旧画面那一层的浓淡，界面本身只换一次；逐个颜色去渐变的话，整个界面每帧都要重组。
 * 拍不到、太慢，或开了「减弱动效」，都是直接换，不会卡在旧外观上。只在主线程用。
 */
internal class LookFader<L : Any, P : Any>(first: L) {
    /** 现在真正画着的外观。 */
    var shown: L by mutableStateOf(first)
        private set

    /** 盖在最上面的旧画面；没在过渡时是空的。 */
    var old: P? by mutableStateOf(null)
        private set

    var progress: Float by mutableFloatStateOf(1f)
        private set

    /** 可以随时取消再来：上一次淡到一半的旧画面留在原处，会被一起拍进下一张里，接得上。 */
    suspend fun show(
        to: L,
        smooth: Boolean,
        shoot: suspend () -> P?,
        fade: suspend (from: Float, each: (Float) -> Unit) -> Unit,
    ) {
        if (to != shown) {
            val picture = if (smooth) shoot() else null
            // 这三句之间不挂起：旧画面盖上和底下换新，一定落在同一帧里。
            progress = 0f
            old = picture
            shown = to
        }
        if (smooth && old != null) fade(progress) { progress = it }
        old = null
    }

    /** 底下已经自己换好了，不用盖旧画面。 */
    fun settle(to: L) {
        shown = to
    }
}

/** 换成 [to]：只差一个强调色的，由 [tide] 流过去；材质、深浅也变了，或者旧画面还没淡完，就整个换。 */
internal suspend fun <P : Any> LookFader<WhaleLook, P>.wear(
    to: WhaleLook,
    smooth: Boolean,
    tide: AccentTide,
    shoot: suspend () -> P?,
    fade: suspend (from: Float, each: (Float) -> Unit) -> Unit,
) {
    if (old != null || shown.copy(accent = to.accent) != to) return show(to, smooth, shoot, fade)
    tide.flow(to.accent, calm = !smooth)
    settle(to)
}

/** 外壳用的那一个：想要的外观一变，就换过去。 */
@Composable
internal fun rememberLookFader(wanted: WhaleLook, reduceMotion: Boolean): LookFader<WhaleLook, ImageBitmap> {
    val view = LocalView.current
    val fader = remember { LookFader<WhaleLook, ImageBitmap>(wanted) }
    val tide = remember { AccentTide(painted = { GlassPalette.worn }, paint = GlassPalette::tint) }
    LaunchedEffect(fader, view, wanted, reduceMotion) {
        if (wanted != fader.shown) UiFrameContext.noteAction("切换外观", SystemClock.uptimeMillis())
        fader.wear(
            to = wanted,
            smooth = !reduceMotion,
            tide = tide,
            shoot = { view.picture() },
            fade = { from, each -> fadeOldLook(from, each) },
        )
        // 换好以后，跟着手指底下还没选定的颜色走。选定了会从上面再来一遍，那时已经在这个颜色上了。
        CustomThemeStore.touched.collectLatest { argb ->
            if (argb != null) tide.flow(ThemeAccentResolver.resolve(ThemeAccentInputs(wanted.skin, wanted.mode, argb, photoColor = null)), calm = reduceMotion)
        }
    }
    return fader
}

/** 旧画面：只有换外观的那零点几秒才存在。浓淡只在自己的图层里读，不拦触摸，读屏也看不见它。 */
@Composable
internal fun OldLookCover(fader: LookFader<WhaleLook, ImageBitmap>, modifier: Modifier = Modifier) {
    val old = fader.old ?: return
    Spacer(
        modifier
            .graphicsLayer {
                alpha = LookFadePolicy.oldAlpha(fader.progress)
                // 里面只有一张图，透明度直接乘上去就行，不必为它再开一块整屏缓冲。
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            .drawBehind { drawImage(old) },
    )
}

private suspend fun fadeOldLook(from: Float, each: (Float) -> Unit) {
    repeat(LookFadePolicy.SETTLE_FRAMES) { withFrameNanos { } }
    animate(from, 1f, 0f, tween(LookFadePolicy.leftMs(from), easing = FastOutSlowInEasing)) { value, _ -> each(value) }
}

/** 拍下这块画面现在的样子。没附着在窗口上、系统不给拍、内存不够或者太慢，都返回空。 */
private suspend fun View.picture(): ImageBitmap? {
    val window = (context as? Activity)?.window ?: return null
    // 等这一帧画完再拍：刚点中的那一项也要在照片里，不然它会先亮、再暗、再亮。
    withFrameNanos { }
    if (!isAttachedToWindow || width <= 0 || height <= 0) return null
    val corner = IntArray(2)
    getLocationInWindow(corner)
    val area = Rect(corner[0], corner[1], corner[0] + width, corner[1] + height)
    return try {
        withTimeoutOrNull(LookFadePolicy.CAPTURE_LIMIT_MS) {
            val soft = withContext(Dispatchers.Default) { Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888) }
            if (!window.copyTo(soft, area)) return@withTimeoutOrNull null
            // 先在后台传给显卡，盖上去的那一帧就不用现传一整屏像素。
            withContext(Dispatchers.Default) { soft.copy(Bitmap.Config.HARDWARE, false) ?: soft }.asImageBitmap()
        }
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }
}

private suspend fun Window.copyTo(target: Bitmap, area: Rect): Boolean = suspendCancellableCoroutine { waiting ->
    PixelCopy.request(this, area, target, { result ->
        if (waiting.isActive) waiting.resume(result == PixelCopy.SUCCESS)
    }, Handler(Looper.getMainLooper()))
}
