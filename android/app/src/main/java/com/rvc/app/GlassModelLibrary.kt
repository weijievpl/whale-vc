/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Tune

/**
 * 模型库旗舰视觉（PR-D2b）的 UI 组件：标题、筛选胶囊、搜索框、
 * 虚线导入卡、底部「当前音色」迷你条、音色参数底部弹层与卡片 ⋯ 菜单。
 *
 * 红线：
 *  - 颜色只取 GlassPalette 的模型库 token（浅色/深色各一套）；
 *  - 不使用任何离屏模糊与背景捕获（120Hz 红线，见 ModelLibraryUiGuardTest）；
 *  - 零假按钮：每个可点元素都对应真实动作，▶/■ 绑定 ViewModel 的真实运行态。
 */

private val G = ModelLibraryGeometry

/**
 * 【第一波 2】音色库页头：与总线 / 机架 / 设置共用 [WhalePageHeader]（24sp 标题 + 状态胶囊），
 * 标题与底栏「音色」对应为「音色库」；数量并入副标题 [count]，右侧放与其它页同一颗通道状态胶囊。
 */
@Composable
internal fun ModelLibraryHeader(count: String, trailing: @Composable () -> Unit = {}) {
    WhalePageHeader(
        title = "音色库",
        subtitle = count,
        trailing = trailing,
    )
}

/**
 * 圆角搜索框；[onSearch] 非空时键盘回车触发搜索（社区），否则为本地实时过滤。
 * [onEdit] 除了字，还说输入法是不是正在拼、字没选定。
 */
@Composable
internal fun ModelSearchField(
    value: String,
    onValue: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    onSearch: (() -> Unit)? = null,
    /** 框里右边露出「搜索」。 */
    sends: Boolean = false,
    /** 替人填好了字，光标也放进来。 */
    focus: FocusRequester? = null,
    onEdit: ((text: String, composing: Boolean) -> Unit)? = null,
    onEnter: (() -> Unit)? = onSearch,
    onFocus: (() -> Unit)? = null,
    /** 不为空时右边多一个叉。 */
    onClear: (() -> Unit)? = null,
) {
    val shape = WhaleRadius.Medium
    // 光标和输入法正在拼的那一段归这里记。外面换了字（填词、点联想），光标跟到最后；外面只是慢半拍，光标不动。
    var typing by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    val given = remember { arrayOf(value) }
    val replaced = typing.text != value && given[0] != value
    val field = if (typing.text == value) typing else if (replaced) TextFieldValue(value, TextRange(value.length)) else typing.copy(text = value)
    SideEffect {
        given[0] = value
        if (replaced) typing = field
    }
    val context = LocalContext.current
    var spelling by remember { mutableStateOf(false) }
    BasicTextField(
        value = field,
        onValueChange = { next ->
            // 刚开始拼的时候才去问一次是哪种输入法。
            if (next.composition != null && field.composition == null) spelling = ModelSearchPolicy.spellsFirst(keyboardLanguage(context))
            typing = next
            if (next.text != value) onValue(next.text)
            onEdit?.invoke(next.text, next.composition != null && spelling)
        },
        // 与右侧筛选胶囊等高（44dp），同一行上下边缘对齐；文字由 decorationBox 的 Row 竖直居中。
        modifier = modifier.then(if (focus != null) Modifier.focusRequester(focus) else Modifier).onFocusChanged { if (it.isFocused) onFocus?.invoke() }.fillMaxWidth().holdsSwipe().heightIn(min = G.FILTER_BUTTON_HEIGHT_DP.dp).clip(shape).background(GlassPalette.searchFieldBg())
            .border(1.dp, GlassPalette.searchFieldRim(), shape)
            .padding(horizontal = 14.dp)
            .semantics { contentDescription = hint },
        singleLine = true,
        textStyle = TextStyle(color = GlassPalette.Ink, fontSize = WhaleType.Callout),
        keyboardOptions = KeyboardOptions(imeAction = if (onSearch != null) ImeAction.Search else ImeAction.Done),
        keyboardActions = KeyboardActions(onSearch = { onEnter?.invoke() }),
        decorationBox = { inner ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                WhaleGlyphIcon(WhaleGlyph.SEARCH, tint = GlassPalette.Ink3, size = 16.dp)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text(hint, Modifier.clearAndSetSemantics { }, color = GlassPalette.Ink3, fontSize = WhaleType.Callout, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    inner()
                }
                if (onClear != null) IconKey(WhaleGlyph.CLOSE, "清空搜索框", onClear)
                if (sends && onSearch != null) {
                    Box(
                        Modifier.size(G.TOUCH_TARGET_DP.dp, G.FILTER_BUTTON_HEIGHT_DP.dp).clip(WhaleRadius.Medium).clickable(role = Role.Button, onClickLabel = "搜索", onClick = onSearch),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        Text("搜索", color = GlassPalette.PrimaryInk, fontSize = WhaleType.Callout, fontWeight = FontWeight(700), maxLines = 1)
                    }
                }
            }
        },
    )
}

