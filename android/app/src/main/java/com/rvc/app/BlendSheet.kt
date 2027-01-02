/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.pthimport.BlendRecipe
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.rememberWhaleHaptics
import kotlin.math.hypot
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text

/** 调色盘的文案。 */
internal object BlendCopy {
    const val TITLE = "音色调色盘"
    const val ENTRY = "把几个音色按比例调成一个新的"
    const val PICK = "选 ${BlendRecipe.LEAST} 到 ${BlendRecipe.MOST} 个音色。采样率、版本、有没有音高都一样的才调得到一起，原来的音色不会改动。"
    const val HOW = "拖动亮点：离谁近，谁就占得多；停在中间大家一样多。"
    const val MIXED = "几个音色是各自训练的，调出来像谁、好不好听，要听了才知道。"
}

/** 盘的尺寸：彩色的盘半径 96，头像排在外面一圈。 */
private object WheelSize {
    const val BOX = 280
    const val DISC = 96
    const val RING = 120
    const val FACE = 40
    const val KNOB = 56
    /** 手指落在盘外多远还算按在盘上；再往外留给页面滚动。 */
    const val REACH = 1.2f
    const val PIXELS = 96
}

/** T-239：音色调色盘。先选音色，再在盘上调比例；调好的是一个普通的音色，出现在「我的音色」里。 */
@Composable
internal fun BlendSheet(vm: RvcViewModel, onDismiss: () -> Unit) {
    val roles by vm.roles.collectAsStateWithLifecycle()
    val picks = vm.blendPicks.collectAsStateWithLifecycle()
    val run by vm.blendRun.collectAsStateWithLifecycle()
    var mixing by rememberSaveable { mutableStateOf(false) }
    val ids by remember { derivedStateOf { picks.value.ids } }
    LaunchedEffect(roles) { if (roles.isNotEmpty()) vm.blendPicks.value = vm.blendPicks.value.keep(roles.mapTo(HashSet()) { it.modelId }) }
    LaunchedEffect(run.made) { if (run.made) onDismiss() }
    val ready = ids.size >= BlendRecipe.LEAST
    val page = mixing && ready
    WhaleSheet(
        BlendCopy.TITLE, onDismiss, doneLabel = "关闭", scrollable = true, page = page,
        actions = {
            if (page) WhaleButton("换音色", { mixing = false }, tier = WhaleButtonTier.SMALL, enabled = !run.running)
            else WhaleButton("调比例", { mixing = true }, tier = WhaleButtonTier.SMALL, style = WhaleButtonStyle.PRIMARY, enabled = ready)
        },
    ) {
        if (page) Mixing(vm, ids.mapNotNull { id -> roles.firstOrNull { it.modelId == id } }, { picks.value }, run)
        else Picking(vm, roles, ids)
    }
}

@Composable
private fun Picking(vm: RvcViewModel, roles: List<RoleInfo>, ids: List<String>) {
    val issues by vm.roleIssues.collectAsStateWithLifecycle()
    val revision by vm.avatarRevision.collectAsStateWithLifecycle()
    val groups = remember(roles, issues, ids) { BlendShelf.groups(roles, issues.keys, BlendPicks(ids, ids.map { 1.0 / ids.size })) }
    Text(BlendCopy.PICK, color = GlassPalette.Ink2, fontSize = WhaleType.Callout)
    for (group in groups) key(group.title) {
        var all by rememberSaveable { mutableStateOf(false) }
        // 选着的不能收起来，不然去不掉。
        val shown = if (all) group.items else group.items.filterIndexed { i, it -> i < FEW || it.picked }
        WhaleGroup(header = group.title) {
            shown.forEachIndexed { i, item ->
                PickRow(item, ids.indexOf(item.role.modelId), revision, last = i == shown.lastIndex && shown.size == group.items.size) {
                    vm.blendPicks.value = vm.blendPicks.value.toggle(item.role.modelId)
                }
            }
            if (shown.size < group.items.size) WhaleRow("还有 ${group.items.size - shown.size} 个", onClick = { all = true }, onClickLabel = "全部列出来", last = true)
        }
    }
}

