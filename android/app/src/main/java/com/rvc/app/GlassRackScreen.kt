package com.rvc.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlin.math.ln
import kotlin.math.pow
import top.yukonga.miuix.kmp.basic.Text

/**
 * 【磨砂玻璃 UI · 细节精修版】机架页（真实 DSP 数据与实时曲线呈现）。
 *
 * 真实数据源（全部已有，零新增业务）：
 *   rackEnabled / highpassOn+highpassHz / gateOn+gateThresholdDb /
 *   eqOn+eqGains / compOn+compThresholdDb+compRatio+compMakeupDb
 */
@Composable
fun GlassRackScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    onGoBus: () -> Unit = {},
    onGoVmic: () -> Unit = {},
    vm: RvcViewModel = viewModel(),
) {
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val rackEnabled by vm.rackEnabled.collectAsStateWithLifecycle()
    val hpOn by vm.highpassOn.collectAsStateWithLifecycle()
    val hpHz by vm.highpassHz.collectAsStateWithLifecycle()
    val gateOn by vm.gateOn.collectAsStateWithLifecycle()
    val gateTh by vm.gateThresholdDb.collectAsStateWithLifecycle()
    val eqOn by vm.eqOn.collectAsStateWithLifecycle()
    val eqGains by vm.eqGains.collectAsStateWithLifecycle()
    val compOn by vm.compOn.collectAsStateWithLifecycle()
    val compTh by vm.compThresholdDb.collectAsStateWithLifecycle()
    val compRatio by vm.compRatio.collectAsStateWithLifecycle()
    val compMakeup by vm.compMakeupDb.collectAsStateWithLifecycle()
    val deessOn by vm.deesserOn.collectAsStateWithLifecycle()
    val deessTh by vm.deesserThresholdDb.collectAsStateWithLifecycle()
    val reverbOn by vm.reverbOn.collectAsStateWithLifecycle()

    val rackContentAlpha by animateFloatAsState(
        targetValue = if (rackEnabled) 1f else .92f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(260),
        label = "rack-content-alpha",
    )
    // 审查 C10：分子、分母来自同一组可见模块（高通 / 噪声门 / 均衡器 / 去齿音 / 压缩器）。
    val rackModules = listOf(hpOn, gateOn, eqOn, deessOn, compOn)
    val activeModuleCount = rackModules.count { it }
    // 预设胶囊的选中态不靠本地 remember，而是拿实时参数反查——用户手改任何一个
    // 滑杆，选中态就会自动熄灭，不会出现"显示已选中但参数早被改过"的假高亮。
    val liveRackParams = EchidnaRack.Params(
        gateOn = gateOn,
        gateThresholdDb = gateTh,
        eqOn = eqOn,
        eqGains = eqGains,
        compOn = compOn,
        compThresholdDb = compTh,
        compRatio = compRatio,
        compMakeupDb = compMakeup,
        highpassOn = hpOn,
        highpassHz = hpHz,
        deesserOn = deessOn,
        deesserThresholdDb = deessTh,
        reverbOn = reverbOn,
    )
    val activePreset = EchidnaRackPresets.all.firstOrNull { EchidnaRackPresets.matches(it, liveRackParams) }
    val voiceProfile by vm.voiceProfile.collectAsStateWithLifecycle()
    val lastCalibration by vm.lastCalibration.collectAsStateWithLifecycle()
    val hasVoiceprint = voiceProfile != null || lastCalibration?.let { it.voicedFrames > 0 } == true

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = RackGeometry.PAGE_SIDE_PADDING_DP.dp),
        verticalArrangement = Arrangement.spacedBy(RackGeometry.SECTION_SPACING_DP.dp),
    ) {
        // 【第一波 2】四页共用页头 + 通道状态胶囊（如实投影，点按打开通道抽屉）。
        GlassEntrance(0) {
            WhalePageHeader(title = "机架") { GlobalChannelPill(vm, onClick = onGoVmic) }
        }

        var segment by remember { mutableStateOf(RackSegments.Segment.VOICE) }
        var recorderOpen by remember { mutableStateOf(false) }
        var recorderTargetHz by remember { mutableIntStateOf(RackGuidePolicy.DEFAULT_TARGET_HZ) }
        var expertExpanded by remember { mutableStateOf(activePreset == null && rackEnabled) }
        val rackReduceMotion = LocalGlassReduceMotion.current
        // 【第三波 R】机架页拆成「人声处理 | 音效与伴奏」两段，解决一页塞六类功能的信息过载。
        GlassEntrance(1) {
            AstraSegments(RackSegments.Segment.entries, segment, { it.label }, { segment = it })
        }
        if (RackSegments.showsRackModules(segment)) {
            GlassEntrance(1) {
                Column(
                    Modifier.fillMaxWidth().whaleGroupSurface().padding(vertical = RackGeometry.CARD_PADDING_DP.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = RackGeometry.CARD_PADDING_DP.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RackModuleIcon("master", active = rackEnabled)
                        Spacer(Modifier.width(RackGeometry.MODULE_ICON_GAP_DP.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            val label = if (rackEnabled) RackGuidePolicy.badge(activePreset) else "已旁路"
                            Text("效果机架 · $label", fontSize = WhaleType.Control,
                                color = GlassPalette.Ink, fontWeight = FontWeight.Bold)
                            Text(
                                text = if (rackEnabled) "$activeModuleCount / ${rackModules.size} 模块开启" else "直通旁路中",
                                fontSize = WhaleType.Caption, style = WhaleType.Tabular, color = GlassPalette.Ink2,
                            )
                        }
                        GlassSwitch(rackEnabled) { vm.setRackEnabled(it) }
                    }
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                            .padding(horizontal = RackGeometry.CARD_PADDING_DP.dp)
                            .semantics(mergeDescendants = true) { contentDescription = "效果链顺序" },
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlassPill("高通", rackEnabled && hpOn)
                        ChainArrow(rackEnabled && hpOn)
                        GlassPill("噪声门", rackEnabled && gateOn)
                        ChainArrow(rackEnabled && gateOn)
                        GlassPill("均衡", rackEnabled && eqOn)
                        ChainArrow(rackEnabled && eqOn)
                        GlassPill("去齿音", rackEnabled && deessOn)
                        ChainArrow(rackEnabled && deessOn)
                        GlassPill("压缩", rackEnabled && compOn)
                    }
                }
            }
            GlassEntrance(1) {
                Column(verticalArrangement = Arrangement.spacedBy(RackGeometry.SECTION_SPACING_DP.dp)) {
                    // 从未建立声纹时才露一条单行引导（点开录音机 Sheet）；已有声纹整条隐藏，不占机架头屏。
                    if (RackGuidePolicy.showsVoiceprintGuide(hasVoiceprint)) {
                        VoiceprintGuideBar(onClick = {
                            recorderTargetHz = vm.currentRoleRefF0()?.let { kotlin.math.round(it).toInt() } ?: RackGuidePolicy.DEFAULT_TARGET_HZ
                            recorderOpen = true
                        })
                    }
                    ScenePresetCard(activePreset = activePreset, onPick = { vm.applyScenePreset(it) })
                }
            }
            if (recorderOpen) CalibrationRecorderSheet(
                vm = vm,
                canCalibrate = !halActive,
                targetCenterHz = recorderTargetHz,
                onApplyPlan = vm::applyVoiceCalibration,
                onDismiss = { recorderOpen = false },
            )

        if (!rackEnabled) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(GlassPalette.neutralFill(), RoundedCornerShape(GlassPalette.wellRadius().dp))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Canvas(Modifier.size(14.dp)) {
                    val sw = 1.4.dp.toPx()
                    drawCircle(GlassPalette.Ink3, radius = size.minDimension * .42f, style = Stroke(sw))
                    drawLine(GlassPalette.Ink3, Offset(size.width * .5f, size.height * .44f), Offset(size.width * .5f, size.height * .72f), sw, cap = StrokeCap.Round)
                    drawCircle(GlassPalette.Ink3, radius = .85.dp.toPx(), center = Offset(size.width * .5f, size.height * .29f))
                }
                Text(
                    text = "机架已旁路，打开上方「效果机架」后生效",
                    fontSize = WhaleType.Caption,
                    color = GlassPalette.Ink2,
                )
            }
        }

        // ===== 可折叠专业调音参数区（默认收起，小白看预设、老手点开细调） =====
        GlassEntrance(3) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .whaleGroupSurface()
                    .then(if (rackReduceMotion) Modifier else Modifier.animateContentSize())
                    .graphicsLayer { alpha = rackContentAlpha },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = RackGeometry.TOUCH_TARGET_DP.dp)
                        .semantics { stateDescription = if (expertExpanded) "已展开" else "已收起" }
                        .clickable(
                            onClickLabel = if (expertExpanded) "收起专业参数" else "展开专业参数",
                            role = Role.Button,
                        ) { expertExpanded = !expertExpanded }
                        .padding(RackGeometry.CARD_PADDING_DP.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "模块调节",
                            fontSize = WhaleType.Body,
                            color = GlassPalette.Ink,
                            fontWeight = FontWeight(600),
                        )
                        Text(
                            text = if (expertExpanded) "高通 / 噪声门 / 五段均衡 / 压缩器" else "已启用 $activeModuleCount 个模块 · 点击展开微调",
                            fontSize = WhaleType.Caption,
                            color = GlassPalette.Ink3,
                        )
                    }
                    Text(
                        text = if (expertExpanded) "收起" else "展开",
                        fontSize = WhaleType.Caption,
                        color = GlassPalette.PrimaryInk,
                        fontWeight = FontWeight(600),
                    )
                }
                if (expertExpanded) {
                RackDivider()
                GlassModuleSection(
                    kind = "hpf",
                    title = "高通滤波",
                    sub = "去低频轰隆声与喷麦",
                    summary = "${hpHz.toInt()} Hz",
                    on = hpOn,
                    enabled = rackEnabled,
                    onToggle = { vm.setHighpassOn(it) },
                ) {
                    HpfCurvePreview(cutoffHz = hpHz)
                    Spacer(Modifier.height(6.dp))
                    RackSlider(
                        "切频", hpHz, 20f, 300f, 5f, unit = " Hz", dec = 0,
                        onWrite = { vm.setHighpassHz(it) },
                    )
                }
                RackDivider()
                GlassModuleSection(
                    kind = "gate",
                    title = "噪声门",
                    sub = "安静时自动压低环境底噪",
                    summary = "${gateTh.toInt()} dB",
                    on = gateOn,
                    enabled = rackEnabled,
                    onToggle = { vm.setGateOn(it) },
                ) {
                    GateCurvePreview(thresholdDb = gateTh)
                    Spacer(Modifier.height(6.dp))
                    RackSlider(
                        "门限", gateTh, -60f, 0f, 1f, unit = " dB", dec = 0,
                        onWrite = { vm.setGateThresholdDb(it) },
                    )
                }
                RackDivider()
                GlassModuleSection(
                    kind = "eq",
                    title = "均衡器",
                    sub = "五段人声频谱塑形",
                    summary = "5 段",
                    on = eqOn,
                    enabled = rackEnabled,
                    onToggle = { vm.setEqOn(it) },
                ) {
                    EqCurvePreview(gains = eqGains)
                    Spacer(Modifier.height(6.dp))
                    val labels = listOf("低频", "中低", "中频", "中高", "高频")
                    labels.forEachIndexed { i, label ->
                        RackSlider(
                            label, eqGains.getOrElse(i) { 0f }, -12f, 12f, 0.5f,
                            unit = " dB", dec = 1, showPlus = true,
                            onWrite = { vm.setEqGain(i, it) },
                        )
                    }
                }
                RackDivider()
                // 【声学 B2】去齿音：只压 5.5kHz 以上的齿音带，作用在变声后的声音上（后级）。
                GlassModuleSection(
                    kind = "deess",
                    title = "去齿音",
                    sub = "收住「s / sh / 嘶」的刺耳高频，其余频段不动",
                    summary = "${deessTh.toInt()} dB",
                    on = deessOn,
                    enabled = rackEnabled,
                    onToggle = { vm.setDeesserOn(it) },
                ) {
                    RackSlider(
                        "门限", deessTh, -50f, -10f, 1f, unit = " dB", dec = 0,
                        onWrite = { vm.setDeesserThresholdDb(it) },
                    )
                }
                RackDivider()
                GlassModuleSection(
                    kind = "comp",
                    title = "压缩器",
                    sub = "小声放大、大声压平防破音",
                    summary = "${"%.1f".format(compRatio)}:1",
                    on = compOn,
                    enabled = rackEnabled,
                    onToggle = { vm.setCompOn(it) },
                ) {
                    CompCurvePreview(thresholdDb = compTh, ratio = compRatio, makeupDb = compMakeup)
                    Spacer(Modifier.height(6.dp))
                    RackSlider(
                        "门限", compTh, -60f, 0f, 1f, unit = " dB", dec = 0,
                        onWrite = { vm.setCompThresholdDb(it) },
                    )
                    RackSlider(
                        "压缩比", compRatio, 1f, 10f, 0.5f, unit = ":1", dec = 1,
                        onWrite = { vm.setCompRatio(it) },
                    )
                    RackSlider(
                        "补偿", compMakeup, 0f, 12f, 0.5f, unit = " dB", dec = 1, showPlus = true,
                        onWrite = { vm.setCompMakeupDb(it) },
                    )
                }
                }
            }
        }
        // 音频体验区：面板内部已是 6 张独立磨砂子卡，外层不再套一层玻璃卡
        // （玻璃套玻璃会把两层半透明叠成一片灰雾，正是本轮要消灭的"脏"观感）。
        }
        GlassEntrance(5) { AudioExperiencePanel(onApplyCalibration=vm::applyVoiceCalibration,canCalibrate=!halActive,vm=vm,cards=RackSegments.panelCards(segment)) }
    }
}

