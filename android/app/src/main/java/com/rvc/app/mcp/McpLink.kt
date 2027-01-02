/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.rvc.app.AppAudioPreview
import com.rvc.app.AppForeground
import com.rvc.app.AppPermissions
import com.rvc.app.AppPrefs
import com.rvc.app.BLEND_FAILED
import com.rvc.app.BuildConfig
import com.rvc.app.DenoiseLevel
import com.rvc.app.Earback
import com.rvc.app.EarbackCopy
import com.rvc.app.EchidnaRack
import com.rvc.app.EchidnaRackPresets
import com.rvc.app.EngineMode
import com.rvc.app.ImportTally
import com.rvc.app.OfflineAudioConverter
import com.rvc.app.PlainWords
import com.rvc.app.PreviewSession
import com.rvc.app.ReportScrub
import com.rvc.app.RoleInfo
import com.rvc.app.RoleManager
import com.rvc.app.RoleReferenceStore
import com.rvc.app.RvcAudioService
import com.rvc.app.RvcViewModel
import com.rvc.app.VirtualMicEngine
import com.rvc.app.audio.RecipeLook
import com.rvc.app.audio.Tuning
import com.rvc.app.audio.VitalityPreset
import com.rvc.app.nativeengine.AudioTimelineTelemetry
import com.rvc.app.nativeengine.F0Choice
import com.rvc.app.nativeengine.F0Core
import com.rvc.app.nativeengine.StreamEarMode
import com.rvc.app.nativeengine.WarmShelf
import com.rvc.app.ownvoice.KeystoreSeal
import com.rvc.app.pthimport.BlendMade
import com.rvc.app.rack.RackPreset
import com.rvc.app.voiceDisplayName
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** 整个应用只有这一个「AI 连接」。界面在的时候把自己接上来，走了就摘掉；它不留住界面。 */
@SuppressLint("StaticFieldLeak") // 只留应用自己的 Context
internal object McpLink {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var phone: WeakReference<McpPhone> = WeakReference(null)
    @Volatile private var made: McpHost? = null

    /** 头一次用到时才建。只读一次偏好，不碰钥匙库。 */
    @Synchronized
    fun host(context: Context): McpHost = made ?: context.applicationContext.let { home ->
        McpHost(AppPrefs.main(home), McpVault({ home.noBackupFilesDir }, KeystoreSeal("whale_mcp_key")), Desk(home)).also { made = it }
    }

    fun attach(next: McpPhone) {
        phone = WeakReference(next)
    }

    fun detach(old: McpPhone) {
        if (phone.get() === old) phone = WeakReference(null)
    }

    /** 人要用声音这一路了：AI 的试变声和导入都停下。没在做就什么也不做。 */
    fun yieldTrial() {
        made?.desk?.room?.bench?.drop()
        made?.desk?.room?.ops?.giveWay()
        WarmShelf.trial.drop()
    }

    /** 等它把引擎放干净；刚才那一瞬又起来的也请它停。不在主线程上叫。 */
    fun awaitTrialGone() {
        yieldTrial()
        val bench = made?.desk?.room?.bench
        val until = SystemClock.elapsedRealtime() + HALT_MS
        val ops = made?.desk?.room?.ops
        while ((bench?.quiet() == false || ops?.blending() == true || PreviewSession.exclusiveHolder() == PreviewSession.AI_HOLDER) && SystemClock.elapsedRealtime() < until) Thread.sleep(20)
    }

    /** 手机上点的「回滚上次 AI 调音」，[seen] 是点的时候看到的那一次。不在主线程上叫。 */
    fun rollback(context: Context, seen: BookPast): Rolled = McpStudio.rollback(host(context).desk, seen)

    /** 手机这边按下的急停。等到声音真的停了才回来，不在主线程上叫。 */
    fun halt(context: Context): PhoneHalt = host(context).desk.halt()

    private fun here(): McpPhone = phone.get() ?: throw McpNo(McpNo.AWAY, "鲸变的界面关掉了，请用户打开鲸变再试")

    private class Desk(private val home: Context) : McpDesk {
        override val version: String = BuildConfig.VERSION_NAME
        override val build: Int = BuildConfig.VERSION_CODE

        // 录音是本人的声音：放在不参与系统备份的目录里，不会跟着备份传出去。
        override val room = McpRoom { home.noBackupFilesDir }
        private val turn = McpTurn { main.post(it) }

