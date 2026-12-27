/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import java.io.File
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Text

/**
 * T-117：总线页「回听刚才 10 秒」。整行点一下播放、再点一下停止；没有可听的声音时不可点。
 * T-119：不再自带卡片底，与「耳返监听」同在一张「听」的卡片里，由总线页铺底。
 * 右侧「⋯」里是保存、分享与清空，只在确有声音时出现。离开本页或切到后台立即停止。
 */
@Composable
internal fun BusReplayRow(vm: RvcViewModel, running: Boolean) {
    val playback by ReplayPlayer.state.collectAsStateWithLifecycle()
    val exportClip by vm.replayExport.collectAsStateWithLifecycle()
    val owner = LocalLifecycleOwner.current
    var ready by remember { mutableStateOf(LiveReplay.shelf.ready()) }

    // 变声中每半秒查一次（只读几个数）；停机后缓冲不再变化，补查一次最后写入的声音就停。
    LaunchedEffect(owner, running, playback.playing, exportClip) {
        ready = LiveReplay.shelf.ready()
        if (running) {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    ready = LiveReplay.shelf.ready()
                    delay(ReplayPolicy.READY_POLL_MS)
                }
            }
        } else {
            delay(2 * ReplayPolicy.READY_POLL_MS)
            ready = LiveReplay.shelf.ready()
        }
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) ReplayPlayer.stop() }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            ReplayPlayer.stop()
        }
    }

    val playing = playback.playing
    val enabled = playing || ready
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f)
                .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
                .clickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClickLabel = if (playing) "停止回听" else "播放刚才的变声成品",
                ) { ReplayPlayer.toggle { vm.postNotice(it) } }
                .padding(horizontal = BusHomeGeometry.CARD_PADDING_DP.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "回听刚才 ${ReplayRing.WINDOW_SECONDS} 秒",
                    fontSize = WhaleType.Body,
                    color = if (enabled) GlassPalette.Ink else GlassPalette.Ink3,
                    fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
                )
                Text(
                    text = ReplayPolicy.note(playing, playback.positionMs, playback.durationMs, ready, running),
                    fontSize = WhaleType.Caption,
                    color = GlassPalette.Ink2,
                    style = WhaleType.Tabular,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(12.dp))
            WhaleGlyphIcon(
                if (playing) WhaleGlyph.STOP else WhaleGlyph.PLAY,
                tint = if (enabled) GlassPalette.PrimaryInk else GlassPalette.Ink3,
                size = 16.dp,
            )
        }
        if (ready && !playing) {
            Box(
                Modifier.size(BusHomeGeometry.TOUCH_TARGET_DP.dp).clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = "保存、分享或清空") { vm.openReplayExport() },
                contentAlignment = Alignment.Center,
            ) {
                WhaleGlyphIcon(WhaleGlyph.MORE, tint = GlassPalette.Ink2, size = 18.dp, contentDescription = "更多操作：刚才的变声成品")
            }
        }
    }
    exportClip?.let { ReplayExportDialog(vm, it) }
}

@Composable
private fun ReplayExportDialog(vm: RvcViewModel, clip: ReplayClip) {
    val ctx = LocalContext.current
    val exporting by vm.replayExporting.collectAsStateWithLifecycle()
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { target ->
        if (target != null) vm.saveReplay(target)
    }
    WhaleDialog(
        title = "刚才的变声成品",
        message = ReplayPolicy.clipLine(clip.durationMs),
        onDismissRequest = { vm.closeReplayExport() },
        secondary = WhaleDialogAction("关闭", onClick = { vm.closeReplayExport() }),
    ) {
        WhaleButton(
            "保存 WAV 到文件…",
            onClick = { saveLauncher.launch(ReplayExport.suggestedName(System.currentTimeMillis())) },
            Modifier.fillMaxWidth(),
            tier = WhaleButtonTier.LARGE,
            enabled = !exporting,
        )
        WhaleButton(
            "分享 WAV 到其他应用",
            onClick = { vm.shareReplay { file -> shareReplayWav(ctx, file) } },
            Modifier.fillMaxWidth(),
            tier = WhaleButtonTier.LARGE,
            enabled = !exporting,
        )
        WhaleButton(
            "清空这段声音",
            onClick = { vm.clearReplay() },
            Modifier.fillMaxWidth(),
            tier = WhaleButtonTier.LARGE,
            style = WhaleButtonStyle.DANGER,
            enabled = !exporting,
        )
    }
}

private fun shareReplayWav(ctx: Context, file: File) {
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "audio/wav"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(send, "分享变声成品").apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
}
