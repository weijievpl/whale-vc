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
import androidx.compose.ui.text.style.TextAlign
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

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
            Modifier.fillMaxWidth().clip(GlassPalette.PillShape).background(GlassPalette.wellBackground()).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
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
            Column(Modifier.fillMaxWidth().glassMaterialCard().padding(horizontal = BusHomeGeometry.CARD_PADDING_DP.dp)) {
                if (showOnDemand) {
                    VmicSwitchRow(
                        title = "按需注入",
                        note = VmicChannelPolicy.onDemandNote(injectAuto),
                        checked = injectAuto,
                        onChange = { vm.setInjectAuto(it) },
                    )
                }
                if (showOnDemand && showComfort) {
                    WhaleHairline()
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

        // ===== 【去 AI 味 V3】连通性检测：一行标题 + 文字按钮，结果一行人话；只有出问题才列出卡在哪一步 =====
        var selfTestReport by remember { mutableStateOf<SelfTestReport?>(null) }
        var selfTestStage by remember { mutableStateOf(0) }
        var selfTesting by remember { mutableStateOf(false) }
        val selfPassed = selfTestReport?.isFullPass == true
        val selfPartial = selfTestReport?.isPartial == true && !selfTesting
        val selfLine = VmicSelfTestPolicy.line(
            testing = selfTesting,
            injectRunning = injectRunning,
            hasReport = selfTestReport != null,
            fullPass = selfPassed,
            partial = selfPartial,
            passCount = selfTestReport?.passCount ?: 0,
            totalCount = selfTestReport?.totalCount ?: 0,
        )
        Column(Modifier.fillMaxWidth().glassMaterialCard().padding(horizontal = BusHomeGeometry.CARD_PADDING_DP.dp)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp).padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    Modifier.weight(1f).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text("连通性检测", fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(600))
                    Text(
                        selfLine.text,
                        fontSize = WhaleType.Caption,
                        fontWeight = FontWeight(if (selfLine.tone == VmicSelfTestPolicy.Tone.NEUTRAL) 400 else 600),
                        color = when (selfLine.tone) {
                            VmicSelfTestPolicy.Tone.OK -> GlassPalette.Ok
                            VmicSelfTestPolicy.Tone.WARN -> GlassPalette.Warn
                            VmicSelfTestPolicy.Tone.FAIL -> GlassPalette.Danger
                            else -> GlassPalette.Ink2
                        },
                    )
                }
                if (selfTesting) {
                    SelfTestSpinner(Modifier.padding(end = 12.dp))
                }
                WhaleButton(
                    VmicSelfTestPolicy.actionLabel(selfTesting, selfTestReport != null),
                    onClick = {
                        scope.launch(Dispatchers.Main) {
                            selfTesting = true
                            selfTestStage = 0
                            selfTestReport = null
                            try {
                                val report = vm.selfTestInject()
                                selfTestReport = report
                                selfTestStage = report.stageReached
                            } catch (t: Throwable) {
                                selfTestStage = 0
                                selfTestReport = SelfTestReport(0, injectTargets.size, "检测异常：${t.message ?: t.javaClass.simpleName}", 0)
                            } finally {
                                selfTesting = false
                            }
                        }
                    },
                    tier = WhaleButtonTier.SMALL,
                    style = WhaleButtonStyle.PLAIN,
                    enabled = VmicSelfTestPolicy.canStart(selfTesting, injectRunning),
                    onClickLabel = "开始连通性检测",
                )
            }
            // 只有部分通过 / 未通过时才列出步骤：哪一步卡住一眼可见，原始报告折在最下面一行。
            if (selfLine.showSteps) {
                WhaleHairline()
                Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    VmicSelfTestPolicy.steps(injectMode).forEachIndexed { i, label ->
                        val state = VmicSelfTestPolicy.stepState(i, selfTestStage, selfPassed)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                                when (state) {
                                    VmicSelfTestPolicy.StepState.DONE -> WhaleGlyphIcon(WhaleGlyph.CHECK, tint = GlassPalette.Ok, size = 14.dp)
                                    VmicSelfTestPolicy.StepState.FAILED -> WhaleGlyphIcon(WhaleGlyph.CLOSE, tint = GlassPalette.Danger, size = 14.dp)
                                    VmicSelfTestPolicy.StepState.PENDING -> Unit
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                label,
                                fontSize = WhaleType.Callout,
                                color = if (state == VmicSelfTestPolicy.StepState.PENDING) GlassPalette.Ink3 else GlassPalette.Ink,
                            )
                        }
                    }
                    selfTestReport?.summary?.takeIf { it.isNotBlank() }?.let { summary ->
                        Text(summary, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
                    }
                }
            }
        }
    }
}

@Composable
private fun VmicSwitchRow(title: String, note: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp).padding(vertical = 8.dp),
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
private fun InfoCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .glassMaterialCard()
            .padding(horizontal = BusHomeGeometry.CARD_PADDING_DP.dp),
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
            Text(
                text = value,
                fontSize = WhaleType.Body,
                fontWeight = FontWeight(if (warn) 600 else 400),
                color = if (warn) GlassPalette.Warn else GlassPalette.Ink2,
                textAlign = TextAlign.End,
                style = WhaleType.Tabular,
                modifier = Modifier.weight(1f).padding(start = 12.dp),
            )
        }
        if (!last) WhaleHairline()
    }
}
