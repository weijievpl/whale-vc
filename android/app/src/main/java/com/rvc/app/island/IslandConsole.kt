/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.capsule.ContinuousRoundedRectangle
import com.kyant.capsule.continuities.G2Continuity
import com.rvc.app.AudioMixBus
import com.rvc.app.GlassPalette
import com.rvc.app.LocalGlassReduceMotion
import com.rvc.app.WhaleType
import com.rvc.app.soundboard.SoundboardMode
import com.rvc.app.ui.design.WhaleTitaniumEasterEggHost
import com.rvc.app.ui.design.WhaleTokens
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

@Composable
fun IslandConsole(
    onCommand: (IslandCommand) -> Unit = IslandStateBus::command,
    enter: IslandEnterGeometry = IslandEnterGeometry.Default,
) {
    val state by IslandStateBus.snapshot.collectAsState()
    val statusLine = islandStatusLine(state)
    val soundSlots by com.rvc.app.soundboard.SoundboardLibrary.slots.collectAsState()
    val haptics = LocalHapticFeedback.current
    val light = GlassPalette.themeMode == "light"
    val reduceMotion = LocalGlassReduceMotion.current
    val outerShape = ContinuousRoundedRectangle(28.dp, continuity = G2Continuity())
    val innerShape = ContinuousRoundedRectangle(27.dp, continuity = G2Continuity())
    val outerRim = Color.White.copy(alpha = 0.22f)
    val innerRim = Color.White.copy(alpha = 0.08f)
    val primaryInk = GlassPalette.Primary.copy(alpha = 0.96f)
    // 【第三波 6a】面板从收起态胶囊的位置（轴心）以胶囊宽度比例「长」出来；收起时总线先置 expanded = false，
    // 这里反向收回，服务在 EXIT_MS 后才换回胶囊窗口。只改 graphicsLayer 的缩放 / 透明度，无模糊、无逐帧换窗。
    val reveal = remember { Animatable(0f) }
    LaunchedEffect(state.expanded, reduceMotion) {
        val target = if (state.expanded) 1f else 0f
        when {
            reduceMotion -> reveal.snapTo(target)
            target == 1f -> reveal.animateTo(
                1f,
                spring(dampingRatio = IslandTransitionPolicy.ENTER_DAMPING, stiffness = IslandTransitionPolicy.ENTER_STIFFNESS),
            )
            else -> reveal.animateTo(0f, tween(durationMillis = (IslandTransitionPolicy.EXIT_MS - 30L).toInt(), easing = FastOutLinearInEasing))
        }
    }

    WhaleTitaniumEasterEggHost(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .graphicsLayer {
                val p = reveal.value
                transformOrigin = TransformOrigin(enter.pivotFractionX, 0f)
                scaleX = IslandTransitionPolicy.lerp(enter.startScaleX, 1f, p)
                scaleY = IslandTransitionPolicy.lerp(IslandTransitionPolicy.START_SCALE_Y, 1f, p)
                alpha = p.coerceIn(0f, 1f)
                compositingStrategy = CompositingStrategy.ModulateAlpha
            },
        enabled = !reduceMotion,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(outerShape)
                .background(
                    Brush.verticalGradient(
                        listOf(GlassPalette.IslandDarkTop, GlassPalette.IslandDarkMid, GlassPalette.IslandDarkBottom),
                    ),
                )
                .border(1.dp, outerRim, outerShape)
                .padding(1.dp)
                .clip(innerShape)
                .border(1.dp, innerRim, innerShape),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // 【第三波 6c】主层级：左侧大号圆形启停主按钮，中间音色名 + 状态，右侧 ≥48dp 的「收起」。
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val dot = when {
                        state.bypass -> GlassPalette.IslandDotBypass
                        state.engineRunning -> GlassPalette.IslandDotLive
                        else -> GlassPalette.IslandConsoleText.copy(alpha = 0.65f)
                    }
                    IslandEngineButton(running = state.engineRunning, stateText = islandStateDescription(state)) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onCommand(IslandCommand.ToggleEngine)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            state.voiceName,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = GlassPalette.IslandConsoleText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.padding(end = 6.dp).size(7.dp).clip(CircleShape).background(dot))
                            Text(
                                statusLine,
                                fontSize = 12.sp,
                                color = GlassPalette.IslandConsoleText.copy(alpha = 0.72f),
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Box(
                        Modifier
                            .heightIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
                            .widthIn(min = IslandConsoleLayout.MIN_TOUCH_DP.dp)
                            .clickable(role = Role.Button, onClickLabel = "收起灵动岛") { onCommand(IslandCommand.SetExpanded(false)) }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("收起", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = primaryInk, maxLines = 1, softWrap = false)
                    }
                }
                // 次级：「原声保命」独立警示色开关 + 耳返开关（读屏按开关朗读并报告状态）。
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IslandTogglePill(
                        label = IslandConsoleLayout.bypassLabel(state.bypass),
                        on = state.bypass,
                        warning = true,
                        stateText = IslandConsoleLayout.bypassStateDescription(state.bypass),
                    ) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onCommand(IslandCommand.ToggleBypass)
                    }
                    IslandTogglePill(
                        label = IslandConsoleLayout.earbackLabel(state.earbackEnabled),
                        on = state.earbackEnabled,
                        warning = false,
                        stateText = IslandConsoleLayout.earbackStateDescription(state.earbackEnabled),
                    ) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onCommand(IslandCommand.SetEarbackEnabled(!state.earbackEnabled))
                    }
                }
                if (state.voiceRoles.isNotEmpty()) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.voiceRoles.forEach { (id, name) ->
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
                        "音效板为空 · 在鲸变「机架 › 音效板」导入后会出现在这里",
                        fontSize = 11.sp,
                        color = GlassPalette.IslandConsoleText.copy(alpha = 0.6f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    loadedEffects.forEach { effect ->
                        val effectShape = ContinuousRoundedRectangle(WhaleTokens.CornerRadius.sm.dp, continuity = G2Continuity())
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(effectShape)
                                .background(GlassPalette.IslandConsolePillBg)
                                .border(0.8.dp, GlassPalette.IslandConsolePillBorder, effectShape)
                                .combinedClickable(
                                    role = Role.Button,
                                    onClickLabel = "叠加播放",
                                    onLongClickLabel = "压麦播放",
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        AudioMixBus.soundboard.play(effect.slot, SoundboardMode.OVERLAY)
                                    },
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        AudioMixBus.soundboard.play(effect.slot, SoundboardMode.DUCK)
                                    },
                                )
                                .padding(vertical = 9.dp, horizontal = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(effect.name, fontSize = 11.sp, color = GlassPalette.IslandConsoleText, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun IslandCollapsedCapsule(
    onCommand: (IslandCommand) -> Unit = IslandStateBus::command,
    microDot: Boolean = false,
    onDragStart: () -> Unit = {},
    onDrag: (Float, Float) -> Unit = { _, _ -> },
    onDragEnd: () -> Unit = {},
    /** 【第三波 6b】中间挖孔留空宽度（宿主按物理挖孔算出）。 */
    holeGapDp: Float = IslandCapsuleLayout.MIN_GAP_DP,
    /** 【去 AI 味 I1】左栏宽度（宿主按状态栏安全线与挖孔位置算出）；留空区中心由宿主对准挖孔中心。 */
    leftColumnDp: Float = IslandCapsuleLayout.LEFT_MIN_DP,
) {
    val state by IslandStateBus.snapshot.collectAsState()
    val statusLine = islandStatusLine(state)
    val reduceMotion = LocalGlassReduceMotion.current
    val shape = ContinuousRoundedRectangle(30.dp, continuity = G2Continuity())
    val touchSlop = LocalViewConfiguration.current.touchSlop
    var lastInteraction by remember { mutableLongStateOf(android.os.SystemClock.uptimeMillis()) }
    var autoFaded by remember { mutableStateOf(false) }
    LaunchedEffect(microDot, lastInteraction, state.voiceName, statusLine, state.engineRunning, state.bypass, state.expanded) {
        autoFaded = false
        if (!microDot && !state.expanded) {
            kotlinx.coroutines.delay(IslandRestingAlphaPolicy.IDLE_DELAY_MS)
            if (android.os.SystemClock.uptimeMillis() - lastInteraction >= IslandRestingAlphaPolicy.IDLE_DELAY_MS) autoFaded = true
        }
    }
    val restingAlpha by animateFloatAsState(
        targetValue = IslandRestingAlphaPolicy.targetAlpha(state.expanded, microDot, if (autoFaded) IslandRestingAlphaPolicy.IDLE_DELAY_MS else 0L),
        animationSpec = if (reduceMotion) snap() else tween(durationMillis = 220),
        label = "island-resting-alpha",
    )
    // 【第三波 6a】胶囊窗口新挂上（首次出现 / 面板收回后）时淡入，与旧窗口的交接没有硬切。
    val appear = remember { Animatable(if (reduceMotion) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!reduceMotion) appear.animateTo(1f, tween(durationMillis = IslandTransitionPolicy.CAPSULE_FADE_IN_MS))
    }
    Row(
        Modifier
            .clip(shape)
            .graphicsLayer { alpha = restingAlpha * appear.value }
            .background(GlassPalette.IslandCollapsedBg)
            .border(1.dp, Color.White.copy(alpha = 0.18f), shape)
            // 收起态只靠 pointerInput 时 TalkBack 无法读出也无法激活；这里补齐按钮语义与快捷操作。
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "鲸变灵动岛，${state.voiceName}，$statusLine"
                stateDescription = islandStateDescription(state)
                onClick(label = if (state.expanded) "收起" else "展开") {
                    onCommand(IslandCommand.SetExpanded(!state.expanded))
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
            .pointerInput(state.triggerMode, microDot, touchSlop) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    lastInteraction = android.os.SystemClock.uptimeMillis()
                    autoFaded = false
                    var dragging = false
                    var pointerId = down.id
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId }
                            ?: event.changes.firstOrNull { it.pressed }?.also { pointerId = it.id }
                            ?: break
                        if (!change.pressed) {
                            lastInteraction = android.os.SystemClock.uptimeMillis()
                            autoFaded = false
                            if (dragging) onDragEnd()
                            else if (!microDot && IslandTriggerPolicy.acceptsTouch(state.triggerMode)) {
                                onCommand(IslandCommand.TriggerToggle(IslandTriggerSource.TOUCH))
                            }
                            break
                        }
                        if (change.pressed) {
                            lastInteraction = android.os.SystemClock.uptimeMillis()
                            autoFaded = false
                        }
                        val dx = change.position.x - down.position.x
                        val dy = change.position.y - down.position.y
                        if (!dragging && kotlin.math.hypot(dx, dy) > touchSlop) {
                            dragging = true
                            onDragStart()
                        }
                        if (dragging) {
                            onDrag(dx, dy)
                            change.consume()
                        }
                    }
                }
            }
            .padding(horizontal = if (microDot) 0.dp else IslandCapsuleLayout.PADDING_DP.dp, vertical = if (microDot) 0.dp else 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(IslandCapsuleLayout.SPACING_DP.dp),
    ) {
        if (microDot) {
            val alpha = if (reduceMotion) {
                0.85f
            } else {
                val transition = rememberInfiniteTransition(label = "island-micro-dot")
                transition.animateFloat(
                    initialValue = 0.55f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(900),
                        repeatMode = RepeatMode.Reverse,
                    ),
                    label = "island-micro-dot-alpha",
                ).value
            }
            Box(Modifier.size(8.dp).clip(CircleShape).background(Color.White.copy(alpha = alpha)))
        } else {
            val dot = when {
                state.bypass -> GlassPalette.IslandDotBypass
                state.engineRunning -> GlassPalette.IslandDotLive
                else -> Color.White.copy(alpha = 0.82f)
            }
            // 【第三波 6b / 去 AI 味 I1】左栏：状态点 + 音色名。softWrap = false：旧版只设 maxLines = 1，
            // 中文断行器先在「科比|man」之间折行、再给第一行加省略号，只剩「科…」；现在省略号作用在整串上。
            Row(Modifier.width(leftColumnDp.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(dot))
                Spacer(Modifier.width((IslandCapsuleLayout.DOT_WITH_GAP_DP - 6f).dp))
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
            // 右栏：3 柱实时电平（≤20Hz，只在绘制阶段读取）。
            Box(Modifier.width(IslandCapsuleLayout.RIGHT_DP.dp), contentAlignment = Alignment.CenterEnd) {
                IslandLevelMeter(running = state.engineRunning, faded = autoFaded)
            }
        }
    }
}

@Composable
private fun ActionPill(label: String, selected: Boolean = false, selectable: Boolean = false, onClick: () -> Unit) {
    val shape = ContinuousRoundedRectangle(18.dp, continuity = G2Continuity())
    val fill = if (selected) GlassPalette.Primary.copy(alpha = 0.24f) else GlassPalette.IslandConsolePillBg
    val rim = if (selected) GlassPalette.Primary else GlassPalette.IslandConsolePillBorder
    Text(
        label,
        fontSize = 11.5.sp,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        color = if (selected) GlassPalette.Primary else GlassPalette.IslandConsoleText,
        modifier = Modifier
            .clip(shape)
            .background(fill)
            .border(if (selected) 1.dp else 0.8.dp, rim, shape)
            .clickable(role = if (selectable) Role.Tab else Role.Button, onClick = onClick)
            .then(if (selectable) Modifier.semantics { this.selected = selected } else Modifier)
            .padding(horizontal = 11.dp, vertical = 7.dp),
        maxLines = 1,
        softWrap = false,
    )
}

/**
 * 【第三波 6b】收起态右栏 3 柱实时电平。只在变声运行中、亮屏、胶囊未淡出时以 ≤20Hz 只读
 * AppAudioPreview 的 @Volatile 输入电平（不碰音频线程），写进预分配的三柱数组后只递增一个绘制节拍；
 * 节拍只在 drawBehind 里读取：每次只重绘这块 18×14dp 的小画布，不重组。灭屏 / 淡出 / 停止时零循环。
 */
@Composable
private fun IslandLevelMeter(running: Boolean, faded: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var screenOn by remember {
        mutableStateOf(context.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false)
    }
    androidx.compose.runtime.DisposableEffect(context) {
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
    val active = IslandMeterPolicy.shouldAnimate(running, faded, microDot = false, screenOn = screenOn)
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
    val ink = if (running) GlassPalette.Primary else GlassPalette.IslandConsoleText.copy(alpha = 0.45f)
    Spacer(
        Modifier.size(width = 18.dp, height = 14.dp).drawBehind {
            tick.intValue // 绘制阶段读取：只重绘这块小画布
            val barW = size.width / 5f
            for (i in 0 until IslandMeterPolicy.BARS) {
                val h = size.height * IslandMeterPolicy.barFraction(bars[i])
                drawRoundRect(
                    color = ink,
                    topLeft = androidx.compose.ui.geometry.Offset(barW * (i * 2), (size.height - h) / 2f),
                    size = androidx.compose.ui.geometry.Size(barW, h),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(barW / 2f),
                )
            }
        },
    )
}

/** 【第三波 6c】大号圆形启停主按钮：停止态主色实心 + 播放三角，运行态绿环 + 停止方块；读屏报告动作与运行状态。 */
@Composable
private fun IslandEngineButton(running: Boolean, stateText: String, onClick: () -> Unit) {
    val label = IslandConsoleLayout.mainButtonLabel(running)
    val fill = if (running) GlassPalette.IslandDotLive.copy(alpha = 0.20f) else GlassPalette.Primary
    val rim = if (running) GlassPalette.IslandDotLive else GlassPalette.Primary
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
        Spacer(
            Modifier.size(20.dp).drawBehind {
                val w = size.width
                val h = size.height
                if (running) {
                    drawRoundRect(
                        color = glyph,
                        topLeft = androidx.compose.ui.geometry.Offset(w * .2f, h * .2f),
                        size = androidx.compose.ui.geometry.Size(w * .6f, h * .6f),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * .12f),
                    )
                } else {
                    val path = androidx.compose.ui.graphics.Path().apply {
                        moveTo(w * .30f, h * .16f)
                        lineTo(w * .86f, h * .50f)
                        lineTo(w * .30f, h * .84f)
                        close()
                    }
                    drawPath(path, glyph)
                }
            },
        )
    }
}

