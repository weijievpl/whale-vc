/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.audio.VoiceCalibrationLevel
import com.rvc.app.audio.WaveformRing
import com.rvc.app.fitting.FittingPolicy
import com.rvc.app.fitting.FittingRoom
import com.rvc.app.fitting.FittingSound
import com.rvc.app.fitting.FittingState
import com.rvc.app.fitting.FittingStep
import com.rvc.app.fitting.Look
import com.rvc.app.nativeengine.VoiceParamDefaults
import com.rvc.app.ui.design.rememberWhaleHaptics
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

/** 试衣间里的话（纯 JVM，可单测）。 */
internal object FittingCopy {
    const val TITLE = "试衣间"
    const val ENTRY = "录一段话，挨个音色试给你听"
    const val PRIVACY = "录音只放在内存里，关掉就没了"
    const val DENIED = "没有麦克风权限，录不了。请到系统设置里给鲸变打开"

    fun invite(voice: String?): String =
        "说 ${FittingPolicy.MIN_SECONDS} 到 ${FittingPolicy.MAX_SECONDS} 秒，${if (voice == null) "" else "录完先用「$voice」变给你听。"}换音色、调参数都拿这一段，不用再开口"

    fun listening(hearing: Boolean, seconds: Int): String =
        if (hearing) "已录 $seconds 秒，最长 ${FittingPolicy.MAX_SECONDS} 秒" else "麦克风马上就好"

    /** 录音时大按钮上的字：没说够就写还差几秒。 */
    fun finish(seconds: Int): String =
        if (seconds < FittingPolicy.MIN_SECONDS) "再说 ${FittingPolicy.MIN_SECONDS - seconds} 秒" else "说完了"

    /** 一次只说眼下这一件事；边算边播时，听得见的那件优先。 */
    fun status(state: FittingState, voice: String): String = when {
        state.sound == FittingSound.ORIGINAL -> "正在放原声"
        state.sound == FittingSound.DRESSED -> "正在放「$voice」"
        state.percent != null -> "正在变成「$voice」 ${state.percent}%"
        else -> "点头像换音色，拖滑杆调参数"
    }

    fun match(target: Int, now: Int): String = if (target == now) "音调已经对准这个音色" else "音调对准这个音色 ${BusHomeCopy.signed(target)}"
}

/**
 * T-135 试衣间：录一段原声，点头像换音色、拖滑杆调参数，听的都是同一段；原声和变声来回一点就能比。
 * 录、算、放都在 [FittingRoom] 里，这一页只管看和点。切到后台就放开麦克风和引擎，关掉则什么都不留。
 */
