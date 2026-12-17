/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    var calibrationPlans by remember{mutableStateOf<List<VoiceAutoCalibrator.Plan>>(emptyList())}
    var calibrationStatus by remember{mutableStateOf("5 秒快标或 25 秒四段精调，建立个人声纹并生成三套参数")}
    val voiceProfile = vm?.voiceProfile?.collectAsStateWithLifecycle()?.value
    var calibrating by remember{mutableStateOf(false)}
    // 跟读提词器：当前该念的示范文案与倒计时（录音中每 200ms 刷新一次剩余秒数，只在提词框里读，只重组那一小块）。
    var cue by remember{mutableStateOf(com.rvc.app.audio.CalibrationPrompter.idle())}
    var cueNowMs by remember{mutableLongStateOf(0L)}
    LaunchedEffect(cue) {
        if (cue.phase == com.rvc.app.audio.CalibrationPrompter.Phase.RECORDING) {
            while (true) { cueNowMs = android.os.SystemClock.uptimeMillis(); delay(200) }
        }
    }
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
            if(roleDir==null) calibrationStatus="请先选择一个角色，再提取参考声纹"
            else scope.launch(Dispatchers.IO){
                val result=runCatching{com.rvc.app.RoleReferenceProfiler.analyzeAndSave(context,uri,context.filesDir,roleDir,uri.lastPathSegment?:"参考素材")}
                kotlinx.coroutines.withContext(Dispatchers.Main){result.onSuccess{profile->roleProfile=profile;profile.refF0Hz.takeIf{it in 70f..500f}?.let{targetCenterHz=kotlin.math.round(it).toInt()};calibrationStatus="角色档案 ${"%.0f".format(profile.refF0Hz)} Hz 已保存"}.onFailure{calibrationStatus="角色档案提取失败：${it.message?:it.javaClass.simpleName}"}}
            }
        }
    }
    // 【第三波 R】不再每 100ms 把播放位置写进面板级 state（整个面板每秒重组 10 次、切页也不停）：
    // 角度只在转盘的 graphicsLayer 里读，已播放秒数只在秒数变化时刷新那一行（见 VinylDisc / VinylProgressText）。
    Column(
        // 只留纵向呼吸感：横向 0 让子卡与机架页其它卡片左右边缘严格对齐。
        modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(AudioPanelTokens.GroupGapDp.dp),
    ) {
        // ===== 子卡 1：音效板 / 语音包 =====
        if (AudioCardKey.SOUNDBOARD in cards) AudioGlassCard(AudioCardKey.SOUNDBOARD) {
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                for(i in 0..3) {
                    val info = soundSlots.getOrNull(i)
                    GlassSelectableCapsule(
                        text = if (info != null) "${i+1} · ${info.name}" else "槽位 ${i+1} · 导入",
                        selected = i==selectedSlot,
                        // 已装载的槽点一下只选中；空槽点一下直接打开导入。
                        onClick = { selectedSlot=i; if (info == null) effectPicker.launch(arrayOf("audio/*")) },
                    )
                }
            }
            val selectedLoaded = soundSlots.getOrNull(selectedSlot) != null
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                GlassMicroCapsule(text="叠加试播",onClick={library.play(selectedSlot,SoundboardMode.OVERLAY)},enabled=selectedLoaded)
                GlassMicroCapsule(text="压麦试播",onClick={library.play(selectedSlot,SoundboardMode.DUCK)},enabled=selectedLoaded)
                GlassMicroCapsule(text="替换",onClick={effectPicker.launch(arrayOf("audio/*"))},enabled=selectedLoaded)
                GlassMicroCapsule(text="清空",onClick={val slot=selectedSlot;scope.launch(Dispatchers.IO){library.remove(slot)}},enabled=selectedLoaded)
                GlassMicroCapsule(text="停止全部",onClick=library::stopAll)
            }
        }

        // ===== 子卡 2：降噪与环境音（RNNoise 残差 + Silero VAD）=====
        if (AudioCardKey.DENOISE in cards) AudioGlassCard(AudioCardKey.DENOISE) {
            Text(UserFacingLabels.audioModuleTitle("RNNoise 残差环境音"),fontSize = WhaleType.Body,color=GlassPalette.Ink)
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("推荐 8%–15%",fontSize = WhaleType.Micro,color=GlassPalette.Ink2,modifier=Modifier.weight(1f))
                GlassSwitch(on=ambientPct>0f,onChange={enabled->ambientPct=if(enabled) .12f else 0f;AudioMixBus.ambient.percent=ambientPct})
            }
            Slider(value=ambientPct,onValueChange={ambientPct=it;AudioMixBus.ambient.percent=it},valueRange=0f..0.25f,modifier=Modifier.fillMaxWidth())
            Text(UserFacingLabels.audioModuleTitle("Silero VAD"),fontSize = WhaleType.Body,color=GlassPalette.Ink)
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text(if(vadModel!=null)"只在说话时开麦" else "未下载模型时按音量判断",fontSize = WhaleType.Micro,color=GlassPalette.Ink2,modifier=Modifier.weight(1f))
                GlassSwitch(on=vadEnabled,onChange={enabled->
                    vadEnabled=enabled; AudioMixBus.vad.enabled=enabled
                    if(enabled && vadModel!=null) scope.launch(Dispatchers.IO){ runCatching{ AudioMixBus.loadVadModel(vadModel) } }
                })
            }
        }

        // ===== 子卡 3：GTCRN AI 降噪 =====
        if (AudioCardKey.GTCRN in cards) AudioGlassCard(AudioCardKey.GTCRN) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text(if(gtcrnFile!=null) "模型已就绪" else "需要先下载模型（523 KB）",fontSize = WhaleType.Micro,color=GlassPalette.Ink2,modifier=Modifier.weight(1f))
                GlassSwitch(on=gtcrnEnabled,onChange={enabled->
                    if(!enabled){gtcrnEnabled=false;AudioMixBus.gtcrnEnabled=false}
                    else {
                        val model=gtcrnFile
                        if(model==null){calibrationStatus="请先下载 AI 降噪模型"}
                        else scope.launch(Dispatchers.IO){
                            runCatching{AudioMixBus.enableGtcrn(model)}.onSuccess{kotlinx.coroutines.withContext(Dispatchers.Main){gtcrnEnabled=true}}
                                .onFailure{kotlinx.coroutines.withContext(Dispatchers.Main){gtcrnEnabled=false;calibrationStatus="AI 降噪启用失败，请重试"}}
                        }
                    }
                })
            }
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text(if(gtcrnBusy) "下载中 $gtcrnProgress%" else "下载后会校验文件完整性",fontSize = WhaleType.Micro,color=GlassPalette.Ink2,modifier=Modifier.weight(1f))
                GlassMicroCapsule(
                    text = if(gtcrnFile!=null)"模型就绪" else if(gtcrnBusy)"下载中 $gtcrnProgress%" else "下载模型",
                    enabled = !gtcrnBusy && gtcrnFile==null,
                    onClick = {
                        if(!gtcrnBusy && gtcrnFile==null){gtcrnBusy=true;scope.launch(Dispatchers.IO){
                            val file=com.rvc.app.nativeengine.GtcrnAssets.download(context.filesDir){done,total->
                                if(total!=null&&total>0)scope.launch(Dispatchers.Main){gtcrnProgress=(done*100/total).toInt().coerceIn(0,100)}
                            }
                            kotlinx.coroutines.withContext(Dispatchers.Main){gtcrnFile=file;gtcrnBusy=false;gtcrnProgress=if(file!=null)100 else 0;if(file==null)calibrationStatus="模型下载失败，请重试"}
                        }}
                    },
                )
            }
        }

        // ===== 子卡 4：声纹标定（上：建立我的个人声纹；下：为当前模型导入参考音，可选） =====
        if (AudioCardKey.CALIBRATION in cards) AudioGlassCard(AudioCardKey.CALIBRATION) {
            // ---- 第一块：我的个人声纹（直接对着麦克风说，不用导入任何文件） ----
            Text("我的个人声纹 · 直接对着麦克风说",fontSize = WhaleType.Callout,color=GlassPalette.Ink,fontWeight=FontWeight(WhaleGroupPolicy.WEIGHT_STRONG))
            Text("不用导入任何文件：点下面的按钮，照着大字念就行。只存统计数字，不存录音。",fontSize = WhaleType.Micro,color=GlassPalette.Ink3)
            // 【声学 C1】个人声纹档案：只存统计量，录音不落盘；可随时删除。
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text(voiceProfile?.let { "我的声纹：${it.summary()}" } ?: "我的声纹：还没建立",fontSize = WhaleType.Micro,color=GlassPalette.Ink2,modifier=Modifier.weight(1f),maxLines=1)
                if(voiceProfile!=null) GlassMicroCapsule(text="删除声纹",onClick={ vm?.clearVoiceProfile(); calibrationPlans=emptyList() })
            }
            CalibrationPrompterBox(cue) { cueNowMs }
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                GlassMicroCapsule(
                    text = if(canCalibrate)"5 秒快标" else "引擎运行中",
                    enabled = canCalibrate && !calibrating,
                    onClick = {
                        val selectedTargetCenterHz=targetCenterHz.toFloat()
                        if(canCalibrate && !calibrating) { calibrating=true; calibrationStatus="照着上面的大字念"; cue=com.rvc.app.audio.CalibrationPrompter.quick(com.rvc.app.audio.CalibrationPrompter.Phase.PREPARE); scope.launch(Dispatchers.IO) {
                            val result=runCatching {
                                delay(com.rvc.app.audio.CalibrationPrompter.PREPARE_MS)
                                kotlinx.coroutines.withContext(Dispatchers.Main) { cue=com.rvc.app.audio.CalibrationPrompter.quick(com.rvc.app.audio.CalibrationPrompter.Phase.RECORDING,android.os.SystemClock.uptimeMillis()) }
                                val captured=VoiceCalibrationCapture.recordSeconds(context,com.rvc.app.audio.VoiceProfileAnalyzer.QUICK_SECONDS)
                                kotlinx.coroutines.withContext(Dispatchers.Main) { cue=com.rvc.app.audio.CalibrationPrompter.analyzing(com.rvc.app.audio.CalibrationPrompter.Mode.QUICK) }
                                val estimate=VoiceCalibrationF0.estimate(context.filesDir,captured,f0Backend)
                                val profile=com.rvc.app.audio.VoiceProfileAnalyzer.analyze(
                                    listOf(com.rvc.app.audio.VoiceProfileAnalyzer.Segment(null,captured,estimate.frames)),
                                    com.rvc.app.audio.VoiceProfile.Mode.QUICK,
                                )
                                Triple(estimate,VoiceAutoCalibrator.calibrate(estimate.frames,selectedTargetCenterHz),profile)
                            }
                            kotlinx.coroutines.withContext(Dispatchers.Main) {
                                calibrating=false
                                cue=com.rvc.app.audio.CalibrationPrompter.idle()
                                result.onSuccess { (estimate,calibration,profile)->
                                    calibrationPlans=calibration.plans;vm?.recordCalibration(calibration)
                                    if(profile!=null) vm?.saveVoiceProfile(profile)
                                    calibrationStatus=if(profile!=null)"${estimate.backend} · 声纹已保存（只存统计数字）" else "没听清，请靠近麦克风再念一次"
                                }.onFailure { calibrationStatus="校准失败：${it.message?:it.javaClass.simpleName}" }
                            }
                        } }
                    },
                )
                GlassMicroCapsule(
                    text = "25 秒精调",
                    enabled = canCalibrate && !calibrating,
                    onClick = {
                        val selectedTargetCenterHz=targetCenterHz.toFloat()
                        if(canCalibrate && !calibrating) { calibrating=true; calibrationStatus="四段依次照着大字念，会自动切到下一段"; scope.launch(Dispatchers.IO) {
                            val result=runCatching {
                                val styles=com.rvc.app.audio.VoiceProfileAnalyzer.Style.entries
                                val segments=styles.mapIndexed { i, style ->
                                    kotlinx.coroutines.withContext(Dispatchers.Main) { cue=com.rvc.app.audio.CalibrationPrompter.fine(i,com.rvc.app.audio.CalibrationPrompter.Phase.PREPARE) }
                                    delay(com.rvc.app.audio.CalibrationPrompter.PREPARE_MS)
                                    kotlinx.coroutines.withContext(Dispatchers.Main) { cue=com.rvc.app.audio.CalibrationPrompter.fine(i,com.rvc.app.audio.CalibrationPrompter.Phase.RECORDING,android.os.SystemClock.uptimeMillis()) }
                                    val captured=VoiceCalibrationCapture.recordSeconds(context,style.seconds)
                                    com.rvc.app.audio.VoiceProfileAnalyzer.Segment(style,captured,VoiceCalibrationF0.estimate(context.filesDir,captured,f0Backend).frames)
                                }
                                kotlinx.coroutines.withContext(Dispatchers.Main) { cue=com.rvc.app.audio.CalibrationPrompter.analyzing(com.rvc.app.audio.CalibrationPrompter.Mode.FINE) }
                                val profile=com.rvc.app.audio.VoiceProfileAnalyzer.analyze(segments,com.rvc.app.audio.VoiceProfile.Mode.FINE)
                                val voicedF0=segments.filter { it.style!=com.rvc.app.audio.VoiceProfileAnalyzer.Style.CONSONANT }.flatMap { it.f0Hz.asList() }.toFloatArray()
                                VoiceAutoCalibrator.calibrate(voicedF0,selectedTargetCenterHz) to profile
                            }
                            kotlinx.coroutines.withContext(Dispatchers.Main) {
                                calibrating=false
                                cue=com.rvc.app.audio.CalibrationPrompter.idle()
                                result.onSuccess { (calibration,profile)->
                                    calibrationPlans=calibration.plans;vm?.recordCalibration(calibration)
                                    if(profile!=null) vm?.saveVoiceProfile(profile)
                                    calibrationStatus=if(profile!=null)"精调完成 · 声纹已保存（只存统计数字，录音已丢弃）" else "有几段没听清，请重新精调"
                                }.onFailure { calibrationStatus="精调失败：${it.message?:it.javaClass.simpleName}" }
                            }
                        } }
                    },
                )
            }
            Text(calibrationStatus,fontSize = WhaleType.Micro,color=GlassPalette.Ink2)
            if(calibrationPlans.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                calibrationPlans.forEach { plan -> GlassMicroCapsule(text="${plan.title} · ${"%+d".format(plan.pitchShift)} st",onClick={onApplyCalibration(plan)}) }
            }

            Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.rowDivider()))

            // ---- 第二块：为当前模型导入参考音（可选；只是告诉 App 这个角色原本的音高，不是建你的声纹） ----
            Text("为当前模型导入参考音（可选）",fontSize = WhaleType.Callout,color=GlassPalette.Ink,fontWeight=FontWeight(WhaleGroupPolicy.WEIGHT_STRONG))
            Text("只用来告诉 App 这个角色原本的音高，让自动移调更准；不是建立你的声纹，没有也能正常用。",fontSize = WhaleType.Micro,color=GlassPalette.Ink3)
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text(roleProfile?.let { "当前模型参考音：${"%.0f".format(it.refF0Hz)}Hz · ${it.sourceLabel}" } ?: "当前模型还没有参考音",fontSize = WhaleType.Micro,color=GlassPalette.Ink2,modifier=Modifier.weight(1f),maxLines=1)
                GlassMicroCapsule(
                    text = if(currentRoleDir!=null)"导入参考音频 / 视频（5–10 秒）" else "先选择模型",
                    enabled = currentRoleDir!=null,
                    onClick = { if(currentRoleDir!=null) referencePicker.launch(arrayOf("audio/*","video/*")) },
                )
            }
            Text("目标音域（点选即按你的声纹移调；没有参考音时也当作模型参考）：${targetCenterHz} Hz",fontSize = WhaleType.Micro,color=GlassPalette.Ink2)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                listOf("萝莉" to 245,"女声" to 210,"少年" to 160,"磁性男" to 115).forEach { (label,hz)->
                    GlassSelectableCapsule(
                        text = "$label ${hz}Hz",
                        selected = targetCenterHz==hz,
                        // 点了就真的生效：按个人声纹写入移调；模型没有参考音时记成「目标音域估算」。
                        onClick = { targetCenterHz=hz; vm?.applyTargetRange(hz.toFloat())?.let { roleProfile = it } },
                    )
                }
            }
            // 【声学 C2】模型声学名片：角色模型高还原 / 全音域模型高自然替身 + 按声纹建议的移调。
            val roleMeta = vm?.roleMeta?.collectAsStateWithLifecycle()?.value.orEmpty()
            val cardKind = com.rvc.app.audio.ModelVoiceCard.kindOf(RoleTags.normalizeAll(roleMeta[currentRoleId]?.tags.orEmpty()))
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text(com.rvc.app.audio.ModelVoiceCard.describe(cardKind,roleProfile?.refF0Hz,voiceProfile),fontSize = WhaleType.Micro,color=GlassPalette.Ink2,modifier=Modifier.weight(1f),maxLines=2)
                if(voiceProfile!=null && roleProfile!=null) GlassMicroCapsule(text="按声纹贴合",onClick={ vm?.applyProfileFitToCurrentModel() })
            }
        }

        // ===== 子卡 5：黑胶 / 本地伴奏 =====
        if (AudioCardKey.VINYL in cards) AudioGlassCard(AudioCardKey.VINYL) {
            VinylProgressText(vinyl, loopTrack)
            Row(horizontalArrangement=Arrangement.spacedBy(4.dp),verticalAlignment=Alignment.CenterVertically){
                Text("伴奏音量",fontSize = WhaleType.Micro,color=GlassPalette.Ink2)
                Slider(value=trackVolume,onValueChange={trackVolume=it;vinyl.changeVolume(it)},valueRange=0f..1f,modifier=Modifier.weight(1f))
                GlassSwitch(on=loopTrack,onChange={loopTrack=it;vinyl.setLooping(it)})
                Text("循环",fontSize = WhaleType.Micro,color=GlassPalette.Ink2)
            }
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                GlassMicroCapsule(text="选择本地伴奏",onClick={trackPicker.launch(arrayOf("audio/*"))})
                GlassMicroCapsule(text="播放",onClick=vinyl::play)
                GlassMicroCapsule(text="暂停",onClick=vinyl::pause)
            }
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                VinylDisc(vinyl, albumArt)
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                    Text(localTrackTitle,fontSize = WhaleType.Caption,color=GlassPalette.Ink,maxLines=1)
                    Text(externalTrack?.let { "${it.title} · ${it.artist}" } ?: "本地流式伴奏",fontSize = WhaleType.Micro,color=GlassPalette.Ink2,maxLines=1)
                }
            }
        }

        // ===== 子卡 6：系统播放器联动 =====
        if (AudioCardKey.SYSTEM_PLAYER in cards) AudioGlassCard(AudioCardKey.SYSTEM_PLAYER) {
            Text(externalTrack?.let { "${it.title} · ${it.artist}" } ?: "未授权或暂无活跃 MediaSession · 本地伴奏仍可用",fontSize = WhaleType.Micro,color=GlassPalette.Ink2)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                GlassMicroCapsule(text="授权系统媒体访问",onClick={context.startActivity(android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))})
                GlassMicroCapsule(text="读取当前播放器",onClick={scope.launch(Dispatchers.IO){val state=mediaBridge.currentTrack();kotlinx.coroutines.withContext(Dispatchers.Main){externalTrack=state}}})
                GlassMicroCapsule(text="上一曲",onClick=mediaBridge::previous)
                GlassMicroCapsule(text="播放 / 暂停",onClick=mediaBridge::playPause)
                GlassMicroCapsule(text="下一曲",onClick=mediaBridge::next)
            }
        }
    }
}

