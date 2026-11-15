package com.rvc.app
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text

/**
 * 【v0.4.21a / 磨砂玻璃 UI】声卡页 —— 原型第 4 页复刻，真实数据。
 *
 * 真实数据源：
 *   injectTargets（六类注入目标标签，点击切换 setInjectTargets）
 *   injectRunning / injectOpening（通道开关 + 建立中态）
 *   rootType / captureSourceName / VirtualMic 快照（策略/轨数）
 *   selfTestInject（连通性自检，真实三步文案）
 */
@Composable
fun GlassVmicScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    vm: RvcViewModel = viewModel(),
) {
    val injectRunning by vm.injectRunning.collectAsStateWithLifecycle()
    val injectOpening by vm.injectOpening.collectAsStateWithLifecycle()
    val injectTargets by vm.injectTargets.collectAsStateWithLifecycle()
    val rootType by vm.rootType.collectAsStateWithLifecycle()
    val captureName by vm.captureSourceName.collectAsStateWithLifecycle()
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    var snapshot by remember { mutableStateOf<VirtualMic.Snapshot?>(null) }

    val scope = androidx.compose.runtime.rememberCoroutineScope()

    // 原型里的“可用采集源 / AudioPolicy / 可用注入目标”不能写死。
    // 页面进入时做一次真实探测；所有 su/dumpsys 工作封装在 suspend probe 的 IO 段。
    LaunchedEffect(injectRunning, rootType) {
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
        GlassEntrance(0) { Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp, start = 2.dp, end = 2.dp, bottom = 2.dp)) {
            Text("声卡", fontSize = GlassPalette.Compact.PageTitle.sp, color = GlassPalette.Ink,
                fontWeight = androidx.compose.ui.text.font.FontWeight(600))
        } }

        GlassEntrance(1) { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // ===== 采集源 =====
        InfoCard {
            InfoRow("采集源", captureName, last = true)
        }
        } }

        SectionLabel("选择要覆盖的录音源") { }
        Text(
            "普通麦克风默认关闭，避免影响微信与录音机。",
            fontSize = 12.sp,
            color = GlassPalette.Ink2,
            modifier = Modifier.padding(horizontal = 6.dp),
        )

        // ===== 注入目标标签组（真实点击切换） =====
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard()
                // 网页 `.tg` 是 h16/v14；对称14会使左右比同页 InfoCard
                // 少2dp，标签云与其它声卡卡片边缘对不齐。
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            // This card deliberately has the same 16dp start/end inset as every InfoCard.
            // Six targets are a stable 3×2 grid: equal-width capsules prevent a lone short
            // label from changing the card rhythm on narrow screens.
            VirtualMicEngine.Target.entries.toList().chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { t -> TargetChip(t, injectTargets, vm, Modifier.weight(1f)) }
                }
                if (row !== VirtualMicEngine.Target.entries.toList().chunked(2).last()) Spacer(Modifier.height(8.dp))
            }
        }

        // ===== 注入主开关 =====
        GlassEntrance(2) { Row(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("启用注入通道", fontSize = 15.sp, color = GlassPalette.Ink,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                Text(
                    when {
                        injectRunning -> "系统音频策略已注册"
                        injectOpening -> "正在建立注入通道…"
                        else -> "未开启：打开后注册系统音频策略"
                    },
                    fontSize = 12.sp,
                    color = if (injectRunning) GlassPalette.Ok else GlassPalette.Ink3,
                )
            }
            if (injectOpening) {
                // 建立中：开关暂不可点（保持布局稳定，下轮回调会切真实态）
                GlassSwitch(on = false, enabled = false, onChange = { })
            } else {
                GlassSwitch(injectRunning) { on ->
                    scope.launch(Dispatchers.Main) { vm.setInjectRunning(on) }
                }
            }
        } }

        // ===== 状态信息行 =====
        GlassEntrance(3) { InfoCard {
            InfoRow("root 权限", rootType)
            InfoRow("变声引擎", if (halActive) "运行中" else "未运行",
                ok = halActive)
            InfoRow(
                "AudioPolicy",
                snapshot?.policy?.let { if (it.registered) "已注册" else "未注册" } ?: "正在读取…",
                ok = snapshot?.policy?.registered,
            )
            snapshot?.policy?.detail?.takeIf { it.isNotBlank() }?.let { detail ->
                Text(detail.replace("系统日志", "详情"), fontSize = 12.sp, color = GlassPalette.glassInkSecondary(),
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp))
            }
            InfoRow("可用采集源", snapshot?.captureSources?.size?.let { "$it 路" } ?: "正在读取…")
            InfoRow("系统注入端点", snapshot?.injectTargets?.size?.let { "$it 路" } ?: "正在读取…")
              InfoRow("已选择覆盖源", "${injectTargets.size} 类", last = true)
        } }

        // ===== 连通性自检（真实 selfTestInject） =====
        GlassEntrance(4) { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionLabel("连通性自检") { }
        var selfTestTxt by remember { mutableStateOf<String?>(null) }
        var selfTestStage by remember { mutableStateOf(0) }
        var selfTesting by remember { mutableStateOf(false) }
        val selfPassed = selfTestTxt?.contains("通过") == true ||
            selfTestTxt?.contains("PASS", ignoreCase = true) == true
        val selfFailed = selfTestTxt != null && !selfTesting && !selfPassed
        val reduceMotion = LocalGlassReduceMotion.current
        val diagClay = GlassPalette.skin == "clay"
        val diagBorder by animateColorAsState(
            targetValue = when {
                // clay `.pn` 没有常态 border；仅当真实自检得到明确结果时才
                // 给一圈状态色，避免暖棕卡刚去掉通用轮廓又被诊断卡补回来。
                selfPassed -> GlassPalette.Ok.copy(alpha = if (diagClay) .72f else .55f)
                selfFailed -> GlassPalette.Danger.copy(alpha = if (diagClay) .76f else .60f)
                diagClay -> Color.Transparent
                else -> GlassPalette.cardBorder
            },
            animationSpec = if (reduceMotion) snap() else tween(280),
            label = "self-test-border",
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard()
                .then(
                    if (diagClay && !selfPassed && !selfFailed) Modifier
                    else Modifier.border(1.dp, diagBorder, RoundedCornerShape(GlassPalette.RBig.dp)),
                )
                // 网页 `#chkc` 将步骤和消息各自负责 padding：steps=6/16/14，
                // msg=0/16/16。统一 16dp 会抹掉步骤卡顶端更紧凑的呼吸感。
                .padding(top = 6.dp),
        ) {
            // 原型 .steps：三步状态机；最终 PASS/FAIL 仍以真实 selfTestInject 结果为准。
            listOf("写入 1 秒测试音", "从麦克风通路录回", "比对波形").forEachIndexed { i, label ->
                val done = selfTestStage > i
                val runningStage = selfTesting && selfTestStage == i
                // 原型 `.s` 对文字和圆环都以 .3s 响应状态；真实自检只有
                // 已启动/已返回两个可靠边界，仍可让这两个边界平顺落位。
                val stepTextColor by animateColorAsState(
                    targetValue = if (done || runningStage) GlassPalette.Ink else GlassPalette.Ink3,
                    animationSpec = if (reduceMotion) snap() else tween(300),
                    label = "self-test-step-text-$i",
                )
                val stepFillColor by animateColorAsState(
                    targetValue = if (done) GlassPalette.Ok else Color.Transparent,
                    animationSpec = if (reduceMotion) snap() else tween(300),
                    label = "self-test-step-fill-$i",
                )
                val stepBorderColor by animateColorAsState(
                    targetValue = when {
                        done -> GlassPalette.Ok
                        runningStage -> GlassPalette.Primary
                        else -> GlassPalette.LineStrong
                    },
                    animationSpec = if (reduceMotion) snap() else tween(300),
                    label = "self-test-step-border-$i",
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                ) {
                    Box(
                        Modifier.width(22.dp).height(22.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(stepFillColor)
                            .border(1.5.dp, stepBorderColor, androidx.compose.foundation.shape.CircleShape)
                    ) {
                        if (runningStage) SelfTestSpinner(Modifier.align(Alignment.Center))
                        if (done) Text("✓", color = Color.White, fontSize = 14.sp,
                            modifier = Modifier.align(Alignment.Center))
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(label, fontSize = 15.sp, color = stepTextColor)
                }
            }
            val messageColor by animateColorAsState(
                targetValue = when {
                    selfPassed -> GlassPalette.Ok
                    selfFailed -> GlassPalette.Danger
                    else -> GlassPalette.Ink2
                },
                animationSpec = if (reduceMotion) snap() else tween(300),
                label = "self-test-message-color",
            )
            Text(
                selfTestTxt ?: "听到「嘀」即说明整条链路是通的。",
                fontSize = 13.sp,
                color = messageColor,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            )
        }
        // 网页中自检步骤卡与开始按钮是两个层级；按钮留在卡外，反馈更明确。
        val selfTestInteraction = remember { MutableInteractionSource() }
        val selfTestPressed by selfTestInteraction.collectIsPressedAsState()
        val selfTestClay = GlassPalette.skin == "clay"
        val selfTestScale by androidx.compose.animation.core.animateFloatAsState(
            targetValue = if (selfTestPressed && !selfTestClay) .97f else 1f,
            animationSpec = if (reduceMotion) snap() else tween(
                250, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.5f, .5f, 1f)),
            label = "self-test-button-press",
        )
        // 原型独立 `.btn` 是 s1 实底；30% Surface 在 frost 下会融进步骤卡，
        // 让“开始自检”看似一段说明文字而不是下一步动作。disabled 的视觉
        // 仍交给真实 selfTesting 状态降低对比，不能借此伪造不可用逻辑。
        val selfTestButtonBackground by animateColorAsState(
            targetValue = when {
                selfTesting -> GlassPalette.Surface.copy(alpha = .55f)
                selfTestClay && selfTestPressed -> GlassPalette.SurfaceAlt
                else -> GlassPalette.Surface
            },
            animationSpec = if (reduceMotion) snap() else tween(300),
            label = "self-test-button-background",
        )
        val selfTestButtonTextColor by animateColorAsState(
            targetValue = if (selfTesting) GlassPalette.Ink3 else GlassPalette.Ink,
            animationSpec = if (reduceMotion) snap() else tween(300),
            label = "self-test-button-text",
        )
        val selfTestClayElevation by androidx.compose.animation.core.animateDpAsState(
            targetValue = if (selfTestClay && selfTestPressed) 0.dp else 6.dp,
            animationSpec = if (reduceMotion) snap() else tween(180),
            label = "self-test-clay-press",
        )
        Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(GlassPalette.Compact.SecondaryButtonHeight.dp)
                    .then(
                        if (selfTestClay) Modifier.shadow(
                            selfTestClayElevation,
                            GlassPalette.PillShape,
                            ambientColor = GlassPalette.ClayShadow.copy(alpha = .44f),
                            spotColor = GlassPalette.ClayShadow,
                        ) else Modifier,
                    )
                    .graphicsLayer { scaleX = selfTestScale; scaleY = selfTestScale }
                    .clip(GlassPalette.PillShape)
                    .background(selfTestButtonBackground)
                    .border(1.dp, GlassPalette.LineStrong, GlassPalette.PillShape)
                    .clickable(interactionSource = selfTestInteraction, indication = null, enabled = !selfTesting) {
                        scope.launch(Dispatchers.Main) {
                            if (!injectRunning) {
                                selfTestStage = 0
                                selfTestTxt = "请先在上方启用注入通道。"
                                return@launch
                            }
                            selfTesting = true
                            // 不伪造网页演示版的逐帧 setTimeout 进度。底层自检是
                            // 单次独立 root 进程，真实可观察的边界只有“已启动”和
                            // “已返回”；完成后再把三项标记为真实完成。
                            selfTestStage = 0
                            selfTestTxt = "正在执行真实连通性自检…"
                            selfTestTxt = vm.selfTestInject()
                            selfTestStage = if (selfTestTxt?.contains("通过") == true ||
                                selfTestTxt?.contains("PASS", ignoreCase = true) == true) 3 else 0
                            selfTesting = false
                        }
                    },
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (selfTesting) "自检中…" else if (selfTestTxt == null) "开始自检" else "重新自检",
                    fontSize = 15.sp, color = selfTestButtonTextColor,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600))
            }
        } }
    }
}

