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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
        state.running -> "${state.stage} ${(state.progress * 100).toInt()}%${if (state.detail.isNotBlank()) " · ${state.detail}" else ""}"
        state.result != null -> "已生成 ${"%.1f".format(state.result.outputDurationSec)}s · 点击试听或分享 WAV"
        else -> "MP3 / M4A / WAV / 视频音轨 · 免 Root"
    }
    val badgeText = when {
        active -> "${(state.progress * 100).toInt()}%"
        hasResult -> "已就绪"
        else -> "打开"
    }
    val badgeColor = when {
        active -> GlassPalette.Primary
        hasResult -> GlassPalette.Ok
        else -> GlassPalette.Ink2
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .glassMaterialCard()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val badgeBg = if (active) GlassPalette.primarySoft() else GlassPalette.wellBackground()
        val badgeRim = if (active) GlassPalette.primaryRim() else GlassPalette.wellBorder()
        val iconColor = if (active) GlassPalette.Primary else GlassPalette.Ink2
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(badgeBg)
                .border(.9.dp, badgeRim, RoundedCornerShape(12.dp)),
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
                fontSize = 15.sp,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(700),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                fontSize = 11.5.sp,
                color = if (active) GlassPalette.Primary else GlassPalette.Ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = badgeText,
            fontSize = 11.sp,
            color = badgeColor,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight(700),
            modifier = Modifier
                .clip(GlassPalette.PillShape)
                .background(
                    when {
                        active -> GlassPalette.primarySoft()
                        hasResult -> GlassPalette.okSoft()
                        else -> GlassPalette.wellBackground()
                    },
                )
                .border(
                    .7.dp,
                    when {
                        active -> GlassPalette.primaryRim()
                        hasResult -> GlassPalette.okRim()
                        else -> GlassPalette.wellBorder()
                    },
                    GlassPalette.PillShape,
                )
                .padding(horizontal = 9.dp, vertical = 3.5.dp),
        )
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

    val curRoleName = roles.firstOrNull { it.modelId == currentRoleId }?.name ?: "当前模型"
    val pitch = vm.paramsKey()
    val rms = vm.paramsRms()
    val idx = vm.paramsIdx()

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

    val light = GlassPalette.themeMode == "light"
    val dialogShape = RoundedCornerShape(24.dp)
    val dialogBg = when (GlassPalette.skin) {
        "frost" -> if (light) Color(0xF6F7FAFF) else Color(0xF5151B28)
        "clay" -> GlassPalette.Surface
        else -> if (light) Color(0xFAF8FAFD) else Color(0xFA131720)
    }
    val dialogRim = when (GlassPalette.skin) {
        "frost" -> if (light) Color.White.copy(alpha = .92f) else Color.White.copy(alpha = .16f)
        else -> GlassPalette.LineStrong
    }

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
                .padding(horizontal = 18.dp)
                .clip(dialogShape)
                .background(dialogBg)
                .border(1.dp, dialogRim, dialogShape)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 标题栏
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "音频文件变声工坊",
                        fontSize = 17.sp,
                        color = GlassPalette.Ink,
                        fontWeight = FontWeight(700),
                    )
                    Text(
                        text = "最长支持 5 分钟 · 自动复用当前模型与调参",
                        fontSize = 11.5.sp,
                        color = GlassPalette.Ink3,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(GlassPalette.wellBackground())
                        .border(.8.dp, GlassPalette.wellBorder(), CircleShape)
                        .clickable(enabled = !state.running) {
                            stopPlayback()
                            onDismiss()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "×",
                        fontSize = 17.sp,
                        color = if (state.running) GlassPalette.Ink3.copy(alpha = .4f) else GlassPalette.Ink2,
                        fontWeight = FontWeight(600),
                    )
                }
            }

            // 当前生效模型与参数预览条
            val wellShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(wellShape)
                    .glassWell(wellShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = curRoleName,
                    fontSize = 13.5.sp,
                    color = GlassPalette.Ink,
                    fontWeight = FontWeight(600),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val sign = if (pitch > 0) "+" else ""
                Text(
                    text = "音高 ${sign}${pitch} · RMS ${"%.2f".format(rms)} · 索引 ${"%.2f".format(idx)}",
                    fontSize = 11.sp,
                    color = GlassPalette.Ink2,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }

            // 实时变声占用提示
            if (halActive) {
                Text(
                    text = "实时变声正在运行：为避免冲突，请先停止实时变声再转换文件。",
                    fontSize = 12.sp,
                    color = GlassPalette.Warn,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(wellShape)
                        .background(GlassPalette.Warn.copy(alpha = .11f))
                        .border(.7.dp, GlassPalette.Warn.copy(alpha = .32f), wellShape)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }

            // 外部模型读取权限前置检测（返回前台自动刷新）
            var permTick by remember { mutableStateOf(0) }
            val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner) {
                val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
                    if (ev == androidx.lifecycle.Lifecycle.Event.ON_RESUME) permTick++
                }
                lifecycleOwner.lifecycle.addObserver(obs)
                onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
            }
            val missingAllFiles = remember(permTick, currentRoleId) { vm.core.needsAllFilesAccess() }
            if (missingAllFiles && state.error == null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(wellShape)
                        .background(GlassPalette.Warn.copy(alpha = .11f))
                        .border(.7.dp, GlassPalette.Warn.copy(alpha = .32f), wellShape)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "读取 /sdcard/models 模型需开启「所有文件访问」权限",
                        fontSize = 11.5.sp,
                        color = GlassPalette.Warn,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "去授权",
                        fontSize = 11.5.sp,
                        color = Color.White,
                        fontWeight = FontWeight(700),
                        modifier = Modifier
                            .clip(GlassPalette.PillShape)
                            .background(GlassPalette.Warn)
                            .clickable {
                                runCatching { ctx.startActivity(vm.core.allFilesAccessIntent()) }
                            }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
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
                            fontSize = 13.sp,
                            color = GlassPalette.Ink,
                            fontWeight = FontWeight(600),
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "${(animProgress * 100).toInt()}%",
                            fontSize = 12.sp,
                            color = GlassPalette.Primary,
                            fontFamily = FontFamily.Monospace,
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
                            fontSize = 11.sp,
                            color = GlassPalette.Ink3,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            // 错误提示（若为存储权限不足，附带一键跳转授权按钮）
            state.error?.let { err ->
                val needStoragePerm = vm.core.needsAllFilesAccess() ||
                    err.contains("所有文件访问") ||
                    err.contains("error number 13") ||
                    err.contains("EACCES")
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(wellShape)
                        .background(GlassPalette.Danger.copy(alpha = .11f))
                        .border(.7.dp, GlassPalette.Danger.copy(alpha = .32f), wellShape)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = err,
                        fontSize = 12.sp,
                        color = GlassPalette.Danger,
                    )
                    if (needStoragePerm) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(GlassPalette.Danger.copy(alpha = .16f))
                                .border(.8.dp, GlassPalette.Danger.copy(alpha = .45f), RoundedCornerShape(10.dp))
                                .clickable {
                                    vm.clearOfflineConvertError()
                                    runCatching { ctx.startActivity(vm.core.allFilesAccessIntent()) }
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "前往开启「所有文件访问」权限",
                                fontSize = 12.5.sp,
                                color = GlassPalette.Danger,
                                fontWeight = FontWeight(700),
                            )
                        }
                    }
                }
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
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = res.sourceName,
                                    fontSize = 13.sp,
                                    color = GlassPalette.Ink,
                                    fontWeight = FontWeight(600),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val truncTag = if (res.truncated) " · 已截断至5分钟" else ""
                                Text(
                                    text = "输出 ${"%.1f".format(res.outputDurationSec)}s · 耗时 ${"%.1f".format(res.elapsedMs / 1000.0)}s · RTF ${"%.2f".format(res.rtf)}x$truncTag",
                                    fontSize = 11.sp,
                                    color = GlassPalette.Ok,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OfflineActionPill(
                                label = if (playingTrack == "orig") "■ 停止原声" else "▶ 听原声",
                                active = playingTrack == "orig",
                                accent = false,
                                modifier = Modifier.weight(1f),
                                onClick = { togglePlay("orig", res.sourceUri) },
                            )
                            OfflineActionPill(
                                label = if (playingTrack == "conv") "■ 停止变声" else "▶ 听变声",
                                active = playingTrack == "conv",
                                accent = true,
                                modifier = Modifier.weight(1f),
                                onClick = { togglePlay("conv", Uri.fromFile(res.outputFile)) },
                            )
                        }

                        OfflineActionPill(
                            label = "分享 / 导出 WAV 到微信或文件管理器",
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

            // 底部主按钮（选文件 / 取消）
            val btnShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
            if (state.running) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(btnShape)
                        .background(GlassPalette.Danger.copy(alpha = .14f))
                        .border(.9.dp, GlassPalette.Danger.copy(alpha = .42f), btnShape)
                        .clickable { vm.cancelOfflineConvert() }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "取消转换",
                        fontSize = 14.sp,
                        color = GlassPalette.Danger,
                        fontWeight = FontWeight(700),
                    )
                }
            } else {
                val canPick = !halActive
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(btnShape)
                        .background(if (canPick) GlassPalette.Primary else GlassPalette.wellBackground())
                        .clickable(enabled = canPick) {
                            filePicker.launch(arrayOf("audio/*", "video/*"))
                        }
                        .padding(vertical = 12.5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (state.result != null) "选择其他音频 / 视频文件" else "选择音频 / 视频文件开始变声",
                        fontSize = 14.sp,
                        color = if (canPick) Color.White else GlassPalette.Ink3,
                        fontWeight = FontWeight(700),
                    )
                }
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
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    val bg = when {
        active -> GlassPalette.Primary
        accent -> GlassPalette.primarySoft()
        else -> GlassPalette.Surface
    }
    val border = when {
        active -> GlassPalette.Primary
        accent -> GlassPalette.primaryRim()
        else -> GlassPalette.Line
    }
    val fg = when {
        active -> Color.White
        accent -> GlassPalette.Primary
        else -> GlassPalette.Ink
    }
    Box(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(.8.dp, border, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 12.5.sp,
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
