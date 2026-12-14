package com.rvc.app

import com.rvc.app.inject.InjectMode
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
 * 【磨砂玻璃 UI · 细节精修版】声卡页（真实数据）。
 */
@Composable
fun GlassVmicScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    onGoBus: () -> Unit = {},
    vm: RvcViewModel = viewModel(),
) {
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        GlassEntrance(0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, start = 2.dp, end = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "虚拟麦通道",
                    fontSize = GlassPalette.Compact.PageTitle.sp,
                    color = GlassPalette.Ink,
                    fontWeight = FontWeight(700),
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "完成",
                    fontSize = 14.sp,
                    color = GlassPalette.Primary,
                    fontWeight = FontWeight(600),
                    modifier = Modifier
                        .clip(GlassPalette.PillShape)
                        .background(GlassPalette.primarySoft())
                        .clickable { onGoBus() }
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }
        }

        // ===== 全自动智能通道卡片（彻底移除令人困惑的手动 6 通道勾选） =====
        GlassEntrance(1) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .glassMaterialCard()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    VmicIconBadge("mic", active = injectRunning)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "自动注入通道",
                            fontSize = 15.sp,
                            color = GlassPalette.Ink,
                            fontWeight = FontWeight(700),
                        )
                        Text(
                            text = when {
                                injectMode == InjectMode.NORMAL -> "当前为仅本机试听，不接管其他应用麦克风"
                                liveTargets.isNotEmpty() -> "当前注入通道：${liveTargets.joinToString(" / ")}"
                                 injectRunning && injectAuto -> "已就绪 · 待命（目标 App 开麦自动接管）"
                                 else -> "按 Shizuku 免 Root → Root 优先级自动选择注入通道"
                            },
                            fontSize = 12.sp,
                            color = if (liveTargets.isNotEmpty()) GlassPalette.Ok else GlassPalette.Ink2,
                        )
                    }
                    Text(
                        text = "48 kHz",
                        fontSize = 10.5.sp,
                        color = if (halActive) GlassPalette.Ok else GlassPalette.Ink2,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight(700),
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(if (halActive) GlassPalette.okSoft() else GlassPalette.wellBackground())
                            .border(.8.dp, if (halActive) GlassPalette.okRim() else GlassPalette.wellBorder(), RoundedCornerShape(7.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }

        // ===== M1 注入模式：明确区分 Shizuku、Root 与普通试听 =====
        Column(Modifier.fillMaxWidth().glassMaterialCard().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("注入模式", fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(700))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(InjectMode.SHIZUKU to "Shizuku 免Root", InjectMode.ROOT to "Root", InjectMode.NORMAL to "普通").forEach { (mode, title) ->
                    val selected = injectMode == mode
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(GlassPalette.PillShape)
                            .background(if (selected) GlassPalette.primarySoft() else GlassPalette.wellBackground())
                            .border(1.dp, if (selected) GlassPalette.Primary else GlassPalette.wellBorder(), GlassPalette.PillShape)
                            .semantics { role = Role.RadioButton; this.selected = selected }
                            .clickable(enabled = !injectOpening) { vm.setInjectMode(mode) }
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = title,
                            color = if (selected) GlassPalette.Primary else GlassPalette.Ink2,
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight(700) else FontWeight(500),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Text(
                if (injectMode == InjectMode.SHIZUKU) "Shizuku 授权：${if (snapshot?.shizukuGranted == true) "已授权" else "未授权/未安装"} · 音频路由权限首次启动时验证"
                else if (injectMode == InjectMode.ROOT) "Root TCP helper 模式"
                else "普通模式不注入，对方可能听到原声",
                fontSize = 11.5.sp, color = GlassPalette.Ink3
            )
        }

        // ===== 注入主开关与路由保护 =====
        GlassEntrance(2) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .glassMaterialCard()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    VmicIconBadge("route", active = injectRunning)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "启用注入通道",
                            fontSize = 15.5.sp,
                            color = GlassPalette.Ink,
                            fontWeight = FontWeight(700),
                        )
                        Text(
                            text = when {
                                injectRunning && injectMode == InjectMode.SHIZUKU -> "系统音频策略已注册（Shizuku 免 Root）"
                                injectRunning -> "系统音频策略已注册（Root）"
                                injectOpening -> "正在建立注入通道…"
                                injectMode == InjectMode.NORMAL -> "未启用 · 普通模式不注入"
                                else -> "未启用 · 开启后可注入虚拟麦克风"
                            },
                            fontSize = 12.sp,
                            color = if (injectRunning) GlassPalette.Ok else GlassPalette.Ink3,
                        )
                    }
                    if (injectOpening) {
                        GlassSwitch(on = false, enabled = false, onChange = { })
                    } else {
                        GlassSwitch(on = injectRunning, enabled = injectMode != InjectMode.NORMAL, onChange = { on ->
                            scope.launch(Dispatchers.Main) { vm.setInjectRunning(on) }
                        })
                    }
                }

                Box(Modifier.fillMaxWidth().height(.8.dp).background(GlassPalette.Line))

                // 按需注入（仅在目标应用录音时接管）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "按需注入",
                            fontSize = 14.sp,
                            color = GlassPalette.Ink,
                            fontWeight = FontWeight(600),
                        )
                        val autoSub = when {
                            !injectAuto -> "关闭 · 策略常驻挂载"
                            liveTargets.isNotEmpty() -> "正在接管：${liveTargets.joinToString(" / ")}"
                            else -> "仅在微信/游戏录音时接管，空闲归还麦克风"
                        }
                        Text(
                            text = autoSub,
                            fontSize = 11.5.sp,
                            color = if (injectAuto && liveTargets.isNotEmpty()) GlassPalette.Ok else GlassPalette.Ink3,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    GlassSwitch(on = injectAuto, onChange = { vm.setInjectAuto(it) })
                }

                Box(Modifier.fillMaxWidth().height(.8.dp).background(GlassPalette.Line))

                // 防静音断流底噪（-60 dBFS 粉噪）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "防静音断流底噪",
                            fontSize = 14.sp,
                            color = GlassPalette.Ink,
                            fontWeight = FontWeight(600),
                        )
                        Text(
                            text = if (injectMode == InjectMode.SHIZUKU)
                                "Shizuku 免 Root 模式下已由 shell 服务内置微底噪，无需重复开启"
                            else "注入流垫入 -60 dBFS 粉噪，防止静音时被对方判为断麦",
                            fontSize = 11.5.sp,
                            color = GlassPalette.Ink3,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    GlassSwitch(on = injectComfort, enabled = injectMode != InjectMode.SHIZUKU, onChange = { vm.setInjectComfort(it) })
                }
            }
        }

        // ===== 状态信息行 =====
        GlassEntrance(3) {
            InfoCard {
                val rootOk = rootType.isNotBlank() && !rootType.equals("none", ignoreCase = true) && rootType != "无"
                InfoRow("Root 权限", rootType, ok = rootOk)
                InfoRow("注入模式", when (injectMode) { InjectMode.SHIZUKU -> "Shizuku 免 Root"; InjectMode.ROOT -> "Root"; else -> "普通" })
                InfoRow("Shizuku 授权", if (snapshot?.shizukuGranted == true) "已授权" else "未授权/未安装", ok = snapshot?.shizukuGranted == true)
                InfoRow("变声引擎", if (halActive) "运行中" else "未运行", ok = halActive)
                val adpfOn = AppAudioPreview.adpfActive
                InfoRow(
                    "ADPF 性能调度",
                    when {
                        adpfOn -> "大核会话已绑定"
                        halActive -> "普通音频调度"
                        else -> "待机（启动后自动绑定）"
                    },
                    ok = adpfOn,
                )
                snapshot?.policy?.takeIf { it.registered }?.let { policy ->
                    InfoRow("AudioPolicy", "已注册", ok = true)
                    policy.detail.takeIf { it.isNotBlank() }?.let { detail ->
                        val friendlyDetail = if (injectMode == InjectMode.SHIZUKU && injectRunning && detail.contains("已注册 0 条注入轨")) {
                            "按需待命：目标 App 开麦时自动接管注入轨"
                        } else {
                            detail.replace("系统日志", "详情")
                        }
                        Text(
                            text = friendlyDetail,
                            fontSize = 12.sp,
                            color = GlassPalette.glassInkSecondary(),
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                }
                InfoRow("可用采集源", snapshot?.captureSources?.size?.let { "$it 路" } ?: "正在读取…")
                InfoRow("系统注入端点", snapshot?.injectTargets?.size?.let { "$it 路" } ?: "正在读取…")
                InfoRow("已选择覆盖源", "${injectTargets.size} 类", last = true)
            }
        }

        // ===== 连通性自检（真实 selfTestInject） =====
        GlassEntrance(4) {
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
private fun VmicIconBadge(kind: String, active: Boolean) {
    val shape = RoundedCornerShape(if (GlassPalette.skin == "eng") 8.dp else 10.dp)
    val bg = if (active) GlassPalette.okSoft() else GlassPalette.wellBackground()
    val rim = if (active) GlassPalette.okRim() else GlassPalette.wellBorder()
    val tint = if (active) GlassPalette.Ok else GlassPalette.Ink2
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
            if (kind == "mic") {
                drawRoundRect(
                    tint,
                    topLeft = Offset(w * .34f, h * .10f),
                    size = Size(w * .32f, h * .46f),
                    cornerRadius = CornerRadius(w * .16f),
                    style = stroke,
                )
                drawArc(
                    tint, 0f, 180f, false,
                    topLeft = Offset(w * .20f, h * .34f),
                    size = Size(w * .60f, h * .40f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * .50f, h * .74f), Offset(w * .50f, h * .92f), sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * .32f, h * .92f), Offset(w * .68f, h * .92f), sw, cap = StrokeCap.Round)
            } else {
                val p = Path().apply {
                    moveTo(w * .12f, h * .38f)
                    lineTo(w * .34f, h * .38f)
                    lineTo(w * .58f, h * .18f)
                    lineTo(w * .58f, h * .82f)
                    lineTo(w * .34f, h * .62f)
                    lineTo(w * .12f, h * .62f)
                    close()
                }
                drawPath(p, tint, style = stroke)
                drawArc(tint, -52f, 104f, false, Offset(w * .54f, h * .28f), Size(w * .30f, h * .44f), style = stroke)
            }
        }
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
private fun TargetChip(
    t: VirtualMicEngine.Target,
    current: Set<VirtualMicEngine.Target>,
    vm: RvcViewModel,
    modifier: Modifier = Modifier,
) {
    val on = t in current
    val interaction = remember(t) { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val reduceMotion = LocalGlassReduceMotion.current
    val clay = GlassPalette.skin == "clay"
    val chipShape = if (GlassPalette.skin == "eng") RoundedCornerShape(10.dp) else GlassPalette.PillShape
    val shortLabel = when (t) {
        VirtualMicEngine.Target.MIC -> "普通麦克风"
        VirtualMicEngine.Target.VOICE_RECOGNITION -> "语音识别"
        VirtualMicEngine.Target.VOICE_COMMUNICATION -> "语音通话"
        VirtualMicEngine.Target.UNPROCESSED -> "原始未处理"
        VirtualMicEngine.Target.CAMCORDER -> "摄像"
        VirtualMicEngine.Target.VOICE_PERFORMANCE -> "演出录音"
    }
    val chipBorder by animateColorAsState(
        targetValue = if (on) GlassPalette.selectedGlassRim() else GlassPalette.wellBorder(),
        animationSpec = if (reduceMotion) snap() else tween(240),
        label = "target-chip-border-${t.name}",
    )
    val chipBackground by animateColorAsState(
        targetValue = when {
            on -> GlassPalette.selectedGlassFill()
            clay -> GlassPalette.Surface
            else -> GlassPalette.wellBackground()
        },
        animationSpec = if (reduceMotion) snap() else tween(240),
        label = "target-chip-background-${t.name}",
    )
    val chipTextColor by animateColorAsState(
        targetValue = if (on) GlassPalette.selectedGlassText() else GlassPalette.Ink2,
        animationSpec = if (reduceMotion) snap() else tween(240),
        label = "target-chip-text-${t.name}",
    )
    val visualScale by animateFloatAsState(
        targetValue = if (pressed && !clay) .96f else 1f,
        animationSpec = if (reduceMotion) snap() else tween(180, easing = CubicBezierEasing(.3f, 1.4f, .5f, 1f)),
        label = "target-chip-visual-press-${t.name}",
    )
    val clayElevation by animateDpAsState(
        targetValue = if (clay && (on || pressed)) 0.dp else 3.dp,
        animationSpec = if (reduceMotion) snap() else tween(200),
        label = "target-chip-clay-press-${t.name}",
    )
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = 46.dp)
            .semantics { role = Role.Checkbox; this.selected = on }
            .clickable(interactionSource = interaction, indication = null) {
                val next = current.toMutableSet()
                if (on) next.remove(t) else next.add(t)
                vm.setInjectTargets(next)
            }
            .debugBounds("inject-chip-${t.name}", BuildConfig.DEBUG),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { scaleX = visualScale; scaleY = visualScale }
                .then(
                    if (clay) Modifier.shadow(
                        clayElevation,
                        chipShape,
                        ambientColor = GlassPalette.ClayShadow.copy(alpha = .34f),
                        spotColor = GlassPalette.ClayShadow.copy(alpha = .50f),
                    ) else Modifier,
                )
                .clip(chipShape)
                .background(chipBackground)
                .border(if (on) 1.3.dp else .9.dp, chipBorder, chipShape)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 非纯色选中态圆标：选中 = 珊瑚实心圆+白色✓；未选 = 浅空心环
            Box(
                modifier = Modifier
                    .size(17.dp)
                    .clip(CircleShape)
                    .background(if (on) GlassPalette.Primary else Color.Transparent)
                    .border(
                        width = 1.2.dp,
                        color = if (on) GlassPalette.Primary else GlassPalette.Ink3.copy(alpha = .45f),
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (on) {
                    Canvas(Modifier.size(9.dp)) {
                        val p = Path().apply {
                            moveTo(size.width * .16f, size.height * .52f)
                            lineTo(size.width * .42f, size.height * .76f)
                            lineTo(size.width * .84f, size.height * .26f)
                        }
                        drawPath(p, Color.White, style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                }
            }
            Text(
                text = shortLabel,
                fontSize = 13.5.sp,
                color = chipTextColor,
                fontWeight = FontWeight(if (on) 600 else 500),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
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
private fun InfoRow(label: String, value: String, ok: Boolean? = null, last: Boolean = false) {
    val valueColor by animateColorAsState(
        targetValue = when {
            ok == true -> GlassPalette.Ok
            ok == false -> GlassPalette.Ink3
            else -> GlassPalette.Ink2
        },
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(260),
        label = "info-row-color-$label",
    )
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, fontSize = 14.5.sp, color = GlassPalette.Ink, fontWeight = FontWeight(500))
            Spacer(Modifier.weight(1f))
            if (ok != null) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (ok) GlassPalette.Ok else GlassPalette.Ink3.copy(alpha = .5f)),
                )
                Spacer(Modifier.width(7.dp))
            }
            Text(
                text = value,
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight(if (ok == true) 600 else 500),
                color = valueColor,
            )
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
    }
}
