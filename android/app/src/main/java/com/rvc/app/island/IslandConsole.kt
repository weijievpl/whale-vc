/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import android.content.Context
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.rvc.app.AppAudioPreview
import com.rvc.app.GlassPalette
import com.rvc.app.LocalGlassReduceMotion
import com.rvc.app.WhaleRadius
import com.rvc.app.WhaleType
import com.rvc.app.drawCached
import com.rvc.app.isolateRedraw
import com.rvc.app.soundboard.SoundPadPlayer
import com.rvc.app.soundboard.SoundPadPolicy
import com.rvc.app.soundboard.SoundboardLibrary
import com.rvc.app.soundboard.SoundboardMode
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleHaptic
import com.rvc.app.ui.design.WhaleTitaniumEasterEggHost
import com.rvc.app.ui.design.WhaleTone
import com.rvc.app.ui.design.rememberWhaleHaptics
import top.yukonga.miuix.kmp.basic.Text

/** 当前应显示的状态行：未过期的瞬态通知优先，过期后由一次性定时器 compare-and-clear。 */
@Composable
private fun islandStatusLine(state: IslandSnapshot): String {
    val notice = state.notice
    LaunchedEffect(notice?.seq) {
        if (notice != null) {
            kotlinx.coroutines.delay(IslandNoticePolicy.remainingMs(notice, android.os.SystemClock.uptimeMillis()))
            IslandStateBus.clearNotice(notice.seq)
        }
    }
    return IslandNoticePolicy.displayText(state, android.os.SystemClock.uptimeMillis())
}

/** TalkBack 读出的运行状态，与视觉圆点颜色一一对应。 */
internal fun islandStateDescription(state: IslandSnapshot): String = when {
    state.bypass -> "原声保命中"
    state.engineRunning && state.lamp == WhaleTone.WARN -> "变声运行中，还没送到对方"
    state.engineRunning && state.lamp == WhaleTone.DANGER -> "变声运行中，对方听不到变声"
    state.engineRunning -> "变声运行中"
    else -> "待命"
}

/** 状态点：胶囊和控制台同一套颜色。绿色只给真的在送声的时候，没查清是灰的。 */
private fun islandDot(state: IslandSnapshot): Color = when {
    state.bypass -> GlassPalette.IslandDotBypass
    !state.engineRunning -> GlassPalette.IslandConsoleText2
    state.lamp == WhaleTone.OK -> GlassPalette.IslandDotLive
    state.lamp == WhaleTone.WARN -> GlassPalette.IslandDotBypass
    state.lamp == WhaleTone.DANGER -> GlassPalette.Danger
    else -> GlassPalette.IslandConsoleText2
}

/**
 * 点一下音效：变声进行中就混进变声后的声音；没开变声时混音器没有人来取数据，改在本机放一遍，并说明对方听不到。
 */
private fun playIslandPad(context: Context, slot: Int, duck: Boolean) {
    val library = SoundboardLibrary.get(context)
    when (SoundPadPolicy.onTap(library.isLoaded(slot), AppAudioPreview.isRunning())) {
        SoundPadPolicy.Tap.MIX -> {
            SoundPadPlayer.stop()
            library.play(slot, if (duck) SoundboardMode.DUCK else SoundPadPolicy.modeOf(library.duckMask.value, slot))
        }
        SoundPadPolicy.Tap.LOCAL -> library.clip(slot)?.let { clip ->
            SoundPadPlayer.play(slot, clip) { IslandStateBus.notify(it) }
            IslandStateBus.notify("没在变声，只有你自己听得到")
        }
        SoundPadPolicy.Tap.IMPORT -> Unit
    }
}

/**
 * 展开的控制台（T-120）。窗口大小从头到尾不变，看得见的外形由 [motion] 的进度推出来：从胶囊长成整块，收起时缩回胶囊。
 * [panelWidthPx] 是窗口宽度；[onCapsuleMeasured] 把胶囊那一份内容的真实大小告诉宿主，缩回去时才能与胶囊窗口重合。
 *
 * T-129 收成两行：启停、音色名、「收起」一行，两个状态块与横滑的音色一行；装了音效才有第三行。
 * 这一整块会提前排好、藏着待命（见 [IslandPrewarmPolicy]），所以真正展开时才当成新面板报给读屏。
 */
