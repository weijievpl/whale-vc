/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 灵动岛动画与换窗的节奏（纯 JVM，可单测；T-120）。 */
internal object IslandMotionPolicy {
    /** 新窗口画出第一帧后，旧窗口再留这么久（约 3 帧 @60Hz）才隐去：两扇窗口叠在一起，换手看不出来。 */
    const val HANDOFF_MS = 48L
    /** 不等旧窗口（T-129）：新窗口盖在它上面，第一帧送上屏（约 2 帧 @120Hz）就可以动了。 */
    const val START_MS = 16L
    /** 第一帧迟迟不来（灭屏、系统正忙）时最多等这么久。 */
    const val FIRST_FRAME_TIMEOUT_MS = 250L
    /** 缩回去最多给这么久：灭屏后动画不走，窗口也照样要收掉。 */
    const val LEAVE_TIMEOUT_MS = 900L
    /** 减弱动效时只淡入淡出。 */
    const val FADE_MS = 120

    /** 展开：跟手、干脆，只留一丝弹性；飞回挖孔：更利落，不来回晃（T-129 提速）。 */
    const val OPEN_DAMPING = .84f
    const val OPEN_STIFFNESS = 700f
    const val HOME_DAMPING = .92f
    const val HOME_STIFFNESS = 620f

    /** 离终点不到半个像素就算到了；路程越远，按进度算的门槛越小。 */
    fun threshold(travelPx: Float): Float = (.5f / travelPx.coerceAtLeast(1f)).coerceIn(.0004f, .004f)
}

/**
 * 一扇窗口的动画（T-120）。只有一个进度：0 = 贴着挖孔，1 = 展开停稳。外形、内容透明度和窗口位置都由它推出来，
 * 所以走到一半改主意只是掉头，位置和速度都接得上。
 *
 * [reduced]（减弱动效）时外形和位置一步到位，进度只当透明度用。
 */
@Stable
internal class IslandMotion(val reduced: Boolean, val arrived: Boolean, fades: Boolean) {
    private val progress = Animatable(if (arrived) 1f else 0f)
    private var scope: CoroutineScope? = null
    private var queued: (() -> Unit)? = null

    /** 挖孔那一端什么也没有（自动隐藏、凭空出现）时，靠近挖孔的那一段顺便淡掉；接着胶囊的那一端则严丝合缝，不淡。 */
    var fades by mutableStateOf(fades)

    /** 外形与位置用的进度。只在图层、绘制阶段或动画回调里读。 */
    val form: Float get() = if (reduced) 1f else progress.value

    val alpha: Float
        get() = when {
            reduced -> progress.value.coerceIn(0f, 1f)
            fades -> IslandMorph.vanishAlpha(progress.value)
            else -> 1f
        }

    /** 界面准备好了：用它的作用域跑动画，系统的动画时长缩放也由此生效。 */
    fun start(scope: CoroutineScope) {
        this.scope = scope
        queued?.let { run ->
            queued = null
            run()
        }
    }

    /**
     * 走向 [target]。正在走的那一趟被打断，从当前位置、当前速度接着走，它的 [onArrived] 不会再来；
     * 窗口刚挂上、界面还没准备好时先记着，准备好立刻走。
     */
    fun go(target: Float, travelPx: Float, onFrame: () -> Unit, onArrived: () -> Unit) {
        val ready = scope
        if (ready == null) {
            queued = { go(target, travelPx, onFrame, onArrived) }
            return
        }
        ready.launch {
            progress.animateTo(target, spec(target, travelPx)) { onFrame() }
            onArrived()
        }
    }

    private fun spec(target: Float, travelPx: Float): AnimationSpec<Float> {
        val threshold = IslandMotionPolicy.threshold(travelPx)
        return when {
            reduced -> tween(IslandMotionPolicy.FADE_MS)
            target > 0f -> spring(IslandMotionPolicy.OPEN_DAMPING, IslandMotionPolicy.OPEN_STIFFNESS, threshold)
            else -> spring(IslandMotionPolicy.HOME_DAMPING, IslandMotionPolicy.HOME_STIFFNESS, threshold)
        }
    }
}
