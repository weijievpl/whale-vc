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
import kotlin.math.roundToInt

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
    /** 【T-130】尾音收口：降噪之后、机架之前（rvc-capture 唯一调用者）。 */
    val tailGate = com.rvc.app.audio.TailGate()
    /** 【T-130】AI 降噪花掉多少采集时间（rvc-capture 唯一写者）；长期超过一半就让路。 */
    internal val aiDenoiseLoad = LoadFuse()
    /** 【T-142】手机发烫时 AI 降噪先歇着，由轻度顶上。 */
    internal val aiDenoiserRest = DenoiseRest()
    /** 上一块它歇着吗（rvc-capture 独占）。 */
    private var aiDenoiserRested = false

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
    /** 内置的轻度降噪要不要跑。AI 档也留着它：AI 没跑起来时由它顶上。 */
    @Volatile var lightDenoise: Boolean = true
        private set
    /** 采集线程每块写：刚刚这一块用的是哪个降噪。这次变声还没处理过声音时为 null。 */
    @Volatile internal var frontDenoiser: FrontDenoiser? = null
    /** AI 降噪在这次运行里没跑起来（处理失败、或手机跟不上），已换回轻度；用户再点一次才重试，免得每次开始变声都先卡一下。 */
    @Volatile var aiDenoiserGaveUp: Boolean = false
        private set
    // DPDFNet shares the capture's existing exclusive denoiser slot so the untouched
    // capture loop skips RNNoise whenever either stateful model succeeds.
    @Volatile private var dpdfActive: Boolean = false

    /**
     * 按档位备好降噪，返回真正在用的那一档：AI 档没有模型、或打不开时退到轻度。要读模型、建会话，不在实时线程上调用。
     * 开发者的深度降噪实验开着时不动它。
     */
    fun applyDenoise(wanted: DenoiseLevel, model: java.io.File?, retry: Boolean = false): DenoiseLevel = synchronized(configLock) {
        if (dpdfActive) return@synchronized wanted
        if (retry) aiDenoiserGaveUp = false
        lightDenoise = wanted != DenoiseLevel.OFF
        if (wanted == DenoiseLevel.AI && model != null && !aiDenoiserGaveUp) {
            if (runCatching { enableGtcrn(model) }.isSuccess) return@synchronized DenoiseLevel.AI
            aiDenoiserGaveUp = true
        }
        disableGtcrn()
        if (lightDenoise) DenoiseLevel.LIGHT else DenoiseLevel.OFF
    }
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
    /** 采集线程：AI 降噪没处理成、或长期跟不上，先停用。只改标志，不等配置锁；句柄留到下次按档位生效时回收。 */
    fun abandonAiDenoiser() {
        if (!dpdfActive) aiDenoiserGaveUp = true
        gtcrnEnabled = false
    }
    /** 正在用的 AI 降噪，输出比原声晚多少个 48 kHz 样本。 */
    fun aiDenoiserLatency(): Int = if (dpdfActive) com.rvc.app.nativeengine.DpdfDenoiser.LATENCY_SAMPLES else com.rvc.app.nativeengine.GtcrnDenoiser.LATENCY_SAMPLES
    /** 采集线程：这一块 AI 降噪歇着吗。重新上岗那一块先忘掉上次停在里面的声音，用时也从头量。深度降噪实验不归它管。 */
    fun aiDenoiserRests(input: FloatArray, count: Int): Boolean {
        if (dpdfActive) return false
        val rests = aiDenoiserRest.follow(input, count)
        if (aiDenoiserRested && !rests) {
            gtcrnReset.request()
            aiDenoiseLoad.reset()
        }
        aiDenoiserRested = rests
        return rests
    }
    /** T-142：此刻在跑的降噪让声音晚多少毫秒。 */
    fun denoiseDelayMs(): Float = when {
        gtcrnEnabled && !aiDenoiserRest.resting -> aiDenoiserLatency()
        lightDenoise -> RNNoiseDenoiser.LATENCY_SAMPLES
        else -> 0
    } / 48f
    fun flushDpdf(output: FloatArray): Int = if (dpdfActive) dpdfSlot.use { it.flush(output) } ?: 0 else 0
    fun isDpdfActive(): Boolean = dpdfActive
    /** 诊断报告里的一行：此刻真正在跑的降噪、AI 降噪花掉的采集时间、尾音收口。 */
    fun describeDenoise(): String {
        val running = when {
            dpdfActive -> "DPDFNet 实验"
            gtcrnEnabled && aiDenoiserRest.resting -> "AI 歇着（手机发热），轻度顶上"
            gtcrnEnabled -> "AI（处理用时占采集时长 ${(aiDenoiseLoad.share * 100f).roundToInt()}%）"
            aiDenoiserGaveUp -> "AI 没跑起来，已换回轻度"
            lightDenoise -> "轻度"
            else -> "关闭"
        }
        return "$running | 尾音收口=${if (tailGate.enabled) "开" else "关"}"
    }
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
     * 只发请求，VAD / ambient / 两种 AI 降噪 / 尾音收口由各自唯一写者在块边界应用，旧会话迟到也无法同步改写新会话的状态。
     */
    fun requestSessionReset() {
        vad.requestReset()
        ambient.requestReset()
        dpdfReset.request()
        gtcrnReset.request()
        aiDenoiserRest.requestReset()
        tailGate.requestReset()
        playbackLimiter.requestReset()
    }
    fun captureVadInPlace(buffer:FloatArray,length:Int):Boolean=vad.process48kInPlace(buffer,length)
    fun captureRawResidual(raw: FloatArray, rawCount: Int, denoised: FloatArray, denoisedCount: Int, latencySamples: Int) =
        ambient.capturePair(raw, rawCount, denoised, denoisedCount, latencySamples)
    /** T-220：播放线程上，伴奏和音效混进来之前，最后动一次人声的音量。[voiced] = false 时这一块没有人声。 */
    fun interface VoiceGain {
        fun treat(buffer: FloatArray, length: Int, voiced: Boolean)
    }

    /** 上一块有没有变声（rvc-playback 独占）。 */
    private var hadVoice = false
    /** T-215，播放线程：正在放音效或者伴奏。这时不动人声的时间，免得和伴奏错开。 */
    fun accompanied(): Boolean = soundboard.activeCount() > 0 || vinyl?.sounding == true

    /**
     * T-196：[voiced] 是 false 时没有引擎在出声（暂停、换引擎），环境音不许加进来：它是从麦克风来的，对方会听到你这边。
     * 音效和伴奏是用户自己放的，照常送出去。
     */
    fun mixInPlace(buffer: FloatArray, length: Int, lagP50Ms:Long=this.lagP50Ms, voiced: Boolean = true, voiceGain: VoiceGain? = null) {
        this.lagP50Ms=lagP50Ms
        if (voiced) ambient.mixInPlace(buffer, length, lagP50Ms)
        else if (hadVoice) { ambient.restPlayback(); playbackLimiter.forget() }
        hadVoice = voiced
        // T-220：到这里为止都是从麦克风来的声音（变声、环境音、混响尾巴），要压就一起压；后面的音效和伴奏不受影响。
        voiceGain?.treat(buffer, length, voiced)
        soundboard.mixInPlace(buffer, length)
        vinyl?.mixInPlace(buffer, length)
        // 【声学 A1】−3dBFS 以下逐位透明的拐点限幅；开发者开关关闭时保留旧的全程 tanh 作对照。
        if (playbackLimiter.enabled) playbackLimiter.process(buffer, length) else BgmSoftLimiter.limitInPlace(buffer, length)
        // T-205：对照用的旧软削能到 -0.4 dBFS，交出去之前同样收在 -1 dBFS；上面那种本来就不会超。
        if (!playbackLimiter.enabled) com.rvc.app.audio.OutputGuard.capInPlace(buffer, length)
    }
}
