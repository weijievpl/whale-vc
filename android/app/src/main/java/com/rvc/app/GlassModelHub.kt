package com.rvc.app

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import top.yukonga.miuix.kmp.basic.Text

/**
 * 方案 A（双分页「我的模型 ｜ 模型广场」）专用模型条目模型。
 * 同时承载：已安装本地/内置角色、真实云端目录角色、离线示例预览。
 */
internal data class ModelHubItem(
    val id: String,
    val name: String,
    val tag: String,
    val meta: String,
    val source: ModelSource,
    val accentHex: Long,
    val localRole: RoleInfo? = null,
    val incompleteReason: String? = null,
    val onlineEntry: Pair<Catalog.RoleEntry, Catalog.RoleFile>? = null,
    val isPreviewSample: Boolean = false,
)

internal enum class ModelSource(val label: String) {
    BuiltIn("内置"),
    Cloud("云端"),
    Local("本地"),
}

internal fun sampleCloudPreviewItems(): List<ModelHubItem> = listOf(
    ModelHubItem(
        id = "sample_hoshino",
        name = "星野",
        tag = "清亮少女 · 48kHz",
        meta = "48 MB · 云端示例",
        source = ModelSource.Cloud,
        accentHex = 0xFF6B8AFF,
        isPreviewSample = true,
    ),
    ModelHubItem(
        id = "sample_linche",
        name = "林澈",
        tag = "温柔青年 · 48kHz",
        meta = "52 MB · 云端示例",
        source = ModelSource.Cloud,
        accentHex = 0xFF28B994,
        isPreviewSample = true,
    ),
    ModelHubItem(
        id = "sample_suli",
        name = "苏璃",
        tag = "元气二次元 · 48kHz",
        meta = "46 MB · 云端示例",
        source = ModelSource.Cloud,
        accentHex = 0xFFE86A92,
        isPreviewSample = true,
    ),
    ModelHubItem(
        id = "sample_chenmo",
        name = "陈默",
        tag = "磁性播音 · 48kHz",
        meta = "54 MB · 云端示例",
        source = ModelSource.Cloud,
        accentHex = 0xFFD98448,
        isPreviewSample = true,
    ),
)

internal fun guessRoleSource(role: RoleInfo): ModelSource {
    val id = role.modelId.removePrefix("disk:").lowercase()
    return if (!id.contains("broken") && (id == "hutao" || id.contains("builtin") || id.contains("default"))) {
        ModelSource.BuiltIn
    } else {
        ModelSource.Local
    }
}

internal fun buildCloudHubItems(
    onlineRoles: List<Pair<Catalog.RoleEntry, Catalog.RoleFile>>,
    catalogRoles: List<Catalog.RoleEntry>,
    installedIds: Set<String>,
): Pair<List<ModelHubItem>, Boolean> {
    val palette = longArrayOf(0xFF6B8AFF, 0xFF28B994, 0xFFE86A92, 0xFFD98448, 0xFF8E7CFF)
    if (onlineRoles.isNotEmpty()) {
        val list = onlineRoles.mapIndexed { idx, (entry, file) ->
            val mb = (file.size / (1024L * 1024L)).coerceAtLeast(1L)
            val author = entry.author ?: entry.sourceAuthor?.takeIf { it.isNotBlank() } ?: (entry.license ?: "官方目录")
            ModelHubItem(
                id = entry.id,
                name = entry.name,
                tag = author,
                meta = buildList {
                    add("${mb} MB")
                    if (entry.sr > 0) add("${entry.sr / 1000}kHz")
                    add(if (entry.id in installedIds) "已安装" else if (entry.canOneTapDownload) "可下载" else "仅展示")
                    if (entry.license?.isNotBlank() == true) add("许可 ${entry.license}") else add("许可未知")
                    add(if (entry.artifact == "qdq") "预量化秒用" else "端上转换")
                    entry.refF0Hz?.let { add("${it.toInt()} Hz") }
                    if (entry.desc.isNotBlank()) add(entry.desc)
                }.joinToString(" · "),
                source = ModelSource.Cloud,
                accentHex = palette[idx % palette.size],
                onlineEntry = entry to file,
                isPreviewSample = false,
            )
        }
        return list to false
    }
    if (catalogRoles.isNotEmpty()) {
        val list = catalogRoles.mapIndexed { idx, entry ->
            val firstFile = entry.files.values.firstOrNull()
            val mb = ((firstFile?.size ?: 0L) / (1024L * 1024L)).coerceAtLeast(1L)
            ModelHubItem(
                id = entry.id,
                name = entry.name,
                tag = entry.sourceAuthor?.takeIf { it.isNotBlank() } ?: "云端目录",
                meta = if (firstFile != null) "${mb} MB · 云端" else "云端目录",
                source = ModelSource.Cloud,
                accentHex = palette[idx % palette.size],
                onlineEntry = firstFile?.let { entry to it },
                isPreviewSample = false,
            )
        }
        return list to false
    }
    return sampleCloudPreviewItems() to true
}

