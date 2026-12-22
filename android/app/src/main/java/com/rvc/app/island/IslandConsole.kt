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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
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
import com.rvc.app.ui.design.WhaleTitaniumEasterEggHost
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
    state.engineRunning -> "变声运行中"
    else -> "待命"
}

/** 状态点：胶囊和控制台同一套颜色。 */
private fun islandDot(state: IslandSnapshot): Color = when {
    state.bypass -> GlassPalette.IslandDotBypass
    state.engineRunning -> GlassPalette.IslandDotLive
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
    val haptics = LocalHapticFeedback.current

    WhaleTitaniumEasterEggHost(
        modifier = Modifier.fillMaxWidth().semantics { paneTitle = "鲸变灵动岛控制台" },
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
                Modifier.padding(top = IslandConsoleLayout.HEADER_TOP_DP.dp, bottom = IslandConsoleLayout.PADDING_DP.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 主层级：左侧大号圆形启停主按钮，中间音色名 + 状态，右侧 ≥48dp 的「收起」。
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = IslandConsoleLayout.PADDING_DP.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IslandEngineButton(running = state.engineRunning, stateText = islandStateDescription(state)) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onCommand(IslandCommand.ToggleEngine)
                    }
                    Spacer(Modifier.width(12.dp))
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
                            Box(Modifier.padding(end = 8.dp).size(8.dp).clip(CircleShape).background(islandDot(state)))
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
                    Box(
                        Modifier
                            .width(IslandConsoleLayout.CLOSE_WIDTH_DP.dp)
                            .heightIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
                            .clip(WhaleRadius.Medium)
                            .clickable(role = Role.Button, onClickLabel = "收起灵动岛") { onCommand(IslandCommand.SetExpanded(false)) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("收起", fontSize = WhaleType.Callout, fontWeight = FontWeight.SemiBold, color = GlassPalette.IslandAccentInk, maxLines = 1, softWrap = false)
                    }
                }
                // 次级：「原声保命」独立警示色开关 + 耳返开关，两格等宽（读屏按开关朗读并报告状态）。
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = IslandConsoleLayout.PADDING_DP.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IslandTogglePill(
                        label = IslandConsoleLayout.bypassLabel(state.bypass),
                        on = state.bypass,
                        warning = true,
                        stateText = IslandConsoleLayout.bypassStateDescription(state.bypass),
                        modifier = Modifier.weight(1f),
                    ) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onCommand(IslandCommand.ToggleBypass)
                    }
                    IslandTogglePill(
                        label = IslandConsoleLayout.earbackLabel(state.earbackEnabled),
                        on = state.earbackEnabled,
                        warning = false,
                        stateText = IslandConsoleLayout.earbackStateDescription(state.earbackEnabled),
                        modifier = Modifier.weight(1f),
                    ) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onCommand(IslandCommand.SetEarbackEnabled(!state.earbackEnabled))
                    }
                }
                // 音色：展开时直接停在正在用的那一个；左右滑到面板边缘才被裁掉，看得出还有更多。
                if (state.voiceRoles.isNotEmpty()) {
                    val chips = rememberLazyListState(
                        initialFirstVisibleItemIndex = state.voiceRoles.indexOfFirst { (_, name) -> name == state.voiceName }.coerceAtLeast(0),
                    )
                    LazyRow(
                        state = chips,
                        contentPadding = PaddingValues(horizontal = IslandConsoleLayout.PADDING_DP.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(state.voiceRoles) { (id, name) ->
                            val selected = id == state.voiceName || name == state.voiceName
                            ActionPill(name, selected = selected, selectable = true) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onCommand(IslandCommand.SelectVoice(id))
                            }
                        }
                    }
                }
                // 零假交互：只渲染真正装载了音频的槽；全空时折叠成一行说明文字，而不是一排点了没反应的按钮。
                val loadedEffects = soundSlots.filterNotNull()
                if (loadedEffects.isEmpty()) {
                    Text(
                        "音效板还是空的，去鲸变「机架 › 音效与伴奏」导入",
                        fontSize = WhaleType.Caption,
                        color = GlassPalette.IslandConsoleText2,
                        modifier = Modifier.padding(horizontal = IslandConsoleLayout.PADDING_DP.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else Row(
                    Modifier.fillMaxWidth().padding(horizontal = IslandConsoleLayout.PADDING_DP.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    loadedEffects.forEach { effect ->
                        Box(
                            Modifier
                                .weight(1f)
                                .heightIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
                                .clip(WhaleRadius.Medium)
                                .background(GlassPalette.IslandConsolePillBg)
                                .combinedClickable(
                                    role = Role.Button,
                                    onClickLabel = "播放音效",
                                    onLongClickLabel = "压低人声播放",
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        playIslandPad(context, effect.slot, duck = false)
                                    },
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        playIslandPad(context, effect.slot, duck = true)
                                    },
                                )
                                .padding(horizontal = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(effect.name, fontSize = WhaleType.Micro, color = GlassPalette.IslandConsoleText, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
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
    val fill = if (selected) GlassPalette.Primary.copy(alpha = GlassPalette.ISLAND_WASH_ALPHA) else GlassPalette.IslandConsolePillBg
    val rim = if (selected) GlassPalette.IslandAccentInk else GlassPalette.IslandConsolePillBorder
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .heightIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
            .widthIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
            .clickable(interactionSource = interaction, indication = null, role = if (selectable) Role.Tab else Role.Button, onClick = onClick)
            .then(if (selectable) Modifier.semantics { this.selected = selected } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .heightIn(min = IslandConsoleLayout.PILL_HEIGHT_DP.dp)
                .widthIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
                .clip(WhaleRadius.Pill)
                .background(fill)
                .indication(interaction, LocalIndication.current)
                .border(1.dp, rim, WhaleRadius.Pill)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label,
                fontSize = WhaleType.Callout,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) GlassPalette.IslandAccentInk else GlassPalette.IslandConsoleText,
                maxLines = 1,
                softWrap = false,
            )
        }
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

/** 【第三波 6c】大号圆形启停主按钮：停止态主色实心 + 播放三角，运行态绿环 + 停止方块；读屏报告动作与运行状态。 */
@Composable
private fun IslandEngineButton(running: Boolean, stateText: String, onClick: () -> Unit) {
    val label = IslandConsoleLayout.mainButtonLabel(running)
    val fill = if (running) GlassPalette.IslandDotLive.copy(alpha = 0.20f) else GlassPalette.Primary
    val rim = if (running) GlassPalette.IslandDotLive else GlassPalette.IslandAccentInk
    val glyph = if (running) GlassPalette.IslandDotLive else GlassPalette.OnPrimary
    Box(
        Modifier
            .size(IslandConsoleLayout.MAIN_BUTTON_DP.dp)
            .clip(CircleShape)
            .background(fill)
            .border(1.5.dp, rim, CircleShape)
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
 * 【第三波 6c】展开态开关胶囊：按开关（Role.Switch）朗读并报告状态。warning = true 为「原声保命」：
 * 琥珀警示色描边常亮，开启时琥珀色柔底，与普通开关一眼区分。
 */
@Composable
private fun IslandTogglePill(
    label: String,
    on: Boolean,
    warning: Boolean,
    stateText: String,
    modifier: Modifier = Modifier,
    onToggle: () -> Unit,
) {
    val accent = if (warning) GlassPalette.IslandDotBypass else GlassPalette.Primary
    val ink = if (warning) GlassPalette.IslandDotBypass else GlassPalette.IslandAccentInk
    val rim = when {
        on -> ink
        warning -> accent.copy(alpha = 0.55f)
        else -> GlassPalette.IslandConsolePillBorder
    }
    Row(
        modifier
            .heightIn(min = IslandConsoleLayout.TOGGLE_MIN_HEIGHT_DP.dp)
            .clip(WhaleRadius.Medium)
            .background(if (on) accent.copy(alpha = GlassPalette.ISLAND_WASH_ALPHA) else GlassPalette.IslandConsolePillBg)
            .border(1.dp, rim, WhaleRadius.Medium)
            .toggleable(value = on, role = Role.Switch, onValueChange = { onToggle() })
            .semantics { stateDescription = stateText }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        Box(Modifier.size(IslandCapsuleLayout.DOT_DP.dp).clip(CircleShape).background(if (on || warning) ink else GlassPalette.IslandConsoleText2))
        Text(
            label,
            fontSize = WhaleType.Callout,
            fontWeight = FontWeight.SemiBold,
            color = if (on || warning) ink else GlassPalette.IslandConsoleText,
            maxLines = 1,
            softWrap = false,
        )
    }
}
