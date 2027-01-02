package com.rvc.app

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rvc.app.rack.RackHand
import com.rvc.app.rack.RackKnob
import com.rvc.app.rack.RackKnobs
import com.rvc.app.rack.RackSpot
import com.rvc.app.rack.RackView
import com.rvc.app.rack.bands
import com.rvc.app.ui.design.PressRebound
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleSegmentedControl
import com.rvc.app.ui.design.pressRebound
import com.rvc.app.ui.design.rememberWhaleHaptics
import kotlin.math.sign
import top.yukonga.miuix.kmp.basic.Text

/**
 * 机架页「人声处理」这一段，从上到下：现在是什么状态、对比 / 盲听 → 快速润色（预设和空气感，下面是整套换场景）→
 * 给每个音色各记一套、分享和粘贴 → 降噪；最后的「专业参数」默认收着，里面是能拖的频响画布和每一组的数字。
 *
 * 拖着的时候每一格都在变的是 [RackView.rack]，只有画布、滑杆和读数自己读它；其余的都看松手以后的 [RackView.settled]，整页不跟着重组。
 */
@Composable
fun GlassRackScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    onBack: () -> Unit,
    onGoBus: () -> Unit = {},
    onGoVmic: () -> Unit = {},
    vm: RvcViewModel = viewModel(),
) {
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val view = vm.rack.view.collectAsStateWithLifecycle()
    val settled = remember(view) { derivedStateOf { view.value.settled } }
    val voice by remember(view) { derivedStateOf { view.value.voice } }
    val hand = remember(vm, voice) { RackHand(vm.rack, voice) }
    val name = voice?.let { id -> roles.firstOrNull { it.modelId == id }?.let { voiceDisplayName(it.name) } ?: id }
    // 选文件时应用可能被系统收走：回来还停在原来那一段，选好的文件才有人接。
    var segment by rememberSaveable { mutableStateOf(RackSegments.Segment.VOICE) }
    // 放在分段之外：切到别的段再回来，专业参数展没展开还照旧。
    var expertExpanded by remember { mutableStateOf(false) }
    val pageScroll = rememberPageScroll(GlassTab.RACK)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(pageScroll)
            .padding(contentPadding)
            .padding(horizontal = RackGeometry.PAGE_SIDE_PADDING_DP.dp),
        verticalArrangement = Arrangement.spacedBy(RackGeometry.SECTION_SPACING_DP.dp),
    ) {
        // 【第一波 2】四页共用页头 + 通道状态胶囊（如实投影，点按打开通道抽屉）。
        GlassEntrance(0) {
            WhalePageHeader(title = "机架", onBack = onBack) { GlobalChannelPill(vm, onClick = onGoVmic) }
        }
        // 「人声处理 | 我的声音 | 音效与伴奏」：每段只管一件事。
        GlassEntrance(1) {
            WhaleSegmentedControl(
                labels = RackSegments.Segment.entries.map { it.label },
                selectedIndex = segment.ordinal,
                onSelect = { segment = RackSegments.Segment.entries[it] },
                role = Role.Tab,
                folds = true,
            )
        }
        if (RackSegments.showsRackModules(segment)) {
            GlassEntrance(1) { RackHeadCard(vm, name, settled, hand) }
            // 上下两栏在同一张卡里，各写明管到哪里：上栏只动机架，下栏连音调和音色度一起换。
            GlassEntrance(1) {
                WhaleGroup(header = PolishPart.TITLE) {
                    PolishHeading(PolishPart.VOICE)
                    PolishTools {
                        RackPresetCards(settled, hand)
                        AirTouchSteps(settled, hand)
                    }
                    WhaleRowDivider()
                    PolishHeading(PolishPart.SCENE)
                    SceneEntry(settled) { vm.applyScenePreset(it) }
                }
            }
            if (name != null) GlassEntrance(2) { RackKeepCard(vm, name, view, hand) }
        }
        // 音频体验区：面板内部已是一张张独立子卡，外层不再套一层玻璃卡
        // （玻璃套玻璃会把两层半透明叠成一片灰雾，正是本轮要消灭的"脏"观感）。
        GlassEntrance(5) { AudioExperiencePanel(live=halActive,vm=vm,cards=RackSegments.panelCards(segment)) }
        // 一项项细调的沉在最后。
        if (RackSegments.showsRackModules(segment)) {
            GlassEntrance(3) { RackExpertCard(view, settled, hand, expertExpanded) { expertExpanded = !expertExpanded } }
        }
    }
    RecipeSheet(vm)
}

