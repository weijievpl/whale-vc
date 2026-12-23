/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.AbstractComposeView

/**
 * 手指在屏幕上的真实位置。拖动时窗口自己在动，窗口内坐标会跟着变，用它来拖窗口就会抖；
 * 这里只认屏幕坐标，并且从按下起就认准同一根手指。
 */
internal class IslandFinger {
    private var latest = NONE
    private var held = NONE
    var x = 0f
        private set
    var y = 0f
        private set

    fun observe(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                held = NONE
                latest = event.getPointerId(0)
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (held == NONE) latest = event.getPointerId(event.actionIndex)
        }
        val index = event.findPointerIndex(if (held != NONE) held else latest)
        if (index < 0) return
        x = event.getRawX(index)
        y = event.getRawY(index)
    }

    fun hold() {
        held = latest
    }

    fun release() {
        held = NONE
    }

    private companion object {
        const val NONE = -1
    }
}

/** 灵动岛窗口的根视图：在界面层拿到触摸之前，先记下手指位置、拦下窗口外的点按。 */
@SuppressLint("ViewConstructor")
internal class IslandWindowView(
    context: Context,
    private val onOutsideTouch: () -> Unit,
    private val content: @Composable () -> Unit,
) : AbstractComposeView(context) {
    val finger = IslandFinger()

    /**
     * 拖动中每次移动直接通知宿主，不经过界面层：窗口跟手时手指在窗口里几乎不动，
     * 界面层会把这种移动当成没动而丢掉，匀速拖动就会一顿一顿。
     */
    var onFingerMove: (() -> Unit)? = null

    /** 缩回去的途中不接手势：正按着的那一下补一个取消，之后的都不理，直到重新按下。 */
    var acceptsTouch = true
    private var swallowing = false

    @Composable
    override fun Content() = content()

    /** 新窗口已经盖上来了：先隐去、不再接触摸，等动画停稳再拆，免得拆窗口的那一下掉帧。 */
    fun veil() {
        acceptsTouch = false
        alpha = 0f
    }

    /** 提前备好、还没露面的控制台不往读屏发任何动静。 */
    override fun onRequestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean =
        isShown && super.onRequestSendAccessibilityEvent(child, event)

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            onOutsideTouch()
            return true
        }
        if (!acceptsTouch) {
            if (!swallowing) cancelGesture(event)
            swallowing = true
        } else if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            swallowing = false
        }
        if (swallowing) return true
        finger.observe(event)
        if (event.actionMasked == MotionEvent.ACTION_MOVE) onFingerMove?.invoke()
        return super.dispatchTouchEvent(event)
    }

    private fun cancelGesture(event: MotionEvent) {
        val cancel = MotionEvent.obtain(event)
        cancel.action = MotionEvent.ACTION_CANCEL
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
    }
}