/** 当前输入法报的语言；问不到的为 null。 */
private fun keyboardLanguage(context: Context): String? = runCatching {
    context.getSystemService(InputMethodManager::class.java)?.currentInputMethodSubtype?.languageTag
}.getOrNull()

/** 分类筛选胶囊：全部 / 男声 / 女声 / 角色 / 全音域 / 最近使用。 */
@Composable
internal fun ModelFilterChips(selected: LibraryFilter, onSelect: (LibraryFilter) -> Unit) {
    val filters = LibraryFilter.entries
    ChoiceChips(filters.map { it.label }, filters.indexOf(selected), onClickLabel = { "筛选$it" }) { onSelect(filters[it]) }
}

/** 一排横向滑动的胶囊，选中的那颗换柔底；[selected] 不在范围内时一颗都不亮。[firstGlyph] 画在第一颗的字前面；[enabled] 为 false 的灰着，点不了。 */
@Composable
internal fun ChoiceChips(
    labels: List<String>,
    selected: Int,
    onClickLabel: (String) -> String,
    firstGlyph: WhaleGlyph? = null,
    enabled: (Int) -> Boolean = { true },
    onSelect: (Int) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().holdsSwipe().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        labels.forEachIndexed { index, label ->
            val active = index == selected
            val able = enabled(index)
            val shape = GlassPalette.PillShape
            val press = remember { MutableInteractionSource() }
            // 可见胶囊约 32dp，排版占 40dp，热区由 Compose 补到 48dp；按下的反馈只画在胶囊里，见 [pressMark]。
            Box(
                Modifier.heightIn(min = WhaleDialogPolicy.SLOT_DP.dp)
                    .clickable(interactionSource = press, indication = null, enabled = able, role = Role.Tab, onClickLabel = onClickLabel(label)) { onSelect(index) }
                    .semantics { this.selected = active },
                contentAlignment = Alignment.Center,
            ) {
                val ink = if (active) GlassPalette.filterChipSelectedInk() else if (able) GlassPalette.Ink2 else GlassPalette.Ink3
                Row(
                    Modifier.pressMark(press, shape)
                        .background(if (active) GlassPalette.filterChipSelectedBg() else GlassPalette.filterChipBg())
                        .border(1.dp, if (active) GlassPalette.filterChipSelectedRim() else GlassPalette.filterChipRim(), shape)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (index == 0 && firstGlyph != null) WhaleGlyphIcon(firstGlyph, tint = ink, size = 12.dp)
                    Text(
                        label,
                        color = ink,
                        fontSize = WhaleType.Caption,
                        fontWeight = if (active) FontWeight(700) else FontWeight(500),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * 【第二波 5a】搜索框右侧的筛选胶囊：显示当前筛选，点开在下方浮出原来那排筛选胶囊
 * （同一组件、同一读屏语义），选中即收起。省掉页头一整行，首屏多露一行音色。（音色卡在 [VoiceCard]。）
 * 浮层是普通 Popup（独立小窗），实色表面 + 细描边 + 轻阴影，无任何模糊。
 */
@Composable
internal fun ModelFilterButton(
    selected: LibraryFilter,
    expanded: Boolean,
    onToggle: () -> Unit,
    onSelect: (LibraryFilter) -> Unit,
    onDismiss: () -> Unit,
) {
    FilterCapsule(
        label = selected.label,
        active = selected != LibraryFilter.ALL,
        expanded = expanded,
        stateDescription = "筛选：${selected.label}",
        onToggle = onToggle,
        onDismiss = onDismiss,
    ) { ModelFilterChips(selected, onSelect) }
}

/** 搜索框右边的胶囊和它点开的浮层：[label] 写现在选的是什么，选的不是默认的就换柔底。 */
@Composable
internal fun FilterCapsule(
    label: String,
    active: Boolean,
    expanded: Boolean,
    stateDescription: String,
    onToggle: () -> Unit,
    onDismiss: () -> Unit,
    panel: @Composable () -> Unit,
) {
    val said = stateDescription
    val shape = GlassPalette.PillShape
    val ink = if (active) GlassPalette.filterChipSelectedInk() else GlassPalette.Ink2
    val popupOffsetPx = with(androidx.compose.ui.platform.LocalDensity.current) { G.FILTER_POPUP_OFFSET_DP.dp.roundToPx() }
    Box {
        Row(
            Modifier
                .heightIn(min = G.FILTER_BUTTON_HEIGHT_DP.dp)
                .clip(shape)
                .background(if (active) GlassPalette.filterChipSelectedBg() else GlassPalette.filterChipBg())
                .border(1.dp, if (active) GlassPalette.filterChipSelectedRim() else GlassPalette.filterChipRim(), shape)
                .clickable(role = Role.Button, onClickLabel = if (expanded) "收起筛选" else "展开筛选", onClick = onToggle)
                .semantics { this.stateDescription = said }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(label, color = ink, fontSize = WhaleType.Caption, fontWeight = if (active) FontWeight(700) else FontWeight(500), maxLines = 1)
            FilterChevron(expanded = expanded, color = ink)
        }
        if (expanded) {
            androidx.compose.ui.window.Popup(
                alignment = Alignment.TopEnd,
                offset = androidx.compose.ui.unit.IntOffset(0, popupOffsetPx),
                onDismissRequest = onDismiss,
                properties = androidx.compose.ui.window.PopupProperties(focusable = true),
            ) {
                val corners = WhaleRadius.Large
                Box(
                    Modifier
                        .widthIn(max = G.FILTER_POPUP_MAX_WIDTH_DP.dp)
                        .materialShadow(12.dp, corners, GlassPalette.miniBarShadow())
                        .clip(corners)
                        .background(GlassPalette.sheetSurface())
                        .border(1.dp, GlassPalette.sheetRim(), corners)
                        // 每颗胶囊上下自带 4dp，这里再留 4dp。
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    panel()
                }
            }
        }
    }
}

/** 浮层里的一行开关：左边说是什么，整行都能点。 */
@Composable
internal fun ChoiceSwitch(title: String, note: String, on: Boolean, onChange: (Boolean) -> Unit) {
    val haptics = com.rvc.app.ui.design.rememberWhaleHaptics()
    val press = remember { MutableInteractionSource() }
    Row(
        Modifier.fillMaxWidth().heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp).clip(WhaleRadius.Small)
            .toggleable(value = on, interactionSource = press, indication = LocalIndication.current, role = Role.Switch) {
                haptics.toggled(it)
                onChange(it)
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = GlassPalette.Ink, fontSize = WhaleType.Callout)
            Text(note, color = GlassPalette.Ink3, fontSize = WhaleType.Micro)
        }
        Box(Modifier.clearAndSetSemantics { }) { GlassSwitch(on = on, press = press, onChange = null) }
    }
}

/** 筛选胶囊的小箭头：矢量笔画，不依赖字体回退的 Unicode 字形。 */
@Composable
private fun FilterChevron(expanded: Boolean, color: Color) {
    Spacer(Modifier.size(10.dp).drawCached(Chevron(expanded, color), ChevronDraw))
}

private data class Chevron(val up: Boolean, val ink: Color)

private val ChevronDraw: CacheDrawScope.(Chevron) -> DrawResult = { chevron ->
    val tip = size.height * if (chevron.up) .32f else .68f
    val foot = size.height - tip
    val path = Path().apply {
        moveTo(size.width * .15f, foot)
        lineTo(size.width * .5f, tip)
        lineTo(size.width * .85f, foot)
    }
    val stroke = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    onDrawBehind { drawPath(path, chevron.ink, style = stroke) }
}

/** 导入 / 下载的进度环：浅轨道 + 进度弧 + 居中的数字。卡片上和底部任务条里是同一枚。 */
@Composable
internal fun TaskRing(percent: Int, modifier: Modifier = Modifier) {
    val ink = GlassPalette.Primary
    val track = GlassPalette.primarySoft()
    Box(modifier.size(36.dp), contentAlignment = Alignment.Center) {
        Spacer(Modifier.matchParentSize().progressRing(rememberUpdatedState(percent), track, ink, 3.dp))
        Text("$percent", color = GlassPalette.Ink, fontSize = WhaleType.Micro, fontWeight = FontWeight(700), style = WhaleType.Tabular)
    }
}

/** 进度环：整圈轨道 + 从 12 点钟方向顺时针的进度弧，圆头笔画。[percent] 只在绘制阶段读。 */
private fun Modifier.progressRing(percent: State<Int>, track: Color, ink: Color, width: Dp): Modifier =
    drawCached(ProgressRing(percent, track, ink, width), ProgressRingDraw)

private data class ProgressRing(val percent: State<Int>, val track: Color, val ink: Color, val width: Dp)

private val ProgressRingDraw: CacheDrawScope.(ProgressRing) -> DrawResult = { ring ->
    val width = ring.width.toPx()
    val origin = Offset(width / 2f, width / 2f)
    val oval = Size(size.width - width, size.height - width)
    val base = Stroke(width)
    val done = Stroke(width, cap = StrokeCap.Round)
    onDrawBehind {
        drawArc(ring.track, startAngle = 0f, sweepAngle = 360f, useCenter = false, topLeft = origin, size = oval, style = base)
        val sweep = 360f * ring.percent.value.coerceIn(0, 100) / 100f
        drawArc(ring.ink, startAngle = -90f, sweepAngle = sweep, useCenter = false, topLeft = origin, size = oval, style = done)
    }
}

/**
 * 【第二波 5b】导入 / 下载期间底部迷你条切换为任务条：小进度环 + 任务名 + 阶段，可取消时给「取消」。
 * 与「当前音色」迷你条同尺寸、同材质（实色 + 描边 + 阴影，无模糊）；进度只按 5% 档位刷新。
 */
@Composable
internal fun LibraryTaskBar(task: LibraryTaskPolicy.Task, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val shape = WhaleRadius.Large
    Row(
        modifier.fillMaxWidth().height(G.MINI_BAR_HEIGHT_DP.dp)
            .materialShadow(12.dp, shape, GlassPalette.miniBarShadow())
            .clip(shape)
            .background(GlassPalette.miniBarBg())
            .materialEdge(shape, rim = 1.dp)
            .border(1.dp, GlassPalette.miniBarRim(), shape)
            .semantics(mergeDescendants = true) {
                progressBarRangeInfo = ProgressBarRangeInfo(task.percent / 100f, 0f..1f)
                liveRegion = LiveRegionMode.Polite
            }
            .padding(start = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TaskRing(task.percent)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(task.title, color = GlassPalette.Ink, fontSize = WhaleType.Body, fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(task.detail, color = GlassPalette.Ink2, fontSize = WhaleType.Micro, style = WhaleType.Tabular, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (task.cancellable) ModelActionPill("取消", onClick = onCancel)
        Spacer(Modifier.width(8.dp))
    }
}

/** 内嵌在网格里的虚线「导入音色」卡，支持 .pth / .index / .zip。 */
@Composable
internal fun ImportModelTile(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val corner = GlassPalette.coverCardRadius().dp
    val shape = RoundedCornerShape(corner)
    val dash = GlassPalette.libraryImportTileDash()
    Row(
        modifier.fillMaxWidth().heightIn(min = G.VOICE_CARD_MIN_HEIGHT_DP.dp).clip(shape)
            .background(GlassPalette.libraryImportTileBg())
            .drawCached(DashedRim(corner, dash), DashedRimDraw)
            .clickable(role = Role.Button, onClickLabel = "导入音色", onClick = onClick)
            .padding(start = 8.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(G.TOUCH_TARGET_DP.dp), contentAlignment = Alignment.Center) {
            WhaleGlyphIcon(WhaleGlyph.PLUS, tint = GlassPalette.libraryImportTileInk(), size = 20.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("导入音色", color = GlassPalette.libraryImportTileInk(), fontSize = WhaleType.Headline, fontWeight = FontWeight(700))
            Text(".pth / .index / .zip，本机转换，不上传", color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
        }
    }
}

private data class DashedRim(val corner: Dp, val ink: Color)

private val DashedRimDraw: CacheDrawScope.(DashedRim) -> DrawResult = { rim ->
    val width = 1.5.dp.toPx()
    val origin = Offset(width / 2f, width / 2f)
    val frame = Size(size.width - width, size.height - width)
    val radius = CornerRadius(rim.corner.toPx() - width / 2f)
    val dashes = Stroke(width, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())))
    onDrawBehind { drawRoundRect(rim.ink, topLeft = origin, size = frame, cornerRadius = radius, style = dashes) }
}

/**
 * 页面底部悬浮的「当前音色」迷你条（位于液态玻璃底栏上方）。
 * ▶/■ 绑定真实试听状态；「音色参数」打开底部弹层，滑块实时作用于引擎。
 */
@Composable
internal fun CurrentVoiceMiniBar(
    vm: RvcViewModel,
    role: RoleInfo,
    avatarRevision: Long,
    running: Boolean,
    onTogglePreview: () -> Unit,
    onOpenParams: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = WhaleRadius.Large
    val name = voiceDisplayName(role.name)
    Row(
        modifier.fillMaxWidth().height(G.MINI_BAR_HEIGHT_DP.dp)
            .materialShadow(12.dp, shape, GlassPalette.miniBarShadow())
            .clip(shape)
            .background(GlassPalette.miniBarBg())
            .materialEdge(shape, rim = 1.dp)
            .border(1.dp, GlassPalette.miniBarRim(), shape)
            .padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoleAvatarView(name, role.dir, size = 40.dp, corner = 12.dp, revision = avatarRevision)
        Spacer(Modifier.width(10.dp))
        // 两行：音色名 + 状态。「当前音色」四个字只留给读屏，看得见的地方头像和名字已经说明了。
        // T-119：状态里带上当前音调，右侧参数入口收成图标，长音色名多出约 30dp。
        val key by vm.debugKey.collectAsStateWithLifecycle()
        val pitch = if (role.pitched) "音调 ${BusHomeCopy.signed(VoiceParamText.parseKey(key))}" else "没有音高"
        val status = if (running) "试听中 · $pitch" else pitch
        Column(
            Modifier.weight(1f).semantics(mergeDescendants = true) { contentDescription = "当前音色：$name，$status" },
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(name, color = GlassPalette.Ink, fontSize = WhaleType.Body, fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                status,
                color = if (running) GlassPalette.PrimaryInk else GlassPalette.Ink2,
                fontSize = WhaleType.Micro,
                style = WhaleType.Tabular,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            Modifier.size(G.TOUCH_TARGET_DP.dp).clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = "调节音色参数", onClick = onOpenParams),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painter = rememberVectorPainter(MiuixIcons.Tune), contentDescription = "音色参数", tint = GlassPalette.Ink2, modifier = Modifier.size(20.dp))
        }
        Box(
            Modifier.size(G.TOUCH_TARGET_DP.dp).clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = if (running) "停止试听" else "开始试听", onClick = onTogglePreview)
                .semantics {
                    contentDescription = if (running) "停止实时试听：$name" else "开始实时试听：$name"
                    stateDescription = if (running) "试听中" else "未试听"
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(G.PLAY_BUTTON_VISUAL_DP.dp).clip(CircleShape)
                    .background(if (running) GlassPalette.libraryPlayingButtonBg() else GlassPalette.primarySoft())
                    .clearAndSetSemantics { },
                contentAlignment = Alignment.Center,
            ) {
                WhaleGlyphIcon(
                    if (running) WhaleGlyph.STOP else WhaleGlyph.PLAY,
                    tint = if (running) GlassPalette.libraryPlayingButtonInk() else GlassPalette.Primary,
                    size = 16.dp,
                )
            }
        }
    }
}

/**
 * 音色参数底部弹层（模态）：5 个滑块调用 ViewModel 的实时接口，拖动时不停机。
 * 【第四波 7a】改用统一骨架 WhaleSheet：拖动把手下拉关闭 +「完成」，内容不嵌套滚动；
 * 只用系统暗化，进场与拖动只在渲染层位移，不做任何模糊。
 */
@Composable
internal fun VoiceParamsSheet(vm: RvcViewModel, roleName: String, onDismiss: () -> Unit) {
    val keyText by vm.debugKey.collectAsStateWithLifecycle()
    val rmsText by vm.debugRms.collectAsStateWithLifecycle()
    val idxText by vm.debugIdx.collectAsStateWithLifecycle()
    val protText by vm.debugProt.collectAsStateWithLifecycle()
    val formantText by vm.debugFormant.collectAsStateWithLifecycle()
    val keyValue = VoiceParamText.parseKey(keyText).toFloat()
    val rmsValue = VoiceParamText.parse(rmsText, com.rvc.app.nativeengine.VoiceParamDefaults.RMS_MIX)
    val idxValue = VoiceParamText.parse(idxText, com.rvc.app.nativeengine.VoiceParamDefaults.INDEX_RATE)
    val protValue = VoiceParamText.parse(protText, com.rvc.app.nativeengine.VoiceParamDefaults.PROTECT)
    val formantValue = VoiceParamText.parse(formantText, com.rvc.app.nativeengine.VoiceParamDefaults.FORMANT)
    val pitchLimit = com.rvc.app.nativeengine.VoiceParamDefaults.PITCH_LIMIT
    val formantLimit = com.rvc.app.nativeengine.VoiceParamDefaults.FORMANT_LIMIT
    val voice = vm.currentVoice()
    WhaleSheet(
        title = "音色参数 · ${voiceDisplayName(roleName)}",
        subtitle = "拖动马上生效",
        onDismiss = onDismiss,
        // 五根滑杆加「恢复默认」在小屏、横屏或大字号下放不下一屏，要能滚到底。
        scrollable = true,
        grouped = false,
    ) {
        // T-111：名称在左、当前值靠右对齐（等宽数字），拖动时数字原地变化，不再夹在说明文字里左右移动。
        // 名称、单位与总线首页的参数行同一套（BusHomeCopy），说明只写拖动后听起来会怎样。
        // T-133：对这个音色不起作用的参数不给滑杆，说明原因（零假按钮）。
        if (voice?.pitched != false) {
            WhaleParamLine("音调", BusHomeCopy.signed(keyValue.toInt()), note = "半音，正数更高")
            WhaleSlider("音调", keyValue, "${BusHomeCopy.signed(keyValue.toInt())} 半音", -pitchLimit..pitchLimit, { vm.setDebugKey(VoiceParamText.format(it, 0)) }, step = 1f)
        } else {
            WhaleParamLine("音调", IDLE_PARAM, note = "这个音色不能移调，语调由它自己决定")
        }
        // T-133：声道粗细。作用在合成好的声音上，和音高无关，没有音高的模型也能用。
        WhaleParamLine("共振峰", BusHomeCopy.signedHundredths(formantValue), note = "声道粗细，正数更细更亮")
        WhaleSlider("共振峰", formantValue, "${BusHomeCopy.signedHundredths(formantValue)} 半音", -formantLimit..formantLimit, { vm.setDebugFormant(VoiceParamText.formant(it)) }, step = VoiceParamText.FORMANT_STEP)
        WhaleParamLine("音量比", BusHomeCopy.percent(rmsValue), note = "越低越跟着你的轻重")
        WhaleSlider("音量比", rmsValue, BusHomeCopy.percent(rmsValue), 0f..1f, { vm.setDebugRms(VoiceParamText.format(it)) }, step = .01f)
        if (voice?.indexed != false) {
            WhaleParamLine("音色度", BusHomeCopy.percent(idxValue), note = "越高越像这个音色")
            WhaleSlider("音色度", idxValue, BusHomeCopy.percent(idxValue), 0f..1f, { vm.setDebugIdx(VoiceParamText.format(it)) }, step = .01f)
            WhaleParamLine("辅音保护", VoiceParamText.format(protValue), note = "越小保护越强，0.50 = 关闭")
            WhaleSlider("辅音保护", protValue, VoiceParamText.format(protValue), 0f..0.5f, { vm.setDebugProt(VoiceParamText.format(it)) }, step = .01f)
        } else {
            WhaleParamLine("音色度", IDLE_PARAM, note = "没有索引文件，导入时选上 .index 才有")
            WhaleParamLine("辅音保护", IDLE_PARAM, note = "有索引文件时才起作用")
        }
        WhaleButton("恢复默认", onClick = { vm.resetVoiceParams() }, tier = WhaleButtonTier.SMALL)
    }
}

/** 「导入音色」的格式选择：每个入口都直接拉起系统文件选择器。 */
@Composable
internal fun ImportChooserDialog(onPth: () -> Unit, onZip: () -> Unit, onBatch: () -> Unit, onDismiss: () -> Unit) {
    WhaleDialog(
        title = "导入音色",
        message = "支持 RVC 和 Applio，只在本机转换，不会上传。",
        onDismissRequest = onDismiss,
        secondary = WhaleDialogAction("取消", onClick = onDismiss),
    ) {
        WhaleButton("选 .pth 文件", onClick = { onDismiss(); onPth() }, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE)
        WhaleButton("选 .zip 压缩包", onClick = { onDismiss(); onZip() }, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE)
        WhaleButton(
            "一次选多个",
            onClick = { onDismiss(); onBatch() },
            Modifier.fillMaxWidth(),
            tier = WhaleButtonTier.LARGE,
            style = WhaleButtonStyle.TONAL,
        )
    }
}

/**
 * 卡片 ⋯ / 长按菜单：体检结果 / 放一张自己的图片 / 去掉这张图片 / 重命名 / 编辑分类标签 / 删除音色。
 * 删除当前激活模型时沿用 ViewModel 的删除事务：先停止试听与注入，再切到下一个可用模型。
 */
@Composable
internal fun RoleCardMenuDialog(
    role: RoleInfo,
    isCurrent: Boolean,
    tags: Set<String>,
    onDismiss: () -> Unit,
    onChangeCover: () -> Unit,
    /** 放过自己的图片（cover_custom.webp）才显示「去掉这张图片」（零假按钮）。 */
    hasCustomCover: Boolean = false,
    onRestoreCover: () -> Unit = {},
    onRename: (String, (Boolean) -> Unit) -> Unit,
    onSetTags: (Set<String>) -> Unit,
    onDelete: () -> Unit,
    /** T-116：末级 FP32 附图状态；null = 不展示（开发者选项未解锁，或还在检查）。 */
    tail19: com.rvc.app.nativeengine.Tail19Status? = null,
    onBuildTail19: () -> Unit = {},
    onShowPassport: () -> Unit = {},
) {
    var confirmDel by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf(role.name) }
    var savingName by remember { mutableStateOf(false) }
    var editedTags by remember(tags) { mutableStateOf(tags) }
    val isDiskRole = role.modelId.startsWith("disk:")
    val developer by DeveloperMode.unlocked.collectAsStateWithLifecycle()
    WhaleDialog(
        title = voiceDisplayName(role.name),
        message = listOfNotNull("正在使用".takeIf { isCurrent }, "ID ${role.modelId.removePrefix("disk:")}".takeIf { developer }).joinToString(" · ").ifEmpty { null },
        onDismissRequest = onDismiss,
        secondary = WhaleDialogAction("关闭", onClick = onDismiss),
    ) {
        val fieldShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
        role.recipe?.let { Text("调色盘调出来的：${it.brief()}", color = GlassPalette.Ink2, fontSize = WhaleType.Caption) }
        if (role.passport != null) {
            WhaleButton("体检结果", onClick = { onDismiss(); onShowPassport() }, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.TONAL)
        }
        WhaleButton(if (hasCustomCover) "换一张图片" else "放一张自己的图片", onClick = { onDismiss(); onChangeCover() }, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE)
        if (hasCustomCover) {
            WhaleButton(
                "去掉这张图片",
                onClick = { onDismiss(); onRestoreCover() },
                Modifier.fillMaxWidth(),
                tier = WhaleButtonTier.LARGE,
                style = WhaleButtonStyle.TONAL,
            )
        }

        if (!isDiskRole) {
            Text("重命名", color = GlassPalette.Ink2, fontSize = WhaleType.Caption, fontWeight = FontWeight(600))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    modifier = Modifier.weight(1f).heightIn(min = WhaleButtonTier.MEDIUM.visualDp.dp).clip(fieldShape)
                        .background(GlassPalette.SurfaceAlt)
                        .padding(horizontal = 10.dp, vertical = 10.dp)
                        .semantics { contentDescription = "新名称" },
                    singleLine = true,
                    textStyle = TextStyle(color = GlassPalette.Ink, fontSize = WhaleType.Callout),
                )
                val canSave = !savingName && newName.isNotBlank() && newName.trim() != role.name
                if (canSave || savingName) {
                    WhaleButton(
                        if (savingName) "保存中…" else "保存",
                        onClick = {
                            if (!savingName) {
                                savingName = true
                                onRename(newName) { savingName = false }
                            }
                        },
                        tier = WhaleButtonTier.MEDIUM,
                        style = WhaleButtonStyle.TONAL,
                    )
                }
            }
        }

        Text("分类标签", color = GlassPalette.Ink2, fontSize = WhaleType.Caption, fontWeight = FontWeight(600))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RoleTags.EDITABLE.forEach { tag ->
                val on = tag in editedTags
                val chipShape = GlassPalette.PillShape
                val press = remember { MutableInteractionSource() }
                // 可见胶囊约 32dp，排版占 40dp，热区由 Compose 补到 48dp。
                Box(
                    Modifier.heightIn(min = WhaleDialogPolicy.SLOT_DP.dp)
                        .clickable(interactionSource = press, indication = null, role = Role.Checkbox, onClickLabel = if (on) "移除标签$tag" else "添加标签$tag") {
                            val next = if (on) editedTags - tag else editedTags + tag
                            editedTags = next
                            onSetTags(next)
                        }
                        .semantics { stateDescription = if (on) "已选" else "未选" },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.pressMark(press, chipShape)
                            .background(if (on) GlassPalette.filterChipSelectedBg() else GlassPalette.filterChipBg())
                            .border(1.dp, if (on) GlassPalette.filterChipSelectedRim() else GlassPalette.filterChipRim(), chipShape)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (on) WhaleGlyphIcon(WhaleGlyph.CHECK, tint = GlassPalette.filterChipSelectedInk(), size = 12.dp)
                            Text(tag, color = if (on) GlassPalette.filterChipSelectedInk() else GlassPalette.Ink2,
                                fontSize = WhaleType.Caption, fontWeight = FontWeight(if (on) 700 else 500))
                        }
                    }
                }
            }
        }

        // 只在开发者选项解锁后出现；五级模板只说明原因，不给点了没用的按钮。
        when (tail19) {
            is com.rvc.app.nativeengine.Tail19Status.Missing -> WhaleButton(
                "用原来的 .pth 生成高精度文件",
                onClick = { onDismiss(); onBuildTail19() },
                Modifier.fillMaxWidth(),
                tier = WhaleButtonTier.LARGE,
                style = WhaleButtonStyle.TONAL,
            )
            is com.rvc.app.nativeengine.Tail19Status.Ready ->
                Text("高精度文件已备好", color = GlassPalette.Ink3, fontSize = WhaleType.Caption)
            is com.rvc.app.nativeengine.Tail19Status.Unsupported ->
                Text(tail19.reason, color = GlassPalette.Ink3, fontSize = WhaleType.Caption)
            else -> Unit
        }

        if (isDiskRole) {
            Text("这个音色在手机存储里，改名或删除请用文件管理器", color = GlassPalette.Ink3, fontSize = WhaleType.Caption)
        } else {
            if (isCurrent && confirmDel) {
                Text("正在用这个音色，删除时会先停下变声，再换到下一个音色。",
                    color = GlassPalette.WarnInk, fontSize = WhaleType.Caption)
            }
            WhaleButton(
                if (confirmDel) "再次点击确认删除" else "删除这个音色",
                onClick = {
                    if (!confirmDel) confirmDel = true
                    else { onDelete(); onDismiss() }
                },
                Modifier.fillMaxWidth(),
                tier = WhaleButtonTier.LARGE,
                style = WhaleButtonStyle.DANGER,
                onClickLabel = if (confirmDel) "确认删除" else "删除这个音色",
            )
        }
    }
}
