/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

/**
 * 一个社区仓库的抽屉，占满大半屏：上面固定搜索和文件夹胶囊，中间一条条音色，底下浮着「下载并导入」。
 * 自己读状态：在里面打字、挑选，后面的整页不跟着重组。
 */
@Composable
internal fun RepoSheet(vm: RvcViewModel, onImport: (ImportOrder) -> Unit) {
    val repos = vm.repos
    val view = repos.view.collectAsStateWithLifecycle().value ?: return
    val plaza by vm.plaza.view.collectAsStateWithLifecycle()
    val card = view.card
    val context = LocalContext.current
    val title = remember(card) { VoiceTitles(card).ofRepo().text }
    DisposableEffect(Unit) { onDispose { SamplePlayer.stop() } }
    WhaleSheet(
        title = title,
        subtitle = CommunityCardText.origin(card),
        subtitleLines = 1,
        onDismiss = repos::close,
        doneLabel = "返回",
        grouped = true,
        actions = {
            StarKey(plaza.isStarred(card), title) { vm.plaza.star(card) }
            ModelActionPill("原页", onClick = { if (!RepoLinks.openPage(context, card)) vm.postNotice("没找到浏览器，打不开原页") })
        },
    ) {
        val voices = view.voices
        if (voices.all.size >= RepoVoices.MANY) ModelSearchField(view.typed, repos::type, "搜索角色、作品或文件名")
        if (view.at.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(view.at.replace("/", " › "), Modifier.weight(1f), color = GlassPalette.Ink2, fontSize = WhaleType.Caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.width(8.dp))
                ModelActionPill("回上一层", onClick = repos::up)
            }
        }
        // 一次列不全的，胶囊是一扇扇门，点了才去问里面有什么；列全了的，胶囊只管筛选。
        if (view.doors.isNotEmpty()) {
            key(view.at) {
                ChoiceChips(view.doors.map { "${VoiceTitles.folder(it.substringAfterLast('/'))} ›" }, selected = -1, onClickLabel = { "进到文件夹" }) { repos.enter(view.doors[it]) }
            }
        } else if (voices.folders.isNotEmpty()) {
            ChoiceChips(
                listOf("全部 ${voices.all.size}") + voices.folders.map { "${it.label} ${it.count}" },
                voices.folders.indexOf(view.folder) + 1,
                onClickLabel = { "只看$it" },
            ) { repos.light(voices.folders.getOrNull(it - 1)) }
        }
        val sifted = view.sifted
        val shown = sifted?.voices ?: remember(voices, view.folder, view.typed) { voices.shown(view.folder, view.typed) }
        val list = key(card.key, view.at) { rememberLazyListState() }
        DisposableEffect(list) { onDispose { repos.scrolled(card, view.at, list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset) } }
        LaunchedEffect(view.spot) {
            view.spot?.let { (index, offset) ->
                list.scrollToItem(index, offset)
                repos.arrived()
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(
                Modifier.fillMaxSize(),
                state = list,
                // 最后一条也能从浮着的按钮上面完整露出来。
                contentPadding = PaddingValues(bottom = (ModelLibraryGeometry.MINI_BAR_HEIGHT_DP + BusHomeGeometry.CARD_PADDING_DP).dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "about", contentType = "about") { AboutRepo(view) { vm.listen(card) } }
                if (voices.sift != null && sifted != null) item(key = "sift", contentType = "sift") { SiftLines(view.lit, sifted.lines, voices.sift.blank, repos::tap) }
                if (voices.partial) item(key = "partial", contentType = "none") { Text("仅显示已加载文件，不按作品分类。", color = GlassPalette.Ink2, fontSize = WhaleType.Micro) }
                items(shown, key = { it.key }, contentType = { "voice" }) { voice ->
                    val picked = view.picked?.key == voice.key
                    VoiceRow(voice, picked, if (picked) view.index else voice.index, onPick = { repos.pick(voice) }) {
                        PickedVoice(voice, voices, view, repos::useIndex)
                    }
                }
                if (shown.isEmpty() && voices.all.isNotEmpty()) {
                    item(key = "none", contentType = "none") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(if (sifted == null) "没有对得上的，换个词试试。" else "没有对得上的。", color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
                            if (sifted != null) WhaleButton("一键清空", repos::clear)
                        }
                    }
                }
            }
            if (voices.all.isNotEmpty()) ImportBar(view, onImport, Modifier.align(Alignment.BottomCenter))
        }
    }
}

