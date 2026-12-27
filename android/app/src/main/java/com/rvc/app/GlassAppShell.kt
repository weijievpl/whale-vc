package com.rvc.app
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import android.app.Activity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntOffset
import com.rvc.app.ui.liquid.WhaleSlidingBottomBar
import com.rvc.app.ui.liquid.rememberBarLens
import com.rvc.app.ui.liquid.seenThroughBar
import com.rvc.app.island.IslandCommand
import com.rvc.app.island.IslandStateBus
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Home
import top.yukonga.miuix.kmp.icon.extended.Mic
import top.yukonga.miuix.kmp.icon.extended.Settings

/**
 * 【v0.4.23a / 1:1 原生复刻】原型 `.app + .page + .tabs` 的 Compose 外壳。
 *
 * 旧的 v60-v62 仍套 Miuix Scaffold 顶栏/底栏，页面轮廓与网页从根上不一致。
 * 本壳按原型固定为：
 * - 全屏 max-width 440 的单个 app canvas（手机上占满）
 * - 页面 inset，底部为悬浮胶囊底栏（几何见 [FloatingBarGeometry]），页面内容在末尾统一留白
 * - 页面按方向 slide 22dp + fade，进入后每页子组件再做 rise（由各页面负责）
 * - frost 三色极光永远在 page 下方，tabs 为 50% 背景磨砂模拟
 */
private val GlassTab.icon: ImageVector
    get() = when (this) {
        GlassTab.BUS -> MiuixIcons.Home
        GlassTab.MODEL -> MiuixIcons.Mic
        else -> MiuixIcons.Settings
    }

/** Independent lifecycle gates expensive page StateFlow collectors while tabs stay composed. */
private class GlassTabLifecycleOwner : androidx.lifecycle.LifecycleOwner {
    override val lifecycle: LifecycleRegistry = LifecycleRegistry(this)
    val registry: LifecycleRegistry get() = lifecycle
}

/**
 * v208：底栏结构是全局不变量，皮肤只能改变表面 token。
 * 所有六种 skin × theme 组合共享本体尺寸、项目槽位、indicator 形状和动效。
 */
internal object GlassBottomNavGeometry {
    val BarHeight: Dp = FloatingBarGeometry.BAR_HEIGHT_DP.dp
    val HorizontalInset: Dp = 16.dp
    // True concentric capsule: outer R=32dp, inner R=26dp -> symmetric 6dp gap on top/bottom/left/right.
    val IndicatorHeight: Dp = 52.dp
    val IndicatorTop: Dp = 6.dp
    val IndicatorSideInset: Dp = 6.dp
    val IconSize: Dp = 22.dp
    val ItemTop: Dp = 11.dp
    val IconLabelGap: Dp = 3.dp
    val LabelSize = 11.sp
}

/** 键盘弹出时把页面抬到它上方。键盘升降时高度逐帧变，所以只在测量阶段读：每一帧重新测量，不重组外壳。 */
private class ImeLiftPadding(
    private val ime: WindowInsets,
    private val navigation: WindowInsets,
    private val density: Density,
) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp = 0.dp
    override fun calculateTopPadding(): Dp = 0.dp
    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp = 0.dp
    override fun calculateBottomPadding(): Dp = with(density) {
        FloatingBarGeometry.imeLiftDp(ime.getBottom(this).toDp().value, navigation.getBottom(this).toDp().value).dp
    }
}

@Composable
private fun rememberImeLift(density: Density): PaddingValues {
    val ime = WindowInsets.ime
    val navigation = WindowInsets.navigationBars
    return remember(ime, navigation, density) { ImeLiftPadding(ime, navigation, density) }
}

/**
 * 现在应该是什么外观：材质、深浅（含跟随系统）、强调色、材质档，四样一次算齐。
 * 主题唯一真相源（PR-D2a）：材质 / 深浅来自 ViewModel，自选色与照片取色来自 CustomThemeStore（themeVersion 驱动），
 * 由 ThemeAccentResolver 求值一次，再由外壳写入 GlassPalette。别处不得再写 Primary。
 */