@Composable
internal fun FittingRoomSheet(vm: RvcViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val room = vm.fitting
    val state by room.state.collectAsStateWithLifecycle()
    val live by vm.halActive.collectAsStateWithLifecycle()
    val base by vm.baseModelStatus.collectAsStateWithLifecycle()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val issues by vm.roleIssues.collectAsStateWithLifecycle()
    val current by vm.currentRoleId.collectAsStateWithLifecycle()
    val revision by vm.avatarRevision.collectAsStateWithLifecycle()
    // 旧版音色引擎用不了，要读它的清单才认得出来，放到后台读；没读完之前是 null。
    val voices by produceState<List<RoleInfo>?>(null, roles, issues) {
        value = withContext(Dispatchers.IO) {
            roles.distinctBy { it.modelId }.filter { it.modelId !in issues && RoleManager.isStreamQdqRole(it.dir) }
        }
    }
    val opening = voices?.let { all -> all.firstOrNull { it.modelId == current } ?: all.firstOrNull() }
    var denied by remember { mutableStateOf(false) }
    // 录到哪儿、放到哪儿：每帧从 [room] 抄一份，只给声音带画。
    val heard = remember { mutableIntStateOf(0) }
    val head = remember { mutableFloatStateOf(0f) }

    fun begin() {
        val voice = state.look?.voice ?: opening?.modelId ?: return
        denied = false
        heard.intValue = 0
        room.record(voice)
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) begin() else denied = true
    }

    fun record() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin()
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) room.comeBack()
            if (event == Lifecycle.Event.ON_STOP) room.goAway()
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            room.close()
        }
    }

    // 不录也不放时不转；停下就归零，下一次从头亮起。
    val moving = state.step == FittingStep.RECORDING || state.sound != null
    LaunchedEffect(moving) {
        head.floatValue = 0f
        while (moving) withFrameNanos {
            heard.intValue = room.levels.count
            head.floatValue = room.position
        }
    }

    WhaleSheet(
        title = FittingCopy.TITLE,
        subtitle = FittingCopy.PRIVACY,
        doneLabel = "关闭",
        scrollable = true,
        grouped = false,
        onDismiss = onDismiss,
    ) {
        val strip = TakeStrip(
            sample = state.sample?.bars,
            ring = room.levels,
            heard = heard,
            head = head,
            playing = state.sound != null,
            bar = GlassPalette.waveformBar(),
            passed = GlassPalette.Primary,
            blank = GlassPalette.waveformTick(),
        )
        val lacking = MissingModels.missing(base)
        val look = state.look
        val worn = voices?.firstOrNull { it.modelId == look?.voice }
        when {
            live -> FittingHold("正在实时变声，麦克风被它占着", "停止变声") { vm.setHalActive(false) }
            lacking.isNotEmpty() -> FittingHold("${MissingModels.title(lacking.size)}，没有它们变不了声", "去补齐") {
                vm.showMissingModels()
                onDismiss()
            }
            voices?.isEmpty() == true -> FittingHold("还没有能试的音色，先下载或导入一个")
            state.step == FittingStep.READY && look != null && worn != null -> WornPane(
                room = room,
                state = state,
                look = look,
                worn = worn,
                voices = voices.orEmpty(),
                revision = revision,
                strip = strip,
                onRedo = ::record,
                onAdopt = {
                    vm.adopt(look)
                    onDismiss()
                },
            )
            else -> RecordPane(
                state = state,
                opening = opening?.let { voiceDisplayName(it.name) },
                denied = denied,
                strip = strip,
                onRecord = ::record,
                onFinish = room::finishRecording,
            )
        }
    }
}

/** 眼下试不了：说清楚为什么，能就地解决的给一颗按钮。 */
@Composable
private fun FittingHold(reason: String, action: String? = null, onAction: () -> Unit = {}) {
    Text(
        reason,
        Modifier.fillMaxWidth().padding(vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        color = GlassPalette.Ink2,
        fontSize = WhaleType.Callout,
    )
    if (action != null) WhaleButton(action, onAction, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.TONAL)
}

/** 还没有样本：一句说明、一条声音带、一颗大按钮。 */
@Composable
private fun RecordPane(state: FittingState, opening: String?, denied: Boolean, strip: TakeStrip, onRecord: () -> Unit, onFinish: () -> Unit) {
    val heard = strip.heard
    val hearing by remember(heard) { derivedStateOf { heard.intValue > 0 } }
    val seconds by remember(heard) { derivedStateOf { heard.intValue * VoiceCalibrationLevel.CHUNK_MS / 1_000 } }
    val idle = state.step == FittingStep.EMPTY
    val recording = state.step == FittingStep.RECORDING
    val trouble = state.message ?: if (denied) FittingCopy.DENIED else null
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            if (idle) "说几句话，换着音色听" else if (recording) "随便说点什么" else "录好了",
            Modifier.fillMaxWidth().padding(top = 8.dp),
            color = GlassPalette.Ink,
            fontSize = WhaleType.Headline,
            fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
            textAlign = TextAlign.Center,
        )
        Text(
            when {
                trouble != null -> trouble
                idle -> FittingCopy.invite(opening)
                recording -> FittingCopy.listening(hearing, seconds)
                else -> "正在去掉杂音和首尾的空白"
            },
            Modifier.fillMaxWidth().then(if (trouble != null) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
            color = if (trouble != null) GlassPalette.WarnInk else GlassPalette.Ink2,
            fontSize = WhaleType.Caption,
            textAlign = TextAlign.Center,
            style = WhaleType.Tabular,
        )
        TakeStripView(strip)
        RecordButton(
            recording = !idle,
            enabled = if (recording) seconds >= FittingPolicy.MIN_SECONDS else idle && opening != null,
            label = if (idle) "开始录音" else if (recording) FittingCopy.finish(seconds) else "稍等",
            onClick = if (recording) onFinish else onRecord,
        )
    }
}

