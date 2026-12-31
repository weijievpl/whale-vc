/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.nativeengine.NativeBaseModels
import com.rvc.app.ownvoice.OwnerEnroll
import com.rvc.app.ownvoice.OwnerGate
import com.rvc.app.ownvoice.OwnerGateDesk
import com.rvc.app.ownvoice.PhoneRecorder
import com.rvc.app.audio.VoiceCalibrationLevel
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text

/** 「防串麦」那一页的话，都在这里（纯 JVM，可单测）。 */
internal object OwnerGateCopy {
    const val TITLE = "防串麦"
    const val CONSENT = "只在这台手机比对。只存声纹特征，录音提取后立即丢弃。可能放过开头或重叠说话，不能保证隐私隔离。"
    const val LIMITS = "刚开口的两秒、很短的插话、和你同时说话的，可能压不住；压低旁人时，夹在里面的你也会变小声。要完全静音，请关麦克风。"
    /** 卡片上常驻的一句：它和「我的音高」是两回事，也有管不到的时候。 */
    const val BOUNDARY = "要单独录 7 秒，和「我的音高」分开存。刚开口的两秒、很短的插话、同时说话可能压不住；要完全静音，请关麦克风。"
    const val LEAN = "敏感度"
    const val NATURAL = "今天说话很放松，想到什么就说什么，等一下我再轻轻说一遍"
    const val SOFT = "（轻声）今天说话很放松，轻轻说一遍"
    const val ROOM = "先别说话，听一下房间有多吵"
    const val ANALYZING = "正在提取声纹，录音用完就擦掉"

    /** 7 秒里走到哪儿了，该念哪一句。 */
    fun prompt(progress: Float): String = if (progress * OwnerEnroll.SECONDS < OwnerEnroll.NATURAL_SECONDS) NATURAL else SOFT

    /** 声纹这一栏现在说什么。 */
    fun enrolled(view: OwnerGateDesk.View, live: Boolean): String = when {
        live -> "正在变声，停下来才能录"
        !view.modelReady -> "先下载上面的比对文件，再录 7 秒声音"
        view.enrolled == OwnerGateDesk.Enrolled.BROKEN -> "原来的声纹打不开了，请重新录一次"
        view.enrolled == OwnerGateDesk.Enrolled.READY -> "已录好。换了常用的耳机，最好重录一次"
        else -> "戴好平时用的耳机，关掉电视，照着念 7 秒"
    }

    /** 机架页「防串麦」卡片上那一行。 */
    fun line(view: OwnerGateDesk.View): String = when {
        view.on -> "已打开，旁人说话时把他们压低"
        view.enrolled == OwnerGateDesk.Enrolled.READY -> "已录好声纹，没打开"
        else -> "旁人说话时把他们压低，先录 7 秒声纹"
    }

    fun download(): String = "下载比对文件（${MissingModels.megabytes(listOf(NativeBaseModels.Kind.OWNER_VOICE))} MB）"
}

private enum class EnrollStage { IDLE, ROOM, TALK, ANALYZING }

/**
 * T-220「机架 → 我的声音 → 防串麦」：总开关、敏感度、重录、删除、清除全部个人声学资料。
 * 第一次打开先说明再问同意；没同意、没下载、没录好之前开关打不开，也不碰麦克风。
 * 录音只在这一页开着、在前台、没在变声的时候进行，离开就停、停了就擦。
 */
