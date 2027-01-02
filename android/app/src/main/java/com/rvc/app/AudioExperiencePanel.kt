/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.rvc.app.audio.PitchAdvice
import com.rvc.app.audio.ReferenceLook
import com.rvc.app.audio.VitalityCurve
import com.rvc.app.audio.VitalityPlan
import com.rvc.app.audio.VitalityPreset
import com.rvc.app.audio.VoiceprintCard
import com.rvc.app.audio.ZoneLine
import com.rvc.app.audio.ZoneReceipt
import com.rvc.app.nativeengine.NativeModelStore
import com.rvc.app.soundboard.SoundPadPlayer
import com.rvc.app.soundboard.SoundPadPolicy
import com.rvc.app.soundboard.SoundboardDecoder
import com.rvc.app.soundboard.SoundboardLibrary
import com.rvc.app.soundboard.SoundboardMode
import com.rvc.app.soundboard.SoundboardStore
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleSegmentedControl
import com.rvc.app.ui.design.rememberWhaleHaptics
import com.rvc.app.ui.design.whaleSegmentTrack
import com.rvc.app.vinyl.LocalTrackStreamer
import com.rvc.app.vinyl.VinylMediaBridge
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

/**
 * 机架页的音频卡片：人声处理段是「降噪与环境音」，我的声音段是「我的音高」「免夹嗓」「防串麦」「更多」，
 * 音效与伴奏段是「音效板」「伴奏」「系统播放器联动」。每张卡只重组自己；播放线程不发布任何状态，界面低频去看。
 *
 * [live] = 变声正在进行：此时不能录声纹，声垫与伴奏由变声的播放线程混进成品里。
 */
@Composable
internal fun AudioExperiencePanel(
    modifier: Modifier = Modifier,
    live: Boolean = false,
    vm: RvcViewModel? = null,
    cards: Set<AudioCardKey> = AudioCardKey.entries.toSet(),
) {
    // 导入与解析都挂在面板上而不是某张卡上：切到另一段时卡片会被移走，做到一半的事不能跟着断。
    val scope = rememberCoroutineScope()
    val notify: (String) -> Unit = { vm?.postNotice(it) }
    val mine = vm?.let { rememberMyVoice(it, scope, notify) }
    // 「更多」展没展开也挂在面板上：切到别的段再回来还照旧。
    val denoiseMore = rememberSaveable { mutableStateOf(false) }
    Column(
        // 横向 0 让子卡与机架页其它卡片左右边缘严格对齐；上下也不再另加留白，
        // 与上一张机架卡之间就是页面统一的卡片间距。
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AudioPanelTokens.GroupGapDp.dp),
    ) {
        if (AudioCardKey.SOUNDBOARD in cards) SoundboardCard(scope, notify)
        if (AudioCardKey.DENOISE in cards) vm?.let { DenoiseCard(it.denoise, denoiseMore, notify) }
        if (AudioCardKey.MY_PITCH in cards) mine?.let { MyPitchCard(it, live) }
        if (AudioCardKey.VITALITY in cards) mine?.let { VitalityCard(it, live) }
        if (AudioCardKey.OWNER_GATE in cards) mine?.let { OwnerGateCard(it) }
        if (AudioCardKey.MINE_MORE in cards) mine?.let { MineMoreCard(it, live) }
        if (AudioCardKey.VINYL in cards) BackingTrackCard(live, scope)
        if (AudioCardKey.SYSTEM_PLAYER in cards) SystemPlayerCard()
    }
    mine?.let { MyVoiceSheets(it, live) }
}

// ===== 音效板 =====

