/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.nativeengine.VoiceParamDefaults
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import top.yukonga.miuix.kmp.basic.Text

/** A read-only projection of the SAME four strings used by VoiceParamsSheet. No parallel settings. */
internal data class AstraVoiceReadout(val pitch: Int, val index: Float, val rms: Float, val protect: Float) {
    val signedPitch get() = if (pitch > 0) "+$pitch" else pitch.toString()
    val indexPercent get() = VoiceParamText.format(index * 100f, 0)
    val rmsPercent get() = VoiceParamText.format(rms * 100f, 0)
}

@Composable
internal fun voiceReadout(vm: RvcViewModel): AstraVoiceReadout {
    val key by vm.debugKey.collectAsStateWithLifecycle()
    val index by vm.debugIdx.collectAsStateWithLifecycle()
    val rms by vm.debugRms.collectAsStateWithLifecycle()
    val protect by vm.debugProt.collectAsStateWithLifecycle()
    return AstraVoiceReadout(
        VoiceParamText.parseKey(key),
        VoiceParamText.parse(index, VoiceParamDefaults.INDEX_RATE),
        VoiceParamText.parse(rms, VoiceParamDefaults.RMS_MIX),
        VoiceParamText.parse(protect, VoiceParamDefaults.PROTECT),
    )
}

@Composable
internal fun AstraSection(
    label: String,
    action: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Row(modifier.fillMaxWidth().padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).semantics { heading() }, color = GlassPalette.Ink,
            fontWeight = FontWeight(750), fontSize = WhaleType.Headline)
        if (action != null && onAction != null) {
            Row(
                Modifier.heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
                    .widthIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
                    .clip(WhaleRadius.Medium)
                    .clickable(role = Role.Button, onClickLabel = action, onClick = onAction)
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(action, color = GlassPalette.Ink2, fontWeight = FontWeight(600), fontSize = WhaleType.Caption)
                WhaleGlyphIcon(WhaleGlyph.FORWARD, tint = GlassPalette.Ink2, size = 14.dp)
            }
        }
    }
}

/** Equal-width, labelled touch targets. Large fonts can grow the whole row. */
@Composable
internal fun <T> AstraSegments(
    items: List<T>,
    current: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().clip(WhaleRadius.Medium).background(GlassPalette.SurfaceAlt)
            .border(1.dp, GlassPalette.Line, WhaleRadius.Medium).selectableGroup().padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (item in items) {
            val selected = item == current
            Box(
                Modifier.weight(1f).heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .then(if (selected) Modifier.background(GlassPalette.Surface) else Modifier)
                    .selectable(selected, role = Role.Tab) { if (!selected) onSelect(item) }
                    .padding(horizontal = 3.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(label(item), color = if (selected) GlassPalette.PrimaryInk else GlassPalette.Ink2,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    textAlign = TextAlign.Center, fontSize = WhaleType.Body)
            }
        }
    }
}

/** A solid badge is legible even on a white user photograph. */
@Composable
internal fun AstraCheck(modifier: Modifier = Modifier) {
    Box(modifier.size(24.dp).clip(CircleShape).background(GlassPalette.Primary)
        .border(1.dp, GlassPalette.Surface, CircleShape), contentAlignment = Alignment.Center) {
        WhaleGlyphIcon(WhaleGlyph.CHECK, tint = GlassPalette.OnPrimary, size = 16.dp)
    }
}
