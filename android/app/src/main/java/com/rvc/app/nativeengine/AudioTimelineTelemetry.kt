/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Bounded, toggleable per-block audio timeline and playback/capture telemetry (PR-A).
 *
 * Design invariants:
 * - Zero heap allocations on audio threads: fixed-capacity pre-allocated slots, primitive writes only.
 * - Zero file I/O or logcat writes on audio threads; reports are formatted only on explicit export.
 * - Independent lightweight locks for inference blocks, playback quanta, and capture reads so
 *   the three realtime threads never contend with one another.
 * - When [enabled] is false, every record call exits immediately after a single volatile read.
 */
class AudioTimelineTelemetry(
    val capacity: Int = DEFAULT_CAPACITY,
) {
    init {
        require(capacity in 1..MAX_CAPACITY) { "capacity must be in 1..$MAX_CAPACITY, got $capacity" }
    }

    /** Zero-allocation read-only probe for SPSC ring state queried on block completion. */
    interface RingProbe {
        fun inRingMs(): Int
        fun outRingMs(): Int
        /** T-215：这台引擎最近一段写进播放环之前，环里还排着多少毫秒；-1 = 那一段没写进去。 */
        fun outBeforeWriteMs(): Int = UNMEASURED
        /** T-215：写进去之后排着多少毫秒，等于写之前的加上这一段。 */
        fun outAfterWriteMs(): Int = UNMEASURED
        fun outUnderruns(): Long
        fun inOverruns(): Long
        fun inDrops(): Long
    }

    /** 【性能 P5】引擎上报的推理调度摘要（开关状态 + 实际 nice / 绑核），写进报告头。 */
    @Volatile var scheduleSummary: String = ""
        private set

    fun updateScheduleSummary(text: String) {
        scheduleSummary = text
    }

    /** T-130：推理线程此刻实际在哪些核上（生成报告时才去内核读）。 */
    @Volatile private var coreSummary: () -> String = { "" }

    fun updateCoreSummary(provider: () -> String) {
        coreSummary = provider
    }

    /** T-130：这次从点下开始到出声，每一步花了多久。 */
    @Volatile private var startSummary: () -> String = { "" }

    fun updateStartSummary(provider: () -> String) {
        startSummary = provider
    }

    /** 【T-130】此刻真正在跑的降噪：说话中途可以换档，开始时记下的那份会过时。生成报告时才调用。 */
    @Volatile private var denoiseSummary: () -> String = { "" }

    fun updateDenoiseSummary(provider: () -> String) {
        denoiseSummary = provider
    }

    /** T-198：刚刚那一块真正用的降噪，只会有一个（采集线程每块写，生成报告时才读）。 */
    @Volatile private var frontDenoiser: () -> String = { "" }

    fun updateFrontDenoiser(provider: () -> String) {
        frontDenoiser = provider
    }

    /** 【声学 A 批】引擎登记的声学处理摘要（开关 + 累计计数）；生成报告时才调用，不在音频线程上拼字符串。 */
    @Volatile private var acousticSummary: () -> String = { "" }
    /** 【声学 D3】全套开关一行与每分钟修正计数一行（引擎登记，生成报告时才调用）。 */
    @Volatile private var acousticSwitches: () -> String = { "" }
    @Volatile private var acousticRates: () -> String = { "" }

    fun updateAcousticDetail(switches: () -> String, rates: () -> String) {
        acousticSwitches = switches
        acousticRates = rates
    }

    fun updateAcousticSummary(provider: () -> String) {
        acousticSummary = provider
    }

    /** T-107 C1：生成器路由 / 额度摘要（控制侧登记，生成报告时才调用；关遥测不影响回落）。 */
    @Volatile private var routeSummary: () -> String = { "" }

    fun updateRouteSummary(provider: () -> String) {
        routeSummary = provider
    }

    /** T-189：声码器实际走哪条路、为什么（引擎登记，生成报告时才拼）。 */
    @Volatile private var synthSummary: () -> String = { "" }

    fun updateSynthSummary(provider: () -> String) {
        synthSummary = provider
    }

    /** T-142：发烫时省了什么、什么时候还的（引擎登记，生成报告时才拼）。 */
    @Volatile private var thermalSummary: () -> String = { "" }

    fun updateThermalSummary(provider: () -> String) {
        thermalSummary = provider
    }

    /** T-216：线程现在怎么摆、特征槽和近邻缓存用得怎么样（引擎登记，生成报告时才拼）。 */
    @Volatile private var steadySummary: () -> String = { "" }

    fun updateSteadySummary(provider: () -> String) {
        steadySummary = provider
    }

    /** T-187：真模型试跑量出来多少、跟不上时让出了什么（引擎登记，生成报告时才拼）。 */
    @Volatile private var reliefSummary: () -> String = { "" }

    fun updateReliefSummary(provider: () -> String) {
        reliefSummary = provider
    }

    /** T-141：Oboe 输出实况（播放线程登记，生成报告时才拼）；没用 Oboe 时为空。 */
    @Volatile private var outputSummary: () -> String = { "" }

    fun updateOutputSummary(provider: () -> String) {
        outputSummary = provider
    }

    /** T-215：Oboe 从想用到真在用走到了哪一步（变声会话登记，生成报告时才拼）。 */
    @Volatile private var oboePath: () -> String = { "" }

    fun updateOboePath(provider: () -> String) {
        oboePath = provider
    }

    /** T-215：本机 AudioTrack 的有效缓冲和还没播的总量（变声会话登记，生成报告时才拼）。 */
    @Volatile private var trackSummary: () -> String = { "" }

    fun updateTrackSummary(provider: () -> String) {
        trackSummary = provider
    }

    /** T-215：停顿里裁掉了多少积压、现在留多少余量（变声会话登记，生成报告时才拼）。 */
    @Volatile private var backlogSummary: () -> String = { "" }

    fun updateBacklogSummary(provider: () -> String) {
        backlogSummary = provider
    }

    /** T-205：后级机架在哪条线程上、一块要多久（变声会话登记，生成报告时才拼）。 */
    @Volatile private var rackSummary: () -> String = { "" }

    fun updateRackSummary(provider: () -> String) {
        rackSummary = provider
    }

    /** T-198：退到后台时有没有被系统冻住、顶着的静音轨开得怎么样（变声会话登记，生成报告时才拼）。 */
    @Volatile private var keepAliveSummary: () -> String = { "" }

    fun updateKeepAliveSummary(provider: () -> String) {
        keepAliveSummary = provider
    }

    data class SessionMeta(
        val startedAtMs: Long = 0L,
        val deviceModel: String = "",
        val soc: String = "",
        val sdkInt: Int = 0,
        val onlineCoresDesc: String = "",
        val workerCpuIds: String = "",
        val ortFeatAffinity: String = "",
        val ortSynAffinity: String = "",
        val tierName: String = "",
        val blockMs: Int = 0,
        val backend: String = "",
        val f0Backend: String = "",
        val effFeatThreads: Int = 0,
        val effSynThreads: Int = 0,
        val serial: Boolean = false,
        val spliceMode: String = "",
        val captureSource: String = "",
        val captureEncoding: String = "",
        val captureDevice: String = "",
        val playbackDevice: String = "",
        val oboeRequested: Boolean = false,
        val oboeActive: Boolean = false,
        val adpfActive: Boolean = false,
        val aecEnabled: Boolean? = null,
        val nsEnabled: Boolean? = null,
        val agcEnabled: Boolean? = null,
        /** 机架原生引擎是否已加载：为了无缝开关它在会话内常驻（透明直通），不等于“机架在处理音频”。 */
        val rackReady: Boolean = false,
        /** rack_enabled 总开关，由 ViewModel 在非实时线程上同步；null = 本会话尚未同步。 */
        val rackMasterEnabled: Boolean? = null,
        /** 机架里已打开的模块（高通 / 噪声门 / 均衡 / 压缩 / 混响），同样由 ViewModel 同步。 */
        val rackModules: List<String> = emptyList(),
        val vadEnabled: Boolean = false,
        val earbackEnabled: Boolean = true,
        val injectMode: String = "",
        val injectRunning: Boolean = false,
    )

    data class BlockSample(
        val seq: Long,
        val wallOffsetMs: Long,
        val gateCode: Int,
        val decimUs: Int,
        val hubertUs: Int,
        val indexUs: Int,
        val f0Us: Int,
        val featUs: Int,
        val queueWaitUs: Int,
        val synUs: Int,
        val emitUs: Int,
        val workMs: Int,
        val blockBudgetMs: Int,
        val monotonicLagMs: Int,
        val legacyLagMs: Int,
        val clockSkewMs: Int,
        val inFlight: Int,
        val inRingMs: Int,
        val outRingMs: Int,
        val outUnderrunsCum: Long,
        val inOverrunsCum: Long,
        val inDropsCum: Long,
        val engineDropsCum: Long,
        val overBudget: Boolean,
        /** T-215：写进播放环之前、之后各排着多少；[UNMEASURED] = 这一段没写进去，或者没人报。 */
        val outBeforeMs: Int = UNMEASURED,
        val outAfterMs: Int = UNMEASURED,
    )

    private class BlockSlot {
        var seq: Long = 0L
        var wallOffsetMs: Long = 0L
        var gateCode: Int = GATE_ACTIVE
        var decimUs: Int = 0
        var hubertUs: Int = 0
        var indexUs: Int = 0
        var f0Us: Int = 0
        var featUs: Int = 0
        var queueWaitUs: Int = 0
        var synUs: Int = 0
        var emitUs: Int = 0
        var workMs: Int = 0
        var blockBudgetMs: Int = 0
        var monotonicLagMs: Int = 0
        var legacyLagMs: Int = 0
        var clockSkewMs: Int = 0
        var inFlight: Int = 0
        var inRingMs: Int = 0
        var outRingMs: Int = 0
        var outUnderrunsCum: Long = 0L
        var inOverrunsCum: Long = 0L
        var inDropsCum: Long = 0L
        var engineDropsCum: Long = 0L
        var overBudget: Boolean = false
        var outBeforeMs: Int = UNMEASURED
        var outAfterMs: Int = UNMEASURED

        fun snapshot(): BlockSample = BlockSample(
            seq = seq,
            wallOffsetMs = wallOffsetMs,
            gateCode = gateCode,
            decimUs = decimUs,
            hubertUs = hubertUs,
            indexUs = indexUs,
            f0Us = f0Us,
            featUs = featUs,
            queueWaitUs = queueWaitUs,
            synUs = synUs,
            emitUs = emitUs,
            workMs = workMs,
            blockBudgetMs = blockBudgetMs,
            monotonicLagMs = monotonicLagMs,
            legacyLagMs = legacyLagMs,
            clockSkewMs = clockSkewMs,
            inFlight = inFlight,
            inRingMs = inRingMs,
            outRingMs = outRingMs,
            outUnderrunsCum = outUnderrunsCum,
            inOverrunsCum = inOverrunsCum,
            inDropsCum = inDropsCum,
            engineDropsCum = engineDropsCum,
            overBudget = overBudget,
            outBeforeMs = outBeforeMs,
            outAfterMs = outAfterMs,
        )
    }

    data class PlaybackStats(
        val quanta: Long,
        val ringUnderruns: Long,
        val workOver20ms: Long,
        val gapOver35ms: Long,
        val maxWorkUs: Int,
        val maxGapUs: Int,
        val minOutRingMs: Int,
        val maxOutRingMs: Int,
        val audioTrackUnderruns: Int,
        val oboeShortfalls: Long,
        val oboeFallbacks: Long,
        val oboeActiveNow: Boolean,
        val adpfActiveNow: Boolean,
        /** T-215：量到了多少个拍间隔，[gapOver35ms] 的分母。每次开始的第一拍前面没有上一拍，不算。 */
        val gaps: Long = 0L,
        /** T-215：最多连着几个间隔都超过 35 ms。 */
        val gapOver35Run: Int = 0,
        /** T-215：最多连着几拍播放环都没给够。 */
        val underrunRun: Int = 0,
    )

    data class CaptureStats(
        val reads: Long,
        val shortOrZeroReads: Long,
        val silentBlocks: Long,
        val echoTriggered: Boolean,
        val maxDspUs: Int,
    )

    data class Percentiles(
        val p50: Double,
        val p95: Double,
        val p99: Double,
        val max: Double,
    )

    /** T-215：播放环的水位。余量看的是最少的那一头，所以和耗时用的 [Percentiles] 不是同一组数。 */
    data class QueueSpread(
        val blocks: Int,
        val least: Int,
        val p5: Int,
        val p50: Int,
        val p95: Int,
        val most: Int,
    )

    data class Summary(
        val enabled: Boolean,
        val meta: SessionMeta?,
        val totalBlocksRecorded: Long,
        val speechBlocksRecorded: Long,
        val quietBlocksRecorded: Long,
        val errorBlocksRecorded: Long,
        val overBudgetBlocksRecorded: Long,
        val retainedBlocks: Int,
        val retainedSpeechBlocks: Int,
        val workMs: Percentiles?,
        val featMs: Percentiles?,
        val hubertMs: Percentiles?,
        val indexMs: Percentiles?,
        val f0Ms: Percentiles?,
        val synMs: Percentiles?,
        val queueWaitMs: Percentiles?,
        val emitMs: Percentiles?,
        val monotonicLagMs: Percentiles?,
        val legacyLagP50Ms: Long?,
        val clockSkewP50Ms: Long?,
        val playback: PlaybackStats,
        val capture: CaptureStats,
        val recentBlocks: List<BlockSample>,
        /** T-140：[quietBlocksRecorded] 里只剩平稳底噪的那些。 */
        val roomBlocksRecorded: Long = 0L,
        /** T-140：停顿之后第一块从录满到送出用了多久；醒得慢会在这里看出来。 */
        val wakeLagMs: Percentiles? = null,
        val wakeBlocks: Int = 0,
        /** T-215：说话的那些块，写进播放环之前、之后各排着多少毫秒。 */
        val queueBefore: QueueSpread? = null,
        val queueAfter: QueueSpread? = null,
    )

    @Volatile var enabled: Boolean = true

    private val blockLock = Any()

    private val slots = Array(capacity) { BlockSlot() }
    private var writeCursor = 0
    private var retainedCount = 0
    private var totalBlocks = 0L
    private var speechBlocks = 0L
    private var quietBlocks = 0L
    private var roomBlocks = 0L
    private var errorBlocks = 0L
    private var overBudgetBlocks = 0L

    @Volatile private var sessionMeta: SessionMeta? = null
    @Volatile private var sessionStartNano: Long = 0L

    // 复审 #4：播放 / 采集计数改为「单写者 + 序号快照」，实时线程写入不取锁、不分配：
    // - 只有 rvc-playback 写 pb*、只有 rvc-capture 写 cap*；写前后各推进一次序号（奇数 = 写入中）；
    // - 后台 summary() 读序号 → 读字段 → 再读序号，前后一致且为偶数才算有效快照；重试用尽时退回上一份有效快照；
    // - 跨线程重置只投递请求序号，由写者在下一次写入时清零；请求未应用前读端直接报零。
    @Volatile private var pbSeq = 0L
    @Volatile private var pbResetReq = 0L
    @Volatile private var pbResetSeen = 0L
    @Volatile private var pbQuanta = 0L
    @Volatile private var pbRingUnderruns = 0L
    @Volatile private var pbWorkOver20ms = 0L
    @Volatile private var pbGapOver35ms = 0L
    @Volatile private var pbMaxWorkUs = 0
    @Volatile private var pbMaxGapUs = 0
    @Volatile private var pbMinOutRingMs = Int.MAX_VALUE
    @Volatile private var pbMaxOutRingMs = 0
    @Volatile private var pbAudioTrackUnderruns = -1
    @Volatile private var pbOboeShortfalls = 0L
    @Volatile private var pbOboeFallbacks = 0L
    @Volatile private var pbOboeActive = false
    @Volatile private var pbAdpfActive = false
    @Volatile private var pbGaps = 0L
    @Volatile private var pbGapOver35Run = 0
    @Volatile private var pbUnderrunRun = 0
    // 正在连着的这一串，只有播放线程自己看。
    private var pbGapStreak = 0
    private var pbUnderrunStreak = 0

    @Volatile private var capSeq = 0L
    @Volatile private var capResetReq = 0L
    @Volatile private var capResetSeen = 0L
    @Volatile private var capReads = 0L
    @Volatile private var capShortOrZeroReads = 0L
    @Volatile private var capSilentBlocks = 0L
    @Volatile private var capEchoTriggered = false
    @Volatile private var capMaxDspUs = 0

    /** 读端拿到过的最新一份有效快照：[seq] 是当时的写序号，[resets] 是当时已应用的重置序号。 */
    private class Whole<T>(val seq: Long, val resets: Long, val stats: T)

    private val pbWhole = AtomicReference(Whole(0L, 0L, EMPTY_PLAYBACK))
    private val capWhole = AtomicReference(Whole(0L, 0L, EMPTY_CAPTURE))

    /** 记下一份有效快照并返回最新的那份：两个读者同时进来时，晚到的旧快照盖不掉新的。 */
    private fun <T> AtomicReference<Whole<T>>.keepNewest(seq: Long, resets: Long, stats: T): T =
        updateAndGet { held -> if (held.seq > seq) held else Whole(seq, resets, stats) }.stats

    fun beginSession(meta: SessionMeta, startNanoTime: Long = System.nanoTime()) {
        reset()
        sessionMeta = meta
        sessionStartNano = startNanoTime
    }

    /** 变声中途换了档位：报告头跟着改，块长也按新的算。 */
    fun updateSessionTier(tier: NativeEngineConfig.Tier) {
        sessionMeta = sessionMeta?.copy(tierName = tier.name, blockMs = tier.blockMs) ?: return
    }

    fun updateSessionRuntimeFlags(
        oboeActive: Boolean? = null,
        adpfActive: Boolean? = null,
        earbackEnabled: Boolean? = null,
        injectMode: String? = null,
        injectRunning: Boolean? = null,
        playbackDevice: String? = null,
        captureSource: String? = null,
        rackMasterEnabled: Boolean? = null,
        rackModules: List<String>? = null,
    ) {
        val current = sessionMeta ?: return
        sessionMeta = current.copy(
            oboeActive = oboeActive ?: current.oboeActive,
            adpfActive = adpfActive ?: current.adpfActive,
            earbackEnabled = earbackEnabled ?: current.earbackEnabled,
            injectMode = injectMode ?: current.injectMode,
            injectRunning = injectRunning ?: current.injectRunning,
            playbackDevice = playbackDevice ?: current.playbackDevice,
            captureSource = captureSource ?: current.captureSource,
            rackMasterEnabled = rackMasterEnabled ?: current.rackMasterEnabled,
            rackModules = rackModules ?: current.rackModules,
        )
    }

    fun reset() {
        synchronized(blockLock) {
            writeCursor = 0
            retainedCount = 0
            totalBlocks = 0L
            speechBlocks = 0L
            quietBlocks = 0L
            roomBlocks = 0L
            errorBlocks = 0L
            overBudgetBlocks = 0L
        }
        // 不直接改写者的字段：只投递重置请求，写者下一次写入时自己清零。
        pbResetReq = pbResetReq + 1
        capResetReq = capResetReq + 1
    }

    /** 播放写者：应用挂起的重置请求（只在 rvc-playback 上调用）。 */
    private fun applyPlaybackResetIfRequested() {
        val req = pbResetReq
        if (req == pbResetSeen) return
        pbQuanta = 0L
        pbRingUnderruns = 0L
        pbWorkOver20ms = 0L
        pbGapOver35ms = 0L
        pbMaxWorkUs = 0
        pbMaxGapUs = 0
        pbMinOutRingMs = Int.MAX_VALUE
        pbMaxOutRingMs = 0
        pbAudioTrackUnderruns = -1
        pbOboeShortfalls = 0L
        pbOboeFallbacks = 0L
        pbOboeActive = false
        pbAdpfActive = false
        pbGaps = 0L
        pbGapOver35Run = 0
        pbUnderrunRun = 0
        pbGapStreak = 0
        pbUnderrunStreak = 0
        pbResetSeen = req
    }

    /** 采集写者：应用挂起的重置请求（只在 rvc-capture 上调用）。 */
    private fun applyCaptureResetIfRequested() {
        val req = capResetReq
        if (req == capResetSeen) return
        capReads = 0L
        capShortOrZeroReads = 0L
        capSilentBlocks = 0L
        capEchoTriggered = false
        capMaxDspUs = 0
        capResetSeen = req
    }

    /** Record one completed audio block on whale-syn (zero heap allocations). */
    fun recordBlock(
        seq: Long,
        nowNanoTime: Long,
        gateCode: Int,
        decimUs: Int,
        hubertUs: Int,
        indexUs: Int,
        f0Us: Int,
        featUs: Int,
        queueWaitUs: Int,
        synUs: Int,
        emitUs: Int,
        workMs: Int,
        blockBudgetMs: Int,
        monotonicLagMs: Int,
        legacyLagMs: Int,
        clockSkewMs: Int,
        inFlight: Int,
        inRingMs: Int,
        outRingMs: Int,
        outUnderrunsCum: Long,
        inOverrunsCum: Long,
        inDropsCum: Long,
        engineDropsCum: Long,
        overBudget: Boolean,
        outBeforeMs: Int = UNMEASURED,
        outAfterMs: Int = UNMEASURED,
    ) {
        if (!enabled) return
        val startNs = sessionStartNano
        val wallOffsetMs = if (startNs > 0L) ((nowNanoTime - startNs) / 1_000_000L).coerceAtLeast(0L) else 0L
        synchronized(blockLock) {
            val slot = slots[writeCursor]
            slot.seq = seq
            slot.wallOffsetMs = wallOffsetMs
            slot.gateCode = gateCode
            slot.decimUs = decimUs.coerceAtLeast(0)
            slot.hubertUs = hubertUs.coerceAtLeast(0)
            slot.indexUs = indexUs.coerceAtLeast(0)
            slot.f0Us = f0Us.coerceAtLeast(0)
            slot.featUs = featUs.coerceAtLeast(0)
            slot.queueWaitUs = queueWaitUs.coerceAtLeast(0)
            slot.synUs = synUs.coerceAtLeast(0)
            slot.emitUs = emitUs.coerceAtLeast(0)
            slot.workMs = workMs.coerceAtLeast(0)
            slot.blockBudgetMs = blockBudgetMs.coerceAtLeast(0)
            slot.monotonicLagMs = monotonicLagMs
            slot.legacyLagMs = legacyLagMs
            slot.clockSkewMs = clockSkewMs
            slot.inFlight = inFlight.coerceAtLeast(0)
            slot.inRingMs = inRingMs.coerceAtLeast(0)
            slot.outRingMs = outRingMs.coerceAtLeast(0)
            slot.outUnderrunsCum = outUnderrunsCum.coerceAtLeast(0L)
            slot.inOverrunsCum = inOverrunsCum.coerceAtLeast(0L)
            slot.inDropsCum = inDropsCum.coerceAtLeast(0L)
            slot.engineDropsCum = engineDropsCum.coerceAtLeast(0L)
            slot.overBudget = overBudget
            slot.outBeforeMs = outBeforeMs.coerceAtLeast(UNMEASURED)
            slot.outAfterMs = outAfterMs.coerceAtLeast(UNMEASURED)

            writeCursor = (writeCursor + 1) % capacity
            if (retainedCount < capacity) retainedCount++
            totalBlocks++
            when (gateCode) {
                GATE_QUIET -> quietBlocks++
                GATE_ROOM -> {
                    quietBlocks++
                    roomBlocks++
                }
                GATE_ERROR -> errorBlocks++
                else -> {
                    speechBlocks++
                    if (overBudget) overBudgetBlocks++
                }
            }
        }
    }

    /** Record one 20ms playback quantum on rvc-playback (zero heap allocations). */
    fun recordPlaybackQuantum(
        ringUnderran: Boolean,
        workUs: Int,
        gapUs: Int,
        outRingMs: Int,
        audioTrackUnderruns: Int = -1,
        oboeShortfall: Boolean = false,
        oboeFallback: Boolean = false,
        oboeActive: Boolean = false,
        adpfActive: Boolean = false,
    ) {
        if (!enabled) {
            // 关着的时候好好放过几拍也看不见，再打开不能接着数。
            pbGapStreak = 0
            pbUnderrunStreak = 0
            return
        }
        val safeWorkUs = workUs.coerceAtLeast(0)
        val safeGapUs = gapUs.coerceAtLeast(0)
        val safeOutRingMs = outRingMs.coerceAtLeast(0)
        pbSeq = pbSeq + 1
        try {
            applyPlaybackResetIfRequested()
            pbQuanta++
            if (ringUnderran) {
                pbRingUnderruns++
                if (++pbUnderrunStreak > pbUnderrunRun) pbUnderrunRun = pbUnderrunStreak
            } else {
                pbUnderrunStreak = 0
            }
            if (safeWorkUs > 20_000) pbWorkOver20ms++
            if (safeGapUs > 0) pbGaps++
            if (safeGapUs > 35_000) {
                pbGapOver35ms++
                if (++pbGapStreak > pbGapOver35Run) pbGapOver35Run = pbGapStreak
            } else {
                pbGapStreak = 0
            }
            if (safeWorkUs > pbMaxWorkUs) pbMaxWorkUs = safeWorkUs
            if (safeGapUs > pbMaxGapUs) pbMaxGapUs = safeGapUs
            if (safeOutRingMs < pbMinOutRingMs) pbMinOutRingMs = safeOutRingMs
            if (safeOutRingMs > pbMaxOutRingMs) pbMaxOutRingMs = safeOutRingMs
            if (audioTrackUnderruns >= 0) pbAudioTrackUnderruns = audioTrackUnderruns
            if (oboeShortfall) pbOboeShortfalls++
            if (oboeFallback) pbOboeFallbacks++
            pbOboeActive = oboeActive
            pbAdpfActive = adpfActive
        } finally {
            pbSeq = pbSeq + 1
        }
    }

    /** Record one capture read on rvc-capture (zero heap allocations). */
    fun recordCaptureBlock(
        samplesRead: Int,
        expectedSamples: Int,
        silent: Boolean,
        echoTriggered: Boolean,
        dspUs: Int,
    ) {
        if (!enabled) return
        val safeDspUs = dspUs.coerceAtLeast(0)
        capSeq = capSeq + 1
        try {
            applyCaptureResetIfRequested()
            capReads++
            if (samplesRead < expectedSamples) capShortOrZeroReads++
            if (silent) capSilentBlocks++
            if (echoTriggered) capEchoTriggered = true
            if (safeDspUs > capMaxDspUs) capMaxDspUs = safeDspUs
        } finally {
            capSeq = capSeq + 1
        }
    }

    private fun readPlayback(): PlaybackStats {
        repeat(SNAPSHOT_RETRIES) {
            val s1 = pbSeq
            val resets = pbResetSeen
            val stats = if (pbResetReq != resets) EMPTY_PLAYBACK else PlaybackStats(
                quanta = pbQuanta,
                ringUnderruns = pbRingUnderruns,
                workOver20ms = pbWorkOver20ms,
                gapOver35ms = pbGapOver35ms,
                maxWorkUs = pbMaxWorkUs,
                maxGapUs = pbMaxGapUs,
                minOutRingMs = if (pbQuanta == 0L) 0 else pbMinOutRingMs,
                maxOutRingMs = pbMaxOutRingMs,
                audioTrackUnderruns = pbAudioTrackUnderruns,
                oboeShortfalls = pbOboeShortfalls,
                oboeFallbacks = pbOboeFallbacks,
                oboeActiveNow = pbOboeActive,
                adpfActiveNow = pbAdpfActive,
                gaps = pbGaps,
                gapOver35Run = pbGapOver35Run,
                underrunRun = pbUnderrunRun,
            )
            if ((s1 and 1L) == 0L && s1 == pbSeq) return pbWhole.keepNewest(s1, resets, stats)
            Thread.yield()
        }
        // 写者一直没给出空档：宁可旧一点，也不拼出写到一半的计数。重置之前的旧快照不再作数。
        val held = pbWhole.get()
        return if (pbResetReq == held.resets) held.stats else EMPTY_PLAYBACK
    }

    private fun readCapture(): CaptureStats {
        repeat(SNAPSHOT_RETRIES) {
            val s1 = capSeq
            val resets = capResetSeen
            val stats = if (capResetReq != resets) EMPTY_CAPTURE else CaptureStats(
                reads = capReads,
                shortOrZeroReads = capShortOrZeroReads,
                silentBlocks = capSilentBlocks,
                echoTriggered = capEchoTriggered,
                maxDspUs = capMaxDspUs,
            )
            if ((s1 and 1L) == 0L && s1 == capSeq) return capWhole.keepNewest(s1, resets, stats)
            Thread.yield()
        }
        val held = capWhole.get()
        return if (capResetReq == held.resets) held.stats else EMPTY_CAPTURE
    }

    /** Export a consistent snapshot off the audio threads. */
    fun summary(recentLimit: Int = 24): Summary {
        val blocks: List<BlockSample>
        val tot: Long
        val sp: Long
        val qt: Long
        val room: Long
        val err: Long
        val over: Long
        synchronized(blockLock) {
            tot = totalBlocks
            sp = speechBlocks
            qt = quietBlocks
            room = roomBlocks
            err = errorBlocks
            over = overBudgetBlocks
            val n = retainedCount
            val start = if (n < capacity) 0 else writeCursor
            blocks = ArrayList<BlockSample>(n).apply {
                for (i in 0 until n) {
                    add(slots[(start + i) % capacity].snapshot())
                }
            }
        }
        val playback = readPlayback()
        val capture = readCapture()

        val speechSamples = blocks.filter { it.gateCode == GATE_ACTIVE || it.gateCode == GATE_TAIL }
        val waking = blocks.indices.filter { i -> i > 0 && isSkipped(blocks[i - 1].gateCode) && isSpoken(blocks[i].gateCode) }
            .map { blocks[it].monotonicLagMs.toDouble() }
        val limit = recentLimit.coerceAtLeast(0)
        val recent = if (limit == 0 || blocks.isEmpty()) emptyList() else blocks.takeLast(limit)

        return Summary(
            enabled = enabled,
            meta = sessionMeta,
            totalBlocksRecorded = tot,
            speechBlocksRecorded = sp,
            quietBlocksRecorded = qt,
            errorBlocksRecorded = err,
            overBudgetBlocksRecorded = over,
            retainedBlocks = blocks.size,
            retainedSpeechBlocks = speechSamples.size,
            workMs = percentiles(speechSamples.map { it.workMs.toDouble() }),
            featMs = percentiles(speechSamples.map { it.featUs / 1000.0 }),
            hubertMs = percentiles(speechSamples.map { it.hubertUs / 1000.0 }),
            indexMs = percentiles(speechSamples.map { it.indexUs / 1000.0 }),
            f0Ms = percentiles(speechSamples.map { it.f0Us / 1000.0 }),
            synMs = percentiles(speechSamples.map { it.synUs / 1000.0 }),
            queueWaitMs = percentiles(speechSamples.map { it.queueWaitUs / 1000.0 }),
            emitMs = percentiles(speechSamples.map { it.emitUs / 1000.0 }),
            monotonicLagMs = percentiles(speechSamples.map { it.monotonicLagMs.toDouble() }),
            legacyLagP50Ms = percentiles(speechSamples.map { it.legacyLagMs.toDouble() })?.p50?.toLong(),
            clockSkewP50Ms = percentiles(speechSamples.map { it.clockSkewMs.toDouble() })?.p50?.toLong(),
            playback = playback,
            capture = capture,
            recentBlocks = recent,
            roomBlocksRecorded = room,
            wakeLagMs = percentiles(waking),
            wakeBlocks = waking.size,
            queueBefore = spread(speechSamples.map { it.outBeforeMs }),
            queueAfter = spread(speechSamples.map { it.outAfterMs }),
        )
    }

    fun compactStatusLine(): String {
        val s = summary(recentLimit = 0)
        if (!s.enabled) return "音频遥测：已关闭"
        if (s.totalBlocksRecorded == 0L && s.playback.quanta == 0L) return "音频遥测：未测（尚无采样）"
        val work = s.workMs?.let { fmt1(it.p50) + "/" + fmt1(it.p95) + "ms" } ?: "未测"
        return "块=${s.speechBlocksRecorded}声/${s.quietBlocksRecorded}静 超预算=${s.overBudgetBlocksRecorded} " +
            "work p50/p95=$work 播放欠载=${s.playback.ringUnderruns}"
    }

    /** T-140：停顿里少跑了多少推理。省下的时间按推理块的中位用时估算，不是实测功耗。 */
    private fun savedLine(s: Summary): String {
        val total = s.speechBlocksRecorded + s.quietBlocksRecorded
        if (total == 0L) return "未测"
        val sb = StringBuilder(160)
        sb.append("跳过 ").append(s.quietBlocksRecorded).append('/').append(total)
            .append(" 块（").append(fmt1(s.quietBlocksRecorded * 100.0 / total)).append("%），其中只剩平稳底噪的 ").append(s.roomBlocksRecorded).append(" 块")
        val work = s.workMs
        if (work != null) sb.append(" | 按每块 ").append(fmt1(work.p50)).append("ms 估算少算 ").append(fmt1(s.quietBlocksRecorded * work.p50 / 1000)).append(" 秒")
        val wake = s.wakeLagMs
        if (wake != null) {
            sb.append(" | 停顿后第一块 lag p50/p95=").append(fmt1(wake.p50)).append('/').append(fmt1(wake.p95)).append("ms（").append(s.wakeBlocks).append(" 次")
            val all = s.monotonicLagMs
            if (all != null) sb.append("，全部语音块 ").append(fmt1(all.p50)).append('/').append(fmt1(all.p95)).append("ms")
            sb.append('）')
        }
        return sb.toString()
    }

    fun formatMarkdownReport(recentLimit: Int = 24): String {
        val s = summary(recentLimit)
        val sb = StringBuilder(4096)
        sb.append("# WhaleVC PR-A 音频时间线遥测报告\n\n")
        sb.append("- 遥测开关: ").append(if (s.enabled) "ON" else "OFF").append('\n')
        val meta = s.meta
        if (meta == null) {
            sb.append("- 会话状态: 未启动过原生音频会话（未测）\n")
        } else {
            sb.append("- 设备: ").append(meta.deviceModel.ifBlank { "未知" })
                .append(" | SoC=").append(meta.soc.ifBlank { "未知" })
                .append(" | Android API=").append(meta.sdkInt).append('\n')
            sb.append("- CPU 拓扑: ").append(meta.onlineCoresDesc.ifBlank { "未知" }).append('\n')
            // 【性能 P5–P7】推理调度开关与实际生效的优先级 / 绑核，真机 A/B 核对用。
            sb.append("- 推理调度: ").append(scheduleSummary.ifBlank { "未上报" }).append('\n')
            val steady = runCatching { steadySummary() }.getOrDefault("")
            if (steady.isNotBlank()) sb.append("- 边用边选: ").append(steady).append('\n')
            sb.append("- 实际核心（读自内核）: ").append(runCatching { coreSummary() }.getOrDefault("").ifBlank { "未上报" }).append('\n')
            sb.append("- 启动分段（用时@开始时刻）: ").append(runCatching { startSummary() }.getOrDefault("").ifBlank { "未上报" }).append('\n')
            // 【声学 A1】播放端限幅开关与压缩统计。
            sb.append("- 播放限幅: ").append(com.rvc.app.audio.PlaybackLimiterStats.summary()).append('\n')
            sb.append("- 声学处理: ").append(runCatching { acousticSummary() }.getOrDefault("").ifBlank { "未上报" }).append('\n')
            sb.append("- 生成器路由: ").append(runCatching { routeSummary() }.getOrDefault("").ifBlank { "未测" }).append('\n')
            sb.append("- 声码器: ").append(runCatching { synthSummary() }.getOrDefault("").ifBlank { "未上报" }).append('\n')
            sb.append("- 声学开关: ").append(runCatching { acousticSwitches() }.getOrDefault("").ifBlank { "未上报" }).append('\n')
            sb.append("- 声学修正（每分钟）: ").append(runCatching { acousticRates() }.getOrDefault("").ifBlank { "未上报" }).append('\n')
            sb.append("- 绑核与 ORT 亲和性: workerCpuIds=").append(meta.workerCpuIds.ifBlank { "[]" })
                .append(" | featAffinity=").append(meta.ortFeatAffinity.ifBlank { "none" })
                .append(" | synAffinity=").append(meta.ortSynAffinity.ifBlank { "none" }).append('\n')
            sb.append("- 引擎配置: tier=").append(meta.tierName)
                .append(" (budget=").append(meta.blockMs).append("ms)")
                .append(" | backend=").append(meta.backend)
                .append(" | f0=").append(meta.f0Backend)
                .append(" | threads=").append(meta.effFeatThreads).append('/').append(meta.effSynThreads)
                .append(" | serial=").append(meta.serial)
                .append(" | splice=").append(meta.spliceMode).append('\n')
            sb.append("- 采集/播放路由: src=").append(meta.captureSource)
                .append(" enc=").append(meta.captureEncoding)
                .append(" rec=").append(meta.captureDevice.ifBlank { "unknown" })
                .append(" out=").append(meta.playbackDevice.ifBlank { "unknown" }).append('\n')
            sb.append("- 输出与加速: oboeReq=").append(meta.oboeRequested)
                .append(" oboeActive=").append(s.playback.oboeActiveNow || meta.oboeActive)
                .append(" adpf=").append(s.playback.adpfActiveNow || meta.adpfActive)
                .append(" earback=").append(meta.earbackEnabled)
                .append(" inject=").append(meta.injectMode)
                .append("(running=").append(meta.injectRunning).append(")\n")
            val path = runCatching { oboePath() }.getOrDefault("")
            if (path.isNotBlank()) sb.append("- Oboe 四步: ").append(path).append('\n')
            val local = runCatching { trackSummary() }.getOrDefault("")
            if (local.isNotBlank()) sb.append("- AudioTrack 缓冲: ").append(local).append('\n')
            val backlog = runCatching { backlogSummary() }.getOrDefault("")
            if (backlog.isNotBlank()) sb.append("- 播放环追赶: ").append(backlog).append('\n')
            val output = runCatching { outputSummary() }.getOrDefault("")
            if (output.isNotBlank()) sb.append("- Oboe 输出: ").append(output).append('\n')
            val keepAlive = runCatching { keepAliveSummary() }.getOrDefault("")
            if (keepAlive.isNotBlank()) sb.append("- 后台保活: ").append(keepAlive).append('\n')
            sb.append("- 前端 DSP: AEC=").append(meta.aecEnabled)
                .append(" NS=").append(meta.nsEnabled)
                .append(" AGC=").append(meta.agcEnabled)
                .append(" 降噪=").append(runCatching { frontDenoiser() }.getOrDefault("").ifBlank { "未上报" })
                .append(' ').append(RackTelemetryLabel.format(meta.rackReady, meta.rackMasterEnabled, meta.rackModules))
                .append(" VAD=").append(meta.vadEnabled).append('\n')
            val polish = runCatching { rackSummary() }.getOrDefault("")
            if (polish.isNotBlank()) sb.append("- 后级机架: ").append(polish).append('\n')
            sb.append("- 降噪实况: ").append(runCatching { denoiseSummary() }.getOrDefault("").ifBlank { "未上报" }).append('\n')
            val heat = runCatching { thermalSummary() }.getOrDefault("")
            if (heat.isNotBlank()) sb.append("- 发热与降载: ").append(heat).append('\n')
            val relief = runCatching { reliefSummary() }.getOrDefault("")
            if (relief.isNotBlank()) sb.append("- 跟不跟得上: ").append(relief).append('\n')
        }

        sb.append("\n## 1. 音频推理块统计\n")
        if (s.totalBlocksRecorded == 0L) {
            sb.append("- 状态: 未测（当前无音频块采样）\n")
        } else {
            val overPct = if (s.speechBlocksRecorded > 0L) {
                s.overBudgetBlocksRecorded * 100.0 / s.speechBlocksRecorded
            } else 0.0
            sb.append("- 总块数: ").append(s.totalBlocksRecorded)
                .append("（语音=").append(s.speechBlocksRecorded)
                .append(", 静音门控=").append(s.quietBlocksRecorded)
                .append(", 异常=").append(s.errorBlocksRecorded)
                .append(", 环内保留=").append(s.retainedBlocks).append('/').append(capacity).append("）\n")
            sb.append("- 停顿省算: ").append(savedLine(s)).append('\n')
            sb.append("- 超预算块: ").append(s.overBudgetBlocksRecorded)
                .append('/').append(s.speechBlocksRecorded)
                .append(" (").append(fmt1(overPct)).append("%)\n")
            if (s.legacyLagP50Ms != null && s.clockSkewP50Ms != null) {
                sb.append("- 时钟域核验: legacyLagP50=").append(s.legacyLagP50Ms)
                    .append("ms | bootVsMonoSkewP50=").append(s.clockSkewP50Ms).append("ms\n")
            }
            if (s.retainedSpeechBlocks == 0) {
                sb.append("- 语音推理分段耗时: 未测（全部为静音门控块，请对着麦克风说话后导出）\n")
            } else {
                sb.append("\n| 阶段 | p50 (ms) | p95 (ms) | p99 (ms) | max (ms) |\n")
                sb.append("|---|---:|---:|---:|---:|\n")
                appendMetricRow(sb, "单块吞吐 work", s.workMs)
                appendMetricRow(sb, "单调 lag (submit→emit)", s.monotonicLagMs)
                appendMetricRow(sb, "特征总计 feat", s.featMs)
                appendMetricRow(sb, "HuBERT (+检索)", s.hubertMs)
                appendMetricRow(sb, "FAISS 检索 index", s.indexMs, digits = 2)
                appendMetricRow(sb, "F0 音高提取", s.f0Ms)
                appendMetricRow(sb, "队列等待 queueWait", s.queueWaitMs)
                appendMetricRow(sb, "合成器 syn", s.synMs)
                // 这一段本来就只有零点几到几毫秒，一位小数看不出 T-122 前后的差别。
                appendMetricRow(sb, "拼接推送 emit", s.emitMs, digits = 2)
            }
        }

        sb.append("\n## 2. 播放节拍与采集统计（20ms quantum）\n")
        if (s.playback.quanta == 0L && s.capture.reads == 0L) {
            sb.append("- 状态: 未测\n")
        } else {
            val pb = s.playback
            val cap = s.capture
            sb.append("- 播放拍数: ").append(pb.quanta)
                .append(" | OutputRing 欠载=").append(pb.ringUnderruns).append("（最多连着 ").append(pb.underrunRun).append(" 拍）")
                .append(" | AudioTrack 硬件欠载=").append(if (pb.audioTrackUnderruns >= 0) pb.audioTrackUnderruns else "未测")
                .append(" | Oboe 短写=").append(pb.oboeShortfalls)
                .append(" 回退=").append(pb.oboeFallbacks).append('\n')
            sb.append("- 播放抖动: work>20ms=").append(pb.workOver20ms)
                .append(" | 拍间隔>35ms=").append(pb.gapOver35ms).append('/').append(pb.gaps)
                .append("（").append(if (pb.gaps > 0L) fmt(pb.gapOver35ms * 100.0 / pb.gaps, 2) + "%" else "未测")
                .append("，最多连着 ").append(pb.gapOver35Run).append(" 次）")
                .append(" | maxWork=").append(fmt1(pb.maxWorkUs / 1000.0)).append("ms")
                .append(" | maxGap=").append(fmt1(pb.maxGapUs / 1000.0)).append("ms")
                .append(" | outRing min/max=").append(pb.minOutRingMs).append('/').append(pb.maxOutRingMs).append("ms\n")
            sb.append("- 播放环库存（说话的块）: 写前 Qpre ").append(spreadLine(s.queueBefore))
                .append(" | 写后 Qpost ").append(spreadLine(s.queueAfter)).append('\n')
            sb.append("- 采集统计: reads=").append(cap.reads)
                .append(" | short/zero=").append(cap.shortOrZeroReads)
                .append(" | silentBlocks=").append(cap.silentBlocks)
                .append(" | echoTriggered=").append(cap.echoTriggered)
                .append(" | maxCaptureDsp=").append(fmt1(cap.maxDspUs / 1000.0)).append("ms\n")
        }

        if (s.recentBlocks.isNotEmpty()) {
            sb.append("\n## 3. 最近 ").append(s.recentBlocks.size).append(" 块时间线明细\n")
            sb.append("| #seq | t(ms) | gate | hub | idx | f0 | feat | qWait | syn | emit | work/bud | monoLag | inR | Qpre | Qpost | und | drop |\n")
            sb.append("|---:|---:|---|---:|---:|---:|---:|---:|---:|---:|---|---:|---:|---:|---:|---:|---:|\n")
            for (b in s.recentBlocks) {
                sb.append("| ").append(b.seq)
                    .append(" | ").append(b.wallOffsetMs)
                    .append(" | ").append(gateName(b.gateCode))
                    .append(" | ").append(fmt1(b.hubertUs / 1000.0))
                    .append(" | ").append(fmt1(b.indexUs / 1000.0))
                    .append(" | ").append(fmt1(b.f0Us / 1000.0))
                    .append(" | ").append(fmt1(b.featUs / 1000.0))
                    .append(" | ").append(fmt1(b.queueWaitUs / 1000.0))
                    .append(" | ").append(fmt1(b.synUs / 1000.0))
                    .append(" | ").append(fmt1(b.emitUs / 1000.0))
                    .append(" | ").append(b.workMs).append('/').append(b.blockBudgetMs).append(if (b.overBudget) "!" else "")
                    .append(" | ").append(b.monotonicLagMs)
                    .append(" | ").append(b.inRingMs)
                    .append(" | ").append(cell(b.outBeforeMs))
                    .append(" | ").append(cell(b.outAfterMs))
                    .append(" | ").append(b.outUnderrunsCum)
                    .append(" | ").append(b.inOverrunsCum + b.inDropsCum + b.engineDropsCum)
                    .append(" |\n")
            }
        }
        return sb.toString()
    }

    companion object {
        private const val SNAPSHOT_RETRIES = 1_000
        private val EMPTY_PLAYBACK = PlaybackStats(0L, 0L, 0L, 0L, 0, 0, 0, 0, -1, 0L, 0L, false, false)
        private val EMPTY_CAPTURE = CaptureStats(0L, 0L, 0L, false, 0)

        /** 没量到。不能写成 0：播放环真的空着也是 0。 */
        const val UNMEASURED = -1

        const val DEFAULT_CAPACITY = 256
        const val MAX_CAPACITY = 4096
        const val PREFERENCE_KEY = "pr_a_telemetry_enabled"
        const val DEFAULT_ENABLED = true

        const val GATE_ACTIVE = 0
        const val GATE_TAIL = 1
        const val GATE_QUIET = 2
        const val GATE_ERROR = 3
        /** T-140：只剩平稳底噪，没有推理。 */
        const val GATE_ROOM = 4

        private fun isSkipped(code: Int) = code == GATE_QUIET || code == GATE_ROOM
        private fun isSpoken(code: Int) = code == GATE_ACTIVE || code == GATE_TAIL

        /** Process-local shared instance used by NativeRvcEngine, AppAudioPreview, and Settings export. */
        val shared = AudioTimelineTelemetry()

        fun gateName(code: Int): String = when (code) {
            GATE_ACTIVE -> "ACT"
            GATE_TAIL -> "TAIL"
            GATE_QUIET -> "QUIET"
            GATE_ERROR -> "ERR"
            GATE_ROOM -> "ROOM"
            else -> "?"
        }

        internal fun percentiles(values: List<Double>): Percentiles? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            fun at(p: Double): Double {
                val idx = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)
                return sorted[idx]
            }
            return Percentiles(
                p50 = at(0.50),
                p95 = at(0.95),
                p99 = at(0.99),
                max = sorted.last(),
            )
        }

        /** 没量到的块不算进去；一块都没有就是 null。 */
        internal fun spread(values: List<Int>): QueueSpread? {
            val sorted = values.filter { it != UNMEASURED }.sorted()
            if (sorted.isEmpty()) return null
            fun at(p: Double) = sorted[((sorted.size - 1) * p).toInt()]
            return QueueSpread(sorted.size, sorted.first(), at(0.05), at(0.50), at(0.95), sorted.last())
        }

        private fun cell(ms: Int): String = if (ms == UNMEASURED) "-" else ms.toString()

        private fun spreadLine(q: QueueSpread?): String =
            if (q == null) "未测" else "最少/p5/p50/p95/最多=${q.least}/${q.p5}/${q.p50}/${q.p95}/${q.most}ms（${q.blocks} 块）"

        private fun appendMetricRow(sb: StringBuilder, name: String, pct: Percentiles?, digits: Int = 1) {
            if (pct == null) return
            sb.append("| ").append(name)
            for (value in doubleArrayOf(pct.p50, pct.p95, pct.p99, pct.max)) sb.append(" | ").append(fmt(value, digits))
            sb.append(" |\n")
        }

        private fun fmt1(value: Double): String = fmt(value, 1)

        private fun fmt(value: Double, digits: Int): String = String.format(Locale.US, "%.${digits}f", value)
    }
}