@Composable
internal fun IslandConsole(
    motion: IslandMotion,
    seed: () -> IslandSeed,
    panelWidthPx: Int,
    grip: IslandGrip,
    onMoveTo: (IslandPlacementPolicy.Spot) -> Unit,
    onCapsuleMeasured: (IntSize) -> Unit,
    holeGapDp: Float,
    sideColumnDp: Float,
    onCommand: (IslandCommand) -> Unit = IslandStateBus::command,
) {
    val state by IslandStateBus.snapshot.collectAsState()
    val statusLine = islandStatusLine(state)
    val soundSlots by SoundboardLibrary.slots.collectAsState()
    val context = LocalContext.current
    val haptics = rememberWhaleHaptics()
    val open = state.expanded

    WhaleTitaniumEasterEggHost(
        modifier = Modifier.fillMaxWidth().semantics { if (open) paneTitle = "鲸变灵动岛控制台" },
        enabled = !LocalGlassReduceMotion.current,
        surface = Modifier.islandShell(motion, seed, radiusDp = IslandConsoleLayout.RADIUS_DP, panel = true),
    ) {
        // 贴着挖孔的那一刻要与胶囊窗口一模一样，所以胶囊上的内容这里也摆一份，外形一撑开就淡掉。
        IslandCapsuleFace(
            state,
            microDot = IslandTriggerPolicy.isMicroDot(state.triggerMode),
            holeGapDp = holeGapDp,
            sideColumnDp = sideColumnDp,
            live = false,
            faded = true,
            modifier = Modifier
                .onSizeChanged(onCapsuleMeasured)
                .graphicsLayer {
                    translationX = IslandMorph.centerX(motion.form, panelWidthPx.toFloat(), seed()) - size.width / 2f
                    alpha = IslandMorph.seedAlpha(motion.form)
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }
                .clearAndSetSemantics {},
        )
        Box(
            Modifier.fillMaxWidth().graphicsLayer {
                alpha = IslandMorph.contentAlpha(motion.form)
                compositingStrategy = CompositingStrategy.ModulateAlpha
            },
        ) {
            Column(
                Modifier.padding(top = IslandConsoleLayout.HEADER_TOP_DP.dp, bottom = IslandConsoleLayout.BOTTOM_DP.dp),
                verticalArrangement = Arrangement.spacedBy(IslandConsoleLayout.ROW_GAP_DP.dp),
            ) {
                // 主层级：左侧大号圆形启停主按钮，中间音色名 + 状态，右侧 ≥48dp 的「收起」。
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = IslandConsoleLayout.PADDING_DP.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IslandEngineButton(running = state.engineRunning, live = islandDot(state), stateText = islandStateDescription(state)) {
                        haptics.perform(WhaleHaptic.HOLD)
                        onCommand(IslandCommand.ToggleEngine)
                    }
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            state.voiceName,
                            fontSize = WhaleType.Headline,
                            fontWeight = FontWeight.SemiBold,
                            color = GlassPalette.IslandConsoleText,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.padding(end = 8.dp).size(IslandCapsuleLayout.DOT_DP.dp).clip(CircleShape).background(islandDot(state)))
                            Text(
                                statusLine,
                                fontSize = WhaleType.Caption,
                                color = GlassPalette.IslandConsoleText2,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Column(
                        Modifier
                            .width(IslandConsoleLayout.CLOSE_WIDTH_DP.dp)
                            .heightIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
                            .clip(WhaleRadius.Medium)
                            .clickable(role = Role.Button, onClickLabel = "收起灵动岛") { onCommand(IslandCommand.SetExpanded(false)) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        WhaleGlyphIcon(WhaleGlyph.COLLAPSE, tint = GlassPalette.IslandConsoleText, size = 18.dp)
                        Text("收起", fontSize = WhaleType.Micro, color = GlassPalette.IslandConsoleText2, maxLines = 1, softWrap = false)
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(start = IslandConsoleLayout.PADDING_DP.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 「原声保命」用独立的琥珀警示色，耳返用主色；固定在左边，滑音色时不会跟着跑掉。
                    IslandToggleTile(
                        glyph = WhaleGlyph.MIC,
                        name = IslandConsoleLayout.BYPASS_SHORT,
                        label = IslandConsoleLayout.bypassLabel(state.bypass),
                        on = state.bypass,
                        warning = true,
                        stateText = IslandConsoleLayout.bypassStateDescription(state.bypass),
                    ) {
                        haptics.perform(WhaleHaptic.HOLD)
                        onCommand(IslandCommand.ToggleBypass)
                    }
                    Spacer(Modifier.width(4.dp))
                    IslandToggleTile(
                        glyph = WhaleGlyph.HEADPHONES,
                        name = IslandConsoleLayout.EARBACK_SHORT,
                        label = IslandConsoleLayout.earbackLabel(state.earbackEnabled),
                        on = state.earbackEnabled,
                        warning = false,
                        stateText = IslandConsoleLayout.earbackStateDescription(state.earbackEnabled),
                    ) {
                        haptics.toggled(!state.earbackEnabled)
                        onCommand(IslandCommand.SetEarbackEnabled(!state.earbackEnabled))
                    }
                    // 音色：左右滑到面板边缘才被裁掉，看得出还有更多。
                    if (state.voiceRoles.isNotEmpty()) {
                        val using = state.voiceRoles.indexOfFirst { (id, name) -> id == state.voiceName || name == state.voiceName }
                        val chips = rememberLazyListState(initialFirstVisibleItemIndex = using.coerceAtLeast(0))
                        // 藏着待命的时候可能换过音色：每次展开都直接停在正在用的那一个。
                        LaunchedEffect(open) { if (open && using >= 0) chips.scrollToItem(using) }
                        Spacer(Modifier.padding(horizontal = 8.dp).size(width = 1.dp, height = 24.dp).background(GlassPalette.IslandConsolePillBorder))
                        LazyRow(
                            Modifier.weight(1f),
                            state = chips,
                            contentPadding = PaddingValues(end = IslandConsoleLayout.PADDING_DP.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(state.voiceRoles) { (id, name) ->
                                val selected = id == state.voiceName || name == state.voiceName
                                ActionPill(name, selected = selected, selectable = true) {
                                    haptics.picked(already = selected)
                                    onCommand(IslandCommand.SelectVoice(id))
                                }
                            }
                        }
                    }
                }
                // 零假交互：只渲染真正装载了音频的槽；一个都没有时整行不占地方，也不摆提示去挡游戏画面。
                val loadedEffects = soundSlots.filterNotNull()
                if (loadedEffects.isNotEmpty()) Row(
                    Modifier.fillMaxWidth().padding(horizontal = IslandConsoleLayout.PADDING_DP.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    loadedEffects.forEach { effect ->
                        PadPill(
                            effect.name,
                            Modifier.weight(1f, fill = false),
                            onPlay = {
                                haptics.perform(WhaleHaptic.PICK)
                                playIslandPad(context, effect.slot, duck = false)
                            },
                            onDuck = {
                                haptics.perform(WhaleHaptic.HOLD)
                                playIslandPad(context, effect.slot, duck = true)
                            },
                        )
                    }
                }
            }
            IslandHandle(grip, onMoveTo, Modifier.align(Alignment.TopCenter))
        }
    }
}

/** 收起态胶囊：点一下展开，按住能拖；出现时从挖孔里长出来，自动隐藏时缩回挖孔。 */
@Composable
internal fun IslandCollapsedCapsule(
    motion: IslandMotion,
    seed: () -> IslandSeed,
    grip: IslandGrip,
    microDot: Boolean,
    /** 【第三波 6b】中间挖孔留空宽度（宿主按物理挖孔算出）。 */
    holeGapDp: Float,
    /** 左右两栏的共同宽度（宿主按状态栏安全线与挖孔位置算出）：两栏等宽，胶囊中心即挖孔中心。 */
    sideColumnDp: Float,
    onCommand: (IslandCommand) -> Unit = IslandStateBus::command,
) {
    val state by IslandStateBus.snapshot.collectAsState()
    val statusLine = islandStatusLine(state)
    val reduceMotion = LocalGlassReduceMotion.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    // 只记「手指在不在上面」：按下与松开各变一次，拖动途中不重组。
    var touching by remember { mutableStateOf(false) }
    var autoFaded by remember { mutableStateOf(false) }
    LaunchedEffect(microDot, touching, state.voiceName, statusLine, state.engineRunning, state.bypass, state.expanded) {
        autoFaded = false
        if (!microDot && !touching && !state.expanded) {
            kotlinx.coroutines.delay(IslandRestingAlphaPolicy.IDLE_DELAY_MS)
            autoFaded = true
        }
    }
    val restingAlpha = animateFloatAsState(
        targetValue = IslandRestingAlphaPolicy.targetAlpha(state.expanded, microDot, if (autoFaded) IslandRestingAlphaPolicy.IDLE_DELAY_MS else 0L),
        animationSpec = if (reduceMotion) snap() else tween(durationMillis = 220),
        label = "island-resting-alpha",
    )
    Box(
        Modifier
            .islandShell(motion, seed, radiusDp = IslandCapsuleLayout.RADIUS_DP, panel = false, restingAlpha = { restingAlpha.value })
            // 收起态只靠 pointerInput 时 TalkBack 无法读出也无法激活；这里补齐按钮语义与快捷操作。
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "鲸变灵动岛，${state.voiceName}，$statusLine"
                stateDescription = islandStateDescription(state)
                onClick(label = "展开") {
                    onCommand(IslandCommand.SetExpanded(true))
                    true
                }
                customActions = listOf(
                    CustomAccessibilityAction(if (state.engineRunning) "停止变声" else "启动变声") {
                        onCommand(IslandCommand.ToggleEngine); true
                    },
                    CustomAccessibilityAction(if (state.bypass) "恢复变声" else "原声保命") {
                        onCommand(IslandCommand.ToggleBypass); true
                    },
                )
            }
            .pointerInput(microDot, touchSlop) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var dragging = false
                    touching = true
                    grip.press()
                    try {
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                // 被系统取消的手势也走到这里，但它已被标成处理过，不当成点按。
                                if (!dragging && !change.isConsumed && !microDot && IslandTriggerPolicy.acceptsTouch(state.triggerMode)) {
                                    onCommand(IslandCommand.TriggerToggle(IslandTriggerSource.TOUCH))
                                }
                                break
                            }
                            if (!dragging && (change.position - down.position).getDistance() > touchSlop) {
                                dragging = true
                                grip.drag()
                            }
                            if (dragging) change.consume()
                        }
                    } finally {
                        touching = false
                        grip.release()
                    }
                }
            },
    ) {
        IslandCapsuleFace(
            state,
            microDot = microDot,
            holeGapDp = holeGapDp,
            sideColumnDp = sideColumnDp,
            live = true,
            faded = autoFaded,
            modifier = Modifier.graphicsLayer {
                alpha = IslandMorph.contentAlpha(motion.form)
                compositingStrategy = CompositingStrategy.ModulateAlpha
            },
        )
    }
}