/** 精致内凹触感开关（全 App 共用：机架 / 声卡 / 设置 / Gallery） */
@Composable
fun GlassSwitch(
    on: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val reduceMotion = LocalGlassReduceMotion.current
    val clay = GlassPalette.skin == "clay"
    val light = GlassPalette.themeMode == "light"

    val pressScale by animateFloatAsState(
        targetValue = if (pressed) .94f else 1f,
        animationSpec = GlassMotion.press(reduceMotion),
        label = "switch-press",
    )
    val trackTop by animateColorAsState(
        targetValue = (if (on) GlassPalette.heroStartTop() else GlassPalette.switchTrack(false))
            .copy(alpha = if (enabled) 1f else .45f),
        animationSpec = if (reduceMotion) snap() else tween(200),
        label = "switch-track-top",
    )
    val trackBottom by animateColorAsState(
        targetValue = (if (on) GlassPalette.heroStartBottom() else GlassPalette.switchTrackOffBottom())
            .copy(alpha = if (enabled) 1f else .45f),
        animationSpec = if (reduceMotion) snap() else tween(200),
        label = "switch-track-bottom",
    )
    val thumbX by animateDpAsState(
        targetValue = if (on) 23.dp else 3.dp,
        animationSpec = GlassMotion.snappy(reduceMotion),
        label = "switch-thumb-x",
    )

    Box(
        modifier = Modifier
            .width(50.dp)
            .height(48.dp)
            .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
            .semantics {
                role = Role.Switch
                stateDescription = if (on) "已开启" else "已关闭"
            }
            .clickable(interactionSource = interaction, indication = null, enabled = enabled) { onChange(!on) }
            .debugBounds("switch", BuildConfig.DEBUG),
        contentAlignment = Alignment.Center,
    ) {
        val pill = WhaleRadius.Pill
        Box(
            modifier = Modifier
                .width(48.dp)
                .height(28.dp)
                .clip(pill)
                .background(Brush.verticalGradient(listOf(trackTop, trackBottom)))
                .border(
                    width = .9.dp,
                    color = if (on) GlassPalette.Primary.copy(alpha = .55f) else GlassPalette.wellBorder(),
                    shape = pill,
                )
                .drawBehind {
                    // 非纯色轨道状态标：左端 "I"（开启） / 右端 "○"（关闭）
                    if (on) {
                        drawLine(
                            color = GlassPalette.switchOnMark(),
                            start = Offset(11.dp.toPx(), size.height * .32f),
                            end = Offset(11.dp.toPx(), size.height * .68f),
                            strokeWidth = 1.6.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    } else {
                        drawCircle(
                            color = GlassPalette.switchOffRing(),
                            radius = 3.2.dp.toPx(),
                            center = Offset(size.width - 11.dp.toPx(), size.height * .5f),
                            style = Stroke(1.3.dp.toPx()),
                        )
                    }
                },
        ) {
            Box(
                modifier = Modifier
                    .offset { androidx.compose.ui.unit.IntOffset(thumbX.roundToPx(), 3.dp.roundToPx()) }
                    .size(22.dp)
                    .then(
                        if (clay) Modifier.shadow(
                            4.dp, CircleShape,
                            ambientColor = GlassPalette.ClayShadow.copy(alpha = .56f),
                            spotColor = GlassPalette.ClayShadow,
                        ) else Modifier.shadow(
                            2.5.dp, CircleShape,
                            ambientColor = GlassPalette.switchThumbShadowAmbient(),
                            spotColor = GlassPalette.switchThumbShadowSpot(),
                        ),
                    )
                    .clip(CircleShape)
                    .background(GlassPalette.switchThumb().copy(alpha = if (enabled) 1f else .55f))
                    .drawBehind {
                        // 开启态拇指中心珊瑚微点，增强机械质感
                        if (on && enabled) {
                            drawCircle(
                                color = GlassPalette.Primary.copy(alpha = .75f),
                                radius = 2.6.dp.toPx(),
                                center = center,
                            )
                        }
                    },
            )
        }
    }
}

@Composable
private fun GlassPill(label: String, on: Boolean) {
    val reduceMotion = LocalGlassReduceMotion.current
    val clay = GlassPalette.skin == "clay"
    val pillTextColor by animateColorAsState(
        targetValue = if (on) GlassPalette.PrimaryInk else GlassPalette.Ink2,
        animationSpec = if (reduceMotion) snap() else tween(260),
        label = "rack-pill-text-$label",
    )
    val pillBackground by animateColorAsState(
        targetValue = when {
            clay && on -> lerp(GlassPalette.Surface, GlassPalette.Primary, .14f)
            clay -> GlassPalette.Surface
            on -> GlassPalette.primarySoft()
            else -> GlassPalette.wellBackground()
        },
        animationSpec = if (reduceMotion) snap() else tween(260),
        label = "rack-pill-background-$label",
    )
    val pillBorder by animateColorAsState(
        targetValue = if (on) GlassPalette.primaryRim() else GlassPalette.wellBorder(),
        animationSpec = if (reduceMotion) snap() else tween(260),
        label = "rack-pill-border-$label",
    )
    val pillShape = WhaleRadius.Pill
    Row(
        modifier = Modifier
            .then(
                if (clay) Modifier.shadow(
                    3.dp, pillShape,
                    ambientColor = GlassPalette.ClayShadow.copy(alpha = .34f),
                    spotColor = GlassPalette.ClayShadow.copy(alpha = .48f),
                ) else Modifier,
            )
            .clip(pillShape)
            .background(pillBackground)
            .border(.8.dp, pillBorder, pillShape)
            .padding(horizontal = 10.dp, vertical = 5.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(if (on) GlassPalette.Primary else GlassPalette.Ink3.copy(alpha = .45f)),
        )
        Text(
            text = label,
            fontSize = WhaleType.Caption,
            color = pillTextColor,
            fontWeight = FontWeight(if (on) 600 else 500),
        )
    }
}

@Composable
private fun ChainArrow(active: Boolean) {
    val col = if (active) GlassPalette.Primary.copy(alpha = .75f) else GlassPalette.Ink3.copy(alpha = .45f)
    Canvas(Modifier.size(10.dp)) {
        val p = Path().apply {
            moveTo(size.width * .28f, size.height * .20f)
            lineTo(size.width * .72f, size.height * .50f)
            lineTo(size.width * .28f, size.height * .80f)
        }
        drawPath(p, col, style = Stroke(1.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/**
 * 场景预设卡：与「效果机架」「效果链顺序」同一张白底分组卡。点一个预设一步到位——
 * 机架参数 + （场景预设带的）检索 / 保护 / 包络 + 按个人声纹算出的移调，套用后由通知说明为什么这么调。
 */
@Composable
private fun ScenePresetCard(activePreset: EchidnaRackPresets.Preset?, onPick: (EchidnaRackPresets.Preset) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val more = remember { EchidnaRackPresets.all.filterNot { it.id in featuredScenes } }
    val chosen = activePreset?.id
    val current = RackGuidePolicy.badge(activePreset)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AstraSection(
            "场景预设",
            if (expanded) "收起" else "全部 ${EchidnaRackPresets.all.size} 款",
            { expanded = !expanded },
        )
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(RackGeometry.SECTION_SPACING_DP.dp)) {
            for (pair in featuredScenes.entries.chunked(2)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(RackGeometry.SECTION_SPACING_DP.dp)) {
                    for ((id, art) in pair) {
                        val preset = EchidnaRackPresets.all.first { it.id == id }
                        SceneArtwork(
                            modifier = Modifier.weight(1f),
                            art = art,
                            title = preset.title,
                            active = id == chosen,
                            onClick = { onPick(preset) },
                        )
                    }
                }
            }
            if (expanded) {
                Column(Modifier.fillMaxWidth().whaleGroupSurface()) {
                    more.forEachIndexed { index, preset ->
                        val active = preset.id == chosen
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = RackGeometry.TOUCH_TARGET_DP.dp)
                                .selectable(active, role = Role.RadioButton) { onPick(preset) }
                                .padding(horizontal = RackGeometry.CARD_PADDING_DP.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(preset.title, fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight.Bold)
                                if (preset.subtitle.isNotBlank()) {
                                    Text(preset.subtitle, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
                                }
                            }
                            if (active) AstraCheck()
                        }
                        if (index != more.lastIndex) WhaleRowDivider()
                    }
                }
            }
        }
        // 选中态只看实时反查，手动改参立即回到自定义。折叠时也保留非首屏预设的名称。
        val hint = activePreset?.subtitle.orEmpty()
        if (hint.isNotBlank() || chosen == null || chosen !in featuredScenes) {
            Text(if (hint.isBlank()) "当前 · $current" else "$current · $hint",
                Modifier.padding(horizontal = 4.dp), fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
        }
    }
}

private val featuredScenes = linkedMapOf(
    EchidnaRackPresets.Id.M2F to AstraArt.Note,
    EchidnaRackPresets.Id.F2M to AstraArt.Planet,
    EchidnaRackPresets.Id.ANCHOR to AstraArt.Mic,
    EchidnaRackPresets.Id.GAME_NOISE to AstraArt.Game,
)

@Composable
private fun SceneArtwork(modifier: Modifier, art: AstraArt, title: String, active: Boolean, onClick: () -> Unit) {
    Column(
        modifier.whaleGroupSurface()
            .border(if (active) 2.dp else 1.dp, if (active) GlassPalette.PrimaryInk else GlassPalette.Line, WhaleRadius.Large)
            .selectable(active, role = Role.RadioButton, onClick = onClick)
            .padding(3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().clip(WhaleRadius.Large)) {
            AstraArtwork(art, Modifier.fillMaxWidth().height(96.dp))
            if (active) AstraCheck(Modifier.align(Alignment.TopEnd).padding(7.dp))
        }
        Box(Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 4.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center) {
            Text(title, fontSize = WhaleType.Body, fontWeight = FontWeight.Bold,
                color = if (active) GlassPalette.PrimaryInk else GlassPalette.Ink)
        }
    }
}

/** 从未建立声纹时的单行引导条：点按直接打开沉浸式录音机 Sheet。 */
@Composable
private fun VoiceprintGuideBar(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = RackGeometry.TOUCH_TARGET_DP.dp)
            .clip(GlassPalette.PillShape)
            .background(GlassPalette.neutralFill())
            .clickable(role = Role.Button, onClickLabel = "打开声纹录音", onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = RackGuidePolicy.GUIDE_TEXT,
            fontSize = WhaleType.Caption,
            color = GlassPalette.PrimaryInk,
            fontWeight = FontWeight(600),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

/** DSP 模块线性向量图标徽章（高通 / 噪声门 / 均衡器 / 压缩器 / 总机架） */
@Composable
private fun RackModuleIcon(kind: String, active: Boolean) {
    val shape = WhaleRadius.Small
    // 【去 AI 味 G3】图标不再装进粉底描边徽章：开启时只给一块中性浅底，关闭时只有线条图标。
    val bg = if (active) GlassPalette.neutralFill() else Color.Transparent
    val rim = Color.Transparent
    val tint = if (active) GlassPalette.PrimaryInk else GlassPalette.Ink3
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(shape)
            .background(bg)
            .border(.8.dp, rim, shape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(18.dp)) {
            val w = size.width
            val h = size.height
            val sw = 1.65.dp.toPx()
            val stroke = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
            when (kind) {
                "hpf" -> {
                    // 高通曲线图标
                    val p = Path().apply {
                        moveTo(w * .10f, h * .82f)
                        lineTo(w * .38f, h * .28f)
                        lineTo(w * .90f, h * .28f)
                    }
                    drawPath(p, tint, style = stroke)
                    drawCircle(tint, radius = 2.dp.toPx(), center = Offset(w * .38f, h * .28f))
                }
                "gate" -> {
                    // 噪声门阶跃门限图标
                    drawLine(tint.copy(alpha = .45f), Offset(w * .10f, h * .55f), Offset(w * .90f, h * .55f), 1.dp.toPx())
                    val p = Path().apply {
                        moveTo(w * .10f, h * .82f)
                        lineTo(w * .45f, h * .82f)
                        lineTo(w * .45f, h * .22f)
                        lineTo(w * .90f, h * .22f)
                    }
                    drawPath(p, tint, style = stroke)
                }
                "eq" -> {
                    // 三柱均衡器图标
                    drawLine(tint, Offset(w * .20f, h * .16f), Offset(w * .20f, h * .84f), sw, cap = StrokeCap.Round)
                    drawLine(tint, Offset(w * .50f, h * .16f), Offset(w * .50f, h * .84f), sw, cap = StrokeCap.Round)
                    drawLine(tint, Offset(w * .80f, h * .16f), Offset(w * .80f, h * .84f), sw, cap = StrokeCap.Round)
                    drawCircle(tint, radius = 2.4.dp.toPx(), center = Offset(w * .20f, h * .64f))
                    drawCircle(tint, radius = 2.4.dp.toPx(), center = Offset(w * .50f, h * .34f))
                    drawCircle(tint, radius = 2.4.dp.toPx(), center = Offset(w * .80f, h * .54f))
                }
                "deess" -> {
                    // 去齿音：平直后在高频端下压的曲线
                    val p = Path().apply {
                        moveTo(w * .10f, h * .40f)
                        lineTo(w * .56f, h * .40f)
                        lineTo(w * .90f, h * .78f)
                    }
                    drawPath(p, tint, style = stroke)
                    drawCircle(tint, radius = 2.2.dp.toPx(), center = Offset(w * .56f, h * .40f))
                }
                "comp" -> {
                    // 压缩器拐点曲线图标
                    val p = Path().apply {
                        moveTo(w * .12f, h * .86f)
                        lineTo(w * .54f, h * .44f)
                        lineTo(w * .88f, h * .30f)
                    }
                    drawPath(p, tint, style = stroke)
                    drawCircle(tint, radius = 2.2.dp.toPx(), center = Offset(w * .54f, h * .44f))
                }
                else -> {
                    // 总机架双推子图标
                    drawLine(tint, Offset(w * .14f, h * .34f), Offset(w * .86f, h * .34f), sw, cap = StrokeCap.Round)
                    drawLine(tint, Offset(w * .14f, h * .68f), Offset(w * .86f, h * .68f), sw, cap = StrokeCap.Round)
                    drawCircle(tint, radius = 2.5.dp.toPx(), center = Offset(w * .64f, h * .34f))
                    drawCircle(tint, radius = 2.5.dp.toPx(), center = Offset(w * .36f, h * .68f))
                }
            }
        }
    }
}

/** 高通滤波响应曲线（真实跟随 cutoffHz 20..300Hz，纯数据驱动，无空闲帧动画） */
@Composable
private fun HpfCurvePreview(cutoffHz: Float) {
    val gridCol = GlassPalette.Line
    val accent = GlassPalette.Primary
    val wellShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    val fMin = 20f
    val fMax = 2000f
    fun freqFrac(f: Float): Float = (ln(f / fMin) / ln(fMax / fMin)).coerceIn(0f, 1f)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(74.dp)
            .background(GlassPalette.neutralFill(), wellShape),
    ) {
        Canvas(Modifier.fillMaxSize().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 19.dp)) {
            val w = size.width
            val h = size.height
            fun freqToX(f: Float): Float = freqFrac(f) * w

            // 对数网格线与下方刻度文案一一精准对齐
            listOf(100f, 300f, 1000f).forEach { f ->
                val gx = freqToX(f)
                drawLine(gridCol, Offset(gx, 0f), Offset(gx, h), .8.dp.toPx())
            }
            val topY = h * .20f
            val botY = h * .92f
            drawLine(gridCol, Offset(0f, topY), Offset(w, topY), .8.dp.toPx())

            val curve = Path()
            val fill = Path()
            val steps = 48
            for (i in 0..steps) {
                val frac = i.toFloat() / steps
                val freq = fMin * (fMax / fMin).pow(frac)
                val ratio = cutoffHz / freq
                val mag = 1f / kotlin.math.sqrt(1f + ratio.pow(4))
                val db = (20.0 * kotlin.math.log10(mag.coerceAtLeast(0.01f).toDouble())).toFloat().coerceIn(-30f, 0f)
                val y = topY + (-db / 30f) * (botY - topY)
                val x = frac * w
                if (i == 0) {
                    curve.moveTo(x, y)
                    fill.moveTo(x, h)
                    fill.lineTo(x, y)
                } else {
                    curve.lineTo(x, y)
                    fill.lineTo(x, y)
                }
            }
            fill.lineTo(w, h)
            fill.close()

            drawPath(
                fill,
                Brush.verticalGradient(listOf(accent.copy(alpha = .28f), accent.copy(alpha = .02f))),
            )
            drawPath(curve, accent, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

            val cx = freqToX(cutoffHz)
            val cy = topY + (3f / 30f) * (botY - topY)
            drawLine(
                accent.copy(alpha = .55f),
                Offset(cx, cy), Offset(cx, h),
                1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())),
            )
            drawCircle(accent, radius = 3.5.dp.toPx(), center = Offset(cx, cy))
            drawCircle(GlassPalette.rackCurveKnot(), radius = 1.6.dp.toPx(), center = Offset(cx, cy))
        }
        androidx.compose.foundation.layout.BoxWithConstraints(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, bottom = 3.dp),
        ) {
            val w = maxWidth
            Text("20Hz", fontSize = WhaleType.Micro, color = GlassPalette.Ink3, modifier = Modifier.align(Alignment.CenterStart))
            Text(
                "100Hz", fontSize = WhaleType.Micro, color = GlassPalette.Ink3,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.width(34.dp).offset(x = (w * freqFrac(100f) - 17.dp).coerceAtLeast(24.dp)),
            )
            Text(
                "300Hz", fontSize = WhaleType.Micro, color = GlassPalette.Ink3,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.width(34.dp).offset(x = w * freqFrac(300f) - 17.dp),
            )
            Text("2kHz", fontSize = WhaleType.Micro, color = GlassPalette.Ink3, modifier = Modifier.align(Alignment.CenterEnd))
        }
    }
}

