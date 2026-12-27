/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.rvc.app.inject.WhaleShizukuLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

/**
 * 用到微信 / QQ / 游戏：三步，做完一步自己打勾，只有眼下这一步能点。
 * 只在用户说要用到别的应用时才出现，装好应用后的第一次打开不提 Shizuku。
 */
@Composable
internal fun OtherAppsSheet(vm: RvcViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var facts by remember { mutableStateOf<OtherAppsFacts?>(null) }
    var trouble by remember { mutableStateOf<String?>(null) }
    // 人会切去 Shizuku 和系统设置再回来：在前台时一秒查一次，切走就停。
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                facts = withContext(Dispatchers.IO) { vm.otherAppsFacts() }
                delay(REFRESH_MS)
            }
        }
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // 拒绝过两次系统就不再弹窗，只能去应用信息里开。
        if (!granted) AppPermissions.openDetails(context)
    }

    fun start() {
        onDismiss()
        vm.startForOtherApps()
    }

    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) start() else trouble = FittingCopy.DENIED
    }

    fun open(intent: Intent?, otherwise: String) {
        trouble = if (intent != null && runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) null else otherwise
    }

    fun act(step: OtherAppsGuide.Step) = when (step) {
        OtherAppsGuide.Step.INSTALL -> open(Intent(Intent.ACTION_VIEW, Uri.parse(OtherAppsGuide.DOWNLOAD_URL)), "没找到浏览器，请自己搜索「Shizuku」官网下载")
        OtherAppsGuide.Step.START -> open(context.packageManager.getLaunchIntentForPackage(OtherAppsGuide.SHIZUKU_PACKAGE), "没能打开 Shizuku，请从桌面打开它")
        OtherAppsGuide.Step.ALLOW -> WhaleShizukuLauncher.requestShizukuPermission(context.applicationContext) { granted ->
            trouble = if (granted) null else "没有授权。可以在 Shizuku 的「已授权应用」里打开鲸变"
        }
    }

    WhaleSheet(title = "用到微信 / QQ / 游戏", onDismiss = onDismiss, scrollable = true) {
        val now = facts
        if (now == null) {
            Text("正在检查…", fontSize = WhaleType.Callout, color = GlassPalette.Ink2)
            return@WhaleSheet
        }
        val next = OtherAppsGuide.next(now)
        val ready = OtherAppsGuide.ready(now)
        val words = trouble ?: now.blocked?.takeIf { now.allowed && !ready }
        WhaleGroup(header = OtherAppsGuide.headline(now)) {
            if (now.rooted) WhaleRow("Root 权限", value = "已授权", last = true)
            else OtherAppsGuide.Step.entries.forEach { step ->
                WhaleRow(
                    step.title,
                    note = OtherAppsGuide.note(step, now).takeIf { step == next },
                    value = if (OtherAppsGuide.done(step, now)) "好了" else step.action.takeIf { step == next },
                    onClick = if (step == next) ({ act(step) }) else null,
                    onClickLabel = step.action,
                    last = step == OtherAppsGuide.Step.entries.last(),
                )
            }
        }
        words?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontSize = WhaleType.Callout, color = GlassPalette.WarnInk)
        }
        val extras = OtherAppsGuide.missingExtras(now)
        if (ready && extras.isNotEmpty()) WhaleGroup(header = "建议打开，不开也能用") {
            extras.forEach { extra ->
                WhaleRow(
                    extra.title,
                    note = extra.note,
                    value = "去打开",
                    onClick = {
                        when (extra) {
                            OtherAppsGuide.Extra.NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= 33) notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                            OtherAppsGuide.Extra.BACKGROUND -> AppPermissions.openBackground(context)
                        }
                    },
                    onClickLabel = "打开${extra.title}",
                    last = extra == extras.last(),
                )
            }
        }
        WhaleButton(
            "开始变声",
            onClick = {
                if (AppPermissions.microphone(context)) start() else microphone.launch(android.Manifest.permission.RECORD_AUDIO)
            },
            modifier = Modifier.fillMaxWidth(),
            tier = WhaleButtonTier.LARGE,
            style = WhaleButtonStyle.PRIMARY,
            enabled = ready,
        )
        Text(
            if (ready) "开着变声再去微信、QQ 或游戏里录音，灵动岛或通知栏写着「正向…送声」，才是真的送过去了"
            else "做完上面几步才能开始。只想自己听听，不用做这些",
            fontSize = WhaleType.Caption,
            color = GlassPalette.Ink2,
        )
    }
}

private const val REFRESH_MS = 1_000L
