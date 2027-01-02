/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import com.rvc.app.RackSliderMath

/** 专业参数里的一根滑杆：叫什么、能调到哪、一格多少、读写机架里的哪一项（纯 JVM）。 */
internal class RackKnob(
    val label: String,
    val range: ClosedFloatingPointRange<Float>,
    val step: Float,
    val unit: String,
    val dec: Int,
    val read: (EchidnaRack.Params) -> Float,
    private val write: (EchidnaRack.Params, Float) -> EchidnaRack.Params,
) {
    /** 收进能调的范围、对齐到一格，再写进去。不是数就当没说。 */
    fun set(p: EchidnaRack.Params, wanted: Float): EchidnaRack.Params =
        if (wanted.isFinite()) write(p, EqLimits.round(wanted, step).coerceIn(range)) else p

    fun text(value: Float): String = RackSliderMath.format(value, dec, unit, showPlus = range.start < 0f && range.endInclusive > 0f)
}

internal object RackKnobs {
    private val plain = EchidnaRack.Params()

    // 收麦这一头，所有音色共用。
    val MIC_LOW_CUT = RackKnob("滤到", 20f..EchidnaRack.PRE_HIGHPASS_MAX_HZ, 5f, " Hz", 0, { it.captureHz }) { p, v -> p.split().copy(captureHighpassHz = v) }
    val GATE = RackKnob("门限", -60f..0f, 1f, " dB", 0, { it.gateThresholdDb }) { p, v -> p.copy(gateThresholdDb = v) }

    // 变声以后，跟着音色走。
    val HIGHPASS = RackKnob("切频", 61f..160f, 1f, " Hz", 0, { it.highpassHz }) { p, v -> p.split().copy(highpassHz = v) }
    val SOFTEN_HZ = RackKnob("从哪起", 4_000f..9_500f, 50f, " Hz", 0, { it.deesserHz }) { p, v -> p.copy(deesserHz = v) }
    val SOFTEN_AT = RackKnob("门限", -45f..-15f, 0.5f, " dB", 1, { it.deesserThresholdDb }) { p, v -> p.copy(deesserThresholdDb = v) }
    val SOFTEN_MOST = RackKnob("最多收", 0f..10f, 0.5f, " dB", 1, { it.deesserMaxCutDb }) { p, v -> p.copy(deesserMaxCutDb = v) }
    val SQUEEZE_AT = RackKnob("门限", -40f..-10f, 0.5f, " dB", 1, { it.compThresholdDb }) { p, v -> p.copy(compThresholdDb = v) }
    val SQUEEZE_RATIO = RackKnob("压缩比", 1f..5f, 0.1f, ":1", 1, { it.compRatio }) { p, v -> p.copy(compRatio = v) }
    val SQUEEZE_ATTACK = RackKnob("启动", 1f..40f, 1f, " ms", 0, { it.compAttackMs }) { p, v -> p.copy(compAttackMs = v) }
    val SQUEEZE_RELEASE = RackKnob("释放", 40f..400f, 5f, " ms", 0, { it.compReleaseMs }) { p, v -> p.copy(compReleaseMs = v) }
    val SQUEEZE_LIFT = RackKnob("补偿", 0f..4f, 0.1f, " dB", 1, { it.compMakeupDb }) { p, v -> p.copy(compMakeupDb = v) }
    val ROOM = RackKnob("混响", 0f..20f, 1f, "%", 0, { it.reverbWetPercent }) { p, v -> p.copy(reverbWetPercent = v) }

    /** 第 [band] 段的三样。频率不能越过左右两段，那一条由 [EqLimits] 管。 */
    fun bandHz(band: Int) = RackKnob("频率", EqLimits.HZ[band], 1f, " Hz", 0, { it.eqHz[band] }) { p, v -> EqLimits.set(p, band, hz = v) }
    fun bandGain(band: Int) = RackKnob("增益", -EqLimits.GAIN_DB..EqLimits.GAIN_DB, EqLimits.GAIN_STEP, " dB", 1, { it.eqGains[band] }) { p, v -> EqLimits.set(p, band, gainDb = v) }
    fun bandQ(band: Int) = RackKnob("窄度 Q", EqLimits.Q_MIN..EqLimits.Q_MAX, EqLimits.Q_STEP, "", 2, { it.eqQ[band] }) { p, v -> EqLimits.set(p, band, q = v) }

