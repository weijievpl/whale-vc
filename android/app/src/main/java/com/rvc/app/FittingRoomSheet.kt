/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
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
import com.rvc.app.nativeengine.NativeBaseModels
import com.rvc.app.nativeengine.VoiceParamDefaults
import com.rvc.app.ui.design.rememberWhaleHaptics
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text

/** 「听自己的变声」里的话（纯 JVM，可单测）。 */
internal object FittingCopy {
    const val TITLE = "听自己的变声"
    const val ENTRY = "说 5 秒，当场对比原声和变声"
    const val OPEN = "打开听自己的变声"
    const val PRIVACY = "录音只放在内存里，关掉就没了"
    const val DENIED = "没有麦克风权限，录不了。请到系统设置里给鲸变打开"
    const val HOLD = "按住说 $GOAL_SECONDS 秒"
    const val HOLD_HINT = "也可以点一下开始，再点一下结束"

    /** 说到这么长就够准了；最长能录 [FittingPolicy.MAX_SECONDS] 秒。 */
    const val GOAL_SECONDS = 5

    /** 开口之前先交代录完会怎样；要下载就先说多大，不等录完才说。 */
    fun invite(voice: String?, lackingMb: Long = 0L): String = when {
        lackingMb > 0L -> "变声还要下载 $lackingMb MB 的文件，只下一次。先录，录完再下"
        voice != null -> "松手就用「$voice」变给你听"
        else -> "录完再挑一个音色"
    }

    fun listening(hearing: Boolean, seconds: Int): String = when {
        !hearing -> "麦克风马上就好"
        seconds >= GOAL_SECONDS -> "已录 $seconds 秒，够了"
        else -> "已录 $seconds 秒"
    }

    /** 录音时大按钮上的字。按着的人松手，点着的人再点一下。 */
    fun finish(held: Boolean): String = if (held) "松手就停" else "说完了"

    /** 一次只说眼下这一件事；边算边播时，听得见的那件优先。 */
    fun status(state: FittingState, voice: String): String = when {
        state.sound == FittingSound.ORIGINAL -> "正在放原声"
        state.sound == FittingSound.DRESSED -> "正在放「$voice」"
        state.percent != null -> "正在变成「$voice」 ${state.percent}%"
        else -> "点头像可以换别的音色"
    }

    fun match(target: Int, now: Int): String = if (target == now) "音调已经对准这个音色" else "音调对准这个音色 ${BusHomeCopy.signed(target)}"
}

/**
 * 全站唯一的「听自己的变声」：按住说几秒 → 缺什么补什么 → 对比原声和变声 → 就用这个。听的都是同一段，不用反复开口。
 * 录、算、放都在 [FittingRoom] 里，这一页只管看和点。切到后台就放开麦克风和引擎，关掉则什么都不留。
 */