/** 样本录好了：原声变声来回听，点头像换音色，拖滑杆调参数，满意了整套选用。 */
@Composable
private fun WornPane(
    room: FittingRoom,
    state: FittingState,
    look: Look,
    worn: RoleInfo,
    voices: List<RoleInfo>,
    revision: Long,
    strip: TakeStrip,
    onRedo: () -> Unit,
    onAdopt: () -> Unit,
) {
    val original = state.sound == FittingSound.ORIGINAL
    val dressed = state.sound == FittingSound.DRESSED
    val trouble = state.message

    // 拖回原处等于没动，不重放。
    fun change(next: Look) {
        if (next != look) room.tryOn(next)
    }

    TakeStripView(strip)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WhaleButton(if (original) "停下" else "听原声", { if (original) room.hush() else room.playOriginal() }, Modifier.weight(1f))
        WhaleButton(if (dressed) "停下" else "听变声", { if (dressed) room.hush() else room.tryOn(look) }, Modifier.weight(1f), style = WhaleButtonStyle.TONAL)
        WhaleButton("重录", onRedo)
    }
    Text(
        trouble ?: FittingCopy.status(state, voiceDisplayName(worn.name)),
        if (trouble != null) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
        color = if (trouble != null) GlassPalette.WarnInk else GlassPalette.Ink2,
        fontSize = WhaleType.Caption,
        style = WhaleType.Tabular,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
    LazyRow(
        Modifier.fillMaxWidth().selectableGroup(),
        state = rememberLazyListState(initialFirstVisibleItemIndex = voices.indexOf(worn).coerceAtLeast(0)),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(voices, key = { it.modelId }) { role ->
            val on = role.modelId == worn.modelId
            VoiceHanger(role, revision, on) {
                if (on && dressed) room.hush() else room.tryOn(room.lookOf(role.modelId))
            }
        }
    }
    // 对这个音色不起作用的参数不给滑杆，说明原因。
    if (worn.pitched) {
        val reach = VoiceParamDefaults.PITCH_LIMIT
        FittingDial("音调", "半音，正数更高", look.pitch.toFloat(), -reach..reach, 1f, { BusHomeCopy.signed(it.roundToInt()) }, " 半音") {
            change(look.adjusted(pitch = it.roundToInt()))
        }
        state.matchingPitch?.let { target ->
            GlassMicroCapsule(FittingCopy.match(target, look.pitch), { change(look.adjusted(pitch = target)) }, enabled = target != look.pitch)
        }
    } else {
        WhaleParamLine("音调", IDLE_PARAM, note = "模型没有音高，语调由它自己决定")
    }
    val limit = VoiceParamDefaults.FORMANT_LIMIT
    FittingDial("共振峰", "声道粗细，正数更细更亮", look.formant, -limit..limit, .1f, BusHomeCopy::signedTenths, " 半音") {
        change(look.adjusted(formant = it))
    }
    if (worn.indexed) {
        FittingDial("音色度", "检索率，越高越像模型音色", look.index, 0f..1f, .01f, BusHomeCopy::percent) { change(look.adjusted(index = it)) }
    } else {
        WhaleParamLine("音色度", IDLE_PARAM, note = "没有检索索引，导入时选上 .index 才有")
    }
    WhaleButton("就用这一套", onAdopt, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.PRIMARY, onClickLabel = "换成这个音色，并记住这套参数")
}

