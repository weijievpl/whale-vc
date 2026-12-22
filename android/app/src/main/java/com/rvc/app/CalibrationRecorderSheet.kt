/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import com.rvc.app.ui.design.WhaleSegmentedControl
import top.yukonga.miuix.kmp.basic.Text

/** 录音机的四个阶段：待录 / 录音中（含每段的准备）/ 分析中 / 结果页。 */
internal enum class RecorderStage { READY, RECORDING, ANALYZING, RESULT }

/**
 * 【PR 3】录音机式声纹标定（参考 HyperOS 系统录音机，零模糊 120Hz）。
 *
 * 顶：模式切换（5 秒快标 | 25 秒精调）+ 关闭；中上：等宽大号计时 `00:00.00` + 极简段标 + 居中大字提词（只显示当前这一句，
 * 录音中轻微呼吸）；正中：纯 Canvas 实时滚动柱状波形（随真实麦克风电平从右向左滚，中轴固定播放头 + 底部整秒刻度）；
 * 底：红色录制 / 停止胶囊 + 重录。录完切到结果页：声纹区间 + 三套方案一键套用。
 *
 * 计时、波形与刻度都只在绘制阶段读帧时钟与电平环（[WaveformRing]），录音中不触发 Compose 重组；
 * 关闭 Sheet、离开页面或实时变声开启时立即停录并释放麦克风。录音只在内存里分析，不落盘。
 */