/** 2×2 声垫：四格一次全看见。空格子点一下去导入，装好的点一下就响；选中的那一格下面才出现一行操作。 */
@Composable
private fun SoundboardCard(scope: CoroutineScope, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val library = remember(context) { SoundboardLibrary.get(context).also { it.restoreAsync() } }
    val slots by SoundboardLibrary.slots.collectAsStateWithLifecycle()
    val duckMask by library.duckMask.collectAsStateWithLifecycle()
    val localSlot by SoundPadPlayer.slot.collectAsStateWithLifecycle()
    var selectedSlot by rememberSaveable { mutableIntStateOf(SoundPadPlayer.NONE) }
    var importingSlot by remember { mutableIntStateOf(SoundPadPlayer.NONE) }
    // 混音器里哪几格在响：只在页面可见时低频看一次，变了才重组这张卡。
    var mixing by remember { mutableIntStateOf(0) }
    PollWhileVisible(library) { mixing = if (AppAudioPreview.isRunning()) library.mixer.playingMask() else 0 }
    StopOnLeave { SoundPadPlayer.stop() }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val slot = selectedSlot
        if (uri != null && slot in 0 until SoundboardDecoder.MAX_SLOTS) {
            importingSlot = slot
            scope.launch(Dispatchers.IO) {
                // 解码后落盘到私有目录，不再依赖源文件的持久授权。
                val result = runCatching { library.import(slot, uri, displayName(context, uri)?.substringBeforeLast('.')) }
                withContext(Dispatchers.Main) {
                    if (importingSlot == slot) importingSlot = SoundPadPlayer.NONE
                    result.onFailure { onMessage("音效导入失败：${PlainWords.why(it)}") }
                }
            }
        }
    }
    val importInto: (Int) -> Unit = { slot ->
        selectedSlot = slot
        picker.launch(arrayOf("audio/*"))
    }
    val play: (Int) -> Unit = { slot ->
        when (SoundPadPolicy.onTap(library.isLoaded(slot), AppAudioPreview.isRunning())) {
            SoundPadPolicy.Tap.IMPORT -> importInto(slot)
            SoundPadPolicy.Tap.MIX -> {
                selectedSlot = slot
                SoundPadPlayer.stop()
                library.play(slot, SoundPadPolicy.modeOf(library.duckMask.value, slot))
                mixing = library.mixer.playingMask()
            }
            SoundPadPolicy.Tap.LOCAL -> {
                selectedSlot = slot
                library.clip(slot)?.let { SoundPadPlayer.play(slot, it, onMessage) }
            }
        }
    }

    AudioGlassCard(
        AudioCardKey.SOUNDBOARD,
        action = {
            WhaleButton(
                "停止全部",
                onClick = {
                    SoundPadPlayer.stop()
                    library.stopAll()
                },
                tier = WhaleButtonTier.SMALL,
                style = WhaleButtonStyle.PLAIN,
                enabled = mixing != 0 || localSlot != SoundPadPlayer.NONE,
            )
        },
    ) {
        (0 until SoundboardDecoder.MAX_SLOTS).chunked(RackGeometry.SOUND_PAD_COLUMNS).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { slot ->
                    SoundPad(
                        slot = slot,
                        info = slots.getOrNull(slot),
                        mode = SoundPadPolicy.modeOf(duckMask, slot),
                        selected = slot == selectedSlot && slots.getOrNull(slot) != null,
                        playing = slot == localSlot || SoundPadPolicy.isPlaying(mixing, slot),
                        importing = slot == importingSlot,
                        onTap = { play(slot) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        val chosen = selectedSlot
        if (slots.getOrNull(chosen) != null) {
            val mode = SoundPadPolicy.modeOf(duckMask, chosen)
            // 叠加 / 压麦记在这一格上：点一下换过去并立刻放一遍，之后点声垫就照这个方式放。
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, target) in listOf("叠加" to SoundboardMode.OVERLAY, "压麦" to SoundboardMode.DUCK)) {
                    GlassSelectableCapsule(
                        text = label,
                        selected = mode == target,
                        onClick = {
                            library.setMode(chosen, target)
                            play(chosen)
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                WhaleButton("替换", onClick = { importInto(chosen) }, Modifier.weight(1f), tier = WhaleButtonTier.SMALL, style = WhaleButtonStyle.PLAIN)
                WhaleButton(
                    "清空",
                    onClick = {
                        selectedSlot = SoundPadPlayer.NONE
                        SoundPadPlayer.stop()
                        scope.launch(Dispatchers.IO) { library.remove(chosen) }
                    },
                    Modifier.weight(1f),
                    tier = WhaleButtonTier.SMALL,
                    style = WhaleButtonStyle.PLAIN,
                )
            }
        }
    }
}

/** 一格声垫：整格都是按钮。左上图标说明点了会怎样（播放 / 导入），下面是名字与时长。 */
@Composable
private fun SoundPad(
    slot: Int,
    info: SoundboardStore.SlotInfo?,
    mode: SoundboardMode,
    selected: Boolean,
    playing: Boolean,
    importing: Boolean,
    onTap: () -> Unit,
    modifier: Modifier,
) {
    val shape = RoundedCornerShape(GlassPalette.wellRadius().dp)
    val loaded = info != null
    Column(
        modifier
            .heightIn(min = RackGeometry.SOUND_PAD_HEIGHT_DP.dp)
            .clip(shape)
            .background(GlassPalette.neutralFill())
            .then(if (selected) Modifier.border(2.dp, GlassPalette.PrimaryInk, shape) else Modifier)
            .semantics {
                this.selected = selected
                stateDescription = if (playing) "播放中" else if (loaded) "已装好" else "空"
            }
            .clickable(enabled = !importing, role = Role.Button, onClickLabel = if (loaded) "播放" else "导入音效", onClick = onTap)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            WhaleGlyphIcon(
                when {
                    playing -> WhaleGlyph.WAVE
                    loaded -> WhaleGlyph.PLAY
                    else -> WhaleGlyph.PLUS
                },
                tint = if (loaded) GlassPalette.PrimaryInk else GlassPalette.Ink2,
                size = 18.dp,
            )
            Text(
                "${slot + 1}",
                Modifier.weight(1f),
                fontSize = WhaleType.Micro,
                color = GlassPalette.Ink2,
                style = WhaleType.Tabular,
                textAlign = TextAlign.End,
            )
        }
        Text(
            when {
                importing -> "正在导入…"
                info != null -> info.name
                else -> "导入音效"
            },
            fontSize = WhaleType.Body,
            color = if (loaded) GlassPalette.Ink else GlassPalette.Ink2,
            fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (info != null) {
            Text(
                SoundPadPolicy.caption(info.durationSeconds, mode, playing),
                fontSize = WhaleType.Micro,
                color = GlassPalette.Ink2,
                style = WhaleType.Tabular,
                maxLines = 1,
            )
        }
    }
}

// ===== 降噪与环境音 =====

/** 唯一一张降噪卡：平时只有三档；尾音收口、人声检测、保留多少环境音收在「更多」里，收着也写明开了哪几样。 */
@Composable
private fun DenoiseCard(control: DenoiseControl, more: MutableState<Boolean>, onMessage: (String) -> Unit) {
    val chosen by control.state.collectAsStateWithLifecycle()
    // AI 降噪没跑起来、或因为手机热先歇着时，实时线程只留下一个记号，界面自己去看。
    var gaveUp by remember { mutableStateOf(AudioMixBus.aiDenoiserGaveUp) }
    var resting by remember { mutableStateOf(AudioMixBus.aiDenoiserRest.resting) }
    PollWhileVisible(Unit, DENOISE_POLL_MS) {
        gaveUp = AudioMixBus.aiDenoiserGaveUp
        resting = AudioMixBus.aiDenoiserRest.resting
    }
    val state = chosen.copy(resting = resting)
    var moreOpen by more
    AudioGlassCard(AudioCardKey.DENOISE) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = WhaleDialogPolicy.SLOT_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PanelLabel("降噪档位", state.note(gaveUp), Modifier.weight(1f))
            if (state.offersDownload) {
                WhaleButton(
                    if (state.percent == null) "下载" else "下载中",
                    onClick = { control.download { onMessage("降噪模型没能下载，请重试") } },
                    tier = WhaleButtonTier.SMALL,
                    style = WhaleButtonStyle.TONAL,
                    enabled = state.percent == null,
                    onClickLabel = "下载 AI 降噪模型",
                )
            }
        }
        WhaleSegmentedControl(
            labels = DenoiseLevel.entries.map { it.label },
            selectedIndex = state.level.ordinal,
            onSelect = { control.choose(DenoiseLevel.entries[it]) },
            role = Role.RadioButton,
            onClickLabel = { "降噪改为$it" },
        )
        WhaleHairline()
        PanelFoldRow("更多", state.folded(), moreOpen) { moreOpen = !moreOpen }
        if (moreOpen) DenoiseMore(state, control)
    }
}