/** 专业参数：默认收着。顺序就是声音走过的顺序，收麦那一头所有音色共用，变声以后的跟着音色走。 */
@Composable
private fun RackExpertCard(view: State<RackView>, settled: State<EchidnaRack.Params>, hand: RackHand, expertExpanded: Boolean, onToggle: () -> Unit) {
    // 展开时高度逐帧撑开、下面的卡片逐帧重排：减弱动效与纯平档都直接换成新高度。
    val unfoldAtOnce = LocalGlassReduceMotion.current || GlassPalette.flatMaterial()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            // 机架关着时不整块压暗：最上面写明「已关闭」，各模块自己变灰；整块半透明会把小字压到 4.5:1 以下。
            .whaleGroupSurface()
            .then(if (unfoldAtOnce) Modifier else Modifier.animateContentSize()),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
                .semantics { stateDescription = if (expertExpanded) "已展开" else "已收起" }
                .clickable(
                    onClickLabel = if (expertExpanded) "收起专业参数" else "展开专业参数",
                    role = Role.Button,
                    onClick = onToggle,
                )
                .padding(horizontal = RackGeometry.CARD_PADDING_DP.dp, vertical = WhaleGroupPolicy.ROW_PADDING_V_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "专业参数",
                modifier = Modifier.weight(1f),
                fontSize = WhaleType.Body,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
            )
            WhaleGlyphIcon(if (expertExpanded) WhaleGlyph.EXPAND else WhaleGlyph.FORWARD, tint = GlassPalette.Ink3, size = 14.dp)
        }
        // 换了音色就整块换新：拖到一半的那根滑杆跟着收走，不会接着去拨新音色的。
        if (expertExpanded) key(hand) { RackExpertModules(view, settled, hand) } else FoldedUndo(view, hand)
    }
}

/** 刚复位完就把这张卡收起来：那一步的撤销不能跟着藏掉。 */
@Composable
private fun FoldedUndo(view: State<RackView>, hand: RackHand) {
    val undo by remember(view) { derivedStateOf { view.value.undo?.takeIf { it.spot.inExpert } } }
    undo?.let { WhaleRow(it.text, note = "5 秒内可以撤销", value = "撤销", onClick = hand::undo, last = true) }
}