/** 方案 A 双分页胶囊：「我的模型 · N ｜ 模型广场」。 */
@Composable
internal fun ModelDualSubTab(
    selectedTab: Int,
    ownedCount: Int,
    reduceMotion: Boolean,
    onSelect: (Int) -> Unit,
) {
    val eng = GlassPalette.skin == "eng"
    val outerShape = if (eng) RoundedCornerShape(12.dp) else GlassPalette.PillShape
    val thumbShape = if (eng) RoundedCornerShape(9.dp) else GlassPalette.PillShape
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .clip(outerShape)
            .glassWell(outerShape)
            .height(42.dp)
            .padding(3.dp),
    ) {
        val segW = (maxWidth - 6.dp) / 2
        val x by animateDpAsState(
            targetValue = segW * selectedTab,
            animationSpec = GlassMotion.snappy(reduceMotion),
            label = "model-subtab-x",
        )
        Box(
            modifier = Modifier
                .width(segW)
                .height(36.dp)
                .offset { androidx.compose.ui.unit.IntOffset(x.roundToPx(), 0) }
                .clip(thumbShape)
                .background(GlassPalette.pillFloatingSurface())
                .border(1.dp, GlassPalette.selectedGlassRim(), thumbShape),
        )
        Row(Modifier.fillMaxWidth().height(36.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf("我的模型 · $ownedCount", "模型广场").forEachIndexed { idx, title ->
                val active = idx == selectedTab
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { onSelect(idx) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = title,
                        fontSize = 13.5.sp,
                        color = if (active) GlassPalette.Ink else GlassPalette.Ink2,
                        fontWeight = if (active) FontWeight(700) else FontWeight(500),
                    )
                }
            }
        }
    }
}

/** 顶栏紧凑操作胶囊（如「＋ 导入」）。 */
@Composable
internal fun ModelActionPill(
    text: String,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = if (GlassPalette.skin == "eng") RoundedCornerShape(9.dp) else GlassPalette.PillShape
    val bg = if (accent) GlassPalette.primarySoft() else GlassPalette.pillFloatingSurface()
    val rim = if (accent) GlassPalette.primaryRim() else GlassPalette.wellBorder()
    val fg = if (accent) GlassPalette.Primary else GlassPalette.Ink
    Row(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(.9.dp, rim, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = text,
            fontSize = 12.sp,
            color = fg,
            fontWeight = FontWeight(600),
            maxLines = 1,
        )
    }
}

