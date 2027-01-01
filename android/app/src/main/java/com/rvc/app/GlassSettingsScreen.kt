package com.rvc.app
import com.rvc.app.nativeengine.NativeBaseModels
import com.rvc.app.nativeengine.StreamEarMode
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import com.rvc.app.ui.design.PressRebound
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleHaptic
import com.rvc.app.ui.design.WhaleSegmentedControl
import com.rvc.app.ui.design.WhaleStatusTag
import com.rvc.app.ui.design.WhaleTone
import com.rvc.app.ui.design.pressRebound
import com.rvc.app.ui.design.rememberWhaleHaptics
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text

private const val PREF_GITHUB_CATALOG = "model_hub_github_catalog_url"

/**
 * 设置页：常用、悬浮与快捷、外观、引擎与资源、诊断、关于。调试和实验开关全部收在开发者选项里，平时整组不摆出来，
 * 在「关于」里连点 7 次版本号才有，排在最后，默认折叠。
 * 平时用不到的收在可展开的行里，收起时只留一个状态。数字都是真值，没测过就写「还没测过」。
 */
@Composable
fun GlassSettingsScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    onOpenDebug: () -> Unit = {},
    onGoRack: () -> Unit,
    onGoWorkshop: () -> Unit,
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
    val denoiseState = vm.denoise.state.collectAsStateWithLifecycle()
    // 只关心模型缺不缺：下载进度每跳一格不重组整页。
    val aiDenoiseMissing by remember { derivedStateOf { denoiseState.value.model == DenoiseModel.MISSING } }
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
    // 照片与强调色以落盘值为准：导入在后台线程完成，也会经 changes 通知回来。
    val appearanceVersion by com.rvc.app.theme.CustomThemeStore.changes.collectAsStateWithLifecycle()
    val customBackground = remember(themeStore, appearanceVersion) { themeStore.image() != null }
    val chosenAccent = remember(themeStore, appearanceVersion) { themeStore.accentColor() }
    val photoAccent = remember(themeStore, appearanceVersion) { themeStore.photoColor() }
    var photoOpen by remember { mutableStateOf(false) }
    var islandEnabled by remember { mutableStateOf(com.rvc.app.island.IslandOverlayService.isEnabled(settingsContext)) }
    var islandTriggerMode by remember { mutableStateOf(com.rvc.app.island.IslandOverlayService.triggerMode(settingsContext)) }
    var islandAutoHide by remember { mutableStateOf(com.rvc.app.island.IslandOverlayService.autoHideInApp(settingsContext)) }
    var volumeExpandKey by remember { mutableStateOf(com.rvc.app.hotkey.VolumeKeyTransportController.expandKey(settingsContext)) }
    val volumeArbiterStatus by com.rvc.app.hotkey.VolumeKeyTransportController.status.collectAsStateWithLifecycle()
    var enableIslandAfterPermission by remember { mutableStateOf(false) }
    val islandPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val granted = android.provider.Settings.canDrawOverlays(settingsContext)
        val wanted = granted && enableIslandAfterPermission
        enableIslandAfterPermission = false
        islandEnabled = com.rvc.app.island.IslandOverlayService.setEnabled(settingsContext, wanted) && wanted
    }
    val photoImportScope = rememberCoroutineScope()
    val overlayAlpha by com.rvc.app.theme.CustomThemeStore.overlayAlpha.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, settingsContext) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) {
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
                    .getOrElse { com.rvc.app.theme.CustomThemeStore.ImportResult.Failed(PlainWords.why(it)) }
                vm.postNotice(
                    when (result) {
                        is com.rvc.app.theme.CustomThemeStore.ImportResult.Ok -> "照片背景已更新"
                        is com.rvc.app.theme.CustomThemeStore.ImportResult.Failed -> "照片背景导入失败：${result.reason}"
                    },
                )
            }
        }
    }
    var manualOpen by remember { mutableStateOf(false) }
    // 开发者选项平时不摆出来；摆出来也是折叠的，展没展开不落盘。展开时别的页面（通道详情、延迟明细、体检结果）也跟着显示原始读数，收起就一起收。
    val developerShown by DeveloperMode.shown.collectAsStateWithLifecycle()
    val developerUnlocked by DeveloperMode.unlocked.collectAsStateWithLifecycle()
    val earMode by vm.streamEar.collectAsStateWithLifecycle()
    val resourceWork by vm.resourceWork.collectAsStateWithLifecycle()
    // 【A3】无 journal 的孤立共享件备份：为空时整块不渲染，正常用户 0 视觉噪音。
    val retainedSummary by vm.retainedSharedSummary.collectAsStateWithLifecycle()
    var confirmPurge by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.refreshBaseModelStatus() }
    LaunchedEffect(halActive, developerUnlocked, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            vm.refreshQnnStatus()
            vm.refreshNativePerf()
            // 性能统计只给开发者看：没解锁就不每秒去读。
            while (halActive && developerUnlocked) {
                kotlinx.coroutines.delay(1000)
                vm.refreshNativePerf()
            }
        }
    }

    val pageScroll = rememberPageScroll(GlassTab.SETTINGS)
    // 页头到「外观」占满第一屏，先搭；下面四组随后一组一组补上，头一次点进来不会顿住。
    val built = rememberStaged(first = 0, all = 4, atOnce = pageScroll.value > 0)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(pageScroll)
            .padding(contentPadding)
            .padding(horizontal = SettingsGeometry.PAGE_SIDE_PADDING_DP.dp),
        verticalArrangement = Arrangement.spacedBy(SettingsGeometry.SECTION_SPACING_DP.dp),
    ) {
        // 【第一波 2】各页共用页头 + 通道状态胶囊（如实投影，点按打开通道抽屉）。
        GlassEntrance(0) {
            WhalePageHeader(title = "设置") { GlobalChannelPill(vm, onClick = onGoVmic) }
        }

        // 分组按使用频率排：常用 → 悬浮与快捷 → 外观 → 引擎与资源 → 诊断 → 关于（开发者选项开了才有，在最后）。
        // 每组统一「分组标题 + 卡片 + 行内细分隔线」，不再一段卡片一段裸控件；露给用户的内部代号已清理。

        // ===== 1. 常用（没有底栏席位的页面，和最常来找的两件事） =====
        GlassEntrance(1) { Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
            SectionLabel2("常用")
            val rackEnabled by vm.rackEnabled.collectAsStateWithLifecycle()
            Column(Modifier.fillMaxWidth().whaleGroupSurface()) {
                WhaleRow(
                    "用到微信 / QQ / 游戏",
                    note = "检查还差哪几步，一步步带你设置",
                    onClick = vm::openOtherAppsGuide,
                    onClickLabel = "打开设置步骤",
                )
                WhaleRow(
                    title = "机架",
                    value = if (rackEnabled) "已打开" else "已关闭",
                    note = "给声音润色、录你的音高，还能放音效和伴奏",
                    onClick = onGoRack,
                    onClickLabel = "打开机架",
                )
                if (OfflineConvertFeature.ENTRY_VISIBLE) WorkshopRow(vm, onGoWorkshop)
                RomKeepAliveRow(settingsContext)
            }
        } }

        // ===== 2. 悬浮与快捷（灵动岛 / 音量键） =====
        GlassEntrance(2) { Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
            SectionLabel2("悬浮与快捷")
            Column(Modifier.fillMaxWidth().whaleGroupSurface()) {
                WhaleSwitchRow(
                    title = "灵动岛",
                    checked = islandEnabled,
                    onCheckedChange = { enabled ->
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
                    },
                    // 默认在应用内自动隐藏：开关打开后这里看不到岛，所以说一声它会在哪儿出现。
                    note = if (islandEnabled && islandAutoHide) "离开鲸变后，出现在屏幕顶部" else null,
                )
                if (islandEnabled) {
                    WhaleSwitchRow(
                        title = "在鲸变里自动隐藏",
                        checked = islandAutoHide,
                        onCheckedChange = { enabled ->
                            islandAutoHide = enabled
                            com.rvc.app.island.IslandOverlayService.setAutoHideInApp(settingsContext, enabled)
                        },
                    )
                }
                // T-129：音量键接不接管只看这里选哪种，不再另设开关；选「仅手点」就放手，下面几项随之收起。
                val pickTriggerMode = { picked: String ->
                    islandTriggerMode = com.rvc.app.island.IslandTriggerMode.fromStorage(picked)
                    com.rvc.app.island.IslandOverlayService.setTriggerMode(settingsContext, islandTriggerMode)
                }
                WhaleGroupBlock(last = true) {
                    ChoiceLine("打开方式", SettingChoices.ISLAND_TRIGGER, islandTriggerMode.storageValue, pickTriggerMode)
                }
                AnimatedVisibility(
                    visible = com.rvc.app.island.IslandTriggerPolicy.acceptsVolumeKey(islandTriggerMode),
                    enter = if (motionOff) fadeIn(snap()) else expandVertically() + fadeIn(),
                    exit = if (motionOff) fadeOut(snap()) else shrinkVertically() + fadeOut(),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        WhaleRowDivider()
                        // 【去 AI 味 G2】探测器的原始调试串只给开发者，这里只显示一句人话；接不上时点进通道页去授权。
                        val takeover = UserFacingLabels.takeoverRow(volumeArbiterStatus, islandEnabled)
                        WhaleRow(
                            title = "音量键接管",
                            value = takeover.value,
                            note = takeover.note,
                            onClick = if (takeover.blocked) onGoVmic else null,
                            onClickLabel = "打开通道页授权",
                        )
                        WhaleGroupBlock(last = true) {
                            ChoiceLine("长按或双击哪个键打开", SettingChoices.EXPAND_KEY, volumeExpandKey.storageValue) { value ->
                                val picked = com.rvc.app.hotkey.VolumeKeyStateMachine.Key.fromStorage(value)
                                volumeExpandKey = picked
                                com.rvc.app.hotkey.VolumeKeyTransportController.setExpandKey(settingsContext, picked)
                            }
                            Text("单击照常调音量，不需要无障碍权限。", fontSize = WhaleType.Caption, color = GlassPalette.groupFooterInk())
                        }
                    }
                }
                WhaleRowDivider()
                QuickTileRow { vm.postNotice(it) }
            }
        } }

        // ===== 3. 外观 =====
        GlassEntrance(2) { Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
            SectionLabel2("外观")
            Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.SECTION_SPACING_DP.dp)) {
                ThemeSceneCards(themeMode) { mode -> vm.setGlassThemeMode(mode) }
                Column(Modifier.fillMaxWidth().whaleGroupSurface()) {
                    WhaleSwitchRow(
                        title = "跟随系统",
                        checked = ThemeModePolicy.followsSystem(themeMode),
                        onCheckedChange = { vm.setGlassThemeMode(ThemeModePolicy.afterToggle(it, GlassPalette.themeMode)) },
                    )
                    WhaleGroupBlock {
                        AccentBar(
                            chosen = chosenAccent,
                            photo = photoAccent,
                            skin = skin,
                            onPreview = themeStore::previewAccent,
                            onPick = themeStore::setAccent,
                            onReset = { themeStore.setAccent(Color.Transparent.toArgb()) },
                        )
                    }
                    WhaleRow(
                        title = "照片背景",
                        value = if (customBackground) "已设置" else "未设置",
                        onClick = { photoOpen = !photoOpen },
                        onClickLabel = SettingsGeometry.expandAction(photoOpen, "照片背景"),
                        expanded = photoOpen,
                    )
                    AnimatedVisibility(
                        visible = photoOpen,
                        enter = if (motionOff) fadeIn(snap()) else expandVertically() + fadeIn(),
                        exit = if (motionOff) fadeOut(snap()) else shrinkVertically() + fadeOut(),
                    ) {
                        WhaleGroupBlock {
                            GlassActionButton(if (customBackground) "更换照片" else "选择照片", onClick = { photoPicker.launch(arrayOf("image/*")) })
                            // 淡化只作用在照片上：没有照片时不摆一根拖了没反应的滑杆。滑杆从「字刚好看得清」那里开始，拖到哪都有变化。
                            if (customBackground) {
                                val least = GlassPalette.photoVeilFloor
                                val fade = overlayAlpha.coerceAtLeast(least)
                                val said = "${(fade * 100).roundToInt()}%"
                                WhaleParamLine("淡化", said)
                                WhaleSlider("淡化", fade, said, least..1f, themeStore::setOverlay, step = .01f)
                                GlassActionButton("移除照片", onClick = { themeStore.removePhoto() })
                            }
                        }
                    }
                    WhaleSwitchRow(
                        title = "减弱动效",
                        checked = motionOff,
                        onCheckedChange = { vm.setGlassReduceMotion(it) },
                        last = true,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.padding(horizontal = 4.dp)) { SettingsSubLabel("界面材质") }
                    Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SkinCard("eng", "工程", skin, vm::setGlassSkin)
                        SkinCard("frost", "液态玻璃", skin, vm::setGlassSkin)
                        SkinCard("clay", "哑光", skin, vm::setGlassSkin)
                    }
                    // 材质档自动定。只有卡片变成纯色时才说一句为什么；其余几档看上去就是选的那种，只有开发者需要知道。
                    if (developerUnlocked || GlassPalette.flatMaterial()) {
                        Text(MaterialTierPolicy.caption(GlassPalette.material), Modifier.padding(horizontal = 4.dp), fontSize = WhaleType.Caption, color = GlassPalette.groupFooterInk())
                    }
                }
            }
        } }

        // ===== 4. 引擎与资源 =====
        StagedPart(built, 1) { GlassEntrance(3) {
            Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
                SectionLabel2("引擎与资源")
                Column(Modifier.fillMaxWidth().whaleGroupSurface()) {
                    WhaleGroupBlock {
                        SettingsSection("处理档位") {
                            Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (tier in EngineSettingsCopy.tiers) M3EngineChoice(tier.pref, tier.title, null, nativeTier, vm::setNativeTier, Modifier.weight(1f))
                            }
                            Text(EngineSettingsCopy.tierLine(nativeTier), fontSize = WhaleType.Caption, color = GlassPalette.groupFooterInk())
                        }
                    }
                    // 缺的时候只有一个下载按钮；一个个下、从手机里选，都收在「手动分别导入」里。齐了只留一行，点开能重新导入。
                    val lacking = MissingModels.missing(baseModelStatus)
                    val download = EngineSettingsCopy.download(lacking, aiDenoiseMissing)
                    val foldManual = { manualOpen = !manualOpen }
                    // 正在下的是不是新耳朵：是的话，进度写在它自己那一行下面。
                    val earWork = resourceWork?.takeIf { it.kind == NativeBaseModels.Kind.STREAM_EAR }
                    val earBusy = downloading && earWork?.running == true
                    WhaleRow(
                        title = "必备资源",
                        value = EngineSettingsCopy.resourceState(lacking, aiDenoiseMissing),
                        onClick = foldManual.takeIf { download == null },
                        onClickLabel = SettingsGeometry.expandAction(manualOpen, "必备资源"),
                        expanded = manualOpen.takeIf { download == null },
                    )
                    if (download != null) {
                        WhaleGroupBlock {
                            if (downloading && !earBusy) {
                                LiveProgress { downloadProgress }
                                LiveLine({ downloadState }, idle = "正在处理…")
                            }
                            WhaleButton(
                                if (downloading && !earBusy) "下载中…" else download,
                                onClick = { vm.downloadAllRequiredBaseModels() },
                                Modifier.fillMaxWidth(),
                                tier = WhaleButtonTier.LARGE,
                                style = WhaleButtonStyle.PRIMARY,
                                enabled = !downloading,
                            )
                        }
                        WhaleRow(
                            title = "手动分别导入",
                            onClick = foldManual,
                            onClickLabel = SettingsGeometry.expandAction(manualOpen, "手动分别导入"),
                            expanded = manualOpen,
                        )
                    }
                    AnimatedVisibility(
                        visible = manualOpen,
                        enter = if (motionOff) fadeIn(snap()) else expandVertically() + fadeIn(),
                        exit = if (motionOff) fadeOut(snap()) else shrinkVertically() + fadeOut(),
                    ) {
                        WhaleGroupBlock {
                            Column {
                                for (kind in MissingModels.required(baseModelStatus)) {
                                    NativeBaseModelRow(
                                        status = baseModelStatus,
                                        kind = kind,
                                        downloading = downloading,
                                        onDownload = { vm.downloadBaseModel(kind) },
                                        onImport = { importingBaseModelKind = kind; baseModelPicker.launch(arrayOf("*/*")) },
                                    )
                                }
                            }
                            // 齐了以后重新导入，进度只能写在这里。
                            if (downloading && download == null && !earBusy) {
                                LiveProgress { downloadProgress }
                                LiveLine({ downloadState }, idle = "正在处理…")
                            }
                        }
                    }
                    // 不是必备的，所以排在最后。没有模型时只给下载，不摆一个拨了没用的开关。
                    val earNote = EngineSettingsCopy.earNote(baseModelStatus.earReady, earMode, nativeTier)
                    val earFailure = earWork?.failure.takeIf { !earBusy }
                    val earTail = earBusy || earFailure != null
                    if (baseModelStatus.earReady) {
                        WhaleSwitchRow(
                            title = EngineSettingsCopy.EAR,
                            checked = EngineSettingsCopy.earOn(earMode),
                            onCheckedChange = { vm.setStreamEar(EngineSettingsCopy.earMode(it)) },
                            note = earNote,
                            last = !earTail,
                        )
                    } else {
                        WhaleRow(
                            title = EngineSettingsCopy.EAR,
                            value = if (earBusy) "处理中…" else EngineSettingsCopy.earDownload(),
                            note = earNote,
                            onClick = { vm.downloadBaseModel(NativeBaseModels.Kind.STREAM_EAR) }.takeIf { !downloading },
                            onClickLabel = "下载流式新耳朵",
                            last = !earTail,
                        )
                    }
                    if (earTail) WhaleGroupBlock(last = true) {
                        if (earBusy) {
                            LiveProgress { downloadProgress }
                            LiveLine({ downloadState }, idle = "正在处理…")
                        }
                        earFailure?.let { Text(it, fontSize = WhaleType.Caption, color = GlassPalette.Ink2) }
                    }
                }
            }
        } }

        if (showQnnLicense) {
            val context = androidx.compose.ui.platform.LocalContext.current
            // 【第四波 7b】统一弹窗：「不同意」在左、「同意并下载」在右；许可 PDF 为整行按钮。
            WhaleDialog(
                title = "高通 AI Stack 许可",
                message = "NPU 组件由高通提供，按高通的许可使用。点「同意并下载」后，才开始从官方源下载。",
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

        // ===== 5. 诊断（运行数据：有界、可关闭；用户点了上传并确认才会传出去） =====
        StagedPart(built, 2) { GlassEntrance(4) { Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
            SectionLabel2("诊断")
            val telemetryEnabled by vm.telemetryEnabled.collectAsStateWithLifecycle()
            var reportMoreOpen by remember { mutableStateOf(false) }
            var audioTelemetryLine by remember { mutableStateOf(com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.compactStatusLine()) }
            var uiTelemetryLine by remember { mutableStateOf(UiFrameTracker.shared.compactStatusLine()) }
            // 两行原始读数只给开发者看；设置页看得见时每秒刷新，切到其它 Tab / 后台即暂停。
            if (developerUnlocked) LaunchedEffect(telemetryEnabled, lifecycleOwner) {
                lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    while (true) {
                        audioTelemetryLine = com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.compactStatusLine()
                        uiTelemetryLine = UiFrameTracker.shared.compactStatusLine()
                        kotlinx.coroutines.delay(1000)
                    }
                }
            }
            Column(Modifier.fillMaxWidth().whaleGroupSurface()) {
                WhaleSwitchRow(
                    title = "记录运行数据",
                    checked = telemetryEnabled,
                    onCheckedChange = vm::setTelemetryEnabled,
                    note = "只存在这台手机上，你不点上传就不会传出去",
                )
                WhaleGroupBlock {
                    if (developerUnlocked) {
                        LiveLine({ audioTelemetryLine }, color = GlassPalette.Ink2)
                        LiveLine({ uiTelemetryLine })
                    }
                    ReportUploadBlock(vm)
                }
                WhaleRow(
                    title = "其他",
                    note = "保存到手机、复制、分享、清空",
                    onClick = { reportMoreOpen = !reportMoreOpen },
                    onClickLabel = SettingsGeometry.expandAction(reportMoreOpen, "诊断报告的其他操作"),
                    last = !reportMoreOpen,
                    expanded = reportMoreOpen,
                )
                AnimatedVisibility(
                    visible = reportMoreOpen,
                    enter = if (motionOff) fadeIn(snap()) else expandVertically() + fadeIn(),
                    exit = if (motionOff) fadeOut(snap()) else shrinkVertically() + fadeOut(),
                ) { WhaleGroupBlock(last = true) {
                    ReportKeepRow(vm)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlassSmallActionButton(
                            text = "分享诊断报告",
                            onClick = {
                                vm.withReport { report ->
                                    val ok = RvcDiagnostics.exportTelemetryMarkdown(settingsContext, report)
                                    vm.postNotice(if (ok) "诊断报告已复制，也可以直接分享文件" else "诊断报告导出失败，请重试")
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        GlassSmallActionButton(
                            text = "清空记录",
                            onClick = {
                                vm.resetTelemetrySamples()
                                audioTelemetryLine = com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.compactStatusLine()
                                uiTelemetryLine = UiFrameTracker.shared.compactStatusLine()
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                } }
            }
        } } }

        // ===== 6. 关于与更新 =====
        StagedPart(built, 3) { GlassEntrance(4) { Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
            SectionLabel2("关于")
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
            // 没有 Root 也能用全部功能：没拿到时不摆一行「未获取」，免得让人以为缺了什么。
            val rooted = UserFacingLabels.hasRoot(rootType)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .whaleGroupSurface()
                    .padding(horizontal = SettingsGeometry.CARD_PADDING_DP.dp),
            ) {
                // 应用内更新：检查 → 更新说明 → 下载（多镜像 + SHA-256）→ 系统安装器
                UpdateRow(vm)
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
                GlassInfoRow("更新日志", "在 GitHub 查看", onClick = {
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
                VersionRow("${vm.core.appVersionName()} · ${BuildConfig.GIT_BUILD_METADATA}", developerShown) { vm.setDeveloperOptionsShown(true) }
                DeviceSpecRow(
                    label = "处理器",
                    value = socDisplay,
                    badge = socCode.takeIf { developerUnlocked },
                    last = !rooted && !developerUnlocked,
                )
                if (rooted || developerUnlocked) {
                    DeviceSpecRow(
                        label = "Root 权限",
                        value = UserFacingLabels.rootLabel(rootType),
                        statusOk = rooted,
                        last = true,
                    )
                }
            }

            // ===== 6.1 上次安装中断留下的旧文件：没有就完全不渲染 =====
            if (retainedSummary.names.isNotEmpty()) {
                val retainedMb = retainedSummary.totalBytes / (1024 * 1024)
                Column(Modifier.fillMaxWidth().whaleGroupSurface()) {
                    WhaleRow(
                        title = "上次安装中断留下的文件",
                        value = "清理",
                        note = "${retainedSummary.count} 份，约 $retainedMb MB",
                        onClick = { confirmPurge = true },
                        onClickLabel = "清理这些文件",
                        last = true,
                    )
                }

                if (confirmPurge) {
                    // 【第四波 7b】「取消」在左，「确认清理」在右并用危险红色。
                    WhaleDialog(
                        title = "清理这些文件？",
                        message = "它们是上次安装中断时留下的旧文件，删掉不影响现在的音色。",
                        onDismissRequest = { confirmPurge = false },
                        secondary = WhaleDialogAction("取消") { confirmPurge = false },
                        primary = WhaleDialogAction("确认清理", danger = true) {
                            confirmPurge = false
                            vm.purgeRetainedSharedTransactions()
                        },
                    )
                }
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
                    message = "鲸变以 GPL-3.0 开源。音色权重和训练语料按各自的许可与署名要求使用。",
                    onDismissRequest = { showOpenSourceNotices = false },
                    secondary = WhaleDialogAction("关闭") { showOpenSourceNotices = false },
                ) {
                    // 屏幕矮的时候只有名单能滚，下面三个按钮一直在。
                    Text(
                        modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        text = "用到的开源项目和素材：\n" +
                            "• 鲸变：GPL-3.0-only\n" +
                            "• ONNX Runtime / Oboe / DPDFNet (MIT / Apache-2.0)\n" +
                            "• RNNoise (BSD-3-Clause)\n" +
                            "• Capsule / Haze / Miuix / Backdrop / MaterialKolor (Apache-2.0)\n" +
                            "• Shizuku (Apache-2.0)\n" +
                            "• MicMask (GPL-3.0)，移植了部分代码\n" +
                            "• 流式新耳朵：CC BY-SA 4.0，要用才下载；以 ContentVec (MIT) 为底重新训练，语料是 AISHELL-3、AliMeeting 和 FLEURS\n" +
                            "• RMVPE / CAM++ (Apache-2.0)\n" +
                            "• FCPE / AstraF0 / Silero VAD / GTCRN (MIT)\n" +
                            "• 两个试机音色：MIT（音來 YinLai），训练素材由 Qwen3-TTS (Apache-2.0) 生成\n" +
                            "• 旧版本里的 VCTK 音色：Apache-2.0（Nekochu），训练语料是 CSTR VCTK Corpus (CC-BY-4.0)\n" +
                            "• 安装包里没有高通 NPU 组件等专有库。",
                        fontSize = WhaleType.Caption,
                        lineHeight = 18.sp,
                        color = GlassPalette.Ink2,
                    )
                    WhaleButton(
                        "查看 GPL-3.0 许可证全文",
                        onClick = { openUrl("https://github.com/weijievpl/whale-vc/blob/main/LICENSE") },
                        Modifier.fillMaxWidth(),
                        tier = WhaleButtonTier.LARGE,
                    )
                    WhaleButton(
                        "查看完整的第三方声明",
                        onClick = { openUrl("https://github.com/weijievpl/whale-vc/blob/main/THIRD_PARTY_NOTICES.md") },
                        Modifier.fillMaxWidth(),
                        tier = WhaleButtonTier.LARGE,
                    )
                }
            }
        } } }

        // ===== 7. 开发者选项（没开过就整组不摆；默认折叠，展开后先是四组，各自再点开才渲染） =====
        if (developerShown) StagedPart(built, 4) { GlassEntrance(4) {
            Column(verticalArrangement = Arrangement.spacedBy(SettingsGeometry.GROUP_LABEL_SPACING_DP.dp)) {
                SectionLabel2("开发者选项")
                Column(Modifier.fillMaxWidth().whaleGroupSurface()) {
                    WhaleRow(
                        title = "实验和调试",
                        note = if (developerUnlocked) "展开期间，其他页面也会显示原始读数" else "平时不用动，改乱了声音可能变差",
                        onClick = { DeveloperMode.toggle() },
                        onClickLabel = SettingsGeometry.expandAction(developerUnlocked, "开发者选项"),
                        last = !developerUnlocked,
                        expanded = developerUnlocked,
                    )
                    if (developerUnlocked) {
                        var openGroups by remember { mutableStateOf(DeveloperGroups.NONE_OPEN) }
                        val flip = { group: DeveloperGroups.Group -> openGroups = DeveloperGroups.toggled(openGroups, group) }
                        DeveloperFold(DeveloperGroups.Group.WATCH, "延迟、引擎状态、声码器测速", openGroups, flip) {
                            AllFilesRow(settingsContext)
                            // 每段时长直接取引擎档位，和引擎启动时用的是同一个映射。
                            val tierSpec = com.rvc.app.nativeengine.NativeEngineConfig.Tier.fromPref(nativeTier)
                            var latencyOpen by remember { mutableStateOf(false) }
                            LatencyRow(latencyMs, { lastBlockMs }, open = latencyOpen, onToggle = { latencyOpen = !latencyOpen })
                            AnimatedVisibility(
                                visible = latencyOpen,
                                enter = if (motionOff) fadeIn(snap()) else expandVertically() + fadeIn(),
                                exit = if (motionOff) fadeOut(snap()) else shrinkVertically() + fadeOut(),
                            ) {
                                WhaleGroupBlock {
                                    LatencyTimeline(blockMs = tierSpec.blockMs, lastBlockMs = { lastBlockMs })
                                    Text("示意图，实际还要加上手机系统的缓冲", fontSize = WhaleType.Caption, color = GlassPalette.groupFooterInk())
                                    LatencyMeterBlock(vm)
                                }
                            }
                            DeveloperFoldBody {
                                SettingsSection("引擎状态") {
                                    LiveLine(
                                        { nativePerf },
                                        color = GlassPalette.OkInk,
                                        idle = if (halActive) "正在读取性能统计…" else "未运行",
                                        idleColor = GlassPalette.Ink3,
                                    )
                                }
                                SettingsSection("声码器测速") { G0BenchBlock(vm) }
                                if (BuildConfig.DEBUG) {
                                    // 调试面板的入口在这里（仅调试包）。
                                    GlassSmallActionButton("打开调试面板", onClick = { showOpenSourceNotices = false; onOpenDebug() }, modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }
                        DeveloperFold(DeveloperGroups.Group.ENGINE, "音高、接缝、NPU、可选资源、内置音色源", openGroups, flip) {
                            DeveloperFoldBody {
                                val offersQuality = remember(nativeTier) { EngineSettingsCopy.offersQuality(com.rvc.app.nativeengine.QnnPack.deviceSoc(), nativeTier) }
                                if (offersQuality) SettingsSwitchRow(
                                    title = "高音质档（长上下文）",
                                    subtitle = "长音和连音更顺；再晚约 0.3 秒，更费电，每个音色多占约 120 MB",
                                    checked = EngineSettingsCopy.usesQuality(nativeTier),
                                    onCheckedChange = { vm.setNativeTier(EngineSettingsCopy.qualityPref(it)) },
                                )
                                SettingsSection("音高算法") {
                                    val astraFirst by vm.astraFirst.collectAsStateWithLifecycle()
                                    val pitchInUse by vm.f0Backend.collectAsStateWithLifecycle()
                                    val bigCores = com.rvc.app.nativeengine.F0Choice.bigCores
                                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        for (pair in EngineSettingsCopy.pitches.chunked(2)) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                for ((key, label) in pair) {
                                                    M3EngineChoice(key, label, EngineSettingsCopy.pitchNote(key, bigCores, astraFirst), nativeF0Backend, vm::setF0Backend, Modifier.weight(1f))
                                                }
                                            }
                                        }
                                    }
                                    Text(EngineSettingsCopy.pitchLine(baseModelStatus.pitch, pitchInUse), fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
                                    EngineSettingsCopy.pitchToFetch(baseModelStatus.pitch, baseModelStatus.pitchReady)?.let { kind ->
                                        GlassSmallActionButton(
                                            if (downloading) "处理中" else "下载 ${kind.title}（${MissingModels.megabytes(listOf(kind))} MB）",
                                            onClick = { vm.downloadBaseModel(kind) },
                                        )
                                    }
                                    SettingsSwitchRow(
                                        title = "自动时先用新算法",
                                        subtitle = if (astraFirst) "「自动」先用 ${com.rvc.app.nativeengine.F0Core.ASTRA.label}，没有它再照旧；下次开启变声生效" else "默认：「自动」照旧，不碰 ${com.rvc.app.nativeengine.F0Core.ASTRA.label}",
                                        checked = astraFirst,
                                        onCheckedChange = vm::setAstraFirst,
                                    )
                                }
                                SettingsSection("流式新耳朵（实验 / 影子对照）") {
                                    // 和「引擎与资源」里的开关是同一个值，哪边改了另一边都跟着变。
                                    ChoiceLine("识别说话内容", SettingChoices.streamEar(baseModelStatus.earReady), earMode.key) { vm.setStreamEar(StreamEarMode.of(it)) }
                                    Text("只支持标准档和 RVC v2 音色，下次开启变声生效。", fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
                                }
                                SettingsSection("接缝处理") {
                                    Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        M3EngineChoice("AUTO", "自动", "默认", spliceMode, vm::setSpliceMode, Modifier.weight(1f))
                                        M3EngineChoice("FIXED_FADE", "固定淡化", "50ms", spliceMode, vm::setSpliceMode, Modifier.weight(1f))
                                        M3EngineChoice("SOLA", "波形对齐", "可选", spliceMode, vm::setSpliceMode, Modifier.weight(1f))
                                    }
                                }
                                SettingsSection("可选资源") {
                                    Column {
                                        for (kind in MissingModels.optional(baseModelStatus)) {
                                            NativeBaseModelRow(
                                                status = baseModelStatus,
                                                kind = kind,
                                                downloading = downloading,
                                                onDownload = { vm.downloadBaseModel(kind) },
                                                onImport = { importingBaseModelKind = kind; baseModelPicker.launch(arrayOf("*/*")) },
                                            )
                                        }
                                    }
                                    // 大的有一百多 MB，走到哪了要写在手边，别处那一条这时不在屏幕上。
                                    if (downloading) {
                                        LiveProgress { downloadProgress }
                                        LiveLine({ downloadState }, idle = "正在处理…")
                                    }
                                    val importMessage = importResult
                                    if (!downloading && !importMessage.isNullOrBlank()) {
                                        Text(importMessage, fontSize = WhaleType.Micro, color = GlassPalette.Ink3)
                                    }
                                }
                                WhaleHairline()
                                // 芯片用不了 NPU 时只说这一句；只有换机恢复来的开关还开着，才留着让人关掉。
                                val npuCapable = remember { com.rvc.app.nativeengine.QnnPack.deviceArch() != null }
                                SettingsSection("NPU 加速") {
                                    LiveLine({ qnnStatus }, fontSize = WhaleType.Caption)
                                    if (qnnBusy) {
                                        LiveProgress { qnnProgress }
                                        LiveLine({ "$qnnProgress%" })
                                    }
                                    if (npuCapable || qnnEnabled) SettingsSwitchRow(
                                        title = "用 NPU 变声",
                                        subtitle = if (qnnEnabled) "用不了时自动改用 CPU" else "先同意许可并下载组件",
                                        checked = qnnEnabled,
                                        onCheckedChange = { vm.setQnnEnabled(it) },
                                        last = true,
                                    )
                                    if (npuCapable) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            GlassSmallActionButton(if (qnnBusy) "下载中…" else if (qnnConsent) "下载或更新组件" else "阅读许可并下载",
                                                onClick={ if (!qnnBusy) { if (qnnConsent) vm.acceptQnnLicenseAndDownload() else showQnnLicense = true } }, modifier=Modifier.weight(1f))
                                            GlassSmallActionButton("删除组件", onClick={ if (!qnnBusy) vm.deleteQnnComponents() }, modifier=Modifier.weight(1f))
                                        }
                                        // T-108 N1：失败按类别冷却（不支持 24 h、临时错误指数退避）；这里随时可清除并重新尝试。
                                        GlassSmallActionButton("清掉失败记录，重新尝试", onClick={ if (!qnnBusy) vm.clearQnnFailures() }, modifier=Modifier.fillMaxWidth())
                                        Text("组件由高通提供，同意许可后才从官方源下载。", fontSize = WhaleType.Caption, color = GlassPalette.groupFooterInk())
                                    }
                                }
                                WhaleHairline()
                                LiveTail19Switch(vm)
                                WhaleHairline()
                                Row(
                                    Modifier.fillMaxWidth()
                                        .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
                                        .clip(WhaleRadius.Small)
                                        .semantics { stateDescription = SettingsGeometry.expandState(developerSourceOpen) }
                                        .clickable(onClickLabel = SettingsGeometry.expandAction(developerSourceOpen, "内置音色源"), role = Role.Button) { developerSourceOpen = !developerSourceOpen },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    // 【第四波 8c】矢量展开 / 收起箭头，不再依赖字体里的 ⌄ › 字符。
                                    WhaleGlyphIcon(if (developerSourceOpen) WhaleGlyph.EXPAND else WhaleGlyph.FORWARD, tint = GlassPalette.PrimaryInk, size = 14.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text("内置音色源", fontSize = WhaleType.Callout, color = GlassPalette.PrimaryInk, fontWeight = FontWeight(600))
                                    Spacer(Modifier.weight(1f))
                                    Text("仅供调试", color = GlassPalette.Ink3, fontSize = WhaleType.Micro)
                                }
                                AnimatedVisibility(developerSourceOpen) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        SettingsSubLabel("自定义 GitHub 音色源")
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
                                                    vm.postNotice("内置音色源已保存")
                                                } else vm.postNotice("地址无效，请填写 owner/repo 或 https 开头的地址")
                                            }, modifier = Modifier.weight(1f))
                                            GlassSmallActionButton("恢复默认", onClick = {
                                                developerGithubCatalog = ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL
                                                AppPrefs.of(settingsContext, PrefStore.MAIN).edit()
                                                    .putString(PREF_GITHUB_CATALOG, developerGithubCatalog).apply()
                                                vm.postNotice("已恢复官方音色源")
                                            }, modifier = Modifier.weight(1f))
                                        }
                                    }
                                }
                            }
                        }
                        // 【性能 P5–P7】推理调度 A/B 开关：下次开启变声时生效。
                        DeveloperFold(DeveloperGroups.Group.SCHEDULE, "线程放在哪些核上，发烫时怎么省", openGroups, flip) {
                            DeveloperFoldBody(spacing = 8) { InferenceScheduleSwitches() }
                        }
                        // 【声学 A 批】去电音 A/B 开关。
                        DeveloperFold(DeveloperGroups.Group.SOUND, "每一项都能退回旧算法，方便对着听", openGroups, flip) {
                            DeveloperFoldBody(spacing = 8) {
                                AcousticTuningSwitches()
                                ComfortZoneSwitches(vm)
                            }
                        }
                        WhaleRow(
                            title = "隐藏开发者选项",
                            note = "改过的开关照旧生效；连点 7 次版本号能再打开",
                            onClick = { vm.setDeveloperOptionsShown(false) },
                            onClickLabel = "收起并隐藏这一组",
                            last = true,
                        )
                    }
                }
            }
        } }
    }
}