/** 又大又平的仓库上面的三行胶囊，见 [RepoSift]。跟着列表一起滚走，不一直占着半个屏幕。 */
@Composable
private fun SiftLines(lit: RepoSift.Pick, lines: List<RepoSift.Line>, blank: Boolean, onTap: (RepoSift.Row, String?) -> Unit) {
    if (blank) {
        Text("暂无可用分类", color = GlassPalette.Ink2, fontSize = WhaleType.Micro)
        return
    }
    var allWorks by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhaleDialogPolicy.TIGHT_GAP_DP.dp)) {
        for (line in lines) {
            val on = lit.lit[line.row]
            val folded = line.row == RepoSift.Row.WORK && !allWorks && line.chips.size > RepoSift.FEW_WORKS
            // 点亮的那颗排在后面，收起来以后也要看得见。
            val chips = if (folded) line.chips.filterIndexed { i, chip -> i < RepoSift.FEW_WORKS || chip.value == on } else line.chips
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(line.row.label, Modifier.width(36.dp), color = GlassPalette.Ink2, fontSize = WhaleType.Micro)
                ChoiceChips(
                    listOf("全部 ${line.all}") + chips.map { "${it.value} ${it.count}" } + listOfNotNull("更多".takeIf { folded }),
                    selected = chips.indexOfFirst { it.value == on } + 1,
                    onClickLabel = { if (it == "更多") "列出全部作品" else "只看$it" },
                ) { i -> if (i > chips.size) allWorks = true else onTap(line.row, chips.getOrNull(i - 1)?.value) }
            }
        }
    }
}

/** 作者怎么介绍的、多少人下过。这里只说整个仓库的事，某个文件有什么毛病写在它自己那一行。 */
@Composable
private fun AboutRepo(view: RepoView, onListen: () -> Unit) {
    val card = view.card
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("${CommunityCardText.stats(card)} · ${CommunityCardText.updated(card)}", color = GlassPalette.Ink2, fontSize = WhaleType.Micro, style = WhaleType.Tabular)
        val intro = remember(card) { CommunityCardText.intro(card) }
        intro?.let { Text(it, color = GlassPalette.Ink2, fontSize = WhaleType.Callout, maxLines = 3, overflow = TextOverflow.Ellipsis) }
        SampleBar(card, onListen)
        remember(card) { IntroHints.line(card) }?.let { Text(it, color = GlassPalette.Ink2, fontSize = WhaleType.Micro) }
        if (card.needsAccount) Text(CommunityFit.NEEDS_ACCOUNT, color = GlassPalette.WarnInk, fontSize = WhaleType.Micro)
        val said = if (view.loading) "正在读取文件列表…" else view.note
        said?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = if (view.loading) GlassPalette.Ink2 else GlassPalette.WarnInk, fontSize = WhaleType.Micro)
        }
    }
}

