package com.rvc.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import top.yukonga.miuix.kmp.basic.Text

/**
 * 【v0.4.21a / 磨砂玻璃 UI】模型页 —— 原型第 2 页复刻，真实数据。
 *
 * 对应原型结构：
 *   · 顶部 chip = 模型数量（真实 scanRoles 结果数）
 *   · 轮播卡片（原型 .car/.mc）→ 横向 LazyRow，点击选中
 *   · dots 指示条
 *   · 「使用中/使用它」按钮 → vm.setCurrentRole
 *   · 参数四滑块（key/rms/idx/prot）→ 真实 _debugKey/_debugRms/_debugIdx/_debugProt
 *   · 「恢复预设」→ 恢复默认值
 *   · 「按我的声音调校」入口（VoiceProfiler 已有功能，跳旧页）
 */
@Composable
fun GlassModelScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    vm: RvcViewModel = viewModel(),
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val roles by vm.roles.collectAsState()
    val reduceMotion = LocalGlassReduceMotion.current
    val currentRoleId by vm.currentRoleId.collectAsState()
    val avatarRevision by vm.avatarRevision.collectAsState()
    val listState = rememberLazyListState()
    var selIdx by remember { mutableIntStateOf(
        roles.indexOfFirst { it.modelId == currentRoleId }.takeIf { it >= 0 } ?: 0) }

    // 原型 .car：当前使用模型在初次进入时居中；点击某张卡后也滚到中心。
    LaunchedEffect(roles.size, currentRoleId) {
        val idx = roles.indexOfFirst { it.modelId == currentRoleId }
        if (idx >= 0) {
            selIdx = idx
            listState.scrollToItemCentered(idx)
        }
    }

    // 手势滑动仅改变预览中心卡；currentRoleId 仍只由“使用”按钮写入。
    LaunchedEffect(listState, roles.size) {
        snapshotFlow {
            val layout = listState.layoutInfo
            val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
            layout.visibleItemsInfo.minByOrNull { kotlin.math.abs((it.offset + it.size / 2) - center) }?.index
        }.distinctUntilChanged().collect { index -> if (index != null) selIdx = index }
    }

    // 参数滑块（真实值）
    var keyVal by remember { mutableFloatStateOf(vm.paramsKey().toFloat()) }
    var rmsVal by remember { mutableFloatStateOf(vm.paramsRms()) }
    var idxVal by remember { mutableFloatStateOf(vm.paramsIdx()) }
    var protVal by remember { mutableFloatStateOf(vm.paramsProt()) }
    var showProfile by remember { mutableStateOf(false) }
    var avatarTargetId by remember { mutableStateOf<String?>(null) }
    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = avatarTargetId
        if (uri != null && target != null) vm.importRoleAvatar(target, uri)
        avatarTargetId = null
    }
    // 原型 p0 基线（恢复预设用）
    val keyBase = remember { keyVal }
    val rmsBase = remember { rmsVal }
    val idxBase = remember { idxVal }
    val protBase = remember { protVal }
    val dirty = keyVal != keyBase || rmsVal != rmsBase || idxVal != idxBase || protVal != protBase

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
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp, start = 2.dp, end = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("模型", fontSize = GlassPalette.Compact.PageTitle.sp, color = GlassPalette.Ink,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                Spacer(Modifier.weight(1f))
                GlassChip("${roles.size} 个", ok = roles.isNotEmpty())
            }
        }

        // ===== 轮播卡片 =====
        // HTML: .car padding 4px 11%, gap 12px; .mc 78%宽、4:5、高至330px、圆角26px。
        val scopeModel = androidx.compose.runtime.rememberCoroutineScope()
        // LazyRow 的 item 横轴约束是无限的，不能在其 item 内调用
        // fillMaxWidth(0.78f)。先在受限父容器计算网页 `.mc { width:78% }`
        // 对应的明确 dp 宽度，避免特定 Compose 版本在量测时闪退。
        // 原型 `.mc` 是 4:5 且 max-height:330。此前外层固定 318dp 后让
        // 卡片 fillMaxHeight，实际被拉成近似正方形，是模型页“不像网页”的主因。
        // 先按 78% 计算宽度，再按 max-height 反推最大 264dp 宽，始终保留 4:5。
        // `.car` 自身还有 4px/10px 上下内边距；留出 344dp 才不会裁掉
        // 330dp 卡片的阴影、缩放相邻项与底部遮罩。
        GlassEntrance(1) { BoxWithConstraints(Modifier.fillMaxWidth().height(204.dp)) {
            val baseCardWidth = maxWidth * 0.78f
            val cardWidth = minOf(baseCardWidth, 152.dp)
            val cardHeight = cardWidth * 1.25f
            LazyRow(
                state = listState,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    horizontal = 8.dp,
                ),
                modifier = Modifier.fillMaxSize(),
            ) {
            items(roles.size) { i ->
                val r = roles[i]
                val sel = i == selIdx
                val act = r.modelId == currentRoleId
                val scale by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = if (sel) 1f else 0.92f,
                    animationSpec = if (reduceMotion) snap() else androidx.compose.animation.core.tween(400), label = "model-scale-$i")
                val opacity by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = if (sel) 1f else 0.55f,
                    animationSpec = if (reduceMotion) snap() else androidx.compose.animation.core.tween(400), label = "model-alpha-$i")
                // 原型 `.mc` 有 0 22px 40px -22px 阴影；选中卡才以完整阴影
                // 浮出，相邻预览卡因 .92 缩放/低透明度不会抢走视觉中心。
                val cardShadowAlpha by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = if (sel) .55f else .20f,
                    animationSpec = if (reduceMotion) snap() else tween(400),
                    label = "model-shadow-$i",
                )
                Box(
                    modifier = Modifier
                        .width(cardWidth)
                        .height(cardHeight)
                        .shadow(
                            elevation = 18.dp,
                            shape = RoundedCornerShape(22.dp),
                            ambientColor = Color.Black.copy(alpha = cardShadowAlpha * .55f),
                            spotColor = Color.Black.copy(alpha = cardShadowAlpha),
                        )
                        .graphicsLayer { scaleX = scale; scaleY = scale; alpha = opacity }
                        .clip(RoundedCornerShape(22.dp))
                        // 模型轮播是唯一需要保留沉浸式图片底材的容器；frost
                        // 不再先铺一张实色 SurfaceAlt，否则图片、渐变和玻璃会
                        // 叠成三层矩形。只使用当前材质的一条轮廓。
                        .then(
                            if (GlassPalette.skin == "frost") Modifier.frostBackdrop(
                                RoundedCornerShape(22.dp), GlassPalette.frostRim(), FrostLevel.Hero,
                            ) else Modifier
                                .background(GlassPalette.SurfaceAlt)
                                .border(1.dp, GlassPalette.LineStrong, RoundedCornerShape(22.dp)),
                        )
                        .clickable {
                            selIdx = i
                            scopeModel.launch { listState.animateScrollToItemCentered(i) }
                        },
                ) {
                    ModelCardArt(r, act, avatarRevision)
                    // HTML `.cam` 是给模型设置图片的入口：选择一张图片后写到
                    // 该角色目录 avatar.*，再由 RoleAvatar 的已有加载链路显示。
                    CameraBadge(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            // 48dp 无形热区比网页 34dp 图标向外扩 7dp；保持
                            // 可见圆钮仍落在原型 top/right=10dp 的位置。
                            .padding(3.dp),
                        contentDescription = "为${r.name}设置图片",
                        onClick = {
                            avatarTargetId = r.modelId
                            avatarPicker.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
                        },
                    )
                    androidx.compose.animation.AnimatedVisibility(
                        visible = act,
                        enter = fadeIn(if (reduceMotion) snap() else tween(180)) + scaleIn(
                            initialScale = .8f,
                            animationSpec = if (reduceMotion) snap() else tween(
                                400, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.5f, .5f, 1f),
                            ),
                        ),
                    ) {
                        // 网页 `.bd` 会随 `--acc` 在模型切换后平滑变色，不能
                        // 在 Shell 的 700ms 强调色过渡期间硬切颜色。
                        val badgeColor by animateColorAsState(
                            targetValue = GlassPalette.Primary,
                            animationSpec = if (reduceMotion) snap() else tween(300),
                            label = "model-active-badge-${r.modelId}",
                        )
                        Text(
                            "使用中", fontSize = 12.sp,
                            color = androidx.compose.ui.graphics.Color.White,
                            fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                            modifier = Modifier
                                .padding(12.dp)
                                .clip(RoundedCornerShape(99.dp))
                                .background(badgeColor)
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .background(
                                androidx.compose.ui.graphics.Brush.verticalGradient(
                                    colors = listOf(
                                        androidx.compose.ui.graphics.Color.Transparent,
                                        GlassPalette.OverlayBlack80,
                                    ),
                                ),
                            )
                            .padding(start = 18.dp, end = 18.dp, top = 56.dp, bottom = 16.dp),
                    ) {
                        Text(r.name, fontSize = 24.sp, color = androidx.compose.ui.graphics.Color.White,
                            fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                        // “使用中”已由左上 badge 承担；底部只保留模型标识，避免
                        // 同一状态在一张卡里重复出现两次。
                        Text(
                            r.modelId.removePrefix("disk:").takeUnless { it.equals(r.name, ignoreCase = true) }
                                ?: "已导入角色",
                            fontSize = 13.sp, color = GlassPalette.glassInkSecondary(),
                        )
                    }
                }
            }
            }
        } }

        // dots（选中指示）
        GlassEntrance(2) { Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
        ) {
            roles.forEachIndexed { i, _ ->
                // HTML `.dots i` 同时过渡宽度和背景；模型切换后的强调色不能硬跳。
                val dotColor by animateColorAsState(
                    targetValue = if (i == selIdx) GlassPalette.Primary else GlassPalette.LineStrong,
                    animationSpec = if (reduceMotion) snap() else tween(300),
                    label = "model-dot-color-$i",
                )
                Box(
                    modifier = Modifier
                        .padding(horizontal = 3.dp)
                        .width(
                            animateDpAsState(
                                if (i == selIdx) 20.dp else 6.dp,
                                animationSpec = if (reduceMotion) snap() else tween(400),
                                label = "model-dot-$i",
                            ).value,
                        )
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(dotColor),
                )
            }
        } }

        // ===== 使用按钮 =====
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        val selRole = roles.getOrNull(selIdx)
        val isAct = selRole != null && selRole.modelId == currentRoleId
        val clay = GlassPalette.skin == "clay"
        val useInteraction = remember(selRole?.modelId) { MutableInteractionSource() }
        val usePressed by useInteraction.collectIsPressedAsState()
        val useScale by animateFloatAsState(
            // 网页 clay `.btn:active` 改为内凹而非缩放；至少先避免在暖棕
            // 软质实体上沿用 frost 的 .97 压缩，保持三种材质的按压语汇分开。
            targetValue = if (usePressed && !clay) .97f else 1f,
            animationSpec = if (reduceMotion) snap() else tween(
                250, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.5f, .5f, 1f),
            ),
            label = "model-use-press",
        )
        // 网页 `.btn` 在使用状态变化时平滑过渡 surface/ink2；状态仍只来自
        // currentRoleId，避免异步回调到达时出现突兀闪色。
        val useBackground by animateColorAsState(
            // 原型 `.btn.pri.cur` 退回 s1 实底而不是浅一层 s2；否则“当前
            // 使用中”会和参数卡混在一起，主操作的状态边界不够清楚。
            targetValue = if (isAct) {
                if (clay && usePressed) GlassPalette.SurfaceAlt else GlassPalette.Surface
            }
            else GlassPalette.Primary,
            animationSpec = if (reduceMotion) snap() else tween(300),
            label = "model-use-background",
        )
        val useTextColor by animateColorAsState(
            targetValue = if (isAct) GlassPalette.Ink3 else Color.White,
            animationSpec = if (reduceMotion) snap() else tween(300),
            label = "model-use-text",
        )
        val useBorder by animateColorAsState(
            // `.btn.pri` 是无边框主题按钮；`.btn.pri.cur` 才恢复网页的 ln2
            // 描边。将这条边单独过渡，避免真实 currentRoleId 回调时轮廓硬跳。
            targetValue = if (isAct) GlassPalette.LineStrong else Color.Transparent,
            animationSpec = if (reduceMotion) snap() else tween(300),
            label = "model-use-border",
        )
        val useClayElevation by animateDpAsState(
            targetValue = if (clay && usePressed) 0.dp else 6.dp,
            animationSpec = if (reduceMotion) snap() else tween(180),
            label = "model-use-clay-press",
        )
        GlassEntrance(3) { Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(GlassPalette.Compact.SecondaryButtonHeight.dp)
                .then(
                    if (clay) Modifier.shadow(
                        useClayElevation,
                        RoundedCornerShape(GlassPalette.RBtn.dp),
                        ambientColor = GlassPalette.ClayShadow.copy(alpha = .44f),
                        spotColor = if (isAct) GlassPalette.ClayShadow
                        else GlassPalette.Primary.copy(alpha = .42f),
                    ) else Modifier,
                )
                .graphicsLayer { scaleX = useScale; scaleY = useScale }
                .then(if (GlassPalette.skin == "frost" && isAct) Modifier.glassSmall(RoundedCornerShape(16.dp), selected = true) else Modifier)
                .clip(RoundedCornerShape(GlassPalette.RBtn.dp))
                .background(useBackground)
                .border(1.dp, useBorder, RoundedCornerShape(GlassPalette.RBtn.dp))
                .clickable(interactionSource = useInteraction, indication = null, enabled = !isAct && selRole != null) {
                    scope.launch(Dispatchers.Main) { selRole?.let { vm.setCurrentRole(it.modelId) } }
                },
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (isAct) "当前使用中" else "使用「${selRole?.name ?: "-"}」",
                fontSize = 15.sp,
                color = useTextColor,
                fontWeight = androidx.compose.ui.text.font.FontWeight(600),
            )
        } }

        // ===== 参数卡 =====
        GlassEntrance(4) { Column(
            modifier = Modifier
                .fillMaxWidth()
                .glassMaterialCard()
                // 原型参数 `.pn` 为 h16、顶部不统一塞16：ph 自身 14/0/4，
                // slider 再各自 8px。统一 padding 会把标题与首个 slider
                // 整体压低，模型页显得比网页臃肿。
                .padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("参数 · ${selRole?.name ?: "-"}", fontSize = 16.sp, color = GlassPalette.Ink,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600))
                Spacer(Modifier.weight(1f))
                val resetInteraction = remember { MutableInteractionSource() }
                val resetPressed by resetInteraction.collectIsPressedAsState()
                val resetAlpha by animateFloatAsState(
                    targetValue = if (dirty) 1f else 0f,
                    animationSpec = if (reduceMotion) snap() else tween(300),
                    label = "model-reset-alpha",
                )
                if (dirty) {
                    Text("恢复预设", fontSize = 13.sp, color = GlassPalette.Primary,
                        modifier = Modifier
                            .graphicsLayer {
                                alpha = resetAlpha
                                scaleX = if (resetPressed) .94f else 1f
                                scaleY = if (resetPressed) .94f else 1f
                            }
                            .clickable(interactionSource = resetInteraction, indication = null) {
                            keyVal = keyBase; rmsVal = rmsBase
                            idxVal = idxBase; protVal = protBase
                            // 不能只让 Compose 显示恢复；四项必须同步写回真实参数层。
                            vm.setDebugKey(keyBase.toInt().toString())
                            vm.setDebugRms("%.2f".format(rmsBase))
                            vm.setDebugIdx("%.2f".format(idxBase))
                            vm.setDebugProt("%.2f".format(protBase))
                        })
                }
            }
            GlassSlider("变调", "key", keyVal, -12f, 12f, 1f, showPlus = true, dec = 0) {
                keyVal = it; vm.setDebugKey(it.toInt().toString())
            }
            GlassSlider("音量混合", "rms", rmsVal, 0f, 1f, 0.05f, dec = 2) {
                rmsVal = it; vm.setDebugRms("%.2f".format(it))
            }
            GlassSlider("音色强度", "idx", idxVal, 0f, 1f, 0.05f, dec = 2) {
                idxVal = it; vm.setDebugIdx("%.2f".format(it))
            }
            GlassSlider("保护强度", "prot", protVal, 0f, 0.5f, 0.05f, dec = 2) {
                protVal = it; vm.setDebugProt("%.2f".format(it))
            }
        } }

        // ===== 按我的声音调校（直接接入真实 VoiceProfiler） =====
        val profileInteraction = remember { MutableInteractionSource() }
        val profilePressed by profileInteraction.collectIsPressedAsState()
        val profileClay = GlassPalette.skin == "clay"
        val profileScale by animateFloatAsState(
            targetValue = if (profilePressed && !profileClay) .97f else 1f,
            animationSpec = if (reduceMotion) snap() else tween(
                250, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.5f, .5f, 1f),
            ),
            label = "model-profile-press",
        )
        // 原型所有 `.btn` 共用 transform/background/color/border 的过渡语汇；
        // 此入口此前是唯一没有按压回弹的可操作按钮，显得像静态说明条。
        val profileBorder by animateColorAsState(
            targetValue = if (selRole == null) GlassPalette.Line else GlassPalette.LineStrong,
            animationSpec = if (reduceMotion) snap() else tween(300),
            label = "model-profile-border",
        )
        val profileTextColor by animateColorAsState(
            targetValue = if (selRole == null) GlassPalette.Ink3 else GlassPalette.Ink,
            animationSpec = if (reduceMotion) snap() else tween(300),
            label = "model-profile-text",
        )
        val profileBackground by animateColorAsState(
            // `.btn` 是 s1 实底；此前 30% Surface 在 frost 下会变成过透的
            // 卡片内又一层玻璃，按钮的可操作边界比网页弱很多。
            targetValue = when {
                selRole == null -> GlassPalette.Surface.copy(alpha = .55f)
                profileClay && profilePressed -> GlassPalette.SurfaceAlt
                else -> GlassPalette.Surface
            },
            animationSpec = if (reduceMotion) snap() else tween(300),
            label = "model-profile-background",
        )
        val profileClayElevation by animateDpAsState(
            targetValue = if (profileClay && profilePressed) 0.dp else 6.dp,
            animationSpec = if (reduceMotion) snap() else tween(180),
            label = "model-profile-clay-press",
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(GlassPalette.Compact.SecondaryButtonHeight.dp)
                .then(
                    if (profileClay) Modifier.shadow(
                        profileClayElevation,
                        RoundedCornerShape(GlassPalette.RBtn.dp),
                        ambientColor = GlassPalette.ClayShadow.copy(alpha = .44f),
                        spotColor = GlassPalette.ClayShadow,
                    ) else Modifier,
                )
                .graphicsLayer { scaleX = profileScale; scaleY = profileScale }
                .then(if (GlassPalette.skin == "frost") Modifier.glassSmall(RoundedCornerShape(16.dp), selected = false) else Modifier)
                .clip(RoundedCornerShape(GlassPalette.RBtn.dp))
                .background(profileBackground.copy(alpha = if (GlassPalette.skin == "frost") .16f else profileBackground.alpha))
                .border(1.dp, profileBorder, RoundedCornerShape(GlassPalette.RBtn.dp))
                .clickable(interactionSource = profileInteraction, indication = null, enabled = selRole != null) {
                    showProfile = true
                },
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("按我的声音调校 · 录 3 分钟纯人声", fontSize = 15.sp, color = profileTextColor)
        }
    }

    // 原型同名按钮必须直接启动真实的 3 分钟录音→分析→预设落盘流程，
    // 不能提示用户再绕去旧页面。调校对象固定为当前轮播选中的角色。
    if (showProfile) {
        VoiceProfileDialog(
            onDismiss = { showProfile = false },
            onResult = { preset, note ->
                val role = roles.getOrNull(selIdx)
                if (role != null) {
                    PresetStore.saveAuto(ctx, role.modelId, preset)
                    keyVal = preset.key.toFloat()
                    rmsVal = preset.rms
                    idxVal = preset.idx
                    protVal = preset.prot
                    vm.setDebugKey(preset.key.toString())
                    vm.setDebugRms(preset.rms.toString())
                    vm.setDebugIdx(preset.idx.toString())
                    vm.setDebugProt(preset.prot.toString())
                    if (role.modelId != currentRoleId) vm.setCurrentRole(role.modelId)
                }
                vm.showNotice(note)
                showProfile = false
            },
        )
    }
}

