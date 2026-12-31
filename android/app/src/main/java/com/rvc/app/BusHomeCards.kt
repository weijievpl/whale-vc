/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.nativeengine.VoiceParamDefaults
import com.rvc.app.rack.RackPreset
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleHapticPolicy
import com.rvc.app.ui.design.WhaleTone
import com.rvc.app.ui.design.rememberWhaleHaptics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Text

private val HeroGlowDraw: CacheDrawScope.(Float) -> DrawResult = { radiusDp ->
    val glow = Brush.radialGradient(
        0f to GlassPalette.heroGlowPeak(),
        .5f to GlassPalette.heroGlowSoft(),
        1f to GlassPalette.heroGlowSoft().copy(alpha = 0f),
        center = Offset(size.width, 0f),
        radius = radiusDp.dp.toPx().coerceAtLeast(1f),
    )
    onDrawBehind { drawRect(glow) }
}

/**
 * T-119 总线主卡的光晕：从右上角（插画那一侧）铺开，静态渐变，零模糊。
 * 半径按音色记号大小取（[BusHomeGeometry.heroGlowRadiusDp]），最亮的一段只落在记号后面；
 * 音色名、状态与波形图例所在的位置最多只剩 [GlassPalette.heroGlowSoft] 那一层，字色推导已把它算进去。
 * 【T-121】画笔按半径缓存，主卡重组时不重建；纯平档不铺。
 */
internal fun Modifier.busHeroGlow(radiusDp: Float): Modifier =
    if (GlassPalette.flatMaterial()) this else drawCached(radiusDp, HeroGlowDraw)

/** 「变声」页和通道抽屉里的修复按钮都走这里，点下去就真的去做。 */
internal fun applyMicFix(context: Context, vm: RvcViewModel, fix: MicCheck.Fix) {
    when (fix) {
        MicCheck.Fix.SETUP -> vm.openOtherAppsGuide()
        MicCheck.Fix.CONNECT -> vm.connectChannel()
        MicCheck.Fix.SHIZUKU, MicCheck.Fix.CHANNEL -> vm.reconnectChannel()
        MicCheck.Fix.BLUETOOTH -> runCatching {
            context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { vm.postNotice("打不开蓝牙设置，请到系统设置里断开蓝牙") }
        MicCheck.Fix.RESTART, MicCheck.Fix.MODEL -> vm.restartVoice()
        MicCheck.Fix.OFFLINE -> vm.goOffline()
    }
}

/**
 * 开着变声时，对方听不听得见（[MicCheck]）：绿 = 正在送声，黄 = 还没送到，红 = 断了，说清原因并给一个能修的按钮。
 * [onlyBroken] 给通道抽屉用，那里平时有自己的状态行。
 */
@Composable
internal fun MicCheckCard(vm: RvcViewModel, onlyBroken: Boolean = false, onFix: () -> Unit = {}) {
    val state by vm.micCheck.collectAsStateWithLifecycle()
    val verdict = state ?: return
    if (onlyBroken && verdict.reach != MicCheck.Reach.BROKEN) return
    val context = LocalContext.current
    val shape = RoundedCornerShape(GlassPalette.cardRadius().dp)
    Column(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(GlassPalette.Surface)
            .background(GlassPalette.toneSoft(verdict.reach.tone))
            .padding(horizontal = BusHomeGeometry.CARD_PADDING_DP.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(verdict.title, fontSize = WhaleType.Body, fontWeight = FontWeight(700), color = GlassPalette.toneInk(verdict.reach.tone))
            Text(verdict.detail, fontSize = WhaleType.Callout, color = GlassPalette.Ink)
        }
        if (verdict.fixes.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                verdict.fixes.forEachIndexed { at, fix ->
                    WhaleButton(
                        fix.label,
                        onClick = {
                            onFix()
                            applyMicFix(context, vm, fix)
                        },
                        style = if (at == 0) WhaleButtonStyle.TONAL else WhaleButtonStyle.SECONDARY,
                    )
                }
            }
        }
        if (!onlyBroken) PowerHintRow(vm, inDrawer = false)
    }
}

