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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleStatusTag
import com.rvc.app.ui.design.WhaleTone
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
    onGoSettings: () -> Unit,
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
    val engineStartStatus by vm.engineStartStatus.collectAsStateWithLifecycle()
    val engineStartError by vm.engineStartError.collectAsStateWithLifecycle()
    val tierPref by vm.nativeTierSetting.collectAsStateWithLifecycle()
    var showOfflineConvert by remember { mutableStateOf(false) }
    var showVoiceParams by remember(currentRoleId) { mutableStateOf(false) }

    val running = halActive
    val isNormalMode = injectMode == com.rvc.app.inject.InjectMode.NORMAL
    val injectFault = BusStatusProjection.isInjectionFault(
        running = running,
        injectMode = injectMode,
        injectRunning = injectRunning,
        hasTargets = injectTargets.isNotEmpty(),
    )
    // 【第一波 1b】启动进度在页内显示（示波器标签 + 「启动中」），不再连弹全局提示；
    // 启动 / 建链期间注入尚未就绪是预期状态，Hero 不误报「注入断开」。
    val startProgress = BusStatusProjection.startProgress(engineStartStatus, injectOpening)
    val starting = startProgress != null
    val heroFault = BusStatusProjection.heroFault(injectFault, startProgress)
    // T-101：启动失败常驻显示（不是静默回到「待命」），直到下一次启动或改档位。
    val startFailure = BusStatusProjection.startFailure(running, starting, engineStartError)
    // 失败会一直留到下一次启动或改档位；记住它属于哪个音色，换了音色后如实写成「上次」。
    val failedVoiceId = key(startFailure) { rememberSaveable { currentRoleId.orEmpty() } }
    val heroClay = GlassPalette.skin == "clay"
    val reduceMotion = LocalGlassReduceMotion.current
    val curRole = roles.firstOrNull { it.modelId == currentRoleId } ?: roles.firstOrNull()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current

    val heroBorder by animateColorAsState(
        targetValue = when {
            heroClay -> Color.Transparent
            heroFault -> GlassPalette.Danger.copy(alpha = .55f)
            running -> GlassPalette.Primary.copy(alpha = .50f)
            else -> GlassPalette.frostHeroRim()
        },
        animationSpec = if (reduceMotion) snap() else tween(450),
        label = "hero-border",
    )

    // 【去 AI 味 G4】示波器标签只说人话：不再到处挂采样率。
    // T-106：图例只放极短状态字（「启动失败」/「已中断」），整句原因只在主卡上方的恢复卡里出现一次。
    val startFailureLabel = startFailure?.let(EngineStartFailure::shortLabel)
    val scopeModeLabel = startProgress ?: startFailureLabel ?: when {
        !running -> "待命"
        engineMode.isNullOrBlank() -> "实时变声"
        else -> UserFacingLabels.executionPath(engineMode)
    }

    // T-119：恢复卡在页面最上面，失败时回到顶部，正往下翻的人也看得到原因和按钮。
    val pageScroll = rememberScrollState()
    LaunchedEffect(startFailure) {
        if (startFailure != null) pageScroll.scrollTo(0)
    }

    androidx.compose.foundation.layout.BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val screenWidthDp = maxWidth.value.toInt()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(pageScroll)
                .padding(contentPadding)
                .padding(horizontal = BusHomeGeometry.PAGE_SIDE_PADDING_DP.dp),
            verticalArrangement = Arrangement.spacedBy(BusHomeGeometry.SECTION_SPACING_DP.dp),
        ) {
            // ===== 顶栏：四页共用页头 + 通道状态胶囊（如实投影，点击直达通道抽屉） =====
            GlassEntrance(0) {
                WhalePageHeader(title = "鲸变") { GlobalChannelPill(vm, onClick = onGoVmic) }
            }

            // ===== 自适应主驾驶舱：竖屏单列 / 横屏与平板双栏 =====
            com.rvc.app.ui.design.WhaleAdaptiveTwoPane(
                widthDp = screenWidthDp,
                left = {
                    Column(verticalArrangement = Arrangement.spacedBy(BusHomeGeometry.SECTION_SPACING_DP.dp)) {
                        // ---- T-119：启动失败恢复卡（占自己的一行，不浮在主卡或页头上） ----
                        if (startFailure != null && startFailureLabel != null) {
                            val sameVoice = currentRoleId.orEmpty() == failedVoiceId
                            BusFailureCard(
                                title = if (sameVoice) startFailureLabel else "上次$startFailureLabel",
                                detail = EngineStartFailure.heroDetail(startFailure),
                                suggestStandard = sameVoice && EngineStartFailure.suggestsStandardTier(startFailure, tierPref),
                                onSwitchStandard = {
                                    // 点下去的一刻再核对一次；只改档位，不替用户打开麦克风。
                                    if (!vm.halActive.value && vm.currentRoleId.value.orEmpty() == failedVoiceId &&
                                        EngineStartFailure.suggestsStandardTier(vm.engineStartError.value, vm.nativeTierSetting.value)
                                    ) vm.setNativeTier("standard")
                                },
                                onGoSettings = onGoSettings,
                                onGoModel = onGoModel,
                            )
                        }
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
                                            "clay" -> Modifier.claySculptedSurface(
                                                shape = heroShape,
                                                radiusDp = heroRadDp,
                                                elevation = if (running) 14.dp else 10.dp,
                                                accentRim = when {
                                                    heroFault -> GlassPalette.Danger.copy(alpha = .65f)
                                                    running -> GlassPalette.Primary.copy(alpha = .45f)
                                                    else -> null
                                                },
                                            )
                                            "eng" -> Modifier.engPanelSurface(
                                                shape = heroShape,
                                                radiusDp = heroRadDp,
                                                rimColor = when {
                                                    heroFault -> GlassPalette.Danger.copy(alpha = .65f)
                                                    running -> GlassPalette.Primary.copy(alpha = .55f)
                                                    else -> GlassPalette.LineStrong
                                                },
                                                isHero = true,
                                            )
                                            // 液态玻璃：不透明卡片底，柔光只来自下面那一层光晕。
                                            else -> Modifier
                                                .then(
                                                    if (heroElevation > 0.dp) Modifier.shadow(
                                                        elevation = heroElevation,
                                                        shape = heroShape,
                                                        ambientColor = if (heroFault) GlassPalette.Danger.copy(alpha = .26f) else GlassPalette.Primary.copy(alpha = .24f),
                                                        spotColor = if (running) (if (heroFault) GlassPalette.Danger.copy(alpha = .32f) else GlassPalette.Primary.copy(alpha = .32f)) else Color.Transparent,
                                                    ) else Modifier,
                                                )
                                                .clip(heroShape)
                                                .background(GlassPalette.Surface)
                                                .border(1.dp, heroBorder, heroShape)
                                        },
                                    )
                                    .busHeroGlow(BusHomeGeometry.heroGlowRadiusDp(screenWidthDp))
                                    .padding(BusHomeGeometry.HERO_PADDING_DP.dp),
                                verticalArrangement = Arrangement.spacedBy(BusHomeGeometry.HERO_INNER_SPACING_DP.dp),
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
                                    targetValue = GlassPalette.busCoverHalo(running = running, fault = heroFault),
                                    animationSpec = if (reduceMotion) snap() else tween(280),
                                    label = "avatar-halo",
                                )
                                // T-119：左边是状态、大号音色名与档位，右边是大封面；没有封面的音色浮一只默认琉璃插画。
                                val heroCoverSize = BusHomeGeometry.heroCoverDp(screenWidthDp).dp
                                val heroCoverCorner = minOf(BusHomeGeometry.HERO_COVER_CORNER_DP, GlassPalette.coverRadius())
                                val paneWidthDp = if (com.rvc.app.ui.design.WhaleAdaptiveLayoutPolicy.isTwoPane(screenWidthDp)) screenWidthDp / 2f else screenWidthDp.toFloat()
                                val heroName = curRole?.let { voiceDisplayName(it.name) }.orEmpty()
                                val bigName = BusHomeGeometry.heroNameUsesTitle(
                                    heroName,
                                    BusHomeGeometry.heroNameWidthDp(paneWidthDp, screenWidthDp),
                                    LocalDensity.current.fontScale,
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .graphicsLayer { scaleX = roleScale; scaleY = roleScale }
                                        .clickable(
                                            interactionSource = roleInteraction,
                                            indication = null,
                                            onClickLabel = "打开音色库",
                                            role = Role.Button,
                                        ) { onGoModel() },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        HeroStatePill(running = running, fault = heroFault, starting = starting, failedLabel = startFailureLabel)
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(BusHomeGeometry.HERO_CHEVRON_GAP_DP.dp),
                                        ) {
                                            Text(
                                                text = curRole?.let { voiceDisplayName(it.name) } ?: "未选择音色",
                                                modifier = Modifier.weight(1f, fill = false),
                                                fontSize = if (bigName) WhaleType.Title else WhaleType.Headline,
                                                color = GlassPalette.Ink,
                                                fontWeight = FontWeight(700),
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            // 可点的音色行只留一枚尾部矢量箭头，不再套描边圆钮。
                                            WhaleGlyphIcon(WhaleGlyph.FORWARD, tint = GlassPalette.Ink3, size = 14.dp)
                                        }
                                        Text(
                                            if (curRole == null) "去音色库下载或导入一个" else BusHomeCopy.tierLine(tierPref, earbackEnabled),
                                            fontSize = WhaleType.Caption,
                                            color = GlassPalette.Ink2,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Spacer(Modifier.width(BusHomeGeometry.HERO_COVER_GAP_DP.dp))
                                    RoleCoverView(
                                        name = curRole?.name ?: "?",
                                        dir = curRole?.dir,
                                        modifier = Modifier.size(heroCoverSize),
                                        corner = heroCoverCorner.dp,
                                        revision = avatarRevision,
                                        decodeSize = 128.dp,
                                        floatingArt = true,
                                        photoRim = avatarHalo,
                                    )
                                }

                                // ---- 独立叶节点：20Hz 波形 + 双路电平（只在绘制阶段读取，绝不触发整页重组！） ----
                                BusLiveWaveAndMeters(
                                    running = running,
                                    scopeModeLabel = scopeModeLabel,
                                    scopeModeAlert = startFailureLabel != null && startProgress == null,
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
                                        .height(BusHomeGeometry.CTA_HEIGHT_DP.dp)
                                        .graphicsLayer { scaleX = goScale; scaleY = goScale }
                                        .heroCtaSurface(running = running, fault = heroFault, shape = GlassPalette.PillShape)
                                        .clickable(
                                            interactionSource = goInteraction,
                                            indication = null,
                                            onClickLabel = if (running) "停止变声" else if (curRole == null) "打开音色库" else "开始变声",
                                            role = Role.Button,
                                        ) {
                                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                            if (running) {
                                                vm.setHalActive(false)
                                            } else if (curRole == null) {
                                                onGoModel()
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
                                            .size(BusHomeGeometry.CTA_GLYPH_WELL_DP.dp)
                                            .clip(CircleShape)
                                            .background(GlassPalette.busCtaGlyphWell(running = running, fault = heroFault)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        BusActionGlyph(
                                            running = running,
                                            color = GlassPalette.busCtaGlyphInk(running = running, fault = heroFault),
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = if (running) "停止变声" else if (curRole == null) "选择音色" else "一键变声",
                                        fontSize = WhaleType.Headline,
                                        color = GlassPalette.busCtaInk(running),
                                        fontWeight = FontWeight(700),
                                    )
                                }
                            }
                        }

                        // ---- T-119：声音调节（音调 / 音色度 / 音量比三支滑杆，与音色参数弹层同一份设置） ----
                        GlassEntrance(2) {
                            BusVoiceDeck(
                                vm = vm,
                                hasVoice = curRole != null && currentRoleId != null,
                                onOpenAll = { showVoiceParams = true },
                                onPickVoice = onGoModel,
                            )
                        }

                        // ---- 「听」：耳返监听开关 + T-117 回听刚才 10 秒，同一张卡片两行 ----
                        GlassEntrance(2) {
                            // T-111：与下面几张卡同一层分组底，开启时只多一圈极淡的主色边 + 右侧 GlassSwitch；
                            // 读屏按「开关」朗读并报告开 / 关状态。
                            val earShape = RoundedCornerShape(GlassPalette.cardRadius().dp)
                            val toggleEarback = {
                                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                                vm.setEarbackEnabled(!earbackEnabled)
                            }
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(earShape)
                                    .background(GlassPalette.busToggleRowSurface())
                                    .border(1.dp, GlassPalette.busToggleRowRim(earbackEnabled), earShape),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = BusHomeGeometry.TOUCH_TARGET_DP.dp)
                                        .toggleable(value = earbackEnabled, role = Role.Switch) { toggleEarback() }
                                        .padding(horizontal = BusHomeGeometry.CARD_PADDING_DP.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = "耳返监听",
                                            fontSize = WhaleType.Body,
                                            color = GlassPalette.Ink,
                                            fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
                                        )
                                        Text(
                                            text = if (earbackEnabled) "耳机可听到变声后的自己" else "连麦防回声：本机监听已静音",
                                            fontSize = WhaleType.Caption,
                                            color = GlassPalette.Ink2,
                                        )
                                    }
                                    // 【第四波 8a】统一改用全 App 共用的 GlassSwitch；整行仍是读屏的唯一开关，
                                    // 开关本身对读屏隐藏，避免同一功能被朗读两次。
                                    Box(Modifier.clearAndSetSemantics { }) {
                                        GlassSwitch(on = earbackEnabled, onChange = { toggleEarback() })
                                    }
                                }
                                WhaleHairline(Modifier.padding(horizontal = BusHomeGeometry.CARD_PADDING_DP.dp))
                                // 没有声音时不可点；保存 / 分享 / 清空收在 ⋯ 里。
                                BusReplayRow(vm = vm, running = running)
                            }
                        }

                        // ---- 横向音色速切条（1步秒换音色，无需离开首页） ----
                        if (roles.size > 1) {
                            // 阶段 2-3：模型库筛选胶囊同款 + 迷你封面；读屏按标签页朗读并报告选中态。
                            androidx.compose.foundation.lazy.LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(BusHomeGeometry.ROLE_CHIP_SPACING_DP.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                items(roles.size, key = { roles[it].modelId }) { idx ->
                                    val role = roles[idx]
                                    val selected = role.modelId == currentRoleId
                                    val chipShape = com.kyant.capsule.ContinuousRoundedRectangle(
                                        999.dp,
                                        continuity = com.kyant.capsule.continuities.G2Continuity(),
                                    )
                                    Row(
                                        modifier = Modifier
                                            .heightIn(min = BusHomeGeometry.TOUCH_TARGET_DP.dp)
                                            .clip(chipShape)
                                            .background(GlassPalette.busRoleChipBg(selected))
                                            .border(if (selected) 1.dp else .8.dp, GlassPalette.busRoleChipRim(selected), chipShape)
                                            .semantics { this.role = Role.Tab; this.selected = selected }
                                            .clickable {
                                                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                                                vm.setCurrentRole(role.modelId)
                                            }
                                            // 24dp 封面在 48dp 胶囊里上下各空 12dp，左侧同样空 12dp 才同心。
                                            .padding(start = 12.dp, end = 16.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        RoleCoverView(
                                            name = role.name,
                                            dir = role.dir,
                                            modifier = Modifier.size(BusHomeGeometry.ROLE_CHIP_COVER_DP.dp),
                                            corner = 999.dp,
                                            revision = avatarRevision,
                                            decodeSize = 48.dp,
                                        )
                                        Text(
                                            text = voiceDisplayName(role.name),
                                            // T-111：一颗超长名字的胶囊不再独占整条速切栏。
                                            modifier = Modifier.widthIn(max = BusHomeGeometry.ROLE_CHIP_NAME_MAX_DP.dp),
                                            fontSize = WhaleType.Callout,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            color = GlassPalette.busRoleChipInk(selected),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                },
                right = {
                    Column(verticalArrangement = Arrangement.spacedBy(BusHomeGeometry.SECTION_SPACING_DP.dp)) {
                        // ---- 信号链路卡（点击直达对应页或通道抽屉） ----
                        GlassEntrance(2) {
                            BusSignalChainCard(
                                vm = vm,
                                running = running,
                                rackEnabled = rackEnabled,
                                injectRunning = injectRunning,
                                injectFault = injectFault,
                                injectMode = injectMode,
                                isNormalMode = isNormalMode,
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
                                injectMode = injectMode,
                                engineMode = engineMode,
                                engineCtxOk = engineCtxOk,
                                engineFailReason = engineFailReason,
                            )
                        }

                        // ---- 离线音视频文件变声工坊：原生 ORT 独立引擎整段转换；开关仍保留（转换器退化为桩时必须关闭，零假功能） ----
                        if (OfflineConvertFeature.ENTRY_VISIBLE) {
                            GlassEntrance(4) {
                                OfflineConvertEntryCard(
                                    state = offlineConvert,
                                    onClick = {
                                        ReplayPlayer.stop()
                                        showOfflineConvert = true
                                    },
                                )
                            }
                        }
                    }
                },
            )
        }
    }

    if (showVoiceParams && curRole != null) {
        VoiceParamsSheet(vm, curRole.name) { showVoiceParams = false }
    }
    if (OfflineConvertFeature.ENTRY_VISIBLE && showOfflineConvert) {
        GlassOfflineConvertDialog(
            vm = vm,
            onDismiss = { showOfflineConvert = false },
        )
    }
}

/**
 * 叶子组件（第一波 3）：示波器 + 双路电平。
 *
 * 旧版电平来自 ViewModel 每秒一次的统计循环：波形一秒一阶、电平条每秒跳一次。现在运行且本页处于
 * RESUMED 时以 20Hz 只读 AppAudioPreview 的 @Volatile 电平（零分配、不改音频线程），写进预分配的
 * [LiveLevelHistory]，再只递增一个绘制节拍 drawTick —— 它只在示波器与电平条的绘制阶段被读取：
 * 每次采样只让这几块小画布重绘，整页 GlassBusScreen 零重组。dB 数字单独 4Hz 刷新（只重组两个小文本）。
 * 停止、切到其它页或退到后台时，采样协程随生命周期挂起，零循环。
 */
@Composable
private fun BusLiveWaveAndMeters(
    running: Boolean,
    scopeModeLabel: String,
    scopeModeAlert: Boolean,
    reduceMotion: Boolean,
) {
    val history = remember { LiveLevelHistory() }
    val drawTick = remember { mutableIntStateOf(0) }
    val inputDb = remember { mutableStateOf(levelToDb(0f)) }
    val outputDb = remember { mutableStateOf(levelToDb(0f)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(running, reduceMotion, lifecycleOwner) {
        history.reset()
        drawTick.intValue++
        inputDb.value = levelToDb(0f)
        outputDb.value = levelToDb(0f)
        if (!running) return@LaunchedEffect
        val interval = if (reduceMotion) LiveLevelHistory.REDUCED_MOTION_INTERVAL_MS else LiveLevelHistory.SAMPLE_INTERVAL_MS
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var sample = 0
            while (true) {
                history.push(AppAudioPreview.inputLevel, AppAudioPreview.outputLevel)
                drawTick.intValue++
                if (sample++ % LiveLevelHistory.DB_TEXT_EVERY_SAMPLES == 0) {
                    inputDb.value = levelToDb(history.latestInput)
                    outputDb.value = levelToDb(history.latestOutput)
                }
                delay(interval)
            }
        }
    }

    WaveCanvas(
        history = history,
        drawTick = drawTick,
        running = running,
        accent = GlassPalette.Primary,
        modeLabel = scopeModeLabel,
        modeLabelColor = if (scopeModeAlert) GlassPalette.DangerInk else null,
        modifier = Modifier
            .fillMaxWidth()
            .height(88.dp),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        BusMeter("输入", inputDb, history, drawTick, running, false, Modifier.weight(1f))
        BusMeter("输出", outputDb, history, drawTick, running, true, Modifier.weight(1f))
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
    injectMode: com.rvc.app.inject.InjectMode,
    isNormalMode: Boolean,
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
    val chainProjection = BusStatusProjection.chainSummary(
        running = running,
        rackEnabled = rackEnabled,
        injectMode = injectMode,
        injectFault = injectFault,
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .whaleGroupSurface()
            .padding(BusHomeGeometry.CARD_PADDING_DP.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "音频信号链路",
                modifier = Modifier.weight(1f),
                fontSize = WhaleType.Body,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            WhaleStatusTag(chainProjection.label, chainProjection.tone.tag)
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
                sub = if (inferenceBlockMs > 0L) "${inferenceBlockMs}ms" else "未测",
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
    injectMode: com.rvc.app.inject.InjectMode,
    engineMode: String?,
    engineCtxOk: String?,
    engineFailReason: String?,
) {
    val inferenceBlockMs by vm.inferenceBlockMs.collectAsStateWithLifecycle()
    val lagP50Ms by vm.lagP50Ms.collectAsStateWithLifecycle()
    val activeBlockBudgetMs by vm.activeBlockBudgetMs.collectAsStateWithLifecycle()
    val activeOutRingMs by vm.activeOutRingMs.collectAsStateWithLifecycle()
    val engineStats by vm.engineStats.collectAsStateWithLifecycle()
    val injectStats by vm.injectStats.collectAsStateWithLifecycle()

    val latency = BusStatusProjection.latencyView(
        running = running,
        inferenceBlockMs = inferenceBlockMs,
        lagP50Ms = lagP50Ms,
        blockBudgetMs = activeBlockBudgetMs,
        outRingMs = activeOutRingMs,
    )
    val healthColor = GlassPalette.toneInk(latency.tone.tag)
    val injectTile = BusStatusProjection.injectTile(
        running = running,
        injectRunning = injectRunning,
        injectMode = injectMode,
        injectStats = injectStats,
    )

    Column(
        modifier = Modifier.fillMaxWidth().whaleGroupSurface(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(BusHomeGeometry.CARD_PADDING_DP.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("实时延迟", fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG))
                Spacer(Modifier.weight(1f))
                WhaleStatusTag(latency.badgeLabel, latency.tone.tag)
            }
            // T-111：三个读数等分一行、数字等宽；数值跳动只在自己的格子里变，不再推着旁边的字左右抖。
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val restInk = if (running) GlassPalette.Ink else GlassPalette.Ink3
                WhaleMetric("单块处理", latency.singleBlockValue, Modifier.weight(1f), if (running) healthColor else restInk, latency.singleBlockText)
                WhaleMetric("块预算", latency.budgetValue, Modifier.weight(1f), restInk, latency.budgetText)
                WhaleMetric("队列滞后 p50", latency.queueLagValue, Modifier.weight(1f), restInk, latency.queueLagText)
            }
            Text(
                latency.bufferNoteText,
                fontSize = WhaleType.Micro,
                color = GlassPalette.Ink3,
                style = WhaleType.Tabular,
            )
        }
        // 【去 AI 味 G4】吞吐量（48.0k/s）与执行路径（ctxOk / mode=HTP）是给开发者的遥测：
        // 普通用户只看上面的实时延迟，设置页连点「版本」解锁开发者选项后才展示。
        val developer by DeveloperMode.unlocked.collectAsStateWithLifecycle()
        if (developer) {
        WhaleHairline()
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(Modifier.weight(1f)) {
                StatusTile(
                    label = "引擎输出",
                    value = if (running) engineStats else "未运行",
                    on = running,
                )
            }
            Box(Modifier.width(WhaleGroupPolicy.DIVIDER_THICKNESS_DP.dp).fillMaxHeight().background(GlassPalette.rowDivider()))
            Box(Modifier.weight(1f)) {
                StatusTile(
                    label = "注入送达",
                    value = injectTile.value,
                    on = injectTile.on,
                    warn = injectTile.warn,
                )
            }
        }
        WhaleHairline()
        EngineModeLine(
            mode = engineMode,
            ctxOk = engineCtxOk,
            failReason = engineFailReason,
        )
        }
    }
}

@Composable
private fun HeroStatePill(running: Boolean, fault: Boolean, starting: Boolean = false, failedLabel: String? = null) {
    val tone = when {
        fault || failedLabel != null -> WhaleTone.DANGER
        starting -> WhaleTone.INFO
        running -> WhaleTone.OK
        else -> WhaleTone.NEUTRAL
    }
    val text = when {
        fault -> "注入断开"
        failedLabel != null -> failedLabel
        starting -> "启动中"
        running -> "变声中"
        else -> "待命就绪"
    }
    // T-119：用全站同一枚只读状态标签（同色柔底、无描边、无圆点）；全页唯一的实时状态点仍在底栏总线图标上。
    WhaleStatusTag(text, tone)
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
    val tone: WhaleTone
    when {
        mode == null -> {
            badge = "待命"
            text = "执行路径 —（引擎未启动）"
            tone = WhaleTone.NEUTRAL
        }
        isHtp && allCtxOk -> {
            badge = "HTP"
            text = "ctxOk=$ctxOk · 硬件加速"
            tone = WhaleTone.ACCENT
        }
        isHtp && ctxOk != null -> {
            badge = "HTP"
            text = "ctxOk=$ctxOk" + (failReason?.let { " · $it" } ?: " · 有 ctx 未加载")
            tone = WhaleTone.WARN
        }
        isHtp -> {
            badge = "HTP"
            text = "mode=HTP"
            tone = WhaleTone.ACCENT
        }
        isCpu -> {
            badge = "CPU"
            text = "回退（原因：" + (failReason ?: "HTP ctx 不可用") + "）"
            tone = WhaleTone.DANGER
        }
        else -> {
            badge = "INFO"
            text = "mode=$mode"
            tone = WhaleTone.NEUTRAL
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(GlassPalette.wellBackground())
            .padding(horizontal = BusHomeGeometry.CARD_PADDING_DP.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WhaleStatusTag(badge, tone)
        Text(
            text = text,
            fontSize = WhaleType.Caption,
            color = if (mode == null) GlassPalette.Ink3 else GlassPalette.toneInk(tone),
            style = WhaleType.Tabular,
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

/** 电平表单元：标签 + 等宽数字 dB（4Hz 叶子文本，靠右对齐）+ 16 段 LED 玻璃槽（绘制阶段 20Hz）。 */
@Composable
private fun BusMeter(
    label: String,
    dbText: State<String>,
    history: LiveLevelHistory,
    drawTick: IntState,
    running: Boolean,
    accent: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(if (accent) GlassPalette.Primary else GlassPalette.waveInput()),
                )
                Text(label, fontSize = WhaleType.Caption, color = GlassPalette.Ink2, fontWeight = FontWeight(500))
            }
            MeterDbText(dbText, running)
        }
        LevelBar(history = history, drawTick = drawTick, accent = accent)
    }
}

/** dB 数字单独成叶：只有它随 4Hz 文案变化重组，电平条与示波器不跟着重组。 */
@Composable
private fun MeterDbText(dbText: State<String>, running: Boolean) {
    Text(
        text = dbText.value,
        fontSize = WhaleType.Caption,
        fontWeight = FontWeight(600),
        style = WhaleType.Tabular,
        color = if (running) GlassPalette.Ink else GlassPalette.Ink2,
        maxLines = 1,
    )
}
