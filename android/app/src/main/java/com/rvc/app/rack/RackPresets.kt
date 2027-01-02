/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import kotlin.math.pow

/**
 * T-205：六套出厂的人声预设（Astra T-204 §1.1）。只管变声后的那一级：麦克风那一头的高通、门限和降噪都用你自己的。
 *
 * @param purpose 给谁用、听起来怎样。
 * @param listenFor 盲听的时候留意哪里。
 */
internal enum class RackPreset(
    val id: String,
    val title: String,
    val purpose: String,
    val listenFor: String,
    /** 0 = 变声后不再加高通。 */
    private val highpassHz: Float,
    private val bands: List<Band>,
    private val deesserHz: Float,
    private val deesserThresholdDb: Float,
    private val deesserMaxCutDb: Float,
    private val compThresholdDb: Float,
    private val compRatio: Float,
    private val compAttackMs: Float,
    private val compReleaseMs: Float,
    private val compMakeupDb: Float,
    private val wetPercent: Float,
    /** 正增益和补偿加在一起最多放大多少倍。 */
    val maxLinearGain: Float = 2f,
) {
    CLEAR(
        "clear", "自然清亮（去闷）", "收掉一点闷，咬字清楚些", "说话不闷，擦音不发白", 0f,
        listOf(Band(120f, 0f, 0.90f), Band(400f, -2.5f, 0.90f), Band(1_000f, 0f, 0.90f), Band(3_000f, 1.5f, 0.90f), Band(8_000f, 2.5f, 0.90f)),
        6_500f, -28f, 10f, -22f, 1.8f, 5f, 100f, 1.0f, 0f, maxLinearGain = 1.8f,
    ),
    NEAR(
        "near", "甜美贴耳", "女声、少御，像凑在耳边说话", "小声的尾字也靠前", 80f,
        listOf(Band(165f, -0.5f, 0.85f), Band(320f, -1.7f, 1.00f), Band(1_150f, 0.5f, 0.90f), Band(3_300f, 1.2f, 0.90f), Band(9_200f, 1.6f, 0.80f)),
        7_200f, -31f, 6f, -23f, 2.0f, 7f, 110f, 1.2f, 2f,
    ),
    RADIO(
        "radio", "电台磁性", "低沉男声，胸腔感更足", "声音厚，但不吞字", 65f,
        listOf(Band(140f, 1.8f, 1.00f), Band(300f, -1.6f, 1.10f), Band(900f, -0.4f, 0.95f), Band(2_600f, 1.4f, 1.00f), Band(7_200f, 0.6f, 0.85f)),
        5_800f, -27f, 5f, -21f, 2.3f, 12f, 145f, 1.4f, 0f,
    ),
    GAME(
        "game", "电竞开麦", "枪声里也听得清报点", "短短一句指令每个字都分得清", 100f,
        listOf(Band(170f, -1.2f, 0.85f), Band(420f, -2.0f, 1.00f), Band(1_200f, 0.6f, 0.95f), Band(3_000f, 2.2f, 1.00f), Band(6_000f, 1.0f, 0.95f)),
        6_300f, -29f, 6f, -20f, 2.6f, 4f, 85f, 1.5f, 0f,
    ),
    LIVE(
        "live", "直播主播", "忽大忽小也稳，长时间听不累", "喷麦的字收得住", 95f,
        listOf(Band(170f, -0.7f, 0.90f), Band(350f, -1.6f, 1.10f), Band(1_050f, 0.3f, 1.00f), Band(2_750f, 1.5f, 0.95f), Band(7_800f, 1.0f, 0.90f)),
        6_000f, -30f, 7f, -24f, 2.8f, 3f, 130f, 2.0f, 0f,
    ),
    HALL(
        "hall", "K歌空间", "带一圈自然的大厅回响", "句尾的回响不盖住下一句", 70f,
        listOf(Band(145f, 0.3f, 0.85f), Band(360f, -1.2f, 1.00f), Band(1_200f, 0f, 0.90f), Band(3_100f, 1.0f, 0.95f), Band(9_800f, 1.6f, 0.85f)),
        7_400f, -27f, 5f, -18f, 1.6f, 18f, 190f, 0.6f, 12f,
    ),
    ;

    /** 把 [live] 变声后的那一级换成这一套，并打开机架。 */
    fun on(live: EchidnaRack.Params): EchidnaRack.Params = live.copy(
        masterEnabled = true,
        captureHighpassHz = live.captureHz,
        highpassOn = highpassHz > 0f, highpassHz = if (highpassHz > 0f) highpassHz else EchidnaRack.Params().highpassHz,
        eqOn = true, eqHz = bands.map { it.hz }, eqGains = bands.map { it.gainDb }, eqQ = bands.map { it.q },
        deesserOn = true, deesserHz = deesserHz, deesserThresholdDb = deesserThresholdDb, deesserMaxCutDb = deesserMaxCutDb,
        compOn = true, compThresholdDb = compThresholdDb, compRatio = compRatio,
        compAttackMs = compAttackMs, compReleaseMs = compReleaseMs, compMakeupDb = compMakeupDb,
        reverbOn = wetPercent > 0f, reverbWetPercent = if (wetPercent > 0f) wetPercent else EchidnaRack.Params().reverbWetPercent,
        pro = null,
    )

    /** 现在变声后的那一级是不是正好就是这一套；麦克风那一头不看。 */
    fun matches(live: EchidnaRack.Params): Boolean = live.masterEnabled && heard(on(live)) == heard(live)

    companion object {
        fun byId(id: String?): RackPreset? = entries.firstOrNull { it.id == id }

        /** 现在用的是哪一套；在它上面换了一档空气感也还算它。 */
        fun matching(live: EchidnaRack.Params): RackPreset? = entries.firstOrNull { it.matches(live) }
            ?: AirTouch.of(live)?.let { air -> entries.firstOrNull { heard(air.on(it.on(live))) == heard(live) } }
    }
}

/** 关着的那几样写着什么数都听不出来，不拿来比。v0.9.10 打开的「去闷」也认得出是同一套。 */
internal fun heard(p: EchidnaRack.Params): EchidnaRack.Params {
    val plain = EchidnaRack.Params()
    val apart = p.split()
    val room = p.reverbOn && p.reverbWetPercent > 0f
    return apart.copy(
        highpassHz = if (apart.highpassOn) apart.highpassHz else plain.highpassHz,
        reverbOn = room, reverbWetPercent = if (room) p.reverbWetPercent else plain.reverbWetPercent,
    )
}

/**
 * 均衡加补偿一共推高多少；超过 6 dB 的部分，后级在滤波之前就先让掉，你调的数不改。
 * 五段是把正增益加起来；十段常常叠在一处，也会一抬一压抵消，看真正抬得最高的地方。两种算法都和 C++ 那边一样。
 */
internal object RackHeadroom {
    const val FREE_DB = 6f

    fun boostDb(p: EchidnaRack.Params): Float =
        (if (!p.eqOn) 0f else p.proBands?.let(::highestBoostDb) ?: p.eqGains.sumOf { it.coerceAtLeast(0f).toDouble() }.toFloat()) +
            (if (p.compOn) p.compMakeupDb.coerceAtLeast(0f) else 0f)

    /** 已经自动让掉多少 dB；0 = 不用让。 */
    fun reservedDb(p: EchidnaRack.Params): Float = (boostDb(p) - FREE_DB).coerceAtLeast(0f)

    fun linear(p: EchidnaRack.Params): Float = 10f.pow(boostDb(p) / 20f)
}
