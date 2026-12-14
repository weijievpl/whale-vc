package com.rvc.app
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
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
import com.rvc.app.island.IslandCommand
import com.rvc.app.island.IslandStateBus
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Home
import top.yukonga.miuix.kmp.icon.extended.Mic
import top.yukonga.miuix.kmp.icon.extended.Settings
import top.yukonga.miuix.kmp.icon.extended.Tune
import top.yukonga.miuix.kmp.icon.extended.VolumeUp

/**
 * 【v0.4.23a / 1:1 原生复刻】原型 `.app + .page + .tabs` 的 Compose 外壳。
 *
 * 旧的 v60-v62 仍套 Miuix Scaffold 顶栏/底栏，页面轮廓与网页从根上不一致。
 * 本壳按原型固定为：
 * - 全屏 max-width 440 的单个 app canvas（手机上占满）
 * - 页面 inset，底部为 66dp 自定义 tabs；页面内容 padding bottom=100dp
 * - 页面按方向 slide 22dp + fade，进入后每页子组件再做 rise（由各页面负责）
 * - frost 三色极光永远在 page 下方，tabs 为 50% 背景磨砂模拟
 */
private enum class GlassTab(val label: String, val icon: ImageVector) {
    BUS("总线", MiuixIcons.Home),
    MODEL("音色", MiuixIcons.Mic),
    RACK("机架", MiuixIcons.Tune),
    SETTINGS("设置", MiuixIcons.Settings),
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
    val BarHeight: Dp = 66.dp
    val HorizontalInset: Dp = 18.dp
    // True concentric capsule: outer R=32dp, inner R=26dp -> symmetric 6dp gap on top/bottom/left/right.
    val IndicatorHeight: Dp = 52.dp
    val IndicatorTop: Dp = 6.dp
    val IndicatorSideInset: Dp = 6.dp
    val IconSize: Dp = 22.dp
    val ItemTop: Dp = 11.dp
    val IconLabelGap: Dp = 3.dp
    val LabelSize = 11.sp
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
        IslandStateBus.setCommandHandler { command ->
            when (command) {
                IslandCommand.ToggleEngine -> vm.setHalActive(!vm.halActive.value)
                is IslandCommand.SetEarbackEnabled -> vm.setEarbackEnabled(command.enabled)
                IslandCommand.ToggleBypass -> {
                    val bypass = !IslandStateBus.snapshot.value.bypass
                    IslandStateBus.update { it.copy(bypass = bypass) }
                    vm.setHalActive(!bypass)
                }
                is IslandCommand.SelectVoice -> vm.setCurrentRole(command.roleId)
                else -> Unit
            }
        }
        onDispose {
            vm.stopInjectStats()
            IslandStateBus.setCommandHandler(null)
        }
    }

    var current by remember { mutableIntStateOf(0) }
    var showVmicDrawer by remember { mutableStateOf(false) }
    val tabs = GlassTab.entries
    val visitedTabs = remember { mutableStateListOf(0) }
    var pageDirection by remember { mutableIntStateOf(1) }
    val selectTab: (Int) -> Unit = remember(tabs.size, visitedTabs) {
        { requested ->
            val next = requested.coerceIn(0, tabs.lastIndex)
            if (next != current) pageDirection = if (next > current) 1 else -1
            current = next
            if (next !in visitedTabs) visitedTabs.add(next)
        }
    }
    LaunchedEffect(Unit) {
        UiAuditController.steps.collectLatest { step ->
            vm.setGlassSkin(step.skin)
            vm.setGlassThemeMode(step.theme)
            selectTab(step.tab)
        }
    }
    // Shell 是唯一消费 edge-to-edge 安全区的地方，子页面不能重复追加状态栏/底栏 inset。
    val density = LocalDensity.current
    val safeInsets = WindowInsets.safeDrawing
    val safeTop = with(density) { safeInsets.getTop(this).toDp() }
    val safeBottom = with(density) { safeInsets.getBottom(this).toDp() }
    // The page viewport ends exactly at the tab bar's top. Its own bottom padding is
    // only reading clearance; content cannot render under tab labels.
    val pagePadding = remember(safeTop) { PaddingValues(top = safeTop + 6.dp, bottom = 28.dp) }
    val themeContext = LocalContext.current
    val themeStore = remember(themeContext) { com.rvc.app.theme.CustomThemeStore(themeContext) }
    val themeVersion by com.rvc.app.theme.CustomThemeStore.changes.collectAsState()
    val themeOverlay by com.rvc.app.theme.CustomThemeStore.overlayAlpha.collectAsState()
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
    val skin by vm.glassSkin.collectAsStateWithLifecycle()
    val themeMode by vm.glassThemeMode.collectAsStateWithLifecycle()
    val reduceMotion by vm.glassReduceMotion.collectAsStateWithLifecycle()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val currentRoleId by vm.currentRoleId.collectAsStateWithLifecycle()
    val resolvedThemeMode = if (themeMode == "auto") {
        if (isSystemInDarkTheme()) "dark" else "light"
    } else themeMode
    var revealInitialized by remember { mutableStateOf(false) }
    val revealProgress = remember { androidx.compose.animation.core.Animatable(1f) }
    LaunchedEffect(resolvedThemeMode, skin, themeVersion) {
        if (!revealInitialized) {
            revealInitialized = true
            return@LaunchedEffect
        }
        if (reduceMotion) {
            revealProgress.snapTo(1f)
        } else {
            revealProgress.snapTo(0f)
            revealProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(360, easing = androidx.compose.animation.core.FastOutSlowInEasing),
            )
        }
    }
    // ViewModel StateFlow 是唯一来源；设置页点选后所有页面立即重组。
    DisposableEffect(skin, resolvedThemeMode) {
        GlassPalette.applySkin(skin, resolvedThemeMode)
        onDispose { }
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
    // HTML 的 `--acc` 在换模型时以 .7s 过渡整套强调色。真实角色没有
    // 自带 UI 色，因此按真实角色列表的稳定位置使用网页原型的色序。
    val roleIndex = roles.indexOfFirst { it.modelId == currentRoleId }.coerceAtLeast(0)
    val accentTarget = GlassPalette.accentForRole(roleIndex)
    val animatedAccent by animateColorAsState(
        targetValue = accentTarget,
        animationSpec = if (reduceMotion) {
            androidx.compose.animation.core.snap()
        } else {
            tween(700)
        },
        label = "role-accent",
    )
    GlassPalette.updateAccent(animatedAccent)
    val themeColors = remember(themeStore, themeVersion) {
        val explicit = themeStore.accentColor()
        val photoColor = themeStore.photoColor()
        Triple(explicit, photoColor, com.rvc.app.CustomThemeAccentPolicy.selectedAccent(photoColor, explicit))
    }
    val explicitAccent = themeColors.first
    val activeThemeColor = themeColors.third ?: themeColors.second ?: 0xFFEC6A4A.toInt()
    val dynamicPalette = com.rvc.app.ui.design.rememberWhaleDynamicPalette(
        seedColor = androidx.compose.ui.graphics.Color(activeThemeColor),
        darkTheme = resolvedThemeMode != "light",
    )
    val resolvedPrimary = if (themePhoto != null || explicitAccent != null) {
        dynamicPalette.primary
    } else {
        androidx.compose.ui.graphics.Color(activeThemeColor)
    }
    GlassPalette.setThemePrimary(resolvedPrimary)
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
                .fillMaxHeight()
                .background(GlassPalette.Bg),
        ) {
        val photo = themePhoto
        if (photo != null) {
            Image(
                bitmap = photo,
                contentDescription = "自定义背景照片",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(Modifier.fillMaxSize().background(GlassPalette.OverlayBlack80.copy(alpha = themeOverlay)))
        }
        val engineRunning by vm.halActive.collectAsStateWithLifecycle()
        val injectRunning by vm.injectRunning.collectAsStateWithLifecycle()
        val earbackEnabled by vm.earbackEnabled.collectAsStateWithLifecycle()
        LaunchedEffect(engineRunning, injectRunning, currentRoleId, roles, earbackEnabled) {
            val role = roles.firstOrNull { it.modelId == currentRoleId }
            val cleanStatus = when {
                engineRunning && injectRunning -> "变声注入运行中"
                engineRunning -> "变声运行中"
                else -> "鲸变已就绪"
            }
            IslandStateBus.update {
                it.copy(
                    engineRunning = engineRunning,
                    voiceName = role?.name ?: "待命",
                    voiceRoles = roles.map { r -> r.modelId to r.name },
                    earbackEnabled = earbackEnabled,
                    statusText = cleanStatus,
                )
            }
        }
        val animatedSurface by animateColorAsState(
            targetValue = GlassPalette.Surface,
            animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else tween(280),
            label = "glass-surface-color",
        )
        // 120Hz foreground: keep the page backing surface static. The old animated
        // aurora, grain and backdrop capture continuously invalidated full-screen layers.
        if (photo == null) Box(Modifier.fillMaxSize().background(animatedSurface))

        Box(
            modifier = Modifier.fillMaxSize().clipToBounds()
                .padding(bottom = GlassBottomNavGeometry.BarHeight + safeBottom + 8.dp),
        ) {
            tabs.forEachIndexed { index, tab ->
                if (index in visitedTabs) {
                    val active = current == index
                    val alpha = animateFloatAsState(
                        targetValue = if (active) 1f else 0f,
                        animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else
                            tween(150, easing = androidx.compose.animation.core.FastOutSlowInEasing),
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
                                this.alpha = alpha.value
                                val distance = with(density) { 18.dp.toPx() }
                                translationX = if (active) pageDirection * distance * (1f - alpha.value)
                                    else -pageDirection * distance * (1f - alpha.value)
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
                                    onGoModel = { selectTab(GlassTab.MODEL.ordinal) },
                                    onGoRack = { selectTab(GlassTab.RACK.ordinal) },
                                    onGoVmic = { showVmicDrawer = true },
                                    vm = vm,
                                )
                                GlassTab.MODEL -> GlassModelScreen(
                                    contentPadding = pagePadding,
                                    onGoBus = { selectTab(GlassTab.BUS.ordinal) },
                                    vm = vm,
                                )
                                GlassTab.RACK -> GlassRackScreen(
                                    contentPadding = pagePadding,
                                    onGoBus = { selectTab(GlassTab.BUS.ordinal) },
                                    vm = vm,
                                )
                                GlassTab.SETTINGS -> GlassSettingsScreen(
                                    contentPadding = pagePadding,
                                    onOpenDebug = onOpenDebug,
                                    onGoBus = { selectTab(GlassTab.BUS.ordinal) },
                                    vm = vm,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 主题/皮肤/强调色切换时的 360ms 圆形扩散光波（静止时 0 节点、0 GPU 开销，且不拦截触控）。
        val revealP = revealProgress.value
        if (revealP < 0.999f) {
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                val origin = androidx.compose.ui.geometry.Offset(size.width * 0.5f, size.height * 0.56f)
                val maxR = kotlin.math.hypot(size.width.toDouble(), size.height.toDouble()).toFloat() * 0.85f
                val radius = maxR * revealP
                val fade = (1f - revealP).coerceIn(0f, 1f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            androidx.compose.ui.graphics.Color.Transparent,
                            GlassPalette.themeRevealRimColor(fade * 0.24f),
                            androidx.compose.ui.graphics.Color.Transparent,
                        ),
                        center = origin,
                        radius = radius.coerceAtLeast(1f),
                    ),
                    radius = radius.coerceAtLeast(1f),
                    center = origin,
                )
                drawCircle(
                    color = GlassPalette.themeRevealRimColor(fade * 0.56f),
                    radius = radius.coerceAtLeast(1f),
                    center = origin,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = (3.5f * fade + 1f).dp.toPx()),
                )
            }
        }

        // Paint-only status scrim keeps scrolled content out of status-bar/dynamic-island area.
        Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(safeTop + 28.dp).background(
            androidx.compose.ui.graphics.Brush.verticalGradient(listOf(GlassPalette.Bg.copy(alpha = .85f), androidx.compose.ui.graphics.Color.Transparent))))

        // 渐隐层让页面内容视觉上滚到底栏之后，而不是被一条硬边截断。
        BottomScrim(
            height = GlassBottomNavGeometry.BarHeight + 36.dp,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
        // 原型 .tabs：height=66、top highlight pill（pl）跟随 tab 位置。
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = GlassBottomNavGeometry.HorizontalInset, end = GlassBottomNavGeometry.HorizontalInset, bottom = 10.dp)
                .height(GlassBottomNavGeometry.BarHeight),
        ) {
            WhaleSlidingBottomBar(
                selectedIndex = current,
                onSelected = selectTab,
                tabsCount = tabs.size,
                modifier = Modifier.fillMaxSize(),
            ) { index, selected ->
                val tab = tabs[index]
                val tint = if (selected) GlassPalette.bottomNavSelectedTint() else GlassPalette.Ink2
                androidx.compose.foundation.layout.Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(painter = rememberVectorPainter(tab.icon), contentDescription = tab.label, tint = tint, modifier = Modifier.width(GlassBottomNavGeometry.IconSize).height(GlassBottomNavGeometry.IconSize))
                    Spacer(Modifier.height(GlassBottomNavGeometry.IconLabelGap))
                    Text(tab.label, fontSize = GlassBottomNavGeometry.LabelSize, color = tint, fontWeight = androidx.compose.ui.text.font.FontWeight(if (selected) 600 else 500))
                }
            }
        } // GlassBottomTabs( legacy slot replaced by WhaleSlidingBottomBar); bottom Box closes before Notice

        // ===== 【0.5.1 热修 / 审计返工 B2】全局 vm.notice 提示条 =====
        // 声明在 BottomScrim 与 GlassBottomTabs **之后**：z-order 最高，不会被底栏
        // 遮挡或抢触控。navigationBarsPadding 与底栏对齐，三键导航栏/手势条/副屏零重叠。
        // bottom 留 BarHeight + 22dp（底栏自身 10dp + BarHeight，净间隙 12dp）。
        // 从旧 Miuix 页面迁到 Glass 五页壳时漏掉了这个渲染器：ZIP 导入成败、删除角色、
        // 残留备份清理、快捷磁贴缺权限、热切换失败……所有用户反馈全部不可见（真机验收抓到的 BUG）。
        // 位置放在底栏正上方，不遮挡顶部状态胶囊与底部 Tab；4 秒自动消退，点击可立即关闭。
        val notice by vm.notice.collectAsStateWithLifecycle()
        val noticeText = notice?.takeIf { it.isNotBlank() }
        // 【审计返工 B2】退场动画期间保留上一次非空文本，避免 fadeOut() 开始瞬间文字变空闪烁。
        var displayedNotice by remember { mutableStateOf("") }
        if (noticeText != null) {
            displayedNotice = noticeText
        }
        LaunchedEffect(noticeText) {
            if (noticeText != null) {
                delay(NOTICE_AUTO_DISMISS_MS)
                vm.consumeNotice()
            }
        }
        AnimatedVisibility(
            visible = noticeText != null,
            enter = fadeIn() + if (reduceMotion) {
                androidx.compose.animation.EnterTransition.None
            } else {
                slideInVertically { it / 3 }
            },
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(
                    start = GlassBottomNavGeometry.HorizontalInset + 6.dp,
                    end = GlassBottomNavGeometry.HorizontalInset + 6.dp,
                    bottom = GlassBottomNavGeometry.BarHeight + 22.dp,
                ),
        ) {
            val pillShape = RoundedCornerShape(GlassPalette.cardRadius().dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(pillShape)
                    .background(GlassPalette.Surface)
                    .border(1.dp, GlassPalette.LineStrong, pillShape)
                    .clickable { vm.consumeNotice() }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Text(
                    text = displayedNotice,
                    fontSize = 13.sp,
                    color = GlassPalette.Ink,
                    maxLines = 3,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
        if (showVmicDrawer) {
            androidx.compose.ui.window.Dialog(
                onDismissRequest = { showVmicDrawer = false },
                properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
            ) {
                val sheetShape = com.kyant.capsule.ContinuousRoundedRectangle(
                    com.rvc.app.ui.design.WhaleTokens.CornerRadius.lg.dp,
                    continuity = com.kyant.capsule.continuities.G2Continuity(),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 24.dp)
                        .clip(sheetShape)
                        .background(GlassPalette.Bg)
                        .border(1.dp, GlassPalette.LineStrong, sheetShape),
                ) {
                    GlassVmicScreen(
                        contentPadding = PaddingValues(top = 12.dp, bottom = 20.dp),
                        onGoBus = { showVmicDrawer = false },
                        vm = vm,
                    )
                }
            }
        }
    }
    }
}
}

