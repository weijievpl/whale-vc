/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text

/**
 * 社区里搜到的一个仓库：谁做的、是什么、从哪来、能不能用，右上角的星可以收藏。不配封面图，也没有播放键——还没下载，没有可放的声音。
 * 作者没写的（简介、许可、下载量）就不写，不拿套话补。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CommunityCard(
    card: ModelScopeCatalog.ModelCard,
    starred: Boolean,
    dated: Boolean,
    onStar: () -> Unit,
    onClick: () -> Unit,
    /** 按下载或收藏排的时候第几名，见 [PlazaView.ranks]。 */
    rank: Int? = null,
) {
    val shape = RoundedCornerShape(GlassPalette.coverCardRadius().dp)
    val interaction = remember { MutableInteractionSource() }
    val author = card.author ?: card.namespace
    Column(
        Modifier.fillMaxWidth().heightIn(min = ModelLibraryGeometry.VOICE_CARD_MIN_HEIGHT_DP.dp).clip(shape)
            .background(GlassPalette.libraryCardSurface())
            .materialEdge(shape, 1.dp)
            .border(1.dp, GlassPalette.libraryCardRim(), shape)
            .materialPress(shape, interaction, 1.dp)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, role = Role.Button, onClickLabel = "查看仓库文件", onClick = onClick)
            .padding(start = 16.dp, top = 8.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AuthorFace(author, card.avatarUrl)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val title = remember(card) { VoiceTitles(card).ofRepo().text }
                Text(
                    title, color = GlassPalette.Ink, fontSize = WhaleType.Headline, fontWeight = FontWeight(700),
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(author, color = GlassPalette.Ink2, fontSize = WhaleType.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
        if (intro != null) Text(intro, Modifier.padding(end = 16.dp), color = GlassPalette.Ink2, fontSize = WhaleType.Callout, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val tags = remember(card, dated) { CommunityCardText.tags(card, dated) }
        FlowRow(Modifier.padding(end = 16.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            tags.forEach { HueTag(it.text, it.hue) }
        }
    }
}

/** 作者的公开头像；还没取到、取不到、本来就没设的，画一个低饱和的首字圆标。名字就写在旁边，这里不重复朗读。 */
@Composable
private fun AuthorFace(name: String, url: String?) {
    val faces = AuthorFaces.of(LocalContext.current)
    val side = 40.dp
    // 按 48dp 解码，原图再大也只占这么点内存。
    val targetPx = with(LocalDensity.current) { 48.dp.roundToPx() }
    val request = remember(url, targetPx) { CoverRequest(url, targetPx) }
    val face by key(url) { faces.observe(request, 0L) }
    val image = face.image
    if (image != null) {
        Image(image, contentDescription = null, modifier = Modifier.size(side).clip(CircleShape), contentScale = ContentScale.Crop)
        return
    }
    val hue = AuthorFacePolicy.hue(name)
    Box(
        Modifier.size(side).clip(CircleShape).background(GlassPalette.communitySoft(hue)).clearAndSetSemantics { },
        contentAlignment = Alignment.Center,
    ) {
        Text(AuthorFacePolicy.letter(name), color = GlassPalette.communityInk(hue), fontSize = WhaleType.Headline, fontWeight = FontWeight(700))
    }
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