@Composable
internal fun FittingRoomSheet(vm: RvcViewModel, onElsewhere: () -> Unit, onDismiss: () -> Unit) {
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
    val lacking = MissingModels.missing(base)
    var denied by remember { mutableStateOf(false) }
    /** 刚选用的那一套；接着问要不要用到别的应用。 */
    var chosen by remember { mutableStateOf<Look?>(null) }
    // 录到哪儿、放到哪儿：每帧从 [room] 抄一份，只给声音带画。
    val heard = remember { mutableIntStateOf(0) }
    val head = remember { mutableFloatStateOf(0f) }

    fun begin() {
        denied = false
        heard.intValue = 0
        room.record(ListenFlow.voiceAfterRecording(lacking.size, state.look?.voice, opening?.modelId))
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) begin() else denied = true
    }

    fun record() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin()
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    // 查一次就够：这一页开着时，别的应用那条路不会自己变好。
    val elsewhereReady by produceState(true) { value = withContext(Dispatchers.IO) { OtherAppsGuide.ready(vm.otherAppsFacts()) } }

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

    // 录音时还缺东西：一补齐就接着变，不用再点。
    val sampled = state.step == FittingStep.READY
    val step = ListenFlow.step(live, sampled, lacking.size, voices?.size)
    val wearing = voices?.any { it.modelId == state.look?.voice } == true
    LaunchedEffect(step, wearing, opening?.modelId) {
        if (step == ListenStep.COMPARE && !wearing && opening != null) room.tryOn(room.lookOf(opening.modelId))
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
        val look = state.look
        val worn = voices?.firstOrNull { it.modelId == look?.voice }
        val used = chosen
        when {
            used != null -> ChosenPane(
                voice = voiceDisplayName(voices?.firstOrNull { it.modelId == used.voice }?.name.orEmpty()),
                onElsewhere = {
                    onDismiss()
                    onElsewhere()
                },
                onDone = onDismiss,
            )
            step == ListenStep.BUSY -> FittingHold("正在实时变声，麦克风被它占着", "停止变声") { vm.setHalActive(false) }
            step == ListenStep.RECORD -> RecordPane(
                state = state,
                invite = FittingCopy.invite(opening?.let { voiceDisplayName(it.name) }, MissingModels.megabytes(lacking)),
                denied = denied,
                strip = strip,
                onRecord = ::record,
                onFinish = room::finishRecording,
            )
            step == ListenStep.PREPARE -> PreparePane(
                vm = vm,
                lacking = lacking,
                voiceless = voices?.isEmpty() == true,
                strip = strip,
                playing = state.sound != null,
                onOriginal = { if (state.sound != null) room.hush() else room.playOriginal() },
            )
            look != null && worn != null -> WornPane(
                room = room,
                state = state,
                look = look,
                worn = worn,
                voices = voices.orEmpty(),
                revision = revision,
                strip = strip,
                onRedo = room::forgetTake,
                onAdopt = {
                    vm.adopt(look)
                    room.hush()
                    // 别的应用早就能用了，不再多问一步。
                    if (elsewhereReady) onDismiss() else chosen = look
                },
            )
            else -> FittingHold("正在准备音色…")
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

/** 选好了：先到这里也行，要用到别的应用再去设置。 */
@Composable
private fun ChosenPane(voice: String, onElsewhere: () -> Unit, onDone: () -> Unit) {
    PaneTitle("以后就用「$voice」")
    Text(
        "想让微信、QQ 或游戏里的人也听到，还要做几步设置。现在不做也行，首页随时能开。",
        Modifier.fillMaxWidth(),
        color = GlassPalette.Ink2,
        fontSize = WhaleType.Callout,
        textAlign = TextAlign.Center,
    )
    WhaleButton("用到微信 / QQ / 游戏", onElsewhere, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.PRIMARY)
    WhaleButton("先到这里", onDone, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE)
}

@Composable
private fun PaneTitle(text: String) {
    Text(
        text,
        Modifier.fillMaxWidth().padding(top = 8.dp),
        color = GlassPalette.Ink,
        fontSize = WhaleType.Headline,
        fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
        textAlign = TextAlign.Center,
    )
}

/** 还没有样本：一句说明、一条声音带、一颗大按钮。 */
@Composable
private fun RecordPane(state: FittingState, invite: String, denied: Boolean, strip: TakeStrip, onRecord: () -> Unit, onFinish: () -> Unit) {
    val context = LocalContext.current
    val heard = strip.heard
    val hearing by remember(heard) { derivedStateOf { heard.intValue > 0 } }
    val seconds by remember(heard) { derivedStateOf { heard.intValue * VoiceCalibrationLevel.CHUNK_MS / 1_000 } }
    val idle = state.step == FittingStep.EMPTY
    val recording = state.step == FittingStep.RECORDING
    val trouble = state.message ?: if (denied) FittingCopy.DENIED else null
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PaneTitle(if (idle) "说几句话，听听变声后的自己" else if (recording) "随便说点什么" else "录好了")
        Text(
            when {
                trouble != null -> trouble
                idle -> invite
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
        TalkButton(idle = idle, recording = recording, onRecord = onRecord, onFinish = onFinish)
        if (denied) WhaleButton("去系统设置", { AppPermissions.openDetails(context) }, onClickLabel = "打开鲸变的应用信息")
        else Text(FittingCopy.HOLD_HINT, color = GlassPalette.Ink2, fontSize = WhaleType.Caption)
    }
}

/** 按住说、松手停，或者点一下开始再点一下停。读屏和外接键盘走后一种。录音中不震动，免得录进去。 */
@Composable
private fun TalkButton(idle: Boolean, recording: Boolean, onRecord: () -> Unit, onFinish: () -> Unit) {
    val press = remember { HoldToTalk() }
    val touch = remember { MutableInteractionSource() }
    var held by remember { mutableStateOf(false) }
    val usable = idle || recording
    val label = if (idle) FittingCopy.HOLD else if (recording) FittingCopy.finish(held) else "稍等"
    val act by rememberUpdatedState { what: HoldToTalk.Act ->
        when (what) {
            HoldToTalk.Act.START -> onRecord()
            HoldToTalk.Act.FINISH -> onFinish()
            HoldToTalk.Act.NONE -> Unit
        }
    }
    val enabled by rememberUpdatedState(usable)
    val busy by rememberUpdatedState(recording)
    RecordButton(
        recording = !idle,
        enabled = usable,
        label = label,
        interaction = touch,
        gesture = Modifier
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (!usable) disabled()
                onClick(label = if (recording) "结束录音" else "开始录音") {
                    act(if (busy) HoldToTalk.Act.FINISH else HoldToTalk.Act.START)
                    true
                }
            }
            // 键不能跟着录音状态变：一变手势就断，松手就收不到了。
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    if (!enabled) return@awaitEachGesture
                    val pressed = PressInteraction.Press(down.position)
                    touch.tryEmit(pressed)
                    held = true
                    act(press.down(SystemClock.uptimeMillis(), busy))
                    try {
                        do {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                    } finally {
                        held = false
                        touch.tryEmit(PressInteraction.Release(pressed))
                        act(press.up(SystemClock.uptimeMillis()))
                    }
                }
            },
    )
}

/** 录好了还差东西：文件写明多大、下到哪儿，音色当场就能挑。补齐后自己接着变。 */
@Composable
private fun PreparePane(vm: RvcViewModel, lacking: List<NativeBaseModels.Kind>, voiceless: Boolean, strip: TakeStrip, playing: Boolean, onOriginal: () -> Unit) {
    PaneTitle("录好了，还差一点")
    TakeStripView(strip)
    WhaleButton(if (playing) "停下" else "听原声", onOriginal, Modifier.fillMaxWidth())
    if (lacking.isNotEmpty()) RequiredFiles(vm, lacking)
    if (voiceless) StarterVoices(vm)
}

@Composable
private fun RequiredFiles(vm: RvcViewModel, lacking: List<NativeBaseModels.Kind>) {
    val busy by vm.downloading.collectAsStateWithLifecycle()
    val size = MissingModels.megabytes(lacking)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("变声要用的文件", color = GlassPalette.Ink, fontSize = WhaleType.Body)
        if (busy) {
            val percent by vm.downloadProgress.collectAsStateWithLifecycle()
            val words by vm.downloadState.collectAsStateWithLifecycle()
            LinearProgressIndicator(progress = percent / 100f, modifier = Modifier.fillMaxWidth())
            Text(words ?: "正在处理…", color = GlassPalette.Ink2, fontSize = WhaleType.Caption, style = WhaleType.Tabular)
        } else {
            val result by vm.importResult.collectAsStateWithLifecycle()
            val failed = result?.takeIf { NoticePolicy.classify(it) == NoticeTone.ERROR }
            Text(
                failed ?: "共 $size MB，只下一次，以后没网也能变声。用流量的话留意一下",
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = if (failed != null) GlassPalette.DangerInk else GlassPalette.Ink2,
                fontSize = WhaleType.Caption,
            )
            WhaleButton("下载 $size MB", vm::downloadAllRequiredBaseModels, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.PRIMARY)
        }
    }
}

