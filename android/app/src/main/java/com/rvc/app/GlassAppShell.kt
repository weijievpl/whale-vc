package com.rvc.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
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
    val pagePadding = PaddingValues(top = 6.dp, bottom = 100.dp)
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
        animationSpec = tween(if (reduceMotion) 1 else 700),
        label = "role-accent",
    )
    GlassPalette.setAccent(animatedAccent)
    // 设置页的无障碍偏好：关闭时所有页面过渡即时完成。
    val pageFade = if (reduceMotion) 1 else 250
    val pageSlide = if (reduceMotion) 1 else 500

    CompositionLocalProvider(LocalGlassReduceMotion provides reduceMotion) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(GlassPalette.Bg),
        contentAlignment = Alignment.Center,
    ) {
        // 原型 .app：max-width:440px；平板/大屏居中且外框圆角。
        val wide = maxWidth > 520.dp
        Box(
            modifier = Modifier
                .then(if (wide) Modifier.width(440.dp) else Modifier.fillMaxWidth())
                .fillMaxSize()
                .clip(if (wide) RoundedCornerShape(32.dp) else RoundedCornerShape(0.dp))
                .background(GlassPalette.Bg),
        ) {
        // 原型 <div class=bgx><i/><i/><i/></div>
        AuroraBackground(running = vm.halActive.collectAsState().value, modifier = Modifier.fillMaxSize())

        AnimatedContent(
            targetState = current,
            transitionSpec = {
                val forward = targetState > initialState
                val easing = CubicBezierEasing(.2f, .8f, .2f, 1f)
                (fadeIn(tween(pageFade, easing = easing)) + slideInHorizontally(tween(pageSlide, easing = easing)) {
                    if (forward) 22 else -22
                }) togetherWith (fadeOut(tween(pageFade, easing = easing)) + slideOutHorizontally(tween(pageSlide, easing = easing)) {
                    if (forward) -22 else 22
                })
            },
            label = "glass-page",
            modifier = Modifier.fillMaxSize(),
        ) { index ->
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
        // 网页 `.skb`：悬在 tabs 上方的材质快速切换，写入真实持久化状态。
        GlassSkinQuickSwitch(
            current = skin,
            onNext = { next -> vm.setGlassSkin(next) },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .offset(x = (-14).dp, y = (-50).dp),
        )
    }
    }
}
}


@Composable
private fun GlassSkinQuickSwitch(
    current: String,
    onNext: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // 用户明确取消液态玻璃；快捷入口只循环仍保留的三种材质。
    val labels = mapOf("eng" to "工程", "frost" to "磨砂", "clay" to "哑光")
    val order = listOf("eng", "frost", "clay")
    Row(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(GlassPalette.Surface.copy(alpha = .82f))
            .clickable {
                val index = order.indexOf(current).coerceAtLeast(0)
                onNext(order[(index + 1) % order.size])
            }
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("◌", fontSize = 17.sp, color = GlassPalette.Ink2)
        Spacer(Modifier.width(5.dp))
        Text(labels[current] ?: "磨砂", fontSize = 13.sp, color = GlassPalette.Ink,
            fontWeight = androidx.compose.ui.text.font.FontWeight(600))
    }
}

@Composable
private fun GlassBottomTabs(
    tabs: List<GlassTab>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(66.dp)
            .background(GlassPalette.Bg.copy(alpha = GlassPalette.TabsAlpha)),
    ) {
        // .tabs .pl: width 56 top 8; left = tab 中心 - 28px。
        val tabWidth = maxWidth / 5
        val indicatorX by animateDpAsState(
            targetValue = tabWidth * selected + (tabWidth - 56.dp) / 2,
            animationSpec = tween(
                if (LocalGlassReduceMotion.current) 1 else 500,
                easing = CubicBezierEasing(.3f, 1.35f, .5f, 1f),
            ),
            label = "tab-indicator",
        )
        Box(
            modifier = Modifier
                .width(56.dp)
                .height(30.dp)
                .align(Alignment.TopStart)
                .offset(x = indicatorX, y = 8.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(GlassPalette.Aurora().c1.copy(alpha = 0.17f)),
        )
        Row(modifier = Modifier.fillMaxSize()) {
            tabs.forEachIndexed { index, tab ->
                val on = index == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clickable { onSelect(index) },
                    contentAlignment = Alignment.TopCenter,
                ) {
                    androidx.compose.foundation.layout.Column(
                        modifier = Modifier.padding(top = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(
                            painter = rememberVectorPainter(tab.icon),
                            contentDescription = tab.label,
                            tint = if (on) GlassPalette.Aurora().c1 else GlassPalette.Ink3,
                            modifier = Modifier.width(if (on) 24.dp else 22.dp).height(if (on) 24.dp else 22.dp),
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            tab.label,
                            fontSize = 11.sp,
                            color = if (on) GlassPalette.Aurora().c1 else GlassPalette.Ink3,
                            fontWeight = if (on) androidx.compose.ui.text.font.FontWeight(600)
                            else androidx.compose.ui.text.font.FontWeight(500),
                        )
                    }
                }
            }
        }
    }
}