/** 音色架上的一格。点一下换上；正穿着的再点一下，在放就停，没放就重放。 */
@Composable
private fun VoiceHanger(role: RoleInfo, revision: Long, on: Boolean, onPick: () -> Unit) {
    val haptics = rememberWhaleHaptics()
    Column(
        Modifier.width(72.dp)
            .clip(WhaleRadius.Medium)
            .selectable(selected = on, role = Role.RadioButton) {
                haptics.picked(already = on)
                onPick()
            }
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // 名字下面就有，头像不再念一遍。
        Box(
            Modifier.clearAndSetSemantics { }
                .then(if (on) Modifier.border(2.dp, GlassPalette.Primary, WhaleRadius.Medium) else Modifier)
                .padding(4.dp),
        ) { RoleAvatarView(role.name, role.dir, size = 52.dp, corner = 12.dp, revision = revision) }
        Text(
            voiceDisplayName(role.name),
            color = if (on) GlassPalette.PrimaryInk else GlassPalette.Ink2,
            fontSize = WhaleType.Micro,
            fontWeight = FontWeight(if (on) WhaleGroupPolicy.WEIGHT_STRONG else WhaleGroupPolicy.WEIGHT_REGULAR),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 一个参数。拖着的时候只有读数跟着走，松手才重新变一遍；点一下直接换。 */
@Composable
private fun FittingDial(
    label: String,
    note: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    step: Float,
    read: (Float) -> String,
    unit: String = "",
    onSettle: (Float) -> Unit,
) {
    var held by remember(value) { mutableFloatStateOf(value) }
    var dragging by remember { mutableStateOf(false) }
    WhaleParamLine(label, read(held), note = note)
    WhaleSlider(
        label, held, read(held) + unit, range,
        onValueChange = {
            held = it
            if (!dragging) onSettle(it)
        },
        step = step,
        onDragState = { down ->
            dragging = down
            if (!down) onSettle(held)
        },
    )
}

/** 声音带要用到的一切。[sample] 为空就是还在录，柱子从 [ring] 里来；[heard] 与 [head] 只在绘制阶段读。 */
private data class TakeStrip(
    val sample: FloatArray?,
    val ring: WaveformRing,
    val heard: IntState,
    val head: FloatState,
    val playing: Boolean,
    val bar: Color,
    val passed: Color,
    val blank: Color,
)

private val TakeStripDraw: CacheDrawScope.(TakeStrip) -> DrawResult = { strip ->
    val gap = size.width / FittingRoom.BARS
    val thick = minOf(3.dp.toPx(), gap * .6f)
    val middle = size.height / 2f
    val reach = middle - thick / 2f
    onDrawBehind {
        val sample = strip.sample
        val heard = if (sample == null) strip.heard.intValue else 0
        val passed = if (strip.playing) strip.head.floatValue * FittingRoom.BARS else 0f
        for (slot in 0 until FittingRoom.BARS) {
            val tall = if (sample != null) sample[slot] else FittingPolicy.liveBar(strip.ring, heard, slot, FittingRoom.BARS)
            val ink = if (slot < passed) strip.passed else if (tall > 0f) strip.bar else strip.blank
            val x = gap * (slot + .5f)
            val half = reach * tall.coerceAtLeast(.02f)
            drawLine(ink, Offset(x, middle - half), Offset(x, middle + half), thick, cap = StrokeCap.Round)
        }
    }
}

/** 声音带：录音时一根根长出来，铺满就是录到头了；录完定住，放到哪儿亮到哪儿。柱高都是真实响度。 */
@Composable
private fun TakeStripView(strip: TakeStrip) {
    Spacer(Modifier.fillMaxWidth().height(56.dp).clearAndSetSemantics { }.isolateRedraw().drawCached(strip, TakeStripDraw))
}