/**
 * 胶囊上的内容。胶囊窗口与控制台窗口贴着挖孔的那一刻画的是同一份，两扇窗口才能换手而看不出来。
 * [live] = false 时电平柱静止，也不监听亮灭屏。
 */
@Composable
private fun IslandCapsuleFace(
    state: IslandSnapshot,
    microDot: Boolean,
    holeGapDp: Float,
    sideColumnDp: Float,
    live: Boolean,
    faded: Boolean,
    modifier: Modifier = Modifier,
) {
    if (microDot) {
        // 仅音量键模式的隐身小点：呼吸只在图层里改透明度，不重组。
        val breath = if (live && !LocalGlassReduceMotion.current) {
            rememberInfiniteTransition(label = "island-micro-dot").animateFloat(
                initialValue = 0.55f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(animation = tween(900), repeatMode = RepeatMode.Reverse),
                label = "island-micro-dot-alpha",
            )
        } else null
        Box(
            modifier
                .size(IslandCapsuleLayout.MICRO_DOT_DP.dp)
                .graphicsLayer {
                    alpha = breath?.value ?: 0.85f
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }
                .background(GlassPalette.IslandConsoleText, CircleShape),
        )
        return
    }
    Row(
        modifier.padding(horizontal = IslandCapsuleLayout.PADDING_DP.dp, vertical = IslandCapsuleLayout.PADDING_VERTICAL_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(IslandCapsuleLayout.SPACING_DP.dp),
    ) {
        // 【第三波 6b】左栏：状态点 + 音色名。softWrap = false：只设 maxLines = 1 时，
        // 中文断行器先在「科比|man」之间折行、再给第一行加省略号，只剩「科…」；现在省略号作用在整串上。
        Row(Modifier.width(sideColumnDp.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(IslandCapsuleLayout.DOT_DP.dp).clip(CircleShape).background(islandDot(state)))
            Spacer(Modifier.width((IslandCapsuleLayout.DOT_WITH_GAP_DP - IslandCapsuleLayout.DOT_DP).dp))
            Text(
                state.voiceName,
                fontSize = WhaleType.Callout,
                color = GlassPalette.IslandConsoleText,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // 中间按物理挖孔留空：摄像头永远落在空白里，不压文字。
        Spacer(Modifier.width(holeGapDp.dp))
        // 右栏：与左栏等宽，3 柱实时电平贴外缘（≤20Hz，只在绘制阶段读取）。
        Box(Modifier.width(sideColumnDp.dp), contentAlignment = Alignment.CenterEnd) {
            IslandLevelMeter(running = state.engineRunning, faded = faded, live = live)
        }
    }
}

/** 音色 / 动作胶囊：看得见的是一枚矮胶囊，热区 ≥48dp。 */
@Composable
private fun ActionPill(label: String, selected: Boolean = false, selectable: Boolean = false, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .heightIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
            .widthIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
            .clickable(interactionSource = interaction, indication = null, role = if (selectable) Role.Tab else Role.Button, onClick = onClick)
            .then(if (selectable) Modifier.semantics { this.selected = selected } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        PillFace(label, selected, interaction)
    }
}

/** 音效胶囊：点一下播放，按住则压低人声播放。 */
@Composable
private fun PadPill(name: String, modifier: Modifier, onPlay: () -> Unit, onDuck: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier
            .heightIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
            .widthIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClickLabel = "播放音效",
                onLongClickLabel = "压低人声播放",
                onLongClick = onDuck,
                onClick = onPlay,
            ),
        contentAlignment = Alignment.Center,
    ) {
        PillFace(name, selected = false, interaction, glyph = WhaleGlyph.MUSIC)
    }
}

/**
 * 胶囊看得见的那一块。选中的那枚不铺主色底（深色玻璃上会发棕，T-129），改用主色描边、主色字和一枚小圆点。
 */
@Composable
private fun PillFace(label: String, selected: Boolean, interaction: MutableInteractionSource, glyph: WhaleGlyph? = null) {
    val ink = if (selected) GlassPalette.IslandAccentInk else GlassPalette.IslandConsoleText
    Row(
        Modifier
            .heightIn(min = IslandConsoleLayout.PILL_HEIGHT_DP.dp)
            .widthIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
            .clip(WhaleRadius.Pill)
            .background(GlassPalette.IslandConsolePillBg)
            .indication(interaction, LocalIndication.current)
            .border(1.dp, if (selected) ink else GlassPalette.IslandConsolePillBorder, WhaleRadius.Pill)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
    ) {
        if (glyph != null) WhaleGlyphIcon(glyph, tint = GlassPalette.IslandConsoleText2, size = 14.dp)
        if (selected) Box(Modifier.size(IslandCapsuleLayout.DOT_DP.dp).clip(CircleShape).background(ink))
        Text(
            label,
            fontSize = WhaleType.Callout,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = ink,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 【第三波 6b】收起态右栏 3 柱实时电平。只在变声运行中、亮屏、胶囊未淡出时以 ≤20Hz 只读
 * AppAudioPreview 的 @Volatile 输入电平（不碰音频线程），写进预分配的三柱数组后只递增一个绘制节拍；
 * 节拍只在 drawBehind 里读取：每次只重绘这块 18×14dp 的小画布（自成一层，不带着整颗胶囊重录），不重组。灭屏 / 淡出 / 停止时零循环。
 */
@Composable
private fun IslandLevelMeter(running: Boolean, faded: Boolean, live: Boolean) {
    val context = LocalContext.current
    var screenOn by remember {
        mutableStateOf(context.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false)
    }
    if (live) androidx.compose.runtime.DisposableEffect(context) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                screenOn = intent?.action != android.content.Intent.ACTION_SCREEN_OFF
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_SCREEN_ON)
            addAction(android.content.Intent.ACTION_SCREEN_OFF)
        }
        // 亮 / 灭屏是受保护的系统广播，其它应用无法伪造；注册方式与音量键桥一致（T+ 显式声明导出标志）。
        val registered = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, android.content.Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(receiver, filter)
            }
        }.isSuccess
        onDispose { if (registered) runCatching { context.unregisterReceiver(receiver) } }
    }
    val bars = remember { FloatArray(IslandMeterPolicy.BARS) }
    val tick = remember { mutableIntStateOf(0) }
    val active = live && IslandMeterPolicy.shouldAnimate(running, faded, microDot = false, screenOn = screenOn)
    LaunchedEffect(active) {
        if (!active) {
            bars.fill(0f)
            tick.intValue++
            return@LaunchedEffect
        }
        while (true) {
            IslandMeterPolicy.step(bars, com.rvc.app.AppAudioPreview.inputLevel)
            tick.intValue++
            kotlinx.coroutines.delay(IslandMeterPolicy.INTERVAL_MS)
        }
    }
    val ink = if (running) GlassPalette.IslandAccentInk else GlassPalette.IslandConsoleText.copy(alpha = 0.45f)
    Spacer(
        Modifier.size(width = 18.dp, height = 14.dp).isolateRedraw().drawBehind {
            tick.intValue // 绘制阶段读取：只重绘这块小画布
            val barW = size.width / 5f
            for (i in 0 until IslandMeterPolicy.BARS) {
                val h = size.height * IslandMeterPolicy.barFraction(bars[i])
                drawRoundRect(
                    color = ink,
                    topLeft = Offset(barW * (i * 2), (size.height - h) / 2f),
                    size = Size(barW, h),
                    cornerRadius = CornerRadius(barW / 2f),
                )
            }
        },
    )
}