@Composable
private fun RackExpertModules(view: State<RackView>, settled: State<EchidnaRack.Params>, hand: RackHand) {
    val p = settled.value
    val live: () -> EchidnaRack.Params = remember(view) { { view.value.rack } }
    var band by remember { mutableIntStateOf(1) }
    RackChain(RackWords.chain(p))
    Spacer(Modifier.height(10.dp))
    RackDivider()
    StageNote("收麦时，所有音色共用")
    GlassModuleSection(
        kind = "gate",
        title = "噪声门",
        sub = "不说话时压住底噪",
        summary = { RackKnobs.GATE.text(live().gateThresholdDb) },
        on = p.gateOn,
        enabled = p.masterEnabled,
        onToggle = { on -> hand.edit { it.copy(gateOn = on) } },
    ) {
        GateCurvePreview(thresholdDb = { live().gateThresholdDb })
        KnobRow(RackKnobs.GATE, view, hand)
    }
    RackDivider()
    GlassModuleSection(
        kind = "hpf",
        title = "收麦低切",
        sub = "先滤掉手机磕碰和空调的轰隆声",
        summary = { RackKnobs.MIC_LOW_CUT.text(live().captureHz) },
        on = p.captureHz > 0f,
        enabled = p.masterEnabled,
        onToggle = { on -> hand.edit { RackKnobs.micLowCut(it, on) } },
    ) { KnobRow(RackKnobs.MIC_LOW_CUT, view, hand) }
    RackDivider()
    StageNote("变声以后，跟着这个音色走")
    ProNote(view, hand)
    GlassModuleSection(
        kind = "hpf",
        title = "高通滤波",
        sub = "再收掉变声带出来的低频",
        summary = { RackKnobs.HIGHPASS.text(live().highpassHz) },
        on = p.postHz > 0f,
        enabled = p.masterEnabled,
        onToggle = { on -> hand.edit { RackKnobs.highpass(it, on) } },
    ) {
        HpfCurvePreview(cutoffHz = { live().highpassHz })
        KnobRow(RackKnobs.HIGHPASS, view, hand)
        RackGroupFoot(view, hand, RackSpot.CUT, "高通", RackKnobs::plainCut)
    }
    RackDivider()
    val drawn = p.proBands != null
    GlassModuleSection(
        kind = "eq",
        title = "均衡器",
        sub = if (drawn) "AI 调的曲线，这里只能看" else "按住圆点拖：左右是频率，上下是高低",
        summary = { "${live().bands().size} 段" },
        on = p.eqOn,
        enabled = p.masterEnabled,
        onToggle = { on -> hand.edit { it.copy(eqOn = on) } },
    ) {
        EqCanvas(view, settled, hand, band) { band = it }
        if (drawn) Text("滤波响应，不含动态与自动补偿。点上面的「去掉」，就回到原来的五段", fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
        else {
            BandReading { EqWords.reading(band, live()) }
            Text("滤波响应，不含动态与自动补偿。双击一个圆点，那一段就复位", fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
            KnobRow(remember(band) { RackKnobs.bandHz(band) }, view, hand)
            KnobRow(remember(band) { RackKnobs.bandGain(band) }, view, hand)
            KnobRow(remember(band) { RackKnobs.bandQ(band) }, view, hand, nudge = true)
            RackGroupFoot(view, hand, RackSpot.TONE, "均衡", RackKnobs::plainTone)
        }
    }
    RackDivider()
    // 【声学 B2】去齿音：只压高处的齿音带，作用在变声后的声音上。
    GlassModuleSection(
        kind = "deess",
        title = "去齿音",
        sub = "收住刺耳的嘶嘶声",
        summary = { RackKnobs.SOFTEN_AT.text(live().deesserThresholdDb) },
        on = p.deesserOn,
        enabled = p.masterEnabled,
        onToggle = { on -> hand.edit { it.copy(deesserOn = on) } },
    ) {
        KnobRow(RackKnobs.SOFTEN_HZ, view, hand)
        KnobRow(RackKnobs.SOFTEN_AT, view, hand)
        KnobRow(RackKnobs.SOFTEN_MOST, view, hand)
        RackGroupFoot(view, hand, RackSpot.SOFTEN, "去齿音", RackKnobs::plainSoften)
    }
    RackDivider()
    GlassModuleSection(
        kind = "comp",
        title = "压缩器",
        sub = "小声提起来，大声压下去",
        summary = { RackKnobs.SQUEEZE_RATIO.text(live().compRatio) },
        on = p.compOn,
        enabled = p.masterEnabled,
        onToggle = { on -> hand.edit { it.copy(compOn = on) } },
    ) {
        CompCurvePreview(thresholdDb = { live().compThresholdDb }, ratio = { live().compRatio }, makeupDb = { live().compMakeupDb })
        KnobRow(RackKnobs.SQUEEZE_AT, view, hand)
        KnobRow(RackKnobs.SQUEEZE_RATIO, view, hand)
        KnobRow(RackKnobs.SQUEEZE_ATTACK, view, hand)
        KnobRow(RackKnobs.SQUEEZE_RELEASE, view, hand)
        KnobRow(RackKnobs.SQUEEZE_LIFT, view, hand)
        RackGroupFoot(view, hand, RackSpot.SQUEEZE, "压缩", RackKnobs::plainSqueeze)
    }
    RackDivider()
    GlassModuleSection(
        kind = "room",
        title = "混响",
        sub = "加一点房间的回声",
        summary = { RackKnobs.ROOM.text(live().reverbWetPercent) },
        on = p.reverbOn,
        enabled = p.masterEnabled,
        onToggle = { on -> hand.edit { it.copy(reverbOn = on) } },
    ) {
        KnobRow(RackKnobs.ROOM, view, hand)
        RackGroupFoot(view, hand, RackSpot.ROOM, "混响", RackKnobs::plainRoom)
    }
}

@Composable
private fun StageNote(text: String) {
    Text(
        text,
        Modifier.padding(start = RackGeometry.CARD_PADDING_DP.dp, end = RackGeometry.CARD_PADDING_DP.dp, top = 10.dp).semantics { heading() },
        fontSize = WhaleType.Caption,
        color = GlassPalette.Ink2,
        fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
    )
}

/** 选中那一段的读数。单独一块：拖点的时候只有这一行字跟着变。读屏从画布上的圆点念，这里不重复。 */
@Composable
private fun BandReading(read: () -> String) {
    Text(
        read(),
        Modifier.padding(top = 4.dp).clearAndSetSemantics { },
        fontSize = WhaleType.Callout,
        color = GlassPalette.Ink,
        fontWeight = FontWeight(600),
        style = WhaleType.Tabular,
    )
}

/** 开关轨道：关、开各一套上下渐变；[lit] 是拨过去了多少，只在绘制阶段读。 */
private data class SwitchTrack(
    val on: Boolean,
    val resting: Pair<Color, Color>,
    val working: Pair<Color, Color>,
    val strength: Float,
    val mark: Color,
    val ring: Color,
    val lit: State<Float>,
)

private val SwitchTrackDraw: CacheDrawScope.(SwitchTrack) -> DrawResult = { track ->
    val resting = Brush.verticalGradient(listOf(track.resting.first, track.resting.second))
    val working = Brush.verticalGradient(listOf(track.working.first, track.working.second))
    val ring = Stroke(1.3.dp.toPx())
    val inset = SwitchGeometry.MARK_INSET_DP.dp.toPx()
    onDrawBehind {
        val lit = track.lit.value
        if (lit < 1f) drawRect(resting, alpha = track.strength)
        if (lit > 0f) drawRect(working, alpha = lit * track.strength)
        // 非纯色轨道状态标：左端 "I"（开启） / 右端 "○"（关闭）
        if (track.on) {
            drawLine(track.mark, Offset(inset, size.height * .32f), Offset(inset, size.height * .68f), 1.6.dp.toPx(), cap = StrokeCap.Round)
        } else {
            drawCircle(track.ring, radius = 3.2.dp.toPx(), center = Offset(size.width - inset, size.height * .5f), style = ring)
        }
    }
}

/**
 * 精致内凹触感开关（全 App 共用：机架 / 声卡 / 设置 / Gallery），尺寸见 [SwitchGeometry]。
 * 整行都能点的行传 [onChange] = null：这里只画样子，不单独可点，也就不占 48dp 的热区，行高由文字决定；
 * 按下去的回弹跟着那一行的 [press]。
 */
@Composable
fun GlassSwitch(
    on: Boolean,
    enabled: Boolean = true,
    press: MutableInteractionSource? = null,
    onChange: ((Boolean) -> Unit)?,
) {
    val interaction = press ?: remember { MutableInteractionSource() }
    val haptics = rememberWhaleHaptics()
    val reduceMotion = LocalGlassReduceMotion.current
    val clay = GlassPalette.skin == "clay"

    // 拨动只改两套渐变的浓淡，不重组；停用时整条是半透明的，两套叠在一起会忽深忽浅，直接切换。
    val lit = animateFloatAsState(
        targetValue = if (on) 1f else 0f,
        animationSpec = if (reduceMotion || !enabled) snap() else tween(200),
        label = "switch-track",
    )
    val thumbX = animateDpAsState(
        targetValue = SwitchGeometry.restDp(on).dp,
        // 滑到头会多冲约 1dp 再弹回来，两头各有 3dp 的余地，不会冲出轨道。
        animationSpec = GlassMotion.press(reduceMotion),
        label = "switch-thumb-x",
    )

    val tap = if (onChange == null) Modifier else Modifier
            .semantics {
                role = Role.Switch
                stateDescription = if (on) "已开启" else "已关闭"
            }
            .clickable(interactionSource = interaction, indication = null, enabled = enabled) {
                haptics.toggled(!on)
                onChange(!on)
            }
    Box(
        modifier = Modifier
            .then(if (onChange == null) Modifier else Modifier.size(WhaleDialogPolicy.MIN_TOUCH_DP.dp))
            .pressRebound(interaction, PressRebound.SMALL)
            .then(tap)
            .debugBounds("switch", BuildConfig.DEBUG),
        // 轨道靠右：开关总在一行的最右边，这样和卡片的右边线对齐。
        contentAlignment = Alignment.CenterEnd,
    ) {
        val pill = WhaleRadius.Pill
        Box(
            modifier = Modifier
                .size(SwitchGeometry.TRACK_WIDTH_DP.dp, SwitchGeometry.TRACK_HEIGHT_DP.dp)
                .clip(pill)
                .drawCached(
                    SwitchTrack(
                        on = on,
                        resting = GlassPalette.switchTrack(false) to GlassPalette.switchTrackOffBottom(),
                        working = GlassPalette.heroStartTop() to GlassPalette.heroStartBottom(),
                        strength = if (enabled) 1f else .45f,
                        mark = GlassPalette.switchOnMark(),
                        ring = GlassPalette.switchOffRing(),
                        lit = lit,
                    ),
                    SwitchTrackDraw,
                )
                .border(
                    width = .9.dp,
                    color = if (on) GlassPalette.Primary.copy(alpha = .55f) else GlassPalette.wellBorder(),
                    shape = pill,
                ),
        ) {
            Box(
                modifier = Modifier
                    .offset { IntOffset(thumbX.value.roundToPx(), SwitchGeometry.INSET_DP.dp.roundToPx()) }
                    .size(SwitchGeometry.THUMB_DP.dp)
                    .materialShadow(
                        elevation = if (clay) 4.dp else 2.5.dp,
                        shape = CircleShape,
                        ambient = if (clay) GlassPalette.ClayShadow.copy(alpha = .56f) else GlassPalette.switchThumbShadowAmbient(),
                        spot = if (clay) GlassPalette.ClayShadow else GlassPalette.switchThumbShadowSpot(),
                    )
                    .clip(CircleShape)
                    .background(GlassPalette.switchThumb().copy(alpha = if (enabled) 1f else .55f))
                    .drawBehind {
                        // 开启态拇指中心珊瑚微点，增强机械质感
                        if (on && enabled) {
                            drawCircle(
                                color = GlassPalette.Primary.copy(alpha = .75f),
                                radius = 2.4.dp.toPx(),
                                center = center,
                            )
                        }
                    },
            )
        }
    }
}

/**
 * T-120 效果链：每一级各占等宽一格，按信号走向连成一条线；在工作的是主色实心点，没在工作的是空心圈。
 * 不横滑，末尾那一格不会再被卡片边裁掉一半；系统字号调大时名字换行，仍然写全。
 * 读屏只念一句「谁在工作」，不逐格念。
 */
@Composable
private fun RackChain(modules: List<Pair<String, Boolean>>) {
    val working = modules.filter { it.second }.map { it.first }
    val on = GlassPalette.Primary
    val off = GlassPalette.Ink3
    val wire = GlassPalette.sliderGroove()
    val density = LocalDensity.current
    val hollow = remember(density) { Stroke(with(density) { 1.5.dp.toPx() }) }
    Column(
        Modifier
            .fillMaxWidth()
            .clearAndSetSemantics {
                contentDescription = if (working.isEmpty()) "效果链：没有模块在工作" else "效果链：${working.joinToString("、")}在工作"
            }
            .padding(horizontal = RackGeometry.CARD_PADDING_DP.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Canvas(Modifier.fillMaxWidth().height(16.dp)) {
            val cell = size.width / modules.size
            val rtl = layoutDirection == LayoutDirection.Rtl
            fun node(i: Int): Offset = (cell * (i + .5f)).let { Offset(if (rtl) size.width - it else it, center.y) }
            val radius = 5.dp.toPx()
            val ring = hollow.width
            val gap = Offset((if (rtl) -1 else 1) * (radius + 4.dp.toPx()), 0f)
            for (i in 0 until modules.lastIndex) {
                val from = node(i) + gap
                val to = node(i + 1) - gap
                drawLine(wire, from, to, 2.dp.toPx(), StrokeCap.Round)
                // 线中间一枚小箭头：声音从左往右依次经过这些模块。
                val tip = (from + to) / 2f + Offset(gap.x.sign * 2.dp.toPx(), 0f)
                val arm = 3.dp.toPx()
                drawLine(off, tip, tip + Offset(-gap.x.sign * arm, -arm), ring, StrokeCap.Round)
                drawLine(off, tip, tip + Offset(-gap.x.sign * arm, arm), ring, StrokeCap.Round)
            }
            modules.forEachIndexed { i, (_, active) ->
                if (active) drawCircle(on, radius, node(i)) else drawCircle(off, radius - ring / 2f, node(i), style = hollow)
            }
        }
        Row(Modifier.fillMaxWidth()) {
            modules.forEach { (label, active) ->
                Text(
                    text = label,
                    modifier = Modifier.weight(1f),
                    fontSize = WhaleType.Caption,
                    color = if (active) GlassPalette.Ink else GlassPalette.Ink2,
                    fontWeight = FontWeight(if (active) 600 else 400),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                )
            }
        }
    }
}

/** 「场景搭配」：和上面六套不一样，它会连音调、音色度一起改，所以单独一个入口，先说清楚再让人点。 */
@Composable
private fun SceneEntry(settled: State<EchidnaRack.Params>, onPick: (EchidnaRackPresets.Preset) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val active by remember(settled) { activeRackPreset { settled.value } }
    WhaleRow("场景搭配", note = RackScenes.entry(), onClick = { open = true }, onClickLabel = "打开场景搭配", last = true)
    if (open) {
        WhaleSheet(
            title = "场景搭配",
            subtitle = "当前：${RackWords.nameOf(settled.value)}",
            onDismiss = { open = false },
            doneLabel = "关闭",
            scrollable = true,
        ) {
            for (reach in RackScenes.Reach.entries) WhaleGroup(Modifier.selectableGroup(), header = reach.title) {
                val scenes = RackScenes.of(reach)
                scenes.forEachIndexed { index, preset ->
                    SceneRow(
                        preset,
                        selected = preset.id == active?.id,
                        // 选完就收起：套用后的说明从页面上弹出来，留着抽屉会把它挡住。
                        onClick = {
                            onPick(preset)
                            open = false
                        },
                    )
                    if (index != scenes.lastIndex) WhaleRowDivider()
                }
            }
        }
    }
}

/** 场景里的一行：名字 + 一句话说明，选中打勾。 */
@Composable
private fun SceneRow(preset: EchidnaRackPresets.Preset, selected: Boolean, onClick: () -> Unit) {
    val haptics = rememberWhaleHaptics()
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
            .selectable(selected = selected, role = Role.RadioButton) {
                haptics.picked(already = selected)
                onClick()
            }
            .padding(horizontal = RackGeometry.CARD_PADDING_DP.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = preset.title,
                fontSize = WhaleType.Body,
                color = if (selected) GlassPalette.PrimaryInk else GlassPalette.Ink,
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
            )
            if (preset.subtitle.isNotBlank()) Text(text = RackScenes.line(preset), fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
        }
        if (selected) WhaleGlyphIcon(WhaleGlyph.CHECK, tint = GlassPalette.PrimaryInk, size = 16.dp)
    }
}

/** DSP 模块图标：开启时垫一块中性浅底，关闭时只有线条（【去 AI 味 G3】不装进粉底描边徽章）。 */
@Composable
internal fun RackModuleIcon(kind: String, active: Boolean) {
    Box(
        modifier = Modifier
            .size(30.dp)
            .then(if (active) Modifier.background(GlassPalette.neutralFill(), WhaleRadius.Small) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Spacer(Modifier.size(16.dp).moduleMark(kind, if (active) GlassPalette.Primary else GlassPalette.Ink3))
    }
}

/** 曲线与读数写在同一块中性浅底上。 */
@Composable
private fun CurveWell(height: Dp, content: @Composable BoxScope.() -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .background(GlassPalette.neutralFill(), RoundedCornerShape(GlassPalette.wellRadius().dp)),
        content = content,
    )
}

/** 高通滤波响应曲线（真实跟随切频 20..300Hz，没有空闲动画） */
@Composable
private fun HpfCurvePreview(cutoffHz: () -> Float) {
    CurveWell(72.dp) {
        Spacer(Modifier.fillMaxSize().padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 20.dp).hpfCurve(cutoffHz))
        androidx.compose.foundation.layout.BoxWithConstraints(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(start = 10.dp, end = 10.dp, bottom = 4.dp),
        ) {
            val w = maxWidth
            Text("20Hz", fontSize = WhaleType.Micro, color = GlassPalette.Ink2, modifier = Modifier.align(Alignment.CenterStart))
            Text(
                "100Hz", fontSize = WhaleType.Micro, color = GlassPalette.Ink2,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.width(34.dp).offset(x = (w * RackCurveMath.hpfAt(100f) - 17.dp).coerceAtLeast(24.dp)),
            )
            Text(
                "300Hz", fontSize = WhaleType.Micro, color = GlassPalette.Ink2,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.width(34.dp).offset(x = w * RackCurveMath.hpfAt(300f) - 17.dp),
            )
            Text("2kHz", fontSize = WhaleType.Micro, color = GlassPalette.Ink2, modifier = Modifier.align(Alignment.CenterEnd))
        }
    }
}

/** 噪声门传输曲线（真实跟随门限 -60..0 dB） */
@Composable
private fun GateCurvePreview(thresholdDb: () -> Float) {
    CurveWell(56.dp) {
        Spacer(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 8.dp).gateCurve(thresholdDb))
        Text(
            text = "门限 ${thresholdDb().toInt()} dB",
            fontSize = WhaleType.Micro,
            color = GlassPalette.Ink2,
            style = WhaleType.Tabular,
            modifier = Modifier.align(Alignment.TopStart).padding(horizontal = 10.dp, vertical = 8.dp),
        )
    }
}

