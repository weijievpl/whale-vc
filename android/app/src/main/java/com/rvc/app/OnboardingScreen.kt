package com.rvc.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import top.yukonga.miuix.kmp.basic.Text

/** First-run onboarding and a required permission gate shown whenever a required grant is missing. */
@Composable
internal fun OnboardingScreen(
    onDone: () -> Unit,
    onSnapshotChanged: (PermissionSnapshot) -> Unit = {},
) {
    val context = LocalContext.current
    var snapshot by remember { mutableStateOf(PermissionGate.snapshot(context)) }
    var optionalInstallGranted by remember { mutableStateOf(PermissionGate.canInstallPackages(context)) }
    var automaticAuthorization by remember { mutableStateOf(false) }
    var requestedPermission by remember { mutableStateOf<RequiredPermission?>(null) }
    var settingsPermissionPending by remember { mutableStateOf(false) }
    var advanceAuthorization: (() -> Unit)? = null
    val lifecycleOwner = LocalLifecycleOwner.current
    fun refresh() {
        snapshot = PermissionGate.snapshot(context)
        optionalInstallGranted = PermissionGate.canInstallPackages(context)
        onSnapshotChanged(snapshot)
    }
    fun finishRuntimePermission(permission: RequiredPermission, granted: Boolean) {
        refresh()
        requestedPermission = null
        if (automaticAuthorization) {
            if (granted) advanceAuthorization?.invoke() else automaticAuthorization = false
        }
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refresh()
                val waiting = requestedPermission
                if (automaticAuthorization && settingsPermissionPending && waiting != null) {
                    settingsPermissionPending = false
                    if (waiting !in snapshot.missing()) {
                        requestedPermission = null
                        advanceAuthorization?.invoke()
                    } else {
                        requestedPermission = null
                        automaticAuthorization = false
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> finishRuntimePermission(RequiredPermission.MICROPHONE, granted) }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> finishRuntimePermission(RequiredPermission.NOTIFICATIONS, granted) }
    val storageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> finishRuntimePermission(RequiredPermission.ALL_FILES, granted) }

    fun openSystemIntent(intent: Intent) {
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }
    }
    fun request(permission: RequiredPermission) {
        requestedPermission = permission
        settingsPermissionPending = PermissionSettingsPolicy.requiresResume(permission, Build.VERSION.SDK_INT)
        when (permission) {
            RequiredPermission.MICROPHONE -> micLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
            RequiredPermission.NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= 33) notificationLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS) else finishRuntimePermission(permission, true)
            RequiredPermission.ALL_FILES -> if (Build.VERSION.SDK_INT >= 33) {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
                runCatching { context.startActivity(intent) }.onFailure {
                    openSystemIntent(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            } else storageLauncher.launch(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            RequiredPermission.BACKGROUND_UNRESTRICTED -> {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                runCatching { context.startActivity(intent) }.onFailure {
                    openSystemIntent(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                }
            }
            RequiredPermission.OVERLAY -> openSystemIntent(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
        }
    }
    fun nextPermission() {
        val next = snapshot.nextMissing()
        if (next == null) {
            automaticAuthorization = false
            requestedPermission = null
        } else request(next)
    }
    advanceAuthorization = { nextPermission() }

    LaunchedEffect(Unit) { refresh() }
    val missing = snapshot.missingCount()
    Column(
        Modifier
            .fillMaxSize()
            .background(GlassPalette.Bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = BusHomeGeometry.PAGE_SIDE_PADDING_DP.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("进入鲸变前 · 权限准备", fontSize = WhaleType.Title, fontWeight = FontWeight.Bold, color = GlassPalette.Ink)
        Text("完成 4 项必选权限后即可进入。麦克风用于实时变声；其余权限帮助导入本地模型、保障后台运行。悬浮窗只用于灵动岛，可稍后再开。", fontSize = WhaleType.Callout, color = GlassPalette.Ink2)
        PermissionRow("麦克风权限", "实时变声采集必需", snapshot.microphone, "去授权") { request(RequiredPermission.MICROPHONE) }
        PermissionRow("全部文件访问", "读取/导入 .pth、.index 与角色目录必需", snapshot.allFiles, "去授权") { request(RequiredPermission.ALL_FILES) }
        PermissionRow("后台无限制", "忽略电池优化，降低 HyperOS/MIUI 后台中断风险", snapshot.backgroundUnrestricted, "去设置") { request(RequiredPermission.BACKGROUND_UNRESTRICTED) }
        PermissionRow("常驻通知", "前台服务保活与通知栏停止入口必需", snapshot.notifications, "去授权") { request(RequiredPermission.NOTIFICATIONS) }
        Text("推荐设置（可选）", fontSize = WhaleType.Body, fontWeight = FontWeight.SemiBold, color = GlassPalette.Ink, modifier = Modifier.padding(top = 8.dp))
        PermissionRow("悬浮窗权限", "灵动岛需要显示在其他应用上层；不开也能正常变声", snapshot.overlay, "去授权", optional = true) { request(RequiredPermission.OVERLAY) }
        PermissionRow("应用内更新安装", "允许安装已校验的应用内更新", optionalInstallGranted, "去设置", optional = true) {
            if (Build.VERSION.SDK_INT >= 26) openSystemIntent(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
        }
        PermissionRow("应用权限与后台自启动", "可在系统应用信息中补充自启动、后台弹出等厂商选项", true, "打开", optional = true) {
            openSystemIntent(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
        }
        RomKeepAliveCard(context, compact = true)
        // T-111：任何时候只有一个主按钮——没授完时是「一键逐项授权」，授完后换成「进入鲸变」；另一个如实置灰。
        WhaleButton(
            "一键逐项授权${if (missing > 0) "（还差 $missing 项）" else "（已完成）"}",
            onClick = {
                automaticAuthorization = true
                nextPermission()
            },
            modifier = Modifier.fillMaxWidth(),
            tier = WhaleButtonTier.LARGE,
            style = if (missing > 0) WhaleButtonStyle.PRIMARY else WhaleButtonStyle.SECONDARY,
            enabled = missing > 0,
        )
        WhaleButton(
            if (missing == 0) "进入鲸变" else "还差 $missing 项必选权限未授权",
            onClick = { if (snapshot.allRequiredGranted()) onDone() },
            modifier = Modifier.fillMaxWidth(),
            tier = WhaleButtonTier.LARGE,
            style = if (missing == 0) WhaleButtonStyle.PRIMARY else WhaleButtonStyle.SECONDARY,
            enabled = missing == 0,
        )
        Text("所有权限均由系统弹窗/设置页授予；可选项不会阻断使用。", fontSize = WhaleType.Micro, color = GlassPalette.Ink3)
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    action: String,
    optional: Boolean = false,
    onClick: () -> Unit,
) {
    val badgeBg = if (granted) GlassPalette.okSoft() else GlassPalette.warnSoft()
    val badgeFg = if (granted) GlassPalette.Ok else GlassPalette.Warn
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .whaleGroupSurface()
            .padding(horizontal = BusHomeGeometry.CARD_PADDING_DP.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = WhaleType.Body, fontWeight = FontWeight.SemiBold, color = GlassPalette.Ink)
            Text(subtitle, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
        }
        Text(
            text = if (granted) "已授权" else if (optional) "可选" else "待授权",
            fontSize = WhaleType.Micro,
            maxLines = 1,
            fontWeight = FontWeight.SemiBold,
            color = badgeFg,
            modifier = Modifier
                .clip(GlassPalette.PillShape)
                .background(badgeBg)
                .padding(horizontal = 8.dp, vertical = 2.dp),
        )
        if (!granted || optional) GlassSmallActionButton(action, onClick)
    }
}
