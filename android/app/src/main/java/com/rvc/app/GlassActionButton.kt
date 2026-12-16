/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text

@Composable
fun GlassSmallActionButton(text:String, onClick:()->Unit, modifier:Modifier=Modifier) {
    val fill = GlassPalette.actionButtonFill()
    val ink = GlassPalette.actionButtonInk()
    val stroke = GlassPalette.actionButtonStroke()
    Box(modifier.heightIn(min=34.dp).clip(RoundedCornerShape(20.dp)).background(fill)
        .border(1.dp, stroke, RoundedCornerShape(20.dp))
        .clickable(role = Role.Button, onClick = onClick).padding(horizontal=12.dp, vertical=8.dp), contentAlignment=Alignment.Center) { Text(text,fontSize=12.sp,color=ink) }
}

/** Theme-aware frosted capsule for secondary and primary actions. */
@Composable
fun GlassActionButton(text:String, onClick:()->Unit, primary:Boolean=false, modifier:Modifier=Modifier) {
    val fill = if (primary) GlassPalette.Primary.copy(alpha=.99f) else GlassPalette.actionButtonFill()
    val ink = if (primary) Color(com.rvc.app.theme.ThemeColorPolicies.ensureReadable(Color.White.toArgb(),GlassPalette.Primary.toArgb())) else GlassPalette.actionButtonInk()
    val stroke = GlassPalette.actionButtonStroke()
    Box(modifier.fillMaxWidth().heightIn(min=44.dp).clip(RoundedCornerShape(24.dp)).background(fill)
        .border(1.dp,stroke,RoundedCornerShape(24.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal=15.dp, vertical=11.dp), contentAlignment=Alignment.Center) {
        Text(text,fontSize=13.sp,color=ink)
    }
}