        override fun <T> onMain(work: (McpPhone) -> T): T = turn.take { work(here()) }
        override fun <T> aside(work: (McpPhone) -> T): T = work(here())

        override fun halt(): PhoneHalt {
            // 界面在，走它那条停法，按钮和灵动岛跟着变；不在或者卡住了，直接停服务。
            val viaPage = runCatching { onMain { it.run(false); it.earback(false) } }.isSuccess
            if (!viaPage) {
                Earback.set(enabled = false)
                RvcAudioService.stopEverythingAsync(home)
            }
            val until = SystemClock.elapsedRealtime() + HALT_MS
            while (AppAudioPreview.isRunning() && SystemClock.elapsedRealtime() < until) Thread.sleep(20)
            return PhoneHalt(silent = !AppAudioPreview.isRunning(), sending = VirtualMicEngine.isRunning(), earback = Earback.state.value.on)
        }
    }

    private const val HALT_MS = 3_000L
}

/** 接到界面上：每一样都走按钮、滑杆走的那条路，没有另外一份状态。 */
internal class McpPhoneOfApp(private val vm: RvcViewModel) : McpPhone {
    private val home: Context get() = vm.getApplication<Application>()

    override fun now(): PhoneNow {
        val role = vm.roles.value.firstOrNull { it.modelId == vm.currentRoleId.value }
        val live = AppAudioPreview.isRunning()
        return PhoneNow(
            voice = role?.let(::face),
            engine = when {
                vm.turning == false -> EngineMode.STOPPING
                vm.turning == true || live && vm.engineStartStatus.value != null -> EngineMode.STARTING
                live && vm.injectRunning.value -> EngineMode.INJECTING
                live -> EngineMode.PREVIEW
                vm.engineStartError.value != null -> EngineMode.FAILED
                else -> EngineMode.OFF
            },
            trouble = vm.engineStartError.value,
            channel = vm.injectMode.value.name.lowercase(),
            sending = vm.injectRunning.value,
            earback = Earback.state.value,
            earbackVolume = vm.earbackVolume.value,
            f0 = F0Core.named(vm.f0BackendSetting.value),
            f0InUse = if (live) AudioTimelineTelemetry.shared.summary(1).meta?.f0Backend?.ifEmpty { null } else null,
            ear = vm.streamEar.value,
            earReady = vm.streamEarReady(),
            tuning = vm.currentTuning(),
            vitality = vm.vitalityLook.value,
            reach = vm.recipeReach(),
            inFront = AppForeground.inApp.value,
            microphone = AppPermissions.microphone(home),
        )
    }

    private fun face(role: RoleInfo) = PhoneVoice(role.modelId, voiceDisplayName(role.name), role.pitched, role.indexed)

    override fun wearVoice(id: String): String? {
        val role = vm.roles.value.firstOrNull { it.modelId == id } ?: return "没有这个音色，先用 wv_catalog 看看装了哪些"
        if (!RoleManager.isStreamQdqRole(role.dir)) return OLD
        vm.setCurrentRole(id)
        return if (vm.currentRoleId.value == id) null else vm.notice.value ?: "没能换过去，过一会儿再试"
    }

    override fun tune(next: Tuning, pitchPicked: Boolean) = vm.tune(next, pitchPicked)
    override fun vitality(preset: VitalityPreset?) {
        vm.pickVitality(preset)
    }

    override fun vitality(strength: Int) {
        vm.dragVitality(strength)
        vm.settleVitality()
    }

    override fun rack(preset: RackPreset) = vm.rack.pick(preset)
    override fun rack(change: (EchidnaRack.Params) -> EchidnaRack.Params) = vm.rack.edit(change)
    override fun scene(preset: EchidnaRackPresets.Preset) = vm.applyScenePreset(preset)

    override fun recipe(code: String): String? {
        val desk = vm.recipes
        if (desk.look.value.page != RecipeLook.Page.CLOSED) return "用户正在手机上看配方，等关了再用"
        desk.check(code)
        desk.apply()
        // 没用上的话会停在对照表那一页，不能留在用户屏幕上。
        val left = desk.look.value
        if (left.page == RecipeLook.Page.CLOSED) return null
        desk.close()
        return left.said ?: "没能用上，再试一次"
    }

