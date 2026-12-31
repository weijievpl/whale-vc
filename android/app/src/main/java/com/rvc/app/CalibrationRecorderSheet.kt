/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaRecorder
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.audio.CalibrationPrompter
import com.rvc.app.audio.RecorderClock
import com.rvc.app.audio.Tuning
import com.rvc.app.audio.TuningAdvisor
import com.rvc.app.audio.VoiceCalibrationLevel
import com.rvc.app.audio.VoiceProfile
import com.rvc.app.audio.VoiceProfileAnalyzer
import com.rvc.app.audio.VoiceprintCard
import com.rvc.app.audio.WaveformRing
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.rvc.app.ui.design.PressRebound
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleSegmentedControl
import com.rvc.app.ui.design.pressRebound
import com.rvc.app.ui.design.rememberWhaleHaptics
import top.yukonga.miuix.kmp.basic.Text

/** 录音机的四个阶段：待录 / 录音中（含每段的准备）/ 分析中 / 结果页。 */
internal enum class RecorderStage { READY, RECORDING, ANALYZING, RESULT }

/**
 * 【PR 3】录音机式声纹标定（参考 HyperOS 系统录音机，零模糊 120Hz）。
 *
 * 顶：模式切换（3 秒建议 | 5 秒快标 | 25 秒精调）+ 关闭；中上：等宽大号计时 `00:00.00` + 极简段标 + 居中大字提词（只显示当前这一句，
 * 录音中轻微呼吸）；正中：纯 Canvas 实时滚动柱状波形（随真实麦克风电平从右向左滚，中轴固定播放头 + 底部整秒刻度）；
 * 底：红色录制 / 停止胶囊 + 重录。录完切到结果页：你的音高、房间底噪、噪声门建议，三种风味点一下整套套用、可撤回。
 *
 * T-135：第一段的准备时间没人说话，顺手录下房间有多吵；「3 秒建议」只算参数，不动已保存的声纹。
 *
 * 计时、波形与刻度都只在绘制阶段读帧时钟与电平环（[WaveformRing]），录音中不触发 Compose 重组；
 * 关闭 Sheet、离开页面或实时变声开启时立即停录并释放麦克风。录音只在内存里分析，不落盘。
 */
