/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.rvc.app.nativeengine.NativeEngineConfig.Tier
import top.yukonga.miuix.kmp.basic.Text

/** Match only the existing 350/550 ms preflight. Unknown failures and interruptions never change a tier. */
internal fun standardTierAction(error: String?, tier: String): Boolean {
    if (tier != "power_save" || error == null) return false
    val known = EngineStartFailure.tierPreflight(Tier.STANDARD.len, Tier.POWER_SAVE) ?: return false
    return error == EngineStartFailure.notice(known)
}

@Composable
internal fun BusFailureBanner(
    title: String,
    detail: String,
    suggestStandard: Boolean,
    onPrimary: () -> Unit,
    onGoModel: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().clip(WhaleRadius.Large)
            .background(GlassPalette.ErrorSurface)
            .border(1.dp, GlassPalette.dangerRim(), WhaleRadius.Large)
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, fontSize = WhaleType.Control, fontWeight = FontWeight.Bold, color = GlassPalette.Danger)
            Text(detail, fontSize = WhaleType.Callout, color = GlassPalette.Ink)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            WhaleButton(if (suggestStandard) "切换标准档" else "查看设置",
                onClick = onPrimary, style = WhaleButtonStyle.DANGER)
            WhaleButton("换音色", onClick = onGoModel, style = WhaleButtonStyle.PLAIN)
        }
    }
}

/** One accessible entry to the existing parameter sheet. No second set of editable sliders. */
@Composable
internal fun BusParameterDeck(vm: RvcViewModel, onEdit: () -> Unit) {
    val value = voiceReadout(vm)
    val summary = BusHomeCopy.paramsLine(vm.paramsKey(), vm.paramsIdx(), vm.paramsRms())
    Column(Modifier.fillMaxWidth()) {
        AstraSection("声音调节", "全部参数", onEdit)
        val frame = Modifier.fillMaxWidth().whaleGroupSurface()
            .clickable(role = Role.Button, onClickLabel = "调节声音参数", onClick = onEdit)
            .padding(horizontal = 14.dp, vertical = 13.dp)
        val readouts = listOf(
            Dial("音调", value.signedPitch, "半音", (value.pitch + 12) / 24f),
            Dial("音色度", value.indexPercent, "%", value.index),
            Dial("音量比", value.rmsPercent, "%", value.rms),
        )
        val accessible = Modifier.clearAndSetSemantics { contentDescription = summary }
        if (LocalDensity.current.fontScale > 1.18f) {
            Column(frame.then(accessible), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                readouts.forEach { DialReading(it, Modifier.fillMaxWidth()) }
            }
        } else {
            Row(frame.then(accessible), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                readouts.forEachIndexed { index, dial ->
                    if (index > 0) Spacer(Modifier.width(1.dp).height(54.dp).background(GlassPalette.Line))
                    DialReading(dial, Modifier.weight(1f))
                }
            }
        }
    }
}

private data class Dial(val name: String, val value: String, val unit: String, val fraction: Float)

@Composable
private fun DialReading(dial: Dial, modifier: Modifier) {
    Column(modifier.heightIn(min = 60.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(dial.name, fontSize = WhaleType.Caption, fontWeight = FontWeight.SemiBold, color = GlassPalette.Ink2)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(dial.value, fontSize = WhaleType.Reading, style = WhaleType.Tabular,
                fontWeight = FontWeight(800), color = GlassPalette.Ink)
            Text(dial.unit, fontSize = WhaleType.Micro, fontWeight = FontWeight.SemiBold, color = GlassPalette.Ink2)
        }
        val mark = GlassPalette.PrimaryInk
        val base = GlassPalette.LineStrong
        val surface = GlassPalette.Surface
        Canvas(Modifier.fillMaxWidth().height(12.dp)) {
            val r = 4.dp.toPx().coerceAtMost(size.width / 2f)
            val a = Offset(r, center.y)
            val b = Offset(size.width - r, center.y)
            val x = r + (size.width - 2f * r) * dial.fraction.coerceIn(0f, 1f)
            val target = Offset(x, center.y)
            drawLine(base, a, b, 3.dp.toPx(), StrokeCap.Round)
            drawLine(mark, a, target, 3.dp.toPx(), StrokeCap.Round)
            drawCircle(surface, r, target)
            drawCircle(mark, r, target, style = Stroke(1.6.dp.toPx()))
        }
    }
}
