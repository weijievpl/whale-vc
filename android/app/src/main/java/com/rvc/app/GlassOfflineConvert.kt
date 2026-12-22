package com.rvc.app

import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import top.yukonga.miuix.kmp.basic.Text

/**
 * 总线页底部精炼入口卡：点击弹出「音频文件变声工坊」。
 * 支持三套材质（frost / eng / clay）× 明暗主题，免 Root 可直接试听 A/B 对比与分享 WAV。
 */
@Composable
fun OfflineConvertEntryCard(
    state: RvcViewModel.OfflineConvertUiState,
    onClick: () -> Unit,
) {
    val active = state.running
    val hasResult = state.result != null
    val subtitle = when {
        // 百分比只在右侧出现一次，副标题只说正在做什么。
        state.running -> state.stage + if (state.detail.isNotBlank()) " · ${state.detail}" else ""
        state.result != null -> "已生成 ${"%.1f".format(state.result.outputDurationSec)}s · 点击试听或分享 WAV"
        else -> "MP3 / M4A / WAV / 视频音轨 · 免 Root"
    }
    val badgeText = when {
        active -> "${(state.progress * 100).toInt()}%"
        hasResult -> "已就绪"
        else -> "打开"
    }
    val badgeColor = when {
        active -> GlassPalette.PrimaryInk
        hasResult -> GlassPalette.OkInk
        else -> GlassPalette.Ink2
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .whaleGroupSurface()
            .clickable(role = Role.Button, onClickLabel = "打开音频文件变声工坊", onClick = onClick)
            .padding(BusHomeGeometry.CARD_PADDING_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val iconColor = if (active) GlassPalette.Primary else GlassPalette.Ink2
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(WhaleRadius.Small)
                .background(GlassPalette.neutralFill()),
            contentAlignment = Alignment.Center,
        ) {
            AudioFileWaveGlyph(color = iconColor)
        }
        Spacer(Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "音频文件变声",
                fontSize = WhaleType.Body,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(700),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                fontSize = WhaleType.Caption,
                color = if (active) GlassPalette.PrimaryInk else GlassPalette.Ink3,
                style = WhaleType.Tabular,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        // 【去 AI 味 G5】可点卡片：状态改为纯文字，末尾一枚矢量箭头（不再是等宽字的描边胶囊）。
        Text(text = badgeText, fontSize = WhaleType.Caption, color = badgeColor, fontWeight = FontWeight(600), style = WhaleType.Tabular, maxLines = 1)
        Spacer(Modifier.width(8.dp))
        WhaleGlyphIcon(WhaleGlyph.FORWARD, tint = GlassPalette.Ink3, size = 14.dp)
    }
}

/**
 * 离线音频文件变声工坊弹窗：选文件 → 流式推理进度 → 原声/变声 A/B 对比试听 → 分享 WAV。
 */
@Composable
fun GlassOfflineConvertDialog(
    vm: RvcViewModel,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val state by vm.offlineConvert.collectAsStateWithLifecycle()
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val currentRoleId by vm.currentRoleId.collectAsStateWithLifecycle()
    val reduceMotion = LocalGlassReduceMotion.current
    // T-107 F3：只有当前角色确有已验收的离线混合 FP16 附图时才出现高精度开关（零假功能）。
    val offlineVariant by vm.offlineVariant.collectAsStateWithLifecycle()
    val offlineHighPrecision by vm.offlineHighPrecision.collectAsStateWithLifecycle()
    LaunchedEffect(currentRoleId) { vm.refreshOfflineQuality() }

    val curRoleName = roles.firstOrNull { it.modelId == currentRoleId }?.name?.let(::voiceDisplayName) ?: "当前音色"
    val pitch = vm.paramsKey()
    val rms = vm.paramsRms()
    val idx = vm.paramsIdx()
    val prot = vm.paramsProt()

    // A/B 试听播放器状态："orig" | "conv" | null
    var playingTrack by remember { mutableStateOf<String?>(null) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }

    fun stopPlayback() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        playingTrack = null
    }

    fun togglePlay(kind: String, uri: Uri) {
        if (playingTrack == kind) {
            stopPlayback()
            return
        }
        stopPlayback()
        runCatching {
            val mp = MediaPlayer().apply {
                setDataSource(ctx, uri)
                setOnPreparedListener { readyPlayer ->
                    if (player === readyPlayer) {
                        runCatching { readyPlayer.start() }.onFailure {
                            stopPlayback()
                            vm.showNotice("试听播放失败：${it.message ?: "无法启动播放"}")
                        }
                    } else {
                        runCatching { readyPlayer.release() }
                    }
                }
                setOnCompletionListener {
                    playingTrack = null
                    runCatching { release() }
                    player = null
                }
                setOnErrorListener { _, _, _ ->
                    playingTrack = null
                    runCatching { release() }
                    player = null
                    true
                }
                prepareAsync()
            }
            player = mp
            playingTrack = kind
        }.onFailure {
            stopPlayback()
            vm.showNotice("试听播放失败：${it.message ?: "无法解码该音频"}")
        }
    }

    DisposableEffect(Unit) {
        onDispose { stopPlayback() }
    }

    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("audio/wav"),
    ) { target ->
        if (target != null) vm.exportOfflineResult(target)
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            stopPlayback()
            vm.startOfflineConvert(uri)
        }
    }

    val animProgress by animateFloatAsState(
        targetValue = state.progress.coerceIn(0f, 1f),
        animationSpec = if (reduceMotion) snap() else tween(220),
        label = "offline-progress",
    )

    // 与统一弹窗骨架（WhaleDialog）同一套圆角、底面与描边。
    val dialogShape = RoundedCornerShape(GlassPalette.cardRadius().dp)

    Dialog(
        onDismissRequest = {
            if (!state.running) {
                stopPlayback()
                onDismiss()
            }
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = BusHomeGeometry.PAGE_SIDE_PADDING_DP.dp, vertical = 24.dp)
                .clip(dialogShape)
                .background(GlassPalette.modalDialogSurface())
                .border(1.dp, GlassPalette.LineStrong, dialogShape)
                .padding(BusHomeGeometry.CARD_PADDING_DP.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 标题栏（固定）
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "音频文件变声工坊",
                        fontSize = WhaleType.Headline,
                        color = GlassPalette.Ink,
                        fontWeight = FontWeight(700),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "最长 5 分钟 · 导出 48 kHz WAV",
                        fontSize = WhaleType.Caption,
                        color = GlassPalette.Ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // 【第四波 7b】可见 32dp 圆钮，触控热区补足 48dp，读屏朗读「关闭」。
                Box(
                    modifier = Modifier
                        .size(WhaleDialogPolicy.MIN_TOUCH_DP.dp)
                        .clickable(enabled = !state.running, role = Role.Button, onClickLabel = "关闭变声工坊") {
                            stopPlayback()
                            onDismiss()
                        }
                        .semantics { contentDescription = "关闭" },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(GlassPalette.neutralFill()),
                        contentAlignment = Alignment.Center,
                    ) {
                        WhaleGlyphIcon(
                            WhaleGlyph.CLOSE,
                            tint = if (state.running) GlassPalette.Ink3.copy(alpha = .4f) else GlassPalette.Ink2,
                            size = 14.dp,
                        )
                    }
                }
            }

            // T-111：标题与底部主按钮固定，中间正文是唯一一层滚动；小屏或大字号下按钮不会被挤出屏幕。
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 当前生效音色与参数：名字独占一行，参数在下一行，长音色名不再被参数挤没。
                val wellShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(wellShape)
                        .glassWell(wellShape)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = curRoleName,
                        fontSize = WhaleType.Body,
                        color = GlassPalette.Ink,
                        fontWeight = FontWeight(600),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${BusHomeCopy.paramsLine(pitch, idx, rms)} · 辅音保护 ${VoiceParamText.format(prot)}",
                        fontSize = WhaleType.Micro,
                        color = GlassPalette.Ink2,
                        style = WhaleType.Tabular,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text("同时使用当前机架效果", fontSize = WhaleType.Micro, color = GlassPalette.Ink3)
                }

                if (offlineVariant != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
                            .clip(wellShape)
                            .glassWell(wellShape)
                            .toggleable(
                                value = offlineHighPrecision,
                                enabled = !state.running,
                                role = Role.Switch,
                                onValueChange = { vm.setOfflineHighPrecision(it) },
                            )
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("高精度（混合 FP16）", fontSize = WhaleType.Body, color = GlassPalette.Ink, fontWeight = FontWeight(600))
                            Text("更慢、更占内存；失败会自动改用标准精度重跑一次", fontSize = WhaleType.Micro, color = GlassPalette.Ink3)
                        }
                        // 整行是读屏唯一的开关，右侧只负责显示，与全站开关行一致。
                        Box(Modifier.clearAndSetSemantics { }) {
                            GlassSwitch(on = offlineHighPrecision, enabled = !state.running, onChange = { vm.setOfflineHighPrecision(it) })
                        }
                    }
                }

                // 实时变声占用提示
                if (halActive) {
                    Text(
                        text = "实时变声正在运行，先停止变声再转换文件。",
                        fontSize = WhaleType.Caption,
                        color = GlassPalette.WarnInk,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(wellShape)
                            .background(GlassPalette.warnSoft())
                            .padding(12.dp),
                    )
                }

                // 进度区（转换中显示）
                if (state.running) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(wellShape)
                            .glassWell(wellShape)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = state.stage,
                                fontSize = WhaleType.Callout,
                                color = GlassPalette.Ink,
                                fontWeight = FontWeight(600),
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "${(animProgress * 100).toInt()}%",
                                fontSize = WhaleType.Caption,
                                color = GlassPalette.PrimaryInk,
                                style = WhaleType.Tabular,
                                fontWeight = FontWeight(700),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(GlassPalette.PillShape)
                                .background(GlassPalette.Line),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(animProgress.coerceAtLeast(0.03f))
                                    .height(6.dp)
                                    .clip(GlassPalette.PillShape)
                                    .background(GlassPalette.Primary),
                            )
                        }
                        if (state.detail.isNotBlank()) {
                            Text(
                                text = state.detail,
                                fontSize = WhaleType.Micro,
                                color = GlassPalette.Ink3,
                                style = WhaleType.Tabular,
                            )
                        }
                    }
                }

                // 错误提示
                state.error?.let { err ->
                    Text(
                        text = err,
                        fontSize = WhaleType.Caption,
                        color = GlassPalette.DangerInk,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(wellShape)
                            .background(GlassPalette.dangerSoft())
                            .padding(12.dp),
                    )
                }

                // 转换结果 + A/B 对比试听 + 分享 WAV
                state.result?.let { res ->
                    if (!state.running) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(wellShape)
                                .glassWell(wellShape)
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = res.sourceName,
                                    fontSize = WhaleType.Callout,
                                    color = GlassPalette.Ink,
                                    fontWeight = FontWeight(600),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val truncTag = if (res.truncated) " · 已截断至 5 分钟" else ""
                                val failTag = if (res.failedBlocks > 0) " · ${res.failedBlocks} 块失败已补静音" else ""
                                Text(
                                    text = "输出 ${"%.1f".format(res.outputDurationSec)}s · 耗时 ${"%.1f".format(res.elapsedMs / 1000.0)}s · RTF ${"%.2f".format(res.rtf)}x$truncTag$failTag",
                                    fontSize = WhaleType.Micro,
                                    // 有补静音就不再用绿色报喜：这条结果需要用户留意。
                                    color = if (res.failedBlocks > 0) GlassPalette.WarnInk else GlassPalette.OkInk,
                                    style = WhaleType.Tabular,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OfflineActionPill(
                                    label = if (playingTrack == "orig") "停止原声" else "听原声",
                                    glyph = if (playingTrack == "orig") WhaleGlyph.STOP else WhaleGlyph.PLAY,
                                    active = playingTrack == "orig",
                                    accent = false,
                                    modifier = Modifier.weight(1f),
                                    onClick = { togglePlay("orig", res.sourceUri) },
                                )
                                OfflineActionPill(
                                    label = if (playingTrack == "conv") "停止变声" else "听变声",
                                    glyph = if (playingTrack == "conv") WhaleGlyph.STOP else WhaleGlyph.PLAY,
                                    active = playingTrack == "conv",
                                    accent = true,
                                    modifier = Modifier.weight(1f),
                                    onClick = { togglePlay("conv", Uri.fromFile(res.outputFile)) },
                                )
                            }

                            OfflineActionPill(
                                label = "保存 48kHz WAV 到文件…",
                                active = false,
                                accent = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    stopPlayback()
                                    val base = res.sourceName.substringBeforeLast('.').ifBlank { "whale" }.take(60)
                                    saveLauncher.launch("${base}_鲸变.wav")
                                },
                            )

                            OfflineActionPill(
                                label = "分享 WAV 到微信或其他应用",
                                active = false,
                                accent = false,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    stopPlayback()
                                    runCatching {
                                        val contentUri = FileProvider.getUriForFile(
                                            ctx,
                                            "${BuildConfig.APPLICATION_ID}.fileprovider",
                                            res.outputFile,
                                        )
                                        val send = Intent(Intent.ACTION_SEND).apply {
                                            type = "audio/wav"
                                            putExtra(Intent.EXTRA_STREAM, contentUri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        ctx.startActivity(
                                            Intent.createChooser(send, "分享变声音频").apply {
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            },
                                        )
                                    }.onFailure {
                                        vm.showNotice("分享失败：${it.message}")
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // 底部主按钮（选文件 / 取消）。【第四波 7b】统一为 48dp 大按钮，取消转换为危险红色。
            if (state.running) {
                WhaleButton(
                    "取消转换",
                    onClick = { vm.cancelOfflineConvert() },
                    Modifier.fillMaxWidth(),
                    tier = WhaleButtonTier.LARGE,
                    style = WhaleButtonStyle.DANGER,
                )
            } else {
                val canPick = !halActive
                WhaleButton(
                    if (state.result != null) "选择其他音频 / 视频文件" else "选择音频 / 视频文件开始变声",
                    onClick = { filePicker.launch(arrayOf("audio/*", "video/*")) },
                    Modifier.fillMaxWidth(),
                    tier = WhaleButtonTier.LARGE,
                    style = WhaleButtonStyle.PRIMARY,
                    enabled = canPick,
                )
            }
        }
    }
}

@Composable
private fun OfflineActionPill(
    label: String,
    active: Boolean,
    accent: Boolean,
    modifier: Modifier = Modifier,
    glyph: WhaleGlyph? = null,
    onClick: () -> Unit,
) {
    // 与 WhaleButton 同一套：中性底胶囊，强调只用主色字；正在播放的那颗是主色实底。
    val fg = when {
        active -> GlassPalette.OnPrimary
        accent -> GlassPalette.PrimaryInk
        else -> GlassPalette.Ink
    }
    Row(
        modifier = modifier
            .clip(GlassPalette.PillShape)
            .background(if (active) GlassPalette.Primary else GlassPalette.neutralFill())
            .heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        glyph?.let { WhaleGlyphIcon(it, tint = fg, size = 14.dp) }
        Text(
            text = label,
            fontSize = WhaleType.Callout,
            color = fg,
            fontWeight = FontWeight(600),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AudioFileWaveGlyph(color: Color) {
    Canvas(Modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        // 5 根简洁音频频谱柱
        val xs = floatArrayOf(0.16f, 0.33f, 0.50f, 0.67f, 0.84f)
        val hs = floatArrayOf(0.26f, 0.54f, 0.78f, 0.46f, 0.30f)
        for (i in xs.indices) {
            val x = w * xs[i]
            val half = h * hs[i] * 0.5f
            drawLine(
                color = color,
                start = Offset(x, h * 0.5f - half),
                end = Offset(x, h * 0.5f + half),
                strokeWidth = sw,
                cap = StrokeCap.Round,
            )
        }
    }
}