/** 原型 `.s.r i` 的旋转描边：仅在真实自检已开始但还未返回时显示。 */
@Composable
private fun SelfTestSpinner(modifier: Modifier = Modifier) {
    val motionOff = LocalGlassReduceMotion.current
    if (motionOff) {
        androidx.compose.foundation.Canvas(modifier.width(18.dp).height(18.dp)) {
            drawArc(
                color = GlassPalette.Primary,
                startAngle = -80f,
                sweepAngle = 285f,
                useCenter = false,
                style = Stroke(1.8.dp.toPx()),
            )
        }
        return
    }
    val t = rememberInfiniteTransition(label = "self-test-spinner")
    val angle by t.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            tween(800, easing = LinearEasing),
            RepeatMode.Restart,
        ),
        label = "self-test-angle",
    )
    androidx.compose.foundation.Canvas(
        modifier.width(18.dp).height(18.dp).graphicsLayer { rotationZ = angle },
    ) {
        drawArc(
            color = GlassPalette.Primary,
            startAngle = -80f,
            sweepAngle = 285f,
            useCenter = false,
            style = Stroke(1.8.dp.toPx()),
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
    // 原型 `.tg button::before` 的短标记并不是突然出现：宽度和右边距都在
    // 300ms 内从 0 推到 8px，tag 的文字会被平顺推开。
    val markerWidth by animateDpAsState(
        targetValue = if (on) 8.dp else 0.dp,
        animationSpec = if (reduceMotion) snap() else tween(300,
            easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.4f, .5f, 1f)),
        label = "target-marker-width-${t.name}",
    )
    val markerGap by animateDpAsState(
        targetValue = if (on) 8.dp else 0.dp,
        animationSpec = if (reduceMotion) snap() else tween(300,
            easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.4f, .5f, 1f)),
        label = "target-marker-gap-${t.name}",
    )
    val shortLabel = when (t) {
        VirtualMicEngine.Target.MIC -> "普通麦克风"
        VirtualMicEngine.Target.VOICE_RECOGNITION -> "语音识别"
        VirtualMicEngine.Target.VOICE_COMMUNICATION -> "语音通话"
        VirtualMicEngine.Target.UNPROCESSED -> "原始未处理"
        VirtualMicEngine.Target.CAMCORDER -> "摄像"
        VirtualMicEngine.Target.VOICE_PERFORMANCE -> "演出录音"
    }
    val chipBorder by animateColorAsState(
        targetValue = if (on) GlassPalette.selectedGlassRim() else GlassPalette.LineStrong,
        animationSpec = if (reduceMotion) snap() else tween(300),
        label = "target-chip-border-${t.name}",
    )
    val chipBackground by animateColorAsState(
        targetValue = when {
            clay && on -> GlassPalette.SurfaceAlt
            clay -> GlassPalette.Surface
            on -> GlassPalette.selectedGlassFill()
            else -> Color.Transparent
        },
        animationSpec = if (reduceMotion) snap() else tween(300),
        label = "target-chip-background-${t.name}",
    )
    val chipTextColor by animateColorAsState(
        targetValue = if (on) GlassPalette.selectedGlassText() else GlassPalette.Ink3,
        animationSpec = if (reduceMotion) snap() else tween(300),
        label = "target-chip-text-${t.name}",
    )
    // 原型 `.tg button` 是 9px 上下视觉 padding，不是 48px 高的肥大
    // pill。Android 的可访问性热区放在外层保持 48dp，里面的可见“胶囊”
    // 单独使用网页规格，避免整组标签显得像一排系统按钮。
    val visualScale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed && !clay) .95f else 1f,
        animationSpec = if (reduceMotion) snap() else tween(
            220, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.4f, .5f, 1f)),
        label = "target-chip-visual-press-${t.name}",
    )
    val clayElevation by androidx.compose.animation.core.animateDpAsState(
        targetValue = if (clay && (on || pressed)) 0.dp else 3.dp,
        animationSpec = if (reduceMotion) snap() else tween(220),
        label = "target-chip-clay-press-${t.name}",
    )
    Row(
        modifier = modifier
            // 热区不小于 Android 48dp，视觉实体不随之被撑大.
            .defaultMinSize(minHeight = 48.dp)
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
                .graphicsLayer { scaleX = visualScale; scaleY = visualScale }
                .then(
                    if (clay) Modifier.shadow(
                        clayElevation,
                        GlassPalette.PillShape,
                        ambientColor = GlassPalette.ClayShadow.copy(alpha = .34f),
                        spotColor = GlassPalette.ClayShadow.copy(alpha = .50f),
                    ) else Modifier,
                )
                .clip(GlassPalette.PillShape)
                // 原型 .tg button.on：主题色只轻铺底，同时保留轮廓与左侧短标记。
                .then(if (on && GlassPalette.skin == "frost") Modifier.glassSelected(GlassPalette.PillShape) else Modifier)
                .border(1.dp, chipBorder, GlassPalette.PillShape)
                .background(chipBackground)
                .padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.width(markerWidth).height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(GlassPalette.Primary),
            )
            Spacer(Modifier.width(markerGap))
            // 网页 `.tg button` 是14px；触控热区已与视觉 pill 分离后，文字
            // 不必再为了压高度降到13sp，恢复原型的可读性与标签重量。
            Text(shortLabel, fontSize = 14.sp, color = chipTextColor)
        }
    }
}

