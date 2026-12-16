/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text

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
        subtitle = "共 $count 个$countLabel · 安全导入 · 端上转换",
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
    val shape = RoundedCornerShape(16.dp)
    BasicTextField(
        value = value,
        onValueChange = onValue,
        modifier = modifier.fillMaxWidth().clip(shape).background(GlassPalette.searchFieldBg())
            .border(1.dp, GlassPalette.searchFieldRim(), shape)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .semantics { contentDescription = hint },
        singleLine = true,
        textStyle = TextStyle(color = GlassPalette.Ink, fontSize = 13.sp),
        keyboardOptions = KeyboardOptions(imeAction = if (onSearch != null) ImeAction.Search else ImeAction.Done),
        keyboardActions = KeyboardActions(onSearch = { onSearch?.invoke() }),
        decorationBox = { inner ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("⌕", Modifier.clearAndSetSemantics { }, color = GlassPalette.Ink3, fontSize = 15.sp)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text(hint, Modifier.clearAndSetSemantics { }, color = GlassPalette.Ink3, fontSize = 13.sp, maxLines = 1)
                    inner()
                }
            }
        },
    )
}

/** 分类筛选胶囊：全部 / 男声 / 女声 / 角色 / 最近使用。 */
@Composable
internal fun ModelFilterChips(selected: LibraryFilter, onSelect: (LibraryFilter) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LibraryFilter.entries.forEach { filter ->
            val active = filter == selected
            val shape = GlassPalette.PillShape
            Box(
                Modifier.clip(shape)
                    .background(if (active) GlassPalette.filterChipSelectedBg() else GlassPalette.filterChipBg())
                    .border(1.dp, if (active) GlassPalette.filterChipSelectedRim() else GlassPalette.filterChipRim(), shape)
                    .clickable(role = Role.Tab, onClickLabel = "筛选${filter.label}") { onSelect(filter) }
                    .semantics { this.selected = active }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    filter.label,
                    color = if (active) GlassPalette.filterChipSelectedInk() else GlassPalette.Ink2,
                    fontSize = 12.sp,
                    fontWeight = if (active) FontWeight(700) else FontWeight(500),
                    maxLines = 1,
                )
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
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(selected.label, color = ink, fontSize = 12.sp, fontWeight = if (active) FontWeight(700) else FontWeight(500), maxLines = 1)
            FilterChevron(expanded = expanded, color = ink)
        }
        if (expanded) {
            androidx.compose.ui.window.Popup(
                alignment = Alignment.TopEnd,
                offset = androidx.compose.ui.unit.IntOffset(0, popupOffsetPx),
                onDismissRequest = onDismiss,
                properties = androidx.compose.ui.window.PopupProperties(focusable = true),
            ) {
                val panel = RoundedCornerShape(20.dp)
                Box(
                    Modifier
                        .widthIn(max = G.FILTER_POPUP_MAX_WIDTH_DP.dp)
                        .shadow(12.dp, panel, ambientColor = GlassPalette.miniBarShadow(), spotColor = GlassPalette.miniBarShadow())
                        .clip(panel)
                        .background(GlassPalette.sheetSurface())
                        .border(1.dp, GlassPalette.sheetRim(), panel)
                        .padding(10.dp),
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
    Spacer(
        Modifier.size(10.dp).drawBehind {
            val w = size.width
            val h = size.height
            val path = androidx.compose.ui.graphics.Path().apply {
                if (expanded) {
                    moveTo(w * .15f, h * .68f); lineTo(w * .5f, h * .32f); lineTo(w * .85f, h * .68f)
                } else {
                    moveTo(w * .15f, h * .32f); lineTo(w * .5f, h * .68f); lineTo(w * .85f, h * .32f)
                }
            }
            drawPath(
                path,
                color,
                style = Stroke(1.6.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round),
            )
        },
    )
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
) {
    val cardShape = RoundedCornerShape(G.CARD_CORNER_DP.dp)
    val coverShape = RoundedCornerShape(G.COVER_CORNER_DP.dp)
    Column(
        modifier.fillMaxWidth().clip(cardShape)
            .background(GlassPalette.libraryCardSurface())
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) GlassPalette.librarySelectedRim() else GlassPalette.libraryCardRim(),
                shape = cardShape,
            )
            .combinedClickable(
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
            }
            .padding(8.dp),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(G.COVER_ASPECT_RATIO).clip(coverShape)) {
            cover(Modifier.fillMaxSize())
            if (selected) {
                Box(
                    Modifier.align(Alignment.TopStart).padding(8.dp).size(24.dp).clip(CircleShape)
                        .background(GlassPalette.librarySelectedBadgeBg())
                        .clearAndSetSemantics { },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("✓", color = GlassPalette.librarySelectedBadgeInk(), fontSize = 13.sp, fontWeight = FontWeight(800))
                }
            }
            if (onMenu != null) {
                CoverRoundButton(
                    glyph = "⋯",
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
                    glyph = if (stop) "■" else "▶",
                    visualSize = G.PLAY_BUTTON_VISUAL_DP,
                    background = if (stop) GlassPalette.libraryPlayingButtonBg() else GlassPalette.libraryPlayButtonBg(),
                    ink = if (stop) GlassPalette.libraryPlayingButtonInk() else GlassPalette.libraryCoverButtonInk(),
                    description = preview.description,
                    onClick = preview.onClick,
                    modifier = Modifier.align(Alignment.BottomEnd),
                )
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
            fontSize = 14.sp,
            fontWeight = FontWeight(700),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            if (selected) "使用中" else subtitle,
            Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            color = when {
                selected -> GlassPalette.Primary
                subtitleWarn -> GlassPalette.Warn
                else -> GlassPalette.Ink3
            },
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight(700) else FontWeight(500),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 封面上的圆形按钮：视觉圆 [visualSize]，触控区不小于 48dp。 */
@Composable
private fun CoverRoundButton(
    glyph: String,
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
            Text(glyph, color = ink, fontSize = (visualSize * 0.42f).sp, fontWeight = FontWeight(800))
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
                    val cap = androidx.compose.ui.graphics.StrokeCap.Round
                    drawLine(ink, androidx.compose.ui.geometry.Offset(w * .5f, h * .12f), androidx.compose.ui.geometry.Offset(w * .5f, h * .62f), sw, cap = cap)
                    drawLine(ink, androidx.compose.ui.geometry.Offset(w * .28f, h * .42f), androidx.compose.ui.geometry.Offset(w * .5f, h * .64f), sw, cap = cap)
                    drawLine(ink, androidx.compose.ui.geometry.Offset(w * .72f, h * .42f), androidx.compose.ui.geometry.Offset(w * .5f, h * .64f), sw, cap = cap)
                    drawLine(ink, androidx.compose.ui.geometry.Offset(w * .18f, h * .88f), androidx.compose.ui.geometry.Offset(w * .82f, h * .88f), sw, cap = cap)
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
        Spacer(Modifier.matchParentSize().drawBehind { drawProgressArc(percent, track, ink, 4.dp.toPx()) })
        Text("$percent%", color = ink, fontSize = 14.sp, fontWeight = FontWeight(700))
    }
}

/** 进度弧：整圈轨道 + 从 12 点钟方向顺时针的进度弧，圆头笔画。 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawProgressArc(percent: Int, track: Color, ink: Color, strokePx: Float) {
    val inset = strokePx / 2f
    val arcSize = androidx.compose.ui.geometry.Size(size.width - strokePx, size.height - strokePx)
    val topLeft = androidx.compose.ui.geometry.Offset(inset, inset)
    drawArc(track, startAngle = 0f, sweepAngle = 360f, useCenter = false, topLeft = topLeft, size = arcSize, style = Stroke(strokePx))
    drawArc(
        ink,
        startAngle = -90f,
        sweepAngle = 360f * percent.coerceIn(0, 100) / 100f,
        useCenter = false,
        topLeft = topLeft,
        size = arcSize,
        style = Stroke(strokePx, cap = androidx.compose.ui.graphics.StrokeCap.Round),
    )
}

/**
 * 【第二波 5b】导入 / 下载期间底部迷你条切换为任务条：小进度环 + 任务名 + 阶段，可取消时给「取消」。
 * 与「当前音色」迷你条同尺寸、同材质（实色 + 描边 + 阴影，无模糊）；进度只按 5% 档位刷新。
 */
@Composable
internal fun LibraryTaskBar(task: LibraryTaskPolicy.Task, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(22.dp)
    Row(
        modifier.fillMaxWidth().height(G.MINI_BAR_HEIGHT_DP.dp)
            .shadow(12.dp, shape, ambientColor = GlassPalette.miniBarShadow(), spotColor = GlassPalette.miniBarShadow())
            .clip(shape)
            .background(GlassPalette.miniBarBg())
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
            Spacer(Modifier.matchParentSize().drawBehind { drawProgressArc(task.percent, track, ink, 3.dp.toPx()) })
            Text("${task.percent}", color = GlassPalette.Ink, fontSize = 11.sp, fontWeight = FontWeight(700))
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(task.title, color = GlassPalette.Ink, fontSize = 14.sp, fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(task.detail, color = GlassPalette.Ink2, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (task.cancellable) ModelActionPill("取消", onClick = onCancel)
        Spacer(Modifier.width(8.dp))
    }
}

/** 无封面的模型（内置 / 魔搭）用名字稳定取色的渐变 + 首字占位。 */
@Composable
internal fun GradientCover(name: String, modifier: Modifier) {
    val (a, b) = GlassPalette.coverGradientFor(name)
    Box(modifier.background(Brush.linearGradient(listOf(a, b))), contentAlignment = Alignment.Center) {
        Text(
            name.trim().take(1).uppercase().ifEmpty { "?" },
            Modifier.clearAndSetSemantics { },
            color = GlassPalette.coverInitialInk(),
            fontSize = 44.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/**
 * 内置模型的真实封面：HTTPS 下载 + 内存 / 磁盘缓存（[CoverImageLoader]），加载中或失败时显示渐变首字占位。
 * 解码只在 IO 线程；内存命中时首帧直接出图，滚动不闪。
 */
@Composable
internal fun RemoteCoverView(name: String, coverUrl: String?, modifier: Modifier, decodeSize: androidx.compose.ui.unit.Dp = 220.dp) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val targetPx = with(androidx.compose.ui.platform.LocalDensity.current) { decodeSize.roundToPx().coerceAtLeast(24) }
    val bitmap by androidx.compose.runtime.produceState(
        initialValue = CoverImageLoader.peek(coverUrl, targetPx)?.asImageBitmap(),
        coverUrl, targetPx,
    ) {
        if (value == null && coverUrl != null) value = CoverImageLoader.load(context, coverUrl, targetPx)?.asImageBitmap()
    }
    val image = bitmap
    if (image != null) {
        androidx.compose.foundation.Image(
            bitmap = image,
            contentDescription = "$name 的封面",
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        GradientCover(name, modifier)
    }
}

/** 内嵌在网格里的虚线「＋ 导入模型」卡，支持 .pth / .index / .zip。 */
@Composable
internal fun ImportModelTile(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(G.CARD_CORNER_DP.dp)
    val dash = GlassPalette.libraryImportTileDash()
    Column(
        modifier.fillMaxWidth().clip(shape)
            .background(GlassPalette.libraryImportTileBg())
            .drawBehind {
                val stroke = 1.5.dp.toPx()
                drawRoundRect(
                    color = dash,
                    topLeft = androidx.compose.ui.geometry.Offset(stroke / 2, stroke / 2),
                    size = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke),
                    cornerRadius = CornerRadius(G.CARD_CORNER_DP.dp.toPx()),
                    style = Stroke(width = stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx()))),
                )
            }
            .clickable(role = Role.Button, onClickLabel = "导入模型", onClick = onClick)
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(G.COVER_ASPECT_RATIO), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("＋", color = GlassPalette.libraryImportTileInk(), fontSize = 34.sp, fontWeight = FontWeight(500))
                Spacer(Modifier.height(6.dp))
                Text("导入模型", color = GlassPalette.libraryImportTileInk(), fontSize = 14.sp, fontWeight = FontWeight(700))
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(".pth / .index / .zip", color = GlassPalette.Ink3, fontSize = 11.sp, maxLines = 1)
        Text("本机转换 · 不上传", Modifier.padding(vertical = 2.dp), color = GlassPalette.Ink3, fontSize = 11.sp, maxLines = 1)
    }
}

/**
 * 页面底部悬浮的「当前音色」迷你条（位于液态玻璃底栏上方）。
 * ▶/■ 绑定真实试听状态；「音色参数」打开底部弹层，滑块实时作用于引擎。
 */
@Composable
internal fun CurrentVoiceMiniBar(
    role: RoleInfo,
    avatarRevision: Long,
    running: Boolean,
    onTogglePreview: () -> Unit,
    onOpenParams: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(22.dp)
    val name = role.name.replace('_', ' ')
    Row(
        modifier.fillMaxWidth().height(G.MINI_BAR_HEIGHT_DP.dp)
            .shadow(12.dp, shape, ambientColor = GlassPalette.miniBarShadow(), spotColor = GlassPalette.miniBarShadow())
            .clip(shape)
            .background(GlassPalette.miniBarBg())
            .border(1.dp, GlassPalette.miniBarRim(), shape)
            .padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoleAvatarView(name, role.dir, size = 46.dp, corner = 14.dp, revision = avatarRevision)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) { }) {
            Text("当前音色", color = GlassPalette.Ink3, fontSize = 10.sp, maxLines = 1)
            Text(name, color = GlassPalette.Ink, fontSize = 14.sp, fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (running) "实时试听中 · 参数实时生效" else "待命 · 点 ▶ 开始实时试听",
                color = if (running) GlassPalette.Primary else GlassPalette.Ink2,
                fontSize = 10.sp,
                maxLines = 1,
            )
        }
        ModelActionPill("音色参数", onClick = onOpenParams)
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
                Text(
                    if (running) "■" else "▶",
                    color = if (running) GlassPalette.libraryPlayingButtonInk() else GlassPalette.Primary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight(800),
                )
            }
        }
    }
}

/**
 * 音色参数底部弹层（模态）：4 个滑块调用 ViewModel 的实时接口，拖动时不停机。
 * 基于 Dialog 实现（项目未引入 material3 本体），上方透明区域点击即关闭；
 * 进场只做 translationY 渲染层动画，不做任何模糊。
 */
@Composable
internal fun VoiceParamsSheet(vm: RvcViewModel, roleName: String, onDismiss: () -> Unit) {
    val keyText by vm.debugKey.collectAsStateWithLifecycle()
    val rmsText by vm.debugRms.collectAsStateWithLifecycle()
    val idxText by vm.debugIdx.collectAsStateWithLifecycle()
    val protText by vm.debugProt.collectAsStateWithLifecycle()
    val keyValue = VoiceParamText.parseKey(keyText).toFloat()
    val rmsValue = VoiceParamText.parse(rmsText, com.rvc.app.nativeengine.VoiceParamDefaults.RMS_MIX)
    val idxValue = VoiceParamText.parse(idxText, com.rvc.app.nativeengine.VoiceParamDefaults.INDEX_RATE)
    val protValue = VoiceParamText.parse(protText, com.rvc.app.nativeengine.VoiceParamDefaults.PROTECT)
    val reduceMotion = LocalGlassReduceMotion.current
    val enter = remember { Animatable(if (reduceMotion) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!reduceMotion) enter.animateTo(1f, tween(240, easing = FastOutSlowInEasing))
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize()) {
            Box(
                Modifier.weight(1f).fillMaxWidth()
                    .background(GlassPalette.sheetScrimTapTarget())
                    .clickable(onClickLabel = "关闭音色参数", onClick = onDismiss),
            )
            val shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
            Column(
                Modifier.fillMaxWidth()
                    .graphicsLayer { translationY = (1f - enter.value) * 80.dp.toPx(); alpha = 0.4f + 0.6f * enter.value }
                    .clip(shape)
                    .background(GlassPalette.sheetSurface())
                    .border(1.dp, GlassPalette.sheetRim(), shape)
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    Modifier.align(Alignment.CenterHorizontally).size(width = 40.dp, height = 4.dp)
                        .clip(GlassPalette.PillShape).background(GlassPalette.sheetHandle()),
                )
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("音色参数 · ${roleName.replace('_', ' ')}", Modifier.semantics { heading() },
                            color = GlassPalette.Ink, fontSize = 16.sp, fontWeight = FontWeight(700),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("拖动即时作用于正在试听的引擎，不会中断试听", color = GlassPalette.Ink3, fontSize = 11.sp)
                    }
                    ModelActionPill("完成", onClick = onDismiss)
                }
                Spacer(Modifier.height(4.dp))
                Text("升降调 ${keyValue.toInt()}", color = GlassPalette.Ink2, fontSize = 12.sp)
                Slider(value = keyValue, onValueChange = { vm.setDebugKey(it.toInt().toString()) }, valueRange = -12f..12f, modifier = Modifier.fillMaxWidth())
                Text("音量包络 RMS ${VoiceParamText.format(rmsValue)}（1 = 保留模型包络）", color = GlassPalette.Ink2, fontSize = 12.sp)
                Slider(value = rmsValue, onValueChange = { vm.setDebugRms(VoiceParamText.format(it)) }, valueRange = 0f..1f, modifier = Modifier.fillMaxWidth())
                Text("检索率 indexRate ${VoiceParamText.format(idxValue)}", color = GlassPalette.Ink2, fontSize = 12.sp)
                Slider(value = idxValue, onValueChange = { vm.setDebugIdx(VoiceParamText.format(it)) }, valueRange = 0f..1f, modifier = Modifier.fillMaxWidth())
                Text("辅音保护 ${VoiceParamText.format(protValue)}（0.5 = 关闭）", color = GlassPalette.Ink2, fontSize = 12.sp)
                Slider(value = protValue, onValueChange = { vm.setDebugProt(VoiceParamText.format(it)) }, valueRange = 0f..0.5f, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ModelActionPill("恢复默认", onClick = { vm.resetVoiceParams() })
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

/** 「＋ 导入模型」的格式选择：两个入口都直接拉起系统文件选择器。 */
@Composable
internal fun ImportChooserDialog(onPth: () -> Unit, onZip: () -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        val shape = RoundedCornerShape(GlassPalette.cardRadius().dp)
        Column(
            Modifier.fillMaxWidth().clip(shape).background(GlassPalette.modalDialogSurface())
                .border(1.dp, GlassPalette.LineStrong, shape).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("导入模型", Modifier.semantics { heading() }, color = GlassPalette.Ink, fontSize = 17.sp, fontWeight = FontWeight(700))
            Text("文件只在本机转换，不会上传。", color = GlassPalette.Ink3, fontSize = 12.sp)
            MenuRow("RVC 模型 .pth（可再选同名 .index）", onClick = { onDismiss(); onPth() })
            MenuRow("角色包 .zip", onClick = { onDismiss(); onZip() })
            MenuRow("取消", subtle = true, onClick = onDismiss)
        }
    }
}

/**
 * 卡片 ⋯ / 长按菜单：更换封面 / 重命名 / 编辑分类标签 / 删除模型。
 * 删除当前激活模型时沿用 ViewModel 的删除事务：先停止试听与注入，再切到下一个可用模型。
 */
@Composable
internal fun RoleCardMenuDialog(
    role: RoleInfo,
    isCurrent: Boolean,
    tags: Set<String>,
    onDismiss: () -> Unit,
    onChangeCover: () -> Unit,
    onRename: (String, (Boolean) -> Unit) -> Unit,
    onSetTags: (Set<String>) -> Unit,
    onDelete: () -> Unit,
) {
    var confirmDel by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf(role.name) }
    var savingName by remember { mutableStateOf(false) }
    var editedTags by remember(tags) { mutableStateOf(tags) }
    val isDiskRole = role.modelId.startsWith("disk:")
    Dialog(onDismissRequest = onDismiss) {
        val shape = RoundedCornerShape(GlassPalette.cardRadius().dp)
        val btnShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
        Column(
            Modifier.fillMaxWidth().clip(shape).background(GlassPalette.modalDialogSurface())
                .border(1.dp, GlassPalette.LineStrong, shape).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(role.name.replace('_', ' '), Modifier.semantics { heading() }, color = GlassPalette.Ink,
                fontSize = 17.sp, fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (isCurrent) "当前正在使用中" else "角色 ID：${role.modelId.removePrefix("disk:")}",
                color = GlassPalette.Ink3, fontSize = 12.sp,
            )
            MenuRow("更换封面图片", onClick = { onDismiss(); onChangeCover() })

            if (!isDiskRole) {
                Text("重命名", color = GlassPalette.Ink2, fontSize = 12.sp, fontWeight = FontWeight(600))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BasicTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        modifier = Modifier.weight(1f).clip(btnShape).background(GlassPalette.SurfaceAlt)
                            .padding(horizontal = 10.dp, vertical = 9.dp)
                            .semantics { contentDescription = "新名称" },
                        singleLine = true,
                        textStyle = TextStyle(color = GlassPalette.Ink, fontSize = 13.sp),
                    )
                    val canSave = !savingName && newName.isNotBlank() && newName.trim() != role.name
                    if (canSave || savingName) {
                        ModelActionPill(if (savingName) "保存中…" else "保存", accent = true) {
                            if (!savingName) {
                                savingName = true
                                onRename(newName) { savingName = false }
                            }
                        }
                    }
                }
            }

            Text("分类标签", color = GlassPalette.Ink2, fontSize = 12.sp, fontWeight = FontWeight(600))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RoleTags.EDITABLE.forEach { tag ->
                    val on = tag in editedTags
                    val chipShape = GlassPalette.PillShape
                    Box(
                        Modifier.clip(chipShape)
                            .background(if (on) GlassPalette.filterChipSelectedBg() else GlassPalette.filterChipBg())
                            .border(1.dp, if (on) GlassPalette.filterChipSelectedRim() else GlassPalette.filterChipRim(), chipShape)
                            .clickable(role = Role.Checkbox, onClickLabel = if (on) "移除标签$tag" else "添加标签$tag") {
                                val next = if (on) editedTags - tag else editedTags + tag
                                editedTags = next
                                onSetTags(next)
                            }
                            .semantics { stateDescription = if (on) "已选" else "未选" }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text((if (on) "✓ " else "") + tag,
                            color = if (on) GlassPalette.filterChipSelectedInk() else GlassPalette.Ink2,
                            fontSize = 12.sp, fontWeight = FontWeight(if (on) 700 else 500))
                    }
                }
            }

            if (isDiskRole) {
                Text("外部磁盘目录模型，请在文件管理器中重命名或删除", color = GlassPalette.Ink3, fontSize = 12.sp)
            } else {
                if (isCurrent && confirmDel) {
                    Text("这是当前使用中的模型：删除前会先停止试听与注入，然后切到下一个可用模型。",
                        color = GlassPalette.Warn, fontSize = 11.sp)
                }
                Box(
                    Modifier.fillMaxWidth().clip(btnShape).background(GlassPalette.dangerSoft())
                        .border(.9.dp, GlassPalette.dangerRim(), btnShape)
                        .clickable(role = Role.Button, onClickLabel = if (confirmDel) "确认删除" else "删除该模型") {
                            if (!confirmDel) confirmDel = true
                            else { onDelete(); onDismiss() }
                        }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (confirmDel) "再次点击确认删除" else "删除该模型",
                        color = GlassPalette.Danger, fontSize = 14.sp, fontWeight = FontWeight(600))
                }
            }
            MenuRow("关闭", subtle = true, onClick = onDismiss)
        }
    }
}

@Composable
private fun MenuRow(label: String, subtle: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Box(
        Modifier.fillMaxWidth().clip(shape)
            .then(if (subtle) Modifier else Modifier.background(GlassPalette.SurfaceAlt).border(1.dp, GlassPalette.Line, shape))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = if (subtle) 8.dp else 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (subtle) GlassPalette.Ink2 else GlassPalette.Ink, fontSize = 14.sp,
            fontWeight = if (subtle) FontWeight(500) else FontWeight(600))
    }
}