    override fun run(on: Boolean): String? {
        if (!on) {
            vm.setHalActive(false)
            return null
        }
        if (vm.turning == true || AppAudioPreview.isRunning() && vm.turning != false) return null
        if (!AppPermissions.microphone(home)) return "鲸变还没有麦克风权限，请用户在手机上点一次「开始变声」，允许用麦克风"
        // 系统不让后台的应用打开麦克风。
        if (!AppForeground.inApp.value) return "系统不许在后台打开麦克风，请用户先把鲸变打开在屏幕上"
        PreviewSession.exclusiveNote()?.let { return it }
        val role = vm.roles.value.firstOrNull { it.modelId == vm.currentRoleId.value } ?: return "还没选音色，先用 wv_voice_select 选一个"
        if (!RoleManager.isStreamQdqRole(role.dir)) return OLD
        vm.setHalActive(true)
        return if (vm.turning == true || AppAudioPreview.isRunning()) null else vm.notice.value ?: "没能开始变声，请用户看一眼手机"
    }

    override fun earback(on: Boolean): String? = if (Earback.set(on)) null else EarbackCopy.ASK_TITLE
    override fun earbackVolume(percent: Int) = vm.setEarbackVolume(percent)

    override fun f0(core: F0Core?): String? {
        if (AppAudioPreview.isRunning() || vm.turning == true) return "变声中不能换音高算法，先停下来"
        vm.setF0Backend(core?.key ?: F0Choice.AUTO)
        return null
    }

    override fun streamEar(on: Boolean): String? {
        if (on && !vm.streamEarReady()) return "流式新耳朵还没下载，请用户在 设置 → 引擎与资源 里下载"
        if (on != (vm.streamEar.value == StreamEarMode.LIVE) && (AppAudioPreview.isRunning() || vm.turning == true)) return "变声中不能换流式新耳朵，先停下来"
        vm.setStreamEar(if (on) StreamEarMode.LIVE else StreamEarMode.OFF)
        return null
    }

    override fun shelf(): List<PhoneShelfItem> = vm.roles.value.map { role ->
        val reference = RoleReferenceStore.read(role.dir)
        val hz = reference.usable(role.weights)
        PhoneShelfItem(
            face(role), runCatching { vm.manifestTrainingRate(role.dir) }.getOrNull(), hz, reference.source.id.takeIf { hz != null },
            trouble = if (RoleManager.isStreamQdqRole(role.dir)) null else OLD, blend = role.recipe,
        )
    }

    override fun role(id: String?): PhoneRole? {
        val role = vm.roles.value.firstOrNull { it.modelId == (id ?: vm.currentRoleId.value) } ?: return null
        val now = vm.tuningOf(role.modelId)
        return PhoneRole(face(role), now, vm.bareOf(role.modelId, now), vm.recipeReach(role.modelId), OLD.takeIf { !RoleManager.isStreamQdqRole(role.dir) })
    }

    override fun wearOn(id: String, next: Tuning): String? = vm.wearOn(id, next)
    override fun rename(id: String, name: String): String? = vm.renameQuietly(id, name)
    override fun dress(id: String, picture: ByteArray): String? = vm.makeover.wear(id, picture)
    override fun undress(id: String): Boolean? = vm.makeover.bare(id)

    override fun install(ask: PhoneImport, cancel: AtomicBoolean, step: (OpPhase, String, Int) -> Unit): PhoneInstalled {
        val end = CompletableFuture<Pair<String, ImportTally>>()
        val flag = cancel
        val report = step
        val watch = object : RvcViewModel.ImportWatch {
            override val cancel: AtomicBoolean = flag
            override fun step(fetching: Boolean, text: String, percent: Int) {
                report(if (fetching) OpPhase.DOWNLOADING else OpPhase.CONVERTING, text, percent)
            }

            override fun ended(said: String, tally: ImportTally) {
                end.complete(said to tally)
            }
        }
        // 试变声留着的那台引擎先让出内存，转换一个模型要用不少。
        WarmShelf.trial.drop()
        // 占没占着、占上，要在主线程上一口气做完，不然用户正好也点了导入。
        runBlocking(Dispatchers.Main) { vm.importForAi(ask, watch) }?.let { throw McpNo(McpNo.BUSY, it) }
        val (said, tally) = end.get()
        return McpModels.installed(said, tally) { id -> vm.roles.value.firstOrNull { it.modelId == id }?.let { voiceDisplayName(it.name) } }
    }

