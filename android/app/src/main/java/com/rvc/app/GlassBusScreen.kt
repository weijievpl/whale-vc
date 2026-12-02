package com.rvc.app

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
 * 【磨砂玻璃 UI · 细节精修版】总线页（真实数据）。
 *
 * 数据源（全部真实，无演示值）：
 *   halActive / injectRunning / engineStats / injectStats / notice
 *   AppAudioPreview.inputLevel / outputLevel
 *   roles + currentRoleId（当前角色名与参数）
 *   injectTargets（注入路数） / rackEnabled
 *   captureSourceName / rootType / engineMode / engineCtxOk / engineFailReason
 */
@Composable
fun GlassBusScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    onGoModel: () -> Unit,
    onGoRack: () -> Unit = {},
    onGoVmic: () -> Unit = {},
    vm: RvcViewModel = viewModel(),
) {
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val injectRunning by vm.injectRunning.collectAsStateWithLifecycle()
    val engineStats by vm.engineStats.collectAsStateWithLifecycle()
    val inputLevel by vm.inputLevel.collectAsStateWithLifecycle()
    val outputLevel by vm.outputLevel.collectAsStateWithLifecycle()
    val inferenceBlockMs by vm.inferenceBlockMs.collectAsStateWithLifecycle()
    val injectStats by vm.injectStats.collectAsStateWithLifecycle()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val currentRoleId by vm.currentRoleId.collectAsStateWithLifecycle()
    val injectTargets by vm.injectTargets.collectAsStateWithLifecycle()
    val avatarRevision by vm.avatarRevision.collectAsStateWithLifecycle()
    val rootType by vm.rootType.collectAsStateWithLifecycle()
    val rackEnabled by vm.rackEnabled.collectAsStateWithLifecycle()
    val engineMode by vm.engineMode.collectAsStateWithLifecycle()
    val engineCtxOk by vm.engineCtxOk.collectAsStateWithLifecycle()
    val engineFailReason by vm.engineFailReason.collectAsStateWithLifecycle()
    val offlineConvert by vm.offlineConvert.collectAsStateWithLifecycle()
    var showOfflineConvert by remember { mutableStateOf(false) }

    val running = halActive
    val injectFault = running && (!injectRunning || injectTargets.isEmpty())
    val rootOk = rootType.isNotBlank() && !rootType.equals("none", ignoreCase = true) && rootType != "无"
    val heroClay = GlassPalette.skin == "clay"
    val light = GlassPalette.themeMode == "light"
    val reduceMotion = LocalGlassReduceMotion.current
    val curRole = roles.firstOrNull { it.modelId == currentRoleId } ?: roles.firstOrNull()

    val heroBorder by animateColorAsState(
        targetValue = when {
            heroClay -> Color.Transparent
            injectFault -> GlassPalette.Danger.copy(alpha = .55f)
            running -> GlassPalette.Primary.copy(alpha = .50f)
            else -> GlassPalette.frostHeroRim()
        },
        animationSpec = if (reduceMotion) snap() else tween(450),
        label = "hero-border",
    )

    // 停止态绝不残留旧 RMS
    val inLevel = if (running) inputLevel else 0f
    val outLevel = if (running) outputLevel else 0f

    val scopeModeLabel = when {
        !running -> "48 kHz · 待命"
        engineMode?.contains("HTP", ignoreCase = true) == true -> "HTP · LIVE"
        engineMode?.contains("CPU", ignoreCase = true) == true -> "CPU · LIVE"
        else -> "48 kHz · LIVE"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        // ===== 顶栏 =====
        GlassEntrance(0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, start = 2.dp, end = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "总线",
                    fontSize = GlassPalette.Compact.PageTitle.sp,
                    color = GlassPalette.Ink,
                    fontWeight = FontWeight(700),
                )
                Spacer(Modifier.weight(1f))
                GlassChip(
                    text = "Root · $rootType",
                    ok = rootOk,
                    warn = !rootOk,
                )
            }
        }

        // ===== Hero 主控卡（角色 + 波形示波槽 + 16段LED电平表 + 启停主按钮） =====
        val heroElevation by animateDpAsState(
            targetValue = when {
                running -> 16.dp
                heroClay -> 10.dp
                else -> 0.dp
            },
            animationSpec = if (reduceMotion) snap() else tween(450),
            label = "hero-elevation",
        )
        GlassEntrance(1) {
            val heroRadDp = GlassPalette.heroRadius().dp
            val heroShape = RoundedCornerShape(heroRadDp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        when (GlassPalette.skin) {
                            "frost" -> Modifier
                                .then(
                                    if (heroElevation > 0.dp) Modifier.shadow(
                                        elevation = heroElevation,
                                        shape = heroShape,
                                        ambientColor = if (injectFault) GlassPalette.Danger.copy(alpha = .26f) else GlassPalette.Primary.copy(alpha = .24f),
                                        spotColor = if (running) (if (injectFault) GlassPalette.Danger.copy(alpha = .32f) else GlassPalette.Primary.copy(alpha = .32f)) else Color.Transparent,
                                    ) else Modifier,
                                )
                                .frostBackdrop(heroShape, heroBorder, FrostLevel.Hero)
                            "clay" -> Modifier.claySculptedSurface(
                                shape = heroShape,
                                radiusDp = heroRadDp,
                                elevation = if (running) 14.dp else 10.dp,
                                accentRim = when {
                                    injectFault -> GlassPalette.Danger.copy(alpha = .65f)
                                    running -> GlassPalette.Primary.copy(alpha = .45f)
                                    else -> null
                                },
                            )
                            else -> Modifier.engPanelSurface(
                                shape = heroShape,
                                radiusDp = heroRadDp,
                                rimColor = when {
                                    injectFault -> GlassPalette.Danger.copy(alpha = .65f)
                                    running -> GlassPalette.Primary.copy(alpha = .55f)
                                    else -> GlassPalette.LineStrong
                                },
                                isHero = true,
                            )
                        },
                    )
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // ---- 角色与参数微芯片行（点击跳转模型页） ----
                val roleInteraction = remember { MutableInteractionSource() }
                val rolePressed by roleInteraction.collectIsPressedAsState()
                val roleScale by animateFloatAsState(
                    targetValue = if (rolePressed) .98f else 1f,
                    animationSpec = if (reduceMotion) snap() else tween(160),
                    label = "bus-role-press",
                )
                val avatarHalo by animateColorAsState(
                    targetValue = when {
                        injectFault -> GlassPalette.Danger
                        running -> GlassPalette.Ok
                        else -> GlassPalette.wellBorder()
                    },
                    animationSpec = if (reduceMotion) snap() else tween(280),
                    label = "avatar-halo",
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer { scaleX = roleScale; scaleY = roleScale }
                        .clickable(interactionSource = roleInteraction, indication = null) { onGoModel() },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .border(1.5.dp, avatarHalo, RoundedCornerShape(14.dp))
                            .padding(2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        RoleAvatarView(
                            name = curRole?.name ?: "?",
                            dir = curRole?.dir,
                            size = 44.dp,
                            corner = 11.dp,
                            revision = avatarRevision,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Text(
                                text = curRole?.name ?: "未选择模型",
                                fontSize = 16.5.sp,
                                color = GlassPalette.Ink,
                                fontWeight = FontWeight(700),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            HeroStatePill(running = running, fault = injectFault)
                        }
                        if (curRole == null) {
                            Text("点击前往模型页选择角色", fontSize = 12.sp, color = GlassPalette.Ink3)
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                ParamChip("KEY", formatSigned(vm.paramsKey()))
                                ParamChip("IDX", "%.2f".format(vm.paramsIdx()))
                                ParamChip("RMS", "%.2f".format(vm.paramsRms()))
                            }
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(GlassPalette.pillFloatingSurface())
                            .border(.8.dp, GlassPalette.wellBorder(), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        ChevronRightGlyph(GlassPalette.Ink2)
                    }
                }

                // ---- 内凹玻璃波形示波槽 ----
                WaveCanvas(
                    inputLevel = inLevel,
                    outputLevel = outLevel,
                    running = running,
                    accent = GlassPalette.Primary,
                    modeLabel = scopeModeLabel,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(90.dp),
                )

                // ---- 双路 16 段 LED 电平表 ----
                val animIn by animateFloatAsState(
                    inLevel.coerceIn(0f, 1f),
                    animationSpec = if (reduceMotion) snap() else tween(GlassPalette.DurFast),
                    label = "in",
                )
                val animOut by animateFloatAsState(
                    outLevel.coerceIn(0f, 1f),
                    animationSpec = if (reduceMotion) snap() else tween(GlassPalette.DurFast),
                    label = "out",
                )
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    BusMeter("输入", levelToDb(inLevel), animIn, running, false, Modifier.weight(1f))
                    BusMeter("输出", levelToDb(outLevel), animOut, running, true, Modifier.weight(1f))
                }

                // ---- 双态高对比启停主按钮（唯一控制入口） ----
                val scope = rememberCoroutineScope()
                val goInteraction = remember { MutableInteractionSource() }
                val goPressed by goInteraction.collectIsPressedAsState()
                val goScale by animateFloatAsState(
                    targetValue = if (goPressed) .97f else 1f,
                    animationSpec = if (reduceMotion) snap() else tween(
                        200, easing = CubicBezierEasing(.3f, 1.5f, .5f, 1f),
                    ),
                    label = "bus-go-press",
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .graphicsLayer { scaleX = goScale; scaleY = goScale }
                        .heroCtaSurface(running = running, fault = injectFault, shape = GlassPalette.PillShape)
                        .clickable(interactionSource = goInteraction, indication = null) {
                            scope.launch(Dispatchers.Main) { vm.setHalActive(!running) }
                        }
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    injectFault -> GlassPalette.Danger.copy(alpha = .24f)
                                    running -> GlassPalette.Primary.copy(alpha = .24f)
                                    else -> Color.White.copy(alpha = .22f)
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        BusActionGlyph(
                            running = running,
                            color = if (running) (if (injectFault) GlassPalette.Danger else GlassPalette.Primary) else Color.White,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = if (running) "停止变声" else "启动变声",
                        fontSize = 15.5.sp,
                        color = Color.White,
                        fontWeight = FontWeight(700),
                    )
                    if (running) {
                        Spacer(Modifier.width(10.dp))
                        val tagColor = if (injectFault) GlassPalette.Danger else GlassPalette.Ok
                        Row(
                            modifier = Modifier
                                .clip(GlassPalette.PillShape)
                                .background(tagColor.copy(alpha = .18f))
                                .border(.8.dp, tagColor.copy(alpha = .45f), GlassPalette.PillShape)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(Modifier.size(5.dp).clip(CircleShape).background(tagColor))
                            Text(
                                text = if (injectFault) "未注入" else "LIVE",
                                fontSize = 10.sp,
                                color = tagColor,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight(700),
                            )
                        }
                    }
                }
            }
        }

        // ===== 信号链路卡（4 态节点 + 方向箭头 + 点击直达对应页） =====
        GlassEntrance(2) {
            val captureActive = running
            val voiceActive = captureActive
            val injectActive = voiceActive && injectRunning && injectTargets.isNotEmpty()

            val captureState = if (captureActive) FlowNodeState.Active else FlowNodeState.Idle
            val rackState = when {
                !rackEnabled -> FlowNodeState.Bypass
                captureActive -> FlowNodeState.Active
                else -> FlowNodeState.Idle
            }
            val voiceState = if (voiceActive) FlowNodeState.Active else FlowNodeState.Idle
            val injectState = when {
                injectActive -> FlowNodeState.Active
                running && !injectActive -> FlowNodeState.Fault
                else -> FlowNodeState.Idle
            }

            val chainSummary = when {
                !running && !rackEnabled -> "待命 · 机架旁路"
                !running -> "全部待命"
                injectFault -> "注入通道未启用"
                !rackEnabled -> "运行中 · 机架旁路"
                else -> "全链活跃"
            }
            val chainSummaryColor = when {
                injectFault -> GlassPalette.Danger
                running -> GlassPalette.Ok
                else -> GlassPalette.Ink3
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .glassMaterialCard()
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "信号链路",
                        fontSize = 12.5.sp,
                        color = GlassPalette.Ink2,
                        fontWeight = FontWeight(600),
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = chainSummary,
                        fontSize = 11.sp,
                        color = chainSummaryColor,
                        fontWeight = FontWeight(600),
                        modifier = Modifier
                            .clip(GlassPalette.PillShape)
                            .background(chainSummaryColor.copy(alpha = if (light) .10f else .15f))
                            .padding(horizontal = 8.dp, vertical = 2.5.dp),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    FlowNode(
                        icon = "mic",
                        label = "采集",
                        sub = "48k",
                        active = captureActive,
                        state = captureState,
                        onClick = onGoVmic,
                    )
                    FlowConnector(
                        active = captureActive,
                        delayMillis = 0,
                        modifier = Modifier.weight(1f),
                    )
                    FlowNode(
                        icon = "sliders",
                        label = "机架",
                        sub = if (rackEnabled) "开" else "旁路",
                        active = captureActive && rackEnabled,
                        state = rackState,
                        onClick = onGoRack,
                    )
                    FlowConnector(
                        active = voiceActive,
                        delayMillis = 200,
                        modifier = Modifier.weight(1f),
                    )
                    FlowNode(
                        icon = "wave",
                        label = "变声",
                        sub = if (inferenceBlockMs > 0L) "${inferenceBlockMs}ms" else "—",
                        active = voiceActive,
                        state = voiceState,
                        onClick = onGoModel,
                    )
                    FlowConnector(
                        active = injectActive,
                        delayMillis = 400,
                        fault = injectFault,
                        modifier = Modifier.weight(1f),
                    )
                    FlowNode(
                        icon = "speaker",
                        label = "注入",
                        sub = "×${injectTargets.size}类",
                        active = injectActive,
                        state = injectState,
                        onClick = onGoVmic,
                    )
                }
            }
        }

        // ===== 状态 2×2 语义矩阵 + 执行路径 =====
        GlassEntrance(3) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .glassMaterialCard(),
            ) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    Box(Modifier.weight(1f)) {
                        StatusTile(
                            label = "音频引擎",
                            value = if (running) "运行中" else "未运行",
                            on = running,
                        )
                    }
                    Box(Modifier.width(1.dp).fillMaxHeight().background(GlassPalette.Line))
                    Box(Modifier.weight(1f)) {
                        StatusTile(
                            label = "注入通道",
                            value = if (injectRunning) "已注册" else "未启用",
                            on = injectRunning,
                            warn = running && !injectRunning,
                        )
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    Box(Modifier.weight(1f)) {
                        StatusTile(
                            label = "引擎输出",
                            value = if (running) engineStats else "未运行",
                            on = running,
                        )
                    }
                    Box(Modifier.width(1.dp).fillMaxHeight().background(GlassPalette.Line))
                    Box(Modifier.weight(1f)) {
                        StatusTile(
                            label = "注入送达",
                            value = when {
                                !running -> "引擎未运行"
                                injectRunning -> injectStats
                                else -> "未注入"
                            },
                            on = running && injectRunning,
                            warn = running && !injectRunning,
                        )
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
                EngineModeLine(
                    mode = engineMode,
                    ctxOk = engineCtxOk,
                    failReason = engineFailReason,
                )
            }
        }

        // ===== 离线音频/视频文件变声工坊（免 Root 试听对比） =====
        GlassEntrance(4) {
            OfflineConvertEntryCard(
                state = offlineConvert,
                onClick = { showOfflineConvert = true },
            )
        }
    }

    if (showOfflineConvert) {
        GlassOfflineConvertDialog(
            vm = vm,
            onDismiss = { showOfflineConvert = false },
        )
    }
}