/** 广场筛选胶囊栏 + 刷新按钮。 */
@Composable
internal fun ModelFilterRow(
    filters: List<String>,
    selectedIndex: Int,
    loading: Boolean,
    onSelect: (Int) -> Unit,
    onRefresh: () -> Unit,
) {
    val chipShape = if (GlassPalette.skin == "eng") RoundedCornerShape(8.dp) else GlassPalette.PillShape
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            filters.forEachIndexed { idx, label ->
                val on = idx == selectedIndex
                Text(
                    text = label,
                    fontSize = 12.sp,
                    color = if (on) GlassPalette.Primary else GlassPalette.Ink2,
                    fontWeight = if (on) FontWeight(700) else FontWeight(500),
                    modifier = Modifier
                        .clip(chipShape)
                        .background(if (on) GlassPalette.primarySoft() else GlassPalette.wellBackground())
                        .border(.8.dp, if (on) GlassPalette.primaryRim() else GlassPalette.wellBorder(), chipShape)
                        .clickable { onSelect(idx) }
                        .padding(horizontal = 11.dp, vertical = 6.dp),
                )
            }
        }
        Text(
            text = if (loading) "同步中…" else "刷新",
            fontSize = 11.5.sp,
            color = GlassPalette.Ink2,
            fontWeight = FontWeight(500),
            modifier = Modifier
                .clip(chipShape)
                .background(GlassPalette.wellBackground())
                .border(.8.dp, GlassPalette.wellBorder(), chipShape)
                .clickable(enabled = !loading, onClick = onRefresh)
                .padding(horizontal = 9.dp, vertical = 6.dp),
        )
    }
}

/** 下载/在线同步状态条。 */
@Composable
internal fun ModelDownloadBanner(
    downloading: Boolean,
    progress: Int,
    statusText: String?,
    catalogError: String?,
    showingSamples: Boolean,
) {
    val msg = when {
        downloading -> statusText ?: "正在下载模型…"
        !statusText.isNullOrBlank() -> statusText
        showingSamples && !catalogError.isNullOrBlank() -> "云端目录暂不可达（$catalogError），当前展示云端广场预览"
        showingSamples -> "当前展示云端广场预览 · 点「刷新」同步在线目录"
        else -> null
    } ?: return
    val shape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .glassWell(shape)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = msg,
                fontSize = 11.5.sp,
                color = if (downloading) GlassPalette.Primary else GlassPalette.Ink2,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (downloading) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "${progress.coerceIn(0, 100)}%",
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight(700),
                    color = GlassPalette.Primary,
                )
            }
        }
        if (downloading) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(GlassPalette.PillShape)
                    .background(GlassPalette.Line),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth((progress / 100f).coerceIn(0f, 1f))
                        .height(4.dp)
                        .clip(GlassPalette.PillShape)
                        .background(GlassPalette.Primary),
                )
            }
        }
    }
}

