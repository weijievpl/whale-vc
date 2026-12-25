/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Tune

/**
 * 模型库旗舰视觉（PR-D2b）的 UI 组件：标题、筛选胶囊、搜索框、双列封面卡、
 * 虚线导入卡、底部「当前音色」迷你条、音色参数底部弹层与卡片 ⋯ 菜单。
 *
 * 红线：
 *  - 颜色只取 GlassPalette 的模型库 token（浅色/深色各一套）；
 *  - 不使用任何离屏模糊与背景捕获（120Hz 红线，见 ModelLibraryUiGuardTest）；
 *  - 零假按钮：每个可点元素都对应真实动作，▶/■ 绑定 ViewModel 的真实运行态。
 */

private val G = ModelLibraryGeometry

/**
 * 【第一波 2】音色库页头：与总线 / 机架 / 设置共用 [WhalePageHeader]（28sp 标题 + 状态胶囊），
 * 标题与底栏「音色」对应为「音色库」；数量并入副标题，右侧放与其它页同一颗通道状态胶囊。
 */
@Composable
internal fun ModelLibraryHeader(count: Int, countLabel: String, trailing: @Composable () -> Unit = {}) {
    WhalePageHeader(
        title = "音色库",
        subtitle = "共 $count 个$countLabel",
        trailing = trailing,
    )
}

/** 圆角搜索框；[onSearch] 非空时键盘回车触发搜索（魔搭），否则为本地实时过滤。 */
@Composable
internal fun ModelSearchField(
    value: String,
    onValue: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    onSearch: (() -> Unit)? = null,
) {
    val shape = WhaleRadius.Medium
    BasicTextField(
        value = value,
        onValueChange = onValue,
        // 与右侧筛选胶囊等高（48dp），同一行上下边缘对齐；文字由 decorationBox 的 Row 竖直居中。
        modifier = modifier.fillMaxWidth().heightIn(min = G.FILTER_BUTTON_HEIGHT_DP.dp).clip(shape).background(GlassPalette.searchFieldBg())
            .border(1.dp, GlassPalette.searchFieldRim(), shape)
            .padding(horizontal = 16.dp)
            .semantics { contentDescription = hint },
        singleLine = true,
        textStyle = TextStyle(color = GlassPalette.Ink, fontSize = WhaleType.Callout),
        keyboardOptions = KeyboardOptions(imeAction = if (onSearch != null) ImeAction.Search else ImeAction.Done),
        keyboardActions = KeyboardActions(onSearch = { onSearch?.invoke() }),
        decorationBox = { inner ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                WhaleGlyphIcon(WhaleGlyph.SEARCH, tint = GlassPalette.Ink3, size = 16.dp)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text(hint, Modifier.clearAndSetSemantics { }, color = GlassPalette.Ink3, fontSize = WhaleType.Callout, maxLines = 1)
                    inner()
                }
            }
        },
    )
}

