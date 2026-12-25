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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.rvc.app.ui.design.WhaleStatusTag
import com.rvc.app.ui.design.WhaleTone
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
        Text("先给鲸变几项权限", fontSize = WhaleType.Title, fontWeight = FontWeight.Bold, color = GlassPalette.Ink)
        Text("给了下面 4 项就能进入。推荐设置以后再开也不影响变声。", fontSize = WhaleType.Callout, color = GlassPalette.Ink2)
        PermissionRow("麦克风权限", "听到你的声音才能变声", snapshot.microphone, "去授权") { request(RequiredPermission.MICROPHONE) }
        PermissionRow("全部文件访问", "读取和导入音色文件", snapshot.allFiles, "去授权") { request(RequiredPermission.ALL_FILES) }
        PermissionRow("后台无限制", "切到别的应用时，变声不容易被系统停掉", snapshot.backgroundUnrestricted, "去设置") { request(RequiredPermission.BACKGROUND_UNRESTRICTED) }
        PermissionRow("通知", "变声时留在通知栏，随时能停", snapshot.notifications, "去授权") { request(RequiredPermission.NOTIFICATIONS) }
        Text("推荐设置（可选）", fontSize = WhaleType.Body, fontWeight = FontWeight.SemiBold, color = GlassPalette.Ink, modifier = Modifier.padding(top = 8.dp))
        PermissionRow("悬浮窗权限", "灵动岛要用，不开也能变声", snapshot.overlay, "去授权", optional = true) { request(RequiredPermission.OVERLAY) }
        PermissionRow("安装更新", "在鲸变里直接装新版本", optionalInstallGranted, "去设置", optional = true) {
            if (Build.VERSION.SDK_INT >= 26) openSystemIntent(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
        }
        PermissionRow("自启动与后台弹出", "有些手机要在应用信息里单独打开", null, "打开", optional = true) {
            openSystemIntent(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
        }
        RomKeepAliveCard(context, compact = true)
        // T-111：任何时候只有一个主按钮——没授完时是「逐项授权」，授完后换成「进入鲸变」；另一个如实置灰。
        WhaleButton(
            "逐项授权${if (missing > 0) "（还差 $missing 项）" else "（已完成）"}",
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
            if (missing == 0) "进入鲸变" else "授权后就能进入",
            onClick = { if (snapshot.allRequiredGranted()) onDone() },
            modifier = Modifier.fillMaxWidth(),
            tier = WhaleButtonTier.LARGE,
            style = if (missing == 0) WhaleButtonStyle.PRIMARY else WhaleButtonStyle.SECONDARY,
            enabled = missing == 0,
        )
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    /** null = 系统不提供查询（厂商自启动等）：只给入口，不替用户报「已授权」。 */
    granted: Boolean?,
    action: String,
    optional: Boolean = false,
    onClick: () -> Unit,
) {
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
        when {
            granted == true -> WhaleStatusTag("已授权", WhaleTone.OK)
            optional -> WhaleStatusTag("可选", WhaleTone.NEUTRAL)
            else -> WhaleStatusTag("待授权", WhaleTone.WARN)
        }
        if (granted != true || optional) GlassSmallActionButton(action, onClick)
    }
}