/**
 * 原型 .sl 滑块复刻：label + 值（等宽字体）+ 轨道。
 * 写入走 vm.setDebugXxx（onParamsChanged 自动停旧会话，语义与旧页一致）。
 */
@Composable
private fun GlassSlider(
    label: String, sub: String, value: Float,
    min: Float, max: Float, step: Float,
    showPlus: Boolean = false, dec: Int = 0,
    onWrite: (Float) -> Unit,
) {
    var drag by remember { mutableFloatStateOf(0f) }
    val reduceMotion = LocalGlassReduceMotion.current
    // 网页 `.sl output` 在拖动时以 .2s 切到 accent；真实参数更新很频繁，
    // 不能让等宽数字的色彩硬跳。
    val valueColor by animateColorAsState(
        targetValue = if (drag > 0f) GlassPalette.Primary else GlassPalette.Ink2,
        animationSpec = if (reduceMotion) snap() else tween(200),
        label = "model-slider-value-$sub",
    )
    // 网页 `.sl` 是 8px 上下、label 14px、small 左距6px；此前模型
    // slider 使用 7/13/4，四行累计会明显比原型更紧。
    Column(Modifier.padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 14.sp, color = GlassPalette.Ink)
            Spacer(Modifier.width(6.dp))
            Text(sub, fontSize = 11.sp, color = GlassPalette.Ink3)
            Spacer(Modifier.weight(1f))
            Text(
                (if (showPlus && value > 0) "+" else "") +
                    ("%." + dec + "f").format(value),
                fontSize = 13.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                color = valueColor,
            )
        }
        Spacer(Modifier.height(2.dp))
        // 原型 range: 高 30、轨道 4、thumb 22；Miuix 的默认轨道与拇指
        // 规格不同，因此只替换视觉和手势层，仍把离散值写回同一真实参数入口。
        HtmlRange(
            value = value,
            min = min,
            max = max,
            onDragState = { drag = if (it) 1f else 0f },
            onWrite = { onWrite(snapToStep(it, min, max, step)) },
        )
    }
}