/** 模型广场 2 列角色海报网格。 */
@Composable
internal fun ModelHubGrid(
    items: List<ModelHubItem>,
    currentRoleId: String?,
    avatarRevision: Long,
    downloadingRoleId: String?,
    onUseLocal: (RoleInfo) -> Unit,
    onManageLocal: (RoleInfo) -> Unit,
    onDownloadCloud: (ModelHubItem) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items.chunked(2).forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                pair.forEach { item ->
                    ModelHubGridCard(
                        item = item,
                        active = item.localRole?.modelId == currentRoleId && currentRoleId != null,
                        avatarRevision = avatarRevision,
                        downloading = downloadingRoleId != null && item.onlineEntry?.first?.id == downloadingRoleId,
                        onPrimaryAction = {
                            if (item.localRole != null) {
                                if (item.incompleteReason == null) onUseLocal(item.localRole)
                            } else {
                                onDownloadCloud(item)
                            }
                        },
                        onManage = { item.localRole?.let(onManageLocal) },
                    )
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun RowScope.ModelHubGridCard(
    item: ModelHubItem,
    active: Boolean,
    avatarRevision: Long,
    downloading: Boolean,
    onPrimaryAction: () -> Unit,
    onManage: () -> Unit,
) {
    val eng = GlassPalette.skin == "eng"
    val cardCorner = if (eng) 14.dp else 20.dp
    val cardShape = RoundedCornerShape(cardCorner)
    val artCorner = if (eng) 10.dp else 14.dp
    val btnShape = if (eng) RoundedCornerShape(9.dp) else GlassPalette.PillShape
    val incomplete = item.incompleteReason != null
    val interaction = remember(item.id) { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) .97f else 1f,
        animationSpec = if (LocalGlassReduceMotion.current) snap() else tween(180),
        label = "hub-card-scale-${item.id}",
    )

    Column(
        modifier = Modifier
            .weight(1f)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .glassMaterialCard(cardShape)
            .then(
                if (active) Modifier.border(1.4.dp, GlassPalette.Primary.copy(alpha = .78f), cardShape)
                else Modifier,
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = !incomplete && (item.localRole != null || item.onlineEntry?.first?.canOneTapDownload != false),
                onClick = onPrimaryAction,
            )
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(92.dp)
                .clip(RoundedCornerShape(artCorner)),
        ) {
            if (item.localRole != null) {
                ModelCardArt(item.localRole, active, avatarRevision, glyphSize = 30.sp, glyphBottomPadding = 0.dp)
            } else {
                CloudPosterArt(item.name, Color(item.accentHex), glyphSize = 30.sp)
            }
            val badgeBg = when {
                active -> GlassPalette.Primary
                incomplete -> GlassPalette.Warn.copy(alpha = .85f)
                else -> Color.Black.copy(alpha = .46f)
            }
            Text(
                text = when {
                    active -> "• 使用中"
                    incomplete -> "不完整"
                    else -> item.source.label
                },
                fontSize = 10.sp,
                color = Color.White,
                fontWeight = FontWeight(700),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(7.dp)
                    .clip(GlassPalette.PillShape)
                    .background(badgeBg)
                    .padding(horizontal = 7.dp, vertical = 2.5.dp),
            )
            if (item.localRole != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = .44f))
                        .border(.7.dp, Color.White.copy(alpha = .24f), CircleShape)
                        .clickable(onClick = onManage),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("⋯", fontSize = 13.sp, color = Color.White, fontWeight = FontWeight(700))
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = item.name.replace('_', ' '),
                fontSize = 14.5.sp,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(700),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.tag,
                fontSize = 11.sp,
                color = if (incomplete) GlassPalette.Warn else GlassPalette.Ink2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.meta,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                color = GlassPalette.Ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        val ctaLabel = when {
            active -> "✓ 使用中"
            incomplete -> "文件缺失"
            item.localRole != null -> "切换使用"
            downloading -> "下载中…"
            item.isPreviewSample -> "云端预览"
            item.onlineEntry?.first?.canOneTapDownload == false -> "许可未知 · 仅展示"
            else -> "下载模型"
        }
        val primaryStyle = !active && !incomplete && item.localRole == null && !item.isPreviewSample && item.onlineEntry?.first?.canOneTapDownload != false
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp)
                .clip(btnShape)
                .background(
                    when {
                        active -> GlassPalette.okSoft()
                        primaryStyle -> GlassPalette.Primary
                        else -> GlassPalette.wellBackground()
                    },
                )
                .border(
                    .8.dp,
                    when {
                        active -> GlassPalette.okRim()
                        primaryStyle -> Color.Transparent
                        else -> GlassPalette.wellBorder()
                    },
                    btnShape,
                )
                .clickable(enabled = !active && !incomplete && !downloading && (item.localRole != null || item.onlineEntry?.first?.canOneTapDownload != false), onClick = onPrimaryAction),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = ctaLabel,
                fontSize = 12.sp,
                color = when {
                    active -> GlassPalette.Ok
                    incomplete -> GlassPalette.Ink3
                    primaryStyle -> Color.White
                    else -> GlassPalette.Ink
                },
                fontWeight = FontWeight(600),
            )
        }
    }
}

@Composable
private fun CloudPosterArt(
    name: String,
    accent: Color,
    glyphSize: androidx.compose.ui.unit.TextUnit = 30.sp,
) {
    val baseEnd = GlassPalette.posterArtBaseEnd()
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    listOf(accent.copy(alpha = .72f), baseEnd),
                    start = Offset(0f, 0f),
                    end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val c = Offset(size.width * .5f, size.height * .5f)
            drawCircle(Color.White.copy(alpha = .10f), radius = size.minDimension * .34f, center = c, style = Stroke(1.dp.toPx()))
            drawCircle(Color.White.copy(alpha = .06f), radius = size.minDimension * .56f, center = c, style = Stroke(1.dp.toPx()))
        }
        Text(
            text = name.take(1).ifBlank { "云" },
            fontSize = glyphSize,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight(700),
            color = Color.White.copy(alpha = .92f),
        )
    }
}

