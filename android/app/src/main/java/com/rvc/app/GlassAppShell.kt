package com.rvc.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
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
    MODEL("模型", MiuixIcons.Mic),
    RACK("机架", MiuixIcons.Tune),
    VMIC("声卡", MiuixIcons.VolumeUp),
    SETTINGS("设置", MiuixIcons.Settings),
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
    LaunchedEffect(Unit) {
        vm.refreshGuard()
        vm.startInjectStats()
    }
    DisposableEffect(vm) {
        onDispose { vm.stopInjectStats() }
    }

    var current by remember { mutableIntStateOf(0) }
    val tabs = GlassTab.entries
    // 页面只为悬浮 tabs 的可见本体留空间；旧 100dp 再叠每页 24dp 尾部 padding，
    // 在手势导航设备形成明显的底部大空白。tabs 高 66dp、上浮 10dp，内容尾部
    // 只需 76dp 即可不被遮挡。
    val pagePadding = PaddingValues(top = 6.dp, bottom = 76.dp)
    val skin by vm.glassSkin.collectAsState()
    val themeMode by vm.glassThemeMode.collectAsState()
    val reduceMotion by vm.glassReduceMotion.collectAsState()
    val roles by vm.roles.collectAsState()
    val currentRoleId by vm.currentRoleId.collectAsState()
    val resolvedThemeMode = if (themeMode == "auto") {
        if (isSystemInDarkTheme()) "dark" else "light"
    } else themeMode
    // ViewModel StateFlow 是唯一来源；设置页点选后所有页面立即重组。
    GlassPalette.applySkin(
        skin,
        resolvedThemeMode,
    )
    // HTML 的 `--acc` 在换模型时以 .7s 过渡整套强调色。真实角色没有
    // 自带 UI 色，因此按真实角色列表的稳定位置使用网页原型的色序。
    val roleIndex = roles.indexOfFirst { it.modelId == currentRoleId }.coerceAtLeast(0)
    val accentTarget = GlassPalette.accentForRole(roleIndex)
    val animatedAccent by animateColorAsState(
        targetValue = accentTarget,
        // 网页根变量 `--acc` 在正常状态 700ms 过渡；减弱动效不应仍创建
        // 1ms animation，直接 snap 才能让整套强调色（底栏/卡片/流程）同时落位。
        animationSpec = if (reduceMotion) {
            androidx.compose.animation.core.snap()
        } else {
            tween(700)
        },
        label = "role-accent",
    )
    GlassPalette.updateAccent(animatedAccent)
    // slideIn/Out 的 offset lambda 单位是像素。直接返回 22 在 xxhdpi 上
    // 只有约 7dp，远小于网页的 22px 视觉位移。
    val pageSlidePx = with(LocalDensity.current) { 22.dp.roundToPx() }

    // Frost 的背景模糊状态由页面 Shell 统一提供：背景只记录/模糊一次，卡片与底栏
    // 只按自身坐标裁取，避免每个控件单独开 RenderEffect 导致发热和颜色不一致。
    val glassBackdrop = rememberGlassBackdrop()
    CompositionLocalProvider(
        LocalGlassReduceMotion provides reduceMotion,
        LocalGlassBackdrop provides glassBackdrop,
    ) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(GlassPalette.Bg),
        contentAlignment = Alignment.Center,
    ) {
        // 网页原型的 `.app` 是无条件 max-width:440px。此前以 520dp 才收窄，
        // 使 441~520dp 的手机/分屏里所有元素被整体放大，是“布局太大”的主因。
        val wide = maxWidth > 440.dp
        // 网页只在 >=520px 时把 app 变成带圆角与外投影的桌面画布；
        // 441–519dp 仍只是 440dp 宽的全高窗口，不能提前套桌面卡片样式。
        val desktop = maxWidth >= 520.dp
        Box(
            modifier = Modifier
                .then(if (wide) Modifier.width(440.dp) else Modifier.fillMaxWidth())
                .then(if (desktop) Modifier.height(minOf(maxHeight, 860.dp)) else Modifier.fillMaxHeight())
                .then(
                    if (desktop) Modifier
                        .shadow(40.dp, RoundedCornerShape(32.dp), ambientColor = GlassPalette.OverlayBlack80, spotColor = GlassPalette.OverlayBlack80)
                        .border(1.dp, GlassPalette.LineStrong, RoundedCornerShape(32.dp))
                    else Modifier,
                )
                .clip(if (desktop) RoundedCornerShape(32.dp) else RoundedCornerShape(0.dp))
                .background(GlassPalette.Bg),
        ) {
        // 网页有两层背景语言：工程皮肤只保留 app::before 的单束环境光；
        // frost 才叠三色极光和细颗粒。哑光保持纯底，不能让光穿过软质表面。
        val engineRunning = vm.halActive.collectAsState().value
        when (skin) {
            "eng" -> AppAmbientGlow(
                running = engineRunning,
                modifier = Modifier.fillMaxSize(),
            )
            "frost" -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .recordGlassBackdrop(glassBackdrop),
            ) {
                AuroraBackground(running = engineRunning, modifier = Modifier.fillMaxSize())
                FrostGrain(modifier = Modifier.fillMaxSize())
            }
        }

        AnimatedContent(
            targetState = current,
            transitionSpec = {
                val forward = targetState > initialState
                val easing = CubicBezierEasing(.2f, .8f, .2f, 1f)
                val enterFade = if (reduceMotion) {
                    fadeIn(androidx.compose.animation.core.snap())
                } else {
                    fadeIn(tween(250, easing = easing))
                }
                val enterSlide = if (reduceMotion) {
                    slideInHorizontally(androidx.compose.animation.core.snap()) {
                        if (forward) pageSlidePx else -pageSlidePx
                    }
                } else {
                    slideInHorizontally(tween(500, easing = easing)) {
                        if (forward) pageSlidePx else -pageSlidePx
                    }
                }
                val exitFade = if (reduceMotion) {
                    fadeOut(androidx.compose.animation.core.snap())
                } else {
                    fadeOut(tween(250, easing = easing))
                }
                val exitSlide = if (reduceMotion) {
                    slideOutHorizontally(androidx.compose.animation.core.snap()) {
                        if (forward) -pageSlidePx else pageSlidePx
                    }
                } else {
                    slideOutHorizontally(tween(500, easing = easing)) {
                        if (forward) -pageSlidePx else pageSlidePx
                    }
                }
                (enterFade + enterSlide) togetherWith (exitFade + exitSlide)
            },
            label = "glass-page",
            modifier = Modifier.fillMaxSize(),
        ) { index ->
            // AnimatedContent 已经完整复刻网页 .page 的 250ms fade + 500ms 位移。
            // 各 screen 内的 GlassEntrance 才负责 `.page.on > *` 的 45ms 错峰；
            // 再叠一层整页 rise 会让两套淡入同时跑，真机上看成主题/叙述特效重合。
            when (tabs[index]) {
                GlassTab.BUS -> GlassBusScreen(
                    contentPadding = pagePadding,
                    onGoModel = { current = GlassTab.MODEL.ordinal },
                    vm = vm,
                )
                GlassTab.MODEL -> GlassModelScreen(contentPadding = pagePadding, vm = vm)
                GlassTab.RACK -> GlassRackScreen(contentPadding = pagePadding, vm = vm)
                GlassTab.VMIC -> GlassVmicScreen(contentPadding = pagePadding, vm = vm)
                GlassTab.SETTINGS -> GlassSettingsScreen(
                    contentPadding = pagePadding,
                    onOpenDebug = onOpenDebug,
                    vm = vm,
                )
            }
        }

        // 原型 .tabs：height=66、top highlight pill（pl）跟随 tab 位置。
        GlassBottomTabs(
            tabs = tabs,
            selected = current,
            onSelect = { next -> current = next },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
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
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val clay = GlassPalette.skin == "clay"
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            // 外边距不能通过 vertical padding 包住 height 实现：那会把 frost
            // 66dp 胶囊的总高度膨胀成 86dp。用视觉本体高度 + 向上位移留出
            // 底距，尺寸仍严格保持网页的 66/68dp。
            .then(
                when {
                    clay -> Modifier
                        .padding(horizontal = 14.dp)
                        .height(68.dp)
                        .offset(y = (-12).dp)
                    GlassPalette.skin == "frost" -> Modifier
                        .padding(horizontal = 12.dp)
                        .height(66.dp)
                        .offset(y = (-10).dp)
                    else -> Modifier.height(66.dp)
                },
            )
            .glassTabsMaterial(),
    ) {
        // .tabs .pl: width 56 top 8; left = tab 中心 - 28px。
        val tabWidth = maxWidth / 5
        val frost = GlassPalette.skin == "frost"
        // 网页 frost `.tabs .pl`：60×52、top=7、19dp；工程保留 56×30，
        // clay 则是 62×56 的内凹槽。不能让三种材质共享同一 pill 几何。
        val indicatorWidth = when {
            clay -> 62.dp
            frost -> 60.dp
            else -> 56.dp
        }
        val indicatorHeight = when {
            clay -> 56.dp
            frost -> 52.dp
            else -> 30.dp
        }
        val indicatorTop = when {
            clay -> 6.dp
            frost -> 7.dp
            else -> 8.dp
        }
        val indicatorRadius = when {
            clay -> 28.dp
            frost -> 19.dp
            else -> 15.dp
        }
        val indicatorX by animateDpAsState(
            targetValue = tabWidth * selected + (tabWidth - indicatorWidth) / 2,
            // 不能以 1ms tween 假装关闭动效：仍会走一次调度且和其它 snap
            // 控件不同步。正常模式严格复刻网页 500ms pill 位移。
            animationSpec = if (LocalGlassReduceMotion.current) {
                androidx.compose.animation.core.snap()
            } else {
                tween(500, easing = CubicBezierEasing(.3f, 1.35f, .5f, 1f))
            },
            label = "tab-indicator",
        )
        // 原型 `.tabs .pl` 的背景来自会随模型切换平滑变化的 `--acc`；位置
        // 已经以 500ms 滑动，颜色也要以 300ms 追随，否则切模型时底栏会闪色。
        val indicatorColor by animateColorAsState(
            targetValue = if (clay) GlassPalette.Bg
            else GlassPalette.Aurora().c1.copy(alpha = 0.17f),
            animationSpec = if (LocalGlassReduceMotion.current) {
                androidx.compose.animation.core.snap()
            } else {
                tween(300)
            },
            label = "tab-indicator-color",
        )
        Box(
            modifier = Modifier
                .width(indicatorWidth)
                .height(indicatorHeight)
                .align(Alignment.TopStart)
                .offset(x = indicatorX, y = indicatorTop)
                .clip(RoundedCornerShape(indicatorRadius))
                .background(indicatorColor)
                // Compose 没有网页的 backdrop/inset box-shadow；用低透明暗
                // 描边保留 clay pill 与底座之间的凹槽边界，避免选中项像亮色
                // 浮块。磨砂/工程维持无轮廓的强调色 pill。
                .then(
                    if (clay) Modifier.border(
                        1.dp,
                        GlassPalette.ClayShadow.copy(alpha = .52f),
                        RoundedCornerShape(indicatorRadius),
                    ) else if (frost) Modifier.shadow(
                        1.dp,
                        RoundedCornerShape(indicatorRadius),
                        ambientColor = androidx.compose.ui.graphics.Color.White.copy(alpha = .18f),
                        spotColor = androidx.compose.ui.graphics.Color.Transparent,
                    ) else Modifier,
                ),
        )
        Row(modifier = Modifier.fillMaxSize()) {
            tabs.forEachIndexed { index, tab ->
                val on = index == selected
                val interaction = remember(index) { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                // 网页 tabs 的文字/图标颜色有 .3s transition；直接 if/on 会在
                // pill 尚在滑行时瞬间变色，造成状态栏显得生硬。
                val tabTint by animateColorAsState(
                    targetValue = if (on) GlassPalette.Aurora().c1 else GlassPalette.Ink3,
                    animationSpec = if (LocalGlassReduceMotion.current) {
                        androidx.compose.animation.core.snap()
                    } else {
                        tween(300)
                    },
                    label = "tab-tint-$index",
                )
                val iconScale by androidx.compose.animation.core.animateFloatAsState(
                    // 网页 tabs 的点击态会先缩到 .88，再回到选中态 1.1；
                    // 之前只有选中动画，手指落下时底栏没有“按到”的反馈。
                    targetValue = if (pressed) .88f else if (on) 1.1f else 1f,
                    animationSpec = if (LocalGlassReduceMotion.current) {
                        androidx.compose.animation.core.snap()
                    } else {
                        tween(450, easing = CubicBezierEasing(.3f, 1.8f, .5f, 1f))
                    },
                    label = "tab-icon-$index",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .semantics { role = Role.Tab; this.selected = on }
                        .clickable(interactionSource = interaction, indication = null) { onSelect(index) },
                    contentAlignment = Alignment.TopCenter,
                ) {
                    androidx.compose.foundation.layout.Column(
                        // 原型 tabs button 是 top 12 + icon 22 + gap 5；此前
                        // 10 + 3 会令标签整体上浮 4dp，底栏显得松散且不像网页。
                        modifier = Modifier.padding(top = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(
                            painter = rememberVectorPainter(tab.icon),
                            contentDescription = tab.label,
                            tint = tabTint,
                            modifier = Modifier
                                .width(22.dp)
                                .height(22.dp)
                                .graphicsLayer { scaleX = iconScale; scaleY = iconScale },
                        )
                        Spacer(Modifier.height(5.dp))
                        Text(
                            tab.label,
                            fontSize = 11.sp,
                            color = tabTint,
                            // 网页 `.tabs button.on` 只变色，字重始终 500；选中态
                            // 再加粗会让文字跳位，也破坏原型紧凑的底栏节奏。
                            fontWeight = androidx.compose.ui.text.font.FontWeight(500),
                        )
                    }
                }
            }
        }
    }
}
