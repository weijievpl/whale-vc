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
import top.yukonga.miuix.kmp.basic.Text

/**
 * 五页共用页头（第一波 2）：28sp 标题（读屏标题语义）+ 可选副标题 + 右侧状态胶囊。
 * 总线 / 音色 / 机架 / 工坊 / 设置的页头从此是同一个组件，不再各写一套字号与间距。
 */
@Composable
fun WhalePageHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailing: @Composable () -> Unit = {},
) {
    val inset = modifier.fillMaxWidth().padding(top = 4.dp, start = 2.dp, end = 2.dp, bottom = 2.dp)
    val headingBlock: @Composable (Modifier) -> Unit = { width ->
        Row(width, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (title == "鲸变") WhaleTailMark()
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    Modifier.semantics { heading() },
                    fontSize = GlassPalette.Compact.PageTitle.sp,
                    color = GlassPalette.Ink,
                    fontWeight = FontWeight(800),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, fontSize = WhaleType.Caption, color = GlassPalette.Ink2,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    // 长通道状态与系统大字号组合时给胶囊独立一行，标题不会被剩余宽度压扁。
    androidx.compose.foundation.layout.BoxWithConstraints(inset) {
        val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
        if (fontScale > 1.16f || maxWidth < 292.dp || (title.length > 3 && maxWidth < 316.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                headingBlock(Modifier.fillMaxWidth())
                trailing()
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                headingBlock(Modifier.weight(1f))
                trailing()
            }
        }
    }
}

/**
 * 五页共用的通道状态胶囊（第一波 2）：一律走 [BusStatusProjection.channelPill] 如实投影，点按打开通道抽屉。
 * 机架 / 设置页不再自拼 `halActive && !injectRunning`（仅试听时会误报「注入异常」）。
 * 自己收集状态的叶子组件：状态变化只重组这颗胶囊，不牵动整页。
 */
@Composable
fun GlobalChannelPill(vm: RvcViewModel, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val injectOpening by vm.injectOpening.collectAsStateWithLifecycle()
    val injectRunning by vm.injectRunning.collectAsStateWithLifecycle()
    val injectMode by vm.injectMode.collectAsStateWithLifecycle()
    val injectTargets by vm.injectTargets.collectAsStateWithLifecycle()
    val engineStartStatus by vm.engineStartStatus.collectAsStateWithLifecycle()
    val pill = BusStatusProjection.channelPill(
        running = halActive,
        injectOpening = injectOpening,
        injectRunning = injectRunning,
        injectMode = injectMode,
        hasTargets = injectTargets.isNotEmpty(),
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
 * 底栏「总线」图标右上角的运行点（第一波 2，找回旧底栏的运行指示）：运行中为绿点，注入故障为红点；
 * 启动 / 建链期注入未就绪是预期状态，不误报。叶子组件，状态变化只重组这一个点，不进底栏胶囊的逐帧图层。
 */
@Composable
fun BusTabStatusDot(vm: RvcViewModel, modifier: Modifier = Modifier) {
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val injectOpening by vm.injectOpening.collectAsStateWithLifecycle()
    val injectRunning by vm.injectRunning.collectAsStateWithLifecycle()
    val injectMode by vm.injectMode.collectAsStateWithLifecycle()
    val injectTargets by vm.injectTargets.collectAsStateWithLifecycle()
    val engineStartStatus by vm.engineStartStatus.collectAsStateWithLifecycle()
    if (!halActive) return
    val fault = BusStatusProjection.heroFault(
        injectFault = BusStatusProjection.isInjectionFault(
            running = true,
            injectMode = injectMode,
            injectRunning = injectRunning,
            hasTargets = injectTargets.isNotEmpty(),
        ),
        startProgress = BusStatusProjection.startProgress(engineStartStatus, injectOpening),
    )
    Box(
        modifier
            .size(7.dp)
            .clip(CircleShape)
            .background(if (fault) GlassPalette.Danger else GlassPalette.Ok)
            .border(1.dp, GlassPalette.bottomNavDotRim(), CircleShape),
    )
}