/** 降噪卡「更多」里的三样。收起、展开都不动它们。 */
@Composable
private fun DenoiseMore(state: DenoiseState, control: DenoiseControl) {
    val context = LocalContext.current
    val vadModel = remember(context) { NativeModelStore().resolveSileroVad(context.filesDir) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AudioPanelTokens.InnerGapDp.dp)) {
        PanelSwitchRow(
            title = "尾音收口",
            note = "说完就收干净，不拖电音尾巴",
            on = state.tailGate,
            onChange = control::setTailGate,
        )
        WhaleHairline()
        PanelSwitchRow(
            title = UserFacingLabels.audioModuleTitle("Silero VAD"),
            note = if (vadModel != null) "只在说话时开麦" else "还没下载检测模型，先按音量判断",
            on = state.speechOnly,
            onChange = control::setSpeechOnly,
        )
        WhaleHairline()
        Column(Modifier.padding(top = 4.dp)) {
            val name = UserFacingLabels.audioModuleTitle("RNNoise 残差环境音")
            val usable = state.keepsAmbient
            WhaleParamLine(name, state.ambientText, note = if (usable) "推荐 8%–15%" else "先打开降噪")
            WhaleSlider(
                label = name,
                value = state.ambient,
                valueText = state.ambientText,
                valueRange = 0f..MicHabits.AMBIENT_MOST,
                step = .01f,
                enabled = usable,
                onValueChange = control::setAmbient,
            )
        }
    }
}

private const val DENOISE_POLL_MS = 1_000L

// ===== 我的声音 =====

/**
 * 「我的声音」四张卡共用的东西。挂在面板上，不挂在任何一张卡上：切段、收起「更多」都不会打断录音、
 * 丢掉选文件的结果，也不会把参考音高重新测一次（T-224）。
 */
@Stable
private class MyVoice(
    val vm: RvcViewModel,
    val roleId: String?,
    val roleDir: File?,
    /** 在目标音高里点过的那一格；换了音色就不算数。没有参考音高、也没点过时一格都不亮，不假装已经选了「女声」。 */
    picked: MutableState<Int?>,
    recorder: MutableState<Boolean>,
    owner: MutableState<Boolean>,
    more: MutableState<Boolean>,
    val importReference: () -> Unit,
) {
    var picked by picked
    var recorderOpen by recorder
    var ownerOpen by owner
    var moreOpen by more

    /** 参考音高、音域和建议；刚换音色、还没算到它的时候是 null。 */
    @Composable
    fun fit(): RvcViewModel.VoiceFit? = vm.fit.collectAsStateWithLifecycle().value.takeIf { it.voice == roleId }
}