/** 开发者选项里的一组：平时只占一行，点开才搭里面的东西；收起不动任何开关。 */
@Composable
private fun DeveloperFold(
    group: DeveloperGroups.Group,
    note: String,
    openGroups: Set<DeveloperGroups.Group>,
    onToggle: (DeveloperGroups.Group) -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val still = LocalGlassReduceMotion.current
    val open = group in openGroups
    WhaleRow(
        title = group.title,
        note = note,
        onClick = { onToggle(group) },
        onClickLabel = SettingsGeometry.expandAction(open, group.title),
        expanded = open,
    )
    AnimatedVisibility(
        visible = open,
        enter = if (still) fadeIn(snap()) else expandVertically() + fadeIn(),
        exit = if (still) fadeOut(snap()) else shrinkVertically() + fadeOut(),
    ) {
        Column(Modifier.fillMaxWidth()) {
            content()
            WhaleRowDivider()
        }
    }
}

/** 一组里自己不带左右留白的控件，统一在这里留。 */
@Composable
private fun DeveloperFoldBody(spacing: Int = 10, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(SettingsGeometry.CARD_PADDING_DP.dp),
        verticalArrangement = Arrangement.spacedBy(spacing.dp),
        content = content,
    )
}

/** 「变声工坊」这一行：转换进度一秒变几次，只重组这一行。 */
@Composable
private fun WorkshopRow(vm: RvcViewModel, onOpen: () -> Unit) {
    val state by vm.offlineConvert.collectAsStateWithLifecycle()
    WhaleRow(
        title = "变声工坊",
        value = workshopRowValue(state),
        note = "给录好的音频、视频变声，再存成文件",
        onClick = onOpen,
        onClickLabel = "打开变声工坊",
    )
}

