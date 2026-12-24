/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import com.rvc.app.GlassMotion
import com.rvc.app.LocalGlassReduceMotion
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 按下缩到多少。个头越大缩得越少，看上去才是同一种手感。 */
object PressRebound {
    /** 整行、整张卡片。 */
    const val CARD = .98f

    /** 按钮、胶囊。 */
    const val BUTTON = .96f

    /** 开关、小圆钮。 */
    const val SMALL = .93f

    /** 点得再快，也先缩这么久再弹回；不然轻轻一点什么都看不到。 */
    const val MIN_HOLD_MS = 80L

    fun holdLeftMs(pressedAtMs: Long, nowMs: Long): Long = (MIN_HOLD_MS - (nowMs - pressedAtMs)).coerceIn(0L, MIN_HOLD_MS)
}

/**
 * 全站唯一的按压回弹：按下缩一点，松手用弹簧弹回来。放在底色之前，缩放才包得住整块。
 * 数值只在图层里读，按多少下都不重组；开了「减弱动效」就不动。
 */
internal fun Modifier.pressRebound(source: InteractionSource, to: Float): Modifier = this then PressReboundElement(source, to)

private data class PressReboundElement(
    val source: InteractionSource,
    val to: Float,
) : ModifierNodeElement<PressReboundNode>() {
    override fun create(): PressReboundNode = PressReboundNode(source, to)
    override fun update(node: PressReboundNode) = node.update(source, to)
    override fun InspectorInfo.inspectableProperties() {
        name = "pressRebound"
    }
}

private class PressReboundNode(
    private var source: InteractionSource,
    private var to: Float,
) : Modifier.Node(), LayoutModifierNode, CompositionLocalConsumerModifierNode {
    private var scale = Animatable(1f)
    private var listening: Job? = null
    private val layer: GraphicsLayerScope.() -> Unit = {
        val now = scale.value
        scaleX = now
        scaleY = now
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) { placeable.placeWithLayer(0, 0, layerBlock = layer) }
    }

    override fun onAttach() = listen()

    override fun onDetach() {
        // 列表里的按钮会被回收再用：带着没弹回去的大小换到别处就错了。
        listening = null
        scale = Animatable(1f)
    }

    fun update(source: InteractionSource, to: Float) {
        this.to = to
        if (source === this.source) return
        this.source = source
        listen()
    }

    private fun listen() {
        listening?.cancel()
        val from = source
        listening = coroutineScope.launch {
            var fingers = 0
            var pressedAt = 0L
            var goingBack: Job? = null
            from.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> fingers++
                    is PressInteraction.Release, is PressInteraction.Cancel -> fingers = (fingers - 1).coerceAtLeast(0)
                    else -> return@collect
                }
                goingBack?.cancel()
                val still = currentValueOf(LocalGlassReduceMotion)
                if (fingers > 0) {
                    pressedAt = SystemClock.uptimeMillis()
                    if (!still) launch { scale.animateTo(to, GlassMotion.press(false)) }
                } else {
                    goingBack = launch {
                        if (!still) delay(PressRebound.holdLeftMs(pressedAt, SystemClock.uptimeMillis()))
                        scale.animateTo(1f, GlassMotion.press(still))
                    }
                }
            }
        }
    }
}
