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
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import java.io.File
import top.yukonga.miuix.kmp.basic.Text

private val G = ModelLibraryGeometry

/** 卡片最左边的播放键。[motion] 决定旁边的声纹线画什么，[state] 是读屏念的状态。 */
internal data class VoiceKey(
    val on: Boolean,
    val description: String,
    val state: String,
    val motion: VoiceMotion,
    val onClick: () -> Unit,
)

/**
 * 音色卡：播放键、名字、一行标签、一条声纹线，右边是「更多」或「下载」。
 * 试机音色、社区导入的、自己导入的都是这一张，深浅色只换色板；社区里还没下载的用 [CommunityCard]。
 * 点卡片本体执行 [onClick]，长按等于「更多」。正在用的那张描主色边，标签写「使用中」，不只靠颜色区分。
 */
@Composable
internal fun VoiceCard(
    title: String,
    labels: String,
    onClick: () -> Unit,
    onClickLabel: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    installed: Boolean = false,
    warn: Boolean = false,
    key: VoiceKey? = null,
    /** 用户自己放的图片只垫在播放键底下，不另占地方。 */
    photo: VoicePhoto? = null,
    note: String? = null,
    onMenu: (() -> Unit)? = null,
    onDownload: (() -> Unit)? = null,
    /** 下载中：按 5% 档位的进度。 */
    progress: Int? = null,
) {
    val shape = RoundedCornerShape(GlassPalette.coverCardRadius().dp)
    val rim = if (selected) 2.dp else 1.dp
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier.fillMaxWidth().heightIn(min = G.VOICE_CARD_MIN_HEIGHT_DP.dp).clip(shape)
            .background(GlassPalette.libraryCardSurface())
            .materialEdge(shape, rim)
            .border(rim, if (selected) GlassPalette.librarySelectedRim() else GlassPalette.libraryCardRim(), shape)
            .materialPress(shape, interaction, rim)
            .combinedClickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClickLabel = onClickLabel,
                onLongClick = onMenu,
                onLongClickLabel = if (onMenu != null) "更多操作" else null,
                onClick = onClick,
            )
            .semantics {
                this.selected = selected
                if (selected) stateDescription = "使用中"
                else if (progress != null) stateDescription = "下载中 $progress%"
                else if (installed) stateDescription = "已安装"
            }
            .padding(start = if (key != null) 8.dp else 16.dp, end = if (onMenu != null) 4.dp else 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (key != null) PlayKey(key, photo)
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = GlassPalette.Ink,
                fontSize = WhaleType.Headline,
                fontWeight = FontWeight(700),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (selected) "使用中 · $labels" else labels,
                Modifier.padding(top = 2.dp),
                color = if (warn) GlassPalette.WarnInk else if (selected) GlassPalette.PrimaryInk else GlassPalette.Ink2,
                fontSize = WhaleType.Caption,
                // 下载中的这一行带百分比：等宽数字，跳档时整行不抖。
                style = WhaleType.Tabular,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            VoiceLine(
                title, key?.motion ?: VoiceMotion.Rest,
                Modifier.padding(top = 8.dp).fillMaxWidth().height(G.VOICE_LINE_HEIGHT_DP.dp).clearAndSetSemantics { },
            )
            if (note != null) Text(
                note,
                Modifier.padding(top = 8.dp),
                color = GlassPalette.Ink2,
                fontSize = WhaleType.Micro,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        when {
            progress != null -> TaskRing(progress, Modifier.padding(horizontal = 4.dp))
            onDownload != null -> ModelActionPill("下载", accent = true, onClick = onDownload)
            onMenu != null -> Box(
                Modifier.size(G.TOUCH_TARGET_DP.dp).clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = "更多操作", onClick = onMenu)
                    .semantics { contentDescription = "更多操作：$title" },
                contentAlignment = Alignment.Center,
            ) {
                WhaleGlyphIcon(WhaleGlyph.MORE, tint = GlassPalette.Ink2, size = 20.dp)
            }
        }
    }
}

/** 播放键：视觉圆 40dp，触控区 48dp。垫着用户自己的图片时压暗一层，图标在白底图片上也看得清。 */
@Composable
private fun PlayKey(key: VoiceKey, photo: VoicePhoto?) {
    Box(
        Modifier.size(G.TOUCH_TARGET_DP.dp).clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = key.description, onClick = key.onClick)
            .semantics {
                contentDescription = key.description
                stateDescription = key.state
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(G.PLAY_BUTTON_VISUAL_DP.dp).clip(CircleShape)
                .background(if (key.on) GlassPalette.libraryPlayingButtonBg() else GlassPalette.primarySoft())
                .clearAndSetSemantics { },
            contentAlignment = Alignment.Center,
        ) {
            val image = photo?.let { voicePhoto(it, G.PLAY_BUTTON_VISUAL_DP.dp) }?.takeIf { !key.on }
            if (image != null) {
                Image(image, contentDescription = null, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                Spacer(Modifier.matchParentSize().background(GlassPalette.libraryMenuButtonBg()))
            }
            WhaleGlyphIcon(
                if (key.on) WhaleGlyph.STOP else WhaleGlyph.PLAY,
                tint = if (key.on) GlassPalette.libraryPlayingButtonInk() else if (image != null) GlassPalette.libraryCoverButtonInk() else GlassPalette.Primary,
                size = 18.dp,
            )
        }
    }
}

/** 哪个音色的图片；[revision] 变了就再核对一次文件。 */
internal data class VoicePhoto(val dir: File?, val revision: Long)
