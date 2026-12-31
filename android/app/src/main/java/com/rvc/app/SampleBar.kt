/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import top.yukonga.miuix.kmp.basic.Text

/** 这张卡的样音放到哪了；正在听的不是它就为 null。别的卡在放、在停，都不重画这一张。 */
@Composable
private fun sampleOf(card: ModelScopeCatalog.ModelCard): State<SampleAudition.View?> {
    val all = SamplePlayer.view.collectAsStateWithLifecycle()
    return remember(card.key) { derivedStateOf { all.value.takeIf { it.card == card.key } } }
}

/**
 * VoiceModels 的卡上多的一条「试听样音」：点了才去取，不点不联网；取来的只放在内存里，不下载模型、不留文件。
 * 网页上有哪几段就能选哪几段，没有的灰着。别家的卡没有这一条。
 */
@Composable
internal fun SampleBar(card: ModelScopeCatalog.ModelCard, onListen: () -> Unit, modifier: Modifier = Modifier) {
    if (remember(card) { VoiceSamples.idOf(card) } == null) return
    val mine by sampleOf(card)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhaleDialogPolicy.TIGHT_GAP_DP.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ModelActionPill(if (mine?.busy == true) "停止" else "试听样音", onClick = onListen)
            Spacer(Modifier.width(8.dp))
            SampleSaid(mine, Modifier.weight(1f))
        }
        mine?.let { SampleChoices(it) }
    }
}

/** 折起来的一行里放不下一整条，只留一个钮；没有样音的不占地方。 */
@Composable
internal fun SampleKey(card: ModelScopeCatalog.ModelCard, title: String, onListen: () -> Unit) {
    if (remember(card) { VoiceSamples.idOf(card) } == null) return
    val mine by sampleOf(card)
    val on = mine?.busy == true
    Box(
        Modifier.size(WhaleDialogPolicy.MIN_TOUCH_DP.dp).clip(CircleShape)
            .clickable(role = Role.Button, onClick = onListen)
            .semantics { contentDescription = if (on) "停止试听" else "试听 $title 的样音" },
        contentAlignment = Alignment.Center,
    ) {
        WhaleGlyphIcon(if (on) WhaleGlyph.STOP else WhaleGlyph.PLAY, tint = GlassPalette.Primary, size = 18.dp)
    }
}

/** 点过那个钮以后，在那一行底下展开：放到哪了，还能听哪几段。 */
@Composable
internal fun SampleMore(card: ModelScopeCatalog.ModelCard, modifier: Modifier = Modifier) {
    val mine by sampleOf(card)
    val now = mine ?: return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhaleDialogPolicy.TIGHT_GAP_DP.dp)) {
        SampleSaid(now)
        SampleChoices(now)
    }
}

@Composable
private fun SampleSaid(mine: SampleAudition.View?, modifier: Modifier = Modifier) {
    val cell = mine?.cell
    val note = mine?.note
    Text(
        when {
            note != null -> note
            mine?.stage == SampleAudition.Stage.PLAYING && cell != null -> "正在放：${cell.voice.label}，${cell.pitch.label}"
            mine?.busy == true -> "正在取样音…"
            else -> "使用网络，无需下载模型"
        },
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (note != null) GlassPalette.WarnInk else GlassPalette.Ink2,
        fontSize = WhaleType.Micro,
        maxLines = 2,
    )
}

/** 换声之前是谁在说、在唱，换的时候调高了多少。换一段先停下来，再点「试听」才放。 */
@Composable
private fun SampleChoices(now: SampleAudition.View) {
    val samples = now.samples ?: return
    val cell = now.cell ?: return
    val voices = SampleVoice.entries
    ChoiceChips(voices.map { it.label }, voices.indexOf(cell.voice), onClickLabel = { "选$it" }, enabled = { voices[it] in samples }) { SamplePlayer.choose(voices[it], cell.pitch) }
    val pitches = SamplePitch.entries
    ChoiceChips(pitches.map { it.label }, pitches.indexOf(cell.pitch), onClickLabel = { "选$it" }, enabled = { SampleCell(cell.voice, pitches[it]) in samples }) { SamplePlayer.choose(cell.voice, pitches[it]) }
}
