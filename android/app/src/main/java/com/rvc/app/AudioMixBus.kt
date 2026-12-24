/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import com.rvc.app.nativeengine.AmbientResidualSync
import com.rvc.app.nativeengine.SileroVadGate
import com.rvc.app.soundboard.BgmSoftLimiter
import com.rvc.app.soundboard.SoundboardMixer
import com.rvc.app.vinyl.LocalTrackStreamer

/**
 * Shared sole-writer bus; only rvc-playback calls mixInPlace before output.
 *
 * PR-D3C 实时线程锁隔离：
 * - GTCRN / DPDFNet / Silero VAD 的 ORT 句柄都放进 [QuiescentSlot]：采集线程无锁借用，
 *   配置线程在 [configLock] 下构造新模型（可能耗时数秒）并原子替换，旧句柄在最后一个借用者归还后
 *   由后台线程关闭 —— 采集线程不再与模型加载争同一把 `@Synchronized` 锁，IO 线程也不会 close 正在推理的句柄。
 * - DPDF / VAD / ambient 的状态重置都改为“请求”，由各自唯一写者在块边界应用。
 */
object AudioMixBus {
    val soundboard = SoundboardMixer()
    val vad = SileroVadGate()
    val ambient = AmbientResidualSync()
    /** 【声学 A1】播放端拐点限幅（rvc-playback 唯一调用者）；开关关闭时回到旧的全程 tanh 软削。 */
    val playbackLimiter = com.rvc.app.audio.PlaybackKneeLimiter()

