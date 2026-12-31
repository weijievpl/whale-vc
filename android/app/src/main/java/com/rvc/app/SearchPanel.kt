/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import top.yukonga.miuix.kmp.basic.Text

/**
 * 社区搜索框下面那一块：认出来的条件（点一下去掉）、筛选、联想和搜过的词。
 * 这里点什么都只在手机里算；只有联想那一行的主体、「按原词搜索」和「只按条件搜」会真的去搜。
 */
@Composable
internal fun SearchHelp(view: SearchView, desk: SearchDesk, sent: Boolean) {
    val intent = view.intent
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!view.chip) WishRow(view, desk, sent)
        if (view.panel) WishPanel(view, desk)
        if (!view.chip) Remarks(intent, desk, open = view.open)
        if (view.open && !view.composing && view.rows.isNotEmpty()) Suggestions(view.rows, desk)
        if (view.open && view.settled && view.text.isNotBlank() && view.rows.isEmpty() && !intent.real && !intent.tooLong) SideNote("点搜索才会上网查。")
        if (view.before.isNotEmpty()) Past(view.past, desk)
        if (view.open && view.text.isBlank() && !view.past.on) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("现在不记搜过的词", Modifier.weight(1f), color = GlassPalette.Ink3, fontSize = WhaleType.Micro)
                WishPill("重新记录", active = false, action = "以后搜过的词存在这台手机里") { desk.record(true) }
            }
        }
    }
}

/** 「已为你按 通用对话 × 御姐 × 温柔 × 筛选」那一行，横着滑。 */
@Composable
private fun WishRow(view: SearchView, desk: SearchDesk, sent: Boolean) {
    val intent = view.intent
    Row(
        Modifier.fillMaxWidth().holdsSwipe().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        if (intent.wishes.isNotEmpty()) Text(SearchText.lead(sent), color = GlassPalette.Ink3, fontSize = WhaleType.Micro, maxLines = 1)
        for (wish in intent.wishes) key(wish.field, wish.value) {
            WishPill(wish.label, active = true, glyph = WhaleGlyph.CLOSE, action = "去掉「${wish.label}」这个条件") { desk.drop(wish) }
        }
        WishPill("筛选", active = view.panel, glyph = if (view.panel) WhaleGlyph.COLLAPSE else WhaleGlyph.EXPAND, action = if (view.panel) "收起筛选" else "自己挑用途、声线和风格", onClick = desk::togglePanel)
        if (!view.edits.none) WishPill("恢复自动", active = false, action = "恢复自动认出来的条件", onClick = desk::restore)
    }
}

@Composable
private fun WishPanel(view: SearchView, desk: SearchDesk) {
    Column(verticalArrangement = Arrangement.spacedBy(WhaleDialogPolicy.TIGHT_GAP_DP.dp)) {
        SearchText.because(view.intent)?.let { SideNote(it) }
        for ((field, values) in SearchText.ROWS) key(field) {
            val on = view.intent.wanted(field)
            Row(
                Modifier.fillMaxWidth().holdsSwipe().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(field.label, color = GlassPalette.Ink3, fontSize = WhaleType.Micro, maxLines = 1)
                for (value in values) WishPill(value, active = value in on, action = if (value in on) "去掉$value" else "加上$value") { desk.toggle(field, value) }
            }
        }
    }
}

/** 没认出来的、对不上的、写得太长的、说到真人的：一样样说清，能一步解决的给一颗按钮。 */
@Composable
private fun Remarks(intent: SearchIntent, desk: SearchDesk, open: Boolean) {
    if (intent.real) {
        SideNote(SearchText.REAL, warn = true)
        if (intent.wishes.isNotEmpty() && open) WishPill("去掉名字，只按条件搜", active = false) { desk.search(nameless = true) }
        return
    }
    if (intent.tooLong) return SideNote(SearchText.stop(intent, raw = true).orEmpty(), warn = true)
    for ((field, values) in intent.clash) key(field) {
        Row(
            Modifier.fillMaxWidth().holdsSwipe().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("要哪一个", color = GlassPalette.onPage(GlassPalette.WarnInk), fontSize = WhaleType.Micro, maxLines = 1)
            for (value in values) WishPill(value, active = false, action = "只要$value") { desk.settle(field, value) }
        }
    }
    if (intent.over.isNotEmpty()) SideNote("风格最多用 ${SearchReader.MOST_STYLES} 个，${intent.over.joinToString("、")}没有用上。")
    SearchText.unused(intent)?.let { unused ->
        SideNote(unused)
        if (open) WishPill("按原词搜索", active = false, action = "不拆条件，照原话搜索") { desk.search(raw = true) }
    }
}