@Composable
private fun rememberMyVoice(vm: RvcViewModel, scope: CoroutineScope, onMessage: (String) -> Unit): MyVoice {
    val context = LocalContext.current
    val roles by vm.roles.collectAsStateWithLifecycle()
    val roleId by vm.currentRoleId.collectAsStateWithLifecycle()
    val roleDir = roles.firstOrNull { it.modelId == roleId }?.dir
    val picked = remember(roleDir) { mutableStateOf<Int?>(null) }
    val recorder = remember { mutableStateOf(false) }
    val owner = remember { mutableStateOf(false) }
    val more = rememberSaveable { mutableStateOf(false) }
    // 打开机架时，真缺参考音高的音色补测一次；在变声、在下载的话先排着。切段和折叠都不算「打开」。
    LaunchedEffect(vm, roleDir) { if (roleDir != null) vm.measureCurrentIfMissing() }
    // 选文件时应用可能被系统收走再拉起来：记住是替哪个音色选的。
    var askedFor by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val asked = askedFor
        askedFor = null
        if (uri != null) {
            val target = MyVoiceRules.importsTo(asked, roleDir?.path)
            if (target == null) onMessage("中途换了音色，这段参考音没有导入，请再选一次")
            else {
                runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                scope.launch(Dispatchers.IO) {
                    val result = runCatching { RoleReferenceProfiler.analyzeAndSave(context, uri, context.filesDir, File(target), uri.lastPathSegment ?: "参考素材") }
                    withContext(Dispatchers.Main) {
                        result.onSuccess { profile ->
                            picked.value = null
                            vm.referenceImported()
                            onMessage("参考音已保存：${"%.0f".format(profile.refF0Hz)} Hz")
                        }.onFailure { onMessage("参考音提取失败：${PlainWords.why(it)}") }
                    }
                }
            }
        }
    }
    return remember(vm, roleId, roleDir, picker) {
        MyVoice(vm, roleId, roleDir, picked, recorder, owner, more) {
            askedFor = roleDir?.path
            picker.launch(arrayOf("audio/*", "video/*"))
        }
    }
}

/** 录音机和防串麦那两页。不跟着卡片走：录到一半，卡片怎么变都不会把它带走。 */
@Composable
private fun MyVoiceSheets(mine: MyVoice, live: Boolean) {
    if (mine.recorderOpen) {
        val fit = mine.fit()
        CalibrationRecorderSheet(
            vm = mine.vm,
            canCalibrate = !live,
            targetCenterHz = mine.picked ?: fit?.reference?.usable(fit.weights)?.roundToInt(),
            onDismiss = { mine.recorderOpen = false },
        )
    }
    if (mine.ownerOpen) OwnerGateSheet(mine.vm, live, onDismiss = { mine.ownerOpen = false })
}

/** 第一步：录一次自己的音高，看一句建议，点一下用上。录音在录音机那一页里进行。 */
@Composable
private fun MyPitchCard(mine: MyVoice, live: Boolean) {
    val vm = mine.vm
    // 【声学 C1】只存统计量，录音不落盘；删除在录音机里。
    val voiceProfile by vm.voiceProfile.collectAsStateWithLifecycle()
    val fit = mine.fit()
    val reference = fit?.reference?.usable(fit.weights)
    AudioGlassCard(AudioCardKey.MY_PITCH) {
        Text(VoiceprintCard.rangeLine(voiceProfile), fontSize = WhaleType.Body, color = GlassPalette.Ink, style = WhaleType.Tabular)
        fit?.advice?.let { AdviceLines(vm, it) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // T-219：按我的音高和参考音高，把音调、共振峰一起换成建议的。还没录过时先只给「开始录制」。
            if (voiceProfile != null) {
                WhaleButton(
                    "采用建议",
                    onClick = { vm.applyProfileFitToCurrentModel() },
                    Modifier.weight(1f),
                    style = WhaleButtonStyle.PRIMARY,
                    enabled = fit?.advice?.reachable == true,
                )
            }
            WhaleButton(
                VoiceprintCard.primaryLabel(voiceProfile),
                onClick = { mine.recorderOpen = true },
                Modifier.weight(1f),
                style = if (voiceProfile == null) WhaleButtonStyle.PRIMARY else WhaleButtonStyle.SECONDARY,
                enabled = !live,
            )
        }
        MyVoiceRules.blocked(live, mine.roleId != null, voiceProfile != null, fit?.pitched != false, reference)
            ?.let { Text(it, fontSize = WhaleType.Caption, color = GlassPalette.Ink2) }
        if (fit != null && mine.roleDir != null && MyVoiceRules.referenceUpFront(fit.pitched, reference)) {
            WhaleHairline()
            ReferenceLines(vm, fit)
        }
    }
}

/** 第二步：免夹嗓。 */
@Composable
private fun VitalityCard(mine: MyVoice, live: Boolean) {
    AudioGlassCard(AudioCardKey.VITALITY) { VitalitySection(mine.vm, live, chosen = mine.roleDir != null) }
}

