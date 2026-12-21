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
import androidx.compose.foundation.selection.toggleable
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
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
            photoImportScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                // 审查 C01：成功与失败都给一句真实反馈；失败时保留原背景。
                val result = runCatching { themeStore.import(uri) }
                    .getOrElse { com.rvc.app.theme.CustomThemeStore.ImportResult.Failed(it.message ?: it.javaClass.simpleName) }
                vm.postNotice(
                    when (result) {
                        is com.rvc.app.theme.CustomThemeStore.ImportResult.Ok -> "照片背景已更新"
                        is com.rvc.app.theme.CustomThemeStore.ImportResult.Failed -> "照片背景导入失败：${result.reason}，已保留原背景"
                    },
                )
            }
        }
    }
    var advancedEngineOpen by remember { mutableStateOf(false) }
    var taps by remember { mutableIntStateOf(0) }
    // 【第二波 4b】开发者选项默认隐藏：连点「版本」行 SettingsGeometry.DEVELOPER_UNLOCK_TAPS 次后才出现在页面最底部。
    var developerUnlocked by remember { mutableStateOf(false) }
    // 【去 AI 味 V2】解锁状态进程内共享：虚拟麦「通道详情」据此展示运维信息；设置页重建后也保持一致。
    LaunchedEffect(Unit) { if (DeveloperMode.unlocked.value) developerUnlocked = true }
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
                    modifier = Modifier.fillMaxWidth().whaleGroupSurface().padding(SettingsGeometry.CARD_PADDING_DP.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsSubLabel("深浅模式")
                    HtmlSegmentedTheme(themeMode = themeMode, reduceMotion = motionOff) { mode ->
                        vm.setGlassThemeMode(mode)
                    }
                    SettingsSubLabel("强调色")
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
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
                    WhaleParamLine("蒙层压暗", "${(overlayAlpha*100).toInt()}%")
                    com.rvc.app.theme.PhotoThemeSlider(value=overlayAlpha, valueRange=0f..1f, onValueChange=themeStore::setOverlay)
                    WhaleHairline()
                    SettingsSwitchRow(
                        title = "减弱动效",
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
                modifier = Modifier.fillMaxWidth().whaleGroupSurface().padding(start = SettingsGeometry.CARD_PADDING_DP.dp, end = SettingsGeometry.CARD_PADDING_DP.dp, bottom = SettingsGeometry.CARD_PADDING_DP.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SettingsSwitchRow(title="灵动岛悬浮工作台", checked=islandEnabled, onCheckedChange={ enabled ->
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
                    // 【去 AI 味 G2】探测器的原始调试串只给开发者，这里只显示一句人话。
                    subtitle = UserFacingLabels.volumeKeyStatus(volumeArbiterStatus),
                    checked = volumeArbiterEnabled,
                    onCheckedChange = { enabled ->
                        if (enabled) vm.refreshGuard()
                        volumeArbiterEnabled = enabled
                        com.rvc.app.hotkey.VolumeKeyTransportController.enable(settingsContext, enabled)
                    },
                )
                if (volumeKeyModeAllowed) {
                    SettingsSubLabel("灵动岛触发模式")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                }
                Text("音量键盲操无需无障碍服务，不读取屏幕内容。", fontSize = WhaleType.Caption, color = GlassPalette.groupFooterInk())
            }
        } }

        // ===== 3. 引擎与资源 =====
        GlassEntrance(3) {
            Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
                SectionLabel2("引擎与资源")
                Column(
                modifier = Modifier.fillMaxWidth().whaleGroupSurface().padding(SettingsGeometry.CARD_PADDING_DP.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SettingsSubLabel("处理档位")
                val environmentReady = baseModelStatus.hubertReady && baseModelStatus.rmvpeReady
                Text(if (environmentReady) "运行环境已就绪" else "还缺少必备资源，建议一键下载",
                    fontSize = WhaleType.Caption, color = if (environmentReady) GlassPalette.Ok else GlassPalette.Warn,
                    fontWeight = FontWeight(600))
                GlassSmallActionButton(
                    if (downloading) "资源准备中…" else "一键下载全部必备资源",
                    onClick = { if (!downloading) vm.downloadAllRequiredBaseModels() },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                    Text(downloadState ?: "正在处理…", fontSize = WhaleType.Micro, color = GlassPalette.Ink3, style = WhaleType.Tabular)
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
                    // 【第四波 8c】矢量展开 / 收起箭头，不再依赖字体里的 ⌄ › 字符。
                    WhaleGlyphIcon(if (advancedEngineOpen) WhaleGlyph.EXPAND else WhaleGlyph.FORWARD, tint = GlassPalette.Primary, size = 14.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("高级引擎与加速", fontSize = WhaleType.Callout, color = GlassPalette.Primary, fontWeight = FontWeight(600))
                }
                AnimatedVisibility(
                    visible = advancedEngineOpen,
                    enter = if (motionOff) fadeIn(snap()) else expandVertically() + fadeIn(),
                    exit = if (motionOff) fadeOut(snap()) else shrinkVertically() + fadeOut(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsSubLabel("F0 算法")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    M3EngineChoice("rmvpe", "RMVPE", "默认", nativeF0Backend, vm::setF0Backend, Modifier.weight(1f))
                    M3EngineChoice("fcpe", "FCPE", "可选", nativeF0Backend, vm::setF0Backend, Modifier.weight(1f))
                }
                SettingsSubLabel("拼接模式")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    M3EngineChoice("AUTO", "自动", "默认 · 按模型", spliceMode, vm::setSpliceMode, Modifier.weight(1f))
                    M3EngineChoice("FIXED_FADE", "固定淡化", "50ms", spliceMode, vm::setSpliceMode, Modifier.weight(1f))
                    M3EngineChoice("SOLA", "SOLA2", "可选", spliceMode, vm::setSpliceMode, Modifier.weight(1f))
                }
                // 性能统计是一长串数字：标题在上、数值整行铺开，窄屏不再被标题挤成一列。
                SettingsSubLabel("原生引擎状态")
                Text(
                    nativePerf ?: if (halActive) "正在读取性能统计…" else "未运行",
                    fontSize = WhaleType.Micro,
                    style = WhaleType.Tabular,
                    color = if (nativePerf != null) GlassPalette.Ok else GlassPalette.Ink3,
                )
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
                        Text(importMessage, fontSize = WhaleType.Micro, color = GlassPalette.Ink3)
                    }
                    WhaleHairline()
                    SettingsSubLabel("QNN NPU 组件")
                    Text(qnnStatus, fontSize = WhaleType.Caption, color = GlassPalette.Ink3)
                    if (qnnBusy) {
                    LinearProgressIndicator(
                        progress = qnnProgress / 100f,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("$qnnProgress%", fontSize = WhaleType.Micro, color = GlassPalette.Ink3, style = WhaleType.Tabular)
                }
                SettingsSwitchRow(
                    title = "启用 QNN 后端",
                    subtitle = if (qnnEnabled) "启动时优先使用 NPU，不可用时自动回退" else "需要先同意许可并下载组件",
                    checked = qnnEnabled,
                    onCheckedChange = { vm.setQnnEnabled(it) },
                    last = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassSmallActionButton(if (qnnBusy) "下载中…" else if (qnnConsent) "下载 / 更新 QNN 组件" else "阅读许可并下载",
                        onClick={ if (!qnnBusy) { if (qnnConsent) vm.acceptQnnLicenseAndDownload() else showQnnLicense = true } }, modifier=Modifier.weight(1f))
                    GlassSmallActionButton("删除组件", onClick={ if (!qnnBusy) vm.deleteQnnComponents() }, modifier=Modifier.weight(1f))
                }
                // T-108 N1：失败按类别冷却（不支持 24 h、临时错误指数退避）；这里随时可清除并重新尝试。
                GlassSmallActionButton("清除 NPU 失败记录", onClick={ if (!qnnBusy) vm.clearQnnFailures() }, modifier=Modifier.fillMaxWidth())
                Text("组件只在你同意许可后从官方源下载，安装包不内置任何专有库。", fontSize = WhaleType.Caption, color = GlassPalette.groupFooterInk())
                    }
                }
            }
        }
        }

        if (showQnnLicense) {
            val context = androidx.compose.ui.platform.LocalContext.current
            // 【第四波 7b】统一弹窗：「不同意」在左、「同意并下载」在右；许可 PDF 为整行按钮。
            WhaleDialog(
                title = "高通 AI Stack 许可",
                message = "下载前请阅读高通许可。只有点“同意并下载”后，才会记录同意并开始从官方 Maven 源下载已校验的 QNN 组件。",
                onDismissRequest = { showQnnLicense = false },
                secondary = WhaleDialogAction("不同意") { showQnnLicense = false },
                primary = WhaleDialogAction("同意并下载") { showQnnLicense = false; vm.acceptQnnLicenseAndDownload() },
            ) {
                WhaleButton(
                    "打开高通许可 PDF",
                    onClick = {
                        runCatching {
                            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(com.rvc.app.nativeengine.QnnPack.LICENSE_URL)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    },
                    Modifier.fillMaxWidth(),
                    tier = WhaleButtonTier.LARGE,
                    style = WhaleButtonStyle.TONAL,
                    onClickLabel = "在浏览器中打开许可",
                )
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
                        .whaleGroupSurface()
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
                        value = UserFacingLabels.rootLabel(rootType),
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
                            .whaleGroupSurface()
                            .padding(horizontal = SettingsGeometry.CARD_PADDING_DP.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
                                .clickable(onClickLabel = "清理残留备份", role = Role.Button) { confirmPurge = true }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    "异常残留备份",
                                    fontSize = WhaleType.Body,
                                    color = GlassPalette.Ink,
                                    fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR),
                                )
                                Text(
                                    "发现 ${retainedSummary.count} 份 · 约 $retainedMb MB · 点击清理",
                                    fontSize = WhaleType.Caption,
                                    color = GlassPalette.Ink3,
                                )
                            }
                            Text("清理", fontSize = WhaleType.Callout, color = GlassPalette.Primary, fontWeight = FontWeight(600))
                        }
                    }

                    if (confirmPurge) {
                        // 【第四波 7b】「取消」在左，「确认清理」在右并用危险红色。
                        WhaleDialog(
                            title = "清理残留备份",
                            message = "仅删除上次异常中断遗留的孤立共享件备份，不影响当前已安装的音色与运行模型。",
                            onDismissRequest = { confirmPurge = false },
                            secondary = WhaleDialogAction("取消") { confirmPurge = false },
                            primary = WhaleDialogAction("确认清理", danger = true) {
                                confirmPurge = false
                                vm.purgeRetainedSharedTransactions()
                            },
                        )
                    }
                }

                RomKeepAliveCard(settingsContext)
            }
        } }

        // ===== 5. 诊断（端到端延迟 + 性能遥测：有界、可关闭、无网络上传） =====
        GlassEntrance(4) { Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
            SectionLabel2("诊断")
            Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.SECTION_SPACING_DP.dp)) {
                // ===== 【第二波 4b】端到端延迟：默认收成一行摘要，点开再看时间轴与分解 =====
                // 审查 C07：块长 / 步进直接取引擎档位（此前把步进算成「块长 − 0.10 s」，比实际少 100 ms）。
                val tierSpec = com.rvc.app.nativeengine.NativeEngineConfig.Tier.fromPref(nativeTier)
                var latencyOpen by remember { mutableStateOf(false) }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .whaleGroupSurface()
                        .padding(horizontal = SettingsGeometry.CARD_PADDING_DP.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
                            .semantics { stateDescription = SettingsGeometry.expandState(latencyOpen) }
                            .clickable(onClickLabel = SettingsGeometry.expandAction(latencyOpen, "端到端延迟"), role = Role.Button) { latencyOpen = !latencyOpen }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("端到端延迟", fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR))
                            Text(
                                SettingsGeometry.latencySummary(latencyMs, lastBlockMs),
                                fontSize = WhaleType.Caption,
                                color = GlassPalette.Ink3,
                                style = WhaleType.Tabular,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(if (latencyOpen) "收起" else "展开", fontSize = WhaleType.Caption, color = GlassPalette.Primary, fontWeight = FontWeight(600))
                    }
                    AnimatedVisibility(
                        visible = latencyOpen,
                        enter = if (motionOff) fadeIn(snap()) else expandVertically() + fadeIn(),
                        exit = if (motionOff) fadeOut(snap()) else shrinkVertically() + fadeOut(),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
                            Row(
                                modifier = Modifier.padding(top = 4.dp),
                                verticalAlignment = Alignment.Bottom,
                            ) {
                                Text(
                                    latencyMs?.toIntOrNull()?.let { "%.1f".format(it / 1000f) } ?: "—",
                                    fontSize = if (latencyMs == null) WhaleType.Headline else WhaleType.Display,
                                    color = if (latencyMs == null) GlassPalette.Ink3 else GlassPalette.Ink,
                                    style = WhaleType.Tabular,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight(700),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("秒", fontSize = WhaleType.Body, color = GlassPalette.Ink3)
                                Spacer(Modifier.weight(1f))
                                Text(
                                    text = if (latencyMs == null) "待实测" else "脉冲回环实测",
                                    fontSize = WhaleType.Micro,
                                    color = if (latencyMs == null) GlassPalette.Ink3 else GlassPalette.Ok,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight(600),
                                    modifier = Modifier
                                        .clip(GlassPalette.PillShape)
                                        .background(if (latencyMs == null) GlassPalette.wellBackground() else GlassPalette.okSoft())
                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                            if (latencyMs == null) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "未测量 · 此格只显示端到端实测值，没有就不猜",
                                    fontSize = WhaleType.Caption,
                                    color = GlassPalette.Ink3,
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            LatencyTimeline(windowMs = tierSpec.windowMs, hopMs = tierSpec.blockMs, lastBlockMs = lastBlockMs, reduceMotion = motionOff)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "时间轴示意：步进叠在块长内，推理位于块末；总延迟还受系统缓冲影响",
                                fontSize = WhaleType.Micro,
                                color = GlassPalette.Ink3,
                            )
                            Spacer(Modifier.height(4.dp))
                            LatencyInfoRow("块长", "%.2f s".format(tierSpec.windowMs / 1000.0), GlassPalette.Info)
                            LatencyInfoRow("步进", "%.2f s".format(tierSpec.blockMs / 1000.0), GlassPalette.Ok)
                            LatencyInfoRow(
                                "每块处理耗时",
                                if (lastBlockMs > 0) "${lastBlockMs} ms" else "—",
                                GlassPalette.Primary, last = true,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "来源：块长 / 步进取自引擎档位；每块处理耗时为本机实测；端到端为脉冲回环实测",
                                fontSize = WhaleType.Micro,
                                color = GlassPalette.Ink3,
                            )
                        }
                    }
                }
                val telemetryEnabled by vm.telemetryEnabled.collectAsStateWithLifecycle()
                var audioTelemetryLine by remember { mutableStateOf(com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.compactStatusLine()) }
                var uiTelemetryLine by remember { mutableStateOf(UiFrameTracker.shared.compactStatusLine()) }
                // 【第二波 4b】只在设置页可见时每秒刷新摘要：切到其它 Tab / 后台即暂停，不再常驻 1Hz 重组。
                LaunchedEffect(telemetryEnabled, lifecycleOwner) {
                    lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        while (true) {
                            audioTelemetryLine = com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.compactStatusLine()
                            uiTelemetryLine = UiFrameTracker.shared.compactStatusLine()
                            kotlinx.coroutines.delay(1000)
                        }
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .whaleGroupSurface()
                        .padding(horizontal = SettingsGeometry.CARD_PADDING_DP.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsSwitchRow(
                        title = "采集音频与界面帧遥测",
                        subtitle = "只保存在本机，关闭后不再记录，绝不上传",
                        checked = telemetryEnabled,
                        onCheckedChange = vm::setTelemetryEnabled,
                        last = true,
                    )
                    Text(
                        text = audioTelemetryLine,
                        fontSize = WhaleType.Micro,
                        style = WhaleType.Tabular,
                        color = GlassPalette.Ink2,
                    )
                    Text(
                        text = uiTelemetryLine,
                        fontSize = WhaleType.Micro,
                        style = WhaleType.Tabular,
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
                    .whaleGroupSurface()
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
                        if (!developerUnlocked && SettingsGeometry.developerUnlockReached(taps)) {
                            developerUnlocked = true
                            DeveloperMode.unlock()
                            vm.postNotice("已显示开发者选项（仅供调试，位于本页最底部）")
                        }
                    },
                )
            }
            if (showOpenSourceNotices) {
                val noticeCtx = androidx.compose.ui.platform.LocalContext.current
                fun openUrl(url: String) {
                    runCatching {
                        noticeCtx.startActivity(
                            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
                // 【第四波 7b】统一弹窗：两个外链为整行按钮，底部「关闭」。
                WhaleDialog(
                    title = "开源许可与第三方声明",
                    message = "鲸变 WhaleVC 应用源码及广场控制器以 GNU General Public License v3.0 (GPL-3.0-only) 发布；音色广场模型权重与训练语料分别适用其各自开源许可与署名要求。",
                    onDismissRequest = { showOpenSourceNotices = false },
                    secondary = WhaleDialogAction("关闭") { showOpenSourceNotices = false },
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
                        fontSize = WhaleType.Caption,
                        lineHeight = 18.sp,
                        color = GlassPalette.Ink2,
                    )
                    WhaleButton(
                        "查看 GPL-3.0 许可证全文 (LICENSE)",
                        onClick = { openUrl("https://github.com/weijievpl/whale-vc/blob/main/LICENSE") },
                        Modifier.fillMaxWidth(),
                        tier = WhaleButtonTier.LARGE,
                    )
                    WhaleButton(
                        "查看完整 THIRD_PARTY_NOTICES.md",
                        onClick = { openUrl("https://github.com/weijievpl/whale-vc/blob/main/THIRD_PARTY_NOTICES.md") },
                        Modifier.fillMaxWidth(),
                        tier = WhaleButtonTier.LARGE,
                    )
                }
            }
        } }

        // ===== 7. 开发者选项（仅供调试；连点版本号解锁后才渲染） =====
        if (developerUnlocked) GlassEntrance(4) {
            Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
                SectionLabel2("开发者选项")
                Column(
                    Modifier.fillMaxWidth().whaleGroupSurface().padding(SettingsGeometry.CARD_PADDING_DP.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // 【性能 P5–P7】推理调度 A/B 开关：只在开发者选项里出现，下次开启变声时生效。
                    InferenceScheduleSwitches()
                    WhaleHairline()
                    // 【声学 A 批】去电音 A/B 开关：只在开发者选项里出现。
                    AcousticTuningSwitches()
                    WhaleHairline()
                    Row(
                        Modifier.fillMaxWidth()
                            .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
                            .semantics { stateDescription = SettingsGeometry.expandState(developerSourceOpen) }
                            .clickable(onClickLabel = SettingsGeometry.expandAction(developerSourceOpen, "内置模型源"), role = Role.Button) { developerSourceOpen = !developerSourceOpen },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 【第四波 8c】矢量展开 / 收起箭头，不再依赖字体里的 ⌄ › 字符。
                        WhaleGlyphIcon(if (developerSourceOpen) WhaleGlyph.EXPAND else WhaleGlyph.FORWARD, tint = GlassPalette.Primary, size = 14.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("内置模型源", fontSize = WhaleType.Callout, color = GlassPalette.Primary, fontWeight = FontWeight(600))
                        Spacer(Modifier.weight(1f))
                        Text("仅供调试", color = GlassPalette.Ink3, fontSize = WhaleType.Micro)
                    }
                    AnimatedVisibility(developerSourceOpen) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SettingsSubLabel("自定义 GitHub catalog 源")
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
                        }
                    }
                    if (BuildConfig.DEBUG) {
                        // 原「连点版本号进调试面板」入口保留在这里（仅调试包）。
                        GlassSmallActionButton("打开调试面板", onClick = { showOpenSourceNotices = false; onOpenDebug() }, modifier = Modifier.fillMaxWidth())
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
        // 组内只有一层底面：资源行直接铺在分组卡上，不再给每行套一个灰框。
        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(kind.title, fontSize = WhaleType.Body, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR), color = GlassPalette.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Text(
            if (ready) "已就绪" else "待获取",
            fontSize = WhaleType.Micro,
            color = if (ready) GlassPalette.Ok else GlassPalette.Warn,
            modifier = Modifier.clip(GlassPalette.PillShape).background(if (ready) GlassPalette.okSoft() else GlassPalette.warnSoft()).padding(horizontal = 8.dp, vertical = 2.dp),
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
            // 【去 AI 味 G2】选中 = 中性实底 + 正文黑加粗；未选 = 发丝描边。不再用主色粉底与细红描边。
            .background(if (active) GlassPalette.neutralFill() else androidx.compose.ui.graphics.Color.Transparent)
            .border(if (active) 0.dp else 0.8.dp, if (active) androidx.compose.ui.graphics.Color.Transparent else GlassPalette.rowDivider(), shape)
            // 阶段 2-3：单选组语义（读屏报告「已选中」），最小 48dp 触控高度。
            .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
            .selectable(selected = active, role = Role.RadioButton) { onSelect(value) }
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(title, fontSize = WhaleType.Caption, color = if (active) GlassPalette.Ink else GlassPalette.Ink2,
            fontWeight = FontWeight(if (active) WhaleGroupPolicy.WEIGHT_STRONG else WhaleGroupPolicy.WEIGHT_REGULAR))
        Text(detail, fontSize = WhaleType.Micro, color = GlassPalette.Ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun RomKeepAliveCard(context: android.content.Context, compact: Boolean = false) {
    val guide = RomAdaptationHelper.guide(android.os.Build.MANUFACTURER, android.os.Build.BRAND)
    Column(
        modifier = Modifier.fillMaxWidth().whaleGroupSurface().padding(horizontal = SettingsGeometry.CARD_PADDING_DP.dp, vertical = if (compact) 12.dp else SettingsGeometry.CARD_PADDING_DP.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("本机品牌后台保活", fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(700))
        Text(guide.family.displayName, fontSize = WhaleType.Caption, color = GlassPalette.Primary, fontWeight = FontWeight(600))
        guide.steps.forEachIndexed { index, step ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                Text("${index + 1}.", fontSize = WhaleType.Caption, color = GlassPalette.Primary, fontWeight = FontWeight(700), style = WhaleType.Tabular)
                Text(step, modifier = Modifier.weight(1f), fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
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
            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                fontSize = WhaleType.Body,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR),
                maxLines = 1,
            )
            Spacer(Modifier.width(12.dp))
            // 状态点紧跟在值左侧；值太长时在自己的格子里省略，不把标签挤换行。
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                if (statusOk != null) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (statusOk) GlassPalette.Ok else GlassPalette.Ink3.copy(alpha = .5f)),
                    )
                    Spacer(Modifier.width(8.dp))
                }
                // 【去 AI 味 G2】设备信息的值用正文黑、普通字体（不再等宽灰字）。
                Text(
                    text = value,
                    fontSize = WhaleType.Body,
                    fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR),
                    color = GlassPalette.rowValueInk(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (badge != null) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = badge,
                    fontSize = WhaleType.Micro,
                    fontWeight = FontWeight(600),
                    color = GlassPalette.Ink3,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(WhaleRadius.Small)
                        .background(GlassPalette.wellBackground())
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        }
        if (!last) WhaleHairline()
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    last: Boolean = false,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            // 与分组列表的开关行（WhaleSwitchRow）同一套：整行可点、整行是读屏唯一的开关，上下各 8dp + 48dp 开关。
            modifier = Modifier.fillMaxWidth()
                .toggleable(
                    value = checked,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Switch,
                    onValueChange = onCheckedChange,
                )
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR))
                // 【去 AI 味 G2】副标题只写会变化的状态或后果；没有就不渲染。
                subtitle?.let { Text(it, fontSize = WhaleType.Caption, color = GlassPalette.Ink2, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
            Spacer(Modifier.width(12.dp))
            Box(Modifier.clearAndSetSemantics { }) {
                GlassSwitch(on = checked, onChange = onCheckedChange)
            }
        }
        if (!last) WhaleHairline()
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
            .background(GlassPalette.neutralFill(), tileShape)
            .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(label, fontSize = WhaleType.Micro, color = GlassPalette.Ink3, fontWeight = FontWeight(500), maxLines = 1)
        Text(
            text = value,
            fontSize = WhaleType.Headline,
            fontWeight = FontWeight(700),
            style = WhaleType.Tabular,
            color = GlassPalette.Ink,
        )
        Text(hint, fontSize = WhaleType.Micro, style = WhaleType.Tabular, color = GlassPalette.Ink3, maxLines = 1)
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
            .background(GlassPalette.neutralFill())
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
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = label,
                        fontSize = WhaleType.Body,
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

/** 【声学 A 批】去电音开关（写主配置文件；播放端限幅即时生效）。 */
@Composable
private fun AcousticTuningSwitches() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { AppPrefs.main(context) }
    var kneeLimiter by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_PLAYBACK_KNEE_LIMITER, true))
    }
    var cubicResample by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_CUBIC_RESAMPLE, true))
    }
    var f0Refine by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_F0_REFINE, true))
    }
    var fcpeStrict by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_FCPE_STRICT, false))
    }
    var adaptiveCrossfade by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_ADAPTIVE_CROSSFADE, true))
    }
    var rmsAlign by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_RMS_ALIGN, true))
    }
    var frameWeights by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_FRAME_WEIGHTS, true))
    }
    var postRack by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_POST_RACK, true))
    }
    var rangeMap by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_RANGE_MAP, true))
    }
    var formantShift by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_FORMANT_SHIFT, false))
    }
    var tracker by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_TRACKER, false))
    }
    var envelopeSmooth by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_ENVELOPE_SMOOTH, false))
    }
    var prosody by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_PROSODY, true))
    }
    var transientGuard by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_TRANSIENT, true))
    }
    SettingsSwitchRow(
        title = "播放端拐点限幅（A1）",
        subtitle = if (kneeLimiter) "−3dBFS 以下完全透明，只压过响的部分，即时生效" else "对照：全程 tanh 软削（旧行为）",
        checked = kneeLimiter,
        onCheckedChange = { on ->
            kneeLimiter = on
            AudioMixBus.playbackLimiter.enabled = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_PLAYBACK_KNEE_LIMITER, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "输出重采样三次插值（E05）",
        subtitle = if (cubicResample) "40k / 32k 模型升到 48k 时用 4 点三次插值，高频毛刺更少，即时生效" else "对照：2 点线性插值（旧行为）",
        checked = cubicResample,
        onCheckedChange = { on ->
            cubicResample = on
            RvcResampler.cubicEnabled = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_CUBIC_RESAMPLE, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "F0 后处理（A2）",
        subtitle = if (f0Refine) "八度纠错、清浊补洞、孤立跳变平滑，下次开启变声生效" else "对照：音高原样进合成（旧行为）",
        checked = f0Refine,
        onCheckedChange = { on ->
            f0Refine = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_F0_REFINE, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "FCPE 严格清浊判定（A2）",
        subtitle = if (fcpeStrict) "阈值 0.02：气声更少被当成浊音，但轻声可能被切碎；下次开启变声生效" else "默认：阈值 0.006（与 RVC / w-okada 一致）",
        checked = fcpeStrict,
        onCheckedChange = { on ->
            fcpeStrict = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_FCPE_STRICT, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "块间淡化自适应（A3）",
        subtitle = if (adaptiveCrossfade) "按相关度在等增益与等功率间过渡，气声不再忽弱，下次开启变声生效" else "对照：纯等增益淡化（旧行为）",
        checked = adaptiveCrossfade,
        onCheckedChange = { on ->
            adaptiveCrossfade = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_ADAPTIVE_CROSSFADE, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "音量包络对齐（A4）",
        subtitle = if (rmsAlign) "rmsMix 跟随的输入包络与输出同一时刻，下次开启变声生效" else "对照：包络晚约 70ms（旧行为）",
        checked = rmsAlign,
        onCheckedChange = { on ->
            rmsAlign = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_RMS_ALIGN, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "按帧检索与保护（A5）",
        subtitle = if (frameWeights) "换气 / 尾音少贴检索音色，清音气口保留原声，下次开启变声生效" else "对照：所有帧同一检索比例（旧行为）",
        checked = frameWeights,
        onCheckedChange = { on ->
            frameWeights = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_FRAME_WEIGHTS, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "机架后级处理（B1）",
        subtitle = if (postRack) "EQ / 压缩 / 混响作用在变声后的声音上，下次开启变声生效" else "对照：全部模块在变声前（旧行为）",
        checked = postRack,
        onCheckedChange = { on ->
            postRack = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_POST_RACK, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "角色模型音域软映射（C2）",
        subtitle = if (rangeMap) "按个人声纹把起伏收进角色常用音域，下次开启变声生效" else "对照：只做整体移调（旧行为）",
        checked = rangeMap,
        onCheckedChange = { on ->
            rangeMap = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_RANGE_MAP, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "输出共振峰偏移（C3）",
        subtitle = if (formantShift) "按移调的 30% 搬动声道共振峰（±3 半音内），下次开启变声生效" else "默认关：只做音高移调",
        checked = formantShift,
        onCheckedChange = { on ->
            formantShift = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_FORMANT_SHIFT, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "按帧动态磨合（D1）",
        subtitle = if (tracker) "喊叫防破音、清音降检索并加强保护，下次开启变声生效" else "默认关：参数整块固定",
        checked = tracker,
        onCheckedChange = { on ->
            tracker = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_TRACKER, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "包络平滑增益（A4 实验）",
        subtitle = if (envelopeSmooth) "响度跟随改为 dB 域平滑（压低快、抬高慢，−6…+3 dB），需 A4 对齐开启，下次开启变声生效" else "默认关：沿用原包络混合",
        checked = envelopeSmooth,
        onCheckedChange = { on ->
            envelopeSmooth = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_ENVELOPE_SMOOTH, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "语气与气声保留（D2）",
        subtitle = if (prosody) "句尾降调不平滑、耳语气声保留原声、气泡音不乱跳八度，下次开启变声生效" else "对照：关闭语气保留（旧行为）",
        checked = prosody,
        onCheckedChange = { on ->
            prosody = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_PROSODY, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "爆破音瞬态保护（D3）",
        subtitle = if (transientGuard) "b / p / t / k 起音后 30ms 保留原声，不糊成电流声，下次开启变声生效" else "对照：关闭瞬态保护（旧行为）",
        checked = transientGuard,
        onCheckedChange = { on ->
            transientGuard = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_TRANSIENT, on).apply()
        },
        last = true,
    )
}

/** 【性能 P5–P7】推理调度开关（写主配置文件，下次开启变声时由原生引擎读取）。 */
@Composable
private fun InferenceScheduleSwitches() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { AppPrefs.main(context) }
    var lowPriority by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_LOW_PRIORITY, true))
    }
    var parallelF0 by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_PARALLEL_F0, true))
    }
    var synthAvoidPrime by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_SYNTH_AVOID_PRIME, false))
    }
    var arbiterEventDriven by remember {
        mutableStateOf(prefs.getBoolean(InjectArbiterPacer.KEY_EVENT_DRIVEN, true))
    }
    SettingsSwitchRow(
        title = "推理线程让出界面（P5）",
        subtitle = if (lowPriority) "推理线程优先级 -4，下次开启变声生效" else "对照：推理线程优先级 -19（旧行为）",
        checked = lowPriority,
        onCheckedChange = { on ->
            lowPriority = on
            prefs.edit().putBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_LOW_PRIORITY, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "HuBERT 与音高并行（P6）",
        subtitle = if (parallelF0) "音高在独立线程与 HuBERT 同时算，下次开启变声生效" else "对照：音高跟在 HuBERT 后串行（旧行为）",
        checked = parallelF0,
        onCheckedChange = { on ->
            parallelF0 = on
            prefs.edit().putBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_PARALLEL_F0, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "合成避开超大核（P7）",
        subtitle = if (synthAvoidPrime) "合成挪到次一级大核簇，超大核留给界面，下次开启变声生效" else "合成留在最快的超大核簇（默认）",
        checked = synthAvoidPrime,
        onCheckedChange = { on ->
            synthAvoidPrime = on
            prefs.edit().putBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_SYNTH_AVOID_PRIME, on).apply()
        },
    )
    // 【性能 P8】按需注入仲裁的节拍：事件驱动（默认）/ 旧的每秒轮询，最迟 10 秒内生效。
    SettingsSwitchRow(
        title = "注入仲裁事件驱动（P8）",
        subtitle = if (arbiterEventDriven) "录音状态变化时才读一次，平时 10 秒兜底" else "对照：每秒读一次录音活动（旧行为）",
        checked = arbiterEventDriven,
        onCheckedChange = { on ->
            arbiterEventDriven = on
            prefs.edit().putBoolean(InjectArbiterPacer.KEY_EVENT_DRIVEN, on).apply()
        },
        last = true,
    )
}

@Composable
private fun SectionLabel2(label: String) {
    Text(
        text = label,
        fontSize = WhaleType.Callout,
        color = GlassPalette.Ink2,
        fontWeight = androidx.compose.ui.text.font.FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
        modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp),
    )
}

/** 【第二波 4a】卡片内的小节标题（深浅模式 / 强调色 / 触发模式…）：与分组标题拉开一级，统一字号与色阶。 */
@Composable
private fun SettingsSubLabel(label: String) {
    Text(
        text = label,
        fontSize = WhaleType.Caption,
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
        modifier = Modifier.fillMaxWidth().clip(WhaleRadius.Small)
            .background(GlassPalette.SurfaceAlt).border(1.dp, GlassPalette.LineStrong, WhaleRadius.Small)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        singleLine = true,
        textStyle = androidx.compose.ui.text.TextStyle(color = GlassPalette.Ink, fontSize = WhaleType.Caption),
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
    // 外框与全站卡片同一圆角；预览块用槽位圆角，配 8dp 内边距正好同心（24 − 8 = 16）。
    val cardRadDp = GlassPalette.cardRadius().dp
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
            .padding(8.dp),
    ) {
        val swatchCorner = GlassPalette.wellRadius().dp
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
        Spacer(Modifier.height(8.dp))
        Text(
            text = title,
            fontSize = WhaleType.Body,
            color = GlassPalette.Ink,
            fontWeight = androidx.compose.ui.text.font.FontWeight(700),
            maxLines = 1,
        )
        Text(
            text = sub,
            fontSize = WhaleType.Micro,
            color = GlassPalette.Ink3,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SkinPreview(id: String, modifier: Modifier = Modifier, swatchCorner: androidx.compose.ui.unit.Dp) {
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

/** 内凹 3 轨重叠时间轴：按引擎档位的窗口 / 步进与实测 inferenceMs 绘制块长 / 步进 / 推理比例与毫秒刻度轴。 */
@Composable
private fun LatencyTimeline(windowMs: Int, hopMs: Int, lastBlockMs: Long, reduceMotion: Boolean) {
    val blockMs = windowMs.toFloat().coerceIn(200f, 1200f)
    val hopMs = hopMs.toFloat().coerceIn(50f, blockMs)
    val inferenceMs = lastBlockMs.coerceAtLeast(0L).toFloat()
    val displayInfMs = if (inferenceMs > 0f) inferenceMs else 60f
    val totalMs = (blockMs + displayInfMs).coerceAtLeast(blockMs + 100f)

    val wellShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(GlassPalette.neutralFill(), wellShape)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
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
            // 刻度轴与上面三条轨道同宽：左让出名称列、右让出数值列。
            modifier = Modifier.fillMaxWidth().padding(
                start = SettingsGeometry.TIMELINE_LABEL_WIDTH_DP.dp,
                end = SettingsGeometry.TIMELINE_VALUE_WIDTH_DP.dp,
            ),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("0ms", fontSize = WhaleType.Micro, color = GlassPalette.Ink3, style = WhaleType.Tabular)
            Text("${(totalMs * .5f).toInt()}ms", fontSize = WhaleType.Micro, color = GlassPalette.Ink3, style = WhaleType.Tabular)
            Text("${totalMs.toInt()}ms", fontSize = WhaleType.Micro, color = GlassPalette.Ink3, style = WhaleType.Tabular)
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
            fontSize = WhaleType.Micro,
            color = GlassPalette.Ink2,
            modifier = Modifier.width(SettingsGeometry.TIMELINE_LABEL_WIDTH_DP.dp),
        )
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .height(10.dp)
                .clip(WhaleRadius.Small)
                .background(GlassPalette.Line),
        ) {
            val startDp = maxWidth * startFrac
            val barW = (maxWidth * widthFrac).coerceAtLeast(10.dp)
            Box(
                modifier = Modifier
                    .offset(x = startDp)
                    .width(barW)
                    .height(10.dp)
                    .clip(WhaleRadius.Small)
                    .background(color),
            )
        }
        Text(
            text = valueLabel,
            fontSize = WhaleType.Micro,
            color = GlassPalette.Ink2,
            style = WhaleType.Tabular,
            maxLines = 1,
            modifier = Modifier.width(SettingsGeometry.TIMELINE_VALUE_WIDTH_DP.dp),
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
            Spacer(Modifier.width(8.dp))
            Text(label, fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR))
            Spacer(Modifier.weight(1f))
            Text(value, fontSize = WhaleType.Callout, color = GlassPalette.Ink, style = WhaleType.Tabular, fontWeight = FontWeight(600), maxLines = 1)
        }
        if (!last) WhaleHairline()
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
                .padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                fontSize = WhaleType.Body,
                color = GlassPalette.Ink,
                fontWeight = androidx.compose.ui.text.font.FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR),
                maxLines = 1,
            )
            Spacer(Modifier.width(12.dp))
            // 【去 AI 味 G2】值用正文黑、普通字体（不再等宽灰字）。
            Text(
                text = value,
                fontSize = WhaleType.Body,
                color = GlassPalette.rowValueInk(),
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                modifier = Modifier.weight(1f),
            )
            if (onClick != null) {
                Spacer(Modifier.width(8.dp))
                WhaleGlyphIcon(WhaleGlyph.FORWARD, tint = GlassPalette.Ink3, size = 14.dp)
            }
        }
        if (!last) WhaleHairline()
    }
}
