package com.rvc.app
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.ui.text.style.TextOverflow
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
    onGoBus: () -> Unit = {},
    vm: RvcViewModel = viewModel(),
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val injectRunning by vm.injectRunning.collectAsStateWithLifecycle()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val reduceMotion = LocalGlassReduceMotion.current
    val currentRoleId by vm.currentRoleId.collectAsStateWithLifecycle()
    // 【v223.3 / P1】引擎自报的参数生效状态（null = 未知/引擎未运行）。
    val idxLoaded by vm.indexLoaded.collectAsStateWithLifecycle()
    val protOk by vm.protEffective.collectAsStateWithLifecycle()
    val avatarRevision by vm.avatarRevision.collectAsStateWithLifecycle()
    val catalogRoles by vm.catalogRoles.collectAsStateWithLifecycle()
    val catalogLoading by vm.catalogLoading.collectAsStateWithLifecycle()
    val catalogError by vm.catalogError.collectAsStateWithLifecycle()
    val onlineRoles by vm.onlineRoles.collectAsStateWithLifecycle()
    val downloading by vm.downloading.collectAsStateWithLifecycle()
    val downloadingRoleId by vm.downloadingRoleId.collectAsStateWithLifecycle()
    val downloadProgress by vm.downloadProgress.collectAsStateWithLifecycle()
    val downloadState by vm.downloadState.collectAsStateWithLifecycle()
    val pthImporting = downloading && downloadState.orEmpty().let { state ->
        state.contains(".pth") || state.contains("双档音色") || state.contains("关联可选索引") || state.contains("注册音色") || state == "导入完成"
    }
    val importResult by vm.importResult.collectAsStateWithLifecycle()

    var subTab by remember { mutableIntStateOf(0) } // 0=我的模型, 1=模型广场
    var filterIdx by remember { mutableIntStateOf(0) } // 0=全部, 1=内置/已装, 2=云端
    var manageTarget by remember { mutableStateOf<RoleInfo?>(null) }

    val listState = rememberLazyListState()
    var selIdx by remember {
        mutableIntStateOf(roles.indexOfFirst { it.modelId == currentRoleId }.takeIf { it >= 0 } ?: 0)
    }

    // 首次切到「模型广场」时静默拉取在线目录
    LaunchedEffect(subTab) {
        if (subTab == 1 && catalogRoles.isEmpty() && onlineRoles.isEmpty() && !catalogLoading) {
            vm.refreshCatalogRoles()
            vm.refreshOnlineRoles()
        }
    }

    LaunchedEffect(importResult) {
        val msg = importResult
        if (!msg.isNullOrBlank()) {
            vm.postNotice(msg)
            vm.consumeImportResult()
        }
    }

    // 当前使用模型在初次进入或回到「我的模型」时居中
    LaunchedEffect(roles.size, currentRoleId, subTab) {
        val idx = roles.indexOfFirst { it.modelId == currentRoleId }
        if (idx >= 0) {
            selIdx = idx
            if (subTab == 0) listState.scrollToItemCentered(idx)
        }
    }

    // 手势滑动仅改变预览中心卡；currentRoleId 仍只由“使用”按钮写入。
    LaunchedEffect(listState, roles.size) {
        snapshotFlow {
            val layout = listState.layoutInfo
            val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
            layout.visibleItemsInfo.minByOrNull { kotlin.math.abs((it.offset + it.size / 2) - center) }?.index
        }.distinctUntilChanged().collect { index ->
            if (index != null && index in roles.indices) selIdx = index
        }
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
    val importZipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importRole(uri)
    }
    var pendingPthUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var pendingPthDisplayName by remember { mutableStateOf<String?>(null) }
    fun pthDisplayName(uri: android.net.Uri): String {
        val fromProvider = runCatching {
            ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && index >= 0 && !cursor.isNull(index)) cursor.getString(index) else null
            }
        }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }
        val fallback = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')?.trim()?.takeIf { it.isNotBlank() }
        return fromProvider ?: fallback ?: "model.pth"
    }
    val importIndexPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { indexUri ->
        val pthUri = pendingPthUri
        val displayName = pendingPthDisplayName ?: "model.pth"
        pendingPthUri = null
        pendingPthDisplayName = null
        if (pthUri != null) vm.importPth(pthUri, indexUri, displayName)
    }
    val importPthPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pendingPthUri = uri
        pendingPthDisplayName = uri?.let(::pthDisplayName)
    }
    val smartImportPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val displayName = pthDisplayName(uri)
            if (SmartImportRoute.classify(displayName) == SmartImportKind.PTH) {
                pendingPthUri = uri
                pendingPthDisplayName = displayName
            } else {
                vm.importRole(uri)
            }
        }
    }
    val keyBase = remember { keyVal }
    val rmsBase = remember { rmsVal }
    val idxBase = remember { idxVal }
    val protBase = remember { protVal }
    val dirty = keyVal != keyBase || rmsVal != rmsBase || idxVal != idxBase || protVal != protBase

    val installedIds = remember(roles) { roles.map { it.modelId }.toSet() }
    val (cloudItems, showingSamples) = remember(onlineRoles, catalogRoles, installedIds) {
        buildCloudHubItems(onlineRoles, catalogRoles, installedIds)
    }
    val localHubItems = remember(roles, currentRoleId) {
        roles.map { r ->
            val src = guessRoleSource(r)
            val miss = ModelIntegrity.reason(r.dir)
            ModelHubItem(
                id = r.modelId,
                name = r.name,
                tag = if (RoleManager.isStreamQdqRole(r.dir)) "端上直导 · 原生 48kHz" else miss?.let { "缺少模型文件" }
                    ?: "旧版（请用 .pth 重新导入）",
                meta = if (r.modelId == currentRoleId) "当前使用中" else r.modelId.removePrefix("disk:"),
                source = src,
                accentHex = 0xFFFF5A3C,
                localRole = r,
                incompleteReason = miss,
            )
        }
    }

    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val selRole = roles.getOrNull(selIdx)

    fun launchZipImport() {
        importZipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
    }
    fun launchPthImport() = importPthPicker.launch(arrayOf("*/*"))
    fun launchSmartImport() = smartImportPicker.launch(arrayOf("*/*"))

    pendingPthUri?.let { pthUri ->
        androidx.compose.ui.window.Dialog(onDismissRequest = { pendingPthUri = null; pendingPthDisplayName = null }) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(GlassPalette.Surface).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("是否同时关联 .index 特征索引文件？", color = GlassPalette.Ink)
                Text("索引为可选项；跳过仍会导入 .pth 音色。", color = GlassPalette.Ink3)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("选择 .index（可选）", Modifier.clickable {
                        importIndexPicker.launch(arrayOf("*/*"))
                    }.padding(8.dp), color = GlassPalette.Primary)
                    Text("跳过，直接导入", Modifier.clickable {
                        val displayName = pendingPthDisplayName ?: pthDisplayName(pthUri)
                        pendingPthUri = null
                        pendingPthDisplayName = null
                        vm.importPth(pthUri, null, displayName)
                    }.padding(8.dp), color = GlassPalette.Ink)
                }
            }
        }
    }

    fun handleCloudDownload(item: ModelHubItem) {
        val pair = item.onlineEntry
        if (pair != null) {
            vm.downloadOnlineRole(pair.first, pair.second)
        } else {
            vm.postNotice("「${item.name}」为云端广场示例，联网同步目录或点「+ 导入」使用本地 .zip")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // ===== 顶栏：标题 + 全局引擎状态 + 导入 =====
        GlassEntrance(0) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp, start = 2.dp, end = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (subTab == 1) "音色广场" else "音色",
                    fontSize = GlassPalette.Compact.PageTitle.sp,
                    color = GlassPalette.Ink,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(700),
                )
                Spacer(Modifier.weight(1f))
                GlobalEnginePill(running = halActive, fault = halActive && !injectRunning, onClick = onGoBus)
                ModelActionPill(text = "+ 导入", accent = true, onClick = ::launchSmartImport)
            }
        }

        // ===== 双分页切换条：我的模型 ｜ 模型广场 =====
        ModelDualSubTab(
            selectedTab = subTab,
            ownedCount = roles.size,
            reduceMotion = reduceMotion,
            onSelect = { subTab = it },
        )
        if (pthImporting) {
            ModelDownloadBanner(
                downloading = true,
                progress = downloadProgress,
                statusText = downloadState,
                catalogError = null,
                showingSamples = false,
            )
        }

        AnimatedContent(
            targetState = subTab,
            transitionSpec = {
                val forward = targetState > initialState
                val enter = (if (reduceMotion) fadeIn(snap()) else fadeIn(tween(180))) +
                    slideInHorizontally(GlassMotion.soft(reduceMotion)) { w -> if (forward) w / 10 else -w / 10 }
                val exit = (if (reduceMotion) fadeOut(snap()) else fadeOut(tween(140))) +
                    slideOutHorizontally(GlassMotion.soft(reduceMotion)) { w -> if (forward) -w / 12 else w / 12 }
                enter togetherWith exit
            },
            label = "model-subtab-content",
        ) { activeSubTab ->
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (activeSubTab == 0) {
            // ===== 我的模型：居中角色轮播 =====
            GlassEntrance(1) {
                BoxWithConstraints(Modifier.fillMaxWidth().height(216.dp)) {
                    val baseCardWidth = maxWidth * 0.62f
                    val cardWidth = minOf(baseCardWidth, 166.dp)
                    val cardHeight = cardWidth * 1.24f
                    val sidePad = ((maxWidth - cardWidth) / 2).coerceAtLeast(8.dp)
                    val cardCorner = if (GlassPalette.skin == "eng") 16.dp else 26.dp
                    LazyRow(
                        state = listState,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = sidePad),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(roles.size) { i ->
                            val r = roles[i]
                            val sel = i == selIdx
                            val act = r.modelId == currentRoleId
                            val src = guessRoleSource(r)
                            val scale by animateFloatAsState(
                                targetValue = if (sel) 1f else 0.90f,
                                animationSpec = if (reduceMotion) snap() else tween(320),
                                label = "model-scale-$i",
                            )
                            val opacity by animateFloatAsState(
                                targetValue = if (sel) 1f else 0.80f,
                                animationSpec = if (reduceMotion) snap() else tween(320),
                                label = "model-alpha-$i",
                            )
                            val cardShadowAlpha by animateFloatAsState(
                                targetValue = if (sel) .45f else .16f,
                                animationSpec = if (reduceMotion) snap() else tween(320),
                                label = "model-shadow-$i",
                            )
                            val cardShape = RoundedCornerShape(cardCorner)
                            Box(
                                modifier = Modifier
                                    .width(cardWidth)
                                    .height(cardHeight)
                                    .shadow(
                                        elevation = if (sel) 14.dp else 5.dp,
                                        shape = cardShape,
                                        ambientColor = Color.Black.copy(alpha = cardShadowAlpha * .55f),
                                        spotColor = if (act) GlassPalette.Primary.copy(alpha = .35f) else Color.Black.copy(alpha = cardShadowAlpha),
                                    )
                                    .graphicsLayer { scaleX = scale; scaleY = scale; alpha = opacity }
                                    .clip(cardShape)
                                    .then(
                                        if (GlassPalette.skin == "frost") Modifier.frostBackdrop(
                                            cardShape, if (act) GlassPalette.Primary.copy(alpha = .75f) else GlassPalette.frostRim(), FrostLevel.Hero,
                                        ) else Modifier
                                            .background(GlassPalette.SurfaceAlt)
                                            .border(if (act) 1.5.dp else 1.dp, if (act) GlassPalette.Primary else GlassPalette.LineStrong, cardShape),
                                    )
                                    .then(if (act && GlassPalette.skin == "frost") Modifier.border(1.5.dp, GlassPalette.Primary.copy(alpha = .85f), cardShape) else Modifier)
                                    .clickable {
                                        selIdx = i
                                        scope.launch {
                                            if (reduceMotion) listState.scrollToItem(i)
                                            else listState.animateScrollToItemCentered(i)
                                        }
                                    },
                            ) {
                                ModelCardArt(r, act, avatarRevision)
                                CameraBadge(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(4.dp),
                                    contentDescription = "为${r.name}设置图片",
                                    onClick = {
                                        avatarTargetId = r.modelId
                                        avatarPicker.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
                                    },
                                )
                                Row(
                                    modifier = Modifier
                                        .padding(12.dp)
                                        .height(28.dp)
                                        .clip(GlassPalette.PillShape)
                                        .background(if (act) GlassPalette.Primary else Color.Black.copy(alpha = .44f))
                                        .padding(horizontal = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    if (act) {
                                        Box(
                                            Modifier
                                                .size(5.dp)
                                                .clip(androidx.compose.foundation.shape.CircleShape)
                                                .background(Color.White),
                                        )
                                    }
                                    Text(
                                        text = if (act) "使用中" else src.label,
                                        fontSize = 11.sp,
                                        color = Color.White,
                                        fontWeight = androidx.compose.ui.text.font.FontWeight(700),
                                    )
                                }
                                Column(
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .fillMaxWidth()
                                        .background(CoverScrim)
                                        .padding(start = 16.dp, end = 16.dp, top = 48.dp, bottom = 14.dp),
                                ) {
                                    Text(
                                        r.name.replace('_', ' '),
                                        fontSize = 24.sp,
                                        color = CoverTextPrimary,
                                        fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        r.modelId.removePrefix("disk:").takeUnless { it.equals(r.name, ignoreCase = true) }
                                            ?: if (src == ModelSource.BuiltIn) "内置角色" else "已导入角色",
                                        fontSize = 13.sp,
                                        color = CoverTextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val missReason = remember(r.dir.absolutePath) { ModelIntegrity.reason(r.dir) }
                                    if (missReason != null) {
                                        Text(
                                            "模型文件不完整",
                                            fontSize = 11.sp,
                                            color = GlassPalette.Warn,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // dots（选中指示）
            GlassEntrance(2) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    roles.forEachIndexed { i, _ ->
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
                }
            }

            // ===== 使用按钮 + 右侧管理按钮 =====
            val isAct = selRole != null && selRole.modelId == currentRoleId
            val clay = GlassPalette.skin == "clay"
            val btnShape = if (GlassPalette.skin == "eng") RoundedCornerShape(12.dp) else GlassPalette.PillShape
            val useInteraction = remember(selRole?.modelId) { MutableInteractionSource() }
            val selIncomplete = remember(selRole?.dir?.absolutePath) {
                selRole?.dir?.let { !ModelIntegrity.isComplete(it) } ?: false
            }
            val usePressed by useInteraction.collectIsPressedAsState()
            val useScale by animateFloatAsState(
                targetValue = if (usePressed && !clay) .97f else 1f,
                animationSpec = if (reduceMotion) snap() else tween(
                    250, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.5f, .5f, 1f),
                ),
                label = "model-use-press",
            )
            val useBackground by animateColorAsState(
                targetValue = if (isAct) {
                    if (clay && usePressed) GlassPalette.SurfaceAlt else GlassPalette.Surface
                } else GlassPalette.Primary,
                animationSpec = if (reduceMotion) snap() else tween(300),
                label = "model-use-background",
            )
            val useClayElevation by animateDpAsState(
                targetValue = if (clay && usePressed) 0.dp else 6.dp,
                animationSpec = if (reduceMotion) snap() else tween(180),
                label = "model-use-clay-press",
            )
            GlassEntrance(3) {
            val selNative = selRole?.let { RoleManager.isStreamQdqRole(it.dir) } == true
            val useEnabled = !isAct && selRole != null && !selIncomplete && selNative
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(GlassPalette.Compact.SecondaryButtonHeight.dp)
                            .then(
                                if (clay) Modifier.shadow(
                                    useClayElevation,
                                    btnShape,
                                    ambientColor = GlassPalette.ClayShadow.copy(alpha = .44f),
                                    spotColor = if (isAct) GlassPalette.ClayShadow else GlassPalette.Primary.copy(alpha = .42f),
                                ) else Modifier,
                            )
                            .graphicsLayer { scaleX = useScale; scaleY = useScale }
                            .then(
                                when {
                                    useEnabled -> Modifier.primaryCoralSurface(btnShape)
                                    GlassPalette.skin == "frost" -> Modifier
                                        .clip(btnShape)
                                        .background(GlassPalette.frostControlSurface())
                                        .border(1.dp, GlassPalette.frostOuterOutline(), btnShape)
                                    else -> Modifier.clip(btnShape).background(useBackground).border(1.dp, GlassPalette.LineStrong, btnShape)
                                },
                            )
                            .clickable(
                                interactionSource = useInteraction,
                                indication = null,
                                enabled = selRole != null && !selIncomplete && (useEnabled || !selNative),
                            ) {
                                scope.launch(Dispatchers.Main) { selRole?.let { vm.setCurrentRole(it.modelId) } }
                            },
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (isAct) {
                            Canvas(Modifier.size(14.dp)) {
                                val p = androidx.compose.ui.graphics.Path().apply {
                                    moveTo(size.width * .16f, size.height * .52f)
                                    lineTo(size.width * .42f, size.height * .76f)
                                    lineTo(size.width * .84f, size.height * .26f)
                                }
                                drawPath(
                                    p,
                                    GlassPalette.Ok,
                                    style = Stroke(
                                        1.8.dp.toPx(),
                                        cap = androidx.compose.ui.graphics.StrokeCap.Round,
                                        join = androidx.compose.ui.graphics.StrokeJoin.Round,
                                    ),
                                )
                            }
                            Spacer(Modifier.width(7.dp))
                        }
                        Text(
                            text = if (isAct) "当前使用中"
                            else if (selIncomplete) "模型不完整，无法使用"
                            else if (!selNative) "旧版不可用 · 请用 .pth 重新导入"
                            else "使用「${selRole?.name ?: "-"}」",
                            fontSize = 15.sp,
                            color = if (useEnabled) Color.White else GlassPalette.Ink2,
                            fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                        )
                    }
                    if (selRole != null) {
                        Box(
                            modifier = Modifier
                                .size(GlassPalette.Compact.SecondaryButtonHeight.dp)
                                .clip(btnShape)
                                .background(GlassPalette.pillFloatingSurface())
                                .border(1.dp, GlassPalette.wellBorder(), btnShape)
                                .clickable { manageTarget = selRole },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("⋯", fontSize = 16.sp, color = GlassPalette.Ink2, fontWeight = androidx.compose.ui.text.font.FontWeight(700))
                        }
                    }
                }
            }

            // ===== 参数卡 =====
            GlassEntrance(4) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .glassMaterialCard()
                        .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "参数 · ${selRole?.name?.replace('_', ' ') ?: "-"}",
                            fontSize = 15.5.sp,
                            color = GlassPalette.Ink,
                            fontWeight = androidx.compose.ui.text.font.FontWeight(700),
                        )
                        Spacer(Modifier.weight(1f))
                        val resetInteraction = remember { MutableInteractionSource() }
                        val resetPressed by resetInteraction.collectIsPressedAsState()
                        val resetAlpha by animateFloatAsState(
                            targetValue = if (dirty) 1f else 0f,
                            animationSpec = if (reduceMotion) snap() else tween(240),
                            label = "model-reset-alpha",
                        )
                        if (dirty) {
                            Text(
                                text = "恢复预设",
                                fontSize = 11.5.sp,
                                color = GlassPalette.Primary,
                                fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                                modifier = Modifier
                                    .graphicsLayer {
                                        alpha = resetAlpha
                                        scaleX = if (resetPressed) .94f else 1f
                                        scaleY = if (resetPressed) .94f else 1f
                                    }
                                    .clip(GlassPalette.PillShape)
                                    .background(GlassPalette.primarySoft())
                                    .border(.8.dp, GlassPalette.primaryRim(), GlassPalette.PillShape)
                                    .clickable(interactionSource = resetInteraction, indication = null) {
                                        keyVal = keyBase; rmsVal = rmsBase
                                        idxVal = idxBase; protVal = protBase
                                        vm.setDebugKey(keyBase.toInt().toString())
                                        vm.setDebugRms("%.2f".format(rmsBase))
                                        vm.setDebugIdx("%.2f".format(idxBase))
                                        vm.setDebugProt("%.2f".format(protBase))
                                    }
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                    GlassSlider("变调", "key", keyVal, -12f, 12f, 1f, showPlus = true, dec = 0, showSteppers = true) {
                        keyVal = it; vm.setDebugKey(it.toInt().toString())
                    }
                    GlassSlider("音量混合", "rms", rmsVal, 0f, 1f, 0.05f, dec = 2) {
                        rmsVal = it; vm.setDebugRms("%.2f".format(it))
                    }
                    GlassSlider(
                        "音色强度", "idx", idxVal, 0f, 1f, 0.05f, dec = 2,
                        disabled = idxLoaded == false,
                        disabledReason = "索引未加载，此值当前不影响输出",
                    ) {
                        idxVal = it; vm.setDebugIdx("%.2f".format(it))
                    }
                    GlassSlider(
                        "保护强度", "prot", protVal, 0f, 0.5f, 0.05f, dec = 2,
                        disabled = protOk == false,
                        disabledReason = "当前推理路径未使用该参数",
                    ) {
                        protVal = it; vm.setDebugProt("%.2f".format(it))
                    }
                }
            }

            // ===== 按我的声音调校（直接接入真实 VoiceProfiler） =====
            val profileInteraction = remember { MutableInteractionSource() }
            val profilePressed by profileInteraction.collectIsPressedAsState()
            val profileClay = GlassPalette.skin == "clay"
            val profileShape = if (GlassPalette.skin == "eng") RoundedCornerShape(12.dp) else GlassPalette.PillShape
            val profileScale by animateFloatAsState(
                targetValue = if (profilePressed && !profileClay) .97f else 1f,
                animationSpec = if (reduceMotion) snap() else tween(
                    220, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.5f, .5f, 1f),
                ),
                label = "model-profile-press",
            )
            val profileBorder by animateColorAsState(
                targetValue = if (selRole == null) GlassPalette.Line else GlassPalette.primaryRim(),
                animationSpec = if (reduceMotion) snap() else tween(260),
                label = "model-profile-border",
            )
            val profileTextColor by animateColorAsState(
                targetValue = if (selRole == null) GlassPalette.Ink3 else GlassPalette.Ink,
                animationSpec = if (reduceMotion) snap() else tween(260),
                label = "model-profile-text",
            )
            val profileBackground by animateColorAsState(
                targetValue = when {
                    selRole == null -> GlassPalette.Surface.copy(alpha = .55f)
                    profileClay && profilePressed -> GlassPalette.SurfaceAlt
                    else -> GlassPalette.Surface
                },
                animationSpec = if (reduceMotion) snap() else tween(260),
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
                    .height(48.dp)
                    .then(
                        if (profileClay) Modifier.shadow(
                            profileClayElevation,
                            profileShape,
                            ambientColor = GlassPalette.ClayShadow.copy(alpha = .44f),
                            spotColor = GlassPalette.ClayShadow,
                        ) else Modifier,
                    )
                    .graphicsLayer { scaleX = profileScale; scaleY = profileScale }
                    .then(if (GlassPalette.skin == "frost") Modifier.glassSmall(profileShape, selected = false) else Modifier)
                    .clip(profileShape)
                    .background(if (selRole == null) profileBackground.copy(alpha = .55f) else GlassPalette.pillFloatingSurface())
                    .border(1.dp, profileBorder, profileShape)
                    .clickable(interactionSource = profileInteraction, indication = null, enabled = selRole != null) {
                        showProfile = true
                    }
                    .padding(horizontal = 14.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(GlassPalette.primarySoft()),
                    contentAlignment = Alignment.Center,
                ) {
                    ProfileMicGlyph(if (selRole == null) GlassPalette.Ink3 else GlassPalette.Primary)
                }
                Spacer(Modifier.width(9.dp))
                Text(
                    text = "按我的声音调校",
                    fontSize = 14.5.sp,
                    color = profileTextColor,
                    fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "约 3 分钟",
                    fontSize = 11.sp,
                    color = GlassPalette.Ink2,
                    modifier = Modifier
                        .clip(GlassPalette.PillShape)
                        .background(GlassPalette.wellBackground())
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
        } else {
            // ===== 纯开源全芯片音色广场（Apache-2.0 六音色一键直导） =====
            GlassVoicePlazaSection(
                roles = roles,
                currentRoleId = currentRoleId,
                onUseRole = { roleId -> vm.setCurrentRole(roleId) },
                onRoleInstalled = { roleId ->
                    vm.refreshRoles()
                    vm.setCurrentRole(roleId)
                },
                onStatus = { msg -> vm.postNotice(msg) },
            )
            // ===== 更多云端与本地角色筛选网格 =====
            ModelFilterRow(
                filters = listOf("全部", "内置/已装", "云端"),
                selectedIndex = filterIdx,
                loading = catalogLoading,
                onSelect = { filterIdx = it },
                onRefresh = { vm.refreshCatalogRoles(); vm.refreshOnlineRoles() },
            )
            ModelDownloadBanner(
                downloading = downloading && !pthImporting,
                progress = downloadProgress,
                statusText = if (pthImporting) null else downloadState,
                catalogError = catalogError,
                showingSamples = showingSamples,
            )
            val shown = remember(filterIdx, localHubItems, cloudItems) {
                when (filterIdx) {
                    1 -> localHubItems
                    2 -> cloudItems
                    else -> localHubItems + cloudItems
                }
            }
            ModelHubGrid(
                items = shown,
                currentRoleId = currentRoleId,
                avatarRevision = avatarRevision,
                downloadingRoleId = downloadingRoleId,
                onUseLocal = { r ->
                    vm.setCurrentRole(r.modelId)
                    subTab = 0
                },
                onManageLocal = { manageTarget = it },
                onDownloadCloud = ::handleCloudDownload,
            )
            ImportLocalZipCard(onClick = ::launchZipImport)
            ImportLocalPthCard(onClick = ::launchPthImport)
        }
            }
        }
    }

    manageTarget?.let { role ->
        RoleManageDialog(
            role = role,
            isCurrent = role.modelId == currentRoleId,
            onDismiss = { manageTarget = null },
            onChangeCover = {
                avatarTargetId = role.modelId
                avatarPicker.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
            },
            onDelete = { vm.deleteRole(role.modelId) },
        )
    }

    if (showProfile) {
        VoiceProfileDialog(
            onDismiss = { showProfile = false },
            modelDir = selRole?.dir,
            onResult = { preset, note ->
                if (selRole != null) {
                    PresetStore.saveAuto(ctx, selRole.modelId, preset)
                    keyVal = preset.key.toFloat()
                    rmsVal = preset.rms
                    idxVal = preset.idx
                    protVal = preset.prot
                    vm.setDebugKey(preset.key.toString())
                    vm.setDebugRms(preset.rms.toString())
                    vm.setDebugIdx(preset.idx.toString())
                    vm.setDebugProt(preset.prot.toString())
                    if (selRole.modelId != currentRoleId) vm.setCurrentRole(selRole.modelId)
                }
                vm.showNotice(note)
                showProfile = false
            },
        )
    }
}

@Composable
private fun ProfileMicGlyph(color: Color) {
    Canvas(Modifier.size(14.dp)) {
        val w = size.width
        val h = size.height
        val sw = 1.5.dp.toPx()
        val stroke = Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawRoundRect(
            color,
            topLeft = Offset(w * .34f, h * .10f),
            size = androidx.compose.ui.geometry.Size(w * .32f, h * .48f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * .16f),
            style = stroke,
        )
        drawArc(
            color, 0f, 180f, false,
            topLeft = Offset(w * .20f, h * .34f),
            size = androidx.compose.ui.geometry.Size(w * .60f, h * .42f),
            style = stroke,
        )
        drawLine(color, Offset(w * .50f, h * .76f), Offset(w * .50f, h * .92f), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(color, Offset(w * .32f, h * .92f), Offset(w * .68f, h * .92f), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
    }
}

/**
 * 参数滑块：label + 英文微标 + 可选 −/+ 精细步进器 + 等宽数值 + 精密内凹滑槽。
 */
@Composable
private fun GlassSlider(
    label: String, sub: String, value: Float,
    min: Float, max: Float, step: Float,
    showPlus: Boolean = false, dec: Int = 0,
    showSteppers: Boolean = false,
    disabled: Boolean = false,
    disabledReason: String? = null,
    onWrite: (Float) -> Unit,
) {
    var drag by remember { mutableFloatStateOf(0f) }
    val reduceMotion = LocalGlassReduceMotion.current
    val valueColor by animateColorAsState(
        targetValue = if (drag > 0f) GlassPalette.Primary else GlassPalette.Ink,
        animationSpec = if (reduceMotion) snap() else tween(180),
        label = "model-slider-value-$sub",
    )
    val contentAlpha = if (disabled) 0.45f else 1f
    Column(Modifier.padding(vertical = 7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                fontSize = 14.sp,
                color = GlassPalette.Ink.copy(alpha = contentAlpha),
                fontWeight = androidx.compose.ui.text.font.FontWeight(500),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = sub.uppercase(),
                fontSize = 10.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                color = GlassPalette.Ink3.copy(alpha = contentAlpha),
                modifier = Modifier
                    .clip(RoundedCornerShape(5.dp))
                    .background(GlassPalette.wellBackground())
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
            Spacer(Modifier.weight(1f))
            if (showSteppers && !disabled) {
                PitchStepperButton("−", enabled = value > min) {
                    onWrite(snapToStep(value - step, min, max, step))
                }
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = (if (showPlus && value > 0) "+" else "") +
                    ("%." + dec + "f").format(value),
                fontSize = 13.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                color = valueColor.copy(alpha = contentAlpha),
            )
            if (showSteppers && !disabled) {
                Spacer(Modifier.width(6.dp))
                PitchStepperButton("+", enabled = value < max) {
                    onWrite(snapToStep(value + step, min, max, step))
                }
            }
            if (disabled) {
                Spacer(Modifier.width(6.dp))
                Text("不生效", fontSize = 10.sp, color = GlassPalette.Ink3.copy(alpha = .75f))
            }
        }
        Spacer(Modifier.height(2.dp))
        Box(Modifier.graphicsLayer { alpha = contentAlpha }) {
            HtmlRange(
                value = value,
                min = min,
                max = max,
                onDragState = { drag = if (it) 1f else 0f },
                onWrite = { if (!disabled) onWrite(snapToStep(it, min, max, step)) },
            )
        }
        if (disabled && disabledReason != null) {
            Text(
                text = disabledReason,
                fontSize = 11.sp,
                color = GlassPalette.Ink3.copy(alpha = .85f),
                modifier = Modifier.padding(top = 1.dp),
            )
        }
    }
}

@Composable
private fun PitchStepperButton(symbol: String, enabled: Boolean, onClick: () -> Unit) {
    val shape = androidx.compose.foundation.shape.CircleShape
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(shape)
            .background(GlassPalette.wellBackground())
            .border(.8.dp, GlassPalette.wellBorder(), shape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = symbol,
            fontSize = 13.sp,
            color = if (enabled) GlassPalette.Ink else GlassPalette.Ink3,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            fontWeight = androidx.compose.ui.text.font.FontWeight(700),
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
    val grooveBg = GlassPalette.wellBackground()
    val grooveBorder = GlassPalette.wellBorder()
    val thumbScale by animateFloatAsState(
        targetValue = if (dragging) 1.18f else 1f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(
            200, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.6f, .5f, 1f),
        ),
        label = "range-thumb-scale",
    )
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(32.dp)
            .onSizeChanged { widthPx = it.width }
            .pointerInput(min, max, widthPx) {
                fun writeAt(x: Float) {
                    if (widthPx <= 0) return
                    val pad = 10.dp.toPx()
                    val usable = (widthPx - pad * 2f).coerceAtLeast(1f)
                    val pct = ((x - pad) / usable).coerceIn(0f, 1f)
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
        val pad = 10.dp.toPx()
        val trackLen = (size.width - pad * 2f).coerceAtLeast(1f)
        val pct = ((value - min) / (max - min)).coerceIn(0f, 1f)
        val y = size.height / 2f
        val thumbX = pad + trackLen * pct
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
            size = androidx.compose.ui.geometry.Size(trackLen, trackH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(trackH / 2f),
        )
        drawRoundRect(
            color = grooveBorder,
            topLeft = Offset(pad, y - trackH / 2f),
            size = androidx.compose.ui.geometry.Size(trackLen, trackH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(trackH / 2f),
            style = Stroke(.7.dp.toPx()),
        )

        val bipolar = min < 0f && max > 0f
        val zeroX = if (bipolar) pad + trackLen * (-min / (max - min)) else pad
        val fillLeft = minOf(zeroX, thumbX)
        val fillW = kotlin.math.abs(thumbX - zeroX)
        if (fillW > 1f) {
            drawRoundRect(
                brush = androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(accent.copy(alpha = .76f), accent)),
                topLeft = Offset(fillLeft, y - trackH / 2f),
                size = androidx.compose.ui.geometry.Size(fillW, trackH),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(trackH / 2f),
            )
        }
        if (bipolar) {
            drawLine(
                GlassPalette.Ink3.copy(alpha = .72f),
                Offset(zeroX, y - trackH * 1.35f),
                Offset(zeroX, y - trackH * .55f),
                1.4.dp.toPx(),
                cap = androidx.compose.ui.graphics.StrokeCap.Round,
            )
        }

        val thumbRadius = 10.dp.toPx() * thumbScale
        drawCircle(Color.Black.copy(alpha = .14f), radius = thumbRadius + 1.dp.toPx(), center = Offset(thumbX, y + 1.dp.toPx()))
        drawCircle(GlassPalette.sliderThumb(), radius = thumbRadius, center = Offset(thumbX, y))
        drawCircle(if (dragging) accent else grooveBorder, radius = thumbRadius, center = Offset(thumbX, y), style = Stroke(1.1.dp.toPx()))
        drawCircle(accent, radius = thumbRadius * .28f, center = Offset(thumbX, y))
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
            // 外层 44dp 命中区 + 8dp 内边距 = 28dp 可见圆钮；配合外层 4dp 间距，
            // 与左上角 12dp/高28dp 的「使用中」徽标达成 0dp 级水平对称。
            .size(44.dp)
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(8.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(androidx.compose.foundation.shape.CircleShape)
            .background(Color.Black.copy(alpha = .42f))
            .border(.8.dp, rimColor, androidx.compose.foundation.shape.CircleShape),
    ) {
        val stroke = Stroke(1.55.dp.toPx())
        val w = size.width
        val h = size.height
        val c = Color.White
        drawRoundRect(c, topLeft = Offset(w * .20f, h * .32f),
            size = androidx.compose.ui.geometry.Size(w * .60f, h * .42f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()), style = stroke)
        drawLine(c, Offset(w * .37f, h * .32f), Offset(w * .45f, h * .21f), stroke.width)
        drawLine(c, Offset(w * .45f, h * .21f), Offset(w * .60f, h * .21f), stroke.width)
        drawCircle(c, radius = w * .12f, center = Offset(w * .50f, h * .53f), style = stroke)
    }
}

/** HTML range 的 step 语义：UI 和真正写入的引擎参数必须是同一个离散值。 */
private fun snapToStep(value: Float, min: Float, max: Float, step: Float): Float =
    (min + kotlin.math.round((value - min) / step) * step).coerceIn(min, max)

/** 配合对称 sidePad，滚动到 scrollOffset = 0 即可让首/中/末任意卡片严格水平居中。 */
private suspend fun LazyListState.animateScrollToItemCentered(index: Int) {
    animateScrollToItem(index, 0)
}

private suspend fun LazyListState.scrollToItemCentered(index: Int) {
    scrollToItem(index, 0)
}

/** HTML `.av.fill`：优先真实角色头像，缺失时绘制带声波同心环的高级渐变封面。 */
@Composable
internal fun ModelCardArt(
    role: RoleInfo,
    active: Boolean,
    avatarRevision: Long,
    glyphSize: androidx.compose.ui.unit.TextUnit = 40.sp,
    glyphBottomPadding: androidx.compose.ui.unit.Dp = 22.dp,
) {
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
        val baseEnd = GlassPalette.posterArtBaseEnd()
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.fillMaxSize().background(
                    androidx.compose.ui.graphics.Brush.linearGradient(
                        listOf(color.copy(alpha = .66f), baseEnd),
                        start = Offset(0f, 0f),
                        end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
                    ),
                ),
            )
            // 极淡声波同心环水印，增强无图封面的声学层次感
            Canvas(Modifier.fillMaxSize()) {
                val c = Offset(size.width * .5f, if (glyphBottomPadding > 0.dp) size.height * .44f else size.height * .5f)
                drawCircle(Color.White.copy(alpha = .08f), radius = size.minDimension * .34f, center = c, style = Stroke(1.dp.toPx()))
                drawCircle(Color.White.copy(alpha = .05f), radius = size.minDimension * .52f, center = c, style = Stroke(1.dp.toPx()))
            }
            Text(
                role.name.take(1).ifBlank { "01" },
                fontSize = glyphSize,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                fontWeight = androidx.compose.ui.text.font.FontWeight(700),
                color = Color.White.copy(alpha = 0.92f),
                modifier = Modifier.padding(bottom = glyphBottomPadding),
            )
        }
    }
}

/** Intentionally empty: cover art is now generated gradient + wordmark only. */
@Composable
private fun ModelFallbackFlame(color: Color, reduceMotion: Boolean) = Unit
