package com.rvc.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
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
        // 【性能 P4】把 ViewModel 首次创建（含初始化读配置）的主线程耗时记进生命周期时间线，冷启动可量化。
        val startedAt = android.os.SystemClock.uptimeMillis()
        androidx.lifecycle.ViewModelProvider(this)[RvcViewModel::class.java]
            .also { RvcDiagnostics.record("RvcViewModel 获取耗时 ${android.os.SystemClock.uptimeMillis() - startedAt}ms") }
    }

    /** 是否因为切到后台而主动让出了麦克风（回前台时据此自动恢复）。 */
    @Volatile private var appInBackground = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RvcDiagnostics.record("Activity.onCreate")
        // targetSdk 35 下明确接管 edge-to-edge；Insets 只在 Glass Shell 统一消费。
        enableEdgeToEdge()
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
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    /**
     * 统一处理外部拉起意图：
     *   1) 控制中心快捷磁贴的前台开启请求（EXTRA_QUICK_START）
     *   2) 微信/QQ/文件管理器「用鲸变打开 / 分享」.zip 模型包（ACTION_VIEW / ACTION_SEND）
     * 消费后立即清空对应 extra/data，避免屏幕旋转或重建时重复触发。
     */
    private fun handleIncomingIntent(intent: android.content.Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(WhaleVcTileService.EXTRA_QUICK_START, false)) {
            intent.removeExtra(WhaleVcTileService.EXTRA_QUICK_START)
            val hasMic = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                vm.showNotice("快捷开启需要麦克风权限，请在「总线」页点击开启并授权")
                return
            }
            if (!AppAudioPreview.isRunning()) {
                vm.setHalActive(true)
            }
            return
        }

        val zipUri: android.net.Uri? = when (intent.action) {
            android.content.Intent.ACTION_VIEW -> intent.data.also { intent.data = null }
            android.content.Intent.ACTION_SEND -> {
                val u = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM, android.net.Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM)
                }
                intent.removeExtra(android.content.Intent.EXTRA_STREAM)
                u
            }
            else -> null
        }
        if (zipUri != null) {
            if (zipUri.scheme != "content" && zipUri.scheme != "file") {
                vm.postNotice("不支持的文件来源")
                return
            }
            val mime = runCatching { contentResolver.getType(zipUri)?.lowercase().orEmpty() }.getOrDefault("")
            val name = runCatching {
                contentResolver.query(zipUri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0).orEmpty() else "" }.orEmpty()
            }.getOrDefault("")
            if (mime.isNotEmpty() && mime !in setOf("application/zip", "application/x-zip-compressed", "application/octet-stream") &&
                !name.endsWith(".zip", ignoreCase = true) && !name.endsWith(".pth", ignoreCase = true)) {
                vm.postNotice("只支持 ZIP 压缩包和 .pth 模型")
                return
            }
            vm.importExternalZip(zipUri)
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
        RvcDiagnostics.record("Activity.onStop")
        RvcDiagnostics.flushTimeline("Activity.onStop")
        super.onStop()
        appInBackground = true
        AppForeground.onStop(isChangingConfigurations)
        vm.setUiVisible(false)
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
        RvcDiagnostics.record("Activity.onStart")
        appInBackground = false
        AppForeground.onStart(isInMultiWindowMode)
        vm.setUiVisible(true)
        // 如果是因为切后台被挂起，回到前台自动恢复
        if (vm.isSuspendedByBackground()) {
            vm.resumeFromBackground()
        }
    }

    override fun onResume() {
        super.onResume()
        RvcDiagnostics.record("Activity.onResume")
        RvcDiagnostics.recordAudioEnvironment(applicationContext)
        vm.reconcileAfterForeground()
        com.rvc.app.island.IslandOverlayService.reconcile(applicationContext)
        AndroidUiFrameMonitor.attach(window)
    }

    /** 缩成小窗 / 分屏时旁边就是别的应用，灵动岛该出来。 */
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        AppForeground.onWindowModeChanged(isInMultiWindowMode)
    }

    override fun onPause() {
        AndroidUiFrameMonitor.detach(window)
        RvcDiagnostics.record("Activity.onPause")
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        RvcDiagnostics.record("Activity.onSaveInstanceState")
        super.onSaveInstanceState(outState)
    }

    /** 真正退出（划掉任务）时才释放资源，避免麦克风被永久占用。 */
    override fun onDestroy() {
        RvcDiagnostics.record("Activity.onDestroy finishing=$isFinishing")
        RvcDiagnostics.flushTimeline("Activity.onDestroy")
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
    // 调试页:全屏叠在五页之上。
    // 【自动化友好】支持 `am start --ez open_debug true` 直达调试页：
    // 自动跑基准/自检时不必再走"设置页版本行连点 5 次"。
    val _actCtx = androidx.compose.ui.platform.LocalContext.current
    var showDebug by rememberSaveable {
        mutableStateOf(
            (_actCtx as? android.app.Activity)
                ?.intent?.getBooleanExtra("open_debug", false) == true
        )
    }

    val appVm: RvcViewModel = viewModel()

    // 【自动化】files/autorun_bench.txt 存在时，启动后自动跑一次「单段真实基准」。
    // 仅供调试/自动化：改完参数（块长、并行开关）后 `am force-stop` + 重开即可测，
    // 不必再走"设置页版本行连点 5 次"。跑完请删除该文件。
    androidx.compose.runtime.LaunchedEffect(Unit) {
        runCatching {
            val f = java.io.File(_actCtx.filesDir, "autorun_bench.txt")
            if (f.isFile) {
                f.delete()
                kotlinx.coroutines.delay(1500)
                appVm.runBenchmarkSingle()
            }
        }
    }
    val activityForAudit = LocalContext.current as? android.app.Activity
    // 仅钳制本 App Compose 控制台，避免系统 1.3x 字号撑破固定精密控件的几何。
    val density = LocalDensity.current
    val compactDensity = remember(density.density, density.fontScale) {
        Density(density.density, density.fontScale.coerceAtMost(1.15f))
    }

    // Miuix 0.9.3 Overlay 组件(OverlayDialog 等)内部 NavigationBackHandler 需要
    // LocalNavigationEventDispatcherOwner;此处根部提供(手写导航,无 navigation3 宿主)。
    val navOwner = rememberNavigationEventDispatcherOwner(enabled = true, parent = null)
    CompositionLocalProvider(
        LocalNavigationEventDispatcherOwner provides navOwner,
        LocalDensity provides compactDensity,
    ) {
        // 首次启动引导（只显示一次；prefs onboarded）
        val _prefs = AppPrefs.main(androidx.compose.ui.platform.LocalContext.current)
        var onboarded by androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf(_prefs.getBoolean("onboarded", false))
        }
        var requiredPermissions by androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf(PermissionGate.snapshot(_actCtx))
        }
        val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
        androidx.compose.runtime.DisposableEffect(lifecycleOwner, _actCtx) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) requiredPermissions = PermissionGate.snapshot(_actCtx)
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
        val auditBypass = BuildConfig.DEBUG && UiAuditController.isActive()
        if (!auditBypass && (!onboarded || !requiredPermissions.allRequiredGranted())) {
            OnboardingScreen(
                onSnapshotChanged = { requiredPermissions = it },
                onDone = {
                    if (PermissionGate.snapshot(_actCtx).allRequiredGranted()) {
                        _prefs.edit().putBoolean("onboarded", true).apply()
                        onboarded = true
                        requiredPermissions = PermissionGate.snapshot(_actCtx)
                    }
                },
            )
            return@CompositionLocalProvider
        }
        if (showDebug) {
            DebugScreen(
                onClose = { showDebug = false },
                onRunUiAudit = { activityForAudit?.let { activity -> showDebug = false; UiAuditController.start(activity) } },
            )
            return@CompositionLocalProvider
        }
        // 【v0.4.23a】严格 1:1 原型复刻：不再套 Miuix Scaffold 顶栏/底栏。
        // 原型自己的 app/page/tabs 容器由 GlassAppShell 实现。
        GlassAppShell(
            showDebug = false,
            onOpenDebug = { showDebug = true },
            onCloseDebug = { showDebug = false },
            vm = appVm,
        )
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