@Composable
private fun Suggestions(rows: List<Suggestion>, desk: SearchDesk) {
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite; contentDescription = SearchText.found(rows.size) }) {
        for (row in rows) key(row.key) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).heightIn(min = ModelLibraryGeometry.FILTER_BUTTON_HEIGHT_DP.dp).clip(WhaleRadius.Small)
                        .clickable(role = Role.Button, onClickLabel = "搜索${row.title}") { desk.choose(row) },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    WhaleGlyphIcon(glyphOf(row.kind), tint = GlassPalette.Ink3, size = 16.dp)
                    BasicText(
                        buildAnnotatedString {
                            val mark = row.mark
                            if (mark == null) append(row.title) else {
                                append(row.title.substring(0, mark.first))
                                withStyle(SpanStyle(fontWeight = FontWeight(700))) { append(row.title.substring(mark.first, mark.last + 1)) }
                                append(row.title.substring(mark.last + 1))
                            }
                        },
                        Modifier.weight(1f, fill = false), style = TextStyle(color = GlassPalette.Ink, fontSize = WhaleType.Callout), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(listOfNotNull(row.why, row.note).joinToString(" · "), color = GlassPalette.Ink3, fontSize = WhaleType.Micro, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (row.kind != Suggestion.Kind.RAW) IconKey(WhaleGlyph.FILL_IN, "把${row.title}填进搜索框") { desk.fill(row) }
            }
        }
    }
}

/** 搜过的词：点一下再搜，右边的叉删掉这一条。 */
@Composable
private fun Past(past: SearchHistory.Kept, desk: SearchDesk) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("搜过的，只存在这台手机里", Modifier.weight(1f), color = GlassPalette.Ink3, fontSize = WhaleType.Micro)
            WishPill("清空", active = false, action = "清空搜过的词", onClick = desk::forgetAll)
            WishPill("不再记录", active = false, action = "清空，以后也不记") { desk.record(false) }
        }
        for (entry in past.entries) key(entry.words) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).heightIn(min = ModelLibraryGeometry.FILTER_BUTTON_HEIGHT_DP.dp).clip(WhaleRadius.Small)
                        .clickable(role = Role.Button, onClickLabel = "搜索${entry.words}") { desk.choose(Suggestion(Suggestion.Kind.HISTORY, entry.words, entry.words)) },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    WhaleGlyphIcon(WhaleGlyph.CLOCK, tint = GlassPalette.Ink3, size = 16.dp)
                    Text(entry.words, color = GlassPalette.Ink, fontSize = WhaleType.Callout, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconKey(WhaleGlyph.CLOSE, "删掉${entry.words}") { desk.forget(entry) }
            }
        }
    }
}

private fun glyphOf(kind: Suggestion.Kind): WhaleGlyph = when (kind) {
    Suggestion.Kind.PERSON -> WhaleGlyph.PERSON
    Suggestion.Kind.TITLE -> WhaleGlyph.BOOK
    Suggestion.Kind.VOICE -> WhaleGlyph.WAVE
    Suggestion.Kind.HISTORY -> WhaleGlyph.CLOCK
    Suggestion.Kind.RAW -> WhaleGlyph.SEARCH
}

@Composable
internal fun SideNote(text: String, warn: Boolean = false) {
    Text(text, color = if (warn) GlassPalette.onPage(GlassPalette.WarnInk) else GlassPalette.groupFooterInk(), fontSize = WhaleType.Micro)
}

/** 只有一个图标的小按钮：和搜索框一样高，热区由 Compose 补到 48dp。 */
@Composable
internal fun IconKey(glyph: WhaleGlyph, says: String, onClick: () -> Unit) {
    Box(
        Modifier.size(ModelLibraryGeometry.TOUCH_TARGET_DP.dp, ModelLibraryGeometry.FILTER_BUTTON_HEIGHT_DP.dp).clip(WhaleRadius.Small).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = says },
        contentAlignment = Alignment.Center,
    ) {
        WhaleGlyphIcon(glyph, tint = GlassPalette.Ink3, size = 16.dp)
    }
}

/** 一颗胶囊：看得见的约 32dp，排版占 40dp，热区补足到 48dp，和 [ChoiceChips] 里的同一个样子。[action] 是读屏念的「点一下会怎样」。 */
@Composable
internal fun WishPill(label: String, active: Boolean, glyph: WhaleGlyph? = null, action: String? = null, onClick: () -> Unit) {
    val press = remember { MutableInteractionSource() }
    val shape = GlassPalette.PillShape
    val ink = if (active) GlassPalette.filterChipSelectedInk() else GlassPalette.Ink2
    Box(
        Modifier.heightIn(min = WhaleDialogPolicy.SLOT_DP.dp)
            .clickable(interactionSource = press, indication = null, role = Role.Button, onClickLabel = action, onClick = onClick)
            .semantics { selected = active },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.pressMark(press, shape)
                .background(if (active) GlassPalette.filterChipSelectedBg() else GlassPalette.filterChipBg())
                .border(1.dp, if (active) GlassPalette.filterChipSelectedRim() else GlassPalette.filterChipRim(), shape)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(label, color = ink, fontSize = WhaleType.Caption, fontWeight = FontWeight(if (active) 700 else 500), maxLines = 1)
            if (glyph != null) WhaleGlyphIcon(glyph, tint = ink, size = 12.dp)
        }
    }
}