/** 第三步：防串麦。这里只说现在怎么样、管不到什么；说明、同意、下载和录 7 秒都在点开的那一页。 */
@Composable
private fun OwnerGateCard(mine: MyVoice) {
    val context = LocalContext.current
    val gate by remember(context) { com.rvc.app.ownvoice.OwnerGate.desk(context).view }.collectAsStateWithLifecycle()
    AudioGlassCard(
        AudioCardKey.OWNER_GATE,
        action = {
            WhaleButton("设置", onClick = { mine.ownerOpen = true }, tier = WhaleButtonTier.SMALL, style = WhaleButtonStyle.TONAL, onClickLabel = "设置防串麦")
        },
        hint = OwnerGateCopy.line(gate),
    ) {
        Text(OwnerGateCopy.BOUNDARY, fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
    }
}

/** 第四步：想自己细调的才用得上，默认收着。 */
@Composable
private fun MineMoreCard(mine: MyVoice, live: Boolean) {
    val vm = mine.vm
    val card = AudioPanelTokens.card(AudioCardKey.MINE_MORE)
    val open = mine.moreOpen
    WhaleGroup {
        WhaleRow(
            card.title,
            note = card.hint,
            onClick = { mine.moreOpen = !open },
            onClickLabel = if (open) "收起" else "展开",
            last = !open,
            expanded = open,
        )
        if (open) WhaleGroupBlock(last = true) {
            val fit = mine.fit()
            val reference = fit?.reference?.usable(fit.weights)
            if (fit != null && mine.roleDir != null) {
                if (!MyVoiceRules.referenceUpFront(fit.pitched, reference)) ReferenceLines(vm, fit)
                ZoneLines(vm, fit, live)
                WhaleHairline()
            }
            PanelLabel("手选目标音高", "点选即移调：按你的音高算好半音数，马上换上", Modifier.fillMaxWidth())
            TargetPitchRow(
                selectedHz = mine.picked ?: reference?.roundToInt(),
                // 点了就真的生效：按我的音高写入移调；还没有参考音高时，就把它记成「手选目标」。
                onPick = { hz -> mine.picked = hz; vm.applyTargetRange(hz.toFloat()) },
            )
            WhaleHairline()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelLabel("参考音", "选一段音频或视频，算出这个音色该有多高", Modifier.weight(1f))
                WhaleButton(
                    if (mine.roleDir != null) "导入参考音" else "先选音色",
                    onClick = mine.importReference,
                    tier = WhaleButtonTier.SMALL,
                    style = WhaleButtonStyle.TONAL,
                    enabled = mine.roleDir != null,
                )
            }
        }
    }
}

/** T-219：「我 103 Hz → 模型 206 Hz · 建议 +12 半音 / 共振峰 +0.60」，和点了会换掉什么。 */
@Composable
private fun AdviceLines(vm: RvcViewModel, advice: PitchAdvice) {
    // 建议说的是现在这一套要不要动，旋钮一动就重新比。
    val key by vm.debugKey.collectAsStateWithLifecycle()
    val formant by vm.debugFormant.collectAsStateWithLifecycle()
    val look by vm.vitalityLook.collectAsStateWithLifecycle()
    val auto = vm.autoFormant
    val (used, takes) = remember(advice, key, formant, auto, look.pro) { advice.inUse(vm.currentTuning(), auto) to vm.adviceTakesOver() }
    Column(Modifier.semantics(mergeDescendants = true) { }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(advice.line, fontSize = WhaleType.Caption, color = GlassPalette.Ink, style = WhaleType.Tabular)
        Text(
            when {
                used -> "正在用这一套"
                advice.reachable && takes -> "${advice.note}；活力档自己的共振峰会换成建议的"
                else -> advice.note
            },
            fontSize = WhaleType.Caption, color = GlassPalette.Ink2,
        )
    }
}

/** T-219：这个音色的参考音高是多少、哪里来的，测出来的用不用。 */
@Composable
private fun ReferenceLines(vm: RvcViewModel, fit: RvcViewModel.VoiceFit) {
    val progress by vm.referenceProgress.collectAsStateWithLifecycle()
    val look = ReferenceLook.of(fit.reference, fit.weights, fit.voice?.let { progress[it] }, fit.pitched)
    StatusLine(look.title, look.note, look.action?.label) {
        if (look.action == ReferenceLook.Action.USE) vm.useMeasuredReference() else vm.measureReference()
    }
}

/** T-219：说话的起伏有没有收进这个音色顺口的那一段。变声时要等引擎说用上了，才写「已生效」。 */
@Composable
private fun ZoneLines(vm: RvcViewModel, fit: RvcViewModel.VoiceFit, live: Boolean) {
    var receipt by remember { mutableStateOf<ZoneReceipt?>(null) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(live, fit, owner) {
        receipt = null
        if (live) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                receipt = AppAudioPreview.zoneReceipt()
                delay(RECEIPT_POLL_MS)
            }
        }
    }
    val line = ZoneLine.of(fit.zone, live, fit.sent, receipt)
    StatusLine("跟随音色音域", line.text, line.action?.label) {
        when (line.action) {
            ZoneLine.Action.FOLLOW -> vm.followZone(true)
            ZoneLine.Action.RELEASE -> vm.followZone(false)
            ZoneLine.Action.MEASURE -> vm.measureReference()
            null -> Unit
        }
    }
}

