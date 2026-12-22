/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Hidden bottom-right corner 3D brushed-titanium reflection easter egg.
 *
 * - Idle cost: zero GPU shaders, zero timers, zero background draw work.
 * - Activation: hold the 28dp bottom-right corner hotzone for 1.5s without lifting,
 *   then drag anywhere to tilt (±12°) and sweep procedural AGSL dual-studio titanium light.
 * - Release: damped spring snaps back to flat and turns the shader off cleanly.
 */
object WhaleTitaniumEasterEggPolicy {
    const val MAX_TILT_DEGREES = 12f
    const val LONG_PRESS_MS = 1500L
    const val HOTZONE_SIZE_DP = 28

    fun clampTilt(angle: Float): Float = angle.coerceIn(-MAX_TILT_DEGREES, MAX_TILT_DEGREES)

    fun supportsRuntimeShader(androidApi: Int): Boolean = androidApi >= 33

    fun dragDeltaToTilt(dx: Float, dy: Float, widthPx: Float, heightPx: Float): Pair<Float, Float> {
        val safeW = widthPx.coerceAtLeast(1f)
        val safeH = heightPx.coerceAtLeast(1f)
        val rotY = clampTilt((dx / (safeW * 0.45f)) * MAX_TILT_DEGREES)
        val rotX = clampTilt((-dy / (safeH * 0.45f)) * MAX_TILT_DEGREES)
        return rotX to rotY
    }

    /** Procedural brushed titanium AGSL shader (~1.8 KB, zero external textures). */
    const val TITANIUM_AGSL: String = """
        uniform float2 uSize;
        uniform float2 uTilt;
        uniform float uIntensity;

        float hash12(float2 p) {
            float3 p3 = fract(float3(p.xyx) * 0.1031);
            p3 += dot(p3, p3.yzx + 33.33);
            return fract((p3.x + p3.y) * p3.z);
        }

        half4 main(float2 fragCoord) {
            float2 res = max(uSize, float2(1.0));
            float2 uv = fragCoord / res;
            float2 p = uv * 2.0 - 1.0;

            // Anisotropic brushed metal micro-grain along X axis
            float grain = (hash12(float2(floor(fragCoord.x * 0.12), floor(fragCoord.y * 1.4))) - 0.5) * 0.085;
            float2 edge = smoothstep(0.76, 1.0, abs(p)) * sign(p);

            float3 n = normalize(float3(
                edge.x * 0.42 + uTilt.y * 0.30 + grain * 0.35,
                edge.y * 0.42 - uTilt.x * 0.30 + grain,
                1.0
            ));
            float3 viewDir = normalize(float3(uTilt.y * 0.24, -uTilt.x * 0.24, 1.0));
            float3 refl = reflect(-viewDir, n);

            // Procedural cool-blue + warm-champagne dual softbox studio reflection
            float coolBand = pow(max(0.0, dot(refl, normalize(float3(-0.55, -0.45, 0.70)))), 7.0);
            float warmBand = pow(max(0.0, dot(refl, normalize(float3(0.62, 0.38, 0.68)))), 9.0);
            float sweep = smoothstep(-0.35, 0.45, dot(uv - 0.5, float2(0.75, 0.66)) + uTilt.y * 0.35 - uTilt.x * 0.25);
            float fresnel = pow(1.0 - max(0.0, dot(n, viewDir)), 2.6);

            float3 titaniumBase = float3(0.76, 0.79, 0.85) + grain * 0.35;
            float3 coolLight = float3(0.62, 0.84, 1.00) * (coolBand * 0.95 + sweep * 0.16);
            float3 warmLight = float3(1.00, 0.87, 0.70) * (warmBand * 0.85);
            float3 rim = float3(0.95, 0.97, 1.00) * (fresnel * 0.72);

            float3 col = clamp(titaniumBase * 0.32 + coolLight + warmLight + rim, 0.0, 1.0);
            float alpha = clamp((0.24 + coolBand * 0.38 + warmBand * 0.34 + fresnel * 0.40) * uIntensity, 0.0, 0.78);
            return half4(half3(col * alpha), half(alpha));
        }
    """
}

/** 倾角只在图层里读：拖动与回弹时每帧只改这一层的变换，整张控制台不重组。 */
private fun Modifier.whaleTitaniumTilt(xDegrees: State<Float>, yDegrees: State<Float>): Modifier = graphicsLayer {
    rotationX = WhaleTitaniumEasterEggPolicy.clampTilt(xDegrees.value)
    rotationY = WhaleTitaniumEasterEggPolicy.clampTilt(yDegrees.value)
    cameraDistance = 24f * density
}

