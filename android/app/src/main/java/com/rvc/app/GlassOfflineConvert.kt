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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import top.yukonga.miuix.kmp.basic.Text

/**
 * 总线页底部精炼入口卡：点击前往「音频文件变声工坊」。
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
        active -> GlassPalette.PrimaryInk
        hasResult -> GlassPalette.Ok
        else -> GlassPalette.Ink2
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .whaleGroupSurface()
            .clickable(role = Role.Button, onClickLabel = "打开音频文件变声工坊", onClick = onClick)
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
                fontSize = 12.sp,
                color = if (active) GlassPalette.PrimaryInk else GlassPalette.Ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        // 【去 AI 味 G5】可点卡片：状态改为纯文字，末尾一枚矢量箭头（不再是等宽字的描边胶囊）。
        Text(text = badgeText, style = WhaleType.Tabular, fontSize = WhaleType.Caption, color = badgeColor, fontWeight = FontWeight(600), maxLines = 1)
        Spacer(Modifier.width(6.dp))
        com.rvc.app.ui.design.WhaleGlyphIcon(com.rvc.app.ui.design.WhaleGlyph.FORWARD, tint = GlassPalette.Ink3, size = 14.dp)
    }
}


/** 独立工坊。转换任务仍由原 VM 持有，离页只收起试听。 */
@Composable
internal fun GlassOfflineWorkshop(
    vm: RvcViewModel,
    contentPadding: PaddingValues,
    active: Boolean,
    onGoBus: () -> Unit,
    onGoModel: () -> Unit,
    onGoRack: () -> Unit,
    onGoVmic: () -> Unit,
) {
    val ctx = LocalContext.current
    val state by vm.offlineConvert.collectAsStateWithLifecycle()
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val currentRoleId by vm.currentRoleId.collectAsStateWithLifecycle()
    val reduceMotion = LocalGlassReduceMotion.current
    // T-107 F3：只有当前角色确有已验收的离线混合 FP16 附图时才出现高精度开关（零假功能）。
    val acceptedVariant by vm.offlineVariant.collectAsStateWithLifecycle()
    val offlineHighPrecision by vm.offlineHighPrecision.collectAsStateWithLifecycle()

    val tier by vm.nativeTierSetting.collectAsStateWithLifecycle()
    LaunchedEffect(active, currentRoleId, tier) {
        if (active && currentRoleId != null) vm.refreshOfflineQuality()
    }
    val current = roles.firstOrNull { it.modelId == currentRoleId }
    val offlineVariant = acceptedVariant.takeIf { current != null && active }
    val rackEnabled by vm.rackEnabled.collectAsStateWithLifecycle()
    val avatarRevision by vm.avatarRevision.collectAsStateWithLifecycle()
    var editParams by remember(currentRoleId, active) { mutableStateOf(false) }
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
            val mp = MediaPlayer()
            player = mp
            mp.apply {
                setDataSource(ctx, uri)
                setOnPreparedListener { readyPlayer ->
                    if (player === readyPlayer && active) {
                        runCatching { readyPlayer.start() }.onFailure {
                            stopPlayback()
                            vm.showNotice("试听播放失败：${it.message ?: "无法启动播放"}")
                        }
                    } else {
                        runCatching { readyPlayer.release() }
                    }
                }
                setOnCompletionListener { finished ->
                    if (player === finished) stopPlayback()
                }
                setOnErrorListener { failed, _, _ ->
                    if (player === failed) stopPlayback()
                    true
                }
                prepareAsync()
            }
            playingTrack = kind
        }.onFailure {
            stopPlayback()
            vm.showNotice("试听播放失败：${it.message ?: "无法解码该音频"}")
        }
    }

    DisposableEffect(Unit) {
        onDispose { stopPlayback() }
    }


    LaunchedEffect(active) { if (!active) stopPlayback() }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) stopPlayback()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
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


    Column(
        Modifier.fillMaxSize().padding(contentPadding).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        WhalePageHeader(title = "变声工坊") { GlobalChannelPill(vm, onClick = onGoVmic) }
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val wellShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
            WorkshopReel(state, animProgress)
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

            // 进度、错误与成果优先露出。任务结束后试听、保存和分享仍用真实结果。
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
                            color = GlassPalette.PrimaryInk,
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

            // 错误提示
            state.error?.let { err ->
                Text(
                    text = err,
                    fontSize = 12.sp,
                    color = GlassPalette.Danger,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(wellShape)
                        .background(GlassPalette.Danger.copy(alpha = .11f))
                        .border(.7.dp, GlassPalette.Danger.copy(alpha = .32f), wellShape)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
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
                                val truncTag = if (res.truncated) " · 已截断至 5 分钟" else ""
                                val failTag = if (res.failedBlocks > 0) " · ${res.failedBlocks} 块失败已补静音" else ""
                                Text(
                                    text = "输出 ${"%.1f".format(res.outputDurationSec)}s · 耗时 ${"%.1f".format(res.elapsedMs / 1000.0)}s · RTF ${"%.2f".format(res.rtf)}x$truncTag$failTag",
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

            Column {
                AstraSection("转换设置", if (current != null) "调节参数" else "选音色",
                    if (state.running) null else ({ if (current == null) onGoModel() else editParams = true }))
                WhaleGroup {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
                            .clickable(enabled = !state.running, role = Role.Button, onClickLabel = "选择音色", onClick = onGoModel)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (current != null) {
                            RoleAvatarView(current.name, current.dir, size = 48.dp, revision = avatarRevision)
                        } else {
                            AstraArtwork(AstraArt.Whale, Modifier.size(48.dp))
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(current?.name ?: "选择端上直导音色", fontSize = WhaleType.Control,
                                color = GlassPalette.Ink, fontWeight = FontWeight.Bold,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (current != null) {
                                val v = voiceReadout(vm)
                                Text("音高 ${v.signedPitch} 半音 · 音色度 ${v.indexPercent}%\n" +
                                    "音量比 ${v.rmsPercent}% · 保护 ${VoiceParamText.format(v.protect)}",
                                    fontSize = WhaleType.Caption, style = WhaleType.Tabular, color = GlassPalette.Ink2)
                            }
                        }
                        if (!state.running) WhaleGlyphIcon(WhaleGlyph.FORWARD, tint = GlassPalette.Ink2, size = 16.dp)
                    }
                    WhaleRowDivider()
                    WhaleRow("效果机架", value = if (rackEnabled) "已启用" else "已关闭",
                        onClick = if (state.running) null else onGoRack, onClickLabel = "查看机架预设")
                    WhaleRow("输出格式", value = "WAV · 48 kHz", last = true)
                }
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
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("高精度（混合 FP16）", fontSize = 14.sp, color = GlassPalette.Ink, fontWeight = FontWeight(600))
                        Text("耗时和内存增加，失败时改用标准精度重试一次", fontSize = 11.sp, color = GlassPalette.Ink3)
                    }
                    Text(
                        text = if (offlineHighPrecision) "已开" else "已关",
                        fontSize = 13.sp,
                        color = if (offlineHighPrecision) GlassPalette.PrimaryInk else GlassPalette.Ink3,
                        fontWeight = FontWeight(600),
                    )
                }
            }

            Spacer(Modifier.height(2.dp))
        }
        // 底部主按钮（选文件 / 取消）。明确提示选择后立即转换，和文件选择器回调保持一致。
        if (state.running) {
            WhaleButton("取消转换", onClick = { vm.cancelOfflineConvert() }, Modifier.fillMaxWidth(),
                tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.DANGER, shape = WhaleRadius.Medium)
        } else if (halActive) {
            WhaleButton("前往总线停止实时变声", onClick = onGoBus, Modifier.fillMaxWidth(),
                tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.TONAL, shape = WhaleRadius.Medium)
        } else if (current == null) {
            WhaleButton("去音色库选择音色", onClick = onGoModel, Modifier.fillMaxWidth(),
                tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.PRIMARY, shape = WhaleRadius.Medium)
        } else {
            val canPick = active && !halActive && !state.running
            WhaleButton(
                if (state.result == null) "选取文件并开始转换" else "选取其他文件并转换",
                onClick = { stopPlayback(); filePicker.launch(arrayOf("audio/*", "video/*")) },
                Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.PRIMARY,
                enabled = canPick, shape = WhaleRadius.Medium,
            )
        }
    }
    if (editParams && active && current != null && !state.running) {
        VoiceParamsSheet(vm, current.name) { editParams = false }
    }
}