private const val RECEIPT_POLL_MS = 500L

@Composable
private fun StatusLine(title: String, note: String?, action: String?, onAction: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) { }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = WhaleType.Body, color = GlassPalette.Ink, style = WhaleType.Tabular)
            note?.let { Text(it, fontSize = WhaleType.Caption, color = GlassPalette.Ink2, style = WhaleType.Tabular) }
        }
        action?.let { WhaleButton(it, onClick = onAction, tier = WhaleButtonTier.SMALL, style = WhaleButtonStyle.TONAL) }
    }
}

/** T-217「免夹嗓 · 语调活力」：点一档就好；想细调再拖滑杆，拖到底等于关闭。 */
@Composable
private fun VitalitySection(vm: RvcViewModel, live: Boolean, chosen: Boolean) {
    val look by vm.vitalityLook.collectAsStateWithLifecycle()
    var dragging by remember { mutableStateOf(false) }
    val usable = chosen && look.pitched
    WhaleSegmentedControl(
        labels = VITALITY_TABS,
        selectedIndex = look.tab,
        onSelect = { vm.pickVitality(VitalityPreset.entries.getOrNull(it - 1)) },
        enabled = usable,
        role = Role.RadioButton,
        folds = true,
        onClickLabel = { "选择$it" },
    )
    WhaleParamLine("活力强度", look.value, note = look.title)
    WhaleSlider(
        label = "活力强度",
        value = look.strength.toFloat(),
        valueText = look.value,
        valueRange = 0f..VitalityCurve.FULL.toFloat(),
        step = 1f,
        enabled = usable,
        onValueChange = {
            vm.dragVitality(it.roundToInt())
            // 点一下就跳过去的，没有「松手」这一步。
            if (!dragging) vm.settleVitality()
        },
        onDragState = { down ->
            dragging = down
            if (!down) vm.settleVitality()
        },
    )
    Text(if (chosen) look.note else "先选一个音色", fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
    // T-236：平时没有这一行，AI 连接动过才有。
    if (chosen && look.proNote.isNotEmpty()) StatusLine("AI 另外调了几处", look.proNote, "去掉", vm::dropVoicePro)
    // 只有正在变声、起伏真的放大了，才听得出差别。
    if (live && usable && look.verdict == VitalityPlan.Verdict.READY) {
        WhaleButton(
            if (look.plain) "恢复我的设置" else "试听原语调",
            onClick = { vm.hearPlainPitch(!look.plain) },
            Modifier.fillMaxWidth(),
            style = WhaleButtonStyle.SECONDARY,
        )
    }
}

private val VITALITY_TABS = listOf("关闭") + VitalityPreset.entries.map { it.title }

/** 目标音高快捷档：四格连成一条，与全站分段控件同一套槽与滑块；没选中任何一档时只有槽。 */
@Composable
private fun TargetPitchRow(selectedHz: Int?, onPick: (Int) -> Unit) {
    val targets = VoiceprintCard.TARGETS
    val selectedIndex = targets.indexOfFirst { it.second == selectedHz }
    val haptics = rememberWhaleHaptics()
    Row(Modifier.fillMaxWidth().whaleSegmentTrack(targets.size, selectedIndex).selectableGroup()) {
        targets.forEachIndexed { index, (label, hz) ->
            val active = index == selectedIndex
            Column(
                Modifier.weight(1f)
                    .heightIn(min = WhaleDialogPolicy.SLOT_DP.dp)
                    // 滑块移过来就是按下的反馈，不再叠一层方形涟漪（与分段控件一致）。
                    .selectable(
                        selected = active,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.RadioButton,
                        onClick = {
                            haptics.picked(already = active)
                            onPick(hz)
                        },
                    )
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(label, fontSize = WhaleType.Callout, color = GlassPalette.segmentInk(active), fontWeight = FontWeight(if (active) 700 else 500), maxLines = 1)
                Text("$hz Hz", fontSize = WhaleType.Micro, color = GlassPalette.segmentInk(active), style = WhaleType.Tabular, maxLines = 1)
            }
        }
    }
}

// ===== 伴奏 =====

/** 唱片、曲名与状态、播放 / 暂停、选曲排成一行，下面是音量滑杆与单曲循环。 */
@Composable
private fun BackingTrackCard(live: Boolean, scope: CoroutineScope) {
    val context = LocalContext.current
    val vinyl = remember(context) { AudioMixBus.ensureVinyl(context.applicationContext) }
    var title by remember { mutableStateOf(AudioMixBus.vinylTitle) }
    var volume by remember { mutableFloatStateOf(vinyl.volume) }
    var loop by remember { mutableStateOf(vinyl.loop) }
    fun look() = BackingTrackPolicy.view(
        hasTrack = AudioMixBus.vinylTitle != null,
        armed = vinyl.fadeTarget > 0f,
        live = AppAudioPreview.isRunning(),
        ended = vinyl.ended,
        consumedSamples = vinyl.consumedSamples,
        durationMs = vinyl.durationMs,
        sampleRate = LocalTrackStreamer.SAMPLE_RATE,
    )
    // 播放位置每秒才变一次，变了才重组这张卡；转盘的角度另在绘制阶段读。
    var view by remember { mutableStateOf(look()) }
    PollWhileVisible(vinyl) { view = look() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            scope.launch(Dispatchers.IO) {
                val name = displayName(context, uri) ?: "本地伴奏"
                runCatching { vinyl.loadTrack(uri, vinyl.loop) }
                withContext(Dispatchers.Main) {
                    AudioMixBus.vinylTitle = name
                    title = name
                    view = look()
                }
            }
        }
    }
    AudioGlassCard(AudioCardKey.VINYL) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            VinylDisc(vinyl, live)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title ?: "还没选伴奏", fontSize = WhaleType.Body, color = GlassPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(BackingTrackPolicy.status(view), fontSize = WhaleType.Micro, color = GlassPalette.Ink2, style = WhaleType.Tabular, maxLines = 2)
            }
            val pause = BackingTrackPolicy.showsPause(view)
            WhaleIconButton(
                if (pause) WhaleGlyph.PAUSE else WhaleGlyph.PLAY,
                label = if (pause) "暂停伴奏" else "播放伴奏",
                onClick = {
                    when {
                        pause -> vinyl.pause()
                        // 放到头之后解码线程已经收工，要从头再解一遍。
                        vinyl.ended -> scope.launch(Dispatchers.IO) { runCatching { vinyl.replay() } }
                        else -> vinyl.play()
                    }
                    view = look()
                },
                primary = true,
                enabled = BackingTrackPolicy.playable(view),
            )
            WhaleIconButton(WhaleGlyph.MUSIC, label = "选择本地伴奏", onClick = { picker.launch(arrayOf("audio/*")) })
        }
        Column {
            val amount = "${(volume * 100f).roundToInt()}%"
            WhaleParamLine("伴奏音量", amount)
            WhaleSlider(
                label = "伴奏音量",
                value = volume,
                valueText = amount,
                valueRange = 0f..1f,
                step = .01f,
                onValueChange = { volume = it; vinyl.changeVolume(it) },
            )
        }
        PanelSwitchRow(title = "单曲循环", note = null, on = loop, onChange = { loop = it; vinyl.setLooping(it) })
    }
}