@Composable
private fun GlassPageRise(route: Int, reduceMotion: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = true,
        // route 不是子元素序号，不能拿它让整页逐页累加延迟；否则设置页
        // 会比总线页明显更慢，和网页一致的导航过渡感相反。
        enter = fadeIn(if (reduceMotion) {
            androidx.compose.animation.core.snap()
        } else {
            tween(250)
        }) +
            slideInVertically(
                animationSpec = if (reduceMotion) {
                    androidx.compose.animation.core.snap()
                } else {
                    tween(500, easing = CubicBezierEasing(.2f, .8f, .2f, 1f))
                },
                initialOffsetY = { 10 },
            ),
        label = "page-rise-$route",
    ) { content() }
}

@Composable
private fun GlassBottomTabs(
    tabs: List<GlassTab>,
    selected: Int,
    engineRunning: Boolean,
    engineFault: Boolean,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        // 只接收 Shell 提供的固定底部槽位；绝不能在这里再扩展 insets，
        // 否则点击 Box 会被测量成全屏并吞掉页面交互。
        modifier = modifier
            .glassTabsMaterial()
            .debugBounds("bottom-nav", BuildConfig.DEBUG),
    ) {
        val nav = GlassBottomNavGeometry
        val tabWidth = maxWidth / tabs.size
        val reduceMotion = LocalGlassReduceMotion.current
        val indicatorX by animateDpAsState(
            targetValue = tabWidth * selected + nav.IndicatorSideInset,
            animationSpec = GlassMotion.snappy(reduceMotion),
            label = "tab-indicator",
        )
        val indicatorColor by animateColorAsState(
            targetValue = GlassPalette.bottomNavIndicatorSurface(),
            animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else tween(220),
            label = "tab-indicator-color",
        )
        Box(
            modifier = Modifier
                .width(tabWidth - nav.IndicatorSideInset * 2)
                .height(nav.IndicatorHeight)
                .align(Alignment.TopStart)
                .offset { IntOffset(indicatorX.roundToPx(), nav.IndicatorTop.roundToPx()) }
                .clip(GlassPalette.PillShape)
                .background(indicatorColor)
                .border(1.dp, GlassPalette.bottomNavIndicatorRim(), GlassPalette.PillShape)
                .debugBounds("nav-indicator", BuildConfig.DEBUG),
        )
        Row(modifier = Modifier.fillMaxSize()) {
            tabs.forEachIndexed { index, tab ->
                val on = index == selected
                val interaction = remember(index) { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                val tabTint by animateColorAsState(
                    targetValue = if (on) GlassPalette.bottomNavSelectedTint() else GlassPalette.Ink2,
                    animationSpec = if (reduceMotion) androidx.compose.animation.core.snap() else tween(200),
                    label = "tab-tint-$index",
                )
                val iconScale by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = if (pressed) .90f else if (on) 1.06f else 1f,
                    animationSpec = GlassMotion.press(reduceMotion),
                    label = "tab-icon-$index",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .semantics { role = Role.Tab; this.selected = on }
                        .clickable(interactionSource = interaction, indication = null) { onSelect(index) },
                    contentAlignment = Alignment.Center,
                ) {
                    androidx.compose.foundation.layout.Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = rememberVectorPainter(tab.icon),
                                contentDescription = tab.label,
                                tint = tabTint,
                                modifier = Modifier
                                    .width(nav.IconSize)
                                    .height(nav.IconSize)
                                    .graphicsLayer { scaleX = iconScale; scaleY = iconScale },
                            )
                            if (tab == GlassTab.BUS && engineRunning) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = 3.dp, y = (-2).dp)
                                        .width(7.dp)
                                        .height(7.dp)
                                        .clip(androidx.compose.foundation.shape.CircleShape)
                                        .background(if (engineFault) GlassPalette.Danger else GlassPalette.Ok)
                                        .border(
                                            1.dp,
                                            if (GlassPalette.themeMode == "light") androidx.compose.ui.graphics.Color.White else GlassPalette.Bg,
                                            androidx.compose.foundation.shape.CircleShape,
                                        ),
                                )
                            }
                        }
                        Spacer(Modifier.height(nav.IconLabelGap))
                        Text(
                            tab.label,
                            fontSize = nav.LabelSize,
                            color = tabTint,
                            fontWeight = androidx.compose.ui.text.font.FontWeight(if (on) 600 else 500),
                        )
                    }
                }
            }
        }
    }
}

/** 【0.5.1 热修】全局提示条自动消退时长（毫秒）。 */
private const val NOTICE_AUTO_DISMISS_MS = 4000L
