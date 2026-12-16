package com.rvc.app

import com.rvc.app.inject.InjectMode
import androidx.compose.ui.semantics.stateDescription
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleGlyph
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text

/**
 * 虚拟麦通道抽屉（真实数据）。
 *
 * 【去 AI 味 V1】旧版是四角悬空的旧式 Dialog，顶部一张点不动的静态说明卡（通道名 + 采样率胶囊），
 * 与「注入模式」「启用注入通道」把同一件事说了三遍；Shizuku 模式下用不到的底噪开关也灰着占一整行。
 * 现在走统一的贴底抽屉 WhaleSheet（单层滚动正文）：顶部一行大字人话状态 + 唯一主开关，
 * 模式用不截断的短标签分段切换，不适用当前模式的选项直接不渲染。
 */
@Composable
fun GlassVmicSheet(vm: RvcViewModel, onDismiss: () -> Unit) {
    WhaleSheet(title = "虚拟麦通道", onDismiss = onDismiss, scrollable = true) {
        VmicSheetBody(vm)
    }
}

@Composable
private fun VmicSheetBody(vm: RvcViewModel) {
    val injectRunning by vm.injectRunning.collectAsStateWithLifecycle()
    val injectMode by vm.injectMode.collectAsStateWithLifecycle()
    val injectOpening by vm.injectOpening.collectAsStateWithLifecycle()
    val injectTargets by vm.injectTargets.collectAsStateWithLifecycle()
    val injectAuto by vm.injectAuto.collectAsStateWithLifecycle()
    val injectComfort by vm.injectComfort.collectAsStateWithLifecycle()
    val liveTargets by vm.injectTargetsLive.collectAsStateWithLifecycle()
    val rootType by vm.rootType.collectAsStateWithLifecycle()
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    var snapshot by remember { mutableStateOf<VirtualMic.Snapshot?>(null) }

    val scope = rememberCoroutineScope()

    LaunchedEffect(injectRunning, injectMode, rootType) {
        snapshot = vm.probeVirtualMic()
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // ===== 顶部：一行大字人话状态 + 一行补充 + 唯一主开关 =====
        val headline = VmicChannelPolicy.headline(
            mode = injectMode,
            injectRunning = injectRunning,
            injectOpening = injectOpening,
            injectAuto = injectAuto,
            liveTargets = liveTargets,
            shizukuGranted = snapshot?.shizukuGranted == true,
            rootAvailable = VmicChannelPolicy.rootAvailable(rootType),
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 全抽屉唯一的状态点：只在真的接管麦克风时出现。
                    if (headline.tone == VmicChannelPolicy.Tone.LIVE) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(GlassPalette.Ok))
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        headline.title,
                        fontSize = WhaleType.Title,
                        color = GlassPalette.Ink,
                        fontWeight = FontWeight(700),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    headline.detail,
                    fontSize = WhaleType.Callout,
                    color = if (headline.tone == VmicChannelPolicy.Tone.WARN) GlassPalette.Warn else GlassPalette.Ink2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (headline.showMainSwitch) {
                Spacer(Modifier.width(12.dp))
                if (injectOpening) {
                    GlassSwitch(on = false, enabled = false, onChange = { })
                } else {
                    GlassSwitch(on = injectRunning, onChange = { on ->
                        scope.launch(Dispatchers.Main) { vm.setInjectRunning(on) }
                    })
                }
            }
        }

        // ===== 模式：Shizuku | Root | 仅试听（短标签分段，任何字号下都不截断） =====
        Row(
            Modifier.fillMaxWidth().clip(GlassPalette.PillShape).background(GlassPalette.wellBackground()).padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            VmicChannelPolicy.MODES.forEach { (mode, title) ->
                val selected = injectMode == mode
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = WhaleButtonTier.MEDIUM.visualDp.dp)
                        .clip(GlassPalette.PillShape)
                        .background(if (selected) GlassPalette.Surface else Color.Transparent)
                        .semantics { role = Role.Tab; this.selected = selected }
                        .clickable(enabled = !injectOpening) { vm.setInjectMode(mode) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = title,
                        color = if (selected) GlassPalette.Ink else GlassPalette.Ink2,
                        fontSize = WhaleType.Body,
                        fontWeight = if (selected) FontWeight(700) else FontWeight(500),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }

        // ===== 只渲染适用当前模式的选项 =====
        val showOnDemand = VmicChannelPolicy.showOnDemand(injectMode)
        val showComfort = VmicChannelPolicy.showComfortNoise(injectMode)
        if (showOnDemand || showComfort) {
            Column(Modifier.fillMaxWidth().glassMaterialCard().padding(horizontal = 16.dp)) {
                if (showOnDemand) {
                    VmicSwitchRow(
                        title = "按需注入",
                        note = VmicChannelPolicy.onDemandNote(injectAuto),
                        checked = injectAuto,
                        onChange = { vm.setInjectAuto(it) },
                    )
                }
                if (showOnDemand && showComfort) {
                    Box(Modifier.fillMaxWidth().height(.8.dp).background(GlassPalette.Line))
                }
                if (showComfort) {
                    VmicSwitchRow(
                        title = "防断麦底噪",
                        note = "静音时垫入极低底噪，避免被判为断麦",
                        checked = injectComfort,
                        onChange = { vm.setInjectComfort(it) },
                    )
                }
            }
        }

        // ===== 【去 AI 味 V2】通道详情 ›：默认折叠，只给人话；运维信息只在开发者选项解锁后出现 =====
        val developer by DeveloperMode.unlocked.collectAsStateWithLifecycle()
        var detailsOpen by remember { mutableStateOf(false) }
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
                .clip(GlassPalette.PillShape)
                .semantics { stateDescription = if (detailsOpen) "已展开" else "已收起" }
                .clickable(role = Role.Button, onClickLabel = if (detailsOpen) "收起通道详情" else "展开通道详情") { detailsOpen = !detailsOpen },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("通道详情", fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(600))
            Spacer(Modifier.weight(1f))
            WhaleGlyphIcon(if (detailsOpen) WhaleGlyph.EXPAND else WhaleGlyph.FORWARD, tint = GlassPalette.Ink3, size = 14.dp)
        }
        if (detailsOpen) {
            val rows = VmicChannelPolicy.detailRows(
                mode = injectMode,
                rootType = rootType,
                shizukuGranted = snapshot?.shizukuGranted == true,
                engineRunning = halActive,
                adpfActive = AppAudioPreview.adpfActive,
                developer = developer,
                policyRegistered = snapshot?.policy?.registered == true,
                captureSources = snapshot?.captureSources?.size,
                injectEndpoints = snapshot?.injectTargets?.size,
                selectedSources = injectTargets.size,
            )
            InfoCard {
                rows.forEachIndexed { i, row -> InfoRow(row.label, row.value, warn = row.warn, last = i == rows.lastIndex) }
            }
            // 音频策略的原始说明只给开发者看；普通用户已经从顶部状态知道「待命 / 正在接管」。
            if (developer) {
                snapshot?.policy?.takeIf { it.registered }?.detail?.takeIf { it.isNotBlank() }?.let { detail ->
                    val friendlyDetail = if (injectMode == InjectMode.SHIZUKU && injectRunning && detail.contains("已注册 0 条注入轨")) {
                        "按需待命：目标 App 开麦时自动接管注入轨"
                    } else {
                        detail.replace("系统日志", "详情")
                    }
                    Text(friendlyDetail, fontSize = WhaleType.Caption, color = GlassPalette.Ink2, modifier = Modifier.padding(horizontal = 4.dp))
                }
            }
        }

        // ===== 连通性自检（真实 selfTestInject） =====
        run {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                var selfTestReport by remember { mutableStateOf<SelfTestReport?>(null) }
                var selfTestStage by remember { mutableStateOf(0) }
                var selfTesting by remember { mutableStateOf(false) }
                val selfPassed = selfTestReport?.isFullPass == true
                val selfPartial = selfTestReport?.isPartial == true && !selfTesting
                val selfFailed = selfTestReport?.let { it.isFailure } == true && !selfTesting
                val reduceMotion = LocalGlassReduceMotion.current
                val diagClay = GlassPalette.skin == "clay"

                SectionLabel("连通性自检") {
                    if (selfPassed || selfPartial || selfFailed) {
                        Spacer(Modifier.weight(1f))
                        val badgeColor = when {
                            selfPassed -> GlassPalette.Ok
                            selfPartial -> GlassPalette.Warn
                            else -> GlassPalette.Danger
                        }
                        Text(
                            text = when {
                                selfPassed -> "PASS · 通过"
                                selfPartial -> "部分通过 · ${selfTestReport?.passCount}/${selfTestReport?.totalCount}"
                                else -> "FAIL · 异常"
                            },
                            fontSize = 10.5.sp,
                            color = badgeColor,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight(700),
                            modifier = Modifier
                                .clip(GlassPalette.PillShape)
                                .background(badgeColor.copy(alpha = .14f))
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }

                val diagBorder by animateColorAsState(
                    targetValue = when {
                        selfPassed -> GlassPalette.Ok.copy(alpha = if (diagClay) .72f else .55f)
                        selfPartial -> GlassPalette.Warn.copy(alpha = if (diagClay) .72f else .55f)
                        selfFailed -> GlassPalette.Danger.copy(alpha = if (diagClay) .76f else .60f)
                        diagClay -> Color.Transparent
                        else -> GlassPalette.cardBorder
                    },
                    animationSpec = if (reduceMotion) snap() else tween(260),
                    label = "self-test-border",
                )
                val cardShape = RoundedCornerShape(GlassPalette.cardRadius().dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .glassMaterialCard()
                        .then(
                            if (selfPassed || selfFailed) Modifier.border(1.2.dp, diagBorder, cardShape) else Modifier,
                        )
                        .padding(top = 10.dp, bottom = 14.dp),
                ) {
                    val steps = if (injectMode == InjectMode.SHIZUKU) {
                        listOf("检查 Shizuku 服务连接", "核验 AudioPolicy 与通道阶段", "确认低延迟缓冲与防自激隔离")
                    } else {
                        listOf("写入 1 秒测试音", "从麦克风通路录回", "比对波形特征")
                    }
                    steps.forEachIndexed { i, label ->
                        val done = selfTestStage > i
                        val runningStage = selfTesting && selfTestStage == i
                        val stepTextColor by animateColorAsState(
                            targetValue = if (done || runningStage) GlassPalette.Ink else GlassPalette.Ink2,
                            animationSpec = if (reduceMotion) snap() else tween(260),
                            label = "self-test-step-text-$i",
                        )
                        val stepFillColor by animateColorAsState(
                            targetValue = if (done) GlassPalette.Ok else GlassPalette.wellBackground(),
                            animationSpec = if (reduceMotion) snap() else tween(260),
                            label = "self-test-step-fill-$i",
                        )
                        val stepBorderColor by animateColorAsState(
                            targetValue = when {
                                done -> GlassPalette.Ok
                                runningStage -> GlassPalette.Primary
                                else -> GlassPalette.wellBorder()
                            },
                            animationSpec = if (reduceMotion) snap() else tween(260),
                            label = "self-test-step-border-$i",
                        )
                        Column(Modifier.padding(horizontal = 16.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(vertical = 6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(stepFillColor)
                                        .border(1.3.dp, stepBorderColor, CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    when {
                                        runningStage -> SelfTestSpinner()
                                        done -> Canvas(Modifier.size(11.dp)) {
                                            val p = Path().apply {
                                                moveTo(size.width * .16f, size.height * .52f)
                                                lineTo(size.width * .42f, size.height * .76f)
                                                lineTo(size.width * .84f, size.height * .26f)
                                            }
                                            drawPath(p, Color.White, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                                        }
                                        else -> Text(
                                            text = "${i + 1}",
                                            fontSize = 11.sp,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight(700),
                                            color = GlassPalette.Ink3,
                                        )
                                    }
                                }
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = label,
                                    fontSize = 14.5.sp,
                                    color = stepTextColor,
                                    fontWeight = FontWeight(if (done || runningStage) 600 else 500),
                                )
                            }
                            if (i < steps.lastIndex) {
                                Box(
                                    modifier = Modifier
                                        .padding(start = 11.5.dp)
                                        .width(1.dp)
                                        .height(8.dp)
                                        .background(if (done) GlassPalette.Ok.copy(alpha = .55f) else GlassPalette.Line),
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    val messageColor by animateColorAsState(
                        targetValue = when {
                            selfPassed -> GlassPalette.Ok
                            selfPartial -> GlassPalette.Warn
                            selfFailed -> GlassPalette.Danger
                            else -> GlassPalette.Ink2
                        },
                        animationSpec = if (reduceMotion) snap() else tween(260),
                        label = "self-test-message-color",
                    )
                    Text(
                        text = selfTestReport?.summary ?: if (injectMode == InjectMode.SHIZUKU)
                            "核验 shell 服务、AudioPolicy、注入轨道与 outRingMs；防自激已排除本应用自身，请切微信/语音软件实测。"
                        else "听到「嘀」即说明整条注入与回环通路畅通。",
                        fontSize = 12.5.sp,
                        color = messageColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .glassWell()
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                    )
                }

                // 自检操作按钮
                val selfTestInteraction = remember { MutableInteractionSource() }
                val selfTestPressed by selfTestInteraction.collectIsPressedAsState()
                val selfTestClay = GlassPalette.skin == "clay"
                val selfTestBtnShape = if (GlassPalette.skin == "eng") RoundedCornerShape(12.dp) else GlassPalette.PillShape
                val selfTestScale by animateFloatAsState(
                    targetValue = if (selfTestPressed && !selfTestClay) .97f else 1f,
                    animationSpec = if (reduceMotion) snap() else tween(
                        200, easing = CubicBezierEasing(.3f, 1.5f, .5f, 1f),
                    ),
                    label = "self-test-button-press",
                )
                val selfTestButtonBackground by animateColorAsState(
                    targetValue = when {
                        selfTesting -> GlassPalette.Surface.copy(alpha = .55f)
                        selfTestClay && selfTestPressed -> GlassPalette.SurfaceAlt
                        GlassPalette.skin == "frost" -> GlassPalette.frostControlSurface()
                        else -> GlassPalette.Surface
                    },
                    animationSpec = if (reduceMotion) snap() else tween(260),
                    label = "self-test-button-background",
                )
                val selfTestButtonTextColor by animateColorAsState(
                    targetValue = if (selfTesting) GlassPalette.Ink3 else GlassPalette.Ink,
                    animationSpec = if (reduceMotion) snap() else tween(260),
                    label = "self-test-button-text",
                )
                val selfTestClayElevation by animateDpAsState(
                    targetValue = if (selfTestClay && selfTestPressed) 0.dp else 6.dp,
                    animationSpec = if (reduceMotion) snap() else tween(180),
                    label = "self-test-clay-press",
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .then(
                            if (selfTestClay) Modifier.shadow(
                                selfTestClayElevation,
                                selfTestBtnShape,
                                ambientColor = GlassPalette.ClayShadow.copy(alpha = .44f),
                                spotColor = GlassPalette.ClayShadow,
                            ) else Modifier,
                        )
                        .graphicsLayer { scaleX = selfTestScale; scaleY = selfTestScale }
                        .clip(selfTestBtnShape)
                        .background(selfTestButtonBackground)
                        .border(1.dp, if (selfTesting) GlassPalette.Line else GlassPalette.primaryRim(), selfTestBtnShape)
                        .clickable(interactionSource = selfTestInteraction, indication = null, enabled = !selfTesting) {
                            scope.launch(Dispatchers.Main) {
                                if (!injectRunning) {
                                    selfTestStage = 0
                                    selfTestReport = SelfTestReport(0, injectTargets.size, "请先启用注入通道。", 0)
                                    return@launch
                                }
                                selfTesting = true
                                selfTestStage = 0
                                selfTestReport = null
                                try {
                                    val report = vm.selfTestInject()
                                    selfTestReport = report
                                    selfTestStage = report.stageReached
                                } catch (t: Throwable) {
                                    selfTestStage = 0
                                    selfTestReport = SelfTestReport(0, injectTargets.size, "自检异常：${t.message ?: t.javaClass.simpleName}", 0)
                                } finally {
                                    selfTesting = false
                                }
                            }
                        },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (selfTesting) "自检中…" else if (selfTestReport == null) "开始自检" else "重新自检",
                        fontSize = 15.sp,
                        color = selfTestButtonTextColor,
                        fontWeight = FontWeight(600),
                    )
                }
            }
        }
    }
}

@Composable
private fun VmicSwitchRow(title: String, note: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(600))
            Text(note, fontSize = WhaleType.Caption, color = GlassPalette.Ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        GlassSwitch(on = checked, onChange = onChange)
    }
}

@Composable
private fun SelfTestSpinner(modifier: Modifier = Modifier) {
    val motionOff = LocalGlassReduceMotion.current
    if (motionOff) {
        Canvas(modifier.size(16.dp)) {
            drawArc(
                color = GlassPalette.Primary,
                startAngle = -80f,
                sweepAngle = 285f,
                useCenter = false,
                style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round),
            )
        }
        return
    }
    val t = rememberInfiniteTransition(label = "self-test-spinner")
    val angle by t.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(800, easing = LinearEasing), RepeatMode.Restart),
        label = "self-test-angle",
    )
    Canvas(modifier.size(16.dp).graphicsLayer { rotationZ = angle }) {
        drawArc(
            color = GlassPalette.Primary,
            startAngle = -80f,
            sweepAngle = 285f,
            useCenter = false,
            style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

@Composable
private fun SectionLabel(label: String, trailing: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {}) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 13.sp, color = GlassPalette.Ink2, fontWeight = FontWeight(600))
        Spacer(Modifier.width(8.dp))
        trailing()
    }
}

@Composable
private fun InfoCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .glassMaterialCard()
            .padding(horizontal = 16.dp),
        content = content,
    )
}

@Composable
private fun InfoRow(label: String, value: String, warn: Boolean = false, last: Boolean = false) {
    // 【去 AI 味 V2】不再用等宽字体与满屏状态小圆点：值用普通字体，只有与当前模式相关的问题用琥珀色。
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
                .padding(vertical = 12.dp)
                .semantics(mergeDescendants = true) { },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, fontSize = WhaleType.Body, color = GlassPalette.Ink)
            Spacer(Modifier.weight(1f))
            Text(
                text = value,
                fontSize = WhaleType.Body,
                fontWeight = FontWeight(if (warn) 600 else 400),
                color = if (warn) GlassPalette.Warn else GlassPalette.Ink2,
            )
        }
        if (!last) Box(Modifier.fillMaxWidth().height(.8.dp).background(GlassPalette.Line))
    }
}
