/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.liquid

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

private const val LIQUID_SHADER = """
 uniform shader content;
 uniform float2 resolution;
 half4 main(float2 p) {
   float2 uv = p / resolution;
   float2 edge = min(uv, 1.0 - uv);
   float rim = 1.0 - smoothstep(0.0, 0.10, min(edge.x, edge.y));
   float2 refracted = p + (uv - 0.5) * (2.0 * rim);
   half4 c = content.eval(refracted);
   return half4(c.rgb + half3(0.14 * rim * c.a), c.a);
 }
"""

