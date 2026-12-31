/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.ui.design.WhaleTone
import top.yukonga.miuix.kmp.basic.Text

private const val BRAND_NAME = "鲸变"

/**
 * 四页共用页头（第一波 2）：24sp 标题（读屏标题语义）+ 可选副标题 + 右侧状态胶囊。
 * 每一页的页头都是同一个组件，不再各写一套字号与间距。没有底栏席位的页面给 [onBack]，标题前多一颗返回。
 */
@Composable
fun WhalePageHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            // 有没有右侧胶囊，四页页头都同高：标题基线在切页时不跳。
            .heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // T-119：总线页的标题就是应用名，前面放鲸尾标志；其它页只写页名。
        if (title == BRAND_NAME) WhaleTailMark()
        if (onBack != null) WhaleIconButton(com.rvc.app.ui.design.WhaleGlyph.BACK, "返回", onBack)
        Column(Modifier.weight(1f)) {
            Text(
                title,
                Modifier.semantics { heading() },
                fontSize = GlassPalette.Compact.PageTitle.sp,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(700),
                maxLines = 1,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    fontSize = WhaleType.Micro,
                    color = GlassPalette.pageInk2(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing()
    }
}

/**
 * 四页共用的通道状态胶囊（第一波 2）：一律走 [BusStatusProjection.channelPill] 如实投影，点按打开通道抽屉。
 * 机架 / 设置页不再自拼 `halActive && !injectRunning`（仅试听时会误报「注入异常」）。
 * 自己收集状态的叶子组件：状态变化只重组这颗胶囊，不牵动整页。
 */
@Composable
fun GlobalChannelPill(vm: RvcViewModel, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val injectOpening by vm.injectOpening.collectAsStateWithLifecycle()
    val injectMode by vm.injectMode.collectAsStateWithLifecycle()
    val engineStartStatus by vm.engineStartStatus.collectAsStateWithLifecycle()
    val verdict by vm.micCheck.collectAsStateWithLifecycle()
    val pill = BusStatusProjection.channelPill(
        running = halActive,
        injectOpening = injectOpening,
        injectMode = injectMode,
        reach = verdict?.reach,
        starting = engineStartStatus != null,
    )
    com.rvc.app.ui.design.WhaleStatusPill(
        label = pill.label,
        health = pill.health,
        modifier = modifier,
        trailingGlyph = com.rvc.app.ui.design.WhaleGlyph.FORWARD,
        onClick = onClick,
    )
}

/**
 * 底栏「变声」图标右上角的运行点（第一波 2，找回旧底栏的运行指示）：正在送声为绿点，没送到为黄点，断了为红点；
 * 启动、建链、还没查清时没有结论，是灰点。叶子组件，状态变化只重组这一个点，不进底栏胶囊的逐帧图层。
 */
@Composable
fun BusTabStatusDot(vm: RvcViewModel, modifier: Modifier = Modifier) {
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val verdict by vm.micCheck.collectAsStateWithLifecycle()
    if (!halActive) return
    Box(
        modifier
            .size(7.dp)
            .clip(CircleShape)
            .background(
                when (MicCheck.lamp(verdict?.reach)) {
                    WhaleTone.OK -> GlassPalette.Ok
                    WhaleTone.WARN -> GlassPalette.Warn
                    WhaleTone.DANGER -> GlassPalette.Danger
                    else -> GlassPalette.Ink3
                },
            )
            .border(1.dp, GlassPalette.bottomNavDotRim(), CircleShape),
    )
}