/**
 * 【第三波 6c】展开态开关胶囊：按开关（Role.Switch）朗读并报告状态。warning = true 为「原声保命」：
 * 琥珀警示色描边常亮，开启时琥珀色实底，与普通开关一眼区分。
 */
@Composable
private fun IslandTogglePill(label: String, on: Boolean, warning: Boolean, stateText: String, onToggle: () -> Unit) {
    val accent = if (warning) GlassPalette.IslandDotBypass else GlassPalette.Primary
    val shape = ContinuousRoundedRectangle(18.dp, continuity = G2Continuity())
    val rim = when {
        on -> accent
        warning -> accent.copy(alpha = 0.55f)
        else -> GlassPalette.IslandConsolePillBorder
    }
    Row(
        Modifier
            .heightIn(min = IslandConsoleLayout.TOGGLE_MIN_HEIGHT_DP.dp)
            .clip(shape)
            .background(if (on) accent.copy(alpha = 0.24f) else GlassPalette.IslandConsolePillBg)
            .border(if (on || warning) 1.dp else 0.8.dp, rim, shape)
            .toggleable(value = on, role = Role.Switch, onValueChange = { onToggle() })
            .semantics { stateDescription = stateText }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (warning) Box(Modifier.size(6.dp).clip(CircleShape).background(accent))
        Text(
            label,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (on || warning) accent else GlassPalette.IslandConsoleText,
            maxLines = 1,
            softWrap = false,
        )
    }
}
