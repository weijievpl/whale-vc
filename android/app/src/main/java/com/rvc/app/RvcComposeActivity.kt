package com.rvc.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
// 【v0.3.6】页面切换过渡：AnimatedContent + fade/slide + togetherWith
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Home
import top.yukonga.miuix.kmp.icon.extended.Tune
import top.yukonga.miuix.kmp.icon.extended.VolumeUp
import top.yukonga.miuix.kmp.icon.extended.Mic
import top.yukonga.miuix.kmp.icon.extended.Settings
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * P2.1:Compose + Miuix 新 UI 入口(launcher)。
 * P2.7:三 tab 改为 变声(首页默认)/ 模型包 / 设置。
 *
 * 主题跟随系统(Miuix ColorSchemeMode.System)。
 * 业务逻辑全部走 RvcCore(经 ViewModel),本文件只负责壳。
 */
class RvcComposeActivity : ComponentActivity() {

    /**
     * 与 Compose 内 `viewModel()` 拿到的是**同一个实例**（都挂在 Activity 的
     * ViewModelStore 上）。生命周期回调需要它来判断/恢复后台挂起状态。
     */
    private val vm: RvcViewModel by lazy {
        androidx.lifecycle.ViewModelProvider(this)[RvcViewModel::class.java]
    }

    /** 是否因为切到后台而主动让出了麦克风（回前台时据此自动恢复）。 */
    @Volatile private var appInBackground = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 启动自检（filesDir/autorun_probe 存在时执行，结果写 probe_result.txt）
        runCatching {
            Thread {
                runCatching {
                    AutoProbe.maybeRun(
                        filesDir,
                        applicationInfo.nativeLibraryDir,
                    )
                }
                runCatching {
                    val flag3 = java.io.File(filesDir, "autorun_mic")
                    if (flag3.isFile) {
                        flag3.delete()
                        val core = RvcCore(applicationContext)
                        val txt = AutoProbe.runMicSelfTest(applicationContext, core)
                        java.io.File(filesDir, "mic_result.txt").writeText(txt)
                    }
                }
                // 第二轮：Python 侧 ONNX 角色链（需 Chaquopy，单独线程）
                runCatching {
                    val flag2 = java.io.File(filesDir, "autorun_onnx")
                    if (flag2.isFile) {
                        flag2.delete()
                        val core = RvcCore(applicationContext)
                        val txt = AutoProbe.runOnnxDiag(core) +
                            AutoProbe.runOnnxRoleSelfTest(applicationContext, core)
                        java.io.File(filesDir, "onnx_result.txt").writeText(txt)
                    }
                }
            }.start()
        }
        setContent {
            val controller = remember { ThemeController(colorSchemeMode = ColorSchemeMode.System) }
            MiuixTheme(controller = controller) {
                RvcApp()
            }
        }
    }

    /**
     * 生命周期策略（v0.3.6 重写 —— 上一版把麦克风永久霸占了）。
     *
     * 【上一版的问题】这里刻意留空，理由是"切到微信时不能停引擎，否则注入断了"。
     * 但那个理由只对**一半**场景成立：
     *   · 目标是"微信里能听到变声" → 需要引擎活着 + 注入通道开着（对）
     *   · 实际行为是：AudioRecord 一直 startRecording 独占麦克风（错）
     *
     * 用户实测症状："这个软件直接抢了我的麦克风，他自己当麦克风了，
     *   导致我其他软件根本就发不出语音"
     *
     * Android 的 AudioRecord 是独占资源；同时 App 又在用 AudioPolicy 把目标
     * App 的录音源替换成我们的 AudioTrack。两者叠加 = 目标 App 既抢不到真麦，
     * 又只能听到我们写进去的数据。
     *
     * 【新策略】按"是否真的在供声"决定：
     *   · 注入通道**开着** → 必须保持录音与引擎（否则目标 App 听到静音），
     *     这是用户明确要的用法，跑前台服务 + 通知，系统不会回收。
     *   · 注入通道**没开** → 退到后台立刻释放麦克风（用户根本不需要后台试听），
     *     回到前台再自动恢复。
     */
    override fun onStop() {
        super.onStop()
        appInBackground = true
        // 【v0.4.1】无条件走"后台让路"流程。
        // 旧代码写成 `if (!VirtualMicEngine.isRunning())`，意思是：
        //   注入了 → 不挂起 → 引擎继续持有 AudioRecord → 用户切到录音机 →
        //   系统报"麦克风使用中无法录音"。
        // 这正是用户反复报的那件事。现在由 setSuspendedByBackground 内部
        // 统一处理（停注入 → 停引擎 → 停前台服务），Activity 只负责通知。
        vm.setSuspendedByBackground(true)
    }

    override fun onStart() {
        super.onStart()
        appInBackground = false
        // 如果是因为切后台被挂起，回到前台自动恢复
        if (vm.isSuspendedByBackground()) {
            vm.resumeFromBackground()
        }
    }

    /** 真正退出（划掉任务）时才释放资源，避免麦克风被永久占用。 */
    override fun onDestroy() {
        if (isFinishing) {
            runCatching { AppAudioPreview.stop() }
        }
        super.onDestroy()
    }
}

/** 五个 tab 的枚举：总线 / 变声 / 机架 / 声卡 / 设置。 */
private enum class RvcTab(val label: String, val icon: ImageVector) {
    BUS("总线", MiuixIcons.Home),
    VOICE("模型", MiuixIcons.Mic),
    RACK("机架", MiuixIcons.Tune),
    VMIC("声卡", MiuixIcons.VolumeUp),
    SETTINGS("设置", MiuixIcons.Settings),
}

