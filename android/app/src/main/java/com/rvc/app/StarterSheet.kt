/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import top.yukonga.miuix.kmp.basic.Text

/** 抽屉外面的事：正在做什么、刚才说了什么。都由音色页拿着，关掉抽屉不影响下载。 */
internal class StarterDesk(
    val refreshing: Boolean,
    /** 没读到网上列表的原因。两个试机音色随安装包带着，照样在。 */
    val offline: String?,
    /** 自己加的音色源这次出的问题；一个源都没启用时为 null。 */
    val customNotes: List<String>?,
    /** 全局提示压在抽屉下面看不见，下载和试听没成的原因写在这里。 */
    val said: String?,
    val cancelling: Boolean,
    val cancellable: () -> Boolean,
)

/**
 * 「试机音色」抽屉：一女一男两个，先听一段、点一下就装；没有网也听得到。
 * 自己加了音色源的，那些音色也在这里，用同一张卡、同一条下载路。
 */
@Composable
internal fun StarterSheet(
    vm: RvcViewModel,
    view: CatalogSources.View,
    desk: StarterDesk,
    onSay: (String) -> Unit,
    onDownload: (UniversalVoiceCatalog.UniversalVoiceEntry) -> Unit,
    onCancel: () -> Unit,
    onUse: (RoleInfo) -> Unit,
    onSources: () -> Unit,
    onRefresh: () -> Unit,
    onCommunity: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val roles by vm.roles.collectAsStateWithLifecycle()
    val links by vm.builtinLinks.collectAsStateWithLifecycle()
    val currentRole by vm.currentRoleId.collectAsStateWithLifecycle()
    val audition by BuiltinPreviewPlayer.state.collectAsStateWithLifecycle()
    // 下载器按数据块回调：按 5% 一档去重，抽屉不跟着每一块重组。
    val progress by remember {
        VoicePlazaController.state.map { DownloadProgressPolicy.view(it.activeImport?.voiceId, it.activeImport?.percent) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)
    DisposableEffect(Unit) { onDispose { BuiltinPreviewPlayer.stop() } }
    var query by remember { mutableStateOf("") }
    val cancellable = progress != null && desk.cancellable()
    val rows = remember(view.entries, query, desk.said != null, cancellable, desk.customNotes != null) {
        StarterRow.of(view.entries, query, said = desk.said != null, cancellable = cancellable, custom = desk.customNotes != null)
    }

    WhaleSheet(title = StarterVoices.TITLE, subtitle = "先挑一个把变声试通，合规开源", onDismiss = onDismiss, grouped = true) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(rows, key = { it.key }, contentType = { (it as? StarterRow.Fixed) ?: StarterRow.Voice::class }) { row ->
                when (row) {
                    is StarterRow.Voice -> {
                        val entry = row.entry
                        val installed = links[entry.id]?.let { roleId -> roles.firstOrNull { it.modelId == roleId } }
                        val loading = progress?.takeIf { installed == null && it.voiceId == entry.id }
                        val listening = audition.takeIf { it.voiceId == entry.id }
                        val source = entry.previewSource ?: PreviewAudioPolicy.Source.UNKNOWN
                        VoiceCard(
                            title = entry.name,
                            labels = when {
                                loading == null -> VoiceLabel.line(
                                    entry.tags, if (entry.id in view.origins) VoiceLabel.Origin.CUSTOM else VoiceLabel.originOf(entry.id, entry.id, community = false),
                                )
                                desk.cancelling -> "正在取消…"
                                else -> "${loading.phase} · ${loading.percent}%"
                            },
                            selected = installed != null && installed.modelId == currentRole,
                            installed = installed != null,
                            onClick = { if (installed == null) onDownload(entry) else onUse(installed) },
                            onClickLabel = if (installed == null) "下载" else "使用该音色",
                            onDownload = if (installed == null && loading == null) ({ onDownload(entry) }) else null,
                            progress = loading?.percent,
                            // 目录里没有录音的，就没有播放键。
                            key = entry.previewAudioUrl?.let { url ->
                                VoiceKey(
                                    on = listening != null,
                                    description = if (listening != null) "停止试听：${entry.name}" else "${source.note}：${entry.name}",
                                    state = if (listening == null) "未试听" else if (listening.playing) "试听中" else "正在加载试听",
                                    motion = if (listening != null) VoiceMotion.Clip { BuiltinPreviewPlayer.progress() } else VoiceMotion.Rest,
                                    onClick = { BuiltinPreviewPlayer.toggle(context, entry.id, url, onSay) },
                                )
                            },
                            // 没装的写明多大、什么许可、试听放的是什么；装好的告诉人去哪里找它。
                            note = if (installed != null) "已装好，点一下就用它"
                            else ModelLibraryGeometry.builtinSizeLabel(entry.pth.size, entry.index?.size, entry.license) + "\n" +
                                (if (entry.previewAudioUrl != null) source.note else "没有试听"),
                        )
                    }
                    StarterRow.Fixed.SAID ->
                        Text(desk.said.orEmpty(), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = GlassPalette.WarnInk, fontSize = WhaleType.Caption)
                    StarterRow.Fixed.SEARCH -> ModelSearchField(query, { query = it }, "搜索这里的音色")
                    StarterRow.Fixed.NONE -> Text("没有符合条件的音色，换个词试试。", color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
                    StarterRow.Fixed.CANCEL ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("关掉这里也会接着下。", Modifier.weight(1f), color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
                            ModelActionPill("取消下载", onClick = onCancel)
                        }
                    // 启用了自己加的源：免责声明一直在，后面跟着各个源的问题。
                    StarterRow.Fixed.CUSTOM ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(CatalogSources.DISCLAIMER, color = GlassPalette.WarnInk, fontSize = WhaleType.Micro, fontWeight = FontWeight(600))
                            desk.customNotes.orEmpty().forEach { Text(it, color = GlassPalette.Ink2, fontSize = WhaleType.Micro) }
                        }
                    StarterRow.Fixed.MORE -> WhaleButton("去社区广场挑更多", onCommunity, Modifier.fillMaxWidth(), style = WhaleButtonStyle.TONAL)
                    StarterRow.Fixed.SOURCE ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                desk.offline?.let { "没读到最新的列表：$it" } ?: "也可以加上你自己的音色源。",
                                Modifier.weight(1f),
                                color = if (desk.offline != null) GlassPalette.WarnInk else GlassPalette.Ink2,
                                fontSize = WhaleType.Caption,
                            )
                            ModelActionPill("音色源", onClick = onSources)
                            ModelActionPill(if (desk.refreshing) "刷新中…" else "刷新", onClick = onRefresh)
                        }
                }
            }
        }
    }
}