@Composable
private fun PickRow(item: BlendShelf.Item, slot: Int, revision: Long, last: Boolean, onToggle: () -> Unit) {
    val haptics = rememberWhaleHaptics()
    val enabled = item.reason == null
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
                .toggleable(item.picked, enabled = enabled, role = Role.Checkbox) { on ->
                    haptics.toggled(on)
                    onToggle()
                }
                .padding(horizontal = WhaleGroupPolicy.ROW_PADDING_H_DP.dp, vertical = WhaleGroupPolicy.ROW_PADDING_V_DP.dp)
                .alpha(if (enabled) 1f else .5f),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            RoleAvatarView(item.role.name, item.role.dir, size = 36.dp, corner = 10.dp, revision = revision)
            Column(Modifier.weight(1f)) {
                Text(voiceDisplayName(item.role.name), color = GlassPalette.Ink, fontSize = WhaleType.Body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                item.reason?.let { Text(it, color = GlassPalette.Ink2, fontSize = WhaleType.Caption) }
            }
            Box(
                Modifier.size(20.dp).clip(CircleShape).background(if (slot >= 0) GlassPalette.blendHue(slot) else GlassPalette.neutralFill()),
                contentAlignment = Alignment.Center,
            ) { if (slot >= 0) WhaleGlyphIcon(WhaleGlyph.CHECK, tint = GlassPalette.sliderThumb(), size = 14.dp) }
        }
        if (!last) WhaleRowDivider()
    }
}

@Composable
private fun Mixing(vm: RvcViewModel, roles: List<RoleInfo>, picks: () -> BlendPicks, run: BlendRun) {
    if (roles.size < BlendRecipe.LEAST) return
    val revision by vm.avatarRevision.collectAsStateWithLifecycle()
    val haptics = rememberWhaleHaptics()
    Wheel(roles, revision, picks, enabled = !run.running) { x, y ->
        val old = vm.blendPicks.value
        val new = old.drag(x, y)
        vm.blendPicks.value = new
        BlendPicks.felt(old, new)?.let(haptics::perform)
    }
    Shares(vm, roles, picks, enabled = !run.running)
    Finish(vm, roles, run)
}

/** 彩色的盘、外面一圈头像、可以拖的亮点。亮点只在绘制阶段读位置，拖的时候盘和头像都不重组。 */
@Composable
private fun Wheel(roles: List<RoleInfo>, revision: Long, picks: () -> BlendPicks, enabled: Boolean, onDrag: (Float, Float) -> Unit) {
    val count = roles.size
    val hues = List(count) { GlassPalette.blendHue(it) }
    val disc = remember(hues) {
        val side = WheelSize.PIXELS
        Bitmap.createBitmap(BlendCover.pixels(side, List(count) { 1.0 / count }, hues.map { it.toArgb() }), side, side, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    val rim = remember(count) { BlendWheel.rim(count) }
    val move by rememberUpdatedState(onDrag)
    Text(BlendCopy.HOW, Modifier.fillMaxWidth(), color = GlassPalette.Ink2, fontSize = WhaleType.Caption, textAlign = TextAlign.Center)
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(WheelSize.BOX.dp)
                .clearAndSetSemantics { contentDescription = "调色盘，也可以用下面的滑杆调" }
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    val reach = WheelSize.DISC.dp.toPx()
                    fun x(at: Offset) = (at.x - size.width / 2f) / reach
                    fun y(at: Offset) = (at.y - size.height / 2f) / reach
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        if (hypot(x(down.position), y(down.position)) > WheelSize.REACH) return@awaitEachGesture
                        down.consume()
                        move(x(down.position), y(down.position))
                        drag(down.id) { change ->
                            change.consume()
                            move(x(change.position), y(change.position))
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Image(disc, null, Modifier.size((WheelSize.DISC * 2).dp).clip(CircleShape), contentScale = ContentScale.FillBounds)
            roles.forEachIndexed { i, role ->
                Box(Modifier.offset((rim[i].x * WheelSize.RING).dp, (rim[i].y * WheelSize.RING).dp).border(2.dp, hues[i], CircleShape).padding(2.dp)) {
                    RoleAvatarView(role.name, role.dir, size = (WheelSize.FACE - 4).dp, corner = (WheelSize.FACE / 2).dp, revision = revision)
                }
            }
            Knob(picks, hues)
        }
    }
}

@Composable
private fun Knob(picks: () -> BlendPicks, hues: List<Color>) {
    val light = GlassPalette.sliderThumb()
    val argb = remember(hues) { hues.map { it.toArgb() } }
    val tint = remember(hues) { derivedStateOf { picks().shares.let { if (it.size == argb.size) Color(BlendCover.mixed(it, argb)) else light } } }
    Box(
        Modifier.size(WheelSize.KNOB.dp)
            .graphicsLayer {
                val at = picks().at
                translationX = at.x * WheelSize.DISC.dp.toPx()
                translationY = at.y * WheelSize.DISC.dp.toPx()
            }
            .drawWithCache {
                val glow = Brush.radialGradient(0.35f to light.copy(alpha = .75f), 1f to light.copy(alpha = 0f))
                val outer = 13.dp.toPx()
                val inner = 10.dp.toPx()
                onDrawBehind {
                    drawCircle(glow)
                    drawCircle(light, outer)
                    drawCircle(tint.value, inner)
                }
            },
    )
}

/** 一个音色一根滑杆。盘上调不出来的比例，在这里调。 */
@Composable
private fun Shares(vm: RvcViewModel, roles: List<RoleInfo>, picks: () -> BlendPicks, enabled: Boolean) {
    val now = picks()
    if (now.shares.size != roles.size) return
    val percents = BlendRecipe.percents(now.shares)
    val most = 100f - (roles.size - 1)
    WhaleGroup(header = "各占多少") {
        roles.forEachIndexed { i, role ->
            key(role.modelId) {
                val name = voiceDisplayName(role.name)
                WhaleGroupBlock(last = i == roles.lastIndex) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(GlassPalette.blendHue(i)))
                        Text(name, Modifier.weight(1f), color = GlassPalette.Ink, fontSize = WhaleType.Body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${percents[i]}%", color = GlassPalette.Ink, fontSize = WhaleType.Body, style = WhaleType.Tabular)
                    }
                    WhaleSlider(
                        name, (now.shares[i] * 100).toFloat().coerceIn(1f, most), "${percents[i]}%", 1f..most,
                        { vm.blendPicks.value = vm.blendPicks.value.set(i, it / 100.0) }, step = 1f, enabled = enabled,
                    )
                }
            }
        }
    }
}