/** 模型广场底部「导入本地 .zip 模型包」卡片。 */
@Composable
internal fun ImportLocalZipCard(onClick: () -> Unit) {
    val shape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .glassWell(shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(if (GlassPalette.skin == "eng") 8.dp else 10.dp))
                .background(GlassPalette.primarySoft())
                .border(.8.dp, GlassPalette.primaryRim(), RoundedCornerShape(if (GlassPalette.skin == "eng") 8.dp else 10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(16.dp)) {
                val sw = 1.6.dp.toPx()
                drawLine(GlassPalette.Primary, Offset(size.width * .5f, size.height * .16f), Offset(size.width * .5f, size.height * .84f), sw, cap = StrokeCap.Round)
                drawLine(GlassPalette.Primary, Offset(size.width * .16f, size.height * .5f), Offset(size.width * .84f, size.height * .5f), sw, cap = StrokeCap.Round)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("导入本地模型包", fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(600))
            Text("支持 RVC .zip 角色包，导入后自动加入我的模型", fontSize = 11.5.sp, color = GlassPalette.Ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Text("选择文件", fontSize = 12.sp, color = GlassPalette.Primary, fontWeight = FontWeight(600))
    }
}

/** 模型广场底部「导入本地 .pth 模型」卡片。 */
@Composable
internal fun ImportLocalPthCard(onClick: () -> Unit) {
    val shape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    Row(
        modifier = Modifier.fillMaxWidth().clip(shape).glassWell(shape).clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("＋", Modifier.padding(end = 12.dp), color = GlassPalette.Primary)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("导入本地 .pth 模型", fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(600))
            Text("支持 RVC v1/v2 · f0 · 32k/40k/48k，可同时选同名 .index", fontSize = 11.5.sp, color = GlassPalette.Ink3, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text("选择文件", fontSize = 12.sp, color = GlassPalette.Primary, fontWeight = FontWeight(600))
    }
}

/** 轻量角色操作菜单（更换封面 / 删除模型）。 */
@Composable
internal fun RoleManageDialog(
    role: RoleInfo,
    isCurrent: Boolean,
    onDismiss: () -> Unit,
    onChangeCover: () -> Unit,
    onDelete: () -> Unit,
) {
    var confirmDel by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onDismiss) {
        val shape = RoundedCornerShape(GlassPalette.cardRadius().dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(GlassPalette.Surface)
                .border(1.dp, GlassPalette.LineStrong, shape)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(role.name.replace('_', ' '), fontSize = 17.sp, color = GlassPalette.Ink, fontWeight = FontWeight(700))
            Text(
                text = if (isCurrent) "当前正在使用中 · 可更换封面" else "角色 ID：${role.modelId.removePrefix("disk:")}",
                fontSize = 12.sp,
                color = GlassPalette.Ink3,
            )
            val btnShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(btnShape)
                    .glassWell(btnShape)
                    .clickable { onDismiss(); onChangeCover() }
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("更换封面图片", fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(600))
            }
            // 【P0】外部磁盘模型（disk:<目录名>）的目录在 App 私有目录之外，
            // 归文件管理器管，这里不给删除入口，避免误删用户的真实模型。
            val isDiskRole = role.modelId.startsWith("disk:")
            if (isDiskRole) {
                Text(
                    text = "外部磁盘目录模型，请在文件管理器中删除",
                    fontSize = 12.sp,
                    color = GlassPalette.Ink3,
                )
            }
            if (!isCurrent && !isDiskRole) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(btnShape)
                        .background(GlassPalette.dangerSoft())
                        .border(.9.dp, GlassPalette.dangerRim(), btnShape)
                        .clickable {
                            if (!confirmDel) confirmDel = true
                            else { onDelete(); onDismiss() }
                        }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (confirmDel) "再次点击确认删除" else "删除该模型",
                        fontSize = 14.sp,
                        color = GlassPalette.Danger,
                        fontWeight = FontWeight(600),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onDismiss)
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("取消", fontSize = 13.5.sp, color = GlassPalette.Ink2)
            }
        }
    }
}
