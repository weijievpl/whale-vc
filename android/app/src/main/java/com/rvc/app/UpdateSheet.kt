/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.update.Updater
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Text

/** 刚打开时手机正忙，过几秒再查。 */
private const val LOOK_DELAY_MS = 3_000L

/** 别的弹窗刚关掉，不马上接着弹。 */
private const val SETTLE_MS = 600L

/**
 * 启动后查到新版本时的底部抽屉，挂在外壳上。
 * 别的弹窗或抽屉开着（窗口没有焦点）、正在变声时都先等着，空下来再拿出来。
 */
@Composable
internal fun UpdatePromptHost(vm: RvcViewModel) {
    LaunchedEffect(Unit) {
        delay(LOOK_DELAY_MS)
        // 自动截图巡检时不弹。
        if (!UiAuditController.isActive()) vm.lookForUpdate()
    }
    val offer by vm.updatePrompt.offer.collectAsStateWithLifecycle()
    val info = offer ?: return
    var shown by remember(info) { mutableStateOf(false) }
    if (shown) {
        UpdateSheet(vm, info)
        return
    }
    val free = LocalWindowInfo.current.isWindowFocused
    val live by vm.halActive.collectAsStateWithLifecycle()
    LaunchedEffect(free, live) {
        if (!free || live) return@LaunchedEffect
        delay(SETTLE_MS)
        shown = true
    }
}

@Composable
private fun UpdateSheet(vm: RvcViewModel, info: Updater.Info) {
    val context = LocalContext.current
    val step by vm.updatePrompt.step.collectAsStateWithLifecycle()
    val busy = step is UpdatePrompt.Step.Downloading
    val brief = remember(info) { UpdateNotes.brief(info.notes) }
    WhaleSheet(
        title = "发现新版本",
        subtitle = "新版本 ${info.version} · 现在用的是 ${BuildConfig.VERSION_NAME}",
        doneLabel = if (busy) "收起" else "以后再说",
        onDismiss = vm.updatePrompt::close,
    ) {
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (line in brief.lines) {
                if (line.heading) {
                    Text(line.text, Modifier.padding(top = 8.dp), color = GlassPalette.Ink, fontSize = WhaleType.Callout, fontWeight = FontWeight(600))
                } else {
                    Text("· ${line.text}", color = GlassPalette.Ink2, fontSize = WhaleType.Callout)
                }
            }
            if (brief.left > 0) Text("还有 ${brief.left} 条没列出来。", color = GlassPalette.Ink3, fontSize = WhaleType.Caption)
            WhaleButton("看完整说明", { Updater.openReleases(context) }, tier = WhaleButtonTier.SMALL, style = WhaleButtonStyle.PLAIN)
        }
        Text(
            UpdateCopy.status(step, info.size),
            Modifier.semantics { if (!busy) liveRegion = LiveRegionMode.Polite },
            color = if (step is UpdatePrompt.Step.Failed) GlassPalette.DangerInk else GlassPalette.Ink2,
            fontSize = WhaleType.Caption,
            style = WhaleType.Tabular,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WhaleButton("跳过此版", vm.updatePrompt::skip, Modifier.weight(1f), enabled = !busy)
            WhaleButton(UpdateCopy.action(step), vm::installUpdate, Modifier.weight(1f), style = WhaleButtonStyle.PRIMARY, enabled = !busy)
        }
    }
}