private fun formatSigned(value: Int): String = if (value > 0) "+$value" else value.toString()

@Composable
private fun HeroStatePill(running: Boolean, fault: Boolean) {
    val color = when {
        fault -> GlassPalette.Danger
        running -> GlassPalette.Ok
        else -> GlassPalette.Ink3
    }
    val text = when {
        fault -> "注入断开"
        running -> "变声中"
        else -> "待命就绪"
    }
    Row(
        modifier = Modifier
            .clip(GlassPalette.PillShape)
            .background(color.copy(alpha = if (GlassPalette.themeMode == "light") .11f else .16f))
            .border(.7.dp, color.copy(alpha = .32f), GlassPalette.PillShape)
            .padding(horizontal = 7.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.size(5.dp).clip(CircleShape).background(color))
        Text(text, fontSize = 10.sp, color = color, fontWeight = FontWeight(600))
    }
}

@Composable
private fun ChevronRightGlyph(color: Color) {
    Canvas(Modifier.size(12.dp)) {
        val w = size.width
        val h = size.height
        val p = Path().apply {
            moveTo(w * .36f, h * .22f)
            lineTo(w * .66f, h * .50f)
            lineTo(w * .36f, h * .78f)
        }
        drawPath(p, color, style = Stroke(1.7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/**
 * 【v224 / R2】执行路径一行：忠实呈现引擎自报的 HTP / CPU 执行路径与 ctx 状态。
 */
@Composable
private fun EngineModeLine(mode: String?, ctxOk: String?, failReason: String?) {
    val isHtp = mode?.contains("HTP", ignoreCase = true) == true
    val isCpu = mode?.contains("CPU", ignoreCase = true) == true
    val parts = ctxOk?.split('/')
    val okCount = parts?.getOrNull(0)?.toIntOrNull() ?: -1
    val totCount = parts?.getOrNull(1)?.toIntOrNull() ?: -1
    val allCtxOk = okCount >= 0 && okCount == totCount

    val badge: String
    val text: String
    val color: Color
    when {
        mode == null -> {
            badge = "待命"
            text = "执行路径 —（引擎未启动）"
            color = GlassPalette.Ink3
        }
        isHtp && allCtxOk -> {
            badge = "HTP"
            text = "ctxOk=$ctxOk · 硬件加速"
            color = GlassPalette.Primary
        }
        isHtp && ctxOk != null -> {
            badge = "HTP"
            text = "ctxOk=$ctxOk" + (failReason?.let { " · $it" } ?: " · 有 ctx 未加载")
            color = GlassPalette.Warn
        }
        isHtp -> {
            badge = "HTP"
            text = "mode=HTP"
            color = GlassPalette.Primary
        }
        isCpu -> {
            badge = "CPU"
            text = "回退（原因：" + (failReason ?: "HTP ctx 不可用") + "）"
            color = GlassPalette.Danger
        }
        else -> {
            badge = "INFO"
            text = "mode=$mode"
            color = GlassPalette.Ink3
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(GlassPalette.wellBackground())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = badge,
            fontSize = 10.sp,
            color = color,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight(700),
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(color.copy(alpha = if (GlassPalette.themeMode == "light") .12f else .18f))
                .border(.7.dp, color.copy(alpha = .32f), RoundedCornerShape(6.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )
        Text(
            text = text,
            fontSize = 11.5.sp,
            color = if (mode == null) GlassPalette.Ink3 else color,
            fontFamily = FontFamily.Monospace,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 播放/停止向量图标 */
@Composable
private fun BusActionGlyph(running: Boolean, color: Color) {
    Canvas(Modifier.size(16.dp)) {
        if (running) {
            drawRoundRect(
                color = color,
                topLeft = Offset(size.width * .24f, size.height * .24f),
                size = Size(size.width * .52f, size.height * .52f),
                cornerRadius = CornerRadius(2.2.dp.toPx()),
            )
        } else {
            val path = Path().apply {
                moveTo(size.width * .36f, size.height * .20f)
                lineTo(size.width * .80f, size.height * .50f)
                lineTo(size.width * .36f, size.height * .80f)
                close()
            }
            drawPath(path, color)
        }
    }
}

/** 电平表单元：标签 + 等宽 dB + 16 段 LED 玻璃槽 */
@Composable
private fun BusMeter(
    label: String,
    db: String,
    level: Float,
    running: Boolean,
    accent: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(if (accent) GlassPalette.Primary else GlassPalette.Info),
                )
                Text(label, fontSize = 12.sp, color = GlassPalette.Ink2, fontWeight = FontWeight(500))
            }
            Text(
                text = db,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight(600),
                color = if (running) GlassPalette.Ink else GlassPalette.Ink3,
            )
        }
        LevelBar(level, accent)
    }
}