/** 压缩器传输曲线（真实跟随门限 / 压缩比 / 补偿） */
@Composable
private fun CompCurvePreview(thresholdDb: () -> Float, ratio: () -> Float, makeupDb: () -> Float) {
    CurveWell(56.dp) {
        Spacer(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 8.dp).compCurve(thresholdDb, ratio, makeupDb))
        Text(
            text = "${thresholdDb().toInt()}dB · ${"%.1f".format(ratio())}:1 · +${"%.1f".format(makeupDb())}dB",
            fontSize = WhaleType.Micro,
            color = GlassPalette.Ink2,
            style = WhaleType.Tabular,
            modifier = Modifier.align(Alignment.TopStart).padding(horizontal = 10.dp, vertical = 8.dp),
        )
    }
}

/** 标题旁的参数读数。单独一块：拖滑杆时每走一格只重组这几个字，整个模块不动。 */
@Composable
private fun ModuleReading(lit: Boolean, read: () -> String) {
    val summary = read()
    Text(
        text = summary,
        fontSize = WhaleType.Micro,
        color = if (lit) GlassPalette.PrimaryInk else GlassPalette.Ink2,
        fontWeight = FontWeight(600),
        style = WhaleType.Tabular,
        maxLines = 1,
        modifier = Modifier
            .clip(WhaleRadius.Pill)
            .background(if (lit) GlassPalette.primarySoft() else GlassPalette.neutralFill())
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/** 模块开关时参数区撑开 / 收起的节奏。 */
private val ModuleUnfold = tween<IntSize>(320, easing = CubicBezierEasing(.2f, .8f, .2f, 1f))

/** 展开式 DSP 模块卡：向量图标 + 标题/说明 + 参数摘要胶囊 + 开关 + 展开参数/曲线 */
@Composable
private fun GlassModuleSection(
    kind: String,
    title: String,
    sub: String,
    summary: () -> String,
    on: Boolean,
    enabled: Boolean = true,
    onToggle: (Boolean) -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val unfoldAtOnce = LocalGlassReduceMotion.current || GlassPalette.flatMaterial()
    Column(modifier = Modifier.fillMaxWidth().then(if (unfoldAtOnce) Modifier else Modifier.animateContentSize(ModuleUnfold))) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = RackGeometry.CARD_PADDING_DP.dp, vertical = RackGeometry.MODULE_HEADER_V_PADDING_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RackModuleIcon(kind, active = enabled && on)
            Spacer(Modifier.width(RackGeometry.MODULE_ICON_GAP_DP.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        // T-111：模块在「专业参数」卡片里，标题不能比卡片标题还大。
                        fontSize = WhaleType.Body,
                        color = if (enabled) GlassPalette.Ink else GlassPalette.Ink3,
                        fontWeight = FontWeight(600),
                    )
                    ModuleReading(lit = enabled && on, read = summary)
                }
                Text(sub, fontSize = WhaleType.Caption, color = GlassPalette.Ink3)
            }
            GlassSwitch(on = on, enabled = enabled, onChange = onToggle)
        }
        if (on) {
            Column(
                modifier = Modifier
                    .padding(horizontal = RackGeometry.CARD_PADDING_DP.dp)
                    .padding(bottom = 10.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun RackDivider() = WhaleHairline()

/**
 * 一个参数一行：名字、滑杆、数字。点数字可以手打；[nudge] 时数字两边再加一对加减。
 * 拖着的时候只让声音先跟着变，松手才算数、才记下来；点一下和读屏的调节一次就算数。字号调大后滑杆另起一行。
 */
@Composable
private fun KnobRow(knob: RackKnob, view: State<RackView>, hand: RackHand, nudge: Boolean = false) {
    val value by remember(view, knob) { derivedStateOf { knob.read(view.value.rack) } }
    var dragging by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }
    val valueText = knob.text(value)
    val slider: @Composable (Modifier) -> Unit = { modifier ->
        WhaleSlider(
            label = knob.label,
            value = value,
            valueText = valueText,
            valueRange = knob.range,
            onValueChange = { wanted -> if (dragging) hand.preview { knob.set(it, wanted) } else hand.edit { knob.set(it, wanted) } },
            modifier = modifier,
            step = knob.step,
            onDragState = { on ->
                dragging = on
                if (!on) hand.commit()
            },
        )
    }
    val number: @Composable () -> Unit = {
        KnobNumber(valueText, lit = dragging, label = knob.label) { typing = true }
    }
    // 一行上下各留 2dp：不管隔壁是并排还是两行的，挨着的两排之间总有 4dp，每排点得到 44dp。
    val apart = Modifier.padding(vertical = (WhaleDialogPolicy.TIGHT_GAP_DP / 2f).dp)
    if (nudge || LocalDensity.current.fontScale > BusHomeGeometry.DECK_STACK_FONT_SCALE) {
        Column(apart, verticalArrangement = Arrangement.spacedBy(WhaleDialogPolicy.TIGHT_GAP_DP.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                KnobName(knob.label, Modifier.weight(1f))
                if (nudge) WhaleButton("−", onClick = { hand.edit { knob.set(it, knob.read(it) - knob.step) } }, onClickLabel = "${knob.label}减一格")
                number()
                if (nudge) WhaleButton("+", onClick = { hand.edit { knob.set(it, knob.read(it) + knob.step) } }, onClickLabel = "${knob.label}加一格")
            }
            slider(Modifier)
        }
    } else {
        Row(apart, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            KnobName(knob.label, Modifier.width(KNOB_NAME_DP.dp))
            slider(Modifier.weight(1f))
            number()
        }
    }
    if (typing) RackNumberDialog(knob.label, knob, value, onDismiss = { typing = false }) { typed -> hand.edit { knob.set(it, typed) } }
}

/** 名字只给眼睛看；读屏从滑杆那里念名字和数值，不重复。 */
@Composable
private fun KnobName(text: String, modifier: Modifier) {
    Text(text, modifier.clearAndSetSemantics { }, fontSize = WhaleType.Callout, color = GlassPalette.Ink, maxLines = 1)
}

@Composable
private fun KnobNumber(valueText: String, lit: Boolean, label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .heightIn(min = RackGeometry.SLIDER_HEIGHT_DP.dp)
            .widthIn(min = KNOB_NUMBER_DP.dp)
            .clickable(onClickLabel = "手动输入$label", role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = valueText,
            modifier = Modifier.clip(WhaleRadius.Pill).background(GlassPalette.neutralFill()).padding(horizontal = 8.dp, vertical = 4.dp),
            fontSize = WhaleType.Caption,
            fontWeight = FontWeight(600),
            style = WhaleType.Tabular,
            color = if (lit) GlassPalette.PrimaryInk else GlassPalette.Ink,
            maxLines = 1,
        )
    }
}

private const val KNOB_NAME_DP = 52
private const val KNOB_NUMBER_DP = 72
