/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import top.yukonga.miuix.kmp.basic.Text

/** T-142「延迟」展开后的下半截：用声音量一次手机本身的延迟。状态在这里面读，量的时候只重组这一块。 */
@Composable
internal fun LatencyMeterBlock(vm: RvcViewModel, modifier: Modifier = Modifier) {
    val ui by vm.latencyMeter.collectAsStateWithLifecycle()
    LaunchedEffect(vm) { vm.loadLatencyReading() }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (line in ui.lines) WhaleParamLine(line.label, line.value, note = line.note)
        Text(
            ui.hint,
            fontSize = WhaleType.Caption,
            color = if (ui.refusal != null) GlassPalette.Ink2 else GlassPalette.groupFooterInk(),
            // 量完没成时，看不见屏幕的人也要听到为什么。
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        WhaleButton(
            ui.action,
            onClick = vm::measureLatency,
            tier = WhaleButtonTier.SMALL,
            style = WhaleButtonStyle.TONAL,
            enabled = !ui.measuring,
        )
    }
}
