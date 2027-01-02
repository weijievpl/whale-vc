/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.rvc.app.audio.RecipeLook
import com.rvc.app.rack.AirTouch
import com.rvc.app.rack.CompareDesk
import com.rvc.app.rack.LiveRack
import com.rvc.app.rack.RackCompare
import com.rvc.app.rack.RackHand
import com.rvc.app.rack.RackHeadroom
import com.rvc.app.rack.RackKnob
import com.rvc.app.rack.RackMatch
import com.rvc.app.rack.RackPreset
import com.rvc.app.rack.RackSpot
import com.rvc.app.rack.RackView
import com.rvc.app.rack.typedNumber
import com.rvc.app.ui.design.PressRebound
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleHaptic
import com.rvc.app.ui.design.pressRebound
import com.rvc.app.ui.design.rememberWhaleHaptics
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Text

/** 机架页那几张卡上的话（纯 JVM）。 */
internal object RackWords {
    /** 现在用的是哪一套。 */
    fun nameOf(p: EchidnaRack.Params): String {
        val preset = RackPreset.matching(p) ?: return EchidnaRackPresets.all.firstOrNull { it.id == EchidnaRackPresets.activeId(p) }?.title ?: RackGuidePolicy.CUSTOM_BADGE
        val air = AirTouch.of(p).takeIf { !preset.matches(p) } ?: return preset.title
        return "${preset.title} + ${air.title}"
    }

    fun state(p: EchidnaRack.Params, waiting: Boolean): String {
        if (!p.masterEnabled) return "已关闭，不加任何效果"
        val spare = RackHeadroom.reservedDb(p)
        return listOfNotNull(
            nameOf(p),
            "已自动留出 ${"%.1f".format(java.util.Locale.US, spare)} dB 余量".takeIf { spare >= .05f },
            "等新音色出声就换上".takeIf { waiting },
        ).joinToString(" · ")
    }

    /** 效果链上依次有谁、谁在工作：声音就按这个次序走过去；机架关着时一个都不亮。 */
    fun chain(p: EchidnaRack.Params): List<Pair<String, Boolean>> = listOf(
        "收麦" to (p.gateOn || p.captureHz > 0f), "高通" to (p.postHz > 0f), "均衡" to p.eqOn,
        "去齿音" to p.deesserOn, "压缩" to p.compOn, "混响" to (p.reverbOn && p.reverbWetPercent > 0f),
    ).map { (name, on) -> name to (p.masterEnabled && on) }

    /** 「为此音色记住」下面那句。 */
    fun remembering(v: RackView, name: String): String = when {
        !v.known -> "认不出「$name」的模型，改动只留到关掉应用"
        !v.remember -> "改动只留到关掉应用，以前记着的那份下次还在"
        v.own -> "「$name」有自己的一套，换回来就是它"
        else -> "在这里改了什么，都只记给「$name」"
    }

    fun matching(v: RackView, name: String, tags: Set<String>): String = when {
        v.auto && v.own -> "「$name」已经有自己的一套；还原默认以后才会自动配"
        v.auto -> "按「$name」的标签配了「${RackMatch.pick(tags).title}」"
        else -> "没调过的音色，按标签自动挑一套"
    }
}

/** 最上面那张卡：给谁用、现在是什么状态、总开关、对比和盲听。 */
@Composable
internal fun RackHeadCard(vm: RvcViewModel, name: String?, settled: State<EchidnaRack.Params>, hand: RackHand) {
    val p = settled.value
    // 换了音色就换一个新的：旧音色比到一半的不带过来。
    val desk = remember(hand) { CompareDesk(LiveRack) }
    val look by desk.look.collectAsStateWithLifecycle()
    var waiting by remember { mutableStateOf(false) }
    var slow by remember { mutableStateOf(false) }
    LifecycleResumeEffect(desk) {
        slow = vm.rackFellBack()
        onPauseOrDispose { desk.leave() }
    }
    // T-219：看配方的时候不比了：分享和对照说的都是真正在用的那一套。
    val recipes by vm.recipes.look.collectAsStateWithLifecycle()
    val reading = recipes.page != RecipeLook.Page.CLOSED
    LaunchedEffect(desk, reading) { if (reading) desk.leave() }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(desk, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                desk.watch(polishing = settled.value.masterEnabled, slow = slow)
                waiting = LiveRack.waiting
                delay(WATCH_MS)
            }
        }
    }
    Column(
        Modifier.fillMaxWidth().whaleGroupSurface().padding(RackGeometry.CARD_PADDING_DP.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RackModuleIcon("master", active = p.masterEnabled)
            Spacer(Modifier.width(RackGeometry.MODULE_ICON_GAP_DP.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(name ?: "还没选音色", fontSize = WhaleType.Headline, color = GlassPalette.Ink, fontWeight = FontWeight(700), maxLines = 2)
                Text(RackWords.state(p, waiting), fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
            }
            GlassSwitch(p.masterEnabled) { on -> hand.edit { it.copy(masterEnabled = on) } }
        }
        if (look.blind) BlindRow(desk, look) else CompareRow(desk, look)
        val line = when {
            look.blind -> CompareDesk.matchLine(look.match)
            look.said != null -> look.said
            look.why != null -> look.why
            look.onDry -> "正在听没加工的变声；通话对端也会听到切换"
            else -> "点一下切换，按住临时听；通话对端也会听到切换"
        }.orEmpty()
        Text(line, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
        if (slow) WhaleButton("下次变声再试一次", onClick = {
            vm.retryRackOnPlayback()
            slow = false
        }, style = WhaleButtonStyle.TONAL)
    }
}

@Composable
private fun CompareRow(desk: CompareDesk, look: CompareDesk.Look) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HoldCapsule(if (look.onDry) "没加工的" else "对比", lit = look.onDry, enabled = look.ready, desk = desk, modifier = Modifier.weight(1f))
        GlassSelectableCapsule("盲听", selected = false, onClick = desk::startBlind, modifier = Modifier.weight(1f), enabled = look.ready)
    }
}