private data class EngineMark(val running: Boolean, val ink: Color)

private val EngineMarkDraw: CacheDrawScope.(EngineMark) -> DrawResult = { mark ->
    val w = size.width
    val h = size.height
    val corner = CornerRadius(w * .12f)
    val play = Path().apply {
        moveTo(w * .30f, h * .16f)
        lineTo(w * .86f, h * .50f)
        lineTo(w * .30f, h * .84f)
        close()
    }
    onDrawBehind {
        if (mark.running) drawRoundRect(mark.ink, Offset(w * .2f, h * .2f), Size(w * .6f, h * .6f), corner)
        else drawPath(play, mark.ink)
    }
}

/**
 * 一枚会发光的圆盘（T-129）：[fill] 是盘面，[rim] 是盘边一圈细线，[glow] 贴着盘边最浓、往外匀着淡到没有；不发光时传透明色。
 * 光只是一支径向渐变，不模糊、不离屏，盘面底下不垫光，图标才清楚。光会画到自己的格子外面，所以别在外层裁切它。
 */
private data class Lamp(val fill: Color, val rim: Color, val glow: Color, val discDp: Float, val glowDp: Float)

private val LampDraw: CacheDrawScope.(Lamp) -> DrawResult = { lamp ->
    val disc = lamp.discDp.dp.toPx() / 2f
    val reach = lamp.glowDp.dp.toPx()
    val middle = Offset(size.width / 2f, size.height / 2f)
    val dark = lamp.glow.copy(alpha = 0f)
    val from = disc / reach
    val halo = Brush.radialGradient(0f to dark, from to dark, from to lamp.glow, 1f to dark, center = middle, radius = reach)
    val line = 1.dp.toPx()
    val edge = Stroke(line)
    onDrawBehind {
        if (lamp.glow.alpha > 0f) drawCircle(halo, reach, middle)
        drawCircle(lamp.fill, disc, middle)
        drawCircle(lamp.rim, disc - line / 2f, middle, style = edge)
    }
}