/** 起名字、开始、看进度、取消。 */
@Composable
private fun Finish(vm: RvcViewModel, roles: List<RoleInfo>, run: BlendRun) {
    val live by vm.halActive.collectAsStateWithLifecycle()
    val busy by vm.downloading.collectAsStateWithLifecycle()
    var typed by rememberSaveable { mutableStateOf("") }
    var index by rememberSaveable { mutableStateOf(true) }
    val hint = remember(roles) { BlendPicks.suggest(roles.map { voiceDisplayName(it.name) }) }
    val indexed = remember(roles) { roles.any { (it.passport?.indexVectors ?: 0) > 0 } }
    WhaleGroup(header = "新音色的名字", footer = BlendCopy.MIXED) {
        WhaleGroupBlock(last = !indexed) {
            Box(contentAlignment = Alignment.CenterStart) {
                BasicTextField(
                    value = typed, onValueChange = { typed = BlendPicks.cut(it.replace("\n", "")) }, enabled = !run.running, singleLine = true,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(GlassPalette.wellRadius().dp)).background(GlassPalette.SurfaceAlt)
                        .padding(horizontal = 10.dp, vertical = 14.dp).semantics { contentDescription = "新音色的名字，不写就叫$hint" },
                    textStyle = TextStyle(color = GlassPalette.Ink, fontSize = WhaleType.Body), cursorBrush = SolidColor(GlassPalette.Primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                )
                if (typed.isEmpty()) Text(hint, Modifier.padding(horizontal = 10.dp).clearAndSetSemantics { }, color = GlassPalette.Ink2, fontSize = WhaleType.Body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (indexed) WhaleSwitchRow("索引也合起来", index, { index = it }, note = "按比例从各自的索引里取，咬字更像原来的声音", enabled = !run.running, last = true)
    }
    if (run.running) {
        BlendProgress(vm)
        WhaleButton("取消", vm::cancelPthImport, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE, onClickLabel = "取消调色")
        return
    }
    run.why?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = GlassPalette.DangerInk, fontSize = WhaleType.Caption) }
    val wait = if (live) "正在变声，停了才能调" else if (busy) "正在下载或导入，等它完成才能调" else null
    wait?.let { Text(it, color = GlassPalette.Ink2, fontSize = WhaleType.Caption) }
    WhaleButton(
        "调出新音色", { vm.blendPicked(typed.trim().ifEmpty { hint }, indexed && index) }, Modifier.fillMaxWidth(),
        tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.PRIMARY, enabled = wait == null,
    )
}

/** 进度单独一块：百分比在走时只重组这里。 */
@Composable
private fun BlendProgress(vm: RvcViewModel) {
    val percent by vm.downloadProgress.collectAsStateWithLifecycle()
    val step by vm.downloadState.collectAsStateWithLifecycle()
    LinearProgressIndicator(progress = percent / 100f, modifier = Modifier.fillMaxWidth())
    Text(step ?: "正在准备…", fontSize = WhaleType.Caption, color = GlassPalette.Ink2, style = WhaleType.Tabular, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

private const val FEW = 6