@Composable
internal fun OwnerGateSheet(vm: RvcViewModel, live: Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val desk = remember(context) { OwnerGate.desk(context) }
    val view by desk.view.collectAsStateWithLifecycle()
    val downloading by vm.downloading.collectAsStateWithLifecycle()
    var look by remember { mutableStateOf(desk.look()) }
    var stage by remember { mutableStateOf(EnrollStage.IDLE) }
    var message by remember { mutableStateOf<String?>(null) }
    var asking by remember { mutableStateOf(false) }
    /** 点「录」的时候才来问同意的：同意了接着录。 */
    var recordNext by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    /** 是想打开开关才来录的：录好就直接打开。 */
    var openAfter by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    /** 正在录的那一次；置 true 就是叫它停。每次一个新的，上一次的停不会误伤这一次。 */
    var running by remember { mutableStateOf<AtomicBoolean?>(null) }
    val progress = remember { mutableFloatStateOf(0f) }
    val busy = stage != EnrollStage.IDLE

    /** 文件和声纹看过一遍没有：没看完之前不说「先下载」，免得装好了的也闪一下。 */
    var checked by remember { mutableStateOf(false) }
    LaunchedEffect(downloading) {
        if (!downloading) withContext(Dispatchers.IO) { desk.refresh() }
        checked = true
    }
    LaunchedEffect(view.on, live) {
        while (true) {
            look = desk.look()
            delay(LOOK_POLL_MS)
        }
    }

    fun stop(why: String?) {
        running?.set(true)
        running = null
        if (stage != EnrollStage.IDLE) message = why
        stage = EnrollStage.IDLE
    }

    fun record() {
        if (live || running != null || !desk.view.value.modelReady) return
        message = null
        progress.floatValue = 0f
        stage = EnrollStage.ROOM
        val last = job
        val source = vm.captureSource()
        val quit = AtomicBoolean(false)
        running = quit
        job = scope.launch(Dispatchers.IO) {
            // 停下马上再录：等上一次真的放开麦克风、擦干净，再开始。
            last?.join()
            val chunk = VoiceCalibrationLevel.CHUNK_SAMPLES.toFloat() / OwnerEnroll.SAMPLES
            val recorder = PhoneRecorder(
                context, source,
                onStage = { now ->
                    scope.launch {
                        if (running === quit) stage = when (now) {
                            PhoneRecorder.Stage.ROOM -> EnrollStage.ROOM
                            PhoneRecorder.Stage.TALK -> EnrollStage.TALK
                            PhoneRecorder.Stage.ANALYZING -> EnrollStage.ANALYZING
                        }
                    }
                },
                onLevel = { progress.floatValue = (progress.floatValue + chunk).coerceAtMost(1f) },
                cancelled = quit::get,
            )
            val result = runCatching { desk.enroll(recorder, quit::get) }
            withContext(Dispatchers.Main) {
                if (running !== quit) return@withContext
                running = null
                stage = EnrollStage.IDLE
                message = result.fold(
                    onSuccess = { got ->
                        when (got) {
                            is OwnerGateDesk.Again -> got.why
                            OwnerGateDesk.Saved -> when {
                                openAfter && desk.turn(true) -> "声纹已录好，防串麦已打开"
                                else -> "声纹已录好，录音已擦掉"
                            }
                            OwnerGateDesk.Cancelled -> "已停止，这次没有保存"
                        }
                    },
                    onFailure = { "没能录好：${PlainWords.why(it)}" },
                )
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) record() else message = "需要麦克风权限才能录声纹"
    }
    fun askAndRecord() {
        // 说明在前、同意在后，最后才碰麦克风。
        if (!desk.view.value.agreed) {
            recordNext = true
            asking = true
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) record()
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    fun flip(on: Boolean) {
        message = null
        openAfter = on
        when {
            !on -> desk.turn(false)
            !desk.view.value.agreed -> asking = true
            desk.turn(true) -> Unit
            !desk.view.value.modelReady -> message = "先下载上面的比对文件，再录 7 秒声纹"
            else -> message = "先录 7 秒声纹，录好就自动打开"
        }
    }

    LaunchedEffect(live) { if (live) stop("已开始变声，录音停下了，没有保存") }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stop("离开了这一页，录音已停止并擦掉") }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            running?.set(true)
        }
    }

    fun remove(everything: Boolean) {
        openAfter = false
        stop(null)
        scope.launch {
            val clean = withContext(Dispatchers.IO) { desk.forget() }
            if (everything) vm.clearVoiceProfile()
            message = when {
                !clean -> "没有删干净，请再点一次"
                everything -> "个人声学资料已全部清除"
                else -> "防串麦的声纹已删除"
            }
        }
    }

    WhaleSheet(title = OwnerGateCopy.TITLE, doneLabel = "关闭", scrollable = true, onDismiss = onDismiss) {
        WhaleGroup(footer = OwnerGateCopy.LIMITS) {
            WhaleSwitchRow(OwnerGateCopy.TITLE, checked = view.on, onCheckedChange = ::flip, note = look.text, enabled = !busy)
            WhaleGroupBlock(last = true) {
                var dragged by remember { mutableStateOf<Float?>(null) }
                val lean = dragged ?: view.sensitivity.toFloat()
                WhaleParamLine(OwnerGateCopy.LEAN, lean.roundToInt().toString(), note = null)
                WhaleSlider(
                    label = OwnerGateCopy.LEAN,
                    value = lean,
                    valueText = "${lean.roundToInt()}，越大越压旁人",
                    valueRange = 0f..100f,
                    onValueChange = { dragged = it; desk.lean(it.roundToInt()) },
                    step = 1f,
                    onDragState = { if (!it) dragged = null },
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("更保留我", fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
                    Text("更压旁人", fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
                }
            }
        }
        if (checked && !view.modelReady) DownloadGroup(vm, downloading)
        WhaleGroup(header = "我的声音") {
            WhaleGroupBlock(last = true) {
                if (busy) EnrollProgress(stage, progress)
                else Text(
                    message ?: if (checked) OwnerGateCopy.enrolled(view, live) else "正在检查…",
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    fontSize = WhaleType.Callout, color = GlassPalette.Ink2,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val again = view.enrolled != OwnerGateDesk.Enrolled.NONE
                    WhaleButton(
                        when {
                            stage == EnrollStage.ANALYZING -> "提取中…"
                            busy -> "停止"
                            again -> "重录"
                            else -> "录 7 秒声纹"
                        },
                        onClick = { if (busy) stop("已停止，这次没有保存") else askAndRecord() },
                        Modifier.weight(1f),
                        style = if (again && !busy) WhaleButtonStyle.SECONDARY else WhaleButtonStyle.PRIMARY,
                        enabled = stage != EnrollStage.ANALYZING && (busy || !live && view.modelReady),
                    )
                    if (again && !busy) WhaleButton("删除", onClick = { remove(everything = false) }, Modifier.weight(1f), style = WhaleButtonStyle.SECONDARY)
                }
            }
        }
        WhaleGroup {
            WhaleRow("清除全部个人声学资料", note = "防串麦的声纹和「我的音高」一起删", onClick = { clearing = true }, last = true)
        }
    }
    fun decline() {
        asking = false
        recordNext = false
        openAfter = false
    }
    if (asking) WhaleDialog(
        title = "打开防串麦？",
        message = OwnerGateCopy.CONSENT,
        onDismissRequest = ::decline,
        secondary = WhaleDialogAction("先不用", onClick = ::decline),
        primary = WhaleDialogAction("同意") {
            asking = false
            desk.agree()
            if (recordNext) {
                recordNext = false
                openAfter = true
                askAndRecord()
            } else {
                flip(true)
            }
        },
    )
    if (clearing) WhaleDialog(
        title = "清除全部个人声学资料？",
        message = "会删掉防串麦的声纹和「我的音高」，删了找不回来。音色自己的参考音高不受影响。",
        onDismissRequest = { clearing = false },
        secondary = WhaleDialogAction("取消") { clearing = false },
        primary = WhaleDialogAction("全部清除", danger = true) { clearing = false; remove(everything = true) },
    )
}

/** 比对用的文件：点了才下，下的时候看得到进度。 */
@Composable
private fun DownloadGroup(vm: RvcViewModel, downloading: Boolean) {
    val said by vm.downloadState.collectAsStateWithLifecycle()
    val percent by vm.downloadProgress.collectAsStateWithLifecycle()
    var asked by remember { mutableStateOf(false) }
    WhaleGroup(header = "比对用的文件") {
        WhaleGroupBlock(last = true) {
            Text("分辨是不是你在说话要用它，只下载一次", fontSize = WhaleType.Callout, color = GlassPalette.Ink2)
            if (asked) said?.let { Text(it, fontSize = WhaleType.Caption, color = GlassPalette.Ink2, style = WhaleType.Tabular) }
            if (asked && downloading) LinearProgressIndicator(progress = percent / 100f, modifier = Modifier.fillMaxWidth())
            WhaleButton(
                if (downloading) "正在下载…" else OwnerGateCopy.download(),
                onClick = { asked = true; vm.downloadBaseModel(NativeBaseModels.Kind.OWNER_VOICE) },
                Modifier.fillMaxWidth(),
                enabled = !downloading,
            )
        }
    }
}

/** 录音中：大字提词 + 走到第几秒。进度每 40 毫秒动一次，只有这一小块跟着变。 */
@Composable
private fun EnrollProgress(stage: EnrollStage, progress: FloatState) {
    val prompt by remember { derivedStateOf { OwnerGateCopy.prompt(progress.floatValue) } }
    Text(
        when (stage) {
            EnrollStage.ROOM -> OwnerGateCopy.ROOM
            EnrollStage.ANALYZING -> OwnerGateCopy.ANALYZING
            else -> prompt
        },
        Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics { liveRegion = LiveRegionMode.Polite },
        fontSize = WhaleType.Headline,
        color = GlassPalette.Ink,
        fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
        textAlign = TextAlign.Center,
    )
    LinearProgressIndicator(progress = progress.floatValue, modifier = Modifier.fillMaxWidth())
}

private const val LOOK_POLL_MS = 500L
