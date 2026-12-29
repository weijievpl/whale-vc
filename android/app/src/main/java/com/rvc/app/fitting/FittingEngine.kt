/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.fitting

import android.content.Context
import com.rvc.app.EchidnaRack
import com.rvc.app.OfflineRenderPlan
import com.rvc.app.RvcCore
import com.rvc.app.audio.AcousticTuning
import com.rvc.app.audio.RoleRange
import com.rvc.app.nativeengine.F0Choice
import com.rvc.app.nativeengine.GeneratorPurpose
import com.rvc.app.nativeengine.LiveVoiceParams
import com.rvc.app.nativeengine.LongHubertWindow
import com.rvc.app.nativeengine.NativeEngineConfig
import com.rvc.app.nativeengine.NativeHotSwapState
import com.rvc.app.nativeengine.NativeRvcEngine
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 一个音色落到引擎上要的东西：模型目录，和它自己的音域。 */
internal class Outfit(val dir: File, val range: RoleRange?, val rack: EchidnaRack.Params)

/**
 * 试衣间自己的一台原生引擎。档位、音高算法、拼接方式和后级机架都跟着设置走，听到的就是开了变声的样子；
 * 走离线口径：不占 NPU，机架句柄是自己的，实时会话的东西一概不碰。
 */
internal class FittingEngine(context: Context, core: RvcCore, outfit: Outfit, params: LiveVoiceParams) : BlockEngine {
    private val prefs = core.prefs
    private val tier = NativeEngineConfig.Tier.fromPref(prefs.getString("tier", "standard"))
    private val made = LinkedBlockingQueue<FloatArray>()
    private val broken = AtomicInteger()
    private var dir = outfit.dir

    /** 工作线程全部退出后归零。 */
    val exited = CountDownLatch(1)

    /** 开机到现在有多少块没算出来、用静音顶上了。 */
    val brokenBlocks: Int get() = broken.get()

    private val config = NativeEngineConfig(
        roleDir = outfit.dir,
        tier = tier,
        f0Kind = F0Choice.engineKind(prefs, context.filesDir),
        pitchShift = params.pitchShift,
        indexRate = params.indexRate,
        protect = params.protect,
        rmsMix = params.rmsMix,
        formantShift = params.formantShift,
        backend = NativeEngineConfig.BackendPreference.ORT,
        splice = when (prefs.getString("splice_mode", "AUTO")) {
            "SOLA" -> NativeEngineConfig.SpliceMode.SOLA
            "FIXED_FADE" -> NativeEngineConfig.SpliceMode.FIXED_FADE
            else -> NativeEngineConfig.SpliceMode.AUTO
        },
        purpose = GeneratorPurpose.OFFLINE,
        roleRange = outfit.range,
    )

    private val postRack = if (prefs.getBoolean(AcousticTuning.KEY_POST_RACK, true)) {
        EchidnaRack.createDetached(FittingPolicy.RATE, outfit.rack.toPostJson(), EchidnaRack.POST_MAX_FRAMES)
    } else null

    private val engine = NativeRvcEngine(
        config = config,
        filesDir = context.filesDir,
        onOutput = { pcm ->
            made.offer(pcm.copyOf())
            pcm.size
        },
        onStatus = { if (it.contains("本块已补静音")) broken.incrementAndGet() },
        appContext = context.applicationContext,
        detachedPostRack = postRack,
        onWorkersExited = {
            postRack?.close()
            exited.countDown()
        },
    )

    override val hop: Int = tier.blockSamples
    override val latency: Int = OfflineRenderPlan.latencySamples(
        NativeRvcEngine.WIN48, NativeRvcEngine.T, NativeRvcEngine.XF_FR + tier.ahead, tier.block, NativeRvcEngine.UPP,
    )
    override val history: Int = if (tier == NativeEngineConfig.Tier.LONG_CONTEXT) LongHubertWindow.SAMPLES else NativeRvcEngine.WIN48

    /** 开模型，要一两秒。 */
    fun start() = engine.start()

    fun stop() = engine.stop(silent = true)

    /** 换上 [outfit] 和 [params]。这台引擎换不了（模型规格不一样、已经停了）返回 false，要关掉重开。 */
    fun wear(outfit: Outfit, params: LiveVoiceParams): Boolean {
        if (!engine.running) return false
        if (outfit.dir == dir) return engine.updateLiveParams(dir, params)
        if (!engine.requestRoleHotSwap(outfit.dir, params, outfit.range) {}) return false
        repeat(SWAP_POLLS) {
            when (val swap = engine.hotSwapState.value) {
                is NativeHotSwapState.Applied -> if (swap.roleId == outfit.dir.name) {
                    dir = outfit.dir
                    return true
                }
                is NativeHotSwapState.Fallback -> return false
                else -> Unit
            }
            if (!engine.running) return false
            Thread.sleep(SWAP_POLL_MS)
        }
        return false
    }

    override fun submit(block: FloatArray): Boolean {
        val dropped = engine.dropped
        engine.submitHop(block, System.nanoTime())
        return engine.running && engine.dropped == dropped
    }

    override fun poll(waitMs: Long): FloatArray? = made.poll(waitMs, TimeUnit.MILLISECONDS)
        ?: if (engine.running) null else throw FittingError(TakeRenderer.REFUSED)

    private companion object {
        const val SWAP_POLL_MS = 10L
        const val SWAP_POLLS = 3_000
    }
}
