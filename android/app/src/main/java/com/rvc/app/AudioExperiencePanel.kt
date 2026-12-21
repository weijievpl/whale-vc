/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import com.rvc.app.soundboard.SoundboardLibrary
import com.rvc.app.soundboard.SoundboardMode
import com.rvc.app.vinyl.LocalTrackStreamer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.withFrameMillis
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text

/**
 * Audio controls; UI polls vinyl consumption at 10Hz, playback thread publishes no StateFlow.
 *
 * v0.9.0 旗舰 UI：原来 17 个原生 TextButton（大灰/大白、无选中态、无禁用态、
 * 无读屏状态）全部换成 [GlassMicroCapsule] / [GlassSelectableCapsule]，
 * 并把散落的标题拆成 6 张独立磨砂玻璃子卡（[AudioGlassCard]）。
 * 业务逻辑、回调、协程、状态机**一行未改**，只换外观与分组。
 */
@Composable
internal fun AudioExperiencePanel(modifier:Modifier=Modifier,onApplyCalibration:(VoiceAutoCalibrator.Plan)->Unit={},canCalibrate:Boolean=true,vm:RvcViewModel?=null,cards:Set<AudioCardKey> = AudioCardKey.entries.toSet()) {
    val context=LocalContext.current
    val f0Backend = vm?.f0BackendSetting?.collectAsStateWithLifecycle()?.value ?: "rmvpe"
    val roles = vm?.roles?.collectAsStateWithLifecycle()?.value.orEmpty()
    val currentRoleId = vm?.currentRoleId?.collectAsStateWithLifecycle()?.value
    val currentRoleDir = roles.firstOrNull { it.modelId == currentRoleId }?.dir
    val scope=rememberCoroutineScope()
    val library=remember(context){SoundboardLibrary.get(context).also { it.restoreAsync() }}
    val soundSlots=SoundboardLibrary.slots.collectAsStateWithLifecycle().value
    val vinyl=remember(context){AudioMixBus.ensureVinyl(context.applicationContext)}
    var selectedSlot by remember{mutableIntStateOf(0)}
    var trackVolume by remember{mutableStateOf(vinyl.volume)}
    var loopTrack by remember{mutableStateOf(false)}
    var localTrackTitle by remember{mutableStateOf(AudioMixBus.vinylTitle)}
    var vadEnabled by remember{mutableStateOf(AudioMixBus.vad.enabled)}
    var ambientPct by remember{mutableFloatStateOf(AudioMixBus.ambient.percent)}
    var targetCenterHz by remember{mutableIntStateOf(210)}
    var roleProfile by remember(currentRoleDir){mutableStateOf(currentRoleDir?.let { com.rvc.app.RoleReferenceProfiler.read(it) })}
    val voiceProfile = vm?.voiceProfile?.collectAsStateWithLifecycle()?.value
    // 【PR 3】录音在沉浸式录音机 Sheet 里进行；卡片平时只留摘要。
    var recorderOpen by remember{mutableStateOf(false)}
    var externalTrack by remember{mutableStateOf<com.rvc.app.vinyl.VinylMediaBridge.SystemTrack?>(null)}
    val albumArt = remember(externalTrack?.albumArtBytes) { externalTrack?.albumArtBytes?.let { android.graphics.BitmapFactory.decodeByteArray(it,0,it.size)?.asImageBitmap() } }
    LaunchedEffect(roleProfile?.updatedAt) {
        roleProfile?.refF0Hz?.takeIf { it in 70f..500f }?.let { targetCenterHz=kotlin.math.round(it).toInt() }
    }
    val mediaBridge=remember(context){com.rvc.app.vinyl.VinylMediaBridge(context)}
    val vadModel=remember(context){com.rvc.app.nativeengine.NativeModelStore().resolveSileroVad(context.filesDir)}
    var gtcrnFile by remember(context){mutableStateOf(com.rvc.app.nativeengine.NativeModelStore().resolveGtcrn(context.filesDir))}
    var gtcrnEnabled by remember{mutableStateOf(AudioMixBus.gtcrnEnabled)}
    var gtcrnBusy by remember{mutableStateOf(false)}
    var gtcrnProgress by remember{mutableIntStateOf(0)}
    val effectPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null){
            val slot=selectedSlot
            scope.launch(Dispatchers.IO){
                // 解码后落盘到私有目录，不再依赖源文件的持久授权。
                val name=runCatching{context.contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)?.use{c->if(c.moveToFirst())c.getString(0) else null}}.getOrNull()?.substringBeforeLast('.')
                runCatching{library.import(slot,uri,name)}
            }
        }
    }
    val trackPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null){runCatching{context.contentResolver.takePersistableUriPermission(uri,android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)};scope.launch(Dispatchers.IO){
            runCatching{vinyl.loadTrack(uri)}
            val name=runCatching{context.contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)?.use{c->if(c.moveToFirst())c.getString(0) else null}}.getOrNull() ?: "本地伴奏"
            kotlinx.coroutines.withContext(Dispatchers.Main){localTrackTitle=name;AudioMixBus.vinylTitle=name}
        }}
    }
    val referencePicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null){
            runCatching{context.contentResolver.takePersistableUriPermission(uri,android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)}
            val roleDir=currentRoleDir
            if(roleDir==null) vm?.postNotice("请先选择一个模型，再导入参考音")
            else scope.launch(Dispatchers.IO){
                val result=runCatching{com.rvc.app.RoleReferenceProfiler.analyzeAndSave(context,uri,context.filesDir,roleDir,uri.lastPathSegment?:"参考素材")}
                kotlinx.coroutines.withContext(Dispatchers.Main){result.onSuccess{profile->roleProfile=profile;profile.refF0Hz.takeIf{it in 70f..500f}?.let{targetCenterHz=kotlin.math.round(it).toInt()};vm?.postNotice("模型参考音 ${"%.0f".format(profile.refF0Hz)} Hz 已保存")}.onFailure{vm?.postNotice("参考音提取失败：${it.message?:it.javaClass.simpleName}")}}
            }
        }
    }
    // 【第三波 R】不再每 100ms 把播放位置写进面板级 state（整个面板每秒重组 10 次、切页也不停）：
    // 角度只在转盘的 graphicsLayer 里读，已播放秒数只在秒数变化时刷新那一行（见 VinylDisc / VinylProgressText）。
    Column(
        // 横向 0 让子卡与机架页其它卡片左右边缘严格对齐；上下也不再另加留白，
        // 与上一张机架卡之间就是页面统一的卡片间距（T-111：原来会多出 12dp）。
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AudioPanelTokens.GroupGapDp.dp),
    ) {
        // ===== 子卡 1：音效板 / 语音包 =====
        if (AudioCardKey.SOUNDBOARD in cards) AudioGlassCard(AudioCardKey.SOUNDBOARD) {
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                for(i in 0..3) {
                    val info = soundSlots.getOrNull(i)
                    GlassSelectableCapsule(
                        text = if (info != null) "${i+1} · ${info.name}" else "槽位 ${i+1} · 导入",
                        selected = i==selectedSlot,
                        modifier = Modifier.widthIn(max = 168.dp),
                        // 已装载的槽点一下只选中；空槽点一下直接打开导入。
                        onClick = { selectedSlot=i; if (info == null) effectPicker.launch(arrayOf("audio/*")) },
                    )
                }
            }
            val selectedLoaded = soundSlots.getOrNull(selectedSlot) != null
            // 五个动作按「播放 / 管理」分两行等分：360dp 宽时「停止全部」也完整可点，不会被挤出卡片。
            Column {
                CapsuleRow {
                    GlassMicroCapsule(text="叠加试播",onClick={library.play(selectedSlot,SoundboardMode.OVERLAY)},modifier=Modifier.weight(1f),enabled=selectedLoaded)
                    GlassMicroCapsule(text="压麦试播",onClick={library.play(selectedSlot,SoundboardMode.DUCK)},modifier=Modifier.weight(1f),enabled=selectedLoaded)
                    GlassMicroCapsule(text="停止全部",onClick=library::stopAll,modifier=Modifier.weight(1f))
                }
                CapsuleRow {
                    GlassMicroCapsule(text="替换",onClick={effectPicker.launch(arrayOf("audio/*"))},modifier=Modifier.weight(1f),enabled=selectedLoaded)
                    GlassMicroCapsule(text="清空",onClick={val slot=selectedSlot;scope.launch(Dispatchers.IO){library.remove(slot)}},modifier=Modifier.weight(1f),enabled=selectedLoaded)
                }
            }
        }

        // ===== 子卡 2：降噪与环境音（RNNoise 残差 + Silero VAD）=====
        if (AudioCardKey.DENOISE in cards) AudioGlassCard(AudioCardKey.DENOISE) {
            PanelSwitchRow(
                title = UserFacingLabels.audioModuleTitle("RNNoise 残差环境音"),
                note = "当前 ${kotlin.math.round(ambientPct * 100f).toInt()}% · 推荐 8%–15%",
                on = ambientPct>0f,
                onChange = {enabled->ambientPct=if(enabled) .12f else 0f;AudioMixBus.ambient.percent=ambientPct},
            )
            Slider(value=ambientPct,onValueChange={ambientPct=it;AudioMixBus.ambient.percent=it},valueRange=0f..0.25f,modifier=Modifier.fillMaxWidth())
            WhaleHairline(Modifier.padding(vertical = 4.dp))
            PanelSwitchRow(
                title = UserFacingLabels.audioModuleTitle("Silero VAD"),
                note = if(vadModel!=null)"只在说话时开麦" else "未下载模型时按音量判断",
                on = vadEnabled,
                onChange = {enabled->
                    vadEnabled=enabled; AudioMixBus.vad.enabled=enabled
                    if(enabled && vadModel!=null) scope.launch(Dispatchers.IO){ runCatching{ AudioMixBus.loadVadModel(vadModel) } }
                },
            )
        }

        // ===== 子卡 3：GTCRN AI 降噪 =====
        if (AudioCardKey.GTCRN in cards) AudioGlassCard(AudioCardKey.GTCRN) {
            // 进度只在这一行说一次；模型就绪后下载按钮整行收起，不留一颗点不动的「模型就绪」。
            PanelSwitchRow(
                title = "启用 AI 降噪",
                note = when {
                    gtcrnFile!=null -> "模型已就绪"
                    gtcrnBusy -> "正在下载模型 $gtcrnProgress%"
                    else -> "需要先下载模型（523 KB）"
                },
                on = gtcrnEnabled,
                onChange = {enabled->
                    if(!enabled){gtcrnEnabled=false;AudioMixBus.gtcrnEnabled=false}
                    else {
                        val model=gtcrnFile
                        if(model==null){vm?.postNotice("请先下载 AI 降噪模型")}
                        else scope.launch(Dispatchers.IO){
                            runCatching{AudioMixBus.enableGtcrn(model)}.onSuccess{kotlinx.coroutines.withContext(Dispatchers.Main){gtcrnEnabled=true}}
                                .onFailure{kotlinx.coroutines.withContext(Dispatchers.Main){gtcrnEnabled=false;vm?.postNotice("AI 降噪启用失败，请重试")}}
                        }
                    }
                },
            )
            if(gtcrnFile==null) Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                Text("下载后会校验文件完整性",fontSize = WhaleType.Micro,color=GlassPalette.Ink2,modifier=Modifier.weight(1f))
                GlassMicroCapsule(
                    text = if(gtcrnBusy)"下载中" else "下载模型",
                    enabled = !gtcrnBusy,
                    onClick = {
                        if(!gtcrnBusy && gtcrnFile==null){gtcrnBusy=true;scope.launch(Dispatchers.IO){
                            val file=com.rvc.app.nativeengine.GtcrnAssets.download(context.filesDir){done,total->
                                if(total!=null&&total>0)scope.launch(Dispatchers.Main){gtcrnProgress=(done*100/total).toInt().coerceIn(0,100)}
                            }
                            kotlinx.coroutines.withContext(Dispatchers.Main){gtcrnFile=file;gtcrnBusy=false;gtcrnProgress=if(file!=null)100 else 0;if(file==null)vm?.postNotice("模型下载失败，请重试")}
                        }}
                    },
                )
            }
        }

        // ===== 子卡 4：声纹标定（平时只留摘要：我的声纹 + 模型参考音 + 2×2 目标音域；录音在沉浸式录音机 Sheet 里） =====
        if (AudioCardKey.CALIBRATION in cards) AudioGlassCard(AudioCardKey.CALIBRATION) {
            // 【声学 C1】个人声纹档案：只存统计量，录音不落盘；删除在录音机里。
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                    Text("我的个人声纹",fontSize = WhaleType.Body,color=GlassPalette.Ink,maxLines=1)
                    Text(com.rvc.app.audio.VoiceprintCard.rangeLine(voiceProfile),fontSize = WhaleType.Caption,color=GlassPalette.Ink2,style = WhaleType.Tabular)
                }
                GlassMicroCapsule(
                    text = if(canCalibrate) com.rvc.app.audio.VoiceprintCard.primaryLabel(voiceProfile) else "变声中",
                    enabled = canCalibrate,
                    onClick = { recorderOpen = true },
                )
            }
            WhaleHairline(Modifier.padding(vertical = 4.dp))
            // 极简一行「模型参考音」入口（可选；只是告诉 App 这个角色原本的音高）。
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(
                    roleProfile?.let { "模型参考音 ${"%.0f".format(it.refF0Hz)} Hz" } ?: "模型参考音 · 未设置（可选）",
                    fontSize = WhaleType.Caption,color=GlassPalette.Ink2,modifier=Modifier.weight(1f),style = WhaleType.Tabular,maxLines=1,
                    overflow=TextOverflow.Ellipsis,
                )
                // 【声学 C2】按个人声纹把移调对准模型参考音高（显式操作）。
                if(voiceProfile!=null && roleProfile!=null) GlassMicroCapsule(text="按声纹贴合",onClick={ vm?.applyProfileFitToCurrentModel() })
                GlassMicroCapsule(
                    text = if(currentRoleDir!=null)"导入" else "先选模型",
                    enabled = currentRoleDir!=null,
                    onClick = { if(currentRoleDir!=null) referencePicker.launch(arrayOf("audio/*","video/*")) },
                )
            }
            // 目标音域：规整 2×2，四个都完整显示；点选即按声纹移调（模型没有参考音时也当作模型参考）。
            Column {
                com.rvc.app.audio.VoiceprintCard.targetRows().forEach { row ->
                    CapsuleRow {
                        row.forEach { (label,hz)->
                            GlassSelectableCapsule(
                                text = "$label $hz Hz",
                                selected = targetCenterHz==hz,
                                modifier = Modifier.weight(1f),
                                // 点了就真的生效：按个人声纹写入移调；模型没有参考音时记成「目标音域估算」。
                                onClick = { targetCenterHz=hz; vm?.applyTargetRange(hz.toFloat())?.let { roleProfile = it } },
                            )
                        }
                    }
                }
            }
            if (recorderOpen) CalibrationRecorderSheet(
                vm = vm,
                canCalibrate = canCalibrate,
                targetCenterHz = targetCenterHz,
                onApplyPlan = onApplyCalibration,
                onDismiss = { recorderOpen = false },
            )
        }

        // ===== 子卡 5：黑胶 / 本地伴奏 =====
        if (AudioCardKey.VINYL in cards) AudioGlassCard(AudioCardKey.VINYL) {
            // 先看到正在放什么，再是播放控制，最后是音量与循环。
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                VinylDisc(vinyl, albumArt)
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text(localTrackTitle,fontSize = WhaleType.Body,color=GlassPalette.Ink,maxLines=1,overflow=TextOverflow.Ellipsis)
                    Text(externalTrack?.let { "${it.title} · ${it.artist}" } ?: "本地流式伴奏",fontSize = WhaleType.Micro,color=GlassPalette.Ink2,maxLines=1,overflow=TextOverflow.Ellipsis)
                    VinylProgressText(vinyl, loopTrack)
                }
            }
            CapsuleRow {
                GlassMicroCapsule(text="选择本地伴奏",onClick={trackPicker.launch(arrayOf("audio/*"))},modifier=Modifier.weight(1.6f))
                GlassMicroCapsule(text="播放",onClick=vinyl::play,modifier=Modifier.weight(1f))
                GlassMicroCapsule(text="暂停",onClick=vinyl::pause,modifier=Modifier.weight(1f))
            }
            WhaleParamLine("伴奏音量", "${kotlin.math.round(trackVolume * 100f).toInt()}%")
            Slider(value=trackVolume,onValueChange={trackVolume=it;vinyl.changeVolume(it)},valueRange=0f..1f,modifier=Modifier.fillMaxWidth())
            PanelSwitchRow(title="单曲循环",note=null,on=loopTrack,onChange={loopTrack=it;vinyl.setLooping(it)})
        }

        // ===== 子卡 6：系统播放器联动 =====
        if (AudioCardKey.SYSTEM_PLAYER in cards) AudioGlassCard(AudioCardKey.SYSTEM_PLAYER) {
            Text(externalTrack?.let { "${it.title} · ${it.artist}" } ?: "未授权，或没有正在播放的应用 · 本地伴奏仍可用",fontSize = WhaleType.Micro,color=GlassPalette.Ink2)
            // 五个控件全部露出来：上一行是授权与读取，下一行是播放控制，不再横向滑动才找得到。
            Column {
                CapsuleRow {
                    GlassMicroCapsule(text="授权系统媒体访问",onClick={context.startActivity(android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))},modifier=Modifier.weight(1f))
                    GlassMicroCapsule(text="读取当前播放器",onClick={scope.launch(Dispatchers.IO){val state=mediaBridge.currentTrack();kotlinx.coroutines.withContext(Dispatchers.Main){externalTrack=state}}},modifier=Modifier.weight(1f))
                }
                CapsuleRow {
                    GlassMicroCapsule(text="上一曲",onClick=mediaBridge::previous,modifier=Modifier.weight(1f))
                    GlassMicroCapsule(text="播放 / 暂停",onClick=mediaBridge::playPause,modifier=Modifier.weight(1f))
                    GlassMicroCapsule(text="下一曲",onClick=mediaBridge::next,modifier=Modifier.weight(1f))
                }
            }
        }
    }
}