/** T-198：退到后台可能被系统冻住。只说一句，点按去系统的应用信息页，那里能改省电策略。 */
@Composable
internal fun PowerHintRow(vm: RvcViewModel, inDrawer: Boolean) {
    val context = LocalContext.current
    val mode by vm.injectMode.collectAsStateWithLifecycle()
    val visited by vm.powerHintVisited.collectAsStateWithLifecycle()
    var exempt by remember { mutableStateOf<Boolean?>(null) }
    LifecycleResumeEffect(context) {
        exempt = AppPermissions.background(context)
        onPauseOrDispose { }
    }
    if (!PowerHint.show(mode, exempt, visited, inDrawer)) return
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(PowerHint.TEXT, Modifier.weight(1f), fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
        WhaleButton(
            PowerHint.ACTION,
            onClick = { vm.openPowerSettings(context) },
            tier = WhaleButtonTier.SMALL,
            style = WhaleButtonStyle.PLAIN,
            onClickLabel = "打开鲸变的应用信息，把省电策略改成无限制",
        )
    }
}

/**
 * T-187：第一次开变声时拿真模型试跑过，这部手机跟不上，如实说一声，并给一条走得通的路。
 * 正在变声时不挡着：真断得厉害会自己往省电的方向让，见 [com.rvc.app.nativeengine.OverloadRelief]。
 */
@Composable
internal fun RealtimeFitCard(vm: RvcViewModel) {
    val hint by vm.fitHint.collectAsStateWithLifecycle()
    val said = hint ?: return
    val shape = RoundedCornerShape(GlassPalette.cardRadius().dp)
    Column(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(GlassPalette.Surface)
            .background(GlassPalette.toneSoft(WhaleTone.WARN))
            .padding(horizontal = BusHomeGeometry.CARD_PADDING_DP.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(said.title, fontSize = WhaleType.Body, fontWeight = FontWeight(700), color = GlassPalette.toneInk(WhaleTone.WARN))
            Text(said.detail, fontSize = WhaleType.Callout, color = GlassPalette.Ink)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (OfflineConvertFeature.ENTRY_VISIBLE) {
                WhaleButton(MicCheck.Fix.OFFLINE.label, onClick = vm::goOffline, style = WhaleButtonStyle.TONAL)
            }
            WhaleButton("知道了", onClick = vm::dismissFitHint, style = WhaleButtonStyle.SECONDARY)
        }
    }
}

/**
 * T-119 启动失败恢复卡：在主卡上方占自己的一行，不浮在页面上，也就不会压住右上角的通道胶囊。
 * 原因整句只在这里出现一次。两个按钮都是真的：能确定换成标准档就好的，直接给「切换标准档」；知道怎么修的给 [fix]；其余去设置页查诊断。
 */
@Composable
internal fun BusFailureCard(
    title: String,
    detail: String,
    suggestStandard: Boolean,
    onSwitchStandard: () -> Unit,
    fix: MicCheck.Fix?,
    onFix: (MicCheck.Fix) -> Unit,
    onGoSettings: () -> Unit,
    onGoModel: () -> Unit,
) {
    val shape = RoundedCornerShape(GlassPalette.cardRadius().dp)
    Column(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(GlassPalette.failureSurface())
            .border(1.dp, GlassPalette.dangerRim(), shape)
            .padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(
            Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, fontSize = WhaleType.Body, fontWeight = FontWeight(700), color = GlassPalette.DangerInk)
            Text(detail, fontSize = WhaleType.Callout, color = GlassPalette.Ink)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (suggestStandard) {
                WhaleButton("切换标准档", onClick = onSwitchStandard, style = WhaleButtonStyle.TONAL)
            } else if (fix != null) {
                WhaleButton(fix.label, onClick = { onFix(fix) }, style = WhaleButtonStyle.TONAL)
            } else {
                WhaleButton("查看设置", onClick = onGoSettings, style = WhaleButtonStyle.TONAL)
            }
            WhaleButton("换音色", onClick = onGoModel, style = WhaleButtonStyle.SECONDARY)
        }
    }
}