    override fun blend(ask: PhoneBlend, cancel: AtomicBoolean, step: (OpPhase, String, Int) -> Unit): PhoneInstalled {
        val end = CompletableFuture<Pair<String, ImportTally>>()
        val flag = cancel
        val report = step
        val watch = object : RvcViewModel.ImportWatch {
            override val cancel: AtomicBoolean = flag
            override fun step(fetching: Boolean, text: String, percent: Int) = report(OpPhase.BLENDING, text, percent)
            override fun ended(said: String, tally: ImportTally) { end.complete(said to tally) }
        }
        var blended: BlendMade? = null
        runBlocking(Dispatchers.Main) { vm.blendVoices(ask.sources, ask.name, ask.includeIndex, watch) { made, _ -> blended = made } }?.let { throw McpNo(McpNo.BUSY, it) }
        val (said, tally) = end.get()
        val made = blended ?: throw McpNo(McpNo.CANNOT, said.removePrefix(BLEND_FAILED))
        return PhoneInstalled(tally.made.map { PhoneInstalled.Role(it.id, made.name) }, made.notes, made)
    }

    override fun baseline(): Map<String, Any?>? = vm.voiceProfile.value?.let {
        linkedMapOf(
            "f0MedianHz" to it.f0P50, "f0P10Hz" to it.f0P10, "f0P90Hz" to it.f0P90, "voicedRatio" to it.voicedRatio, "loudnessDb" to it.loudnessDb,
            "dynamicRangeDb" to it.dynamicRangeDb, "brightnessDb" to it.brightnessDb, "sibilanceDb" to it.sibilanceDb, "measuredAt" to it.createdAt,
        )
    }

    override fun busy(): PhoneBusy? = PhoneBusy.now() ?: PhoneBusy.STARTING.takeIf { vm.turning == true } ?: PhoneBusy.CONVERTING.takeIf { vm.offlineConvert.value.running } ?: PhoneBusy.IMPORTING.takeIf { vm.importing }

    override fun order(id: String, tuning: Tuning, denoise: DenoiseLevel?): PhoneOrder = vm.orderOf(id, tuning, denoise) ?: throw McpNo(McpNo.MISSING, "没有这个音色，先用 wv_catalog 看看装了哪些")

    override fun convert(order: PhoneOrder, clip: File, into: File, cancel: AtomicBoolean, progress: (stage: String, done: Float) -> Unit): PhoneTake = try {
        val made = OfflineAudioConverter.convert(
            context = home, core = vm.core, sourceUri = Uri.fromFile(clip), roleDir = order.dir, roleName = order.name, voice = order.voice, rack = order.rack,
            cancelFlag = cancel, onProgress = { progress(it.stage, it.fraction) }, outDir = into, roleRange = order.range, holder = PreviewSession.AI_HOLDER, warm = WarmShelf.trial,
            denoise = order.denoise,
        )
        PhoneTake(made.outputFile, made.failedBlocks, made.denoiseUsed, made.reused, made.elapsedMs)
    } catch (_: OfflineAudioConverter.Cancelled) {
        throw McpStudio.stopped()
    } catch (no: OfflineAudioConverter.Busy) {
        throw busy()?.refuse() ?: McpNo(McpNo.BUSY, no.message.orEmpty())
    } catch (e: Exception) {
        throw McpNo(McpNo.BROKE, PlainWords.why(e))
    }

    override fun f0OnHand(): Set<F0Core> = F0Choice.onHand(home.filesDir)
    override fun report(): String = ReportScrub.clean(vm.buildTelemetryReportMarkdown())

    override fun gist(): Map<String, Any?> {
        val read = AudioTimelineTelemetry.shared.summary(1)
        fun spread(it: AudioTimelineTelemetry.Percentiles?) = it?.let { p -> linkedMapOf("p50" to p.p50, "p95" to p.p95, "max" to p.max) }
        return linkedMapOf(
            "blocks" to read.totalBlocksRecorded, "spokenBlocks" to read.speechBlocksRecorded, "errorBlocks" to read.errorBlocksRecorded, "lateBlocks" to read.overBudgetBlocksRecorded,
            "blockMs" to read.meta?.blockMs, "tier" to read.meta?.tierName, "f0" to read.meta?.f0Backend,
            "workMs" to spread(read.workMs), "synthMs" to spread(read.synMs), "lagMs" to spread(read.monotonicLagMs),
            "underruns" to read.playback.ringUnderruns,
            "note" to "这些是手机自己记的每块用时，不是从说话到听见的总延迟",
        )
    }

    private companion object {
        const val OLD = "这是旧版本留下的音色，用不了，请用户用 .pth 重新导入"
    }
}