/**
 * Wraps an overlay card (such as the expanded Dynamic Island console) with the hidden
 * bottom-right corner 1.5s long-press 3D titanium reflection easter egg.
 *
 * [surface] is the card's own shape and fill: it sits inside the tilt and outside the sheen, so the
 * whole card turns as one piece and the reflection is clipped to the card.
 */
@Composable
fun WhaleTitaniumEasterEggHost(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    surface: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    var active by remember { mutableStateOf(false) }
    var targetTiltX by remember { mutableFloatStateOf(0f) }
    var targetTiltY by remember { mutableFloatStateOf(0f) }
    val springSpec = remember {
        spring<Float>(dampingRatio = 0.68f, stiffness = 140f)
    }
    val tiltX = animateFloatAsState(
        targetValue = if (active) targetTiltX else 0f,
        animationSpec = springSpec,
        label = "titanium-tilt-x",
    )
    val tiltY = animateFloatAsState(
        targetValue = if (active) targetTiltY else 0f,
        animationSpec = springSpec,
        label = "titanium-tilt-y",
    )
    val intensity = animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "titanium-intensity",
    )
    val shader = remember {
        if (WhaleTitaniumEasterEggPolicy.supportsRuntimeShader(Build.VERSION.SDK_INT)) {
            runCatching { RuntimeShader(WhaleTitaniumEasterEggPolicy.TITANIUM_AGSL) }.getOrNull()
        } else null
    }
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var hostWidthPx by remember { mutableFloatStateOf(1f) }
    var hostHeightPx by remember { mutableFloatStateOf(1f) }

    Box(
        modifier = modifier
            .whaleTitaniumTilt(tiltX, tiltY)
            .then(surface)
            .onSizeChanged {
                hostWidthPx = it.width.toFloat()
                hostHeightPx = it.height.toFloat()
            }
            .drawWithCache {
                // 画笔只建一次：倾斜时只改 uniform 或平移，不逐帧新建。
                val metal = shader?.let { ShaderBrush(it) }
                val sweep = Brush.linearGradient(
                    colors = listOf(Color.Transparent, Color.White.copy(alpha = 0.28f), Color.Transparent),
                    start = Offset.Zero,
                    end = Offset(size.width, size.height),
                )
                onDrawWithContent {
                    drawContent()
                    val strength = intensity.value
                    if (strength > 0.01f) {
                        val normX = (tiltX.value / WhaleTitaniumEasterEggPolicy.MAX_TILT_DEGREES).coerceIn(-1f, 1f)
                        val normY = (tiltY.value / WhaleTitaniumEasterEggPolicy.MAX_TILT_DEGREES).coerceIn(-1f, 1f)
                        if (shader != null && metal != null && Build.VERSION.SDK_INT >= 33) {
                            shader.setFloatUniform("uSize", size.width, size.height)
                            shader.setFloatUniform("uTilt", normX, normY)
                            shader.setFloatUniform("uIntensity", strength)
                            drawRect(brush = metal, blendMode = BlendMode.Screen)
                        } else {
                            // Graceful API < 33 brushed sheen sweep fallback
                            val shift = normY * size.width * 0.35f
                            translate(left = shift) {
                                drawRect(sweep, topLeft = Offset(-shift, 0f), size = size, alpha = strength.coerceAtMost(1f), blendMode = BlendMode.Screen)
                            }
                        }
                    }
                }
            },
    ) {
        content()
        if (enabled) {
            // Hidden 28dp bottom-right corner trigger; short taps pass straight through.
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(WhaleTitaniumEasterEggPolicy.HOTZONE_SIZE_DP.dp)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val startPos = down.position
                            var unlocked = false
                            var holdJob: Job? = scope.launch {
                                delay(WhaleTitaniumEasterEggPolicy.LONG_PRESS_MS)
                                unlocked = true
                                active = true
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) break
                                    val delta = change.position - startPos
                                    if (!unlocked) {
                                        if (delta.getDistance() > 24f) {
                                            holdJob?.cancel()
                                            break
                                        }
                                    } else {
                                        change.consume()
                                        val (rx, ry) = WhaleTitaniumEasterEggPolicy.dragDeltaToTilt(
                                            dx = delta.x,
                                            dy = delta.y,
                                            widthPx = hostWidthPx,
                                            heightPx = hostHeightPx,
                                        )
                                        targetTiltX = rx
                                        targetTiltY = ry
                                    }
                                }
                            } finally {
                                holdJob?.cancel()
                                holdJob = null
                                active = false
                                targetTiltX = 0f
                                targetTiltY = 0f
                            }
                        }
                    },
            )
        }
    }
}
