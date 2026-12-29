/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.fitting

import android.content.Context
import com.rvc.app.BuiltinPreviewPlayer
import com.rvc.app.DenoiseLevel
import com.rvc.app.EchidnaRack
import com.rvc.app.OfflineLeaseRelease
import com.rvc.app.PreviewSession
import com.rvc.app.ReplayPlayer
import com.rvc.app.RvcCore
import com.rvc.app.SamplePlayer
import com.rvc.app.TakeDenoiser
import com.rvc.app.VoiceCalibrationCapture
import com.rvc.app.audio.AcousticTuning
import com.rvc.app.audio.TailGate
import com.rvc.app.nativeengine.LiveVoiceParams
import com.rvc.app.nativeengine.NativeModelStore
import com.rvc.app.nativeengine.VoiceParamDefaults
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.min

/** 真机上的试衣间：麦克风、引擎、喇叭都是自己的一份，和实时变声、离线转换靠同一张会话租约互斥。 */
internal class FittingDevice(
    private val context: Context,
    private val core: RvcCore,
    private val outfitOf: (voice: String) -> Outfit?,
) : FittingStage {
    private var lease: PreviewSession.DiagLease? = null
    private var engine: FittingEngine? = null

    override fun enter(): String? {
        BuiltinPreviewPlayer.stop()
        ReplayPlayer.stop()
        SamplePlayer.stop()
        if (lease != null) return null
        lease = PreviewSession.acquireExclusiveLease(PreviewSession.FITTING_HOLDER)
        if (lease != null) return null
        val holder = PreviewSession.exclusiveHolder() ?: return VOICE_RUNNING
        return PreviewSession.exclusiveNote() ?: "${holder}正在用麦克风和喇叭，等它结束再试"
    }

    override fun leave() {
        val leaving = engine
        engine = null
        leaving?.stop()
        val owner = lease ?: return
        lease = null
        // 引擎真正退出之前不放开互斥，免得实时变声和它挤在一起。
        val release = OfflineLeaseRelease(owner, onStillStopping = { owner.note(LEAVING) })
        if (leaving == null || leaving.exited.await(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)) {
            release.release()
        } else {
            owner.note(LEAVING)
            thread(isDaemon = true, name = "whale-fitting-lease") { release.releaseWhenExited(leaving.exited) }
        }
    }

    override fun warm(voice: String) {
        engineFor(voice, LiveVoiceParams(VoiceParamDefaults.PITCH, VoiceParamDefaults.INDEX_RATE, VoiceParamDefaults.RMS_MIX, VoiceParamDefaults.PROTECT))
    }

    override fun record(onLevel: (Float) -> Unit, done: () -> Boolean): FloatArray =
        VoiceCalibrationCapture.recordUntil(context, FittingPolicy.MAX_SECONDS, core.captureAudioSource(), onLevel, done)

    /** 和实时变声走同一条路：降噪、尾音收口、前级机架。 */
    override fun tidy(raw: FloatArray): Take {
        val level = core.denoiseLevel()
        val model = if (level == DenoiseLevel.AI) NativeModelStore().resolveGtcrn(core.filesDir) else null
        // 关着降噪时返回的就是原来那一份，下面要就地改，先抄一份。
        val clean = TakeDenoiser.clean(level, model, raw).let { if (it === raw) raw.copyOf() else it }
        if (core.tailGateEnabled()) TailGate().process(clean, clean.size)
        val rack = EchidnaRack.fromPreferences(core.prefs)
        val split = core.prefs.getBoolean(AcousticTuning.KEY_POST_RACK, true)
        EchidnaRack.createDetached(FittingPolicy.RATE, if (split) rack.toPreJson() else rack.unsplit().toJson(), RACK_FRAMES)?.use { throughRack(it, clean) }
        return FittingPolicy.trim(raw, clean)
    }

    private fun throughRack(rack: EchidnaRack.Detached, pcm: FloatArray) {
        val piece = FloatArray(RACK_FRAMES)
        var at = 0
        while (at < pcm.size) {
            val n = min(RACK_FRAMES, pcm.size - at)
            pcm.copyInto(piece, 0, at, at + n)
            if (rack.processInPlace(piece, n)) piece.copyInto(pcm, at, 0, n)
            at += n
        }
    }

    override fun pitchOf(take: Take): Float? = FittingPolicy.pitchOf(VoiceCalibrationCapture.to16k(take.clean))

    override fun dress(take: Take, look: Look, into: FloatArray, cancelled: () -> Boolean, onReady: (Int) -> Unit) {
        val worn = engineFor(look.voice, look.params())
        val broken = worn.brokenBlocks
        try {
            TakeRenderer.render(worn, take.clean, into, cancelled, onReady)
        } catch (failed: FittingError) {
            // 里面可能还有没吐完的旧块，接着用会错位。停掉，下次重开一台。
            worn.stop()
            throw failed
        }
        if (worn.brokenBlocks != broken) throw FittingError(PATCHY)
    }

    /** 能接着用就接着用：调参数下一块就生效，换音色走热切换；换不了才关掉重开。 */
    private fun engineFor(voice: String, params: LiveVoiceParams): FittingEngine {
        val outfit = outfitOf(voice) ?: throw FittingError(GONE)
        engine?.let {
            if (it.wear(outfit, params)) return it
            it.stop()
            // 上一台没退干净就不开第二台。它还记在手里，离开时会接着等。
            if (!it.exited.await(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)) throw FittingError(LEAVING)
            engine = null
        }
        return FittingEngine(context, core, outfit, params).also {
            // 先记下再开：开到一半失败，离开时也有人关它。
            engine = it
            it.start()
        }
    }

    override fun play(clip: Clip, cancelled: () -> Boolean, onPosition: (Float) -> Unit) = FittingPlayer.play(clip, cancelled, onPosition)

    companion object {
        const val VOICE_RUNNING = "正在实时变声，先停下来再试"
        const val LEAVING = "上一次试听还在收尾，等一下再试"
        const val GONE = "这个音色已经不在了，换一个试试"
        const val PATCHY = "有一小段没算出来，再点一次试试"
        private const val RACK_FRAMES = 4_096
        private const val EXIT_WAIT_MS = 5_000L
    }
}