/** 分类筛选胶囊：全部 / 男声 / 女声 / 角色 / 全音域 / 最近使用。 */
@Composable
internal fun ModelFilterChips(selected: LibraryFilter, onSelect: (LibraryFilter) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LibraryFilter.entries.forEach { filter ->
            val active = filter == selected
            val shape = GlassPalette.PillShape
            // 可见胶囊约 32dp，外层热区补足到 48dp（与角色菜单里的标签胶囊同一写法）。
            Box(
                Modifier.heightIn(min = G.TOUCH_TARGET_DP.dp)
                    .clickable(role = Role.Tab, onClickLabel = "筛选${filter.label}") { onSelect(filter) }
                    .semantics { this.selected = active },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.clip(shape)
                        .background(if (active) GlassPalette.filterChipSelectedBg() else GlassPalette.filterChipBg())
                        .border(1.dp, if (active) GlassPalette.filterChipSelectedRim() else GlassPalette.filterChipRim(), shape)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(
                        filter.label,
                        color = if (active) GlassPalette.filterChipSelectedInk() else GlassPalette.Ink2,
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
 * （同一组件、同一读屏语义），选中即收起。省掉页头一整行，首屏多露一行封面。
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
    val active = selected != LibraryFilter.ALL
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
                .semantics { stateDescription = "筛选：${selected.label}" }
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(selected.label, color = ink, fontSize = WhaleType.Caption, fontWeight = if (active) FontWeight(700) else FontWeight(500), maxLines = 1)
            FilterChevron(expanded = expanded, color = ink)
        }
        if (expanded) {
            androidx.compose.ui.window.Popup(
                alignment = Alignment.TopEnd,
                offset = androidx.compose.ui.unit.IntOffset(0, popupOffsetPx),
                onDismissRequest = onDismiss,
                properties = androidx.compose.ui.window.PopupProperties(focusable = true),
            ) {
                val panel = WhaleRadius.Large
                Box(
                    Modifier
                        .widthIn(max = G.FILTER_POPUP_MAX_WIDTH_DP.dp)
                        .materialShadow(12.dp, panel, GlassPalette.miniBarShadow())
                        .clip(panel)
                        .background(GlassPalette.sheetSurface())
                        .border(1.dp, GlassPalette.sheetRim(), panel)
                        // 胶囊自带 48dp 热区，上下只留 4dp，浮层高度与改版前一致。
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    ModelFilterChips(selected, onSelect)
                }
            }
        }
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

/** 卡片右下角 ▶/■ 的真实状态与动作。 */
internal data class CoverPreviewButton(
    val icon: LibraryPreviewPolicy.Icon,
    val description: String,
    val onClick: () -> Unit,
)

/**
 * 双列方形圆角封面卡。点卡片本体执行 [onClick]（切换音色 / 打开详情），长按与右上角 ⋯ 打开菜单，
 * 右下角 ▶/■ 切换并启停实时试听。选中态：主色描边 + 左上角勾选徽标 + 名称下方「使用中」。
 */
@Composable
internal fun ModelCoverCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
    onClickLabel: String,
    cover: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
    subtitleWarn: Boolean = false,
    onMenu: (() -> Unit)? = null,
    preview: CoverPreviewButton? = null,
    /** 【第二波 5b】未安装内置音色的唯一主操作「下载」（与点卡片同一动作）。 */
    onDownload: (() -> Unit)? = null,
    /** 【第二波 5b】下载中：按 5% 档位的进度；非 null 时封面压暗并显示进度环与百分比。 */
    progress: Int? = null,
    /** 已安装（内置音色）：左上角同样显示勾选徽标，与 ▶ 一起表示「已在本机，可直接试听」。 */
    installed: Boolean = false,
    /** 副标题行数上限；内置 / 我的模型传 1，保证双列卡片绝对等高。 */
    subtitleLines: Int = 2,
    /** 未下载内置音色的下载前试听（封面左下角）；与右下角的下载键各占 48dp 热区，互不误触。 */
    audition: CoverAuditionButton? = null,
    /** 副标题下面的一句说明；固定占两行，同一排卡片长短不一也等高。 */
    note: String? = null,
) {
    // 外框与封面隔 8dp 内边距同心；工程皮肤两者一起收紧，不再是一排仪器卡里混进大圆角。
    val cardShape = RoundedCornerShape(GlassPalette.coverCardRadius().dp)
    val coverShape = RoundedCornerShape(GlassPalette.coverRadius().dp)
    val rim = if (selected) 2.dp else 1.dp
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier.fillMaxWidth().clip(cardShape)
            .background(GlassPalette.libraryCardSurface())
            .materialEdge(cardShape, rim)
            .border(
                width = rim,
                color = if (selected) GlassPalette.librarySelectedRim() else GlassPalette.libraryCardRim(),
                shape = cardShape,
            )
            .materialPress(cardShape, interaction, rim)
            .combinedClickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClickLabel = onClickLabel,
                onLongClick = onMenu,
                onLongClickLabel = if (onMenu != null) "更多操作" else null,
                onClick = onClick,
            )
            .semantics {
                this.selected = selected
                if (selected) stateDescription = "使用中"
                else if (progress != null) stateDescription = "下载中 $progress%"
                else if (installed) stateDescription = "已安装"
            }
            .padding(8.dp),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(G.COVER_ASPECT_RATIO).clip(coverShape)) {
            cover(Modifier.fillMaxSize())
            // 封面内沿一道细边：白底头像不融进白卡，黑底头像不融进黑卡，也压住裁切毛边。
            Spacer(Modifier.matchParentSize().border(1.dp, GlassPalette.libraryCoverEdge(), coverShape))
            if (selected || installed) {
                Box(
                    Modifier.align(Alignment.TopStart).padding(8.dp).size(24.dp).clip(CircleShape)
                        .background(GlassPalette.librarySelectedBadgeBg())
                        .clearAndSetSemantics { },
                    contentAlignment = Alignment.Center,
                ) {
                    WhaleGlyphIcon(WhaleGlyph.CHECK, tint = GlassPalette.librarySelectedBadgeInk(), size = 14.dp)
                }
            }
            if (onMenu != null) {
                CoverRoundButton(
                    glyph = WhaleGlyph.MORE,
                    visualSize = G.MENU_BUTTON_VISUAL_DP,
                    background = GlassPalette.libraryMenuButtonBg(),
                    ink = GlassPalette.libraryCoverButtonInk(),
                    description = "更多操作：$title",
                    onClick = onMenu,
                    modifier = Modifier.align(Alignment.TopEnd),
                )
            }
            if (preview != null) {
                val stop = preview.icon == LibraryPreviewPolicy.Icon.STOP
                CoverRoundButton(
                    glyph = if (stop) WhaleGlyph.STOP else WhaleGlyph.PLAY,
                    visualSize = G.PLAY_BUTTON_VISUAL_DP,
                    background = if (stop) GlassPalette.libraryPlayingButtonBg() else GlassPalette.libraryPlayButtonBg(),
                    ink = if (stop) GlassPalette.libraryPlayingButtonInk() else GlassPalette.libraryCoverButtonInk(),
                    description = preview.description,
                    onClick = preview.onClick,
                    modifier = Modifier.align(Alignment.BottomEnd),
                )
            }
            if (audition != null && progress == null) {
                CoverAuditionChip(audition, Modifier.align(Alignment.BottomStart))
            }
            if (progress != null) {
                // 下载中：封面压暗 + 进度环 + 百分比（只随 5% 档位变化重绘这一张卡）。
                Box(
                    Modifier.matchParentSize().background(GlassPalette.libraryCoverDim()).clearAndSetSemantics { },
                    contentAlignment = Alignment.Center,
                ) {
                    CoverProgressRing(progress)
                }
            } else if (onDownload != null) {
                CoverDownloadButton(
                    description = "下载：$title",
                    onClick = onDownload,
                    modifier = Modifier.align(Alignment.BottomEnd),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            title,
            Modifier.padding(horizontal = 4.dp),
            color = GlassPalette.Ink,
            fontSize = WhaleType.Body,
            fontWeight = FontWeight(700),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            if (selected) "使用中" else subtitle,
            Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            color = when {
                selected -> GlassPalette.PrimaryInk
                subtitleWarn -> GlassPalette.WarnInk
                else -> GlassPalette.Ink3
            },
            fontSize = WhaleType.Micro,
            fontWeight = if (selected) FontWeight(700) else FontWeight(500),
            // 下载中的副标题带百分比：等宽数字，跳档时整行不抖。
            style = WhaleType.Tabular,
            maxLines = subtitleLines,
            overflow = TextOverflow.Ellipsis,
        )
        if (note != null) Text(
            note,
            Modifier.padding(horizontal = 4.dp),
            color = GlassPalette.Ink2,
            fontSize = WhaleType.Micro,
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 封面上的圆形按钮：视觉圆 [visualSize]，触控区不小于 48dp。 */
@Composable
private fun CoverRoundButton(
    glyph: WhaleGlyph,
    visualSize: Float,
    background: Color,
    ink: Color,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier.size(G.TOUCH_TARGET_DP.dp)
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(visualSize.dp).clip(CircleShape).background(background).clearAndSetSemantics { },
            contentAlignment = Alignment.Center,
        ) {
            WhaleGlyphIcon(glyph, tint = ink, size = (visualSize * 0.5f).dp)
        }
    }
}

/** 下载前试听按钮的状态：[active] 这张卡正在取音频或播放；[progress] 由按钮自己定时去取。 */
internal data class CoverAuditionButton(
    val active: Boolean,
    val playing: Boolean,
    val progress: () -> Float,
    val description: String,
    /** 封面上的短字：听的是原声还是转换结果，点之前就看得到。 */
    val label: String,
    val onClick: () -> Unit,
)

/** 试听进度多久取一次：一段试听十秒上下，走一格 1% 大约要一百毫秒。 */
private const val AUDITION_POLL_MS = 50L

/**
 * 封面左下角的下载前试听：平时是轻盈的「▶ 听原声 / 听转换」小胶囊；取音频 / 播放中变成 ■ + 环形进度。
 * 48dp 热区。进度每秒取十几次（取一次要跨进程问播放器，不能每帧都问），走满一格才重画这枚圆环，不重组卡片。
 */
@Composable
private fun CoverAuditionChip(button: CoverAuditionButton, modifier: Modifier = Modifier) {
    val ink = GlassPalette.libraryCoverButtonInk()
    val percent = remember(button.active) { mutableIntStateOf(0) }
    if (button.active) LaunchedEffect(percent) {
        while (true) {
            // 界面看不见时帧时钟是停的，这里也就跟着停。
            withFrameNanos { percent.intValue = (button.progress() * 100f).toInt() }
            delay(AUDITION_POLL_MS)
        }
    }
    Box(
        modifier.heightIn(min = G.TOUCH_TARGET_DP.dp).widthIn(min = G.TOUCH_TARGET_DP.dp)
            .clickable(role = Role.Button, onClickLabel = button.description, onClick = button.onClick)
            .semantics {
                contentDescription = button.description
                stateDescription = when {
                    button.playing -> "试听中"
                    button.active -> "正在加载试听"
                    else -> "未试听"
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (button.active) {
            val track = GlassPalette.libraryProgressTrack()
            val playingInk = GlassPalette.libraryPlayingButtonInk()
            Box(
                Modifier.size(G.PLAY_BUTTON_VISUAL_DP.dp).clip(CircleShape).background(GlassPalette.libraryPlayingButtonBg())
                    .progressRing(percent, track, playingInk, 2.dp)
                    .clearAndSetSemantics { },
                contentAlignment = Alignment.Center,
            ) {
                WhaleGlyphIcon(WhaleGlyph.STOP, tint = playingInk, size = 14.dp)
            }
        } else {
            Row(
                Modifier.height(30.dp).clip(GlassPalette.PillShape).background(GlassPalette.libraryPlayButtonBg())
                    .padding(horizontal = 12.dp).clearAndSetSemantics { },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                WhaleGlyphIcon(WhaleGlyph.PLAY, tint = ink, size = 12.dp)
                Text(button.label, color = ink, fontSize = WhaleType.Micro, fontWeight = FontWeight(700), maxLines = 1)
            }
        }
    }
}

/** 【第二波 5b】封面右下角的「下载」按钮：视觉圆 + 48dp 触控区，矢量下载箭头（不依赖字体回退）。 */
@Composable
private fun CoverDownloadButton(description: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val ink = GlassPalette.libraryCoverButtonInk()
    Box(
        modifier.size(G.TOUCH_TARGET_DP.dp)
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(G.PLAY_BUTTON_VISUAL_DP.dp).clip(CircleShape).background(GlassPalette.libraryPlayButtonBg()).clearAndSetSemantics { },
            contentAlignment = Alignment.Center,
        ) {
            Spacer(
                Modifier.size(16.dp).drawBehind {
                    val w = size.width
                    val h = size.height
                    val sw = 1.8.dp.toPx()
                    val cap = StrokeCap.Round
                    drawLine(ink, Offset(w * .5f, h * .12f), Offset(w * .5f, h * .62f), sw, cap = cap)
                    drawLine(ink, Offset(w * .28f, h * .42f), Offset(w * .5f, h * .64f), sw, cap = cap)
                    drawLine(ink, Offset(w * .72f, h * .42f), Offset(w * .5f, h * .64f), sw, cap = cap)
                    drawLine(ink, Offset(w * .18f, h * .88f), Offset(w * .82f, h * .88f), sw, cap = cap)
                },
            )
        }
    }
}

/** 【第二波 5b】封面上的下载进度环：半透明轨道 + 进度弧 + 居中百分比。 */
@Composable
private fun CoverProgressRing(percent: Int) {
    val ink = GlassPalette.libraryCoverButtonInk()
    val track = GlassPalette.libraryProgressTrack()
    Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
        Spacer(Modifier.matchParentSize().progressRing(rememberUpdatedState(percent), track, ink, 4.dp))
        Text("$percent%", color = ink, fontSize = WhaleType.Body, fontWeight = FontWeight(700), style = WhaleType.Tabular)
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
            .padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val ink = GlassPalette.Primary
        val track = GlassPalette.primarySoft()
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            Spacer(Modifier.matchParentSize().progressRing(rememberUpdatedState(task.percent), track, ink, 3.dp))
            Text("${task.percent}", color = GlassPalette.Ink, fontSize = WhaleType.Micro, fontWeight = FontWeight(700), style = WhaleType.Tabular)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(task.title, color = GlassPalette.Ink, fontSize = WhaleType.Body, fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(task.detail, color = GlassPalette.Ink2, fontSize = WhaleType.Micro, style = WhaleType.Tabular, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (task.cancellable) ModelActionPill("取消", onClick = onCancel)
        Spacer(Modifier.width(8.dp))
    }
}

/**
 * 内置模型的真实封面：HTTPS 下载 + 内存 / 磁盘缓存（[CoverImageLoader]）。
 * 加载中只铺琉璃底板，没有封面或加载失败才换成默认插画（T-119）。
 * 解码只在 IO 线程；内存命中时首帧直接出图，滚动不闪。
 */
@Composable
internal fun RemoteCoverView(name: String, coverUrl: String?, modifier: Modifier, decodeSize: Dp = 220.dp) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val targetPx = with(androidx.compose.ui.platform.LocalDensity.current) { decodeSize.roundToPx().coerceAtLeast(24) }
    var settled by remember(coverUrl, targetPx) { mutableStateOf(coverUrl == null) }
    // 查内存也要先校验地址、算一次 SHA-256：同一张封面只查一次。目录换了图（地址变了）就从头取，不留着旧图。
    val bitmap by key(coverUrl, targetPx) {
        produceState(remember { CoverImageLoader.peek(coverUrl, targetPx)?.asImageBitmap() }) {
            if (value == null && coverUrl != null) value = CoverImageLoader.load(context, coverUrl, targetPx)?.asImageBitmap()
            settled = true
        }
    }
    val image = bitmap
    if (image != null) {
        androidx.compose.foundation.Image(
            bitmap = image,
            contentDescription = "$name 的封面",
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            modifier = modifier,
        )
    } else if (settled) {
        AstraArtwork(AstraArt.forVoice(name), modifier)
    } else {
        ArtworkPlate(name, modifier)
    }
}

/** 内嵌在网格里的虚线「导入音色」卡，支持 .pth / .index / .zip。 */
@Composable
internal fun ImportModelTile(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val corner = GlassPalette.coverCardRadius().dp
    val shape = RoundedCornerShape(corner)
    val dash = GlassPalette.libraryImportTileDash()
    Column(
        modifier.fillMaxWidth().clip(shape)
            .background(GlassPalette.libraryImportTileBg())
            .drawCached(DashedRim(corner, dash), DashedRimDraw)
            .clickable(role = Role.Button, onClickLabel = "导入音色", onClick = onClick)
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(G.COVER_ASPECT_RATIO), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                WhaleGlyphIcon(WhaleGlyph.PLUS, tint = GlassPalette.libraryImportTileInk(), size = 32.dp)
                Spacer(Modifier.height(8.dp))
                Text("导入音色", color = GlassPalette.libraryImportTileInk(), fontSize = WhaleType.Body, fontWeight = FontWeight(700))
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(".pth / .index / .zip", color = GlassPalette.Ink3, fontSize = WhaleType.Micro, maxLines = 1)
        Text("本机转换 · 不上传", Modifier.padding(vertical = 2.dp), color = GlassPalette.Ink3, fontSize = WhaleType.Micro, maxLines = 1)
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
        RoleAvatarView(name, role.dir, size = 46.dp, corner = 14.dp, revision = avatarRevision)
        Spacer(Modifier.width(12.dp))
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
            Icon(painter = rememberVectorPainter(MiuixIcons.Tune), contentDescription = "音色参数", tint = GlassPalette.Ink2, modifier = Modifier.size(22.dp))
        }
        Box(
            Modifier.size(G.TOUCH_TARGET_DP.dp)
                .clickable(role = Role.Button, onClickLabel = if (running) "停止试听" else "开始试听", onClick = onTogglePreview)
                .semantics {
                    contentDescription = if (running) "停止实时试听：$name" else "开始实时试听：$name"
                    stateDescription = if (running) "试听中" else "未试听"
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(38.dp).clip(CircleShape)
                    .background(if (running) GlassPalette.libraryPlayingButtonBg() else GlassPalette.primarySoft())
                    .clearAndSetSemantics { },
                contentAlignment = Alignment.Center,
            ) {
                WhaleGlyphIcon(
                    if (running) WhaleGlyph.STOP else WhaleGlyph.PLAY,
                    tint = if (running) GlassPalette.libraryPlayingButtonInk() else GlassPalette.Primary,
                    size = 18.dp,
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
        WhaleParamLine("共振峰", BusHomeCopy.signedTenths(formantValue), note = "声道粗细，正数更细更亮")
        WhaleSlider("共振峰", formantValue, "${BusHomeCopy.signedTenths(formantValue)} 半音", -formantLimit..formantLimit, { vm.setDebugFormant(VoiceParamText.format(it, 1)) }, step = .1f)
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
 * 卡片 ⋯ / 长按菜单：体检结果 / 更换封面 / 恢复默认封面 / 重命名 / 编辑分类标签 / 删除音色。
 * 删除当前激活模型时沿用 ViewModel 的删除事务：先停止试听与注入，再切到下一个可用模型。
 */
@Composable
internal fun RoleCardMenuDialog(
    role: RoleInfo,
    isCurrent: Boolean,
    tags: Set<String>,
    onDismiss: () -> Unit,
    onChangeCover: () -> Unit,
    /** 角色目录里有自选封面（cover_custom.webp）时才显示「恢复默认封面」（零假按钮）。 */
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
        if (role.passport != null) {
            WhaleButton("体检结果", onClick = { onDismiss(); onShowPassport() }, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.TONAL)
        }
        WhaleButton("更换封面图片", onClick = { onDismiss(); onChangeCover() }, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE)
        if (hasCustomCover) {
            WhaleButton(
                "恢复默认封面",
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
                        .padding(horizontal = 12.dp, vertical = 12.dp)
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
                // 可见胶囊约 32dp，外层热区补足到 48dp。
                Box(
                    Modifier.heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
                        .clickable(role = Role.Checkbox, onClickLabel = if (on) "移除标签$tag" else "添加标签$tag") {
                            val next = if (on) editedTags - tag else editedTags + tag
                            editedTags = next
                            onSetTags(next)
                        }
                        .semantics { stateDescription = if (on) "已选" else "未选" },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.clip(chipShape)
                            .background(if (on) GlassPalette.filterChipSelectedBg() else GlassPalette.filterChipBg())
                            .border(1.dp, if (on) GlassPalette.filterChipSelectedRim() else GlassPalette.filterChipRim(), chipShape)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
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
