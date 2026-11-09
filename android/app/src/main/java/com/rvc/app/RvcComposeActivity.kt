package com.rvc.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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

/**
 * P2.1:Compose + Miuix 新 UI 入口(launcher)。
 * P2.7:三 tab 改为 变声(首页默认)/ 模型包 / 设置。
 *
 * 主题跟随系统(Miuix ColorSchemeMode.System)。
 * 业务逻辑全部走 RvcCore(经 ViewModel),本文件只负责壳。
 */
class RvcComposeActivity : ComponentActivity() {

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
     * 生命周期：切到别的 App（微信/录音机）时【不能】停掉音频引擎。
     *
     * 之前这里无条件调用 AppAudioPreview.stop()，导致：
     *   - 一离开 App，RVC 推理线程立刻终止
     *   - 注入通道（AudioPolicy）被 unregisterAudioPolicy 注销
     *   - 目标 App 读回的是原始麦克风，或干脆什么都没
     *
     * 实测证据（dumpsys audio）：
     *   20:34:38 registerAudioPolicy pid:10344  Mix:0-Typ:r-Rul:1 Mix:1-Typ:r-Rul:1
     *   20:38:25 unregisterAudioPolicy        ← 切走后 21 秒被自己注销
     *
     * 现在改为：只要用户开了变声（halActive），就保持运行；
     * 只有用户主动关闭才停。
     */
    override fun onStop() {
        // 刻意留空：音频引擎的生命周期由「总线」页的总开关控制，
        // 不跟随 Activity 前后台。
        super.onStop()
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
            when (tabs[current]) {
                RvcTab.BUS -> BusScreen(
                    contentPadding = contentPadding,
                    onGoRack = { current = RvcTab.RACK.ordinal },
                    onGoInject = { current = RvcTab.VMIC.ordinal },
                    onGoVoice = { current = RvcTab.VOICE.ordinal },
                )
                RvcTab.VOICE -> VoiceScreen(contentPadding)
                RvcTab.RACK -> RackScreen(contentPadding)
                RvcTab.VMIC -> VirtualMicScreen(contentPadding)
                RvcTab.SETTINGS -> SettingsScreen(
                    contentPadding = contentPadding,
                    onOpenDebug = {
                        showDebug = true
                    },
                )
            }
        }
    }
}