/**
 * T-119 首页「声音调节」：音调、音色度两支滑杆，左右拖动立即生效（与音色参数弹层写的是同一份设置），音量比只在弹层里调，
 * 点一下打开完整弹层做精细调节。还没有音色时不可拖，点一下去音色库。
 */
@Composable
internal fun BusVoiceDeck(vm: RvcViewModel, voice: RoleInfo?, onOpenAll: () -> Unit, onPickVoice: () -> Unit, onMorePolish: () -> Unit) {
    val hasVoice = voice != null
    val key by vm.debugKey.collectAsStateWithLifecycle()
    val index by vm.debugIdx.collectAsStateWithLifecycle()
    val values = listOf(
        VoiceDial.PITCH to VoiceParamText.parseKey(key).toFloat(),
        VoiceDial.TIMBRE to VoiceParamText.parse(index, VoiceParamDefaults.INDEX_RATE),
    )
    val open = if (hasVoice) onOpenAll else onPickVoice
    val openLabel = if (hasVoice) "打开全部参数" else "打开音色库"
    val commit: (VoiceDial, Float) -> Unit = { dial, value ->
        when (dial) {
            VoiceDial.PITCH -> vm.setDebugKey(VoiceParamText.format(value, 0))
            VoiceDial.TIMBRE -> vm.setDebugIdx(VoiceParamText.format(value))
        }
    }
    Column(Modifier.fillMaxWidth().whaleGroupSurface()) {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = WhaleDialogPolicy.SLOT_DP.dp)
                .clickable(role = Role.Button, onClickLabel = openLabel, onClick = open)
                .padding(horizontal = BusHomeGeometry.CARD_PADDING_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                "声音调节",
                Modifier.weight(1f).semantics { heading() },
                fontSize = WhaleType.Body,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
            )
            Text(if (hasVoice) "全部参数" else "先选音色", fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
            WhaleGlyphIcon(WhaleGlyph.FORWARD, tint = GlassPalette.Ink3, size = 14.dp)
        }
        val inset = Modifier.fillMaxWidth()
            .padding(start = BusHomeGeometry.CARD_PADDING_DP.dp, end = BusHomeGeometry.CARD_PADDING_DP.dp, bottom = 8.dp)
        // 系统字号调大后两列放不下「+12 半音」，改成一支一行，不截断数字。
        if (LocalDensity.current.fontScale > BusHomeGeometry.DECK_STACK_FONT_SCALE) {
            Column(inset, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                values.forEach { (dial, value) ->
                    VoiceDialControl(dial, value, hasVoice, dial.idleReason(voice), openLabel, open, { commit(dial, it) }, Modifier.fillMaxWidth())
                }
            }
        } else {
            Row(inset, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                values.forEach { (dial, value) ->
                    VoiceDialControl(dial, value, hasVoice, dial.idleReason(voice), openLabel, open, { commit(dial, it) }, Modifier.weight(1f))
                }
            }
        }
        if (voice != null && voice.pitched) {
            QuickPitchRow(vm, voice, VoiceParamText.parseKey(key)) { commit(VoiceDial.PITCH, it.toFloat()) }
        }
        if (voice?.indexed == true) {
            Text(
                "音色度低一点更自然，高一点更像这个音色",
                Modifier.padding(start = BusHomeGeometry.CARD_PADDING_DP.dp, end = BusHomeGeometry.CARD_PADDING_DP.dp, bottom = 10.dp),
                fontSize = WhaleType.Caption,
                color = GlassPalette.Ink2,
            )
        }
        if (voice != null) {
            Column(Modifier.padding(start = BusHomeGeometry.CARD_PADDING_DP.dp, end = BusHomeGeometry.CARD_PADDING_DP.dp, bottom = 4.dp)) {
                ClearVoiceRow(vm)
                WhaleHairline()
                Row(
                    Modifier.fillMaxWidth()
                        .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
                        .clickable(role = Role.Button, onClickLabel = "打开机架", onClick = onMorePolish),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("更多润色", fontSize = WhaleType.Body, color = GlassPalette.Ink)
                    Text("预设、免夹嗓、防串麦", Modifier.weight(1f), fontSize = WhaleType.Caption, color = GlassPalette.Ink2, textAlign = TextAlign.End)
                    WhaleGlyphIcon(WhaleGlyph.FORWARD, tint = GlassPalette.Ink3, size = 14.dp)
                }
            }
        }
    }
}