/** 盲听：两边只叫 ① ②，选完才揭晓。 */
@Composable
private fun BlindRow(desk: CompareDesk, look: CompareDesk.Look) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (which in 1..2) {
                GlassSelectableCapsule(if (which == 1) "听 ①" else "听 ②", selected = look.hearing == which, onClick = { desk.hear(which) }, modifier = Modifier.weight(1f))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((text, pick) in ANSWERS) WhaleButton(text, onClick = { desk.answer(pick) }, modifier = Modifier.weight(1f), style = WhaleButtonStyle.TONAL)
        }
    }
}

private val ANSWERS = listOf("更喜欢 ①" to RackCompare.Pick.FIRST, "更喜欢 ②" to RackCompare.Pick.SECOND, "听不出" to RackCompare.Pick.SAME)

/** 「对比」：点一下换一边，按住临时听另一边。手指滑走、页面滚起来，就当没按过。 */
@Composable
private fun HoldCapsule(text: String, lit: Boolean, enabled: Boolean, desk: CompareDesk, modifier: Modifier) {
    val haptics = rememberWhaleHaptics()
    Box(
        modifier
            .heightIn(min = WhaleDialogPolicy.SLOT_DP.dp)
            .holdsSwipe()
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "对比"
                stateDescription = if (lit) "正在听没加工的" else "正在听润色过的"
                if (enabled) onClick("换另一边听") {
                    desk.flip()
                    true
                } else disabled()
            }
            .then(
                if (!enabled) Modifier else Modifier.pointerInput(desk) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        desk.press(down.uptimeMillis)
                        var long = false
                        val quick = try {
                            withTimeout(RackCompare.HOLD_MS) { waitForUpOrCancellation() }
                        } catch (_: PointerEventTimeoutCancellationException) {
                            long = true
                            null
                        }
                        val up = if (!long) quick else {
                            haptics.perform(WhaleHaptic.HOLD)
                            desk.held(down.uptimeMillis + RackCompare.HOLD_MS)
                            keepUntilUp(down.id)
                        }
                        if (up == null) desk.cancelPress() else {
                            up.consume()
                            desk.release(up.uptimeMillis)
                        }
                    }
                },
            ),
        propagateMinConstraints = true,
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .heightIn(min = GlassCapsulePolicy.VisualHeightDp.dp)
                .clip(GlassPalette.PillShape)
                .background(if (lit) GlassPalette.filterChipSelectedBg() else GlassPalette.wellBackground())
                .border(1.dp, if (lit) GlassPalette.filterChipSelectedRim() else GlassPalette.wellBorder(), GlassPalette.PillShape)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text,
                fontSize = WhaleType.Callout,
                color = if (!enabled) GlassPalette.Ink3 else if (lit) GlassPalette.filterChipSelectedInk() else GlassPalette.Ink,
                maxLines = 1,
            )
        }
    }
}

/** 已经按住了：手指挪到哪都还算按着，页面不跟着滚，直到抬起来。被别处抢走返回 null。 */
private suspend fun AwaitPointerEventScope.keepUntilUp(id: PointerId): PointerInputChange? {
    while (true) {
        val finger = awaitPointerEvent().changes.firstOrNull { it.id == id }
        if (finger == null || finger.isConsumed) return null
        finger.consume()
        if (finger.changedToUpIgnoreConsumed()) return finger
    }
}

