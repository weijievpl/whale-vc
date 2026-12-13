package com.rvc.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import android.Manifest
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
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val activity = ctx as? android.app.Activity
    val micPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) vm.setHalActive(true)
        else vm.postNotice("需要麦克风权限才能启动变声，请前往系统设置开启")
    }
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val earbackEnabled by vm.earbackEnabled.collectAsStateWithLifecycle()
    val injectRunning by vm.injectRunning.collectAsStateWithLifecycle()
    val injectOpening by vm.injectOpening.collectAsStateWithLifecycle()
    val injectMode by vm.injectMode.collectAsStateWithLifecycle()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val currentRoleId by vm.currentRoleId.collectAsStateWithLifecycle()
    val injectTargets by vm.injectTargets.collectAsStateWithLifecycle()
    val avatarRevision by vm.avatarRevision.collectAsStateWithLifecycle()
    val rackEnabled by vm.rackEnabled.collectAsStateWithLifecycle()
    val engineMode by vm.engineMode.collectAsStateWithLifecycle()
    val engineCtxOk by vm.engineCtxOk.collectAsStateWithLifecycle()
    val engineFailReason by vm.engineFailReason.collectAsStateWithLifecycle()
    val offlineConvert by vm.offlineConvert.collectAsStateWithLifecycle()
    var showOfflineConvert by remember { mutableStateOf(false) }

    val running = halActive
    val isNormalMode = injectMode == com.rvc.app.inject.InjectMode.NORMAL
    val injectFault = running && !isNormalMode && (!injectRunning || injectTargets.isEmpty())
    val heroClay = GlassPalette.skin == "clay"
    val light = GlassPalette.themeMode == "light"
    val reduceMotion = LocalGlassReduceMotion.current
    val curRole = roles.firstOrNull { it.modelId == currentRoleId } ?: roles.firstOrNull()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current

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

    val scopeModeLabel = when {
        !running -> "48 kHz · 待命"
        engineMode?.contains("HTP", ignoreCase = true) == true -> "硬件加速 · 48 kHz"
        engineMode?.contains("CPU", ignoreCase = true) == true -> "CPU 引擎 · 48 kHz"
        else -> "实时变声 · 48 kHz"
    }

    val modeTitle = when (injectMode) {
        com.rvc.app.inject.InjectMode.SHIZUKU -> "Shizuku"
        com.rvc.app.inject.InjectMode.ROOT -> "Root"
        else -> "仅试听"
    }
    val channelPillLabel = when {
        injectOpening -> "正在建立通道…"
        running && injectRunning -> "$modeTitle 注入中"
        running && isNormalMode -> "仅本机试听"
        running && injectFault -> "注入未就绪 · 点我排查"
        !running && isNormalMode -> "待命 · 仅本机试听"
        else -> "待命 · $modeTitle"
    }
    val channelPillHealth = when {
        injectOpening -> com.rvc.app.ui.design.WhaleStatusPillPolicy.Health.Warn
        running && injectRunning -> com.rvc.app.ui.design.WhaleStatusPillPolicy.Health.Normal
        running && injectFault -> com.rvc.app.ui.design.WhaleStatusPillPolicy.Health.Danger
        running && isNormalMode -> com.rvc.app.ui.design.WhaleStatusPillPolicy.Health.Warn
        else -> com.rvc.app.ui.design.WhaleStatusPillPolicy.Health.Idle
    }

    androidx.compose.foundation.layout.BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val screenWidthDp = maxWidth.value.toInt()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(contentPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ===== 顶栏：标题 + 7态声卡通道自救胶囊（点击直达通道抽屉） =====
            GlassEntrance(0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, start = 2.dp, end = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "鲸变",
                        fontSize = GlassPalette.Compact.PageTitle.sp,
                        color = GlassPalette.Ink,
                        fontWeight = FontWeight(700),
                    )
                    Spacer(Modifier.weight(1f))
                    com.rvc.app.ui.design.WhaleStatusPill(
                        label = channelPillLabel,
                        health = channelPillHealth,
                        trailing = "›",
                        onClick = onGoVmic,
                    )
                }
            }

            // ===== 自适应主驾驶舱：竖屏单列 / 横屏与平板双栏 =====
            com.rvc.app.ui.design.WhaleAdaptiveTwoPane(
                widthDp = screenWidthDp,
                left = {
                    Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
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
                            val heroShape = com.kyant.capsule.ContinuousRoundedRectangle(
                                heroRadDp,
                                continuity = com.kyant.capsule.continuities.G2Continuity(),
                            )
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
                                // ---- 当前音色行（点击前往音色与广场） ----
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
                                                text = curRole?.name ?: "未选择音色",
                                                fontSize = 16.5.sp,
                                                color = GlassPalette.Ink,
                                                fontWeight = FontWeight(700),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            HeroStatePill(running = running, fault = injectFault)
                                        }
                                        if (curRole == null) {
                                            Text("点击前往音色广场下载免费音色", fontSize = 12.sp, color = GlassPalette.Primary)
                                        } else {
                                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                                ParamChip("音调", formatSigned(vm.paramsKey()))
                                                ParamChip("音色度", "%.0f%%".format(vm.paramsIdx() * 100f))
                                                ParamChip("音量比", "%.0f%%".format(vm.paramsRms() * 100f))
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

                                // ---- 独立叶节点：高频波形 + 双路电平（绝不触发整页重组！） ----
                                BusLiveWaveAndMeters(
                                    vm = vm,
                                    running = running,
                                    scopeModeLabel = scopeModeLabel,
                                    reduceMotion = reduceMotion,
                                )

                                // ---- 56dp 一键变声核心主按钮 ----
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
                                        .height(56.dp)
                                        .graphicsLayer { scaleX = goScale; scaleY = goScale }
                                        .heroCtaSurface(running = running, fault = injectFault, shape = GlassPalette.PillShape)
                                        .clickable(interactionSource = goInteraction, indication = null) {
                                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                            if (running) {
                                                vm.setHalActive(false)
                                            } else if (activity != null && ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                                vm.setHalActive(true)
                                            } else if (activity != null) {
                                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                            } else {
                                                vm.postNotice("需要麦克风权限才能启动变声，请前往系统设置开启")
                                            }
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
                                        text = if (running) "停止变声" else "一键变声",
                                        fontSize = 16.sp,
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

                        // ---- 耳返一键开关 ----
                        GlassEntrance(2) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(GlassPalette.PillShape)
                                    .background(GlassPalette.pillFloatingSurface())
                                    .border(.8.dp, if (earbackEnabled) GlassPalette.Primary.copy(alpha = .55f) else GlassPalette.wellBorder(), GlassPalette.PillShape)
                                    .clickable {
                                        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                                        vm.setEarbackEnabled(!earbackEnabled)
                                    }
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "🎧 耳返监听：${if (earbackEnabled) "开" else "关"}",
                                    fontSize = 13.sp,
                                    color = if (earbackEnabled) GlassPalette.Primary else GlassPalette.Ink2,
                                    fontWeight = FontWeight(700),
                                )
                                Spacer(Modifier.weight(1f))
                                Text(
                                    text = if (earbackEnabled) "耳机可听变声" else "连麦防回声已静音",
                                    fontSize = 11.sp,
                                    color = GlassPalette.Ink2,
                                )
                            }
                        }

                        // ---- 横向音色速切条（1步秒换音色，无需离开首页） ----
                        if (roles.size > 1) {
                            androidx.compose.foundation.lazy.LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                items(roles.size) { idx ->
                                    val role = roles[idx]
                                    val selected = role.modelId == currentRoleId
                                    val chipShape = com.kyant.capsule.ContinuousRoundedRectangle(
                                        999.dp,
                                        continuity = com.kyant.capsule.continuities.G2Continuity(),
                                    )
                                    Row(
                                        modifier = Modifier
                                            .clip(chipShape)
                                            .background(if (selected) GlassPalette.primarySoft() else GlassPalette.pillFloatingSurface())
                                            .border(
                                                if (selected) 1.dp else 0.8.dp,
                                                if (selected) GlassPalette.Primary else GlassPalette.wellBorder(),
                                                chipShape,
                                            )
                                            .clickable {
                                                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                                                vm.setCurrentRole(role.modelId)
                                            }
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (selected) {
                                            Box(Modifier.size(6.dp).clip(CircleShape).background(GlassPalette.Primary))
                                        }
                                        Text(
                                            text = role.name,
                                            fontSize = 12.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            color = if (selected) GlassPalette.Primary else GlassPalette.Ink,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }
                },
                right = {
                    Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
                        // ---- 信号链路卡（点击直达对应页或通道抽屉） ----
                        GlassEntrance(2) {
                            BusSignalChainCard(
                                vm = vm,
                                running = running,
                                rackEnabled = rackEnabled,
                                injectRunning = injectRunning,
                                injectFault = injectFault,
                                isNormalMode = isNormalMode,
                                light = light,
                                onGoVmic = onGoVmic,
                                onGoRack = onGoRack,
                                onGoModel = onGoModel,
                            )
                        }

                        // ---- 独立叶节点：诚实双口径实时延迟 + 吞吐遥测 ----
                        GlassEntrance(3) {
                            BusLiveTelemetryCard(
                                vm = vm,
                                running = running,
                                injectRunning = injectRunning,
                                engineMode = engineMode,
                                engineCtxOk = engineCtxOk,
                                engineFailReason = engineFailReason,
                            )
                        }

                        // ---- 离线音视频文件变声工坊 ----
                        GlassEntrance(4) {
                            OfflineConvertEntryCard(
                                state = offlineConvert,
                                onClick = { showOfflineConvert = true },
                            )
                        }
                    }
                },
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

/** Leaf composable: isolates 60fps input/output RMS levels from recomposing the whole Bus screen. */
@Composable
private fun BusLiveWaveAndMeters(
    vm: RvcViewModel,
    running: Boolean,
    scopeModeLabel: String,
    reduceMotion: Boolean,
) {
    val inputLevel by vm.inputLevel.collectAsStateWithLifecycle()
    val outputLevel by vm.outputLevel.collectAsStateWithLifecycle()
    val inLevel = if (running) inputLevel else 0f
    val outLevel = if (running) outputLevel else 0f

    WaveCanvas(
        inputLevel = inLevel,
        outputLevel = outLevel,
        running = running,
        accent = GlassPalette.Primary,
        modeLabel = scopeModeLabel,
        modifier = Modifier
            .fillMaxWidth()
            .height(88.dp),
    )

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
}

/** Signal chain card with leaf-scoped inference block ms badge. */
@Composable
private fun BusSignalChainCard(
    vm: RvcViewModel,
    running: Boolean,
    rackEnabled: Boolean,
    injectRunning: Boolean,
    injectFault: Boolean,
    isNormalMode: Boolean,
    light: Boolean,
    onGoVmic: () -> Unit,
    onGoRack: () -> Unit,
    onGoModel: () -> Unit,
) {
    val inferenceBlockMs by vm.inferenceBlockMs.collectAsStateWithLifecycle()
    val captureActive = running
    val voiceActive = captureActive
    val injectActive = voiceActive && injectRunning

    val captureState = if (captureActive) FlowNodeState.Active else FlowNodeState.Idle
    val rackState = when {
        !rackEnabled -> FlowNodeState.Bypass
        captureActive -> FlowNodeState.Active
        else -> FlowNodeState.Idle
    }
    val voiceState = if (voiceActive) FlowNodeState.Active else FlowNodeState.Idle
    val injectState = when {
        injectActive -> FlowNodeState.Active
        running && isNormalMode -> FlowNodeState.Bypass
        running && !injectActive -> FlowNodeState.Fault
        else -> FlowNodeState.Idle
    }
    val chainSummary = when {
        !running && !rackEnabled -> "待命 · 机架旁路"
        !running -> "全部待命"
        injectFault -> "注入未就绪"
        isNormalMode -> "仅本机试听"
        !rackEnabled -> "运行中 · 机架旁路"
        else -> "全链活跃"
    }
    val chainSummaryColor = when {
        injectFault -> GlassPalette.Danger
        running && isNormalMode -> GlassPalette.Warn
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
                text = "音频信号链路",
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
            FlowConnector(active = captureActive, delayMillis = 0, modifier = Modifier.weight(1f))
            FlowNode(
                icon = "sliders",
                label = "机架",
                sub = if (rackEnabled) "开" else "旁路",
                active = captureActive && rackEnabled,
                state = rackState,
                onClick = onGoRack,
            )
            FlowConnector(active = voiceActive, delayMillis = 200, modifier = Modifier.weight(1f))
            FlowNode(
                icon = "wave",
                label = "变声",
                sub = if (inferenceBlockMs > 0L) "${inferenceBlockMs}ms" else "—",
                active = voiceActive,
                state = voiceState,
                onClick = onGoModel,
            )
            FlowConnector(active = injectActive, delayMillis = 400, fault = injectFault, modifier = Modifier.weight(1f))
            FlowNode(
                icon = "speaker",
                label = "通道",
                sub = when {
                    injectActive -> "已注入"
                    isNormalMode -> "试听"
                    else -> "智能"
                },
                active = injectActive,
                state = injectState,
                onClick = onGoVmic,
            )
        }
    }
}