@Composable
private fun NativeBaseModelRow(
    status: RvcViewModel.BaseModelStatus,
    kind: NativeBaseModels.Kind,
    downloading: Boolean,
    onDownload: () -> Unit,
    onImport: () -> Unit,
) {
    val offer = MissingModels.offer(status, kind)
    Row(
        // 组内只有一层底面：资源行直接铺在分组卡上，不再给每行套一个灰框。
        modifier = Modifier.fillMaxWidth().heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(kind.title, fontSize = WhaleType.Body, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR), color = GlassPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(MissingModels.use(kind), fontSize = WhaleType.Caption, color = GlassPalette.Ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        WhaleStatusTag(MissingModels.tag(status, kind), if (MissingModels.ready(status, kind)) WhaleTone.OK else WhaleTone.WARN)
        if (offer != null) GlassSmallActionButton(if (downloading) "处理中" else offer, onDownload)
        GlassSmallActionButton(if (offer != null) "导入" else "重新导入", onImport)
    }
}

/** 几样挑一样的一行，见 [SettingChoices]。说明只写选中的那一样，换了就跟着换。 */
@Composable
private fun ChoiceLine(title: String, options: List<SettingChoice>, selected: String, onSelect: (String) -> Unit) {
    val at = options.indexOfFirst { it.value == selected }
    val scale = LocalDensity.current.fontScale
    val words: @Composable (Modifier) -> Unit = { each ->
        Column(each.semantics(mergeDescendants = true) { }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR))
            options.getOrNull(at)?.let { Text(it.note, fontSize = WhaleType.Caption, color = GlassPalette.Ink2) }
        }
    }
    val pick: @Composable (Modifier) -> Unit = { each ->
        WhaleSegmentedControl(options.map { it.label }, at, { onSelect(options[it].value) }, each, role = Role.RadioButton, folds = true, onClickLabel = { "${title}换成「$it」" })
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (SettingChoices.fitsBeside(maxWidth.value, title, options, scale)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(SettingChoices.GAP_DP.dp)) {
                words(Modifier.weight(1f))
                pick(Modifier.width(SettingChoices.controlWidthDp(options, scale).dp))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                words(Modifier.fillMaxWidth())
                pick(Modifier)
            }
        }
    }
}