@Composable
private fun HtmlRange(
    value: Float,
    min: Float,
    max: Float,
    onDragState: (Boolean) -> Unit,
    onWrite: (Float) -> Unit,
) {
    var widthPx by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf(false) }
    val accent = GlassPalette.Primary
    val clay = GlassPalette.skin == "clay"
    // 网页 range thumb 在按住时从 22px 放大到 1.25 倍；缩放只影响绘制，
    // 轨道坐标和真实参数映射保持不变。
    val thumbScale by animateFloatAsState(
        targetValue = if (dragging) 1.25f else 1f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(
            250, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.6f, .5f, 1f),
        ),
        label = "range-thumb-scale",
    )
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(30.dp)
            .onSizeChanged { widthPx = it.width }
            .pointerInput(min, max, widthPx) {
                fun writeAt(x: Float) {
                    if (widthPx <= 0) return
                    val pct = (x / widthPx).coerceIn(0f, 1f)
                    onWrite(min + (max - min) * pct)
                }
                detectDragGestures(
                    onDragStart = { pos -> dragging = true; onDragState(true); writeAt(pos.x) },
                    onDragEnd = { dragging = false; onDragState(false) },
                    onDragCancel = { dragging = false; onDragState(false) },
                    onDrag = { change, _ -> change.consume(); writeAt(change.position.x) },
                )
            },
    ) {
        val pct = ((value - min) / (max - min)).coerceIn(0f, 1f)
        val y = size.height / 2f
        val thumbX = size.width * pct
        val trackWidth = if (clay) 8.dp.toPx() else 4.dp.toPx()
        if (clay) {
            // 网页 clay track 更厚且是内凹 s2；先画暗槽再铺进度，保留实体
            // thumb 浮在槽上的空间关系。
            drawLine(GlassPalette.SurfaceAlt, Offset(0f, y), Offset(size.width, y), trackWidth, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        } else {
            drawLine(GlassPalette.LineStrong, Offset(0f, y), Offset(size.width, y), trackWidth)
        }
        // 变调是 -12..+12 的双向参数：进度必须以零点为中心，而不是从最左端伪装成单向量。
        val zeroX = if (min < 0f && max > 0f) size.width * (-min / (max - min)) else 0f
        if (min < 0f && max > 0f) {
            drawLine(accent, Offset(zeroX, y), Offset(thumbX, y), trackWidth,
                cap = androidx.compose.ui.graphics.StrokeCap.Round)
        } else {
            drawLine(accent, Offset(0f, y), Offset(thumbX, y), trackWidth,
                cap = androidx.compose.ui.graphics.StrokeCap.Round)
        }
        // 保留30dp命中区，视觉 thumb 从22dp收敛到18dp，避免深色界面满屏白球。
        val thumbRadius = 11.dp.toPx() * thumbScale
        drawCircle(if (clay) GlassPalette.Surface else GlassPalette.sliderThumb(), radius = thumbRadius, center = Offset(thumbX, y))
        drawCircle(GlassPalette.LineStrong, radius = thumbRadius, center = Offset(thumbX, y),
            style = Stroke(0.7.dp.toPx()))
    }
}