@Composable
internal fun CalibrationRecorderSheet(
    vm: RvcViewModel?,
    canCalibrate: Boolean,
    targetCenterHz: Int,
    onApplyPlan: (VoiceAutoCalibrator.Plan) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val f0Backend = vm?.f0BackendSetting?.collectAsStateWithLifecycle()?.value ?: "rmvpe"
    val voiceProfile = vm?.voiceProfile?.collectAsStateWithLifecycle()?.value
    val reduceMotion = LocalGlassReduceMotion.current

    var mode by remember { mutableStateOf(CalibrationPrompter.Mode.QUICK) }
    fun previewCue(m: CalibrationPrompter.Mode) =
        if (m == CalibrationPrompter.Mode.QUICK) CalibrationPrompter.quick(CalibrationPrompter.Phase.IDLE)
        else CalibrationPrompter.fine(0, CalibrationPrompter.Phase.IDLE)
    var cue by remember { mutableStateOf(previewCue(CalibrationPrompter.Mode.QUICK)) }
    var stage by remember { mutableStateOf(RecorderStage.READY) }
    var status by remember { mutableStateOf<String?>(null) }
    var calibrationPlans by remember { mutableStateOf<List<VoiceAutoCalibrator.Plan>>(emptyList()) }
    var job by remember { mutableStateOf<Job?>(null) }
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
        cancelled.set(false)
        ring.clear()
        recordedBeforeMs.longValue = 0L
        segmentStartNanos.longValue = 0L
        calibrationPlans = emptyList()
        status = null
        stage = RecorderStage.RECORDING
        val selectedTargetCenterHz = targetCenterHz.toFloat()
        val recordMode = mode
        job = scope.launch(Dispatchers.IO) {
            val result = runCatching {
                // 一段：先准备 1.2 秒看清文案，再按段长录音；电平每 40ms 进波形环。
                suspend fun segment(recordingCue: CalibrationPrompter.Cue, seconds: Int): FloatArray {
                    withContext(Dispatchers.Main) { cue = recordingCue.copy(phase = CalibrationPrompter.Phase.PREPARE) }
                    delay(CalibrationPrompter.PREPARE_MS)
                    withContext(Dispatchers.Main) {
                        cue = recordingCue
                        segmentCapMs.longValue = seconds * 1_000L
                        segmentStartNanos.longValue = System.nanoTime()
                    }
                    val captured = VoiceCalibrationCapture.recordSeconds(
                        context, seconds,
                        onLevel = { ring.push(it, System.nanoTime()) },
                        isCancelled = { cancelled.get() },
                    )
                    withContext(Dispatchers.Main) {
                        recordedBeforeMs.longValue += seconds * 1_000L
                        segmentStartNanos.longValue = 0L
                    }
                    return captured
                }
                if (recordMode == CalibrationPrompter.Mode.QUICK) {
                    val captured = segment(CalibrationPrompter.quick(CalibrationPrompter.Phase.RECORDING), VoiceProfileAnalyzer.QUICK_SECONDS)
                    withContext(Dispatchers.Main) { stage = RecorderStage.ANALYZING; cue = CalibrationPrompter.analyzing(recordMode) }
                    val estimate = VoiceCalibrationF0.estimate(context.filesDir, captured, f0Backend)
                    val profile = VoiceProfileAnalyzer.analyze(listOf(VoiceProfileAnalyzer.Segment(null, captured, estimate.frames)), VoiceProfile.Mode.QUICK)
                    VoiceAutoCalibrator.calibrate(estimate.frames, selectedTargetCenterHz) to profile
                } else {
                    val styles = VoiceProfileAnalyzer.Style.entries
                    val segments = styles.mapIndexed { i, style ->
                        val captured = segment(CalibrationPrompter.fine(i, CalibrationPrompter.Phase.RECORDING), style.seconds)
                        VoiceProfileAnalyzer.Segment(style, captured, VoiceCalibrationF0.estimate(context.filesDir, captured, f0Backend).frames)
                    }
                    withContext(Dispatchers.Main) { stage = RecorderStage.ANALYZING; cue = CalibrationPrompter.analyzing(recordMode) }
                    val profile = VoiceProfileAnalyzer.analyze(segments, VoiceProfile.Mode.FINE)
                    val voicedF0 = segments.filter { it.style != VoiceProfileAnalyzer.Style.CONSONANT }.flatMap { it.f0Hz.asList() }.toFloatArray()
                    VoiceAutoCalibrator.calibrate(voicedF0, selectedTargetCenterHz) to profile
                }
            }
            withContext(Dispatchers.Main) {
                if (cancelled.get()) return@withContext
                job = null
                cue = previewCue(mode)
                result.onSuccess { (calibration, profile) ->
                    calibrationPlans = calibration.plans
                    vm?.recordCalibration(calibration)
                    if (profile != null) {
                        vm?.saveVoiceProfile(profile)
                        stage = RecorderStage.RESULT
                        status = "声纹已保存（只存统计数字，录音已丢弃）"
                    } else {
                        stage = RecorderStage.READY
                        status = "没听清，请靠近麦克风再录一次"
                    }
                }.onFailure {
                    stage = RecorderStage.READY
                    status = "标定失败：${it.message ?: it.javaClass.simpleName}"
                }
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startRequests += 1 else status = "需要麦克风权限才能标定声纹"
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

    val busy = stage == RecorderStage.RECORDING || stage == RecorderStage.ANALYZING
    WhaleSheet(
        title = "声纹标定",
        doneLabel = "关闭",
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
        if (stage == RecorderStage.RESULT && voiceProfile != null) {
            RecorderResultPane(
                profile = voiceProfile,
                plans = calibrationPlans,
                status = status,
                onApply = { plan ->
                    onApplyPlan(plan)
                    status = "已套用「${plan.title}」：移调 ${"%+d".format(plan.pitchShift)} 半音"
                },
                onRedo = { stage = RecorderStage.READY; startRecording() },
                onDelete = {
                    vm?.clearVoiceProfile()
                    calibrationPlans = emptyList()
                    stage = RecorderStage.READY
                    status = "已删除个人声纹"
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
                    stage == RecorderStage.ANALYZING -> "分析中…只存统计数字，录音算完即丢"
                    cue.phase == CalibrationPrompter.Phase.PREPARE -> "准备…看清这句再开口"
                    stage == RecorderStage.RECORDING && mode == CalibrationPrompter.Mode.FINE -> "照着念，约 ${cue.seconds} 秒后自动切到下一段"
                    stage == RecorderStage.RECORDING -> "照着念，${cue.seconds} 秒后自动结束"
                    !canCalibrate -> "实时变声中：先停止变声再标定"
                    else -> status ?: if (mode == CalibrationPrompter.Mode.QUICK) "点下方录制，照着大字念 5 秒" else "四段共 25 秒，会自动切换并高亮当前段"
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
                    GlassMicroCapsule(text = "删除声纹", onClick = { vm?.clearVoiceProfile(); calibrationPlans = emptyList(); status = "已删除个人声纹" })
                } else {
                    Spacer(Modifier.width(72.dp))
                }
            }
        }
    }
}

/** 顶部模式切换：5 秒快标 | 25 秒精调（录音中锁定）。 */
@Composable
private fun RecorderModeSwitch(mode: CalibrationPrompter.Mode, enabled: Boolean, onPick: (CalibrationPrompter.Mode) -> Unit) {
    val modes = listOf(CalibrationPrompter.Mode.QUICK to "5 秒快标", CalibrationPrompter.Mode.FINE to "25 秒精调")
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

/** 居中大号红底圆角胶囊：录制 / 停止（≥56dp，按下在 graphicsLayer 里缩放反馈）。 */
@Composable
private fun RecordButton(recording: Boolean, enabled: Boolean, label: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale = animateFloatAsState(if (pressed) 0.94f else 1f, label = "record-press")
    Box(
        Modifier.heightIn(min = 60.dp).widthIn(min = 160.dp)
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
            }
            .clip(GlassPalette.PillShape)
            // 不可用时只淡底色，字不跟着变淡；也不必为整颗按钮开离屏缓冲。
            .background(GlassPalette.recordButtonFill().let { if (enabled) it else it.copy(alpha = it.alpha * 0.45f) })
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClickLabel = label,
                onClick = onClick,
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

/** 结果页：你的声纹（音高中位大字 + 完整区间）+ 三套方案一键套用 + 重新标定 / 删除。 */
@Composable
private fun RecorderResultPane(
    profile: VoiceProfile,
    plans: List<VoiceAutoCalibrator.Plan>,
    status: String?,
    onApply: (VoiceAutoCalibrator.Plan) -> Unit,
    onRedo: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("你的声纹", color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
        Text(
            "${"%.0f".format(profile.f0P50)} Hz",
            color = GlassPalette.Ink,
            fontSize = WhaleType.Display,
            fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
        )
        Text(VoiceprintCard.rangeLine(profile), color = GlassPalette.Ink2, fontSize = WhaleType.Caption, textAlign = TextAlign.Center)
        status?.let { Text(it, color = GlassPalette.Ink3, fontSize = WhaleType.Micro, textAlign = TextAlign.Center) }
        if (plans.isNotEmpty()) {
            Text("一键套用方案", Modifier.fillMaxWidth().padding(top = 8.dp), color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
            plans.forEach { plan ->
                GlassMicroCapsule(
                    text = "${plan.title} · 移调 ${"%+d".format(plan.pitchShift)} 半音",
                    onClick = { onApply(plan) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassMicroCapsule(text = "重新标定", onClick = onRedo, modifier = Modifier.weight(1f))
            GlassMicroCapsule(text = "删除声纹", onClick = onDelete, modifier = Modifier.weight(1f))
        }
    }
}