/**
 * 【第三波 R】黑胶转盘：角度只在 graphicsLayer 里读（播放且页面可见时逐帧更新，只改 RenderNode 旋转，
 * 不重组、不重录盘面）；暂停 / 减弱动效 / 切页时不请求帧。盘面绘制没有任何 state 读取，只录制一次。
 */
/**
 * 跟读提词器：大字示范文案 + 剩余秒数；精调时高亮当前段。
 * 剩余秒数通过 [nowMs] 只在这里读，录音中每 200ms 只重组这一小块；准备 / 录音中才铺中性实底（选中态语言）。
 */
@Composable
private fun CalibrationPrompterBox(cue: com.rvc.app.audio.CalibrationPrompter.Cue, nowMs: () -> Long) {
    val active = cue.phase == com.rvc.app.audio.CalibrationPrompter.Phase.PREPARE || cue.phase == com.rvc.app.audio.CalibrationPrompter.Phase.RECORDING
    val recording = cue.phase == com.rvc.app.audio.CalibrationPrompter.Phase.RECORDING
    Column(
        Modifier.fillMaxWidth().clip(WhaleRadius.Medium).then(if (active) Modifier.background(GlassPalette.neutralFill()) else Modifier).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(cue.title, fontSize = WhaleType.Caption, color = GlassPalette.Ink2, modifier = Modifier.weight(1f), maxLines = 1)
            Text(
                com.rvc.app.audio.CalibrationPrompter.countdownLabel(cue, nowMs()),
                fontSize = WhaleType.Callout,
                color = if (recording) GlassPalette.Primary else GlassPalette.Ink2,
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
                maxLines = 1,
            )
        }
        Text(cue.text, fontSize = WhaleType.Headline, color = if (active || cue.mode == null) GlassPalette.Ink else GlassPalette.Ink2)
        if (cue.mode != com.rvc.app.audio.CalibrationPrompter.Mode.QUICK) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                com.rvc.app.audio.CalibrationPrompter.segmentLabels().forEachIndexed { i, label ->
                    val current = cue.mode == com.rvc.app.audio.CalibrationPrompter.Mode.FINE && cue.phase != com.rvc.app.audio.CalibrationPrompter.Phase.ANALYZING && i == cue.index
                    Text(
                        if (cue.mode == null && i == 0) "25 秒精调：$label" else label,
                        fontSize = WhaleType.Micro,
                        color = if (current) GlassPalette.Primary else GlassPalette.Ink3,
                        fontWeight = FontWeight(if (current) WhaleGroupPolicy.WEIGHT_STRONG else WhaleGroupPolicy.WEIGHT_REGULAR),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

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
    Text("已播放 ${seconds}s / ${total}s · ${if (loopTrack) "单曲循环" else "不循环"}", fontSize = WhaleType.Micro, color = GlassPalette.Ink2)
}