/** 噪声门传输曲线（真实跟随 thresholdDb -60..0 dB） */
@Composable
private fun GateCurvePreview(thresholdDb: Float) {
    val gridCol = GlassPalette.Line
    val accent = GlassPalette.Primary
    val wellShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .background(GlassPalette.neutralFill(), wellShape),
    ) {
        Canvas(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 10.dp)) {
            val w = size.width
            val h = size.height
            drawLine(
                gridCol, Offset(0f, h), Offset(w, 0f), 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())),
            )
            val pct = ((thresholdDb + 60f) / 60f).coerceIn(0.05f, 0.95f)
            val kx = w * pct
            val ky = h * (1f - pct)

            drawRect(
                color = GlassPalette.Ink3.copy(alpha = .08f),
                topLeft = Offset.Zero,
                size = Size(kx, h),
            )
            val p = Path().apply {
                moveTo(0f, h * .96f)
                lineTo(kx * .92f, h * .94f)
                lineTo(kx, ky)
                lineTo(w, 0f)
            }
            drawPath(p, accent, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawLine(
                accent.copy(alpha = .5f), Offset(kx, 0f), Offset(kx, h), 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())),
            )
            drawCircle(accent, radius = 3.5.dp.toPx(), center = Offset(kx, ky))
            drawCircle(GlassPalette.rackCurveKnot(), radius = 1.6.dp.toPx(), center = Offset(kx, ky))
        }
        Text(
            text = "门限 ${thresholdDb.toInt()} dB",
            fontSize = WhaleType.Micro,
            color = GlassPalette.Ink3,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.align(Alignment.TopStart).padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

/** 5 段均衡器频谱曲线（节点与底部 5 列文案严格同心对齐） */
@Composable
private fun EqCurvePreview(gains: List<Float>) {
    val gridCol = GlassPalette.Line
    val accent = GlassPalette.Primary
    val wellShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(74.dp)
            .background(GlassPalette.neutralFill(), wellShape),
    ) {
        Canvas(Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 10.dp, bottom = 20.dp)) {
            val w = size.width
            val h = size.height
            val midY = h / 2f
            drawLine(gridCol, Offset(0f, midY), Offset(w, midY), 1.dp.toPx())

            // 五等分槽中心 (i + 0.5) / 5f，与下方 5 个 weight(1f) 居中标签达成 0px 级对齐
            val pts = List(5) { i ->
                val g = gains.getOrElse(i) { 0f }.coerceIn(-12f, 12f)
                Offset(w * ((i + 0.5f) / 5f), midY - (g / 12f) * (h * .44f))
            }
            val curve = Path().apply {
                moveTo(0f, pts[0].y)
                lineTo(pts[0].x, pts[0].y)
                for (i in 0 until pts.size - 1) {
                    val midX = (pts[i].x + pts[i + 1].x) / 2f
                    cubicTo(midX, pts[i].y, midX, pts[i + 1].y, pts[i + 1].x, pts[i + 1].y)
                }
                lineTo(w, pts.last().y)
            }
            val fill = Path().apply {
                addPath(curve)
                lineTo(w, midY)
                lineTo(0f, midY)
                close()
            }
            drawPath(fill, accent.copy(alpha = .18f))
            drawPath(curve, accent, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
            pts.forEach { pt ->
                drawLine(gridCol, Offset(pt.x, 0f), Offset(pt.x, h), .7.dp.toPx())
                drawCircle(accent, radius = 3.2.dp.toPx(), center = pt)
                drawCircle(GlassPalette.rackCurveKnot(), radius = 1.4.dp.toPx(), center = pt)
            }
        }
        Row(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp),
        ) {
            listOf("低", "中低", "中", "中高", "高").forEach {
                Text(
                    text = it,
                    fontSize = WhaleType.Micro,
                    color = GlassPalette.Ink3,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** 压缩器传输曲线（真实跟随 thresholdDb / ratio / makeupDb） */
@Composable
private fun CompCurvePreview(thresholdDb: Float, ratio: Float, makeupDb: Float) {
    val gridCol = GlassPalette.Line
    val accent = GlassPalette.Primary
    val wellShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .background(GlassPalette.neutralFill(), wellShape),
    ) {
        Canvas(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 10.dp)) {
            val w = size.width
            val h = size.height
            fun dbToX(db: Float) = ((db + 60f) / 60f).coerceIn(0f, 1f) * w
            fun dbToY(db: Float) = h - ((db + 60f) / 60f).coerceIn(0f, 1f) * h

            // 1:1 参考对角线
            drawLine(
                gridCol, Offset(0f, h), Offset(w, 0f), 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())),
            )
            val safeRatio = ratio.coerceAtLeast(1f)
            val outAtMin = (-60f + makeupDb).coerceIn(-60f, 0f)
            val outAtTh = (thresholdDb + makeupDb).coerceIn(-60f, 0f)
            val outAtMax = (thresholdDb + (0f - thresholdDb) / safeRatio + makeupDb).coerceIn(-60f, 0f)

            val p = Path().apply {
                moveTo(dbToX(-60f), dbToY(outAtMin))
                lineTo(dbToX(thresholdDb), dbToY(outAtTh))
                lineTo(dbToX(0f), dbToY(outAtMax))
            }
            drawPath(p, accent, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            val kx = dbToX(thresholdDb)
            val ky = dbToY(outAtTh)
            drawCircle(accent, radius = 3.5.dp.toPx(), center = Offset(kx, ky))
            drawCircle(GlassPalette.rackCurveKnot(), radius = 1.6.dp.toPx(), center = Offset(kx, ky))
        }
        Text(
            text = "${thresholdDb.toInt()}dB · ${"%.1f".format(ratio)}:1 · +${"%.1f".format(makeupDb)}dB",
            fontSize = WhaleType.Micro,
            color = GlassPalette.Ink3,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.align(Alignment.TopStart).padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

/** 展开式 DSP 模块卡：向量图标 + 标题/说明 + 参数摘要胶囊 + 开关 + 展开参数/曲线 */
@Composable
private fun GlassModuleSection(
    kind: String,
    title: String,
    sub: String,
    summary: String,
    on: Boolean,
    enabled: Boolean = true,
    onToggle: (Boolean) -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().animateContentSize(
            animationSpec = if (LocalGlassReduceMotion.current) snap()
            else tween(320, easing = CubicBezierEasing(.2f, .8f, .2f, 1f)),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = RackGeometry.CARD_PADDING_DP.dp, vertical = RackGeometry.MODULE_HEADER_V_PADDING_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RackModuleIcon(kind, active = enabled && on)
            Spacer(Modifier.width(RackGeometry.MODULE_ICON_GAP_DP.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(
                        text = title,
                        fontSize = WhaleType.Headline,
                        color = if (enabled) GlassPalette.Ink else GlassPalette.Ink3,
                        fontWeight = FontWeight(600),
                    )
                    Text(
                        text = summary,
                        fontSize = WhaleType.Micro,
                        color = if (enabled && on) GlassPalette.PrimaryInk else GlassPalette.Ink3,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight(600),
                        modifier = Modifier
                            .clip(WhaleRadius.Small)
                            .background(if (enabled && on) GlassPalette.primarySoft() else GlassPalette.wellBackground())
                            .padding(horizontal = 6.dp, vertical = 1.5.dp),
                    )
                }
                Text(sub, fontSize = WhaleType.Caption, color = GlassPalette.Ink3)
            }
            GlassSwitch(on = on, enabled = enabled, onChange = onToggle)
        }
        if (on) {
            Column(
                modifier = Modifier
                    .padding(horizontal = RackGeometry.CARD_PADDING_DP.dp)
                    .padding(bottom = 10.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun RackDivider() = Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))

@Composable
private fun RackSlider(
    label: String, value: Float, min: Float, max: Float, step: Float,
    unit: String, dec: Int = 0, showPlus: Boolean = false,
    onWrite: (Float) -> Unit,
) {
    var dragging by remember { mutableStateOf(false) }
    val reduceMotion = LocalGlassReduceMotion.current
    val valueColor by animateColorAsState(
        targetValue = if (dragging) GlassPalette.Primary else GlassPalette.Ink,
        animationSpec = if (reduceMotion) snap() else tween(180),
        label = "rack-slider-value-$label",
    )
    val valueText = RackSliderMath.format(value, dec, unit, showPlus)
    // 滑杆画布本身已是 48dp 触控区，外层纵向留白收紧，整体高度与旧版接近。
    Column(Modifier.padding(vertical = 2.dp)) {
        // 标题行只做视觉；读屏信息（名称 + 当前值）统一由下方滑杆节点提供，避免重复朗读。
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clearAndSetSemantics { }) {
            Text(label, fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(500))
            Spacer(Modifier.weight(1f))
            Text(
                text = valueText,
                fontSize = WhaleType.Callout,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight(600),
                color = valueColor,
            )
        }
        RackHtmlRange(
            value = value,
            min = min,
            max = max,
            label = label,
            valueText = valueText,
            steps = RackSliderMath.steps(min, max, step),
            onDragState = { dragging = it },
            onWrite = { onWrite(RackSliderMath.snap(it, min, max, step)) },
            valueRange = min..max,
        )
    }
}

@Composable
private fun RackHtmlRange(
    value: Float,
    min: Float,
    max: Float,
    label: String,
    valueText: String,
    steps: Int,
    onDragState: (Boolean) -> Unit,
    onWrite: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
) {
    var widthPx by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf(false) }
    val clay = GlassPalette.skin == "clay"
    val grooveBg = GlassPalette.wellBackground()
    val grooveBorder = GlassPalette.wellBorder()
    val thumbScale by animateFloatAsState(
        targetValue = if (dragging) 1.18f else 1f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(
            200, easing = CubicBezierEasing(.3f, 1.6f, .5f, 1f),
        ),
        label = "rack-range-thumb-scale",
    )
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(RackGeometry.SLIDER_HEIGHT_DP.dp)
            .onSizeChanged { widthPx = it.width }
            // 阶段 2-3：原先纯 Canvas 拖拽读屏完全无法操作；现在暴露为可调进度条（名称 / 当前值 / 量程 / 步进），
            // TalkBack 上下滑即可调参，与拖拽共用同一个写回口与步进吸附。
            .semantics {
                contentDescription = label
                stateDescription = valueText
                progressBarRangeInfo = ProgressBarRangeInfo(value.coerceIn(min, max), min..max, steps)
                setProgress { target ->
                    onWrite(target.coerceIn(min, max))
                    true
                }
            }
            .pointerInput(min, max, widthPx) {
                detectTapGestures { pos ->
                    RackSliderMath.valueAt(pos.x, widthPx.toFloat(), RackGeometry.SLIDER_THUMB_PAD_DP.dp.toPx(), min, max)?.let(onWrite)
                }
            }
            .pointerInput(min, max, widthPx) {
                fun writeAt(x: Float) {
                    RackSliderMath.valueAt(x, widthPx.toFloat(), RackGeometry.SLIDER_THUMB_PAD_DP.dp.toPx(), min, max)?.let(onWrite)
                }
                detectDragGestures(
                    onDragStart = { pos -> dragging = true; onDragState(true); writeAt(pos.x) },
                    onDragEnd = { dragging = false; onDragState(false) },
                    onDragCancel = { dragging = false; onDragState(false) },
                    onDrag = { change, _ -> change.consume(); writeAt(change.position.x) },
                )
            },
    ) {
        val pad = RackGeometry.SLIDER_THUMB_PAD_DP.dp.toPx()
        val trackLen = (size.width - pad * 2f).coerceAtLeast(1f)
        val pct = ((value - valueRange.start) / (valueRange.endInclusive - valueRange.start)).coerceIn(0f, 1f)
        val y = size.height / 2f
        val thumbX = pad + trackLen * pct
        val accent = GlassPalette.Primary
        val trackH = if (clay) 8.dp.toPx() else 6.dp.toPx()

        // 精细刻度线
        for (t in 0..4) {
            val tx = pad + trackLen * (t / 4f)
            drawLine(grooveBorder, Offset(tx, y + trackH * .8f), Offset(tx, y + trackH * 1.45f), 1.dp.toPx())
        }

        // 内凹滑槽
        drawRoundRect(
            color = grooveBg,
            topLeft = Offset(pad, y - trackH / 2f),
            size = Size(trackLen, trackH),
            cornerRadius = CornerRadius(trackH / 2f),
        )
        drawRoundRect(
            color = grooveBorder,
            topLeft = Offset(pad, y - trackH / 2f),
            size = Size(trackLen, trackH),
            cornerRadius = CornerRadius(trackH / 2f),
            style = Stroke(.7.dp.toPx()),
        )

        // 双极/单极活性填充
        val bipolar = min < 0f && max > 0f
        val startX = if (bipolar) pad + trackLen * (-min / (max - min)) else pad
        val fillLeft = minOf(startX, thumbX)
        val fillW = kotlin.math.abs(thumbX - startX)
        if (fillW > 1f) {
            drawRoundRect(
                brush = Brush.horizontalGradient(listOf(accent.copy(alpha = .76f), accent)),
                topLeft = Offset(fillLeft, y - trackH / 2f),
                size = Size(fillW, trackH),
                cornerRadius = CornerRadius(trackH / 2f),
            )
        }
        if (bipolar) {
            drawLine(
                GlassPalette.Ink3.copy(alpha = .65f),
                Offset(startX, y - trackH * 1.25f),
                Offset(startX, y - trackH * .55f),
                1.2.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }

        // 精密旋钮拇指
        val radius = 10.dp.toPx() * thumbScale
        drawCircle(GlassPalette.rackSliderThumbShadow(), radius + 1.dp.toPx(), Offset(thumbX, y + 1.dp.toPx()))
        drawCircle(GlassPalette.sliderThumb(), radius, Offset(thumbX, y))
        drawCircle(if (dragging) accent else grooveBorder, radius, Offset(thumbX, y), style = Stroke(1.1.dp.toPx()))
        drawCircle(accent, radius * .28f, Offset(thumbX, y))
    }
}