@Composable
private fun wantedLook(
    vm: RvcViewModel,
    themeContext: android.content.Context,
    themeStore: com.rvc.app.theme.CustomThemeStore,
    themeVersion: Long,
    reduceMotion: Boolean,
): WhaleLook {
    val skin by vm.glassSkin.collectAsStateWithLifecycle()
    val themeMode by vm.glassThemeMode.collectAsStateWithLifecycle()
    val resolvedThemeMode = if (themeMode == "auto") {
        if (isSystemInDarkTheme()) "dark" else "light"
    } else themeMode
    val themeColors = remember(themeStore, themeVersion) {
        val explicit = themeStore.accentColor()
        val photoColor = themeStore.photoColor()
        explicit to photoColor
    }
    val themeAccent = remember(skin, resolvedThemeMode, themeColors) {
        ThemeAccentResolver.resolve(
            ThemeAccentInputs(
                skin = skin,
                mode = resolvedThemeMode,
                explicitAccent = themeColors.first,
                photoColor = themeColors.second,
            ),
        )
    }
    // T-121 材质档：手机能到哪一档启动时看一次，省电模式、材质与减弱动效再往下压；和主题在同一个快照里落位。
    val materialDevice = remember(themeContext) { MaterialTierMonitor.device(themeContext) }
    val powerSaverAtStart = remember(themeContext) { MaterialTierMonitor.powerSaverOn(themeContext) }
    val powerSaverChanges = remember(themeContext) { MaterialTierMonitor.powerSaver(themeContext) }
    val powerSaver by powerSaverChanges.collectAsStateWithLifecycle(initialValue = powerSaverAtStart)
    val material = remember(materialDevice, skin, powerSaver, reduceMotion) {
        MaterialTierPolicy.resolve(materialDevice, skin, powerSaver, reduceMotion)
    }
    return WhaleLook(skin, resolvedThemeMode, themeAccent, material)
}

