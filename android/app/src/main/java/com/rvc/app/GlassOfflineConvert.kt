package com.rvc.app

import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.nativeengine.VoiceParamDefaults
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleStatusTag
import com.rvc.app.ui.design.WhaleTone
import top.yukonga.miuix.kmp.basic.Text

/**
 * 总线页底部精炼入口卡：点击前往「工坊」页，转换中与有成品时把进度 / 结果带回总线。
 * 【T-120】底栏已有独立的工坊席位时不出现（见 [OfflineConvertFeature.busCardVisible]），只在退回四席时使用。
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
        state.running -> state.stage + if (state.detail.isNotBlank()) " · ${voiceDisplayName(state.detail)}" else ""
        state.result != null -> "已生成 ${"%.1f".format(state.result.outputDurationSec)} 秒 · 点开试听或分享"
        else -> "音频、视频都行"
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

/** 工坊页面要跟着重组的那一份状态：去掉进度，其余字段没变就还是同一个对象。 */
internal fun workshopPageState(live: State<RvcViewModel.OfflineConvertUiState>): State<RvcViewModel.OfflineConvertUiState> =
    derivedStateOf(structuralEqualityPolicy()) { live.value.copy(progress = 0f) }

/** 磁带插画的画幅；光晕半径按它取，最亮的一段只落在插画后面。 */
private const val REEL_ART_WIDTH_DP = 128f
private const val REEL_ART_HEIGHT_DP = 104f