    /** 只串行化“配置写者”（enable/load/disable），实时采集线程永远不拿这把锁。 */
    private val configLock = Any()
    /** 回收被换下的 ORT 句柄：放到后台线程关闭，不占用归还它的实时线程。 */
    private val deferredCloser = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "audio-model-closer").apply { isDaemon = true }
    }
    private fun closeLater(c: AutoCloseable) {
        runCatching { deferredCloser.execute { runCatching { c.close() } } }.onFailure { runCatching { c.close() } }
    }
    private val gtcrnSlot = QuiescentSlot<com.rvc.app.nativeengine.GtcrnDenoiser> { closeLater(it) }
    private val dpdfSlot = QuiescentSlot<com.rvc.app.nativeengine.DpdfDenoiser> { closeLater(it) }
    private val vadSlot = QuiescentSlot<com.rvc.app.nativeengine.SileroVadOrtAdapter> { closeLater(it) }
    private val dpdfReset = ResetRequest()
    private val gtcrnReset = ResetRequest()

    init {
        // VAD 只安装一次“借用槽位”的谓词；换模型 = 替换槽内句柄，不再从 IO 线程调用 installPredictor()/reset()。
        vad.installPredictor(SileroVadGate.Predictor { input, state, rate ->
            vadSlot.use { it.probability(input, state, rate) } ?: Float.NaN
        })
    }
    @Volatile var vinyl: LocalTrackStreamer? = null
    /** 当前伴奏的文件名；还没选过则为 null。 */
    @Volatile var vinylTitle: String? = null
    @Synchronized fun ensureVinyl(appContext: Context): LocalTrackStreamer {
        vinyl?.let { return it }
        return LocalTrackStreamer(appContext.applicationContext).also { vinyl = it }
    }
    @Volatile var lagP50Ms: Long = 0L
    @Volatile var gtcrnEnabled: Boolean = false
    // DPDFNet shares the capture's existing exclusive denoiser slot so the untouched
    // capture loop skips RNNoise whenever either stateful model succeeds.
    @Volatile private var dpdfActive: Boolean = false

    fun enableGtcrn(model: java.io.File) = synchronized(configLock) {
        require(com.rvc.app.nativeengine.GtcrnAssets.isVerified(model)) { "GTCRN 模型未通过 SHA-256 验签" }
        // 出过错的那一份不能接着用；还好着的留用，只是忘掉上次停在里面的声音。
        if (gtcrnSlot.use { !it.failed } != true) gtcrnSlot.install(com.rvc.app.nativeengine.GtcrnDenoiser(model))
        gtcrnReset.request()
        dpdfActive = false
        dpdfSlot.clear()
        gtcrnEnabled = true
    }
    fun loadGtcrn(model: java.io.File) = synchronized(configLock) {
        require(com.rvc.app.nativeengine.GtcrnAssets.isVerified(model)) { "GTCRN 模型未通过 SHA-256 验签" }
        gtcrnSlot.install(com.rvc.app.nativeengine.GtcrnDenoiser(model))
        Unit
    }
    fun enableDpdf(model: java.io.File) = synchronized(configLock) {
        require(com.rvc.app.nativeengine.DpdfAssets.isVerified(model)) { "DPDFNet 模型未通过 SHA-256 验签" }
        if (!dpdfSlot.isPresent()) dpdfSlot.install(com.rvc.app.nativeengine.DpdfDenoiser(model))
        dpdfReset.request()
        dpdfActive = true
        gtcrnSlot.clear()
        gtcrnEnabled = true
    }
    fun loadDpdf(model: java.io.File) = synchronized(configLock) {
        require(com.rvc.app.nativeengine.DpdfAssets.isVerified(model)) { "DPDFNet 模型未通过 SHA-256 验签" }
        dpdfSlot.install(com.rvc.app.nativeengine.DpdfDenoiser(model))
        Unit
    }
    /** 采集线程（唯一调用者）：无锁借用当前降噪句柄；DPDF 的重置请求在这里于块边界应用。 */
    fun processGtcrn(input: FloatArray, output: FloatArray, count: Int): Boolean {
        if (!gtcrnEnabled) return false
        return if (dpdfActive) {
            dpdfSlot.use { d ->
                if (dpdfReset.consume()) d.reset()
                d.process48k(input, output, count)
            } == true
        } else {
            gtcrnSlot.use { g ->
                if (gtcrnReset.consume()) g.reset()
                g.process48k(input, output, count)
            } == true
        }
    }
    /** 采集线程：这一块 AI 降噪没处理成，先停用。只改标志，不等配置锁；出错的句柄留到下次启用时换掉。 */
    fun abandonAiDenoiser() { gtcrnEnabled = false }
    /** 正在用的 AI 降噪，输出比原声晚多少个 48 kHz 样本。 */
    fun aiDenoiserLatency(): Int = if (dpdfActive) com.rvc.app.nativeengine.DpdfDenoiser.LATENCY_SAMPLES else com.rvc.app.nativeengine.GtcrnDenoiser.LATENCY_SAMPLES
    fun flushDpdf(output: FloatArray): Int = if (dpdfActive) dpdfSlot.use { it.flush(output) } ?: 0 else 0
    fun isDpdfActive(): Boolean = dpdfActive
    /** 请求重置 DPDF 流状态：由采集线程在下一块处理前应用（不在调用线程直接改写推理状态）。 */
    fun resetDpdf() { dpdfReset.request() }

    fun disableDpdf() = synchronized(configLock) {
        if (dpdfActive) gtcrnEnabled = false
        dpdfActive = false
        dpdfSlot.clear()
        Unit
    }
    fun disableGtcrn() = synchronized(configLock) {
        gtcrnEnabled = false
        dpdfActive = false
        gtcrnSlot.clear()
        dpdfSlot.clear()
        Unit
    }
    /** 在 IO 线程构造新 VAD 会话（不持有实时线程会碰的任何锁），原子换入；旧会话待借用归零后后台关闭。 */
    fun loadVadModel(file: java.io.File) {
        val adapter = com.rvc.app.nativeengine.SileroVadOrtAdapter(file)
        synchronized(configLock) { vadSlot.install(adapter) }
        vad.requestReset()
    }

    /**
     * PR-D3C：会话边界重置（只由当前 owner 会话调用：AppAudioPreview 认领 / owner 门控释放时）。
     * 只发请求，VAD / ambient / 两种 AI 降噪由各自唯一写者在块边界应用，旧会话迟到也无法同步改写新会话的状态。
     */
    fun requestSessionReset() {
        vad.requestReset()
        ambient.requestReset()
        dpdfReset.request()
        gtcrnReset.request()
        playbackLimiter.requestReset()
    }
    fun captureVadInPlace(buffer:FloatArray,length:Int):Boolean=vad.process48kInPlace(buffer,length)
    fun captureRawResidual(raw: FloatArray, rawCount: Int, denoised: FloatArray, denoisedCount: Int, latencySamples: Int) =
        ambient.capturePair(raw, rawCount, denoised, denoisedCount, latencySamples)
    fun mixInPlace(buffer: FloatArray, length: Int, lagP50Ms:Long=this.lagP50Ms) {
        this.lagP50Ms=lagP50Ms
        ambient.mixInPlace(buffer, length, lagP50Ms)
        soundboard.mixInPlace(buffer, length)
        vinyl?.mixInPlace(buffer, length)
        // 【声学 A1】−3dBFS 以下逐位透明的拐点限幅；开发者开关关闭时保留旧的全程 tanh 作对照。
        if (playbackLimiter.enabled) playbackLimiter.process(buffer, length) else BgmSoftLimiter.limitInPlace(buffer, length)
    }
}