/** Leaf composable: isolates 1Hz latency HUD and engine/injection throughput stats from the rest of the Bus screen. */
@Composable
private fun BusLiveTelemetryCard(
    vm: RvcViewModel,
    running: Boolean,
    injectRunning: Boolean,
    engineMode: String?,
    engineCtxOk: String?,
    engineFailReason: String?,
) {
    val inferenceBlockMs by vm.inferenceBlockMs.collectAsStateWithLifecycle()
    val lagP50Ms by vm.lagP50Ms.collectAsStateWithLifecycle()
    val engineStats by vm.engineStats.collectAsStateWithLifecycle()
    val injectStats by vm.injectStats.collectAsStateWithLifecycle()

    val latency = LatencyHudPolicy.snapshot(
        running = running,
        inferenceBlockMs = inferenceBlockMs,
        lagP50Ms = lagP50Ms,
        hopMs = 10L,
        ringBufferMs = (vm.streamBSetting + vm.streamFutureSetting).toLong() * 10L,
    )
    val healthColor = when (latency.health) {
        LatencyHudPolicy.Health.FLOWING -> GlassPalette.Ok
        LatencyHudPolicy.Health.ELEVATED -> GlassPalette.Warn
        LatencyHudPolicy.Health.OVERLOAD -> GlassPalette.Danger
        LatencyHudPolicy.Health.IDLE -> GlassPalette.Ink3
    }

    Column(
        modifier = Modifier.fillMaxWidth().glassMaterialCard(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("实时延迟", fontSize = 12.5.sp, color = GlassPalette.Ink2, fontWeight = FontWeight(600))
                Spacer(Modifier.weight(1f))
                Text(
                    when (latency.health) {
                        LatencyHudPolicy.Health.IDLE -> "待机"
                        LatencyHudPolicy.Health.FLOWING -> "流畅"
                        LatencyHudPolicy.Health.ELEVATED -> "偏高"
                        LatencyHudPolicy.Health.OVERLOAD -> "过载"
                    },
                    fontSize = 10.5.sp,
                    color = healthColor,
                    fontWeight = FontWeight(700),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "单块推理 ${latency.measuredMs?.let { "$it ms" } ?: "—"}",
                    fontSize = 11.5.sp,
                    color = healthColor,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight(600),
                )
                Text(
                    "中位响应 ${latency.p50Ms?.let { "$it ms" } ?: "—"}",
                    fontSize = 11.5.sp,
                    color = GlassPalette.Ink2,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Text(
                "管线估算 ${latency.pipelineEstimateMs?.let { "$it ms" } ?: "—"}（不含系统音频链路）",
                fontSize = 10.5.sp,
                color = GlassPalette.Ink3,
            )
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
                        !running -> "未运行"
                        injectRunning -> injectStats
                        else -> "仅本机"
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