/** 【T-111】一行等分的胶囊：左右边缘与卡片内容对齐。行与行直接相接，48dp 热区自带的留白就是 12dp 视觉行距。 */
@Composable
private fun CapsuleRow(content: @Composable RowScope.() -> Unit) =
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)

/** 【T-111】卡片里的一行开关：左边名称与一句会变化的说明，右边开关；说明里的数字等宽。 */
@Composable
private fun PanelSwitchRow(title: String, note: String?, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = WhaleType.Body, color = GlassPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            note?.let { Text(it, fontSize = WhaleType.Micro, color = GlassPalette.Ink2, style = WhaleType.Tabular, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
        GlassSwitch(on = on, onChange = onChange)
    }
}

/**
 * 【第三波 R】黑胶转盘：角度只在 graphicsLayer 里读（播放且页面可见时逐帧更新，只改 RenderNode 旋转，
 * 不重组、不重录盘面）；暂停 / 减弱动效 / 切页时不请求帧。盘面绘制没有任何 state 读取，只录制一次。
 */
@Composable
private fun VinylDisc(vinyl: LocalTrackStreamer, albumArt: androidx.compose.ui.graphics.ImageBitmap?) {
    val reduceMotion = LocalGlassReduceMotion.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val angle = remember { mutableFloatStateOf(VinylMotion.angleDegrees(vinyl.consumedSamples, LocalTrackStreamer.SAMPLE_RATE)) }
    LaunchedEffect(vinyl, reduceMotion, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                if (VinylMotion.spins(vinyl.fadeTarget, reduceMotion)) {
                    withFrameMillis { }
                } else {
                    delay(VinylMotion.IDLE_POLL_MS)
                }
                angle.floatValue = VinylMotion.angleDegrees(vinyl.consumedSamples, LocalTrackStreamer.SAMPLE_RATE)
            }
        }
    }
    Box(Modifier.size(72.dp).graphicsLayer { rotationZ = angle.floatValue }, contentAlignment = Alignment.Center) {
        androidx.compose.foundation.Canvas(Modifier.size(72.dp)) {
            drawCircle(GlassPalette.VinylDiscBase, radius = size.minDimension * .49f)
            for (r in floatArrayOf(.28f, .34f, .40f, .46f)) drawCircle(GlassPalette.vinylGroove(), radius = size.minDimension * r, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx()))
            drawCircle(GlassPalette.Primary, radius = size.minDimension * .14f)
            drawCircle(GlassPalette.vinylSpindle(), radius = size.minDimension * .025f)
        }
        albumArt?.let { androidx.compose.foundation.Image(bitmap = it, contentDescription = "专辑封面", contentScale = androidx.compose.ui.layout.ContentScale.Crop, modifier = Modifier.size(22.dp).clip(androidx.compose.foundation.shape.CircleShape)) }
    }
}

/** 【第三波 R】已播放秒数：只在页面可见时每 250ms 读一次位置，秒数变了才重组这一行。 */
@Composable
private fun VinylProgressText(vinyl: LocalTrackStreamer, loopTrack: Boolean) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var seconds by remember { mutableIntStateOf(VinylMotion.playedSeconds(vinyl.consumedSamples, LocalTrackStreamer.SAMPLE_RATE)) }
    LaunchedEffect(vinyl, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                seconds = VinylMotion.playedSeconds(vinyl.consumedSamples, LocalTrackStreamer.SAMPLE_RATE)
                delay(VinylMotion.IDLE_POLL_MS)
            }
        }
    }
    val total = if (vinyl.durationMs > 0) "${vinyl.durationMs / 1000}" else "--"
    Text("已播放 ${seconds}s / ${total}s · ${if (loopTrack) "单曲循环" else "不循环"}", fontSize = WhaleType.Micro, color = GlassPalette.Ink2, style = WhaleType.Tabular, maxLines = 1)
}