/** 【第三波 6c】大号圆形启停主按钮：停止态主色实心 + 播放三角，运行态圆环 + 停止方块，颜色跟状态点走（[live]）；读屏报告动作与运行状态。 */
@Composable
private fun IslandEngineButton(running: Boolean, live: Color, stateText: String, onClick: () -> Unit) {
    val label = IslandConsoleLayout.mainButtonLabel(running)
    val tone = if (running) live else GlassPalette.Primary
    val glyph = if (running) live else GlassPalette.islandOnAccent()
    val lamp = Lamp(
        fill = if (running) tone.copy(alpha = GlassPalette.ISLAND_RUNNING_ALPHA) else tone,
        rim = if (running) tone else GlassPalette.IslandAccentInk,
        glow = tone.copy(alpha = GlassPalette.ISLAND_GLOW_ALPHA),
        discDp = IslandConsoleLayout.MAIN_DISC_DP,
        glowDp = IslandConsoleLayout.MAIN_BUTTON_DP / 2f,
    )
    Box(
        Modifier
            .size(IslandConsoleLayout.MAIN_BUTTON_DP.dp)
            .clip(CircleShape)
            .drawCached(lamp, LampDraw)
            .clickable(role = Role.Button, onClickLabel = label) { onClick() }
            .semantics {
                contentDescription = label
                stateDescription = stateText
            },
        contentAlignment = Alignment.Center,
    ) {
        Spacer(Modifier.size(20.dp).drawCached(EngineMark(running, glyph), EngineMarkDraw))
    }
}

