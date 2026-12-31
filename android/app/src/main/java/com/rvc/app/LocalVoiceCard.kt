/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text

/**
 * 离线精标的一张：是谁、出自哪、在哪个仓库、标着什么。没有网也摆得出来，所以不写许可和下载量；网上也搜到了，就在原处补上。
 * 点开都是先去看来源，要不要下在那边定。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalVoiceCard(
    shown: LocalShown,
    visiting: Boolean,
    onOpen: () -> Unit,
    /** 只有和网上那张并成一张的，才能在这里收藏和试听；别的在下面那张上。 */
    starred: Boolean,
    onStar: (ModelScopeCatalog.ModelCard) -> Unit,
    onListen: (ModelScopeCatalog.ModelCard) -> Unit,
) {
    val card = shown.card
    val shape = RoundedCornerShape(GlassPalette.coverCardRadius().dp)
    val interaction = remember { MutableInteractionSource() }
    val own = shown.live?.takeIf { shown.merged }
    Column(
        Modifier.fillMaxWidth().clip(shape)
            .background(GlassPalette.libraryCardBrush())
            .materialEdge(shape, 1.dp)
            .border(1.dp, GlassPalette.libraryCardRimBrush(), shape)
            .materialPress(shape, interaction, 1.dp)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, role = Role.Button, onClickLabel = "查看来源", onClick = onOpen)
            .padding(start = 14.dp, top = 8.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 有没有星都留一样高，补上的时候下面的不跳。
        Row(Modifier.heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp).padding(end = if (own == null) 14.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(card.character, color = GlassPalette.Ink, fontSize = WhaleType.Headline, fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(remember(card) { LocalText.from(card) }, color = GlassPalette.Ink2, fontSize = WhaleType.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            HueTag(card.source.label, card.source.hue)
            if (own != null) StarKey(starred, card.character) { onStar(own) }
        }
        val tags = remember(card) { LocalText.tags(card) }
        if (tags.isNotEmpty()) {
            FlowRow(Modifier.padding(end = 14.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                tags.forEach { HueTag(it.text, it.hue) }
            }
        }
        val status = remember(shown, visiting) { LocalText.status(shown, visiting) }
        Text(status, Modifier.padding(end = 14.dp), color = GlassPalette.Ink3, fontSize = WhaleType.Micro, style = WhaleType.Tabular, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (own != null) SampleBar(own, { onListen(own) }, Modifier.padding(end = 14.dp))
    }
}

/** 头一次打开社区时摆的：收了哪些作品，点一部就搜它；另有一颗按钮，点了才上网看三家现在有什么。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalOverview(hits: LocalHits, resting: Boolean, onWork: (String) -> Unit, onOnline: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (hits.works.isNotEmpty()) {
            SideNote(LocalText.overview(hits))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(WhaleDialogPolicy.TIGHT_GAP_DP.dp)) {
                for ((work, count) in hits.works.take(LocalText.WORKS)) WishPill("$work $count", active = false, action = "搜索$work") { onWork(work) }
            }
            SideNote(LocalText.ABOUT)
        }
        if (resting) WhaleButton("上网看看三家现在有什么", onOnline, Modifier.fillMaxWidth())
    }
}