@Composable
private fun CameraBadge(
    modifier: Modifier = Modifier,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val reduceMotion = LocalGlassReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    // `.cam` 是模型图片入口，不应只是一枚静态图标；轻微缩放让用户知道点中
    // 的是独立按钮，同时不干扰整张模型卡的选中/居中手势。
    val scale by animateFloatAsState(
        targetValue = if (pressed) .92f else 1f,
        animationSpec = if (reduceMotion) snap() else tween(
            220, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.5f, .5f, 1f),
        ),
        label = "model-camera-press",
    )
    // `.cam` 是黑色半透明浮层；在明亮头像上仅靠 40% 黑底容易丢失边缘。
    // 用与网页背景无关的低透明白描边模拟 8px backdrop blur 后的分界，且
    // 只作为视觉层，图片导入仍由 onClick 的真实 SAF 流程完成。
    val rimColor by animateColorAsState(
        targetValue = if (pressed) Color.White.copy(alpha = .48f) else Color.White.copy(alpha = .24f),
        animationSpec = if (reduceMotion) snap() else tween(180),
        label = "model-camera-rim",
    )
    Canvas(
        modifier = modifier
            // 视觉圆钮保持网页 34dp；外层命中区提升到 Android 最小 48dp。
            .size(48.dp)
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(7.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(androidx.compose.foundation.shape.CircleShape)
            .background(Color.Black.copy(alpha = .40f))
            .border(.8.dp, rimColor, androidx.compose.foundation.shape.CircleShape),
    ) {
        val stroke = Stroke(1.7.dp.toPx())
        val w = size.width
        val h = size.height
        val c = Color.White
        drawRoundRect(c, topLeft = Offset(w * .20f, h * .31f),
            size = androidx.compose.ui.geometry.Size(w * .60f, h * .43f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()), style = stroke)
        drawLine(c, Offset(w * .37f, h * .31f), Offset(w * .45f, h * .20f), stroke.width)
        drawLine(c, Offset(w * .45f, h * .20f), Offset(w * .60f, h * .20f), stroke.width)
        drawCircle(c, radius = w * .12f, center = Offset(w * .50f, h * .52f), style = stroke)
    }
}