/** No synthetic waveform. The scale shows elapsed conversion progress or the actual result duration. */
@Composable
private fun WorkshopReel(state: RvcViewModel.OfflineConvertUiState, progress: Float) {
    val result = state.result.takeUnless { state.running }
    val primary = GlassPalette.WaveOutput
    val accent = GlassPalette.WaveEnd
    val tick = GlassPalette.Ink3.copy(alpha = .42f)
    val ratio = when {
        state.running -> progress
        result != null -> 1f
        else -> 0f
    }
    Column(Modifier.fillMaxWidth().astraHero().padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(when {
                    state.running -> "正在转换"
                    result != null -> "上次输出"
                    else -> "离线转换"
                }, color = GlassPalette.Ink2, fontSize = WhaleType.Caption, fontWeight = FontWeight.SemiBold)
                Text(result?.sourceName ?: if (state.running) state.stage else "音频或视频",
                    color = GlassPalette.Ink, fontWeight = FontWeight(800), fontSize = WhaleType.Reading,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(if (result != null) "WAV · 48 kHz" else "读取音轨 · 仅在本机处理",
                    color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
            }
            AstraArtwork(AstraArt.Tape, Modifier.width(128.dp).height(104.dp), plate = false)
        }
        Canvas(Modifier.fillMaxWidth().height(28.dp)) {
            for (i in 0..50) {
                val x = size.width * (i / 50f)
                val half = size.height * if (i % 5 == 0) .42f else .19f
                val color = if (i < ratio * 51f) androidx.compose.ui.graphics.lerp(primary, accent, i / 50f) else tick
                drawLine(color, Offset(x, center.y - half), Offset(x, center.y + half), 2.dp.toPx(), StrokeCap.Round)
            }
        }
        val end = when {
            state.running -> "${(progress * 100).toInt()}%"
            result != null -> "${"%.1f".format(result.outputDurationSec)} 秒"
            else -> "最长 5 分钟"
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(if (ratio > 0) "起点" else "MP3 / M4A / WAV", fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
            Text(end, fontSize = WhaleType.Caption, color = GlassPalette.Ink2, style = WhaleType.Tabular)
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
        active -> GlassPalette.OnPrimary
        accent -> GlassPalette.PrimaryInk
        else -> GlassPalette.Ink
    }
    Box(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(.8.dp, border, shape)
            .heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = fg,
            fontWeight = FontWeight(600),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun AudioFileWaveGlyph(color: Color) {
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
