package com.rvc.app
import com.rvc.app.nativeengine.NativeBaseModels
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.overlay.OverlayDialog

private const val PREF_GITHUB_CATALOG = "model_hub_github_catalog_url"

/**
 * 【v0.4.21a / 磨砂玻璃 UI】设置页 —— 原型第 5 页复刻，真实数据。
 *
 * 真实数据源：
 *   latencyMs（真实测量延迟，prefs latency_measured_ms）
 *   soc / rootType / appVersion
 *   块长 0.64s + 步进 0.54s（引擎常量，见 AppAudioPreview / onnx_role）
 *   材质四选一 + 深浅色（frost 已实现；eng/clay 下一轮，占位可选）
 */
@Composable
fun GlassSettingsScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    onOpenDebug: () -> Unit = {},
    onGoBus: () -> Unit = {},
    onGoVmic: () -> Unit = {},
    vm: RvcViewModel = viewModel(),
) {
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val latencyMs by vm.latencyMs.collectAsStateWithLifecycle()
    val soc by vm.soc.collectAsStateWithLifecycle()
    val rootType by vm.rootType.collectAsStateWithLifecycle()
    val lastBlockMs by vm.inferenceBlockMs.collectAsStateWithLifecycle()
    val themeMode by vm.glassThemeMode.collectAsStateWithLifecycle()
    val skin by vm.glassSkin.collectAsStateWithLifecycle()
    val motionOff by vm.glassReduceMotion.collectAsStateWithLifecycle()
    val audioErr by vm.audioErrCount.collectAsStateWithLifecycle()
    val audioErrLast by vm.audioErrLast.collectAsStateWithLifecycle()
    val nativeTier by vm.nativeTierSetting.collectAsStateWithLifecycle()
    val nativeF0Backend by vm.f0BackendSetting.collectAsStateWithLifecycle()
    val spliceMode by vm.spliceModeSetting.collectAsStateWithLifecycle()
    val nativePerf by vm.nativePerf.collectAsStateWithLifecycle()
    val qnnStatus by vm.qnnStatus.collectAsStateWithLifecycle()
    val qnnProgress by vm.qnnProgress.collectAsStateWithLifecycle()
    val qnnBusy by vm.qnnBusy.collectAsStateWithLifecycle()
    val qnnEnabled by vm.qnnEnabledSetting.collectAsStateWithLifecycle()
    val qnnConsent by vm.qnnConsentAccepted.collectAsStateWithLifecycle()
    val baseModelStatus by vm.baseModelStatus.collectAsStateWithLifecycle()
    val downloading by vm.downloading.collectAsStateWithLifecycle()
    val downloadProgress by vm.downloadProgress.collectAsStateWithLifecycle()
    val downloadState by vm.downloadState.collectAsStateWithLifecycle()
    val importResult by vm.importResult.collectAsStateWithLifecycle()
    var importingBaseModelKind by remember { mutableStateOf(NativeBaseModels.Kind.HUBERT) }
    val baseModelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importBaseModel(uri, importingBaseModelKind)
    }
    var showQnnLicense by remember { mutableStateOf(false) }
    var showOpenSourceNotices by remember { mutableStateOf(false) }
    val settingsContext = androidx.compose.ui.platform.LocalContext.current
    val themeStore = remember(settingsContext) { com.rvc.app.theme.CustomThemeStore(settingsContext) }
    var developerSourceOpen by remember { mutableStateOf(false) }
    var developerGithubCatalog by remember {
        mutableStateOf(AppPrefs.of(settingsContext, PrefStore.MAIN)
            .getString(PREF_GITHUB_CATALOG, ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL)
            ?: ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL)
    }
    var customBackground by remember { mutableStateOf(themeStore.image() != null) }
    var islandEnabled by remember { mutableStateOf(com.rvc.app.island.IslandOverlayService.isEnabled(settingsContext)) }
    var islandTriggerMode by remember { mutableStateOf(com.rvc.app.island.IslandOverlayService.triggerMode(settingsContext)) }
    var volumeArbiterEnabled by remember { mutableStateOf(com.rvc.app.hotkey.VolumeKeyTransportController.isEnabled(settingsContext)) }
    var volumeExpandKey by remember { mutableStateOf(com.rvc.app.hotkey.VolumeKeyTransportController.expandKey(settingsContext)) }
    val volumeArbiterStatus by com.rvc.app.hotkey.VolumeKeyTransportController.status.collectAsState()
    var enableIslandAfterPermission by remember { mutableStateOf(false) }
    val islandPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val granted = android.provider.Settings.canDrawOverlays(settingsContext)
        val wanted = granted && enableIslandAfterPermission
        enableIslandAfterPermission = false
        islandEnabled = com.rvc.app.island.IslandOverlayService.setEnabled(settingsContext, wanted) && wanted
    }
    val photoImportScope = rememberCoroutineScope()
    val overlayAlpha by com.rvc.app.theme.CustomThemeStore.overlayAlpha.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, settingsContext) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) {
            volumeArbiterEnabled = com.rvc.app.hotkey.VolumeKeyTransportController.isEnabled(settingsContext)
            volumeExpandKey = com.rvc.app.hotkey.VolumeKeyTransportController.expandKey(settingsContext)
            // 物理音量键仅由 Root/Shizuku 路线提供，不触发无障碍服务刷新。
            islandEnabled = com.rvc.app.island.IslandOverlayService.isEnabled(settingsContext)
            islandTriggerMode = com.rvc.app.island.IslandOverlayService.triggerMode(settingsContext)
        } }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { settingsContext.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            photoImportScope.launch(kotlinx.coroutines.Dispatchers.IO) { themeStore.import(uri) }
        }
    }
    var advancedEngineOpen by remember { mutableStateOf(false) }
    var taps by remember { mutableIntStateOf(0) }
    // 【A3】无 journal 的孤立共享件备份：为空时整块不渲染，正常用户 0 视觉噪音。
    val retainedSummary by vm.retainedSharedSummary.collectAsStateWithLifecycle()
    var confirmPurge by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.refreshBaseModelStatus() }
    LaunchedEffect(halActive, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            vm.refreshQnnStatus()
            vm.refreshNativePerf()
            while (halActive) {
                kotlinx.coroutines.delay(1000)
                vm.refreshNativePerf()
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = SettingsGeometry.PAGE_SIDE_PADDING_DP.dp),
        verticalArrangement = Arrangement.spacedBy(SettingsGeometry.SECTION_SPACING_DP.dp),
    ) {
        // 【第一波 2】四页共用页头 + 通道状态胶囊（如实投影，点按打开通道抽屉）。
        GlassEntrance(0) {
            WhalePageHeader(title = "设置") { GlobalChannelPill(vm, onClick = onGoVmic) }
        }

        // 【第二波 4a】分组按使用频率重排：外观 → 悬浮与快捷 → 引擎与资源 → 权限与设备 → 诊断 → 关于（开发者选项在最后）。
        // 每组统一「分组标题 + 卡片 + 行内细分隔线」，不再一段卡片一段裸控件；露给用户的内部代号已清理。

        // ===== 1. 外观 =====
        GlassEntrance(1) { Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
            SectionLabel2("外观")
            Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.SECTION_SPACING_DP.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SkinCard("eng", "工程", "细线 · 等宽数字", skin, vm::setGlassSkin)
                    SkinCard("frost", "液态玻璃", "高透 · 轻量高光", skin, vm::setGlassSkin)
                    SkinCard("clay", "哑光", "低绘制 · 轻量", skin, vm::setGlassSkin)
                }
                Column(
                    modifier = Modifier.fillMaxWidth().glassMaterialCard().padding(SettingsGeometry.CARD_PADDING_DP.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsSubLabel("深浅模式")
                    HtmlSegmentedTheme(themeMode = themeMode, reduceMotion = motionOff) { mode ->
                        vm.setGlassThemeMode(mode)
                    }
                    SettingsSubLabel("强调色")
                    Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        (0 until SettingsGeometry.ACCENT_SWATCH_COUNT).forEach { index ->
                            val color = if (index < 5) GlassPalette.accentForRole(index) else GlassPalette.ThemeSwatchRose
                            // 阶段 2-3：色块视觉仍 30dp，外层 48dp 触控区 + 读屏名称；写入的仍是真实 ARGB。
                            androidx.compose.foundation.layout.Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
                                    .semantics { contentDescription = SettingsGeometry.accentSwatchLabel(index) }
                                    .clickable(onClickLabel = "设为强调色", role = Role.Button) {
                                        themeStore.setAccent(androidx.compose.ui.graphics.Color(color.value).let { c ->
                                            android.graphics.Color.argb(
                                                (c.alpha * 255f + 0.5f).toInt().coerceIn(0, 255),
                                                (c.red * 255f + 0.5f).toInt().coerceIn(0, 255),
                                                (c.green * 255f + 0.5f).toInt().coerceIn(0, 255),
                                                (c.blue * 255f + 0.5f).toInt().coerceIn(0, 255),
                                            )
                                        })
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                androidx.compose.foundation.layout.Box(
                                    Modifier.fillMaxWidth().height(SettingsGeometry.ACCENT_SWATCH_VISUAL_DP.dp).clip(GlassPalette.PillShape).background(color),
                                )
                            }
                        }
                    }
                    SettingsSubLabel("自定义照片背景")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlassActionButton("选择照片", onClick = { photoPicker.launch(arrayOf("image/*")) }, modifier = Modifier.weight(1f))
                        GlassActionButton("恢复纯色背景", onClick = { themeStore.clear(); customBackground = false }, modifier = Modifier.weight(1f))
                    }
                    Text("蒙层压暗 ${(overlayAlpha*100).toInt()}%", fontSize=12.sp, color=GlassPalette.Ink2)
                    com.rvc.app.theme.PhotoThemeSlider(value=overlayAlpha, valueRange=0f..1f, onValueChange=themeStore::setOverlay)
                    Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
                    SettingsSwitchRow(
                        title = "减弱动效",
                        subtitle = "关闭大部分动画与过渡效果",
                        checked = motionOff,
                        onCheckedChange = { vm.setGlassReduceMotion(it) },
                        last = true,
                    )
                }
            }
        } }

        // ===== 2. 悬浮与快捷（灵动岛 / 音量键） =====
        GlassEntrance(2) { Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
            SectionLabel2("悬浮与快捷")
            Column(
                modifier = Modifier.fillMaxWidth().glassMaterialCard().padding(start = SettingsGeometry.CARD_PADDING_DP.dp, end = SettingsGeometry.CARD_PADDING_DP.dp, bottom = SettingsGeometry.CARD_PADDING_DP.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SettingsSwitchRow(title="灵动岛悬浮工作台", subtitle="悬浮窗授权后常驻显示，退出重进自动恢复", checked=islandEnabled, onCheckedChange={ enabled ->
                    if (!enabled) {
                        enableIslandAfterPermission = false
                        com.rvc.app.island.IslandOverlayService.setEnabled(settingsContext, false)
                        islandEnabled = false
                    } else if (android.provider.Settings.canDrawOverlays(settingsContext)) {
                        islandEnabled = com.rvc.app.island.IslandOverlayService.setEnabled(settingsContext, true)
                    } else {
                        islandEnabled = false
                        enableIslandAfterPermission = true
                        val intent = android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:${settingsContext.packageName}"))
                        islandPermissionLauncher.launch(intent)
                    }
                })
                val rootRouteAvailable = rootType !in setOf("none", "检测中", "检测失败", "无", "")
                val volumeKeyModeAllowed = rootRouteAvailable || volumeArbiterEnabled
                LaunchedEffect(volumeKeyModeAllowed, islandTriggerMode) {
                    val effective = com.rvc.app.island.IslandTriggerPolicy.effectiveModeForChannel(islandTriggerMode, volumeKeyModeAllowed)
                    if (effective != islandTriggerMode) {
                        islandTriggerMode = effective
                        com.rvc.app.island.IslandOverlayService.setTriggerMode(settingsContext, effective)
                    }
                }
                SettingsSwitchRow(
                    title = "物理音量键盲操",
                    subtitle = volumeArbiterStatus,
                    checked = volumeArbiterEnabled,
                    onCheckedChange = { enabled ->
                        if (enabled) vm.refreshGuard()
                        volumeArbiterEnabled = enabled
                        com.rvc.app.hotkey.VolumeKeyTransportController.enable(settingsContext, enabled)
                    },
                )
                if (volumeKeyModeAllowed) {
                    SettingsSubLabel("灵动岛触发模式")
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        M3EngineChoice(com.rvc.app.island.IslandTriggerMode.TOUCH_ONLY.storageValue, "仅手点", "触摸展开", islandTriggerMode.storageValue, { value ->
                            islandTriggerMode = com.rvc.app.island.IslandTriggerMode.fromStorage(value)
                            com.rvc.app.island.IslandOverlayService.setTriggerMode(settingsContext, islandTriggerMode)
                        }, Modifier.weight(1f))
                        M3EngineChoice(com.rvc.app.island.IslandTriggerMode.VOLUME_KEY_ONLY.storageValue, "仅音量键", "隐身盲操", islandTriggerMode.storageValue, { value ->
                            islandTriggerMode = com.rvc.app.island.IslandTriggerMode.fromStorage(value)
                            com.rvc.app.island.IslandOverlayService.setTriggerMode(settingsContext, islandTriggerMode)
                        }, Modifier.weight(1f))
                        M3EngineChoice(com.rvc.app.island.IslandTriggerMode.HYBRID.storageValue, "混合", "手点+音量键", islandTriggerMode.storageValue, { value ->
                            islandTriggerMode = com.rvc.app.island.IslandTriggerMode.fromStorage(value)
                            com.rvc.app.island.IslandOverlayService.setTriggerMode(settingsContext, islandTriggerMode)
                        }, Modifier.weight(1f))
                    }
                    SettingsSubLabel("长按 / 双击唤出悬浮窗的按键（单击正常调音量）")
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        M3EngineChoice(
                            com.rvc.app.hotkey.VolumeKeyStateMachine.Key.VOLUME_UP.storageValue,
                            "音量上键（默认）",
                            "长按/双击下键保命原声",
                            volumeExpandKey.storageValue,
                            { value ->
                                val picked = com.rvc.app.hotkey.VolumeKeyStateMachine.Key.fromStorage(value)
                                volumeExpandKey = picked
                                com.rvc.app.hotkey.VolumeKeyTransportController.setExpandKey(settingsContext, picked)
                            },
                            Modifier.weight(1f),
                        )
                        M3EngineChoice(
                            com.rvc.app.hotkey.VolumeKeyStateMachine.Key.VOLUME_DOWN.storageValue,
                            "音量下键",
                            "兼容旧版手感",
                            volumeExpandKey.storageValue,
                            { value ->
                                val picked = com.rvc.app.hotkey.VolumeKeyStateMachine.Key.fromStorage(value)
                                volumeExpandKey = picked
                                com.rvc.app.hotkey.VolumeKeyTransportController.setExpandKey(settingsContext, picked)
                            },
                            Modifier.weight(1f),
                        )
                    }
                } else {
                    Text("未开启物理音量键盲操时，悬浮胶囊默认保持「手点展开」并停靠在状态栏下方安全区。", fontSize=11.5.sp, color=GlassPalette.Ink3)
                }
                val activeChannel = com.rvc.app.hotkey.VolumeKeyTransportController.arbiter.activeChannel()
                val rootRouteStatus = when (activeChannel) {
                    com.rvc.app.hotkey.VolumeKeyTransportArbiter.Channel.ROOT -> "Root 通道"
                    com.rvc.app.hotkey.VolumeKeyTransportArbiter.Channel.SHIZUKU -> "Shizuku 免 Root（长按 + 双击自动回滚）"
                    null -> "未激活"
                    else -> "未激活"
                }
                Text("当前按键通道：$rootRouteStatus", fontSize=11.sp, color=if (activeChannel != null) GlassPalette.Ok else GlassPalette.Ink3)
                Text("免 Root 说明：通过 Shizuku 自动授权系统长按音量键 + 音量双击自动回滚，无需无障碍服务，绝不读取屏幕内容。", fontSize=11.sp, color=GlassPalette.Ink3)
            }
        } }

        // ===== 3. 引擎与资源 =====
        GlassEntrance(3) {
            Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
                SectionLabel2("引擎与资源")
                Column(
                modifier = Modifier.fillMaxWidth().glassMaterialCard().padding(SettingsGeometry.CARD_PADDING_DP.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("处理档位", fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(600))
                val environmentReady = baseModelStatus.hubertReady && baseModelStatus.rmvpeReady
                Text(if (environmentReady) "运行环境已就绪 · HuBERT / RMVPE 可用" else "运行环境未完整就绪 · 建议先下载必备资源",
                    fontSize = 12.sp, color = if (environmentReady) GlassPalette.Ok else GlassPalette.Warn,
                    fontWeight = FontWeight(600))
                GlassSmallActionButton(
                    if (downloading) "资源准备中…" else "一键下载全部必备资源",
                    onClick = { if (!downloading) vm.downloadAllRequiredBaseModels() },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    M3EngineChoice("standard", "标准", "300ms", nativeTier, vm::setNativeTier, Modifier.weight(1f))
                    M3EngineChoice("power_save", "省电", "500ms", nativeTier, vm::setNativeTier, Modifier.weight(1f))
                    M3EngineChoice("advanced", "高级", "250ms", nativeTier, vm::setNativeTier, Modifier.weight(1f))
                }
                NativeBaseModelRow(
                    kind = NativeBaseModels.Kind.HUBERT,
                    ready = baseModelStatus.hubertReady,
                    downloading = downloading,
                    onDownload = { vm.downloadBaseModel(NativeBaseModels.Kind.HUBERT) },
                    onImport = { importingBaseModelKind = NativeBaseModels.Kind.HUBERT; baseModelPicker.launch(arrayOf("*/*")) },
                )
                NativeBaseModelRow(
                    kind = NativeBaseModels.Kind.RMVPE,
                    ready = baseModelStatus.rmvpeReady,
                    downloading = downloading,
                    onDownload = { vm.downloadBaseModel(NativeBaseModels.Kind.RMVPE) },
                    onImport = { importingBaseModelKind = NativeBaseModels.Kind.RMVPE; baseModelPicker.launch(arrayOf("*/*")) },
                )
                if (downloading) {
                    LinearProgressIndicator(progress = downloadProgress / 100f, modifier = Modifier.fillMaxWidth())
                    Text(downloadState ?: "正在处理…", fontSize = 11.sp, color = GlassPalette.Ink3)
                }
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
                        .clip(GlassPalette.PillShape)
                        .semantics { stateDescription = SettingsGeometry.expandState(advancedEngineOpen) }
                        .clickable(onClickLabel = SettingsGeometry.expandAction(advancedEngineOpen, "高级引擎与加速"), role = Role.Button) { advancedEngineOpen = !advancedEngineOpen }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(if (advancedEngineOpen) "⌄ 高级引擎与加速" else "› 高级引擎与加速", fontSize = 13.sp, color = GlassPalette.Primary, fontWeight = FontWeight(600))
                    Spacer(Modifier.weight(1f))
                    Text("F0 · 拼接 · FCPE · QNN", fontSize = 10.5.sp, color = GlassPalette.Ink3)
                }
                AnimatedVisibility(
                    visible = advancedEngineOpen,
                    enter = if (motionOff) fadeIn(snap()) else expandVertically() + fadeIn(),
                    exit = if (motionOff) fadeOut(snap()) else shrinkVertically() + fadeOut(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("F0 算法", fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(600))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    M3EngineChoice("rmvpe", "RMVPE", "默认", nativeF0Backend, vm::setF0Backend, Modifier.weight(1f))
                    M3EngineChoice("fcpe", "FCPE", "可选", nativeF0Backend, vm::setF0Backend, Modifier.weight(1f))
                }
                Text("拼接模式", fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(600))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    M3EngineChoice("FIXED_FADE", "固定淡化", "默认 · 50ms", spliceMode, vm::setSpliceMode, Modifier.weight(1f))
                    M3EngineChoice("SOLA", "SOLA2", "可选", spliceMode, vm::setSpliceMode, Modifier.weight(1f))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("原生引擎状态", fontSize = 13.sp, color = GlassPalette.Ink2)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        nativePerf ?: if (halActive) "正在读取性能统计…" else "未运行",
                        fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                        color = if (nativePerf != null) GlassPalette.Ok else GlassPalette.Ink3,
                    )
                }
                    NativeBaseModelRow(
                        kind = NativeBaseModels.Kind.FCPE,
                        ready = baseModelStatus.fcpeReady,
                        downloading = downloading,
                        onDownload = { vm.downloadBaseModel(NativeBaseModels.Kind.FCPE) },
                        onImport = { importingBaseModelKind = NativeBaseModels.Kind.FCPE; baseModelPicker.launch(arrayOf("*/*")) },
                    )
                    NativeBaseModelRow(
                        kind = NativeBaseModels.Kind.SILERO_VAD,
                        ready = baseModelStatus.vadReady,
                        downloading = downloading,
                        onDownload = { vm.downloadBaseModel(NativeBaseModels.Kind.SILERO_VAD) },
                        onImport = { importingBaseModelKind = NativeBaseModels.Kind.SILERO_VAD; baseModelPicker.launch(arrayOf("*/*")) },
                    )
                    val importMessage = importResult
                    if (!downloading && !importMessage.isNullOrBlank()) {
                        Text(importMessage, fontSize = 11.sp, color = GlassPalette.Ink3)
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
                    Text("QNN NPU 组件", fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(600))
                    Text(qnnStatus, fontSize = 11.5.sp, color = GlassPalette.Ink3)
                    if (qnnBusy) {
                    LinearProgressIndicator(
                        progress = qnnProgress / 100f,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("$qnnProgress%", fontSize = 11.sp, color = GlassPalette.Ink3)
                }
                SettingsSwitchRow(
                    title = "启用 QNN 后端",
                    subtitle = if (qnnEnabled) "启动时使用 NPU；不可用时引擎回退 ORT" else "默认关闭 · 需要先同意许可并下载组件",
                    checked = qnnEnabled,
                    onCheckedChange = { vm.setQnnEnabled(it) },
                    last = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassSmallActionButton(if (qnnBusy) "下载中…" else if (qnnConsent) "下载 / 更新 QNN 组件" else "阅读许可并下载",
                        onClick={ if (!qnnBusy) { if (qnnConsent) vm.acceptQnnLicenseAndDownload() else showQnnLicense = true } }, modifier=Modifier.weight(1f))
                    GlassSmallActionButton("删除组件", onClick={ if (!qnnBusy) vm.deleteQnnComponents() }, modifier=Modifier.weight(1f))
                }
                Text("QNN 仅在用户同意后从官方源按需下载；APK 不内置高通专有库。除 V75 外尚未真机验证。", fontSize = 10.5.sp, color = GlassPalette.Ink3)
                    }
                }
            }
        }
        }

        GlassEntrance(3) { Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.SECTION_SPACING_DP.dp)) {
            var advancedOpen by remember { mutableStateOf(false) }
            val expActiveCount = 0
            val activeF0Label = nativeF0Backend.uppercase()
            val summaryText = "F0 $activeF0Label · $nativeTier"
            val chevronRot by animateFloatAsState(
                targetValue = if (advancedOpen) 180f else 0f,
                animationSpec = GlassMotion.snappy(motionOff),
                label = "advanced-chevron",
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .glassMaterialCard()
                    .padding(horizontal = SettingsGeometry.CARD_PADDING_DP.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
                        .semantics { stateDescription = SettingsGeometry.expandState(advancedOpen) }
                        .clickable(onClickLabel = SettingsGeometry.expandAction(advancedOpen, "引擎与实验调优"), role = Role.Button) { advancedOpen = !advancedOpen }
                        .padding(vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingsChipIcon(active = advancedOpen || expActiveCount > 0)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "引擎与实验调优",
                            fontSize = 15.sp,
                            color = GlassPalette.Ink,
                            fontWeight = FontWeight(600),
                        )
                        Text(
                            text = summaryText,
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = GlassPalette.Ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (expActiveCount > 0) {
                        Text(
                            text = "已开 $expActiveCount 项",
                            fontSize = 10.5.sp,
                            color = GlassPalette.Primary,
                            fontWeight = FontWeight(600),
                            modifier = Modifier
                                .clip(GlassPalette.PillShape)
                                .background(GlassPalette.primarySoft())
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Canvas(
                        Modifier
                            .size(12.dp)
                            .graphicsLayer { rotationZ = chevronRot },
                    ) {
                        val p = Path().apply {
                            moveTo(size.width * .18f, size.height * .34f)
                            lineTo(size.width * .50f, size.height * .68f)
                            lineTo(size.width * .82f, size.height * .34f)
                        }
                        drawPath(
                            p,
                            GlassPalette.Ink3,
                            style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                }

                AnimatedVisibility(
                    visible = advancedOpen,
                    enter = if (motionOff) fadeIn(snap()) else expandVertically(tween(260)) + fadeIn(tween(220)),
                    exit = if (motionOff) fadeOut(snap()) else shrinkVertically(tween(220)) + fadeOut(tween(160)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 14.dp),
                    ) {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))

                        Text(
                            text = "原生 48 kHz 流式管线：三线程实时链路为默认，旧的实验路径均已退役。",
                            fontSize = 12.sp,
                            color = GlassPalette.Ink3,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    }
                }
            }
        } }

        if (showQnnLicense) {
            val context = androidx.compose.ui.platform.LocalContext.current
            OverlayDialog(
                show = true,
                title = "高通 AI Stack 许可",
                summary = "下载前请阅读高通许可。只有点“同意并下载”后，才会记录同意并开始从官方 Maven 源下载已校验的 QNN 组件。",
                onDismissRequest = { showQnnLicense = false },
            ) {
                Text(
                    "打开高通许可 PDF",
                    modifier = Modifier.fillMaxWidth()
                        .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
                        .clickable(onClickLabel = "在浏览器中打开许可", role = Role.Button) {
                        runCatching {
                            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(com.rvc.app.nativeengine.QnnPack.LICENSE_URL)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }.padding(vertical = 8.dp),
                    fontSize = 13.sp,
                    color = GlassPalette.Primary,
                )
                GlassActionButton("不同意", onClick = { showQnnLicense = false })
                Spacer(Modifier.height(6.dp))
                GlassActionButton("同意并下载", primary=true, onClick = { showQnnLicense = false; vm.acceptQnnLicenseAndDownload() })
            }
        }

        // ===== 4. 权限与设备 =====
        GlassEntrance(4) { Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
            SectionLabel2("权限与设备")
            Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.SECTION_SPACING_DP.dp)) {
                var asyncSoc by remember { mutableStateOf(soc.orEmpty()) }
                LaunchedEffect(soc) {
                    val knownSoc = soc
                    if (!knownSoc.isNullOrBlank()) {
                        asyncSoc = knownSoc
                    } else {
                        asyncSoc = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            runCatching { RoleManager.effectiveSoc() }.getOrDefault("")
                        }
                    }
                }
                val resolvedSoc = asyncSoc.ifBlank { "检测中…" }
                val socDisplay = if (resolvedSoc.equals("sm8750", true)) "骁龙 8 Elite" else resolvedSoc
                val socCode = if (resolvedSoc.equals("sm8750", true)) "sm8750" else null
                val rootOk = rootType.isNotBlank() && !rootType.equals("none", ignoreCase = true) && rootType != "无"
                // 【v236 / A5】音频边界错误 —— **只在真的出错时出现**。
                val audioErrN = audioErr ?: 0

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .glassMaterialCard()
                        .padding(horizontal = SettingsGeometry.CARD_PADDING_DP.dp),
                ) {
                    DeviceSpecRow(
                        label = "处理器",
                        value = socDisplay,
                        badge = socCode,
                        last = false,
                    )
                    DeviceSpecRow(
                        label = "Root 权限",
                        value = rootType,
                        statusOk = rootOk,
                        last = audioErrN <= 0,
                    )
                    if (audioErrN > 0) {
                        GlassInfoRow(
                            label = "音频异常",
                            value = "本次 $audioErrN 块（$audioErrLast）",
                            last = true,
                        )
                    }
                }

                // ===== 4.1 【A3】异常残留备份（按需显隐：没有残留时完全不渲染） =====
                if (retainedSummary.names.isNotEmpty()) {
                    val retainedMb = retainedSummary.totalBytes / (1024 * 1024)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .glassMaterialCard()
                            .padding(horizontal = SettingsGeometry.CARD_PADDING_DP.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
                                .clickable(onClickLabel = "清理残留备份", role = Role.Button) { confirmPurge = true }
                                .padding(vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    "异常残留备份",
                                    fontSize = 14.sp,
                                    color = GlassPalette.Ink,
                                    fontWeight = FontWeight(500),
                                )
                                Text(
                                    "发现 ${retainedSummary.count} 份 · 约 $retainedMb MB · 点击清理",
                                    fontSize = 12.sp,
                                    color = GlassPalette.Ink3,
                                )
                            }
                            Text("清理", fontSize = 13.sp, color = GlassPalette.Primary, fontWeight = FontWeight(600))
                        }
                    }

                    if (confirmPurge) {
                        OverlayDialog(
                            show = true,
                            title = "清理残留备份",
                            summary = "仅删除上次异常中断遗留的孤立共享件备份，不影响当前已安装的音色与运行模型。",
                            onDismissRequest = { confirmPurge = false },
                        ) {
                            GlassActionButton("确认清理", primary=true, onClick = {
                                confirmPurge = false
                                vm.purgeRetainedSharedTransactions()
                            })
                            Spacer(Modifier.height(8.dp))
                            GlassActionButton("取消", onClick = { confirmPurge = false })
                        }
                    }
                }

                RomKeepAliveCard(settingsContext)
            }
        } }

        // ===== 5. 诊断（端到端延迟 + 性能遥测：有界、可关闭、无网络上传） =====
        GlassEntrance(4) { Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
            SectionLabel2("诊断")
            Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.SECTION_SPACING_DP.dp)) {
                // ===== 延迟分解卡（3 轨重叠时间轴） =====
                val blkSec = when (nativeTier) {
                    "power_save" -> 0.50
                    "advanced" -> 0.25
                    else -> 0.30
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .glassMaterialCard()
                        .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(top = 16.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Text(
                            latencyMs?.toIntOrNull()?.let { "%.1f".format(it / 1000f) } ?: "—",
                            fontSize = if (latencyMs == null) 22.sp else 40.sp,
                            color = if (latencyMs == null) GlassPalette.Ink3 else GlassPalette.Ink,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = (-.04).sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight(700),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("秒", fontSize = 14.sp, color = GlassPalette.Ink3)
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = if (latencyMs == null) "待实测" else "脉冲回环实测",
                            fontSize = 10.5.sp,
                            color = if (latencyMs == null) GlassPalette.Ink3 else GlassPalette.Ok,
                            fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                            modifier = Modifier
                                .clip(GlassPalette.PillShape)
                                .background(if (latencyMs == null) GlassPalette.wellBackground() else GlassPalette.okSoft())
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                    if (latencyMs == null) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "未测量 · 此格只显示端到端实测值，没有就不猜",
                            fontSize = 11.5.sp,
                            color = GlassPalette.Ink3,
                        )
                        Spacer(Modifier.height(10.dp))
                    } else Spacer(Modifier.height(12.dp))
                    LatencyTimeline(blockSec = blkSec.toFloat(), lastBlockMs = lastBlockMs, reduceMotion = motionOff)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "时间轴示意：步进叠在块长内，推理位于块末；总延迟还受系统缓冲影响",
                        fontSize = 11.sp,
                        color = GlassPalette.Ink3,
                    )
                    Spacer(Modifier.height(6.dp))
                    LatencyInfoRow("块长", "%.2f s".format(blkSec), GlassPalette.Info)
                    LatencyInfoRow("步进", "%.2f s".format((blkSec - 0.10).coerceAtLeast(0.05)), GlassPalette.Ok)
                    LatencyInfoRow(
                        "每块处理耗时",
                        if (lastBlockMs > 0) "${lastBlockMs} ms" else "—",
                        GlassPalette.Primary, last = true,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "来源：块长 / 步进取自引擎档位；每块处理耗时为本机实测；端到端为脉冲回环实测",
                        fontSize = 10.sp,
                        color = GlassPalette.Ink3,
                    )
                }
                val telemetryEnabled by vm.telemetryEnabled.collectAsStateWithLifecycle()
                var audioTelemetryLine by remember { mutableStateOf(com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.compactStatusLine()) }
                var uiTelemetryLine by remember { mutableStateOf(UiFrameTracker.shared.compactStatusLine()) }
                LaunchedEffect(telemetryEnabled) {
                    while (true) {
                        audioTelemetryLine = com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.compactStatusLine()
                        uiTelemetryLine = UiFrameTracker.shared.compactStatusLine()
                        kotlinx.coroutines.delay(1000)
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .glassMaterialCard()
                        .padding(horizontal = SettingsGeometry.CARD_PADDING_DP.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsSwitchRow(
                        title = "采集音频与界面帧遥测",
                        subtitle = "本地有界环形缓存 · 关闭即零写入 · 绝不自动上传",
                        checked = telemetryEnabled,
                        onCheckedChange = vm::setTelemetryEnabled,
                        last = true,
                    )
                    Text(
                        text = audioTelemetryLine,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = GlassPalette.Ink2,
                    )
                    Text(
                        text = uiTelemetryLine,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = GlassPalette.Ink3,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlassSmallActionButton(
                            text = "复制并分享报告",
                            onClick = {
                                val report = vm.buildTelemetryReportMarkdown()
                                val ok = RvcDiagnostics.exportTelemetryMarkdown(settingsContext, report)
                                vm.postNotice(
                                    if (ok) "遥测报告已复制到剪贴板并生成 Markdown 分享文件"
                                    else "遥测报告导出失败，请重试",
                                )
                            },
                            modifier = Modifier.weight(1f),
                        )
                        GlassSmallActionButton(
                            text = "清空采样",
                            onClick = {
                                vm.resetTelemetrySamples()
                                audioTelemetryLine = com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.compactStatusLine()
                                uiTelemetryLine = UiFrameTracker.shared.compactStatusLine()
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        } }

        // ===== 6. 关于与更新 =====
        GlassEntrance(4) { Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
            SectionLabel2("关于")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .glassMaterialCard()
                    .padding(horizontal = SettingsGeometry.CARD_PADDING_DP.dp),
            ) {
                // 应用内更新：检查 → 更新说明 → 下载（多镜像 + SHA-256）→ 系统安装器
                UpdateRow()
                // 项目入口：仓库 / 发布页（真实应用该有的“关于”链接）
                val ctx = androidx.compose.ui.platform.LocalContext.current
                GlassInfoRow("GitHub 仓库", "weijievpl/whale-vc", onClick = {
                    runCatching {
                        ctx.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://github.com/weijievpl/whale-vc"),
                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                })
                GlassInfoRow("更新日志", "Releases", onClick = {
                    runCatching {
                        ctx.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://github.com/weijievpl/whale-vc/releases"),
                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                })
                GlassInfoRow("开源许可与声明", "GPL-3.0", onClick = { showOpenSourceNotices = true })
                GlassInfoRow(
                    "版本", "${vm.core.appVersionName()} · ${BuildConfig.GIT_BUILD_METADATA}", last = true,
                    onClick = {
                        taps++
                        if (taps >= 5 && BuildConfig.DEBUG) { taps = 0; showOpenSourceNotices = false; onOpenDebug() }
                    },
                )
            }
            if (showOpenSourceNotices) {
                val noticeCtx = androidx.compose.ui.platform.LocalContext.current
                OverlayDialog(
                    show = true,
                    title = "开源许可与第三方声明",
                    summary = "鲸变 WhaleVC 应用源码及广场控制器以 GNU General Public License v3.0 (GPL-3.0-only) 发布；音色广场模型权重与训练语料分别适用其各自开源许可与署名要求。",
                    onDismissRequest = { showOpenSourceNotices = false },
                ) {
                    Text(
                        text = "核心开源依赖与资产归属：\n" +
                            "• 鲸变客户端与广场控制器：GPL-3.0-only\n" +
                            "• ONNX Runtime / Oboe / DPDFNet (MIT / Apache-2.0)\n" +
                            "• RNNoise (BSD-3-Clause)\n" +
                            "• Capsule / Haze / Miuix / Backdrop / MaterialKolor (Apache-2.0)\n" +
                            "• Shizuku (Apache-2.0) · MicMask 量化链移植 (GPL-3.0)\n" +
                            "• 广场模型权重：Apache-2.0（Nekochu）；上游语料：CSTR VCTK Corpus (CC-BY-4.0)，每张音色卡均展示署名与许可链接\n" +
                            "• 本 APK 不内置高通 QNN 等任何专有库。",
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = GlassPalette.Ink2,
                        modifier = Modifier.padding(bottom = 10.dp),
                    )
                    GlassActionButton(
                        "查看 GPL-3.0 许可证全文 (LICENSE)",
                        onClick = {
                            runCatching {
                                noticeCtx.startActivity(
                                    android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse("https://github.com/weijievpl/whale-vc/blob/main/LICENSE"),
                                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                    )
                    Spacer(Modifier.height(6.dp))
                    GlassActionButton(
                        "查看完整 THIRD_PARTY_NOTICES.md",
                        onClick = {
                            runCatching {
                                noticeCtx.startActivity(
                                    android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse("https://github.com/weijievpl/whale-vc/blob/main/THIRD_PARTY_NOTICES.md"),
                                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                    )
                    Spacer(Modifier.height(6.dp))
                    GlassActionButton("关闭", primary = true, onClick = { showOpenSourceNotices = false })
                }
            }
        } }

        // ===== 7. 开发者选项（仅供调试） =====
        GlassEntrance(4) {
            Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
                SectionLabel2("开发者选项")
                Column(
                    Modifier.fillMaxWidth().glassMaterialCard().padding(SettingsGeometry.CARD_PADDING_DP.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth()
                            .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
                            .semantics { stateDescription = SettingsGeometry.expandState(developerSourceOpen) }
                            .clickable(onClickLabel = SettingsGeometry.expandAction(developerSourceOpen, "内置模型源"), role = Role.Button) { developerSourceOpen = !developerSourceOpen },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(if (developerSourceOpen) "⌄ 内置模型源" else "› 内置模型源", color = GlassPalette.Primary, fontSize = 13.sp, fontWeight = FontWeight(600))
                        Spacer(Modifier.weight(1f))
                        Text("仅供调试", color = GlassPalette.Ink3, fontSize = 10.sp)
                    }
                    AnimatedVisibility(developerSourceOpen) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("自定义 GitHub catalog 源", color = GlassPalette.Ink, fontSize = 12.sp, fontWeight = FontWeight(600))
                            DeveloperSourceInput(developerGithubCatalog) { developerGithubCatalog = it }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GlassSmallActionButton("保存源地址", onClick = {
                                    val parsed = if (developerGithubCatalog.startsWith("https://", true)) {
                                        GitHubModelSource.fromRawCatalogUrl(developerGithubCatalog)
                                    } else GitHubModelSource.fromRepository(developerGithubCatalog)
                                    if (parsed != null) {
                                        developerGithubCatalog = parsed.catalogUrl
                                        AppPrefs.of(settingsContext, PrefStore.MAIN).edit()
                                            .putString(PREF_GITHUB_CATALOG, parsed.catalogUrl).apply()
                                        vm.postNotice("内置模型源已保存")
                                    } else vm.postNotice("源地址格式无效，请填写 owner/repo 或 HTTPS catalog 地址")
                                }, modifier = Modifier.weight(1f))
                                GlassSmallActionButton("恢复默认", onClick = {
                                    developerGithubCatalog = ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL
                                    AppPrefs.of(settingsContext, PrefStore.MAIN).edit()
                                        .putString(PREF_GITHUB_CATALOG, developerGithubCatalog).apply()
                                    vm.postNotice("已恢复官方内置模型源")
                                }, modifier = Modifier.weight(1f))
                            }
                            Text("普通用户不会看到地址、JSON 字段或目录格式；这里只用于开发调试。", color = GlassPalette.Ink3, fontSize = 10.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NativeBaseModelRow(
    kind: NativeBaseModels.Kind,
    ready: Boolean,
    downloading: Boolean,
    onDownload: () -> Unit,
    onImport: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(GlassPalette.wellBackground()).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(kind.title, fontSize = 12.sp, fontWeight = FontWeight(600), color = GlassPalette.Ink, modifier = Modifier.weight(1f))
        Text(
            if (ready) "已就绪" else "待获取",
            fontSize = 10.5.sp,
            color = if (ready) GlassPalette.Ok else GlassPalette.Warn,
            modifier = Modifier.clip(GlassPalette.PillShape).background(if (ready) GlassPalette.okSoft() else GlassPalette.warnSoft()).padding(horizontal = 7.dp, vertical = 3.dp),
        )
        if (ready) {
            GlassSmallActionButton("重导", onImport)
        } else {
            GlassSmallActionButton(if (downloading) "处理中" else "下载", onDownload)
            GlassSmallActionButton("导入", onImport)
        }
    }
}

@Composable
private fun M3EngineChoice(
    value: String,
    title: String,
    detail: String,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = value == selected
    val shape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(if (active) GlassPalette.primarySoft() else GlassPalette.wellBackground())
            .border(1.dp, if (active) GlassPalette.primaryRim() else GlassPalette.wellBorder(), shape)
            // 阶段 2-3：单选组语义（读屏报告「已选中」），最小 48dp 触控高度。
            .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
            .selectable(selected = active, role = Role.RadioButton) { onSelect(value) }
            .padding(horizontal = 8.dp, vertical = 9.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(title, fontSize = 12.sp, color = if (active) GlassPalette.Primary else GlassPalette.Ink, fontWeight = FontWeight(600))
        Text(detail, fontSize = 10.sp, color = GlassPalette.Ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun RomKeepAliveCard(context: android.content.Context, compact: Boolean = false) {
    val guide = RomAdaptationHelper.guide(android.os.Build.MANUFACTURER, android.os.Build.BRAND)
    Column(
        modifier = Modifier.fillMaxWidth().glassMaterialCard().padding(horizontal = SettingsGeometry.CARD_PADDING_DP.dp, vertical = if (compact) 10.dp else SettingsGeometry.CARD_PADDING_DP.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text("本机品牌后台保活", fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(700))
        Text(guide.family.displayName, fontSize = 11.5.sp, color = GlassPalette.Primary, fontWeight = FontWeight(600))
        guide.steps.forEachIndexed { index, step ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                Text("${index + 1}.", fontSize = 11.5.sp, color = GlassPalette.Primary, fontWeight = FontWeight(700))
                Text(step, modifier = Modifier.weight(1f), fontSize = 11.5.sp, color = GlassPalette.Ink2)
            }
        }
        GlassSmallActionButton("打开本机保活设置", onClick = {
            if (!RomAdaptationHelper.open(context)) {
                android.widget.Toast.makeText(context, "未能打开系统设置，请在应用信息中手动调整后台权限。", android.widget.Toast.LENGTH_LONG).show()
            }
        })
    }
}

@Composable
private fun DeviceSpecRow(
    label: String,
    value: String,
    badge: String? = null,
    statusOk: Boolean? = null,
    last: Boolean = false,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                fontSize = 14.5.sp,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(500),
            )
            Spacer(Modifier.weight(1f))
            if (statusOk != null) {
                Box(
                    Modifier
                        .size(6.5.dp)
                        .clip(CircleShape)
                        .background(if (statusOk) GlassPalette.Ok else GlassPalette.Ink3.copy(alpha = .5f)),
                )
                Spacer(Modifier.width(7.dp))
            }
            Text(
                text = value,
                fontSize = 13.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight(500),
                color = if (statusOk == true) GlassPalette.Ok else GlassPalette.Ink2,
            )
            if (badge != null) {
                Spacer(Modifier.width(7.dp))
                Text(
                    text = badge,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight(600),
                    color = GlassPalette.Ink3,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(GlassPalette.wellBackground())
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    last: Boolean = false,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(500))
                Text(subtitle, fontSize = 11.5.sp, color = GlassPalette.Ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(12.dp))
            GlassSwitch(on = checked, onChange = onCheckedChange)
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
    }
}

@Composable
private fun RowScope.StreamParamTile(
    label: String,
    value: String,
    hint: String,
    onClick: () -> Unit,
) {
    val tileShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Column(
        modifier = Modifier
            .weight(1f)
            .clip(tileShape)
            .glassWell(tileShape)
            .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(label, fontSize = 11.sp, color = GlassPalette.Ink3, fontWeight = FontWeight(500), maxLines = 1)
        Text(
            text = value,
            fontSize = 16.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight(700),
            color = GlassPalette.Ink,
        )
        Text(hint, fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = GlassPalette.Ink3, maxLines = 1)
    }
}

@Composable
private fun SettingsChipIcon(active: Boolean) {
    val shape = RoundedCornerShape(if (GlassPalette.skin == "eng") 8.dp else 10.dp)
    val bg = if (active) GlassPalette.primarySoft() else GlassPalette.wellBackground()
    val rim = if (active) GlassPalette.primaryRim() else GlassPalette.wellBorder()
    val tint = if (active) GlassPalette.Primary else GlassPalette.Ink2
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(shape)
            .background(bg)
            .border(.8.dp, rim, shape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(17.dp)) {
            val w = size.width
            val h = size.height
            val sw = 1.55.dp.toPx()
            val stroke = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawRoundRect(
                tint,
                topLeft = Offset(w * .24f, h * .24f),
                size = Size(w * .52f, h * .52f),
                cornerRadius = CornerRadius(w * .10f),
                style = stroke,
            )
            for (f in floatArrayOf(.36f, .64f)) {
                drawLine(tint, Offset(w * f, h * .08f), Offset(w * f, h * .24f), sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * f, h * .76f), Offset(w * f, h * .92f), sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * .08f, h * f), Offset(w * .24f, h * f), sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * .76f, h * f), Offset(w * .92f, h * f), sw, cap = StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun HtmlSegmentedTheme(
    themeMode: String,
    reduceMotion: Boolean,
    onPick: (String) -> Unit,
) {
    val modes = listOf("auto", "dark", "light")
    val labels = listOf("跟随系统", "深色", "浅色")
    val selected = modes.indexOf(themeMode).coerceAtLeast(0)
    val clay = GlassPalette.skin == "clay"
    // 三套皮肤统一圆润胶囊造型，避免切换「工程」后主题分段条突变为方角。
    val outerShape = GlassPalette.PillShape
    val thumbShape = GlassPalette.PillShape
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (clay) Modifier.shadow(
                    3.dp,
                    outerShape,
                    ambientColor = GlassPalette.ClayShadow.copy(alpha = .38f),
                    spotColor = GlassPalette.ClayShadow.copy(alpha = .52f),
                ) else Modifier,
            )
            .clip(outerShape)
            .then(if (GlassPalette.skin == "frost") Modifier.glassWell(outerShape) else Modifier.background(GlassPalette.SurfaceAlt))
            .height(46.dp)
            .padding(4.dp),
    ) {
        val segment = (maxWidth - 8.dp) / 3
        val x by animateDpAsState(
            targetValue = segment * selected,
            animationSpec = GlassMotion.snappy(reduceMotion),
            label = "theme-segment",
        )
        Box(
            modifier = Modifier
                .width(segment)
                .height(38.dp)
                .offset { androidx.compose.ui.unit.IntOffset(x.roundToPx(), 0) }
                .then(
                    if (clay) Modifier.shadow(
                        3.dp,
                        thumbShape,
                        ambientColor = GlassPalette.ClayShadow.copy(alpha = .34f),
                        spotColor = GlassPalette.ClayShadow.copy(alpha = .48f),
                    ) else if (GlassPalette.skin == "frost") Modifier else Modifier.shadow(2.dp, thumbShape),
                )
                .clip(thumbShape)
                .background(GlassPalette.selectedGlassFill())
                .border(1.2.dp, GlassPalette.selectedGlassRim(), thumbShape),
        )
        Row(Modifier.fillMaxWidth().height(38.dp), verticalAlignment = Alignment.CenterVertically) {
            labels.forEachIndexed { index, label ->
                val active = index == selected
                val segmentTextColor by animateColorAsState(
                    targetValue = if (active) GlassPalette.selectedGlassText() else GlassPalette.Ink2,
                    animationSpec = if (reduceMotion) snap() else tween(240),
                    label = "theme-segment-text-$index",
                )
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .semantics { role = Role.Tab; this.selected = active }
                        .clickable { onPick(modes[index]) },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ThemeModeGlyph(mode = modes[index], color = if (active) GlassPalette.Primary else GlassPalette.Ink3)
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = label,
                        fontSize = 13.5.sp,
                        color = segmentTextColor,
                        fontWeight = if (active) androidx.compose.ui.text.font.FontWeight(600)
                        else androidx.compose.ui.text.font.FontWeight.Normal,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun ThemeModeGlyph(mode: String, color: Color) {
    Canvas(Modifier.width(13.dp).height(13.dp)) {
        val w = size.width
        val h = size.height
        val sw = 1.4.dp.toPx()
        when (mode) {
            "light" -> {
                drawCircle(color, radius = w * .24f, center = Offset(w * .5f, h * .5f))
                for (k in 0 until 8) {
                    val rad = k * Math.PI / 4.0
                    val c = kotlin.math.cos(rad).toFloat()
                    val s = kotlin.math.sin(rad).toFloat()
                    drawLine(
                        color,
                        Offset(w * .5f + c * w * .34f, h * .5f + s * h * .34f),
                        Offset(w * .5f + c * w * .47f, h * .5f + s * h * .47f),
                        1.2.dp.toPx(),
                        cap = androidx.compose.ui.graphics.StrokeCap.Round,
                    )
                }
            }
            "dark" -> {
                drawArc(
                    color, startAngle = 40f, sweepAngle = 240f, useCenter = false,
                    topLeft = Offset(w * .14f, h * .14f),
                    size = androidx.compose.ui.geometry.Size(w * .72f, h * .72f),
                    style = Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round),
                )
            }
            else -> {
                drawCircle(color, radius = w * .38f, style = Stroke(sw))
                drawArc(
                    color, startAngle = -90f, sweepAngle = 180f, useCenter = true,
                    topLeft = Offset(w * .12f, h * .12f),
                    size = androidx.compose.ui.geometry.Size(w * .76f, h * .76f),
                )
            }
        }
    }
}

@Composable
private fun SectionLabel2(label: String) {
    Text(
        text = label,
        fontSize = 13.sp,
        color = GlassPalette.Ink2,
        fontWeight = androidx.compose.ui.text.font.FontWeight(600),
        modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 6.dp),
    )
}

/** 【第二波 4a】卡片内的小节标题（深浅模式 / 强调色 / 触发模式…）：与分组标题拉开一级，统一字号与色阶。 */
@Composable
private fun SettingsSubLabel(label: String) {
    Text(
        text = label,
        fontSize = 12.sp,
        color = GlassPalette.Ink2,
        fontWeight = androidx.compose.ui.text.font.FontWeight(600),
        modifier = Modifier.padding(top = 2.dp),
    )
}

@Composable
private fun DeveloperSourceInput(value: String, onValue: (String) -> Unit) {
    BasicTextField(
        value = value,
        onValueChange = onValue,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(11.dp))
            .background(GlassPalette.SurfaceAlt).border(1.dp, GlassPalette.LineStrong, RoundedCornerShape(11.dp))
            .padding(horizontal = 11.dp, vertical = 10.dp),
        singleLine = true,
        textStyle = androidx.compose.ui.text.TextStyle(color = GlassPalette.Ink, fontSize = 12.sp),
    )
}

/** 界面材质预设卡：工程 / 磨砂 / 哑光软质（带右上角选中勾选徽标）。 */
@Composable
private fun RowScope.SkinCard(
    id: String,
    title: String,
    sub: String,
    selected: String,
    onPick: (String) -> Unit,
) {
    val on = id == selected
    val cardRadDp = if (GlassPalette.skin == "eng") 14.dp else 22.dp
    val cardShape = RoundedCornerShape(cardRadDp)
    val interaction = remember(id) { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) .96f else 1f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(
            240, easing = androidx.compose.animation.core.CubicBezierEasing(.3f, 1.4f, .5f, 1f),
        ),
        label = "skin-card-press-$id",
    )
    val selectedRim = GlassPalette.selectedGlassRim()
    Column(
        modifier = Modifier
            .weight(1f)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .then(
                when (GlassPalette.skin) {
                    "frost" -> Modifier
                        .glassMaterialCard(cardShape, frostLevel = FrostLevel.Card)
                        .then(if (on) Modifier.glassSelected(cardShape) else Modifier)
                    "clay" -> Modifier.claySculptedSurface(
                        shape = cardShape,
                        radiusDp = cardRadDp,
                        elevation = if (on) 10.dp else 6.dp,
                        accentRim = if (on) selectedRim else null,
                    )
                    else -> Modifier.engPanelSurface(
                        shape = cardShape,
                        radiusDp = cardRadDp,
                        rimColor = if (on) selectedRim else GlassPalette.LineStrong,
                    )
                },
            )
            // 阶段 2-3：三套皮肤是单选组，读屏报告选中态。
            .selectable(selected = on, interactionSource = interaction, indication = null, role = Role.RadioButton) {
                onPick(id)
            }
            .padding(10.dp),
    ) {
        val swatchCorner = if (GlassPalette.skin == "eng") 8.dp else 11.dp
        Box(modifier = Modifier.fillMaxWidth().height(42.dp)) {
            SkinPreview(id, Modifier.fillMaxSize().clip(RoundedCornerShape(swatchCorner)), swatchCorner = swatchCorner)
            if (on) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .width(16.dp)
                        .height(16.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(GlassPalette.Primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.width(9.dp).height(9.dp)) {
                        val p = androidx.compose.ui.graphics.Path().apply {
                            moveTo(size.width * .16f, size.height * .52f)
                            lineTo(size.width * .42f, size.height * .76f)
                            lineTo(size.width * .84f, size.height * .26f)
                        }
                        drawPath(
                            p,
                            GlassPalette.skinCardCheckInk(),
                            style = Stroke(
                                1.5.dp.toPx(),
                                cap = androidx.compose.ui.graphics.StrokeCap.Round,
                                join = androidx.compose.ui.graphics.StrokeJoin.Round,
                            ),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            text = title,
            fontSize = 14.5.sp,
            color = GlassPalette.Ink,
            fontWeight = androidx.compose.ui.text.font.FontWeight(700),
            maxLines = 1,
        )
        Text(
            text = sub,
            fontSize = 11.sp,
            color = GlassPalette.Ink3,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SkinPreview(id: String, modifier: Modifier = Modifier, swatchCorner: androidx.compose.ui.unit.Dp = 11.dp) {
    val light = GlassPalette.themeMode == "light"
    val frostBg = GlassPalette.skinPreviewFrostBg()
    val clayBg = GlassPalette.skinPreviewClayBg()
    val clayCard = GlassPalette.skinPreviewClayCard()
    val clayAccent = GlassPalette.skinPreviewClayAccent()
    val engBg = GlassPalette.skinPreviewEngBg()
    Canvas(modifier) {
        when (id) {
            "frost" -> {
                drawRect(frostBg)
                drawCircle(
                    brush = androidx.compose.ui.graphics.Brush.radialGradient(
                        listOf(GlassPalette.SkinPreviewFrostMint.copy(alpha = .78f), Color.Transparent),
                        center = Offset(size.width * .18f, size.height * .25f), radius = size.width * .62f,
                    ),
                    radius = size.width * .62f, center = Offset(size.width * .18f, size.height * .25f),
                )
                drawCircle(
                    brush = androidx.compose.ui.graphics.Brush.radialGradient(
                        listOf(GlassPalette.SkinPreviewFrostViolet.copy(alpha = .72f), Color.Transparent),
                        center = Offset(size.width * .84f, size.height * .76f), radius = size.width * .58f,
                    ),
                    radius = size.width * .58f, center = Offset(size.width * .84f, size.height * .76f),
                )
                drawRoundRect(
                    color = GlassPalette.skinPreviewFrostPane(),
                    topLeft = Offset(size.width * .16f, size.height * .26f),
                    size = androidx.compose.ui.geometry.Size(size.width * .68f, size.height * .48f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()),
                )
                drawRoundRect(
                    color = GlassPalette.skinPreviewFrostPaneRim(),
                    topLeft = Offset(size.width * .16f, size.height * .26f),
                    size = androidx.compose.ui.geometry.Size(size.width * .68f, size.height * .48f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()),
                    style = Stroke(.8.dp.toPx()),
                )
            }
            "clay" -> {
                val inset = 5.dp.toPx()
                val corner = androidx.compose.ui.geometry.CornerRadius(7.dp.toPx())
                drawRoundRect(clayBg, cornerRadius = corner)
                drawRoundRect(
                    clayCard,
                    topLeft = Offset(inset, inset),
                    size = androidx.compose.ui.geometry.Size(size.width - inset * 2, size.height * .42f),
                    cornerRadius = corner,
                )
                drawRoundRect(
                    clayAccent,
                    topLeft = Offset(inset, size.height * .56f),
                    size = androidx.compose.ui.geometry.Size((size.width - inset * 2) * .62f, size.height * .26f),
                    cornerRadius = corner,
                )
            }
            else -> {
                drawRect(engBg)
                val step = 7.dp.toPx()
                var x = 0f
                while (x <= size.width) {
                    drawLine(GlassPalette.LineStrong.copy(alpha = .52f), Offset(x, 0f), Offset(x, size.height), .6.dp.toPx())
                    x += step
                }
                var y = 0f
                while (y <= size.height) {
                    drawLine(GlassPalette.LineStrong.copy(alpha = .52f), Offset(0f, y), Offset(size.width, y), .6.dp.toPx())
                    y += step
                }
                drawCircle(GlassPalette.Primary, radius = 3.dp.toPx(), center = Offset(size.width * .28f, size.height * .52f))
                drawLine(GlassPalette.Primary, Offset(size.width * .28f, size.height * .52f), Offset(size.width * .72f, size.height * .52f), 1.4.dp.toPx())
            }
        }
        drawRoundRect(GlassPalette.cardBorder, cornerRadius = androidx.compose.ui.geometry.CornerRadius(swatchCorner.toPx()), style = Stroke(.8.dp.toPx()))
    }
}

/** 内凹 3 轨重叠时间轴：真实按当前 blockSec 与实测 inferenceMs 绘制块长 / 步进 / 推理比例与毫秒刻度轴。 */
@Composable
private fun LatencyTimeline(blockSec: Float, lastBlockMs: Long, reduceMotion: Boolean) {
    val blockMs = (blockSec * 1000f).coerceIn(200f, 1200f)
    val hopMs = (blockMs - 100f).coerceAtLeast(80f)
    val inferenceMs = lastBlockMs.coerceAtLeast(0L).toFloat()
    val displayInfMs = if (inferenceMs > 0f) inferenceMs else 60f
    val totalMs = (blockMs + displayInfMs).coerceAtLeast(blockMs + 100f)

    val wellShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .glassWell(wellShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        TimelineTrackRow(
            label = "块长",
            startFrac = 0f,
            widthFrac = (blockMs / totalMs).coerceIn(.06f, 1f),
            color = GlassPalette.Info,
            valueLabel = "${blockMs.toInt()}ms",
        )
        TimelineTrackRow(
            label = "步进",
            startFrac = 0f,
            widthFrac = (hopMs / totalMs).coerceIn(.06f, 1f),
            color = GlassPalette.Ok,
            valueLabel = "${hopMs.toInt()}ms",
        )
        TimelineTrackRow(
            label = "推理",
            startFrac = (blockMs / totalMs).coerceIn(0f, .88f),
            widthFrac = (displayInfMs / totalMs).coerceIn(.08f, 1f - (blockMs / totalMs).coerceIn(0f, .88f)),
            color = GlassPalette.Primary.copy(alpha = if (inferenceMs > 0f) 1f else .38f),
            valueLabel = if (inferenceMs > 0f) "${inferenceMs.toInt()}ms" else "—",
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 34.dp, end = 50.dp, top = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("0ms", fontSize = 9.sp, color = GlassPalette.Ink3, fontFamily = FontFamily.Monospace)
            Text("${(totalMs * .5f).toInt()}ms", fontSize = 9.sp, color = GlassPalette.Ink3, fontFamily = FontFamily.Monospace)
            Text("${totalMs.toInt()}ms", fontSize = 9.sp, color = GlassPalette.Ink3, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun TimelineTrackRow(
    label: String,
    startFrac: Float,
    widthFrac: Float,
    color: Color,
    valueLabel: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 10.5.sp,
            color = GlassPalette.Ink2,
            modifier = Modifier.width(34.dp),
        )
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(GlassPalette.Line),
        ) {
            val startDp = maxWidth * startFrac
            val barW = (maxWidth * widthFrac).coerceAtLeast(10.dp)
            Box(
                modifier = Modifier
                    .offset(x = startDp)
                    .width(barW)
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(color),
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = valueLabel,
            fontSize = 10.sp,
            color = GlassPalette.Ink2,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.width(42.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
        )
    }
}

@Composable
private fun LatencyInfoRow(label: String, value: String, color: Color, last: Boolean = false) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(8.dp).height(8.dp).clip(androidx.compose.foundation.shape.CircleShape).background(color))
            Spacer(Modifier.width(9.dp))
            Text(label, fontSize = 14.5.sp, color = GlassPalette.Ink, fontWeight = androidx.compose.ui.text.font.FontWeight(500))
            Spacer(Modifier.weight(1f))
            Text(value, fontSize = 13.sp, color = GlassPalette.Ink, fontFamily = FontFamily.Monospace, fontWeight = androidx.compose.ui.text.font.FontWeight(600))
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
    }
}

@Composable
private fun GlassInfoRow(
    label: String, value: String, last: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
                .let { if (onClick != null) it.clickable(role = Role.Button) { onClick() } else it }
                .padding(vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                fontSize = 14.5.sp,
                color = GlassPalette.Ink,
                fontWeight = androidx.compose.ui.text.font.FontWeight(500),
                maxLines = 1,
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = value,
                fontSize = 12.5.sp,
                fontFamily = FontFamily.Monospace,
                color = GlassPalette.Ink2,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                modifier = Modifier.weight(1f),
            )
            if (onClick != null) {
                Spacer(Modifier.width(7.dp))
                Canvas(Modifier.width(8.dp).height(10.dp)) {
                    val p = androidx.compose.ui.graphics.Path().apply {
                        moveTo(size.width * .20f, size.height * .16f)
                        lineTo(size.width * .78f, size.height * .50f)
                        lineTo(size.width * .20f, size.height * .84f)
                    }
                    drawPath(
                        p,
                        GlassPalette.Ink3,
                        style = Stroke(
                            1.4.dp.toPx(),
                            cap = androidx.compose.ui.graphics.StrokeCap.Round,
                            join = androidx.compose.ui.graphics.StrokeJoin.Round,
                        ),
                    )
                }
            }
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
    }
}