@Composable
internal fun CalibrationRecorderSheet(
    vm: RvcViewModel?,
    canCalibrate: Boolean,
    /** 移调对准的音高；null = 模型没有参考音，也没选过目标。 */
    targetCenterHz: Int?,
    onDismiss: () -> Unit,
    startMode: CalibrationPrompter.Mode = CalibrationPrompter.Mode.QUICK,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val voiceProfile = vm?.voiceProfile?.collectAsStateWithLifecycle()?.value
    val reduceMotion = LocalGlassReduceMotion.current

    var mode by remember { mutableStateOf(startMode) }
    fun previewCue(m: CalibrationPrompter.Mode) = when (m) {
        CalibrationPrompter.Mode.TUNE -> CalibrationPrompter.tune(CalibrationPrompter.Phase.IDLE)
        CalibrationPrompter.Mode.QUICK -> CalibrationPrompter.quick(CalibrationPrompter.Phase.IDLE)
        CalibrationPrompter.Mode.FINE -> CalibrationPrompter.fine(0, CalibrationPrompter.Phase.IDLE)
    }
    var cue by remember { mutableStateOf(previewCue(startMode)) }
    var stage by remember { mutableStateOf(RecorderStage.READY) }
    var status by remember { mutableStateOf<String?>(null) }
    var advice by remember { mutableStateOf<TuningAdvisor.Advice?>(null) }
    /** 这份建议是替哪个音色算的；换了音色就不能再套。 */
    var advisedRole by remember { mutableStateOf<String?>(null) }
    var applied by remember { mutableStateOf<TuningAdvisor.Flavor?>(null) }
    // T-219：活力会放大起伏，唱歌的音程就不准了。先说清楚，要不要关由用户定。
    val lifted = vm?.vitalityLook?.collectAsStateWithLifecycle()?.value?.let { it.pitched && it.strength > 0 } == true
    /** 套用之前的整套参数，连试几种也只记最早那份。 */
    var before by remember { mutableStateOf<Tuning?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    /** 刚被叫停、可能还没放开麦克风的那一次录音。 */
    var leaving by remember { mutableStateOf<Job?>(null) }
    var startRequests by remember { mutableIntStateOf(0) }
    val cancelled = remember { AtomicBoolean(false) }
    val ring = remember { WaveformRing() }
    // 帧时钟与计时：只在绘制阶段读，录音中逐帧重画、不重组。
    val frameNanos = remember { mutableLongStateOf(0L) }
    val recordedBeforeMs = remember { mutableLongStateOf(0L) }
    val segmentStartNanos = remember { mutableLongStateOf(0L) }
    val segmentCapMs = remember { mutableLongStateOf(0L) }

    fun elapsedMs(now: Long): Long {
        val start = segmentStartNanos.longValue
        val inSegment = if (start > 0L && now > start) ((now - start) / 1_000_000L).coerceAtMost(segmentCapMs.longValue) else 0L
        return recordedBeforeMs.longValue + inSegment
    }

    val elapsedNow = remember { { elapsedMs(frameNanos.longValue) } }

    fun stopRecording(message: String?) {
        cancelled.set(true)
        job?.cancel()
        leaving = job
        job = null
        segmentStartNanos.longValue = 0L
        stage = RecorderStage.READY
        cue = previewCue(mode)
        status = message
    }

    fun startRecording() {
        if (!canCalibrate || stage == RecorderStage.RECORDING || stage == RecorderStage.ANALYZING) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            startRequests = -1
            return
        }
        ring.clear()
        recordedBeforeMs.longValue = 0L
        segmentStartNanos.longValue = 0L
        advice = null
        applied = null
        before = null
        status = null
        stage = RecorderStage.RECORDING
        val selectedTargetCenterHz = (targetCenterHz ?: RackGuidePolicy.DEFAULT_TARGET_HZ).toFloat()
        val recordMode = mode
        val role = vm?.currentRoleId?.value
        val microphone = vm?.captureSource() ?: MediaRecorder.AudioSource.MIC
        val last = leaving
        job = scope.launch(Dispatchers.IO) {
            // 「重录」是停下马上再开：等上一次真正停住再清标志，否则它会当作没人叫停，两边一起录。
            last?.join()
            cancelled.set(false)
            val result = runCatching {
                // 房间有多吵：趁第一段的准备时间没人说话，顺手录下来。
                var room: FloatArray? = null
                // 一段：先准备 1.2 秒看清文案，再按段长录音；电平每 40ms 进波形环。
                suspend fun segment(recordingCue: CalibrationPrompter.Cue, seconds: Int): FloatArray {
                    withContext(Dispatchers.Main) { cue = recordingCue.copy(phase = CalibrationPrompter.Phase.PREPARE) }
                    if (room != null) delay(CalibrationPrompter.PREPARE_MS)
                    else room = VoiceCalibrationCapture.recordRoom(context, microphone) { cancelled.get() }
                    withContext(Dispatchers.Main) {
                        cue = recordingCue
                        segmentCapMs.longValue = seconds * 1_000L
                        segmentStartNanos.longValue = System.nanoTime()
                    }
                    val captured = VoiceCalibrationCapture.recordSeconds(
                        context, seconds, microphone,
                        onLevel = { ring.push(it, System.nanoTime()) },
                        isCancelled = { cancelled.get() },
                    )
                    withContext(Dispatchers.Main) {
                        recordedBeforeMs.longValue += seconds * 1_000L
                        segmentStartNanos.longValue = 0L
                    }
                    return captured
                }
                lateinit var talk: FloatArray
                val calibration: VoiceAutoCalibrator.Result
                val profile: VoiceProfile?
                // 一次校准里每一段都用同一批模型，不能一段一把尺子。
                val pitch = com.rvc.app.nativeengine.F0Choice.plan(AppPrefs.main(context), context.filesDir).candidates
                if (recordMode == CalibrationPrompter.Mode.FINE) {
                    val styles = VoiceProfileAnalyzer.Style.entries
                    val segments = styles.mapIndexed { i, style ->
                        val captured = segment(CalibrationPrompter.fine(i, CalibrationPrompter.Phase.RECORDING), style.seconds)
                        // 噪声门按平常说话的音量定，用「平常聊天」那一段。
                        if (i == 0) talk = captured
                        val pcm16k = VoiceCalibrationCapture.to16k(captured)
                        VoiceProfileAnalyzer.Segment(style, pcm16k, VoiceCalibrationF0.estimate(context.filesDir, pcm16k, pitch).frames)
                    }
                    withContext(Dispatchers.Main) { stage = RecorderStage.ANALYZING; cue = CalibrationPrompter.analyzing(recordMode) }
                    profile = VoiceProfileAnalyzer.analyze(segments, VoiceProfile.Mode.FINE)
                    val voicedF0 = segments.filter { it.style != VoiceProfileAnalyzer.Style.CONSONANT }.flatMap { it.f0Hz.asList() }.toFloatArray()
                    calibration = VoiceAutoCalibrator.calibrate(voicedF0, selectedTargetCenterHz)
                } else {
                    val tuneOnly = recordMode == CalibrationPrompter.Mode.TUNE
                    talk = if (tuneOnly) segment(CalibrationPrompter.tune(CalibrationPrompter.Phase.RECORDING), TuningAdvisor.TALK_SECONDS)
                    else segment(CalibrationPrompter.quick(CalibrationPrompter.Phase.RECORDING), VoiceProfileAnalyzer.QUICK_SECONDS)
                    withContext(Dispatchers.Main) { stage = RecorderStage.ANALYZING; cue = CalibrationPrompter.analyzing(recordMode) }
                    val pcm16k = VoiceCalibrationCapture.to16k(talk)
                    val frames = VoiceCalibrationF0.estimate(context.filesDir, pcm16k, pitch).frames
                    profile = if (tuneOnly) null
                    else VoiceProfileAnalyzer.analyze(listOf(VoiceProfileAnalyzer.Segment(null, pcm16k, frames)), VoiceProfile.Mode.QUICK)
                    calibration = VoiceAutoCalibrator.calibrate(frames, selectedTargetCenterHz)
                }
                val userHz = profile?.f0P50 ?: calibration.medianF0.takeIf { calibration.voicedFrames >= VoiceProfileAnalyzer.MIN_VOICED_FRAMES }
                val suggested = userHz?.let { vm?.tuningAdvice(room ?: FloatArray(0), talk, it, selectedTargetCenterHz) }
                Triple(calibration, profile, suggested)
            }
            withContext(Dispatchers.Main) {
                if (cancelled.get()) return@withContext
                job = null
                cue = previewCue(mode)
                result.onSuccess { (calibration, profile, suggested) ->
                    vm?.recordCalibration(calibration)
                    profile?.let { vm?.saveVoiceProfile(it) }
                    advice = suggested
                    advisedRole = role
                    if (suggested != null && (profile != null || recordMode == CalibrationPrompter.Mode.TUNE)) {
                        stage = RecorderStage.RESULT
                        status = if (profile != null) "我的音高已保存（只存统计数字，录音已丢弃）" else "录音已丢弃，保存的音高没有动"
                    } else {
                        stage = RecorderStage.READY
                        status = "没听清，请靠近麦克风再录一次"
                    }
                }.onFailure {
                    stage = RecorderStage.READY
                    status = "没能录好：${PlainWords.why(it)}"
                }
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startRequests += 1 else status = "需要麦克风权限才能录音高"
    }
    LaunchedEffect(startRequests) {
        when {
            startRequests < 0 -> { startRequests = 0; permission.launch(Manifest.permission.RECORD_AUDIO) }
            startRequests > 0 -> { startRequests = 0; startRecording() }
        }
    }
    // 录音中逐帧推进帧时钟（只有绘制阶段读它）。
    LaunchedEffect(stage) {
        if (stage == RecorderStage.RECORDING) while (true) withFrameNanos { frameNanos.longValue = it }
    }
    // 实时变声开启（悬浮岛 / 音量键）时立即停录，绝不和实时音频抢麦克风。
    LaunchedEffect(canCalibrate) {
        if (!canCalibrate && stage == RecorderStage.RECORDING) stopRecording("实时变声已开启，已停止标定录音")
    }
    // 关闭 Sheet / 离开页面：停录并释放麦克风。
    DisposableEffect(Unit) {
        onDispose {
            cancelled.set(true)
            job?.cancel()
        }
    }

    fun applyFlavor(flavor: TuningAdvisor.Flavor, tuning: Tuning) {
        if (vm == null) return
        if (vm.currentRoleId.value != advisedRole) {
            status = "音色已经换了，重新念一次再套用"
            return
        }
        if (before == null) before = vm.currentTuning()
        vm.applyTuning(tuning)
        applied = flavor
        status = "已套用「${flavor.title}」，不合适可以撤回"
    }

    fun undoFlavor() {
        val old = before ?: return
        before = null
        applied = null
        status = if (vm == null || vm.currentRoleId.value != advisedRole) "音色已经换了，没有撤回" else {
            vm.applyTuning(old)
            "已撤回到套用之前的参数"
        }
    }

    val busy = stage == RecorderStage.RECORDING || stage == RecorderStage.ANALYZING
    WhaleSheet(
        title = "录我的音高",
        doneLabel = "关闭",
        // 结果页比录音页长：小屏、大字号下要能滚到底。
        scrollable = true,
        grouped = false,
        onDismiss = {
            if (busy) stopRecording(null)
            onDismiss()
        },
    ) {
        RecorderModeSwitch(mode, enabled = !busy) { picked ->
            mode = picked
            cue = previewCue(picked)
            if (stage == RecorderStage.RESULT) stage = RecorderStage.READY
            status = null
        }
        val shown = advice
        if (stage == RecorderStage.RESULT && shown != null) {
            RecorderResultPane(
                advice = shown,
                caption = when {
                    mode != CalibrationPrompter.Mode.TUNE -> VoiceprintCard.rangeLine(voiceProfile)
                    targetCenterHz == null -> "这个音色没有参考音，先按女声 ${RackGuidePolicy.DEFAULT_TARGET_HZ} Hz 算"
                    else -> "对准 $targetCenterHz Hz"
                },
                applied = applied,
                status = status,
                canUndo = before != null,
                onFlatten = if (!lifted || vm == null) null else {
                    {
                        vm.pickVitality(null)
                        status = "语调活力已关闭，旋律按你唱的来"
                    }
                },
                onApply = ::applyFlavor,
                onUndo = ::undoFlavor,
                onRedo = { stage = RecorderStage.READY; startRecording() },
                onDelete = if (voiceProfile == null) null else {
                    {
                        vm?.clearVoiceProfile()
                        advice = null
                        stage = RecorderStage.READY
                        status = "已删除我的音高"
                    }
                },
            )
        } else {
            val measurer = rememberTextMeasurer()
            val timerStyle = TextStyle(
                fontSize = WhaleType.Display,
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
                fontFeatureSettings = "tnum",
                color = GlassPalette.Ink,
            )
            // 大号等宽计时：在绘制阶段读帧时钟，跳字不重组。
            Spacer(
                Modifier.fillMaxWidth().height(56.dp)
                    .semantics { contentDescription = "录音计时" }
                    .isolateRedraw()
                    .drawCached(ClockFace(measurer, timerStyle, elapsedNow), ClockFaceDraw),
            )
            Text(
                CalibrationPrompter.segmentTag(cue),
                Modifier.fillMaxWidth(),
                color = GlassPalette.Ink2,
                fontSize = WhaleType.Caption,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
            BreathingPrompt(cue.text, breathing = stage == RecorderStage.RECORDING && !reduceMotion)
            Text(
                when {
                    stage == RecorderStage.ANALYZING -> "分析中…录音算完即丢"
                    cue.phase == CalibrationPrompter.Phase.PREPARE -> CalibrationPrompter.prepareLabel(cue)
                    stage == RecorderStage.RECORDING && mode == CalibrationPrompter.Mode.FINE -> "照着念，约 ${cue.seconds} 秒后自动切到下一段"
                    stage == RecorderStage.RECORDING -> "照着念，${cue.seconds} 秒后自动结束"
                    !canCalibrate -> "实时变声中：先停止变声再标定"
                    else -> status ?: when (mode) {
                        CalibrationPrompter.Mode.TUNE -> "点下方录制，先安静一秒，再照着大字念 3 秒"
                        CalibrationPrompter.Mode.QUICK -> "点下方录制，照着大字念 5 秒"
                        CalibrationPrompter.Mode.FINE -> "四段共 25 秒，会自动切换并高亮当前段"
                    }
                },
                Modifier.fillMaxWidth(),
                color = GlassPalette.Ink3,
                fontSize = WhaleType.Micro,
                textAlign = TextAlign.Center,
                maxLines = 2,
            )
            RecorderWaveform(ring, elapsedNow)
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlassMicroCapsule(
                    text = "重录",
                    enabled = canCalibrate && stage == RecorderStage.RECORDING,
                    onClick = { stopRecording(null); startRecording() },
                )
                RecordButton(
                    recording = busy,
                    enabled = canCalibrate && stage != RecorderStage.ANALYZING,
                    label = when {
                        stage == RecorderStage.ANALYZING -> "分析中…"
                        stage == RecorderStage.RECORDING -> "停止"
                        !canCalibrate -> "变声中"
                        else -> "开始录制"
                    },
                    onClick = { if (stage == RecorderStage.RECORDING) stopRecording("已停止，本次未保存") else startRecording() },
                )
                if (voiceProfile != null && !busy) {
                    GlassMicroCapsule(text = "删除音高", onClick = { vm?.clearVoiceProfile(); advice = null; status = "已删除我的音高" })
                } else {
                    Spacer(Modifier.width(72.dp))
                }
            }
        }
    }
}

/** 顶部模式切换：3 秒建议 | 5 秒快标 | 25 秒精调（录音中锁定）。 */
@Composable
private fun RecorderModeSwitch(mode: CalibrationPrompter.Mode, enabled: Boolean, onPick: (CalibrationPrompter.Mode) -> Unit) {
    val modes = listOf(
        CalibrationPrompter.Mode.TUNE to "3 秒建议",
        CalibrationPrompter.Mode.QUICK to "5 秒快标",
        CalibrationPrompter.Mode.FINE to "25 秒精调",
    )
    WhaleSegmentedControl(
        labels = modes.map { it.second },
        selectedIndex = modes.indexOfFirst { it.first == mode },
        onSelect = { onPick(modes[it].first) },
        enabled = enabled,
    )
}

/** 居中大字提词：只显示当前这一句；录音中透明度在 graphicsLayer 里轻轻呼吸（不重组）。 */
@Composable
private fun BreathingPrompt(text: String, breathing: Boolean) {
    val modifier = if (breathing) {
        val transition = rememberInfiniteTransition(label = "prompt-breath")
        val alpha = transition.animateFloat(0.72f, 1f, infiniteRepeatable(tween(1_600), RepeatMode.Reverse), label = "prompt-alpha")
        // 这一层只有一段字，透明度直接乘上去，不为它开离屏缓冲。
        Modifier.graphicsLayer { this.alpha = alpha.value; compositingStrategy = CompositingStrategy.ModulateAlpha }
    } else Modifier
    Text(
        text,
        modifier.fillMaxWidth().heightIn(min = 76.dp).padding(horizontal = 4.dp),
        color = GlassPalette.Ink,
        fontSize = WhaleType.Headline,
        fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
        textAlign = TextAlign.Center,
    )
}

/** 计时要用到的一切；[elapsedMs] 只在绘制阶段读。 */
private data class ClockFace(val measurer: TextMeasurer, val style: TextStyle, val elapsedMs: () -> Long)

private val ClockFaceDraw: CacheDrawScope.(ClockFace) -> DrawResult = { face ->
    val glyphs = Array(RecorderClock.GLYPHS.length) { face.measurer.measure(RecorderClock.GLYPHS[it].toString(), face.style) }
    // 数字一律占同样宽的格子：字体就算没有等宽数字，跳字时也不左右晃。
    val cell = (0..9).maxOf { glyphs[it].size.width }
    val left = (size.width - 6 * cell - glyphs[10].size.width - glyphs[11].size.width) / 2f
    val top = (size.height - glyphs[0].size.height) / 2f
    onDrawBehind {
        val ms = face.elapsedMs()
        var x = left
        for (slot in 0 until RecorderClock.SLOTS) {
            val index = RecorderClock.glyphAt(ms, slot)
            val glyph = glyphs[index]
            val width = if (index < 10) cell else glyph.size.width
            drawText(glyph, topLeft = Offset(x + (width - glyph.size.width) / 2f, top))
            x += width
        }
    }
}

/** 整秒刻度的字：每个数只排一次版。 */
private class SecondLabels(private val measurer: TextMeasurer, private val style: TextStyle) {
    private val laidOut = ArrayList<TextLayoutResult>()

    fun of(second: Int): TextLayoutResult {
        while (laidOut.size <= second) laidOut += measurer.measure(RecorderClock.tickLabel(laidOut.size), style)
        return laidOut[second]
    }
}

/** 波形要用到的一切；[ring] 与 [elapsedMs] 只在绘制阶段读。 */
private data class RecorderWave(
    val ring: WaveformRing,
    val elapsedMs: () -> Long,
    val measurer: TextMeasurer,
    val label: TextStyle,
    val bar: Color,
    val tick: Color,
    val head: Color,
)

private val RecorderWaveDraw: CacheDrawScope.(RecorderWave) -> DrawResult = { wave ->
    val ring = wave.ring
    val pitch = 4.dp.toPx()
    val pxPerMs = pitch / VoiceCalibrationLevel.CHUNK_MS
    val waveH = size.height - 22.dp.toPx()
    val midY = waveH / 2f
    val playheadX = size.width / 2f
    val hairline = 1.dp.toPx()
    val barWidth = 3.dp.toPx()
    val headWidth = 2.dp.toPx()
    val headDot = 4.dp.toPx()
    val tickTop = waveH + 2.dp.toPx()
    val tickFoot = waveH + 7.dp.toPx()
    val labelTop = waveH + 8.dp.toPx()
    val leftSpanMs = (playheadX / pxPerMs).toLong()
    val rightSpanMs = ((size.width - playheadX) / pxPerMs).toLong()
    val labels = SecondLabels(wave.measurer, wave.label)
    onDrawBehind {
        val elapsed = wave.elapsedMs()
        drawLine(wave.tick, Offset(playheadX, midY), Offset(size.width, midY), hairline)
        val count = ring.count
        var back = 0
        while (back < count && back < ring.capacity) {
            val index = count - 1 - back
            val x = (playheadX - (elapsed - (index + 0.5f) * VoiceCalibrationLevel.CHUNK_MS) * pxPerMs).coerceAtMost(playheadX)
            if (x < -pitch) break
            val h = VoiceCalibrationLevel.barFraction(ring.fromNewest(back)) * waveH * 0.92f
            drawLine(wave.bar, Offset(x, midY - h / 2f), Offset(x, midY + h / 2f), barWidth, cap = StrokeCap.Round)
            back++
        }
        var second = RecorderClock.firstTickSecond(elapsed, leftSpanMs)
        while (second * 1_000L <= elapsed + rightSpanMs) {
            val x = playheadX - (elapsed - second * 1_000L) * pxPerMs
            drawLine(wave.tick, Offset(x, tickTop), Offset(x, tickFoot), hairline)
            val label = labels.of(second)
            drawText(label, topLeft = Offset(x - label.size.width / 2f, labelTop))
            second++
        }
        drawLine(wave.head, Offset(playheadX, headDot), Offset(playheadX, waveH), headWidth)
        drawCircle(wave.head, radius = headDot, center = Offset(playheadX, headDot))
    }
}

/**
 * 实时滚动柱状波形：每 40ms 一根柱，按录音时长定位，新柱从中轴播放头处出现并向左滚；
 * 播放头右侧是还没录到的部分（一条细基线）；底部整秒刻度 00:00 / 00:01 随之滚动。
 * 录音中逐帧重画，全部在绘制阶段完成；尺寸换算与刻度的字只算一次。
 */
@Composable
private fun RecorderWaveform(ring: WaveformRing, elapsedMs: () -> Long) {
    val wave = RecorderWave(
        ring = ring,
        elapsedMs = elapsedMs,
        measurer = rememberTextMeasurer(),
        label = TextStyle(fontSize = WhaleType.Micro, fontFeatureSettings = "tnum", color = GlassPalette.waveformTick()),
        bar = GlassPalette.waveformBar(),
        tick = GlassPalette.waveformTick(),
        head = GlassPalette.waveformPlayhead(),
    )
    Spacer(
        Modifier.fillMaxWidth().height(132.dp).clearAndSetSemantics { contentDescription = "实时声音波形" }
            .isolateRedraw()
            .drawCached(wave, RecorderWaveDraw),
    )
}

/** 居中大号红底圆角胶囊：录制 / 停止（≥56dp，按下缩一点再弹回），「听自己的变声」也用它。不带触感：手机一震，刚开录的那一下就被录进去了。 */
@Composable
internal fun RecordButton(
    recording: Boolean,
    enabled: Boolean,
    label: String,
    interaction: MutableInteractionSource = remember { MutableInteractionSource() },
    /** 不是「点一下」的按法（按住说话）自己带手势和语义。 */
    gesture: Modifier? = null,
    onClick: () -> Unit = {},
) {
    Box(
        Modifier.heightIn(min = 60.dp).widthIn(min = 160.dp)
            .pressRebound(interaction, PressRebound.BUTTON)
            .clip(GlassPalette.PillShape)
            // 不可用时只淡底色，字不跟着变淡；也不必为整颗按钮开离屏缓冲。
            .background(GlassPalette.recordButtonFill().let { if (enabled) it else it.copy(alpha = it.alpha * 0.45f) })
            .then(
                gesture ?: Modifier.clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClickLabel = label,
                    onClick = onClick,
                ),
            )
            .padding(horizontal = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // 录制：实心圆点；录音中：方块（停止）。
            Box(
                Modifier.size(if (recording) 14.dp else 16.dp)
                    .clip(if (recording) WhaleRadius.Small else GlassPalette.PillShape)
                    .background(GlassPalette.recordButtonInk()),
            )
            Text(label, color = GlassPalette.recordButtonInk(), fontSize = WhaleType.Body, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG), maxLines = 1)
        }
    }
}