/** 一个音色都没有：列几个内置的，点一下就装。更多的在音色库里。 */
@Composable
private fun StarterVoices(vm: RvcViewModel) {
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    val catalog by produceState<GitHubVoiceCatalogClient.Result?>(null, attempt) {
        value = null
        value = ModelHubNetwork.fetchGitHubCatalog()
    }
    val plaza by VoicePlazaController.state.collectAsStateWithLifecycle()
    // 全局提示压在这个抽屉下面看不见，装不上的原因就写在这里。
    var said by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(plaza.lastInstalledRoleId) {
        val id = plaza.lastInstalledRoleId ?: return@LaunchedEffect
        VoicePlazaController.consumeLastInstalledRole(id)
        vm.refreshRoles().join()
        vm.setCurrentRole(id)
    }
    val shown = catalog
    WhaleGroup(header = "先挑一个音色", footer = said ?: "更多音色在「音色」页") {
        when {
            shown == null -> WhaleRow("正在读取音色目录…", last = true)
            shown.entries.isEmpty() -> WhaleRow(
                "音色目录没打开", note = shown.error ?: "请检查网络", value = "再试",
                onClick = { attempt++ }, onClickLabel = "再读一次音色目录", last = true,
            )
            else -> {
                val few = shown.entries.take(STARTER_COUNT)
                few.forEachIndexed { i, entry ->
                    val active = plaza.activeImport?.takeIf { it.voiceId == entry.id }
                    WhaleRow(
                        voiceDisplayName(entry.name),
                        note = active?.stage ?: entry.tags.joinToString(" · ").ifBlank { null },
                        value = active?.let { "${it.percent}%" } ?: VoicePlazaController.formatMb(entry.pth.size + (entry.index?.size ?: 0L)),
                        // 一次只装一个；正在装时别的行先不能点。
                        onClick = if (plaza.activeImport != null) null else ({
                            said = null
                            VoicePlazaController.launchInstall(context, entry) { said = it }
                        }),
                        onClickLabel = "下载这个音色",
                        last = i == few.lastIndex,
                    )
                }
            }
        }
    }
}