/** 「快速润色」里每一栏的抬头：叫什么、管到哪里。读屏一次念完。 */
@Composable
internal fun PolishHeading(part: PolishPart) {
    Column(
        Modifier.fillMaxWidth()
            .padding(start = RackGeometry.CARD_PADDING_DP.dp, end = RackGeometry.CARD_PADDING_DP.dp, top = RackGeometry.CARD_PADDING_DP.dp)
            .semantics(mergeDescendants = true) { heading() },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(part.title, fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG))
        Text(part.reach, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
    }
}

/** 上栏里的预设和空气感，左右与抬头对齐。 */
@Composable
internal fun PolishTools(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(RackGeometry.CARD_PADDING_DP.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
}

/** 六套人声预设，两列三行；字号调大后改成一列。 */
@Composable
internal fun RackPresetCards(settled: State<EchidnaRack.Params>, hand: RackHand) {
    val now by remember(settled) { derivedStateOf { settled.value.takeIf { it.masterEnabled }?.let(RackPreset::matching) } }
    val columns = if (LocalDensity.current.fontScale > BusHomeGeometry.DECK_STACK_FONT_SCALE) 1 else 2
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        RackPreset.entries.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { preset -> PresetTile(preset, selected = preset == now, Modifier.weight(1f).fillMaxHeight()) { hand.pick(preset) } }
            }
        }
    }
}

/** 一格预设：名字和一句给谁用；选中时描边、打勾、写明「正在用」，不只靠颜色。外面已经是一张卡，这里只垫一层中性浅底。 */
@Composable
private fun PresetTile(preset: RackPreset, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    val haptics = rememberWhaleHaptics()
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier
            .pressRebound(interaction, PressRebound.CARD)
            .clip(shape)
            .background(GlassPalette.neutralFill())
            .then(if (selected) Modifier.border(2.dp, GlassPalette.PrimaryInk, shape) else Modifier)
            .selectable(selected = selected, interactionSource = interaction, indication = LocalIndication.current, role = Role.RadioButton) {
                haptics.picked(already = selected)
                onClick()
            }
            .heightIn(min = RackGeometry.PRESET_TILE_HEIGHT_DP.dp)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // 【T-225】勾和「正在用」跟在名字右边：不另占一行，换一套时这一排也不会忽高忽低。
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                preset.title,
                Modifier.weight(1f),
                fontSize = WhaleType.Body,
                color = if (selected) GlassPalette.PrimaryInk else GlassPalette.Ink,
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
            )
            if (selected) {
                WhaleGlyphIcon(WhaleGlyph.CHECK, tint = GlassPalette.PrimaryInk, size = 12.dp)
                Text("正在用", fontSize = WhaleType.Micro, color = GlassPalette.PrimaryInk, maxLines = 1)
            }
        }
        Text(preset.purpose, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
    }
}

/** 「空气感」三档：最高的那一截和去齿音一起动。 */
@Composable
internal fun AirTouchSteps(settled: State<EchidnaRack.Params>, hand: RackHand) {
    val now by remember(settled) { derivedStateOf { AirTouch.of(settled.value) } }
    val haptics = rememberWhaleHaptics()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("空气感", Modifier.semantics { heading() }, fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG))
        val steps: @Composable (Modifier) -> Unit = { each ->
            AirTouch.entries.forEach { step ->
                GlassSelectableCapsule(step.title, selected = step == now, onClick = {
                    haptics.picked(already = step == now)
                    // AI 调的那几段均衡会换回五段，这一下得能撤销。
                    if (settled.value.proBands == null) hand.edit(step::on) else hand.editUndoable(RackSpot.PRO, "均衡已换回五段", step::on)
                }, modifier = each)
            }
        }
        if (LocalDensity.current.fontScale > BusHomeGeometry.DECK_STACK_FONT_SCALE) {
            Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(WhaleDialogPolicy.TIGHT_GAP_DP.dp)) { steps(Modifier.fillMaxWidth()) }
        } else {
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) { steps(Modifier.weight(1f)) }
        }
        Text(now?.note ?: "嫌闷就往右点；齿音会一起收住，不刺耳", fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
    }
}

/**
 * 「记住与分享」：这一套怎么留、怎么还原、怎么给别人，都在这一组。全应用只有这里能分享和粘贴配方。
 * 两种撤销都直接摆着，不收进任何折叠里。
 */