/** 一个音色一张卡：是谁、出自哪、什么参数、多大；原来的文件名写在最下面。选中后在 [more] 里展开细节。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceRow(voice: RepoVoice, picked: Boolean, index: ModelHubNetwork.ModelScopeFile?, onPick: () -> Unit, more: @Composable () -> Unit) {
    val shape = WhaleRadius.Medium
    Column(
        Modifier.fillMaxWidth().clip(shape).background(GlassPalette.libraryCardBrush(picked))
            .border(1.dp, GlassPalette.libraryCardRimBrush(picked), shape),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
                .clickable(role = Role.Checkbox, onClickLabel = if (picked) "取消选择" else "选择", onClick = onPick)
                .semantics { stateDescription = if (picked) "已选" else "未选" }
                .padding(10.dp),
        ) {
            VoiceSeal(voice.title.text, remember(voice) { VoiceBadgePolicy.workOf(voice.title) }, side = 32.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(voice.title.text, color = GlassPalette.Ink, fontSize = WhaleType.Body, fontWeight = FontWeight(700), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (voice.title.tags.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        voice.title.tags.forEach { HueTag(it.text, it.hue) }
                    }
                }
                Row {
                    Text(voice.size(index), color = GlassPalette.Ink2, fontSize = WhaleType.Micro, style = WhaleType.Tabular, maxLines = 1)
                    Spacer(Modifier.width(8.dp))
                    // 同名的靠它分清；没选中时只留一行，省掉前面的文件夹。
                    Text(
                        voice.key, Modifier.weight(1f), color = GlassPalette.Ink3, fontSize = WhaleType.Micro,
                        maxLines = if (picked) 6 else 1, overflow = if (picked) TextOverflow.Ellipsis else TextOverflow.StartEllipsis,
                    )
                }
                voice.warning(picked)?.let { AlertLine(it.note, if (it.blocks) "不能下载" else "留意") }
            }
            Spacer(Modifier.width(10.dp))
            PickMark(picked, Modifier.padding(top = 2.dp))
        }
        if (picked) more()
    }
}

/** 图标加一句话。[says] 是读屏念的图标：不能只靠颜色。 */
@Composable
private fun AlertLine(text: String, says: String, maxLines: Int = Int.MAX_VALUE) {
    Row(Modifier.semantics(mergeDescendants = true) { }, verticalAlignment = Alignment.CenterVertically) {
        WhaleGlyphIcon(WhaleGlyph.ALERT, tint = GlassPalette.WarnInk, size = 12.dp, contentDescription = says)
        Spacer(Modifier.width(4.dp))
        Text(text, color = GlassPalette.WarnInk, fontSize = WhaleType.Micro, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun PickMark(on: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier.size(18.dp).clip(CircleShape).border(1.4.dp, if (on) GlassPalette.Primary else GlassPalette.Ink3, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (on) WhaleGlyphIcon(WhaleGlyph.CHECK, tint = GlassPalette.Primary, size = 12.dp)
    }
}

/** 选中的那张卡展开后：用哪个索引。 */
@Composable
private fun PickedVoice(voice: RepoVoice, voices: RepoVoices, view: RepoView, onIndex: (ModelHubNetwork.ModelScopeFile?) -> Unit) {
    val index = view.index
    var choosing by remember { mutableStateOf(false) }
    if (voice.main.metadata.kind != ModelScopeCatalog.FileKind.PTH || (voices.indexes.isEmpty() && !view.indexGone)) return
    Column(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 8.dp)) {
        Text(
            index?.let { "索引 ${it.metadata.path}" } ?: if (view.indexGone) RepoBrowser.INDEX_GONE else "没配索引，不影响使用。",
            color = if (view.indexGone) GlassPalette.WarnInk else GlassPalette.Ink2, fontSize = WhaleType.Micro, maxLines = 3, overflow = TextOverflow.Ellipsis,
        )
        ModelActionPill(if (choosing) "收起" else if (index == null) "自己选索引" else "换索引", onClick = { choosing = !choosing })
        if (choosing) IndexChoices(voice, voices, index, none = index == null && !view.indexGone, onIndex)
    }
}

/** 放在一起的、名字像的排在前面，一次先列几个。[none] 是现在不用索引。 */
@Composable
private fun IndexChoices(voice: RepoVoice, voices: RepoVoices, index: ModelHubNetwork.ModelScopeFile?, none: Boolean, onIndex: (ModelHubNetwork.ModelScopeFile?) -> Unit) {
    val ranked by produceState(emptyList<ModelHubNetwork.ModelScopeFile>(), voice, voices) { value = withContext(Dispatchers.Default) { voices.indexesFor(voice) } }
    var room by remember { mutableIntStateOf(FEW) }
    IndexChoice("不用索引", none) { onIndex(null) }
    ranked.take(room).forEach { file ->
        IndexChoice(file.metadata.path, index?.metadata?.path == file.metadata.path) { onIndex(file) }
    }
    if (ranked.size > room) ModelActionPill("再多看几个", onClick = { room += MORE })
}

@Composable
private fun IndexChoice(text: String, on: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp).clip(WhaleRadius.Small)
            .clickable(role = Role.RadioButton, onClickLabel = "用这个", onClick = onClick)
            .semantics { stateDescription = if (on) "已选" else "未选" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PickMark(on)
        Spacer(Modifier.width(10.dp))
        Text(text, Modifier.weight(1f), color = GlassPalette.Ink2, fontSize = WhaleType.Micro, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** 浮在列表上面的一条：选了谁、多大、要留意什么，右边就是「下载并导入」；不能下的写明为什么，按钮是灰的。 */
@Composable
private fun ImportBar(view: RepoView, onImport: (ImportOrder) -> Unit, modifier: Modifier) {
    val shape = WhaleRadius.Large
    val picked = view.picked
    Row(
        modifier.fillMaxWidth().heightIn(min = ModelLibraryGeometry.MINI_BAR_HEIGHT_DP.dp)
            .materialShadow(12.dp, shape, GlassPalette.miniBarShadow())
            .clip(shape)
            .background(GlassPalette.miniBarBg())
            .materialEdge(shape, rim = 1.dp)
            .border(1.dp, GlassPalette.miniBarRim(), shape)
            .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(picked?.title?.text ?: "还没有选音色", color = GlassPalette.Ink, fontSize = WhaleType.Body, fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
            val refusal = view.refusal
            if (refusal == null) {
                Text(picked?.size(view.index) ?: "在上面点一个", color = GlassPalette.Ink2, fontSize = WhaleType.Micro, style = WhaleType.Tabular, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            (refusal ?: picked?.warning(picked = true)?.note)?.let { AlertLine(it, if (refusal != null) "不能下载" else "留意", maxLines = 3) }
        }
        Spacer(Modifier.width(8.dp))
        WhaleButton("下载并导入", { view.order?.let(onImport) }, style = WhaleButtonStyle.PRIMARY, enabled = view.order != null)
    }
}

/** 手动选索引时先列几个、一次再加几个。 */
private const val FEW = 5
private const val MORE = 10