/** HTML range 的 step 语义：UI 和真正写入的引擎参数必须是同一个离散值。 */
private fun snapToStep(value: Float, min: Float, max: Float, step: Float): Float =
    (min + kotlin.math.round((value - min) / step) * step).coerceIn(min, max)

/** 原网页点击卡片用 scrollIntoView({ inline: "center" })；LazyRow 默认只对齐起点。 */
private suspend fun LazyListState.animateScrollToItemCentered(index: Int) {
    if (layoutInfo.visibleItemsInfo.none { it.index == index }) scrollToItem(index)
    val item = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val target = layoutInfo.viewportStartOffset +
        (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset - item.size) / 2
    animateScrollToItem(index, item.offset - target)
}

private suspend fun LazyListState.scrollToItemCentered(index: Int) {
    scrollToItem(index)
    val item = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val target = layoutInfo.viewportStartOffset +
        (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset - item.size) / 2
    scrollToItem(index, item.offset - target)
}

/** HTML `.av.fill`：优先真实角色头像，缺失时才使用网页同款 generated gradient。 */
@Composable
private fun ModelCardArt(role: RoleInfo, active: Boolean, avatarRevision: Long) {
    // 头像可能是相册里的原图；不能在轮播的主线程 composition 中 decode，
    // 否则点相机换图时会直接卡住 tab/动画。用既有采样解码器落到 IO。
    val avatarFile = remember(role.dir.absolutePath, avatarRevision) { RoleAvatar.find(role.dir) }
    val avatar by produceState<android.graphics.Bitmap?>(
        initialValue = null,
        key1 = avatarFile?.absolutePath,
        key2 = avatarFile?.lastModified() ?: 0L,
        key3 = avatarRevision,
    ) {
        value = avatarFile?.let { file ->
            withContext(Dispatchers.IO) { RoleAvatar.decodeScaled(file, 720) }
        }
    }
    if (avatar != null) {
        Image(
            bitmap = avatar!!.asImageBitmap(),
            contentDescription = "${role.name} 的头像",
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    } else {
        val color = if (active) GlassPalette.Primary else GlassPalette.Aurora().c2
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            // 原型 `.av.gen` 不是纯色占位：上左高光叠在由角色 accent 推导的深色底材。
            Box(
                Modifier.fillMaxSize().background(
                    androidx.compose.ui.graphics.Brush.linearGradient(
                        listOf(color.copy(alpha = .54f), GlassPalette.Bg),
                        start = Offset(0f, 0f),
                        end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
                    ),
                ),
            )
            ModelFallbackFlame(color, LocalGlassReduceMotion.current)
            Text(
                role.name.take(1).ifBlank { "01" },
                fontSize = 54.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.9f),
            )
        }
    }
}