@Composable
private fun M3EngineChoice(
    value: String,
    title: String,
    /** 名字说不清的才补一行小字。 */
    detail: String?,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = value == selected
    val haptics = rememberWhaleHaptics()
    val shape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Column(
        modifier = modifier
            .clip(shape)
            // 【去 AI 味 G2】选中 = 中性实底 + 正文黑加粗；未选 = 发丝描边。不再用主色粉底与细红描边。
            .background(if (active) GlassPalette.neutralFill() else androidx.compose.ui.graphics.Color.Transparent)
            .border(if (active) 0.dp else 0.8.dp, if (active) androidx.compose.ui.graphics.Color.Transparent else GlassPalette.rowDivider(), shape)
            // 阶段 2-3：单选组语义（读屏报告「已选中」）。两行字也只占 40dp，热区由 Compose 补到 48dp。
            .heightIn(min = WhaleDialogPolicy.SLOT_DP.dp)
            .selectable(selected = active, role = Role.RadioButton) {
                haptics.picked(already = active)
                onSelect(value)
            }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        Text(title, maxLines = 1, fontSize = WhaleType.Caption, color = if (active) GlassPalette.Ink else GlassPalette.Ink2,
            fontWeight = FontWeight(if (active) WhaleGroupPolicy.WEIGHT_STRONG else WhaleGroupPolicy.WEIGHT_REGULAR))
        detail?.let { Text(it, fontSize = WhaleType.Micro, color = GlassPalette.Ink2, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

/** 各家系统防止后台被关掉的做法：「常用」里的最后一行，点开再看步骤。 */
@Composable
private fun RomKeepAliveRow(context: android.content.Context) {
    val guide = remember { RomAdaptationHelper.guide(android.os.Build.MANUFACTURER, android.os.Build.BRAND) }
    val still = LocalGlassReduceMotion.current
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        WhaleRow(
            title = "防止后台被关掉",
            onClick = { open = !open },
            onClickLabel = SettingsGeometry.expandAction(open, "设置步骤"),
            expanded = open,
            last = true,
        )
        AnimatedVisibility(
            visible = open,
            enter = if (still) fadeIn(snap()) else expandVertically() + fadeIn(),
            exit = if (still) fadeOut(snap()) else shrinkVertically() + fadeOut(),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(start = SettingsGeometry.CARD_PADDING_DP.dp, end = SettingsGeometry.CARD_PADDING_DP.dp, bottom = SettingsGeometry.CARD_PADDING_DP.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(guide.family.displayName, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
                guide.steps.forEachIndexed { index, step ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                        Text("${index + 1}.", fontSize = WhaleType.Caption, color = GlassPalette.Ink2, style = WhaleType.Tabular)
                        Text(step, modifier = Modifier.weight(1f), fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
                    }
                }
                GlassSmallActionButton("去设置", onClick = {
                    if (!RomAdaptationHelper.open(context)) {
                        android.widget.Toast.makeText(context, "没能打开系统设置，请在应用信息里允许鲸变后台运行", android.widget.Toast.LENGTH_LONG).show()
                    }
                })
            }
        }
    }
}

/** 全站唯一还用得上「全部文件访问」的地方：把调试文件写到手机存储。变声、导入音色、分享诊断报告都不需要它。 */
@Composable
private fun AllFilesRow(context: android.content.Context) {
    var granted by remember { mutableStateOf(AppPermissions.allFiles(context)) }
    LifecycleResumeEffect(context) {
        granted = AppPermissions.allFiles(context)
        onPauseOrDispose { }
    }
    WhaleRow(
        title = "全部文件访问",
        value = if (granted) "已授权" else "未授权",
        note = "只有想在手机存储里直接找到调试文件时才需要",
        onClick = { AppPermissions.openAllFiles(context) },
        onClickLabel = "打开系统设置",
    )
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
            modifier = Modifier.fillMaxWidth().heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp).padding(vertical = WhaleGroupPolicy.ROW_PADDING_V_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                fontSize = WhaleType.Body,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR),
                maxLines = 1,
            )
            Spacer(Modifier.width(10.dp))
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
                WhaleStatusTag(badge, WhaleTone.NEUTRAL)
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
    val haptics = rememberWhaleHaptics()
    val press = remember { MutableInteractionSource() }
    Column(Modifier.fillMaxWidth()) {
        Row(
            // 与分组列表的开关行（WhaleSwitchRow）同一套：整行可点、整行是读屏唯一的开关，行高由文字决定。
            modifier = Modifier.fillMaxWidth()
                .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
                .toggleable(
                    value = checked,
                    interactionSource = press,
                    indication = null,
                    role = Role.Switch,
                    onValueChange = { on ->
                        haptics.toggled(on)
                        onCheckedChange(on)
                    },
                )
                .padding(vertical = WhaleGroupPolicy.ROW_PADDING_V_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR))
                // 【去 AI 味 G2】副标题只写会变化的状态或后果；没有就不渲染。
                subtitle?.let { Text(it, fontSize = WhaleType.Caption, color = GlassPalette.Ink2, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
            Spacer(Modifier.width(10.dp))
            Box(Modifier.clearAndSetSemantics { }) {
                GlassSwitch(on = checked, press = press, onChange = null)
            }
        }
        if (!last) WhaleHairline()
    }
}

/** T-116：高精度实验（末级 19 层 FP32）。副标题只写当前音色的真实状态；不满足条件时打不开，并给出原因。 */
@Composable
private fun LiveTail19Switch(vm: RvcViewModel) {
    val enabled by vm.liveTail19Enabled.collectAsStateWithLifecycle()
    val npuOn by vm.qnnEnabledSetting.collectAsStateWithLifecycle()
    val status by vm.tail19Status.collectAsStateWithLifecycle()
    val roleId by vm.currentRoleId.collectAsStateWithLifecycle()
    val tier by vm.nativeTierSetting.collectAsStateWithLifecycle()
    val building by vm.tail19Building.collectAsStateWithLifecycle()
    LaunchedEffect(roleId, tier, building) { if (!building) vm.refreshTail19Status() }
    SettingsSwitchRow(
        title = com.rvc.app.nativeengine.LivePrecisionPolicy.TITLE,
        subtitle = com.rvc.app.nativeengine.LivePrecisionPolicy.subtitle(enabled, npuOn, status),
        checked = enabled,
        onCheckedChange = vm::setLiveTail19,
        last = true,
    )
}

/** 收不收进音色的音域，和它要用的参考音高怎么来（T-219）。 */
@Composable
private fun ComfortZoneSwitches(vm: RvcViewModel) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { AppPrefs.main(context) }
    var rangeMap by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_RANGE_MAP, true))
    }
    var referenceAuto by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_REFERENCE_AUTO, false))
    }
    SettingsSwitchRow(
        title = "音域映射总开关",
        subtitle = if (rangeMap) "按你的音高把起伏收进音色的常用音域；开始变声时没开的，打开后要等下次开启" else "对照：只做整体移调（旧行为）",
        checked = rangeMap,
        onCheckedChange = { on ->
            rangeMap = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_RANGE_MAP, on).apply()
            // 关掉马上就不收了；开始变声时关着的话，引擎那一头要下次开启才打开，标定卡上照回执说。
            vm.zoneSwitched()
        },
    )
    SettingsSwitchRow(
        title = "自动采用测出来的参考音高",
        subtitle = if (referenceAuto) "把握大的直接写进音色；把握不大的仍然只给你看" else "默认关：手机测出来的只给你看，点了「使用」才算数",
        checked = referenceAuto,
        onCheckedChange = { on ->
            referenceAuto = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_REFERENCE_AUTO, on).apply()
        },
    )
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
    var nativeHotPath by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_NATIVE_HOTPATH, true))
    }
    var realConsonants by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_UVB, false))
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
    var rackPlayback by remember {
        mutableStateOf(
            prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_RACK_PLAYBACK, true) &&
                !prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_RACK_OVERLOADED, false),
        )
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
    var octaveEar by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_OCTAVE_EAR, true))
    }
    var roomGate by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_ROOM_GATE, true))
    }
    SettingsSwitchRow(
        title = "播放端拐点限幅",
        subtitle = if (kneeLimiter) "−3dBFS 以下完全透明，只压过响的部分，即时生效" else "对照：全程 tanh 软削（旧行为）",
        checked = kneeLimiter,
        onCheckedChange = { on ->
            kneeLimiter = on
            AudioMixBus.playbackLimiter.enabled = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_PLAYBACK_KNEE_LIMITER, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "输出重采样三次插值",
        subtitle = if (cubicResample) "40k / 32k 模型升到 48k 时用 4 点三次插值，高频毛刺更少，即时生效" else "对照：2 点线性插值（旧行为）",
        checked = cubicResample,
        onCheckedChange = { on ->
            cubicResample = on
            RvcResampler.cubicEnabled = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_CUBIC_RESAMPLE, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "逐样本计算交给 C++",
        subtitle = when {
            !nativeHotPath -> "对照：Kotlin 实现（旧行为）"
            com.rvc.app.nativeengine.WhaleHotPath.unavailable -> "C++ 在这台手机上没能启用，正在用 Kotlin，原因见诊断报告"
            else -> "重采样、拼接、音量包络和部分频谱整块用 C++ 计算，声音与 Kotlin 一致，即时生效"
        },
        checked = nativeHotPath,
        onCheckedChange = { on ->
            nativeHotPath = on
            com.rvc.app.nativeengine.WhaleHotPath.enabled = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_NATIVE_HOTPATH, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "辅音与呼吸用真声（实验）",
        subtitle = when {
            !realConsonants -> "默认：全部由模型合成"
            com.rvc.app.nativeengine.UvbBlend.unavailable -> "C++ 在这台手机上没能启用，声音仍全部由模型合成，原因见诊断报告"
            else -> "s、sh、k 和换气声的高频换成你自己的声音，元音不动；边说边开关就能对比，下一块生效"
        },
        checked = realConsonants,
        onCheckedChange = { on ->
            realConsonants = on
            com.rvc.app.nativeengine.UvbBlend.enabled = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_UVB, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "F0 后处理",
        subtitle = if (f0Refine) "八度纠错、清浊补洞、孤立跳变平滑，下次开启变声生效" else "对照：音高原样进合成（旧行为）",
        checked = f0Refine,
        onCheckedChange = { on ->
            f0Refine = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_F0_REFINE, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "八度跳变听原声",
        subtitle = if (octaveEar) "音高突然差一个八度时，先听原声是不是真的跳了再决定改不改，下次开启变声生效" else "对照：只看前后几帧的多数（旧行为）",
        checked = octaveEar,
        onCheckedChange = { on ->
            octaveEar = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_OCTAVE_EAR, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "FCPE 严格清浊判定",
        subtitle = if (fcpeStrict) "阈值 0.02：气声更少被当成浊音，但轻声可能被切碎；下次开启变声生效" else "默认：阈值 0.006（与 RVC / w-okada 一致）",
        checked = fcpeStrict,
        onCheckedChange = { on ->
            fcpeStrict = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_FCPE_STRICT, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "块间淡化自适应",
        subtitle = if (adaptiveCrossfade) "按相关度在等增益与等功率间过渡，气声不再忽弱，下次开启变声生效" else "对照：纯等增益淡化（旧行为）",
        checked = adaptiveCrossfade,
        onCheckedChange = { on ->
            adaptiveCrossfade = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_ADAPTIVE_CROSSFADE, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "音量包络对齐",
        subtitle = if (rmsAlign) "rmsMix 跟随的输入包络与输出同一时刻，下次开启变声生效" else "对照：包络晚约 70ms（旧行为）",
        checked = rmsAlign,
        onCheckedChange = { on ->
            rmsAlign = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_RMS_ALIGN, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "按帧检索与保护",
        subtitle = if (frameWeights) "换气 / 尾音少贴检索音色，清音气口保留原声，下次开启变声生效" else "对照：所有帧同一检索比例（旧行为）",
        checked = frameWeights,
        onCheckedChange = { on ->
            frameWeights = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_FRAME_WEIGHTS, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "机架后级处理",
        subtitle = if (postRack) "EQ / 压缩 / 混响作用在变声后的声音上，下次开启变声生效" else "对照：全部模块在变声前（旧行为）",
        checked = postRack,
        onCheckedChange = { on ->
            postRack = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_POST_RACK, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "后级跟着播放走",
        subtitle = when {
            !postRack -> "先打开上面的「机架后级处理」才起作用"
            rackPlayback -> "每 20 毫秒加工一次，调参数、做对比马上听得到，下次开启变声生效"
            else -> "对照：等一整段变声做完再加工（旧行为）；跟不上时也会自动换到这里"
        },
        checked = rackPlayback,
        onCheckedChange = { on ->
            rackPlayback = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_RACK_PLAYBACK, on)
                .remove(com.rvc.app.audio.AcousticTuning.KEY_RACK_OVERLOADED).apply()
        },
    )
    SettingsSwitchRow(
        title = "共振峰自动补偿",
        subtitle = if (formantShift) "在音色的共振峰滑杆之外，再按移调的 30% 偏移（±3 半音内），下次开启变声生效；选了活力档或调参建议的音色不再叠加" else "默认关：只用音色参数里的共振峰滑杆",
        checked = formantShift,
        onCheckedChange = { on ->
            formantShift = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_FORMANT_SHIFT, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "按帧动态磨合",
        subtitle = if (tracker) "喊叫防破音、清音降检索并加强保护，下次开启变声生效" else "默认关：参数整块固定",
        checked = tracker,
        onCheckedChange = { on ->
            tracker = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_TRACKER, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "包络平滑增益（实验）",
        subtitle = if (envelopeSmooth) "响度跟随改为 dB 域平滑（压低快、抬高慢，−6…+3 dB），要先开「音量包络对齐」，下次开启变声生效" else "默认关：沿用原包络混合",
        checked = envelopeSmooth,
        onCheckedChange = { on ->
            envelopeSmooth = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_ENVELOPE_SMOOTH, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "语气与气声保留",
        subtitle = if (prosody) "句尾降调不平滑、耳语气声保留原声、气泡音不乱跳八度，下次开启变声生效" else "对照：关闭语气保留（旧行为）",
        checked = prosody,
        onCheckedChange = { on ->
            prosody = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_PROSODY, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "爆破音瞬态保护",
        subtitle = if (transientGuard) "b / p / t / k 起音后 30ms 保留原声，不糊成电流声，下次开启变声生效" else "对照：关闭瞬态保护（旧行为）",
        checked = transientGuard,
        onCheckedChange = { on ->
            transientGuard = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_TRANSIENT, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "停顿时停算",
        subtitle = if (roomGate) "停顿里只剩风扇、空调这类平稳底噪时不跑模型，一有人声就恢复，下次开启变声生效" else "对照：几乎没有声音时才停（旧行为）",
        checked = roomGate,
        onCheckedChange = { on ->
            roomGate = on
            prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_ROOM_GATE, on).apply()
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
    var workersInCluster by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_WORKERS_IN_CLUSTER, false))
    }
    var thermalEase by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_THERMAL_EASE, true))
    }
    var steadyTuning by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_STEADY_TUNING, true))
    }
    var featureSlots by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_FEATURE_SLOTS, true))
    }
    var neighbourMemo by remember {
        mutableStateOf(prefs.getBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_NEIGHBOUR_MEMO, true))
    }
    var arbiterEventDriven by remember {
        mutableStateOf(prefs.getBoolean(InjectArbiterPacer.KEY_EVENT_DRIVEN, true))
    }
    SettingsSwitchRow(
        title = "推理线程让出界面",
        subtitle = if (lowPriority) "推理线程优先级 -4，下次开启变声生效" else "对照：推理线程优先级 -19（旧行为）",
        checked = lowPriority,
        onCheckedChange = { on ->
            lowPriority = on
            prefs.edit().putBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_LOW_PRIORITY, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "HuBERT 与音高并行",
        subtitle = if (parallelF0) "音高在独立线程与 HuBERT 同时算，下次开启变声生效" else "对照：音高跟在 HuBERT 后串行（旧行为）",
        checked = parallelF0,
        onCheckedChange = { on ->
            parallelF0 = on
            prefs.edit().putBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_PARALLEL_F0, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "合成避开超大核",
        subtitle = if (synthAvoidPrime) "合成挪到次一级大核簇，超大核留给界面，下次开启变声生效" else "合成留在最快的超大核簇（默认）",
        checked = synthAvoidPrime,
        onCheckedChange = { on ->
            synthAvoidPrime = on
            prefs.edit().putBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_SYNTH_AVOID_PRIME, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "工作线程收进同簇",
        subtitle = if (workersInCluster) "ORT 工作线程只在本阶段那一簇核上跑，下次开启变声生效" else "只保证不掉到小核，其余由系统安排（默认）",
        checked = workersInCluster,
        onCheckedChange = { on ->
            workersInCluster = on
            prefs.edit().putBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_WORKERS_IN_CLUSTER, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "发烫时先省算力",
        subtitle = if (thermalEase) "变热或越算越慢时先少听半秒前文、AI 降噪换轻度，凉下来自动还回，下次开启变声生效" else "对照：再热也按选好的设置算（旧行为）",
        checked = thermalEase,
        onCheckedChange = { on ->
            thermalEase = on
            prefs.edit().putBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_THERMAL_EASE, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "边用边选线程摆法",
        subtitle = if (steadyTuning) "说话时比较两种摆法，快一成以上才换，变慢就退回，下次开启变声生效" else "对照：一直用开启时定的摆法（旧行为）",
        checked = steadyTuning,
        onCheckedChange = { on ->
            steadyTuning = on
            prefs.edit().putBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_STEADY_TUNING, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "特征用固定缓冲",
        subtitle = if (featureSlots) "特征交给合成时轮着用几份固定的内存，下次开启变声生效" else "对照：每段新分配一份（旧行为）",
        checked = featureSlots,
        onCheckedChange = { on ->
            featureSlots = on
            prefs.edit().putBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_FEATURE_SLOTS, on).apply()
        },
    )
    SettingsSwitchRow(
        title = "重复特征不重查索引",
        subtitle = if (neighbourMemo) "只认完全相同的特征，重复太少会自己停用，下次开启变声生效" else "对照：每一行都查（旧行为）",
        checked = neighbourMemo,
        onCheckedChange = { on ->
            neighbourMemo = on
            prefs.edit().putBoolean(com.rvc.app.nativeengine.InferenceSchedulePolicy.KEY_NEIGHBOUR_MEMO, on).apply()
        },
    )
    // 【性能 P8】按需注入仲裁的节拍：事件驱动（默认）/ 旧的每秒轮询，最迟 10 秒内生效。
    SettingsSwitchRow(
        title = "注入仲裁事件驱动",
        subtitle = if (arbiterEventDriven) "录音状态变化时才读一次，平时 10 秒兜底" else "对照：每秒读一次录音活动（旧行为）",
        checked = arbiterEventDriven,
        onCheckedChange = { on ->
            arbiterEventDriven = on
            prefs.edit().putBoolean(InjectArbiterPacer.KEY_EVENT_DRIVEN, on).apply()
        },
        last = true,
    )
}

/**
 * T-121 会自己变的一行字：每块耗时、下载百分比、遥测摘要。读数在这里面读，变一次只重组这一行，整组卡片不动；
 * 等宽数字，变的时候不左右抖。还没有读数时写 [idle]。
 */
@Composable
private fun LiveLine(
    read: () -> String?,
    color: Color = GlassPalette.Ink3,
    fontSize: TextUnit = WhaleType.Micro,
    idle: String = "",
    idleColor: Color = color,
    maxLines: Int = Int.MAX_VALUE,
) {
    val words = read()
    Text(
        text = words ?: idle,
        fontSize = fontSize,
        color = if (words == null) idleColor else color,
        style = WhaleType.Tabular,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 进度条：百分比在走时只重组这一条。 */
@Composable
private fun LiveProgress(percent: () -> Int) {
    LinearProgressIndicator(progress = percent() / 100f, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun SectionLabel2(label: String) {
    Text(
        text = label,
        fontSize = WhaleType.Callout,
        color = GlassPalette.pageInk2(),
        fontWeight = androidx.compose.ui.text.font.FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
        // 组与组之间 18dp（页面间距 10 + 这里 8），组内卡片之间 10dp：一眼分得出谁跟谁一组。
        modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp).semantics { heading() },
    )
}

/** 【第二波 4a】卡片内的小节标题（深浅模式 / 强调色 / 触发模式…）：与分组标题拉开一级，统一字号与色阶。 */
@Composable
private fun SettingsSubLabel(label: String) {
    Text(
        text = label,
        fontSize = WhaleType.Caption,
        color = GlassPalette.pageInk2(),
        fontWeight = androidx.compose.ui.text.font.FontWeight(600),
    )
}

/** 卡片里的一小节：标题与自己的内容隔 8dp，节与节由外层拉到 10dp 以上。 */
@Composable
private fun SettingsSection(label: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSubLabel(label)
        content()
    }
}

@Composable
private fun DeveloperSourceInput(value: String, onValue: (String) -> Unit) {
    BasicTextField(
        value = value,
        onValueChange = onValue,
        modifier = Modifier.fillMaxWidth().holdsSwipe().clip(WhaleRadius.Small)
            .background(GlassPalette.SurfaceAlt).border(1.dp, GlassPalette.LineStrong, WhaleRadius.Small)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        singleLine = true,
        textStyle = androidx.compose.ui.text.TextStyle(color = GlassPalette.Ink, fontSize = WhaleType.Caption),
    )
}

/** 界面材质预设卡：工程 / 磨砂 / 哑光软质（带右上角选中勾选徽标）。 */
@Composable
private fun RowScope.SkinCard(
    id: String,
    title: String,
    selected: String,
    onPick: (String) -> Unit,
) {
    val on = id == selected
    // 外框与全站卡片同一圆角；预览块用槽位圆角，配 8dp 内边距正好同心（20 − 8 = 12）。
    val cardRadDp = GlassPalette.cardRadius().dp
    val cardShape = RoundedCornerShape(cardRadDp)
    val interaction = remember(id) { MutableInteractionSource() }
    val haptics = rememberWhaleHaptics()
    val selectedRim = GlassPalette.selectedGlassRim()
    Column(
        modifier = Modifier
            .weight(1f)
            .pressRebound(interaction, PressRebound.BUTTON)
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
            .materialPress(cardShape, interaction, rim = 1.5.dp)
            // 阶段 2-3：三套皮肤是单选组，读屏报告选中态。
            .selectable(selected = on, interactionSource = interaction, indication = null, role = Role.RadioButton) {
                haptics.picked(already = on)
                onPick(id)
            }
            .padding(8.dp),
    ) {
        val swatchCorner = GlassPalette.wellRadius().dp
        Box(modifier = Modifier.fillMaxWidth().height(36.dp)) {
            Spacer(Modifier.fillMaxSize().clip(RoundedCornerShape(swatchCorner)).drawCached(SkinSwatch(id, swatchCorner), SkinSwatchDraw))
            if (on) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .width(14.dp)
                        .height(14.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(GlassPalette.Primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Spacer(Modifier.size(8.dp).drawCached(GlassPalette.skinCardCheckInk(), SkinCheckDraw))
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = title,
            fontSize = WhaleType.Callout,
            color = GlassPalette.Ink,
            fontWeight = androidx.compose.ui.text.font.FontWeight(700),
            maxLines = 1,
        )
    }
}

private val SkinCheckDraw: CacheDrawScope.(Color) -> DrawResult = { ink ->
    val tick = Path().apply {
        moveTo(size.width * .16f, size.height * .52f)
        lineTo(size.width * .42f, size.height * .76f)
        lineTo(size.width * .84f, size.height * .26f)
    }
    val line = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    onDrawBehind { drawPath(tick, ink, style = line) }
}

/** 三套材质的小样。颜色在建缓存时从调色板取：换主题会自己重建，平时滚动不重画渐变。 */
private data class SkinSwatch(val id: String, val corner: Dp)

private val SkinSwatchDraw: CacheDrawScope.(SkinSwatch) -> DrawResult = { swatch ->
    val sample = when (swatch.id) {
        "frost" -> frostSample()
        "clay" -> claySample()
        else -> engSample()
    }
    val border = GlassPalette.cardBorder
    val corner = CornerRadius(swatch.corner.toPx())
    val rim = Stroke(.8.dp.toPx())
    onDrawBehind {
        sample()
        drawRoundRect(border, cornerRadius = corner, style = rim)
    }
}

private fun CacheDrawScope.frostSample(): DrawScope.() -> Unit {
    val w = size.width
    val h = size.height
    fun glow(color: Color, center: Offset, radius: Float) = Brush.radialGradient(listOf(color, Color.Transparent), center = center, radius = radius)
    val left = Offset(w * .18f, h * .25f)
    val right = Offset(w * .84f, h * .76f)
    val mint = glow(GlassPalette.SkinPreviewFrostMint.copy(alpha = .78f), left, w * .62f)
    val violet = glow(GlassPalette.SkinPreviewFrostViolet.copy(alpha = .72f), right, w * .58f)
    val base = GlassPalette.skinPreviewFrostBg()
    val pane = GlassPalette.skinPreviewFrostPane()
    val paneRim = GlassPalette.skinPreviewFrostPaneRim()
    val at = Offset(w * .16f, h * .26f)
    val area = Size(w * .68f, h * .48f)
    val corner = CornerRadius(6.dp.toPx())
    val line = Stroke(.8.dp.toPx())
    return {
        drawRect(base)
        drawCircle(mint, w * .62f, left)
        drawCircle(violet, w * .58f, right)
        drawRoundRect(pane, at, area, corner)
        drawRoundRect(paneRim, at, area, corner, line)
    }
}

private fun CacheDrawScope.claySample(): DrawScope.() -> Unit {
    val inset = 5.dp.toPx()
    val inner = size.width - inset * 2
    val h = size.height
    val corner = CornerRadius(7.dp.toPx())
    val base = GlassPalette.skinPreviewClayBg()
    val card = GlassPalette.skinPreviewClayCard()
    val accent = GlassPalette.skinPreviewClayAccent()
    return {
        drawRoundRect(base, cornerRadius = corner)
        drawRoundRect(card, Offset(inset, inset), Size(inner, h * .42f), corner)
        drawRoundRect(accent, Offset(inset, h * .56f), Size(inner * .62f, h * .26f), corner)
    }
}

private fun CacheDrawScope.engSample(): DrawScope.() -> Unit {
    val w = size.width
    val h = size.height
    val step = 7.dp.toPx()
    val hair = .6.dp.toPx()
    val base = GlassPalette.skinPreviewEngBg()
    val grid = GlassPalette.LineStrong.copy(alpha = .52f)
    val accent = GlassPalette.Primary
    val from = Offset(w * .28f, h * .52f)
    return {
        drawRect(base)
        for (i in 0..(w / step).toInt()) drawLine(grid, Offset(i * step, 0f), Offset(i * step, h), hair)
        for (i in 0..(h / step).toInt()) drawLine(grid, Offset(0f, i * step), Offset(w, i * step), hair)
        drawCircle(accent, 3.dp.toPx(), from)
        drawLine(accent, from, Offset(w * .72f, from.y), 1.4.dp.toPx())
    }
}

/** 「延迟」这一行：处理用时一秒变一次，只重组这一行。 */
@Composable
private fun LatencyRow(measured: String?, lastBlockMs: () -> Long, open: Boolean, onToggle: () -> Unit) {
    WhaleRow(
        title = "延迟",
        value = SettingsGeometry.latencySummary(measured, lastBlockMs()),
        onClick = onToggle,
        onClickLabel = SettingsGeometry.expandAction(open, "延迟示意图"),
        expanded = open,
    )
}

/** 一段声音怎么走：先录满 [blockMs]，再处理；处理用时取最近一段的实测 [lastBlockMs]，还没有时画成浅色、写「—」。 */
@Composable
private fun LatencyTimeline(blockMs: Int, lastBlockMs: () -> Long) {
    val recordMs = blockMs.toFloat().coerceIn(50f, 1200f)
    val measuredMs = lastBlockMs().coerceAtLeast(0L).toFloat()
    val workMs = if (measuredMs > 0f) measuredMs else 60f
    val totalMs = (recordMs + workMs).coerceAtLeast(recordMs + 100f)
    val recorded = (recordMs / totalMs).coerceIn(.06f, .88f)

    val wellShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(GlassPalette.neutralFill(), wellShape)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TimelineTrackRow(
            label = BusStatusProjection.BLOCK_LABEL,
            startFrac = 0f,
            widthFrac = recorded,
            color = GlassPalette.Info,
            valueLabel = "${recordMs.toInt()} ms",
        )
        TimelineTrackRow(
            label = BusStatusProjection.WORK_LABEL,
            startFrac = recorded,
            widthFrac = (workMs / totalMs).coerceIn(.08f, 1f - recorded),
            color = GlassPalette.Primary.copy(alpha = if (measuredMs > 0f) 1f else .38f),
            valueLabel = if (measuredMs > 0f) "${measuredMs.toInt()} ms" else "—",
        )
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
        Spacer(
            Modifier
                .weight(1f)
                .height(10.dp)
                .clip(WhaleRadius.Small)
                .background(GlassPalette.Line)
                .drawBehind {
                    val long = (size.width * widthFrac).coerceAtLeast(10.dp.toPx())
                    val from = size.width * startFrac
                    val left = if (layoutDirection == LayoutDirection.Rtl) size.width - from - long else from
                    drawRoundRect(color, Offset(left, 0f), Size(long, size.height), CornerRadius(size.height / 2f))
                },
        )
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

/** 「关于」里的版本号。连点 [VersionTaps.NEEDED] 次开启开发者选项；快到了才在原处提示还差几下，停手一会儿就变回版本号。 */
@Composable
private fun VersionRow(version: String, developerShown: Boolean, onEnough: () -> Unit) {
    val haptics = rememberWhaleHaptics()
    val press = remember { MutableInteractionSource() }
    var taps by remember { mutableStateOf(VersionTaps()) }
    LaunchedEffect(taps) {
        if (taps.count == 0) return@LaunchedEffect
        kotlinx.coroutines.delay(VersionTaps.GAP_MS)
        taps = VersionTaps()
    }
    val hint = taps.hint(developerShown)
    GlassInfoRow(
        "版本", hint ?: version,
        // 平时它只是一行信息：没有按下去的样子，也不报成按钮。提示变了读屏会念出来。
        modifier = Modifier
            .semantics { if (hint != null) liveRegion = LiveRegionMode.Polite }
            .clickable(interactionSource = press, indication = null, onClickLabel = "点一下版本号") {
                val next = taps.tap(android.os.SystemClock.uptimeMillis())
                when {
                    developerShown || !next.enough -> {
                        taps = next
                        if (!developerShown && next.hint(shown = false) != null) haptics.perform(WhaleHaptic.PICK)
                    }
                    else -> {
                        taps = VersionTaps()
                        haptics.perform(WhaleHaptic.ON)
                        onEnough()
                    }
                }
            },
    )
}

@Composable
private fun GlassInfoRow(
    label: String, value: String, last: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
                .let { if (onClick != null) it.clip(WhaleRadius.Small).clickable(role = Role.Button) { onClick() } else it }
                .then(modifier)
                .padding(vertical = WhaleGroupPolicy.ROW_PADDING_V_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                fontSize = WhaleType.Body,
                color = GlassPalette.Ink,
                fontWeight = androidx.compose.ui.text.font.FontWeight(WhaleGroupPolicy.WEIGHT_REGULAR),
                maxLines = 1,
            )
            Spacer(Modifier.width(10.dp))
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