/**
 * T-119 独立工坊页：选文件 → 流式推理进度 → 原声 / 变声 A/B 对比试听 → 保存或分享 WAV。
 * 转换任务、互斥租约与结果都在 ViewModel 里：离开本页只停试听，不打断转换，回来接着看进度。
 */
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
    // T-121：转换时进度每处理一块就变一次。页面只跟着阶段、结果这些真正会换内容的字段重组，进度留给磁带卡里的叶子自己读。
    val live = vm.offlineConvert.collectAsStateWithLifecycle()
    val state by remember { workshopPageState(live) }
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val currentRoleId by vm.currentRoleId.collectAsStateWithLifecycle()
    val avatarRevision by vm.avatarRevision.collectAsStateWithLifecycle()
    val rackEnabled by vm.rackEnabled.collectAsStateWithLifecycle()
    val tier by vm.nativeTierSetting.collectAsStateWithLifecycle()
    // T-107 F3：只有当前角色确有已验收的离线混合 FP16 附图时才出现高精度开关（零假功能）。
    val offlineVariant by vm.offlineVariant.collectAsStateWithLifecycle()
    val offlineHighPrecision by vm.offlineHighPrecision.collectAsStateWithLifecycle()
    val developer by DeveloperMode.unlocked.collectAsStateWithLifecycle()
    // 每次进来、换音色或换档位都重新核对一次附图还在不在。
    LaunchedEffect(active, currentRoleId, tier) { if (active) vm.refreshOfflineQuality() }

    val current = roles.firstOrNull { it.modelId == currentRoleId }
    var editParams by remember(currentRoleId, active) { mutableStateOf(false) }
    var fitting by remember(active) { mutableStateOf(false) }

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
            // 先登记再准备：准备途中失败也能释放；迟到的回调只认自己还是不是当前这一个。
            player = mp
            playingTrack = kind
            mp.setDataSource(ctx, uri)
            mp.setOnPreparedListener { ready ->
                if (player === ready) {
                    runCatching { ready.start() }.onFailure {
                        stopPlayback()
                        vm.showNotice("播放失败：${PlainWords.why(it)}")
                    }
                }
            }
            mp.setOnCompletionListener { finished -> if (player === finished) stopPlayback() }
            mp.setOnErrorListener { failed, _, _ ->
                if (player === failed) {
                    stopPlayback()
                    vm.showNotice("播放失败：这个音频打不开")
                }
                true
            }
            mp.prepareAsync()
        }.onFailure {
            stopPlayback()
            vm.showNotice("播放失败：${PlainWords.why(it)}")
        }
    }

    // 切到别的页或退到后台时本页生命周期降到 STOP：只停试听，转换照常进行。
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stopPlayback() }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            stopPlayback()
        }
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

    val pageScroll = rememberPageScroll(GlassTab.WORKSHOP)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .padding(horizontal = BusHomeGeometry.PAGE_SIDE_PADDING_DP.dp),
        verticalArrangement = Arrangement.spacedBy(BusHomeGeometry.SECTION_SPACING_DP.dp),
    ) {
        // 标题栏（固定）
        WhalePageHeader(title = "变声工坊") { GlobalChannelPill(vm, onClick = onGoVmic) }

        // T-111：标题与底部主按钮固定，中间正文是唯一一层滚动；小屏或大字号下按钮不会被挤出屏幕。
        Column(
            modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(pageScroll),
            verticalArrangement = Arrangement.spacedBy(BusHomeGeometry.SECTION_SPACING_DP.dp),
        ) {
            WorkshopReel(state) { live.value.progress.coerceIn(0f, 1f) }

            // 实时变声占用提示
            if (halActive) WorkshopNote("正在实时变声，停下来才能转换文件。", WhaleTone.WARN)

            // 错误提示
            state.error?.let { WorkshopNote(it, WhaleTone.DANGER) }

            // 转换结果 + A/B 对比试听 + 保存 / 分享 WAV
            state.result?.let { res ->
                if (!state.running) {
                    WhaleGroup(header = "试听与导出") {
                        WhaleGroupBlock(last = true) {
                            // 时长和格式磁带卡上写着，这里只说花了多久和需要留意的事。
                            val notes = listOfNotNull(
                                "转换用了 ${"%.1f".format(res.elapsedMs / 1000.0)} 秒",
                                "只取了前 5 分钟".takeIf { res.truncated },
                                "${res.failedBlocks} 段没转成，已留空".takeIf { res.failedBlocks > 0 },
                                "RTF ${"%.2f".format(res.rtf)}x".takeIf { developer },
                            )
                            Text(
                                text = notes.joinToString(" · "),
                                fontSize = WhaleType.Caption,
                                // 有补静音就不再用绿色报喜：这条结果需要用户留意。
                                color = if (res.failedBlocks > 0) GlassPalette.WarnInk else GlassPalette.OkInk,
                                style = WhaleType.Tabular,
                            )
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
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OfflineActionPill(
                                    label = "保存到文件",
                                    active = false,
                                    accent = false,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        stopPlayback()
                                        val base = res.sourceName.substringBeforeLast('.').ifBlank { "whale" }.take(60)
                                        saveLauncher.launch("${base}_鲸变.wav")
                                    },
                                )
                                OfflineActionPill(
                                    label = "分享",
                                    active = false,
                                    accent = false,
                                    modifier = Modifier.weight(1f),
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
                                            vm.showNotice("分享失败：${PlainWords.why(it)}")
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // 本次转换用到的设置。转换中只读：引擎已经带着开始时的设置在跑，改了也不会影响这一次。
            val editable = !state.running
            WhaleGroup(header = "转换设置") {
                WorkshopVoiceRow(
                    vm = vm,
                    role = current,
                    avatarRevision = avatarRevision,
                    onClick = onGoModel.takeIf { editable },
                )
                WhaleRowDivider()
                if (current != null && editable) {
                    WhaleRow("调节声音参数", onClick = { editParams = true }, onClickLabel = "打开音色参数")
                    WhaleRow(FittingCopy.TITLE, note = FittingCopy.ENTRY, onClick = { stopPlayback(); fitting = true }, onClickLabel = "打开试衣间")
                }
                WhaleRow(
                    "效果机架",
                    value = if (rackEnabled) "已打开" else "已关闭",
                    onClick = onGoRack.takeIf { editable },
                    onClickLabel = "打开机架",
                    last = offlineVariant == null,
                )
                if (offlineVariant != null) {
                    WhaleSwitchRow(
                        title = "高精度",
                        note = "更慢、更占内存，转不成会自动换回标准精度",
                        checked = offlineHighPrecision,
                        onCheckedChange = { vm.setOfflineHighPrecision(it) },
                        enabled = editable,
                        last = true,
                    )
                }
            }
        }

        // 底部主按钮（选文件 / 取消）：永远只有一颗，写明按下去会发生什么。
        when {
            state.running -> WhaleButton(
                "取消转换",
                onClick = { vm.cancelOfflineConvert() },
                Modifier.fillMaxWidth(),
                tier = WhaleButtonTier.LARGE,
                style = WhaleButtonStyle.DANGER,
            )
            halActive -> WhaleButton(
                "去总线停止变声",
                onClick = onGoBus,
                Modifier.fillMaxWidth(),
                tier = WhaleButtonTier.LARGE,
                style = WhaleButtonStyle.TONAL,
            )
            current == null -> WhaleButton(
                "先选一个音色",
                onClick = onGoModel,
                Modifier.fillMaxWidth(),
                tier = WhaleButtonTier.LARGE,
                style = WhaleButtonStyle.PRIMARY,
            )
            else -> WhaleButton(
                if (state.result != null) "换个文件再转" else "选择文件，开始转换",
                onClick = {
                    stopPlayback()
                    filePicker.launch(arrayOf("audio/*", "video/*"))
                },
                Modifier.fillMaxWidth(),
                tier = WhaleButtonTier.LARGE,
                style = WhaleButtonStyle.PRIMARY,
            )
        }
    }

    if (editParams && current != null && !state.running) {
        VoiceParamsSheet(vm, current.name) { editParams = false }
    }
    if (fitting) FittingRoomSheet(vm) { fitting = false }
}

/** 刻度条的颜色与走到哪了；[done] 只在绘制阶段读。 */
private data class ReelScale(val from: Color, val to: Color, val idle: Color, val done: State<Float>)

/** 五十一根刻度是一条建好就不变的路径：走过的一段上色、没走到的一段留灰，每帧只画两笔，不再逐根算位置和颜色。 */
private val ReelScaleDraw: CacheDrawScope.(ReelScale) -> DrawResult = { scale ->
    val inset = 1.dp.toPx()
    val span = size.width - 2f * inset
    val ticks = Path().apply {
        for (i in 0..ReelTicks.LAST) {
            val x = inset + span * i / ReelTicks.LAST
            val half = size.height * if (i % 5 == 0) .42f else .20f
            moveTo(x, size.height / 2f - half)
            lineTo(x, size.height / 2f + half)
        }
    }
    val line = Stroke(2.dp.toPx(), cap = StrokeCap.Round)
    val sweep = Brush.horizontalGradient(List(9) { lerp(scale.from, scale.to, it / 8f) }, startX = inset, endX = inset + span)
    onDrawBehind {
        val split = inset + span * ReelTicks.split(scale.done.value)
        if (split > 0f) clipRect(right = split) { drawPath(ticks, sweep, style = line) }
        if (split < size.width) clipRect(left = split) { drawPath(ticks, scale.idle, style = line) }
    }
}

/** 磁带刻度的分界（纯 JVM，可单测）。 */
internal object ReelTicks {
    const val LAST = 50

    /** 进度走到 [done] 时，上色与留灰的分界在整条里的位置：总落在两根刻度正中，不会把一根刻度切成两种颜色。 */
    fun split(done: Float): Float = when {
        !(done > 0f) -> -1f
        done >= 1f -> 2f
        else -> ((done * LAST).toInt() + .5f) / LAST
    }
}

/** 转换中的刻度条：自己收进度、自己过渡、自己报给读屏，整张卡与整页都不跟着重组。 */
@Composable
private fun ReelProgressScale(running: Boolean, finished: Boolean, progress: () -> Float) {
    val reduceMotion = LocalGlassReduceMotion.current
    val target = when {
        running -> progress()
        finished -> 1f
        else -> 0f
    }
    val done = animateFloatAsState(target, if (reduceMotion || !running) snap() else tween(220), label = "offline-progress")
    val scale = ReelScale(GlassPalette.Primary, GlassPalette.waveOutputEnd(), GlassPalette.Ink3.copy(alpha = .42f), done)
    Spacer(
        Modifier.fillMaxWidth().height(24.dp)
            .then(
                if (!running) Modifier.clearAndSetSemantics { } else Modifier.semantics {
                    contentDescription = "转换进度"
                    progressBarRangeInfo = ProgressBarRangeInfo(progress(), 0f..1f)
                },
            )
            .isolateRedraw()
            .drawCached(scale, ReelScaleDraw),
    )
}

/** 刻度条右下角的读数；百分比变化只重组这几个字。 */
@Composable
private fun ReelReading(state: RvcViewModel.OfflineConvertUiState, progress: () -> Float) {
    val result = state.result
    val reelEnd = when {
        state.running -> "${(progress() * 100).toInt()}%"
        result != null -> "${"%.1f".format(result.outputDurationSec)} 秒"
        else -> "最长 5 分钟"
    }
    Text(text = reelEnd, fontSize = WhaleType.Caption, color = GlassPalette.Ink2, style = WhaleType.Tabular, maxLines = 1)
}

/**
 * 磁带主卡：在转什么、转到哪了。刻度就是进度条（不是波形，不假装画出了声音的样子），
 * 没有任务时停在 0，有成品时走满并写出真实时长。
 */
@Composable
private fun WorkshopReel(state: RvcViewModel.OfflineConvertUiState, progress: () -> Float) {
    val result = state.result.takeUnless { state.running }
    val tag = when {
        state.running -> "正在转换" to WhaleTone.INFO
        result != null -> "上次输出" to (if (result.failedBlocks > 0) WhaleTone.WARN else WhaleTone.OK)
        state.error != null -> "没有完成" to WhaleTone.WARN
        else -> "待转换" to WhaleTone.NEUTRAL
    }
    val headline = when {
        state.running -> state.stage
        result != null -> result.sourceName
        else -> "音频或视频文件"
    }
    val detail = when {
        state.running -> voiceDisplayName(state.detail)
        result != null -> "WAV · 48 kHz"
        else -> "只在本机处理，不会上传"
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .whaleGroupSurface()
            // 与总线主卡同一套：不透明卡片底 + 右上角一团静态光晕，字色推导已把它算进去。
            .background(GlassPalette.Surface)
            .busHeroGlow(2f * (BusHomeGeometry.CARD_PADDING_DP + REEL_ART_WIDTH_DP))
            .padding(BusHomeGeometry.CARD_PADDING_DP.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                WhaleStatusTag(tag.first, tag.second)
                Text(
                    text = headline,
                    fontSize = WhaleType.Headline,
                    color = GlassPalette.Ink,
                    fontWeight = FontWeight(700),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detail.isNotBlank()) {
                    Text(
                        text = detail,
                        fontSize = WhaleType.Caption,
                        color = GlassPalette.Ink2,
                        style = WhaleType.Tabular,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            AstraArtwork(AstraArt.Tape, Modifier.width(REEL_ART_WIDTH_DP.dp).height(REEL_ART_HEIGHT_DP.dp), plate = false)
        }
        ReelProgressScale(running = state.running, finished = result != null, progress = progress)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = when {
                    state.running -> "转换进度"
                    result != null -> "输出时长"
                    else -> "MP3 / M4A / WAV / 视频"
                },
                modifier = Modifier.weight(1f),
                fontSize = WhaleType.Caption,
                color = GlassPalette.Ink2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ReelReading(state, progress)
        }
    }
}

/** 占用 / 失败提示：同色柔底压在不透明卡片底上，雾面背景上也读得清；读屏会主动念出来。 */
@Composable
private fun WorkshopNote(text: String, tone: WhaleTone) {
    Text(
        text = text,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(GlassPalette.wellRadius().dp))
            .background(GlassPalette.Surface)
            .background(GlassPalette.toneSoft(tone))
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(12.dp),
        fontSize = WhaleType.Callout,
        color = GlassPalette.toneInk(tone),
    )
}

/** 当前生效音色与参数：名字独占一行，参数在下一行，长音色名不会被参数挤没。 */
@Composable
private fun WorkshopVoiceRow(vm: RvcViewModel, role: RoleInfo?, avatarRevision: Long, onClick: (() -> Unit)?) {
    val keyText by vm.debugKey.collectAsStateWithLifecycle()
    val idxText by vm.debugIdx.collectAsStateWithLifecycle()
    val rmsText by vm.debugRms.collectAsStateWithLifecycle()
    val protText by vm.debugProt.collectAsStateWithLifecycle()
    val formantText by vm.debugFormant.collectAsStateWithLifecycle()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = "选择音色", onClick = onClick) else Modifier)
            .padding(horizontal = WhaleGroupPolicy.ROW_PADDING_H_DP.dp, vertical = WhaleGroupPolicy.ROW_PADDING_V_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (role != null) {
            RoleAvatarView(role.name, role.dir, size = 48.dp, revision = avatarRevision)
        } else {
            AstraArtwork(AstraArt.Whale, Modifier.size(48.dp).clip(WhaleRadius.Medium))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = role?.name?.let(::voiceDisplayName) ?: "还没有选择音色",
                fontSize = WhaleType.Body,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (role != null) {
                val pitch = if (role.pitched) VoiceParamText.parseKey(keyText) else null
                val idx = if (role.indexed) VoiceParamText.parse(idxText, VoiceParamDefaults.INDEX_RATE) else null
                val rms = VoiceParamText.parse(rmsText, VoiceParamDefaults.RMS_MIX)
                val prot = VoiceParamText.parse(protText, VoiceParamDefaults.PROTECT)
                val formant = VoiceParamText.parse(formantText, VoiceParamDefaults.FORMANT)
                Text(
                    text = BusHomeCopy.paramsLine(pitch, idx, rms) + (if (role.indexed) " · 辅音保护 ${VoiceParamText.format(prot)}" else "") +
                        if (formant != 0f) " · 共振峰 ${BusHomeCopy.signedTenths(formant)}" else "",
                    fontSize = WhaleType.Caption,
                    color = GlassPalette.Ink2,
                    style = WhaleType.Tabular,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onClick != null) WhaleGlyphIcon(WhaleGlyph.FORWARD, tint = GlassPalette.Ink3, size = 14.dp)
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

private val SpectrumDraw: CacheDrawScope.(Color) -> DrawResult = { ink ->
    val w = size.width
    val h = size.height
    val line = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round)
    val bars = Path().apply {
        fun bar(x: Float, tall: Float) {
            moveTo(w * x, h * (.5f - tall / 2f))
            lineTo(w * x, h * (.5f + tall / 2f))
        }
        bar(.16f, .26f)
        bar(.33f, .54f)
        bar(.50f, .78f)
        bar(.67f, .46f)
        bar(.84f, .30f)
    }
    onDrawBehind { drawPath(bars, ink, style = line) }
}

/** 五根频谱柱：总线入口卡与底栏「工坊」共用的图形，纯装饰。 */
@Composable
internal fun AudioFileWaveGlyph(color: Color, size: Dp = 20.dp) {
    Spacer(Modifier.size(size).drawCached(color, SpectrumDraw))
}