/** 原型内置头像的火焰/花瓣语汇；只用于真实头像缺失的视觉回退。 */
@Composable
private fun ModelFallbackFlame(color: Color, reduceMotion: Boolean) {
    // 原型 `.fl` 是 2.2s 的无限 alternate 呼吸，不是一次性的入场拉伸。
    // 减弱动效时不要创建 transition，避免“视觉静止但仍在耗帧”。
    val stretch = if (reduceMotion) 1f else {
        val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "role-flame-pulse")
        val value by pulse.animateFloat(
            initialValue = .90f,
            targetValue = 1.12f,
            animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                androidx.compose.animation.core.tween(2200, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                androidx.compose.animation.core.RepeatMode.Reverse,
            ),
            label = "role-flame-stretch",
        )
        value
    }
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        drawCircle(
            brush = androidx.compose.ui.graphics.Brush.radialGradient(
                listOf(color.copy(alpha = .72f), Color.Transparent),
                center = Offset(w * .25f, h * .15f), radius = maxOf(w, h) * .95f,
            ),
            radius = maxOf(w, h) * .95f,
            center = Offset(w * .25f, h * .15f),
        )
        drawCircle(
            color.copy(alpha = .28f), radius = w * .31f, center = Offset(w * .5f, h * .40f),
            style = Stroke(1.5.dp.toPx()),
        )
        listOf(.18f to .20f, .77f to .15f, .72f to .46f, .26f to .54f).forEach { (x, y) ->
            drawCircle(color.copy(alpha = .38f), radius = w * .035f, center = Offset(w * x, h * y))
        }
        val cx = w * .5f
        val base = h * .77f
        val flame = androidx.compose.ui.graphics.Path().apply {
            moveTo(cx, base - h * .34f * stretch)
            cubicTo(cx + w * .10f, base - h * .19f, cx + w * .13f, base - h * .06f, cx + w * .10f, base)
            cubicTo(cx + w * .06f, base + h * .06f, cx - w * .07f, base + h * .06f, cx - w * .11f, base)
            cubicTo(cx - w * .13f, base - h * .08f, cx - w * .05f, base - h * .20f, cx, base - h * .34f * stretch)
            close()
        }
        drawPath(
            flame,
            androidx.compose.ui.graphics.Brush.verticalGradient(
                listOf(color.copy(alpha = .98f), color.copy(alpha = .35f)),
                startY = base - h * .34f, endY = base + h * .04f,
            ),
        )
    }
}