/** 结果页：你的音高（大字）、房间底噪与噪声门建议、三种风味一键套用，最后是撤回 / 重录 / 删除。 */
@Composable
private fun RecorderResultPane(
    advice: TuningAdvisor.Advice,
    caption: String,
    applied: TuningAdvisor.Flavor?,
    status: String?,
    canUndo: Boolean,
    /** 唱歌时关掉语调活力；null = 用不着关。 */
    onFlatten: (() -> Unit)?,
    onApply: (TuningAdvisor.Flavor, Tuning) -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("你的音高", color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
        Text(
            "${"%.0f".format(advice.userHz)} Hz",
            color = GlassPalette.Ink,
            fontSize = WhaleType.Display,
            fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
        )
        Text(caption, color = GlassPalette.Ink2, fontSize = WhaleType.Caption, textAlign = TextAlign.Center)
        advice.hearing?.let { WhaleParamLine("房间底噪", "${"%.0f".format(it.noiseDb)} dB", note = "说话声 ${"%.0f".format(it.speechDb)} dB") }
        WhaleParamLine("噪声门", advice.gate.value(), note = advice.gate.reason())
        Text("点一种，整套套用", Modifier.fillMaxWidth().padding(top = 8.dp), color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((flavor, tuning) in advice.tunings) FlavorRow(flavor, tuning, selected = flavor == applied) { onApply(flavor, tuning) }
        }
        status?.let { Text(it, color = GlassPalette.Ink2, fontSize = WhaleType.Caption, textAlign = TextAlign.Center) }
        if (onFlatten != null) {
            Text("语调活力开着：选「唱歌」会改变旋律的音程，先关掉它", Modifier.fillMaxWidth(), color = GlassPalette.Ink2, fontSize = WhaleType.Caption, textAlign = TextAlign.Center)
            GlassMicroCapsule(text = "关掉语调活力", onClick = onFlatten)
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (canUndo) GlassMicroCapsule(text = "撤回", onClick = onUndo, modifier = Modifier.weight(1f))
            GlassMicroCapsule(text = "重新录", onClick = onRedo, modifier = Modifier.weight(1f))
            if (onDelete != null) GlassMicroCapsule(text = "删除音高", onClick = onDelete, modifier = Modifier.weight(1f))
        }
    }
}

/** 一种风味：名字、会写入的三个数、听起来的差别；套用后右边打勾。 */
@Composable
private fun FlavorRow(flavor: TuningAdvisor.Flavor, tuning: Tuning, selected: Boolean, onPick: () -> Unit) {
    val haptics = rememberWhaleHaptics()
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
            .clip(RoundedCornerShape(GlassPalette.wellRadius().dp))
            .background(GlassPalette.neutralFill())
            .selectable(selected = selected, role = Role.RadioButton) {
                haptics.picked(already = selected)
                onPick()
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 名字、标记和说明一口气读完：「活人感，通用推荐，……」。
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) { }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    flavor.title,
                    color = if (selected) GlassPalette.PrimaryInk else GlassPalette.Ink,
                    fontSize = WhaleType.Body,
                    fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
                )
                flavor.badge?.let { Text(it, color = GlassPalette.PrimaryInk, fontSize = WhaleType.Micro) }
            }
            Text(tuning.line(), color = GlassPalette.Ink, fontSize = WhaleType.Caption, style = WhaleType.Tabular)
            Text(flavor.note, color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
        }
        if (selected) WhaleGlyphIcon(WhaleGlyph.CHECK, tint = GlassPalette.PrimaryInk, size = 18.dp)
    }
}