private const val STARTER_COUNT = 4

/** 样本录好了：原声变声来回听，点头像换音色，满意了整套选用。 */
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
    var tuning by rememberSaveable { mutableStateOf(false) }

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
    // 音调已经按你的声音对好；想细调的人自己展开。
    if (tuning) FineTuning(state, look, worn, ::change)
    else WhaleButton("自己调一调", { tuning = true }, style = WhaleButtonStyle.PLAIN, onClickLabel = "展开音调、共振峰和音色度")
    WhaleButton("就用这个", onAdopt, Modifier.fillMaxWidth(), tier = WhaleButtonTier.LARGE, style = WhaleButtonStyle.PRIMARY, onClickLabel = "换成这个音色，并记住这套参数")
}

/** 三根滑杆。对这个音色不起作用的参数不给滑杆，说明原因。 */
@Composable
private fun FineTuning(state: FittingState, look: Look, worn: RoleInfo, change: (Look) -> Unit) {
    if (worn.pitched) {
        val reach = VoiceParamDefaults.PITCH_LIMIT
        FittingDial("音调", "半音，正数更高", look.pitch.toFloat(), -reach..reach, 1f, { BusHomeCopy.signed(it.roundToInt()) }, " 半音") {
            change(look.adjusted(pitch = it.roundToInt()))
        }
        state.matchingPitch?.let { target ->
            GlassMicroCapsule(FittingCopy.match(target, look.pitch), { change(look.adjusted(pitch = target)) }, enabled = target != look.pitch)
        }
    } else {
        WhaleParamLine("音调", IDLE_PARAM, note = "这个音色不能移调，语调由它自己决定")
    }
    val limit = VoiceParamDefaults.FORMANT_LIMIT
    FittingDial("共振峰", "声道粗细，正数更细更亮", look.formant, -limit..limit, .1f, BusHomeCopy::signedTenths, " 半音") {
        change(look.adjusted(formant = it))
    }
    if (worn.indexed) {
        FittingDial("音色度", "越高越像这个音色", look.index, 0f..1f, .01f, BusHomeCopy::percent) { change(look.adjusted(index = it)) }
    } else {
        WhaleParamLine("音色度", IDLE_PARAM, note = "没有索引文件，导入时选上 .index 才有")
    }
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