/**
 * 【第三波 R】黑胶转盘：角度只在 graphicsLayer 里读（真在放且页面可见时逐帧更新，只改 RenderNode 旋转，
 * 不重组、不重录盘面）；暂停 / 没开变声 / 减弱动效 / 切页时不请求帧。盘面绘制没有任何 state 读取，只录制一次。
 */
@Composable
private fun VinylDisc(vinyl: LocalTrackStreamer, live: Boolean) {
    val reduceMotion = LocalGlassReduceMotion.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val angle = remember { mutableFloatStateOf(VinylMotion.angleDegrees(vinyl.consumedSamples, LocalTrackStreamer.SAMPLE_RATE)) }
    LaunchedEffect(vinyl, live, reduceMotion, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                if (VinylMotion.spins(vinyl.fadeTarget, reduceMotion, live && !vinyl.ended)) {
                    withFrameMillis { }
                } else {
                    delay(VinylMotion.IDLE_POLL_MS)
                }
                angle.floatValue = VinylMotion.angleDegrees(vinyl.consumedSamples, LocalTrackStreamer.SAMPLE_RATE)
            }
        }
    }
    val face = VinylFace(GlassPalette.VinylDiscBase, GlassPalette.vinylGroove(), GlassPalette.Primary, GlassPalette.vinylSpindle())
    Spacer(Modifier.size(48.dp).graphicsLayer { rotationZ = angle.floatValue }.drawCached(face, VinylFaceDraw))
}

private data class VinylFace(val base: Color, val groove: Color, val label: Color, val spindle: Color)

private val VinylFaceDraw: CacheDrawScope.(VinylFace) -> DrawResult = { face ->
    val unit = size.minDimension
    val middle = Offset(size.width / 2f, size.height / 2f)
    val grooves = Path().apply { for (i in 0..3) addOval(Rect(middle, unit * (.28f + .06f * i))) }
    val line = Stroke(width = 1.dp.toPx())
    onDrawBehind {
        drawCircle(face.base, radius = unit * .49f)
        drawPath(grooves, face.groove, style = line)
        drawCircle(face.label, radius = unit * .14f)
        drawCircle(face.spindle, radius = unit * .025f)
    }
}

// ===== 系统播放器联动 =====

