/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.audio.RecipeLook
import com.rvc.app.audio.RecipeRow
import top.yukonga.miuix.kmp.basic.Text

/** 「分享调音 / 粘贴配方」两行，机架页用。刚用上配方的 5 秒里多一行撤销。 */
@Composable
internal fun RecipeCard(vm: RvcViewModel) {
    val look by vm.recipes.look.collectAsStateWithLifecycle()
    WhaleGroup {
        look.undo?.let { WhaleRow(it.text, note = "5 秒内可以撤销", value = "撤销", onClick = vm.recipes::undo) }
        WhaleRow("分享调音", note = "把这一套变成一小串字，不含声纹、音色和你的名字", onClick = vm.recipes::share)
        WhaleRow("粘贴配方", note = "先看对照，点头了才换", onClick = vm.recipes::paste, last = true)
    }
}

/** 同样两个入口，标定卡里用。 */
@Composable
internal fun RecipeButtons(vm: RvcViewModel, enabled: Boolean) {
    val look by vm.recipes.look.collectAsStateWithLifecycle()
    look.undo?.let {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(it.text, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
            WhaleButton("撤销", onClick = vm.recipes::undo, tier = WhaleButtonTier.SMALL, style = WhaleButtonStyle.TONAL)
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WhaleButton("分享调音", onClick = vm.recipes::share, Modifier.weight(1f), enabled = enabled)
        WhaleButton("粘贴配方", onClick = vm.recipes::paste, Modifier.weight(1f), enabled = enabled)
    }
}

/** 配方的弹层：分享、粘贴、对照，三页共用一个。 */
@Composable
internal fun RecipeSheet(vm: RvcViewModel) {
    val look by vm.recipes.look.collectAsStateWithLifecycle()
    val desk = vm.recipes
    if (look.page == RecipeLook.Page.CLOSED) {
        LaunchedEffect(look.said) {
            look.said?.let {
                vm.showNotice(it)
                desk.heard()
            }
        }
        return
    }
    WhaleSheet(
        title = when (look.page) {
            RecipeLook.Page.SHARE -> "分享调音"
            RecipeLook.Page.CHECK -> "看一眼再换"
            else -> "粘贴配方"
        },
        onDismiss = desk::close,
        doneLabel = "取消".takeIf { look.page == RecipeLook.Page.CHECK } ?: "关闭",
        scrollable = true,
        grouped = false,
    ) {
        look.said?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
        }
        when (look.page) {
            RecipeLook.Page.SHARE -> SharePage(look)
            RecipeLook.Page.CHECK -> CheckPage(look, onApply = desk::apply)
            else -> PastePage(onCheck = desk::check)
        }
    }
}

@Composable
private fun SharePage(look: RecipeLook) {
    val code = look.code ?: return
    val context = LocalContext.current
    var copied by remember(code) { mutableStateOf<Boolean?>(null) }
    Text(
        code,
        Modifier.fillMaxWidth().clip(RoundedCornerShape(GlassPalette.wellRadius().dp)).background(GlassPalette.SurfaceAlt).padding(12.dp)
            .semantics { contentDescription = "配方，点下面的复制" },
        fontSize = WhaleType.Body, color = GlassPalette.Ink,
    )
    WhaleButton(
        when (copied) {
            true -> "已复制"
            false -> "没复制成，再点一次"
            null -> "复制"
        },
        onClick = { copied = ReportFiles.copy(context, "鲸变配方", code) },
        Modifier.fillMaxWidth(),
        style = WhaleButtonStyle.PRIMARY,
    )
    Text("只有下面这几样写在里面。声纹、录音、音色名、麦克风那一头的设置都不会带出去。", fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
    for (row in look.rows) WhaleParamLine(row.name, row.wanted)
}

@Composable
private fun PastePage(onCheck: (String) -> Unit) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }
    // 剪贴板只在点了「粘贴」的时候读这一次。
    WhaleButton(
        "从剪贴板粘贴",
        onClick = {
            text = ReportFiles.pasted(context).orEmpty().take(TYPED_MOST)
            onCheck(text)
        },
        Modifier.fillMaxWidth(),
        style = WhaleButtonStyle.PRIMARY,
    )
    Text("也可以自己输入，大小写要一致", fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BasicTextField(
            value = text,
            onValueChange = { text = it.take(TYPED_MOST) },
            modifier = Modifier.weight(1f).heightIn(min = RackGeometry.TOUCH_TARGET_DP.dp).clip(RoundedCornerShape(GlassPalette.wellRadius().dp))
                .background(GlassPalette.SurfaceAlt)
                .padding(12.dp)
                .semantics { contentDescription = "配方" },
            textStyle = TextStyle(color = GlassPalette.Ink, fontSize = WhaleType.Body),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onCheck(text) }),
        )
        WhaleButton("看一看", onClick = { onCheck(text) }, enabled = text.isNotBlank())
    }
}

/** 比最长的配方再宽裕些；多贴进来的由认配方那一步说清楚。 */
private const val TYPED_MOST = 200

@Composable
private fun CheckPage(look: RecipeLook, onApply: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CheckLine("", "现在", "配方", "换上以后", head = true)
        for (row in look.rows) {
            Column(Modifier.clearAndSetSemantics { contentDescription = spoken(row) }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                CheckLine(row.name, row.now, row.wanted, row.next, lit = row.changes)
                for (line in listOfNotNull(row.detail, row.note)) Text(line, fontSize = WhaleType.Micro, color = GlassPalette.Ink2)
            }
        }
        for (note in look.notes) Text(note, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
        WhaleButton(if (look.partial) "只用能用的几项" else "换上这一套", onClick = onApply, Modifier.fillMaxWidth(), style = WhaleButtonStyle.PRIMARY)
    }
}

private fun spoken(row: RecipeRow): String =
    listOfNotNull("${row.name}，现在 ${row.now}，配方 ${row.wanted}，换上以后 ${row.next}", row.detail, row.note).joinToString("。")

@Composable
private fun CheckLine(name: String, now: String, wanted: String, next: String, head: Boolean = false, lit: Boolean = false) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val size = if (head) WhaleType.Micro else WhaleType.Caption
        val quiet = if (head) GlassPalette.Ink3 else GlassPalette.Ink2
        Text(name, Modifier.weight(1.2f), fontSize = size, color = GlassPalette.Ink, maxLines = 2)
        Text(now, Modifier.weight(1f), fontSize = size, color = quiet, style = WhaleType.Tabular, maxLines = 2)
        Text(wanted, Modifier.weight(1f), fontSize = size, color = quiet, style = WhaleType.Tabular, maxLines = 2)
        Text(
            next, Modifier.weight(1f), fontSize = size, color = if (lit) GlassPalette.PrimaryInk else quiet,
            fontWeight = FontWeight(if (lit) WhaleGroupPolicy.WEIGHT_STRONG else WhaleGroupPolicy.WEIGHT_REGULAR), style = WhaleType.Tabular, maxLines = 2,
        )
    }
}