    // 开关。

    /** 关过的高通再打开，记着的数要是在麦克风那一头的范围里，就从最低一格起。 */
    fun highpass(p: EchidnaRack.Params, on: Boolean): EchidnaRack.Params =
        p.split().let { it.copy(highpassOn = on, highpassHz = if (on) it.highpassHz.coerceIn(HIGHPASS.range) else it.highpassHz) }

    fun micLowCut(p: EchidnaRack.Params, on: Boolean): EchidnaRack.Params =
        p.split().copy(captureHighpassHz = if (on) EchidnaRack.PRE_HIGHPASS_MAX_HZ else 0f)

    // 本组复位：数回到出厂的，开关不动。

    fun plainCut(p: EchidnaRack.Params): EchidnaRack.Params = p.split().copy(highpassHz = plain.highpassHz)

    fun plainTone(p: EchidnaRack.Params): EchidnaRack.Params = p.fiveBands().copy(eqHz = plain.eqHz, eqGains = plain.eqGains, eqQ = plain.eqQ)

    fun plainSoften(p: EchidnaRack.Params): EchidnaRack.Params =
        p.copy(deesserHz = plain.deesserHz, deesserThresholdDb = plain.deesserThresholdDb, deesserMaxCutDb = plain.deesserMaxCutDb)

    fun plainSqueeze(p: EchidnaRack.Params): EchidnaRack.Params = p.withPro { it.copy(kneeDb = ProRack.KNEE_DB) }.copy(
        compThresholdDb = plain.compThresholdDb, compRatio = plain.compRatio, compMakeupDb = plain.compMakeupDb,
        compAttackMs = plain.compAttackMs, compReleaseMs = plain.compReleaseMs,
    )

    fun plainRoom(p: EchidnaRack.Params): EchidnaRack.Params = p.copy(reverbWetPercent = plain.reverbWetPercent)
}

/** 手打的数。全角的、写成逗号的小数点都认；空的、不是数的返回 null。 */
internal fun typedNumber(text: String): Float? {
    val plain = buildString {
        for (c in text.trim()) append(
            when (c) {
                in '０'..'９' -> '0' + (c - '０')
                '．', '。', ',', '，' -> '.'
                '－', '−', '–', '—' -> '-'
                '＋' -> '+'
                else -> c
            },
        )
    }
    return plain.takeIf { NUMBER.matches(it) }?.toFloatOrNull()?.takeIf { it.isFinite() }
}

private val NUMBER = Regex("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)")

/**
 * 页面上拨机架的那只手：只认 [voice] 这一个音色。拖到一半音色换了，手还没抬起来，后面的一概不算，
 * 不会把上一个音色的数写给下一个。
 */
internal class RackHand(private val desk: RackDesk, private val voice: String?) {
    private val mine: Boolean get() = desk.view.value.voice == voice

    fun preview(change: (EchidnaRack.Params) -> EchidnaRack.Params) {
        if (mine) desk.preview(change(desk.rack))
    }

    fun commit() {
        if (mine) desk.commit()
    }

    fun cancel() {
        if (mine) desk.cancel()
    }

    fun edit(change: (EchidnaRack.Params) -> EchidnaRack.Params) {
        if (mine) desk.edit(change)
    }

    fun editUndoable(spot: RackSpot, text: String, change: (EchidnaRack.Params) -> EchidnaRack.Params) {
        if (mine) desk.editUndoable(spot, text, change)
    }

    fun pick(preset: RackPreset) {
        if (mine) desk.pick(preset)
    }

    fun undo() {
        if (mine) desk.undo()
    }
}
