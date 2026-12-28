/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import top.yukonga.miuix.kmp.basic.Text

/** T-187「声码器测速」：点一下跑一次，开头几句显示在这里，完整结果随诊断报告走。 */
@Composable
internal fun G0BenchBlock(vm: RvcViewModel, modifier: Modifier = Modifier) {
    val ui by vm.g0.collectAsStateWithLifecycle()
    LaunchedEffect(vm) { vm.loadG0() }
    // 熄屏以后系统会把线程赶去小核，量出来的就不是大核了。
    val view = LocalView.current
    DisposableEffect(view, ui.running) {
        val before = view.keepScreenOn
        if (ui.running) view.keepScreenOn = true
        onDispose { view.keepScreenOn = before }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (line in ui.lines) Text(line, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
        Text(
            ui.hint,
            fontSize = WhaleType.Caption,
            color = if (ui.refusal != null) GlassPalette.Ink2 else GlassPalette.groupFooterInk(),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (ui.lines.isNotEmpty()) Text("完整结果在「分享诊断报告」里", fontSize = WhaleType.Caption, color = GlassPalette.groupFooterInk())
        WhaleButton(ui.action, onClick = vm::runG0, tier = WhaleButtonTier.SMALL, style = WhaleButtonStyle.TONAL, enabled = !ui.running)
    }
}