/** 没授权时只有一行引导和「开启联动」；授权后才出现曲名与上一曲 / 播放暂停 / 下一曲。 */
@Composable
private fun SystemPlayerCard() {
    val context = LocalContext.current
    val bridge = remember(context) { VinylMediaBridge(context.applicationContext) }
    var granted by remember { mutableStateOf(bridge.notificationAccessGranted()) }
    var now by remember { mutableStateOf<VinylMediaBridge.NowPlaying?>(null) }
    var cover by remember { mutableStateOf<ImageBitmap?>(null) }
    // 从系统授权页回来、切歌、在音乐软件里暂停，都由这里自己看到，不用再点「读取当前播放器」。
    PollWhileVisible(bridge, intervalMs = SYSTEM_PLAYER_POLL_MS) {
        val allowed = withContext(Dispatchers.IO) { bridge.notificationAccessGranted() }
        val next = if (allowed) withContext(Dispatchers.IO) { bridge.nowPlaying() } else null
        if (next == null) cover = null
        else if (!next.sameTrack(now)) cover = withContext(Dispatchers.IO) { bridge.currentTrack()?.albumArtBytes?.let(::decodeCover) }
        granted = allowed
        now = next
    }
    if (!granted) {
        AudioGlassCard(
            AudioCardKey.SYSTEM_PLAYER,
            action = {
                WhaleButton(
                    "开启联动",
                    onClick = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                    tier = WhaleButtonTier.SMALL,
                    style = WhaleButtonStyle.TONAL,
                    onClickLabel = "打开系统的通知读取授权页",
                )
            },
        )
        return
    }
    AudioGlassCard(AudioCardKey.SYSTEM_PLAYER) {
        val track = now
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            cover?.let {
                Image(
                    bitmap = it,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(40.dp).clip(WhaleRadius.Small),
                )
            }
            PanelLabel(
                track?.title?.ifBlank { "未命名曲目" } ?: "没有正在播放的应用",
                track?.artist?.ifBlank { null } ?: if (track == null) "打开音乐软件放一首歌，这里就能切歌" else null,
                Modifier.weight(1f),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally)) {
            WhaleIconButton(WhaleGlyph.PREVIOUS, label = "上一曲", onClick = bridge::previous, enabled = track != null)
            WhaleIconButton(
                if (track?.playing == true) WhaleGlyph.PAUSE else WhaleGlyph.PLAY,
                label = if (track?.playing == true) "暂停音乐" else "播放音乐",
                onClick = {
                    bridge.playPause()
                    // 先按点下去的意思换图标；对方软件没照做，下一次查询会改回来。
                    if (track != null) now = track.copy(playing = !track.playing)
                },
                primary = true,
                enabled = track != null,
            )
            WhaleIconButton(WhaleGlyph.NEXT, label = "下一曲", onClick = bridge::next, enabled = track != null)
        }
    }
}

private const val SYSTEM_PLAYER_POLL_MS = 1_500L

private fun decodeCover(bytes: ByteArray): ImageBitmap? = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()

// ===== 共用 =====

/** 卡片里的一行开关：整行都能点，读屏念「名称 + 说明 + 开关状态」一次，右侧开关本体不再重复念。 */
@Composable
private fun PanelSwitchRow(title: String, note: String?, on: Boolean, onChange: (Boolean) -> Unit) {
    val haptics = rememberWhaleHaptics()
    val press = remember { MutableInteractionSource() }
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
            .clip(WhaleRadius.Small)
            .toggleable(value = on, interactionSource = press, indication = LocalIndication.current, role = Role.Switch) { next ->
                haptics.toggled(next)
                onChange(next)
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PanelLabel(title, note, Modifier.weight(1f))
        Box(Modifier.clearAndSetSemantics { }) { GlassSwitch(on = on, press = press, onChange = null) }
    }
}

/** 卡片里的一行折叠头：收着的时候也写明里面现在是什么样。 */
@Composable
private fun PanelFoldRow(title: String, note: String, open: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
            .clip(WhaleRadius.Small)
            .semantics { stateDescription = if (open) "已展开" else "已收起" }
            .clickable(onClickLabel = if (open) "收起" else "展开", role = Role.Button, onClick = onToggle),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PanelLabel(title, note, Modifier.weight(1f))
        WhaleGlyphIcon(if (open) WhaleGlyph.EXPAND else WhaleGlyph.FORWARD, tint = GlassPalette.Ink3, size = 14.dp)
    }
}

@Composable
private fun PanelLabel(title: String, note: String?, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, fontSize = WhaleType.Body, color = GlassPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        note?.let { Text(it, fontSize = WhaleType.Micro, color = GlassPalette.Ink2, style = WhaleType.Tabular, maxLines = 2, overflow = TextOverflow.Ellipsis) }
    }
}

/** 页面可见时每隔 [intervalMs] 看一眼；切页、息屏即停，回来立刻先看一次。 */
@Composable
private fun PollWhileVisible(key: Any, intervalMs: Long = VinylMotion.IDLE_POLL_MS, read: suspend () -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val latest by rememberUpdatedState(read)
    LaunchedEffect(key, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                latest()
                delay(intervalMs)
            }
        }
    }
}

/** 切页、切段、退到后台时执行一次 [action]。 */
@Composable
private fun StopOnLeave(action: () -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) action() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            action()
        }
    }
}

/** 系统文件选择器里显示的文件名；查不到返回 null。 */
private fun displayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
}.getOrNull()
