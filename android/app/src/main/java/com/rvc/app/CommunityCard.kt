/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text

/**
 * 社区里搜到的一个仓库：谁做的、是什么、从哪来、能不能用，右上角的星可以收藏。不配封面图；VoiceModels 自己做了样音的，多一条试听（[SampleBar]）。
 * 作者没写的（简介、许可、下载量）就不写，不拿套话补。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CommunityCard(
    card: ModelScopeCatalog.ModelCard,
    starred: Boolean,
    dated: Boolean,
    onStar: () -> Unit,
    /** 打开一个仓库：这一张，或者框里的哪一个。 */
    onOpen: (ModelScopeCatalog.ModelCard) -> Unit,
    /** 按下载或收藏排的时候第几名，见 [PlazaView.ranks]。 */
    rank: Int? = null,
    /** 这位作者折着的别的音色，见 [PlazaView.folds]。 */
    fold: CommunityRanking.Fold? = null,
    onFold: () -> Unit = {},
    /** 听这一张、或者框里哪一个的样音。 */
    onListen: (ModelScopeCatalog.ModelCard) -> Unit = {},
) {
    val shape = RoundedCornerShape(GlassPalette.coverCardRadius().dp)
    val interaction = remember { MutableInteractionSource() }
    Column(
        Modifier.fillMaxWidth().heightIn(min = ModelLibraryGeometry.VOICE_CARD_MIN_HEIGHT_DP.dp).clip(shape)
            .background(GlassPalette.libraryCardBrush())
            .materialEdge(shape, 1.dp)
            .border(1.dp, GlassPalette.libraryCardRimBrush(), shape)
            .materialPress(shape, interaction, 1.dp)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, role = Role.Button, onClickLabel = openLabel(card), onClick = { onOpen(card) })
            .padding(start = 14.dp, top = 8.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AuthorFace(card)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val title = remember(card) { VoiceTitles(card).ofRepo().text }
                Text(
                    title, color = GlassPalette.Ink, fontSize = WhaleType.Headline, fontWeight = FontWeight(700),
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(card.by, color = GlassPalette.Ink2, fontSize = WhaleType.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            if (rank != null) {
                HueTag("#$rank", CommunityHue.ROSE)
                Spacer(Modifier.width(4.dp))
            }
            HueTag(card.source.label, card.source.hue)
            StarKey(starred, card.displayName ?: card.name, onStar)
        }
        val intro = remember(card) { CommunityCardText.intro(card) }
        if (intro != null) Text(intro, Modifier.padding(end = 14.dp), color = GlassPalette.Ink2, fontSize = WhaleType.Callout, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val tags = remember(card, dated) { CommunityCardText.tags(card, dated) }
        FlowRow(Modifier.padding(end = 14.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            tags.forEach { HueTag(it.text, it.hue) }
        }
        SampleBar(card, { onListen(card) }, Modifier.padding(end = 14.dp))
        if (fold != null) FoldedVoices(fold, dated, onFold, onOpen, onListen)
    }
}

private fun openLabel(card: ModelScopeCatalog.ModelCard) = if (card.outside) "到浏览器里打开原页" else "查看仓库文件"

/** 「这位作者还有几个」，点开就在按钮底下的框里摆出来：列表别处不会再有，也不夹着别人的。 */
@Composable
private fun FoldedVoices(fold: CommunityRanking.Fold, dated: Boolean, onFold: () -> Unit, onOpen: (ModelScopeCatalog.ModelCard) -> Unit, onListen: (ModelScopeCatalog.ModelCard) -> Unit) {
    val still = LocalGlassReduceMotion.current
    Column {
        ModelActionPill(CommunityCardText.fold(fold), onClick = onFold)
        AnimatedVisibility(
            visible = fold.open,
            enter = if (still) fadeIn(snap()) else expandVertically() + fadeIn(),
            exit = if (still) fadeOut(snap()) else shrinkVertically() + fadeOut(),
        ) {
            var room by rememberSaveable(fold.author) { mutableIntStateOf(CommunityRanking.BOX) }
            Column(
                Modifier.padding(top = 8.dp, end = 14.dp).fillMaxWidth().clip(WhaleRadius.Medium).background(GlassPalette.neutralFill())
                    // 点在行与行的缝里不算点了外面那张卡。
                    .pointerInput(Unit) { detectTapGestures { } },
            ) {
                fold.rest.take(room).forEachIndexed { index, card ->
                    key(card.key) {
                        if (index > 0) WhaleHairline(Modifier.padding(horizontal = 10.dp))
                        FoldedVoice(card, dated, { onListen(card) }) { onOpen(card) }
                        SampleMore(card, Modifier.padding(start = 10.dp, end = 10.dp, bottom = 8.dp))
                    }
                }
                val left = fold.count - room
                if (left > 0) Row(Modifier.padding(horizontal = 10.dp)) { ModelActionPill(CommunityCardText.foldMore(left), onClick = { room += CommunityRanking.BOX }) }
            }
        }
    }
}

/** 框里的一个音色：一枚声纹、名字和一行说明。同一位作者的，不用每行再写一遍是谁。 */
@Composable
private fun FoldedVoice(card: ModelScopeCatalog.ModelCard, dated: Boolean, onListen: () -> Unit, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
            .clickable(role = Role.Button, onClickLabel = openLabel(card), onClick = onOpen)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RepoBadge(card, 28.dp)
        Spacer(Modifier.width(10.dp))
        val title = remember(card) { VoiceTitles(card).ofRepo().text }
        Column(Modifier.weight(1f)) {
            Text(title, color = GlassPalette.Ink, fontSize = WhaleType.Callout, fontWeight = FontWeight(600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            val brief = remember(card, dated) { CommunityCardText.brief(card, dated) }
            if (brief != null) Text(brief, color = GlassPalette.Ink2, fontSize = WhaleType.Micro, style = WhaleType.Tabular, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        SampleKey(card, title, onListen)
    }
}

/** 作者的公开头像；还没取到、取不到、本来就没设的，画一枚说明是哪一类声音的徽章。名字就写在旁边，这里不重复朗读。 */
@Composable
private fun AuthorFace(card: ModelScopeCatalog.ModelCard) {
    val faces = AuthorFaces.of(LocalContext.current)
    val side = 36.dp
    // 按 48dp 解码，原图再大也只占这么点内存。
    val targetPx = with(LocalDensity.current) { 48.dp.roundToPx() }
    val url = card.avatarUrl
    val request = remember(url, targetPx) { CoverRequest(url, targetPx) }
    val face by key(url) { faces.observe(request, 0L) }
    val image = face.image
    if (image != null) Image(image, contentDescription = null, modifier = Modifier.size(side).clip(CircleShape), contentScale = ContentScale.Crop)
    else RepoBadge(card, side)
}

/** 小标签：淡底深字，字数不定，放不下就换行，单个太长才省略。 */
@Composable
internal fun HueTag(text: String, hue: CommunityHue) {
    Text(
        text,
        Modifier.clip(GlassPalette.PillShape).background(GlassPalette.communitySoft(hue)).padding(horizontal = 8.dp, vertical = 2.dp),
        color = GlassPalette.communityInk(hue),
        fontSize = WhaleType.Micro,
        style = WhaleType.Tabular,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