@Composable
private fun RvcApp() {
    var current by rememberSaveable { mutableIntStateOf(0) }
    // 调试页:全屏叠在三 tab 之上;返回(左上箭头)即退出,计数重置由 SettingsScreen 处理
    var showDebug by rememberSaveable { mutableStateOf(false) }
    val tabs = RvcTab.entries

    // 【v0.3.6】顶栏状态徽标需要这两个全局状态
    val appVm: RvcViewModel = viewModel()
    val halActive by appVm.halActive.collectAsState()
    val injectRunning by appVm.injectRunning.collectAsState()

    // 【v0.4.21a / 磨砂玻璃 UI】整套新 UI 开关（A/B 兜底）。
    // 读一次 prefs 即可（不走 StateFlow：切换需重启 Activity，成本可接受）。
    val glass = appVm.core.prefs.getBoolean("glass_bus", true)

    // Miuix 0.9.3 Overlay 组件(OverlayDialog 等)内部 NavigationBackHandler 需要
    // LocalNavigationEventDispatcherOwner;此处根部提供(手写导航,无 navigation3 宿主)。
    val navOwner = rememberNavigationEventDispatcherOwner(enabled = true, parent = null)
    CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides navOwner) {
        if (showDebug) {
            DebugScreen(
                onClose = { showDebug = false },
            )
            return@CompositionLocalProvider
        }
        Scaffold(
            topBar = {
                TopAppBar(
                    title = tabs[current].label,
                    // 【v0.3.6 体验】顶栏加一个常驻状态徽标。
                    // 用户在任何一页都应该一眼知道"现在到底在不在变声"，
                    // 而不是要切回总线页去看。这个信息比标题更重要，所以放顶栏。
                    actions = {
                        val running = halActive
                        val inject = injectRunning
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(end = 14.dp),
                        ) {
                            // 变声状态
                            StatusPill(
                                text = if (running) "变声中" else "已停止",
                                color = if (running) UiPalette.Ok else UiPalette.Idle,
                            )
                            if (inject) {
                                Spacer(Modifier.width(6.dp))
                                // 注入开着且变声停 = 危险，用红色
                                StatusPill(
                                    text = "注入",
                                    color = if (running) UiPalette.Accent else UiPalette.Danger,
                                )
                            }
                        }
                    },
                )
            },
            bottomBar = {
                NavigationBar {
                    tabs.forEachIndexed { index, tab ->
                        NavigationBarItem(
                            selected = current == index,
                            onClick = { current = index },
                            icon = tab.icon,
                            label = tab.label,
                        )
                    }
                }
            },
        ) { contentPadding ->
            // 【v0.3.6 体验】原来切 tab 是瞬间硬切，像换了个 App，没有连续感。
            // 现在用淡入 + 轻微上移的过渡：85ms 极短，既感觉到"切过去了"，
            // 又不拖沓（长动画在工具类 App 里会被用户嫌慢）。
            // key 用 tab 序号，切换时重放动画；slideIn 距离只有 12dp，
            // 避免视觉上"页面飞入"那种廉价感。
            AnimatedContent(
                targetState = tabs[current],
                transitionSpec = {
                    val dist = 12
                    fadeIn(
                        animationSpec = tween(85)
                    ) + slideInVertically(
                        animationSpec = tween(110),
                        initialOffsetY = { it / (100 / dist) }
                    ) togetherWith fadeOut(
                        animationSpec = tween(65)
                    )
                },
                label = "tab",
            ) { tab ->
                when (tab) {
                    // 【v0.4.21a / 磨砂玻璃 UI】五页全部走新版。
                    // prefs "glass_bus"=false 一键回整套旧版（A/B 兜底，
                    // 不用重新装 APK）。
                    // v0.4.21a：模型/机架/声卡/设置四页完成磨砂化。
                    RvcTab.BUS -> if (glass) {
                        GlassBusScreen(
                            contentPadding = contentPadding,
                            onGoModel = { current = RvcTab.VOICE.ordinal },
                        )
                    } else {
                        BusScreen(
                            contentPadding = contentPadding,
                            onGoRack = { current = RvcTab.RACK.ordinal },
                            onGoInject = { current = RvcTab.VMIC.ordinal },
                            onGoVoice = { current = RvcTab.VOICE.ordinal },
                        )
                    }
                    RvcTab.VOICE -> if (glass) {
                        GlassModelScreen(contentPadding = contentPadding)
                    } else {
                        VoiceScreen(contentPadding)
                    }
                    RvcTab.RACK -> if (glass) {
                        GlassRackScreen(contentPadding = contentPadding)
                    } else {
                        RackScreen(contentPadding)
                    }
                    RvcTab.VMIC -> if (glass) {
                        GlassVmicScreen(contentPadding = contentPadding)
                    } else {
                        VirtualMicScreen(contentPadding)
                    }
                    RvcTab.SETTINGS -> if (glass) {
                        GlassSettingsScreen(
                            contentPadding = contentPadding,
                            onOpenDebug = { showDebug = true },
                        )
                    } else {
                        SettingsScreen(
                            contentPadding = contentPadding,
                            onOpenDebug = { showDebug = true },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 顶栏状态徽标（v0.3.6）。
 *
 * 存在的理由：用户在任何一页都该一眼知道"现在在不在变声"。
 * 把它藏在总线页 = 每次都要切页确认，是最没必要的操作成本。
 *
 * 视觉：小圆角药丸 + 10% 透明状态色底 + 同色文字 —— 轻量、不抢标题，
 * 但余光扫到就能读出状态。
 */
@Composable
private fun StatusPill(text: String, color: androidx.compose.ui.graphics.Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(9.dp))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = color,
        )
    }
}