@Composable
private fun SectionLabel(label: String, trailing: @Composable () -> Unit = {}) {
    Row(
        // Compose 的 PaddingValues 明确禁止负值；网页的 margin-bottom:-2px
        // 不能直接搬过来，否则进入声卡页会抛 IllegalArgumentException。
        // 保持上方 8dp 的标签节奏，底部交给外层 12dp section gap 收敛。
        modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 13.sp, color = GlassPalette.Ink2)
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
            // 原型 `.pn > .kv` 没有额外纵向容器 padding；每个 kv 自己承担
            // 14px 高度。保留这里的 8dp 会令首尾行变成 22dp，卡片比网页松。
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
        animationSpec = if (LocalGlassReduceMotion.current) androidx.compose.animation.core.snap()
        else tween(300),
        label = "info-row-color-$label",
    )
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // 声卡状态卡直接映射网页 `.kv`：14×16 节奏、15px 标签、
                // 13px mono 值。此前 8dp/13sp 让 AudioPolicy 等状态挤成
                // 调试列表，而不是原型的信息卡。
                .padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, fontSize = 15.sp, color = GlassPalette.Ink)
            Spacer(Modifier.weight(1f))
            Text(
                value,
                fontSize = 13.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                color = valueColor,
            )
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
    }
}