@Composable
internal fun RackKeepCard(vm: RvcViewModel, name: String, view: State<RackView>, hand: RackHand) {
    // 拖着的时候只有 rack 那一项在变，这里要的几项都不动。
    val v by remember(view) { derivedStateOf { view.value.let { it.copy(rack = it.settled) } } }
    val meta by vm.roleMeta.collectAsStateWithLifecycle()
    val recipes by vm.recipes.look.collectAsStateWithLifecycle()
    val undo = v.undo?.takeIf { it.spot == RackSpot.VOICE }
    WhaleGroup(header = "记住与分享") {
        recipes.undo?.let { WhaleRow(it.text, note = "5 秒内可以撤销", value = "撤销", onClick = vm.recipes::undo) }
        WhaleSwitchRow("为此音色记住", checked = v.remember && v.known, onCheckedChange = vm::rememberRack, note = RackWords.remembering(v, name), enabled = v.known)
        WhaleSwitchRow("自动匹配", checked = v.auto, onCheckedChange = vm.rack::setAuto, note = RackWords.matching(v, name, meta[v.voice]?.tags.orEmpty()))
        when {
            undo != null -> WhaleRow(undo.text, note = "5 秒内可以撤销", value = "撤销", onClick = hand::undo)
            v.own -> WhaleRow("还原默认", note = "不要「$name」自己的这一套了；音色和音调不动", onClick = vm.rack::restore)
            else -> WhaleRow("还原默认", note = "现在用的就是默认的")
        }
        if (v.unsaved) WhaleRow("本次已生效，但没能记住", note = "手机存不进去，可能是空间满了", value = "重试", onClick = vm.rack::retry)
        WhaleRow("分享调音", note = "把这一套变成一小串字，不含声纹、音色和你的名字", onClick = vm.recipes::share)
        WhaleRow("粘贴配方", note = "先看对照，点头了才换", onClick = vm.recipes::paste, last = true)
    }
}

/** 一组参数底下的「复位」；刚复位完的 5 秒里换成「撤销」。 */
@Composable
internal fun RackGroupFoot(view: State<RackView>, hand: RackHand, spot: RackSpot, name: String, reset: (EchidnaRack.Params) -> EchidnaRack.Params) {
    val undo by remember(view, spot) { derivedStateOf { view.value.undo?.takeIf { it.spot == spot } } }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(undo?.text.orEmpty(), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
        if (undo != null) WhaleButton("撤销", onClick = hand::undo, style = WhaleButtonStyle.TONAL)
        else WhaleButton("复位", onClick = { hand.editUndoable(spot, "${name}已复位", reset) }, onClickLabel = "${name}复位")
    }
}

/** AI 加的、这一页上没有的那几样：说清楚有什么，一下就能全去掉。平时没有，就什么都不显示。 */
@Composable
internal fun ProNote(view: State<RackView>, hand: RackHand) {
    val undo by remember(view) { derivedStateOf { view.value.undo?.takeIf { it.spot == RackSpot.PRO } } }
    val pro by remember(view) { derivedStateOf { view.value.settled.pro } }
    val back = undo
    val now = pro
    if (back != null) WhaleRow(back.text, note = "5 秒内可以撤销", value = "撤销", onClick = hand::undo, last = true)
    else if (now != null) {
        WhaleRow(
            "AI 加了${now.say()}", note = "只有 AI 连接能细调，这里可以整个去掉", value = "去掉", onClickLabel = "去掉 AI 加的这几样",
            onClick = { hand.editUndoable(RackSpot.PRO, "AI 加的这几样已去掉") { it.copy(pro = null) } }, last = true,
        )
    }
}

/** 手打一个数。[knob] 的范围写在底下；打错了「确定」是灰的。 */
@Composable
internal fun RackNumberDialog(title: String, knob: RackKnob, now: Float, onDismiss: () -> Unit, onSet: (Float) -> Unit) {
    var text by remember { mutableStateOf(RackSliderMath.format(now, knob.dec, "", showPlus = false)) }
    val typed = typedNumber(text)
    val fits = typed != null && typed in knob.range
    val done = {
        if (typed != null && fits) {
            onSet(typed)
            onDismiss()
        }
    }
    WhaleDialog(
        title = title,
        message = "能填 ${knob.text(knob.range.start)} 到 ${knob.text(knob.range.endInclusive)}",
        onDismissRequest = onDismiss,
        primary = WhaleDialogAction("确定", enabled = fits, onClick = done),
        secondary = WhaleDialogAction("取消", onClick = onDismiss),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicTextField(
                value = text,
                onValueChange = { text = it.take(9) },
                modifier = Modifier.weight(1f).heightIn(min = RackGeometry.TOUCH_TARGET_DP.dp).clip(RoundedCornerShape(GlassPalette.wellRadius().dp))
                    .background(GlassPalette.SurfaceAlt)
                    .padding(10.dp)
                    .semantics { contentDescription = title },
                singleLine = true,
                textStyle = TextStyle(color = GlassPalette.Ink, fontSize = WhaleType.Body, textAlign = TextAlign.Center),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { done() }),
            )
            // 不少输入法的数字键盘上没有负号。
            if (knob.range.start < 0f) WhaleButton("±", onClick = { text = if (text.startsWith("-")) text.drop(1) else "-$text" }, onClickLabel = "换正负")
        }
    }
}

private const val WATCH_MS = 100L