/** T-198：「自然清亮（去闷）」一键开关，就是机架里的第一套预设。 */
@Composable
private fun ClearVoiceRow(vm: RvcViewModel) {
    val on by vm.clearVoice.collectAsStateWithLifecycle()
    VmicSwitchRow(
        title = RackPreset.CLEAR.title,
        note = if (on) "收掉一点闷，咬字清楚些。关掉就回到原来的机架" else "听着像隔了一层就打开试试",
        checked = on,
        onChange = vm.rack::clear,
    )
}

/** T-196：「男生原声 / 女生原声」。亮着的那颗就是现在的音调；自己拖到别的位置就都不亮。 */
@Composable
private fun QuickPitchRow(vm: RvcViewModel, voice: RoleInfo, key: Int, onPick: (Int) -> Unit) {
    val meta by vm.roleMeta.collectAsStateWithLifecycle()
    val picks by vm.pitchPicks.collectAsStateWithLifecycle()
    val kind by produceState(QuickPitch.Voice.UNSURE, voice, meta[voice.modelId]) {
        value = withContext(Dispatchers.IO) { vm.voiceKind(voice) }
    }
    val hint = remember(kind, key, voice.modelId, picks) { QuickPitch.hint(kind, key, vm.pitchPicked(voice.modelId)) }
    val haptics = rememberWhaleHaptics()
    val capsules: @Composable (Modifier) -> Unit = { each ->
        QuickPitch.Speaker.entries.forEach { speaker ->
            val shift = QuickPitch.shift(speaker, kind)
            GlassSelectableCapsule(
                QuickPitch.text(speaker, kind),
                selected = shift == key,
                onClick = {
                    haptics.picked(already = shift == key)
                    onPick(shift)
                },
                modifier = each,
            )
        }
    }
    Column(
        Modifier.fillMaxWidth().padding(start = BusHomeGeometry.CARD_PADDING_DP.dp, end = BusHomeGeometry.CARD_PADDING_DP.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // 字号调大后一行放不下「（+12）」，和上面的滑杆一样改成一颗一行。
        if (LocalDensity.current.fontScale > BusHomeGeometry.DECK_STACK_FONT_SCALE) capsules(Modifier.fillMaxWidth())
        else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { capsules(Modifier.weight(1f)) }
        hint?.let { Text(it, fontSize = WhaleType.Caption, color = GlassPalette.Ink2) }
    }
}

/** T-130 耳返音量：跟在「耳返监听」开关下面，关着时不占地方。0–100% 一格 1%，拖动当场生效。 */
@Composable
internal fun EarbackVolumeRow(vm: RvcViewModel) {
    val percent by vm.earbackVolume.collectAsStateWithLifecycle()
    val words = "$percent%"
    Column(Modifier.fillMaxWidth().padding(start = BusHomeGeometry.CARD_PADDING_DP.dp, end = BusHomeGeometry.CARD_PADDING_DP.dp, bottom = 8.dp)) {
        WhaleParamLine("耳返音量", words, note = "只调自己听到的大小，对方听到的不变")
        WhaleSlider(
            label = "耳返音量",
            value = percent / 100f,
            valueText = words,
            valueRange = 0f..1f,
            onValueChange = { vm.setEarbackVolume((it * 100f).roundToInt()) },
            step = .01f,
        )
    }
}

/** 一支滑杆：整块（≥48dp 高）都能左右拖、都能点；竖着滑仍是滚动页面。拖动中的位置只在绘制阶段读，不逐帧重组。 */
@Composable
private fun VoiceDialControl(
    dial: VoiceDial,
    value: Float,
    hasVoice: Boolean,
    /** T-133：对当前音色不起作用的原因。有原因就不给拖，点开弹层看说明。 */
    idle: String?,
    openLabel: String,
    onOpen: () -> Unit,
    onChange: (Float) -> Unit,
    modifier: Modifier,
) {
    val enabled = hasVoice && idle == null
    val haptics = rememberWhaleHaptics()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val held by rememberUpdatedState(value)
    val send by rememberUpdatedState(onChange)
    var dragging by remember { mutableStateOf(false) }
    val live = remember { mutableFloatStateOf(0f) }
    // 本次拖动里最后写出去的值：设置要等下一次重组才回到 held，不靠它去重会把同一格写两遍、震两下。
    val sent = remember { mutableFloatStateOf(0f) }
    val shown = if (idle == null) dial.text(value) else IDLE_PARAM
    Column(
        modifier
            .heightIn(min = BusHomeGeometry.DIAL_HEIGHT_DP.dp)
            .holdsSwipe()
            .clickable(role = Role.Button, onClickLabel = openLabel, onClick = onOpen)
            .then(
                if (!enabled) Modifier else Modifier.pointerInput(dial, rtl) {
                    var start = .5f
                    detectHorizontalDragGestures(
                        onDragStart = {
                            start = dial.position(held)
                            live.floatValue = start
                            sent.floatValue = held
                            dragging = true
                        },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                    ) { change, delta ->
                        change.consume()
                        live.floatValue = dial.moved(live.floatValue, if (rtl) -delta else delta, size.width.toFloat(), start)
                        val next = dial.snap(live.floatValue, start)
                        val felt = WhaleHapticPolicy.whileSliding(sent.floatValue, next, dial.min, dial.max, dial.step)
                        // 只在跨过一格时写一次设置，不随每个触摸点重复提交。
                        if (dial.differs(next, sent.floatValue)) {
                            sent.floatValue = next
                            felt?.let(haptics::perform)
                            send(next)
                        }
                    }
                },
            )
            .semantics(mergeDescendants = true) {
                contentDescription = dial.label
                stateDescription = shown + dial.unit
                idle?.let { stateDescription = "$shown，$it" }
                if (enabled) {
                    progressBarRangeInfo = ProgressBarRangeInfo(value, minOf(dial.min, value)..maxOf(dial.max, value), dial.steps)
                    setProgress { target ->
                        val next = dial.snap(dial.position(target), dial.position(value))
                        if (dial.differs(next, value)) onChange(next)
                        true
                    }
                }
            },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // 【T-225】名字和数值写在同一行，一支滑杆少占一行高。
        Row(Modifier.fillMaxWidth().clearAndSetSemantics { }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(dial.label, Modifier.weight(1f), fontSize = WhaleType.Caption, color = GlassPalette.Ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                shown,
                fontSize = WhaleType.Headline,
                style = WhaleType.Tabular,
                fontWeight = FontWeight(700),
                color = if (enabled) GlassPalette.Ink else GlassPalette.Ink3,
                maxLines = 1,
            )
            if (dial.unit.isNotEmpty() && idle == null) {
                Text(dial.unit, fontSize = WhaleType.Micro, color = GlassPalette.Ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        val mark = if (enabled) GlassPalette.Primary else GlassPalette.Ink3
        val groove = GlassPalette.sliderGroove()
        val knob = GlassPalette.sliderThumb()
        val resting = dial.fraction(value)
        val density = LocalDensity.current
        val ring = remember(density) { Stroke(with(density) { 2.dp.toPx() }) }
        // T-121：自成一层，拖动时只重录这一小条，不带着旁边的字一起重录。
        Canvas(Modifier.fillMaxWidth().height(BusHomeGeometry.DIAL_TRACK_DP.dp).isolateRedraw()) {
            val r = 6.dp.toPx().coerceAtMost(size.width / 2f)
            val fraction = if (dragging) live.floatValue else resting
            fun at(f: Float): Offset = (r + (size.width - 2f * r) * f).let { Offset(if (rtl) size.width - it else it, center.y) }
            val from = at(dial.origin)
            val to = at(fraction.coerceIn(0f, 1f))
            drawLine(groove, at(0f), at(1f), 4.dp.toPx(), StrokeCap.Round)
            drawLine(mark, from, to, 4.dp.toPx(), StrokeCap.Round)
            drawCircle(knob, r, to)
            drawCircle(mark, r - 1.dp.toPx(), to, style = ring)
        }
    }
}