@Composable
fun GlassAppShell(
    showDebug: Boolean,
    onOpenDebug: () -> Unit,
    onCloseDebug: () -> Unit,
    vm: RvcViewModel = viewModel(),
) {
    if (showDebug) {
        DebugScreen(onClose = onCloseDebug)
        return
    }

    // 旧总线页在进入时负责启动这些真实状态源；改成原型自己的 app/page/tabs
    // 外壳后必须把职责上移，否则五页会显示“检测中”及永不刷新的吞吐/RMS。
    // Shell 生命周期覆盖五个 tab，切页不重启循环，销毁时才取消，避免泄漏。
    val shellContext = LocalContext.current
    LaunchedEffect(Unit) {
        vm.refreshGuard()
        vm.startInjectStats()
        // 自动截图巡检时不弹。
        if (!UiAuditController.isActive()) vm.listenOnFirstOpen()
        com.rvc.app.island.IslandOverlayService.reconcile(shellContext)
        com.rvc.app.hotkey.VolumeKeyTransportController.reconcile(shellContext)
    }
    val rootLifecycleOwner = LocalLifecycleOwner.current
    var hostLifecycleState by remember(rootLifecycleOwner) {
        mutableStateOf(rootLifecycleOwner.lifecycle.currentState)
    }
    DisposableEffect(rootLifecycleOwner, vm) {
        val observer = LifecycleEventObserver { _, event ->
            hostLifecycleState = rootLifecycleOwner.lifecycle.currentState
            if (event == Lifecycle.Event.ON_RESUME) {
                if (vm.rootType.value in setOf("none", "检测失败", "检测中")) vm.refreshGuard()
                com.rvc.app.hotkey.VolumeKeyTransportController.reconcile(shellContext)
            }
        }
        rootLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { rootLifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(vm) {
        val backend = WhaleCommandCoordinator.ViewModelBackend(vm)
        WhaleCommandCoordinator.attachPrimary(backend)
        WhaleCommandCoordinator.installBus()
        onDispose {
            vm.stopInjectStats()
            WhaleCommandCoordinator.detachPrimary(backend)
        }
    }

    var trail by remember { mutableStateOf(GlassTrail.HOME) }
    var showVmicDrawer by remember { mutableStateOf(false) }
    val tabs = GlassTab.visible
    // 底栏的席位在前，没有席位的机架与工坊排在后面。
    val pages = GlassTab.reachable
    val current = pages.indexOf(trail.current)
    val visitedTabs = remember { mutableStateListOf(0) }
    var pageDirection by remember { mutableIntStateOf(1) }
    val goTo: (GlassTrail) -> Unit = remember(visitedTabs) {
        { next ->
            if (next != trail) {
                pageDirection = GlassTrail.direction(trail, next)
                trail = next
                val index = pages.indexOf(next.current)
                if (index !in visitedTabs) visitedTabs.add(index)
            }
        }
    }
    val openTab: (GlassTab) -> Unit = remember(goTo) { { tab -> goTo(trail.open(tab)) } }
    val goBack: () -> Unit = remember(goTo) { { goTo(trail.back()) } }
    // 机架和工坊里按系统返回键，回到打开它的那一页，不是退出应用。
    BackHandler(enabled = trail.canGoBack, onBack = goBack)
    // 【P1】慢帧上下文：记录当前页面与打开虚拟麦通道，便于定位 400ms 级尖峰。
    LaunchedEffect(current) { UiFrameContext.notePage(pages[current].label, android.os.SystemClock.uptimeMillis()) }
    LaunchedEffect(showVmicDrawer) {
        if (showVmicDrawer) UiFrameContext.noteAction("打开虚拟麦通道", android.os.SystemClock.uptimeMillis())
    }
    LaunchedEffect(Unit) {
        UiAuditController.steps.collectLatest { step ->
            vm.setGlassSkin(step.skin)
            vm.setGlassThemeMode(step.theme)
            openTab(step.tab)
        }
    }
    // 音色页内容最多，头一次点过去现搭会顿一下：首页稳下来、主线程空着时，先在后台把它搭好（看不见，也不联网）。
    LaunchedEffect(visitedTabs) {
        delay(PREPARE_AFTER_MS)
        awaitMainThreadIdle()
        val voices = pages.indexOf(GlassTab.MODEL)
        if (voices !in visitedTabs) visitedTabs.add(voices)
    }
    // Shell 是唯一消费 edge-to-edge 安全区的地方，子页面不能重复追加状态栏/底栏 inset。
    val density = LocalDensity.current
    val safeInsets = WindowInsets.safeDrawing
    val safeTop = with(density) { safeInsets.getTop(this).toDp() }
    // 【镂空悬浮底栏】页面贯通到屏幕底部，滚动内容从悬浮胶囊两侧与下方穿过；
    // 四页滚动末尾统一留出「胶囊占高 + 手势条 + 安全余量」，最后一项总能完整露在胶囊上方。
    val navBottom = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
    val imeLift = rememberImeLift(density)
    val pagePadding = remember(safeTop, navBottom) {
        PaddingValues(top = safeTop + 6.dp, bottom = FloatingBarGeometry.contentBottomDp(navBottom.value).dp)
    }
    val themeContext = LocalContext.current
    val themeStore = remember(themeContext) { com.rvc.app.theme.CustomThemeStore(themeContext) }
    val themeVersion by com.rvc.app.theme.CustomThemeStore.changes.collectAsState()
    val themeOverlay = com.rvc.app.theme.CustomThemeStore.overlayAlpha.collectAsState()
    var themePhoto by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(themeStore, themeVersion) {
        val decoded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val file = themeStore.image() ?: return@withContext null
            runCatching {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
                val maxDim = 1600
                var sample = 1
                while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
                    sample *= 2
                }
                val opts = android.graphics.BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
                }
                android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
            }.getOrNull()
        }
        themePhoto = decoded
    }
    val reduceMotion by vm.glassReduceMotion.collectAsStateWithLifecycle()
    // T-129：下面四样是「正画着的」外观。材质、深浅、强调色一变，先盖上旧画面，底下一次换齐，再淡出来。
    val looks = rememberLookFader(wantedLook(vm, themeContext, themeStore, themeVersion, reduceMotion), reduceMotion)
    val (skin, resolvedThemeMode, themeAccent, material) = looks.shown
    remember(skin, resolvedThemeMode, themeAccent, material) {
        GlassPalette.applyTheme(skin, resolvedThemeMode, themeAccent, material)
        themeAccent
    }
    // Glass 主题不等于 XML 宿主主题；切换时必须同步状态栏/导航栏图标的明暗。
    val view = LocalView.current
    DisposableEffect(view, resolvedThemeMode) {
        (view.context as? Activity)?.let { activity ->
            WindowCompat.getInsetsController(activity.window, view).apply {
                isAppearanceLightStatusBars = resolvedThemeMode == "light"
                isAppearanceLightNavigationBars = resolvedThemeMode == "light"
            }
        }
        onDispose { }
    }
    CompositionLocalProvider(LocalGlassReduceMotion provides reduceMotion) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(GlassPalette.Bg),
        contentAlignment = Alignment.Center,
    ) {
        // 响应宽度策略：手机满宽，横屏与平板优雅扩展到 840–1120dp，不再强压进 440dp 窄条。
        val widthDp = maxWidth.value.toInt()
        val wide = com.rvc.app.ui.design.WhaleAdaptiveLayoutPolicy.isTwoPane(widthDp)
        val containerWidthDp = com.rvc.app.ui.design.WhaleAdaptiveLayoutPolicy.maxContainerWidthDp(widthDp).dp
        Box(
            modifier = Modifier
                .then(if (wide) Modifier.width(containerWidthDp) else Modifier.fillMaxWidth())
                .fillMaxHeight(),
        ) {
        // T-152：底栏的真折射。用不上时是 null，这一层什么都不多做。
        val lens = rememberBarLens(reduceMotion)
        Box(Modifier.fillMaxSize().seenThroughBar(lens)) {
        val photo = themePhoto
        if (photo != null) {
            Image(
                bitmap = photo,
                contentDescription = "自定义背景照片",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            // T-121：深浅只在绘制阶段读，拖设置里的「蒙层压暗」时只重画这一层，外壳和五个页面都不重组。
            Spacer(Modifier.fillMaxSize().isolateRedraw().drawBehind { drawRect(GlassPalette.OverlayBlack80.copy(alpha = themeOverlay.value)) })
        }
        // 灵动岛多半浮在别的应用上面，那时本页停在后台不会重组；所以直接收集状态流，
        // 在岛上换音色、开关耳返才会当场变过来，而不是等回到鲸变。
        LaunchedEffect(vm) {
            combine(
                vm.halActive, vm.injectRunning, vm.currentRoleId, vm.roles, vm.earbackEnabled,
            ) { engineRunning, injectRunning, currentRoleId, roles, earbackEnabled ->
                val role = roles.firstOrNull { it.modelId == currentRoleId }
                WhaleCommandCoordinator.syncRuntime(engineRunning, injectRunning, WhaleCommandCoordinator.currentMode() == EngineMode.BYPASS)
                IslandStateBus.update {
                    it.copy(
                        engineRunning = engineRunning,
                        voiceName = role?.let { voiceDisplayName(it.name) } ?: "待命",
                        voiceRoles = roles.map { r -> r.modelId to voiceDisplayName(r.name) },
                        earbackEnabled = earbackEnabled,
                    )
                }
            }.collect()
        }
        // 120Hz foreground: keep the page backing surface static. The old animated
        // aurora, grain and backdrop capture continuously invalidated full-screen layers.
        // 液态玻璃且无自定义照片：静态多彩雾面（drawWithCache 缓存画笔，零动画）。其余皮肤露出最外层的页面底色 Bg；
        // T-121 撤掉了这里原先多铺的一层 Surface：它和卡片同色，工程 / 哑光浅色里卡片会融进页面。
        if (FrostFogTokens.enabled(skin, hasCustomPhoto = photo != null)) {
            Box(Modifier.fillMaxSize().frostFogBackground())
        }

        Box(
            // 不再在底栏上方提前裁切；只在软键盘弹出时抬到键盘上方（输入框照常可见）。
            modifier = Modifier.fillMaxSize().clipToBounds()
                .padding(imeLift),
        ) {
            pages.forEachIndexed { index, tab ->
                if (index in visitedTabs) {
                    val active = current == index
                    val presence = animateFloatAsState(
                        targetValue = if (active) 1f else 0f,
                        animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else
                            tween(PageFadePolicy.DURATION_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                        label = "glass-tab-alpha-$index",
                    )
                    val pageOwner = remember(index) { GlassTabLifecycleOwner() }
                    val focusManager = LocalFocusManager.current
                    LaunchedEffect(active) {
                        if (!active) focusManager.clearFocus(force = true)
                    }
                    androidx.compose.runtime.DisposableEffect(pageOwner, active, hostLifecycleState) {
                        pageOwner.registry.currentState = if (active) hostLifecycleState else Lifecycle.State.CREATED
                        onDispose { pageOwner.registry.currentState = Lifecycle.State.CREATED }
                    }
                    Box(
                        modifier = Modifier.fillMaxSize()
                            .zIndex(if (active) 1f else 0f)
                            .graphicsLayer {
                                fadeTo(PageFadePolicy.alpha(presence.value))
                                val distance = PageFadePolicy.SHIFT_DP.dp.toPx()
                                translationX = if (active) pageDirection * distance * (1f - presence.value)
                                    else -pageDirection * distance * (1f - presence.value)
                            }
                            .pointerInput(active) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        if (!active) event.changes.forEach { it.consume() }
                                    }
                                }
                            }
                            .focusProperties { canFocus = active }
                            .then(if (active) Modifier else Modifier.clearAndSetSemantics { }),
                    ) {
                        CompositionLocalProvider(LocalLifecycleOwner provides pageOwner) {
                            when (tab) {
                                GlassTab.BUS -> GlassBusScreen(
                                    contentPadding = pagePadding,
                                    onGoModel = { openTab(GlassTab.MODEL) },
                                    onGoRack = { openTab(GlassTab.RACK) },
                                    onGoSettings = { openTab(GlassTab.SETTINGS) },
                                    onGoVmic = { showVmicDrawer = true },
                                    vm = vm,
                                )
                                // 【第一波 2】各页页头的通道状态胶囊一律点按打开通道抽屉。
                                GlassTab.MODEL -> GlassModelScreen(
                                    contentPadding = pagePadding,
                                    onGoBus = { openTab(GlassTab.BUS) },
                                    onGoVmic = { showVmicDrawer = true },
                                    vm = vm,
                                )
                                GlassTab.RACK -> GlassRackScreen(
                                    contentPadding = pagePadding,
                                    onBack = goBack,
                                    onGoBus = { openTab(GlassTab.BUS) },
                                    onGoVmic = { showVmicDrawer = true },
                                    vm = vm,
                                )
                                GlassTab.WORKSHOP -> GlassOfflineWorkshop(
                                    vm = vm,
                                    contentPadding = pagePadding,
                                    active = active,
                                    onBack = goBack,
                                    onGoBus = { openTab(GlassTab.BUS) },
                                    onGoModel = { openTab(GlassTab.MODEL) },
                                    onGoRack = { openTab(GlassTab.RACK) },
                                    onGoVmic = { showVmicDrawer = true },
                                )
                                GlassTab.SETTINGS -> GlassSettingsScreen(
                                    contentPadding = pagePadding,
                                    onOpenDebug = onOpenDebug,
                                    onGoRack = { openTab(GlassTab.RACK) },
                                    // 首页可能还在回听刚才那段，去工坊前先停掉，两边不同时出声。
                                    onGoWorkshop = {
                                        ReplayPlayer.stop()
                                        openTab(GlassTab.WORKSHOP)
                                    },
                                    onGoBus = { openTab(GlassTab.BUS) },
                                    onGoVmic = { showVmicDrawer = true },
                                    vm = vm,
                                )
                            }
                        }
                    }
                }
            }
        }

        } // 底栏背后的那些（照片、雾面、页面）到此为止

        // Paint-only status scrim keeps scrolled content out of status-bar/dynamic-island area.
        val scrimTop = GlassPalette.Bg.copy(alpha = .85f)
        val statusScrim = remember(scrimTop) { Brush.verticalGradient(listOf(scrimTop, scrimTop.copy(alpha = 0f))) }
        Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(safeTop + 28.dp).background(statusScrim))

        // 【镂空悬浮底栏】这一层只负责把胶囊摆到位，自己不画任何底色：内容直接从胶囊两侧、背后与下方穿过，
        // 胶囊靠自身的微透底、细描边与柔和投影分层（零模糊）。T-120：T-119 加的上下沿乳白收边已撤掉。
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = GlassBottomNavGeometry.HorizontalInset, end = GlassBottomNavGeometry.HorizontalInset, bottom = FloatingBarGeometry.BAR_BOTTOM_GAP_DP.dp)
                .height(GlassBottomNavGeometry.BarHeight),
        ) {
            WhaleSlidingBottomBar(
                // 开着机架或工坊时，亮的是打开它的那一席；再点一下那一席就回去。
                selectedIndex = tabs.indexOf(trail.seat),
                onSelected = { openTab(tabs[it]) },
                tabsCount = tabs.size,
                modifier = Modifier.fillMaxSize(),
                lens = lens,
            ) { index, selected ->
                val tab = tabs[index]
                val tint = if (selected) GlassPalette.bottomNavSelectedTint() else GlassPalette.Ink2
                androidx.compose.foundation.layout.Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(contentAlignment = Alignment.Center) {
                        // 图标不带读屏名：下面的文字已经读一遍，不重复。
                        Icon(painter = rememberVectorPainter(tab.icon), contentDescription = null, tint = tint, modifier = Modifier.width(GlassBottomNavGeometry.IconSize).height(GlassBottomNavGeometry.IconSize))
                        // 【第一波 2】找回旧底栏的运行点：叶子组件自己收集状态，不进胶囊的逐帧图层。
                        if (tab == GlassTab.BUS) {
                            BusTabStatusDot(vm, Modifier.align(Alignment.TopEnd).offset(x = 3.dp, y = (-2).dp))
                        }
                    }
                    Spacer(Modifier.height(GlassBottomNavGeometry.IconLabelGap))
                    Text(tab.label, fontSize = GlassBottomNavGeometry.LabelSize, color = tint, fontWeight = androidx.compose.ui.text.font.FontWeight(if (selected) 600 else 500))
                }
            }
        } // 底栏 Box（WhaleSlidingBottomBar）在 Notice 之前闭合

        // ===== 【第一波 1a】全局 vm.notice 提示条 → 顶部提示胶囊 =====
        // 声明在页面与底栏（WhaleSlidingBottomBar）**之后**：z-order 最高，不被页面或底栏遮挡。
        // 旧版固定在底栏上方 BarHeight + 22dp，直接浮在页面内容上：首页压住「实时延迟」卡，
        // 音色库几乎整块盖住「当前音色」迷你条并抢走 ▶ 的点击。现在移到状态栏下方居中：
        // statusBarsPadding() + NoticeGeometry.extraTopDp，顶边一律落在收起态灵动岛（贴挖孔 6dp + 40dp）之下再留 8dp，
        // 不与灵动岛撞车；底部的延迟卡、迷你条、键盘与底栏永不被遮挡。
        // 停留时长按 NoticePolicy 分级：信息 / 成功 2.5s、警告 3.5s、失败 5s，长文按字数加阅读时间（上限 7s）；
        // 点击或上滑立即关闭。ZIP 导入成败、删除角色、热切换失败等反馈仍全部可见。
        val notice by vm.notice.collectAsStateWithLifecycle()
        val noticeText = notice?.takeIf { it.isNotBlank() }
        // 【审计返工 B2】退场动画期间保留上一次非空文本，避免淡出开始瞬间文字变空闪烁。
        var displayedNotice by remember { mutableStateOf("") }
        if (noticeText != null) {
            displayedNotice = noticeText
        }
        // T-119：总线页的启动失败只在常驻恢复卡里说一次，横幅不再重复，也不压住右上角通道胶囊；其它页 / 其它提示照旧整句。
        val engineStartError by vm.engineStartError.collectAsStateWithLifecycle()
        val onBusPage = pages[current] == GlassTab.BUS
        val bannerVisible = noticeText != null && EngineStartFailure.bannerVisible(noticeText, engineStartError, onBusPage)
        val noticeTone = remember(displayedNotice) { NoticePolicy.classify(displayedNotice) }
        LaunchedEffect(noticeText) {
            if (noticeText != null) {
                delay(NoticePolicy.durationMs(NoticePolicy.classify(noticeText), noticeText.length))
                vm.consumeNotice()
            }
        }
        val statusBarInsets = WindowInsets.statusBars
        val statusBarTopDp = with(density) { statusBarInsets.getTop(this).toDp().value }
        WhaleNoticeCapsule(
            text = displayedNotice,
            tone = noticeTone,
            visible = bannerVisible,
            reduceMotion = reduceMotion,
            onDismiss = { vm.consumeNotice() },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(
                    top = NoticeGeometry.extraTopDp(statusBarTopDp).dp,
                    start = NoticeGeometry.SIDE_DP.dp,
                    end = NoticeGeometry.SIDE_DP.dp,
                ),
        )
        if (showVmicDrawer) {
            // 【去 AI 味 V1】虚拟麦通道走统一的贴底抽屉（WhaleSheet，单层滚动），不再是四角悬空的旧式 Dialog。
            GlassVmicSheet(vm = vm, onDismiss = { showVmicDrawer = false })
        }
        val listening by vm.listening.collectAsStateWithLifecycle()
        if (listening) FittingRoomSheet(vm, onElsewhere = vm::openOtherAppsGuide, onDismiss = vm::closeListening)
        val otherApps by vm.otherAppsGuide.collectAsStateWithLifecycle()
        if (otherApps) OtherAppsSheet(vm, onDismiss = vm::closeOtherAppsGuide)
        MissingModelDialog(vm)
        UpdatePromptHost(vm)
    }
        // 换外观时盖在所有东西上面的旧画面；平时没有这一层，过渡的 300ms 里只有它自己在变淡，外壳不逐帧重组。
        OldLookCover(looks, Modifier.matchParentSize())
    }
}
}