/**
 * 图标 + 两个字的状态块（T-129，取代原来两条占满整行的大色块）：关着是一枚安静的玻璃圆盘，开着圆盘亮起、向外透一圈柔光。
 * 按开关（Role.Switch）朗读并报告状态，读屏念完整的 [label]。warning = true 为「原声保命」：
 * 图标常年是琥珀警示色，开启时整枚圆盘亮琥珀，与普通开关一眼区分。
 */
@Composable
private fun IslandToggleTile(
    glyph: WhaleGlyph,
    name: String,
    label: String,
    on: Boolean,
    warning: Boolean,
    stateText: String,
    onToggle: () -> Unit,
) {
    val accent = if (warning) GlassPalette.IslandDotBypass else GlassPalette.Primary
    val ink = when {
        on -> if (warning) GlassPalette.IslandOnBypass else GlassPalette.islandOnAccent()
        warning -> accent
        else -> GlassPalette.IslandConsoleText2
    }
    val lamp = Lamp(
        fill = if (on) accent else GlassPalette.IslandConsolePillBg,
        rim = if (!on) GlassPalette.IslandConsolePillBorder else if (warning) accent else GlassPalette.IslandAccentInk,
        glow = accent.copy(alpha = if (on) GlassPalette.ISLAND_GLOW_ALPHA else 0f),
        discDp = IslandConsoleLayout.TILE_DISC_DP,
        glowDp = IslandConsoleLayout.TILE_GLOW_DP,
    )
    // 整块都能点，按下的反馈只落在圆盘上；整块不裁切，光晕才不会被切出一道边。
    val interaction = remember { MutableInteractionSource() }
    Column(
        Modifier
            .size(width = IslandConsoleLayout.TILE_WIDTH_DP.dp, height = IslandConsoleLayout.MIN_TOUCH_DP.dp)
            .toggleable(value = on, role = Role.Switch, interactionSource = interaction, indication = null, onValueChange = { onToggle() })
            .semantics {
                contentDescription = label
                stateDescription = stateText
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(IslandConsoleLayout.TILE_LABEL_GAP_DP.dp, Alignment.CenterVertically),
    ) {
        Box(
            Modifier
                .size(IslandConsoleLayout.TILE_DISC_DP.dp)
                .drawCached(lamp, LampDraw)
                .clip(CircleShape)
                .indication(interaction, LocalIndication.current),
            contentAlignment = Alignment.Center,
        ) {
            WhaleGlyphIcon(glyph, tint = ink, size = 16.dp)
        }
        Text(
            name,
            fontSize = WhaleType.Micro,
            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
            color = if (on) GlassPalette.IslandConsoleText else GlassPalette.IslandConsoleText2,
            modifier = Modifier.clearAndSetSemantics {},
            maxLines = 1,
            softWrap = false,
        )
    }
}
