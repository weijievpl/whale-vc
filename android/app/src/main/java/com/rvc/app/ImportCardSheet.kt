/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.nativeengine.DecoderNative
import com.rvc.app.ui.design.WhaleGlyph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

/** 导入成功的卡片（[ImportDesk]）：装的是哪个、有什么要留意的、要不要现在用。[onTry] 收底下点的那个搜索词，这里不联网。 */
@Composable
internal fun ImportCardHost(vm: RvcViewModel, onTry: (String) -> Unit) {
    val card = vm.importDesk.card.collectAsStateWithLifecycle().value ?: return
    // 接着又弹出下一张时，上一张点开的、选着的都不带过去。
    key(card.op) {
        ImportCardSheet(vm, card) { words ->
            vm.closeImportCard(card.op)
            onTry(words)
        }
    }
}

@Composable
private fun ImportCardSheet(vm: RvcViewModel, card: ImportCard, onTry: (String) -> Unit) {
    val step by vm.importUse.step.collectAsStateWithLifecycle()
    val current by vm.currentRoleId.collectAsStateWithLifecycle()
    val live by vm.halActive.collectAsStateWithLifecycle()
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    var all by rememberSaveable { mutableStateOf(false) }
    val voice = card.voices.firstOrNull { it.role.modelId == picked } ?: card.voices.firstOrNull()
    val close = { vm.closeImportCard(card.op) }
    WhaleSheet(card.title, close, doneLabel = "关闭", scrollable = true, mark = WhaleGlyph.CHECK, frame = SheetFrame.Card) {
        if (card.pending > 0) {
            Text(ImportCard.PENDING, color = GlassPalette.Ink2, fontSize = WhaleType.Callout)
            WhaleButton("重新读取列表", { vm.refreshRoles(adopt = false) }, Modifier.fillMaxWidth(), style = WhaleButtonStyle.TONAL)
        }
        if (voice != null) {
            VoiceHead(vm, voice)
            if (card.voices.size > 1) WhaleGroup {
                val shown = if (all) card.voices else card.voices.take(FEW)
                shown.forEachIndexed { i, each ->
                    WhaleRow(
                        voiceDisplayName(each.role.name), value = if (each === voice) "选着" else null,
                        onClick = { picked = each.role.modelId }, onClickLabel = "看这一个", last = i == shown.lastIndex && shown.size == card.voices.size,
                    )
                }
                if (shown.size < card.voices.size) WhaleRow("全部 ${card.voices.size} 个", onClick = { all = true }, onClickLabel = "全部列出来", last = true)
            }
            for (line in ImportCard.warnings(voice)) Text(line, color = GlassPalette.WarnInk, fontSize = WhaleType.Caption)
        }
        Others(card)
        if (voice != null) {
            Details(voice, card.done)
            step.said?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = GlassPalette.DangerInk, fontSize = WhaleType.Caption) }
            val mine = voice.role.modelId == current
            val moving = step.switching != null
            WhaleButton(
                if (moving) "正在换过去…" else if (!mine) "使用此音色" else if (live) "正在使用" else "已选中",
                { vm.importUse.use(voice.role.modelId) }, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.PRIMARY, enabled = !mine && !moving,
            )
        }
        WhaleButton("留在音色库", close, Modifier.fillMaxWidth(), style = WhaleButtonStyle.SECONDARY)
        voice?.let { Hints(vm, card, it, onTry) }
    }
    if (step.asking != null) WhaleDialog(
        title = "切换正在使用的音色？",
        message = "正在变声，换过去以后对方马上听到的就是新音色。",
        onDismissRequest = vm.importUse::cancel,
        secondary = WhaleDialogAction("先不换", onClick = vm.importUse::cancel),
        primary = WhaleDialogAction("切换", onClick = vm.importUse::confirm),
    )
}

/** 图片只用手机里有的，没有就是按名字算出来的声纹。 */
@Composable
private fun VoiceHead(vm: RvcViewModel, voice: ImportCard.Voice) {
    val revision by vm.avatarRevision.collectAsStateWithLifecycle()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        RoleAvatarView(voice.role.name, voice.role.dir, size = 48.dp, revision = revision)
        Column(Modifier.weight(1f)) {
            Text(voiceDisplayName(voice.role.name), color = GlassPalette.Ink, fontSize = WhaleType.Headline, fontWeight = FontWeight(700), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("已加入我的音色", color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
            ImportCard.facts(voice.role)?.let { Text(it, color = GlassPalette.Ink2, fontSize = WhaleType.Caption, style = WhaleType.Tabular) }
        }
    }
}

/** 没新装上的各有几个，点开看是哪几个、为什么。 */
@Composable
private fun Others(card: ImportCard) {
    val others = card.others ?: return
    val misses = card.done.tally.misses
    var open by rememberSaveable { mutableStateOf(false) }
    if (misses.isEmpty()) return Text(others, color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
    WhaleGroup {
        WhaleRow(others, onClick = { open = !open }, onClickLabel = if (open) "收起" else "看是哪几个", expanded = open, last = !open)
        if (open) misses.forEachIndexed { i, miss -> WhaleRow(miss.name, note = miss.why.ifEmpty { null }, last = i == misses.lastIndex) }
    }
}

/** 写什么都在 [ImportDetails]；一行都没有时整个不出现。 */
@Composable
private fun Details(voice: ImportCard.Voice, done: ImportDone) {
    var open by rememberSaveable { mutableStateOf(false) }
    val passport = voice.role.passport
    // 有体检记录的，点开了才去翻文件；没有的先看缺不缺文件，才知道有没有东西可写。
    val look = open || passport == null
    val checked by produceState<ImportDetails.Checked?>(null, voice.role.dir, look) {
        value = null
        if (look) value = withContext(Dispatchers.IO) { runCatching { ImportDetails.check(voice.role.dir, DecoderNative.ready) }.getOrNull() }
    }
    val rows = remember(voice, done, checked) { ImportDetails.rows(voice, done, checked) }
    if (rows.isEmpty()) return
    WhaleGroup(footer = if (open) passport?.verdict() else null) {
        WhaleRow("查看详情", onClick = { open = !open }, onClickLabel = if (open) "收起" else "展开", expanded = open, last = !open)
        if (open) rows.forEachIndexed { i, row -> WhaleRow(row.label, value = row.value, note = row.note, last = i == rows.lastIndex) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Hints(vm: RvcViewModel, card: ImportCard, voice: ImportCard.Voice, onTry: (String) -> Unit) {
    val meta by vm.roleMeta.collectAsStateWithLifecycle()
    val tags = meta[voice.role.modelId]?.tags.orEmpty()
    val words = remember(voice, tags, card.done.about) { ImportHints.words(voiceDisplayName(voice.role.name), tags.toList(), card.done.about) }
    if (words.isEmpty()) return
    Text("试试这些搜索词", color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(WhaleDialogPolicy.TIGHT_GAP_DP.dp)) {
        for (word in words) ModelActionPill(word) { onTry(word) }
    }
}

/** 一次装了很多个时，先列这么几个。 */
private const val FEW = 5
