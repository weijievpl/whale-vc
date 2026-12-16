/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import java.util.Locale
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 【声学 C1】个人声纹档案（纯 JVM，可单测）。
 *
 * 只保存统计量：音高 p10 / p50 / p90、浊音占比、说话响度、动态范围、亮度（精调另有齿音度）。
 * **不保存原始录音**：录音只在内存里分析，分析完即丢；档案是一行数字，可随时重置删除。
 *
 * 两种标定：
 * - 5 秒快标：随便说一段话；
 * - 25 秒精调：四段不同语气（平淡 / 开心高昂 / 轻声气音 / 清辅音），动态范围用「高昂 − 轻声」的真实差值，
 *   亮度取平淡段，齿音度取清辅音段。
 */
data class VoiceProfile(
    val mode: Mode,
    val f0P10: Float,
    val f0P50: Float,
    val f0P90: Float,
    val voicedRatio: Float,
    val loudnessDb: Float,
    val dynamicRangeDb: Float,
    val brightnessDb: Float,
    val sibilanceDb: Float?,
    val createdAt: Long,
) {
    enum class Mode(val label: String) { QUICK("快标"), FINE("精调") }

    /** 一行数字（无录音、无可识别信息）。 */
    fun encode(): String = listOf(
        VERSION, mode.name,
        f(f0P10), f(f0P50), f(f0P90), f(voicedRatio), f(loudnessDb), f(dynamicRangeDb), f(brightnessDb),
        sibilanceDb?.let(::f) ?: "-", createdAt.toString(),
    ).joinToString("|")

    fun summary(): String =
        "音高中位 ${f0(f0P50)}Hz（${f0(f0P10)}–${f0(f0P90)}）· 响度 ${f1(loudnessDb)}dB · ${mode.label}"

    companion object {
        const val VERSION = "v1"
        const val PREF_KEY = "voice_profile_v1"

        private fun f(v: Float) = String.format(Locale.US, "%.3f", v)
        private fun f0(v: Float) = String.format(Locale.US, "%.0f", v)
        private fun f1(v: Float) = String.format(Locale.US, "%.1f", v)

        /** 解析失败或数值越界返回 null（损坏的档案当作没有档案）。 */
        fun decode(text: String?): VoiceProfile? {
            val parts = text?.split('|') ?: return null
            if (parts.size != 11 || parts[0] != VERSION) return null
            val mode = runCatching { Mode.valueOf(parts[1]) }.getOrNull() ?: return null
            val n = parts.subList(2, 9).map { it.toFloatOrNull() ?: return null }
            val sib = if (parts[9] == "-") null else parts[9].toFloatOrNull() ?: return null
            val created = parts[10].toLongOrNull() ?: return null
            val profile = VoiceProfile(mode, n[0], n[1], n[2], n[3], n[4], n[5], n[6], sib, created)
            return profile.takeIf { it.isSane() }
        }
    }

    fun isSane(): Boolean =
        f0P10 in 50f..1000f && f0P50 in 50f..1000f && f0P90 in 50f..1000f && f0P10 <= f0P50 && f0P50 <= f0P90 &&
            voicedRatio in 0f..1f && loudnessDb in -120f..0f && dynamicRangeDb in -60f..60f &&
            brightnessDb.isFinite() && (sibilanceDb?.isFinite() ?: true)
}

object VoiceProfileAnalyzer {
    /** 25 秒精调的四段语气（共 25 秒）。 */
    enum class Style(val label: String, val prompt: String, val seconds: Int) {
        FLAT("平常聊天", "大家好，我现在用平时最舒服的音量自然说话，不刻意压低也不抬高。", 6),
        HIGH("开心上扬", "哇真的假的！太棒了吧，哈哈哈这波操作简直绝了！", 6),
        SOFT("轻声气音", "嘘，轻轻说一句悄悄话，你现在能听清楚我的呼吸和语气吗？", 6),
        CONSONANT("清辅音咬字", "四十四只石狮子，悄悄数着树上的松鼠，今天课堂正式开始。", 7),
    }

    const val QUICK_SECONDS = 5
    val FINE_SECONDS: Int get() = Style.entries.sumOf { it.seconds }
    /** 至少 0.3 秒浊音才算听清。 */
    const val MIN_VOICED_FRAMES = 30
    private const val FRAME = 320
    private const val SILENT_DB = -55f

    class Segment(val style: Style?, val pcm16k: FloatArray, val f0Hz: FloatArray)

    fun analyze(segments: List<Segment>, mode: VoiceProfile.Mode, now: Long = System.currentTimeMillis()): VoiceProfile? {
        if (segments.isEmpty()) return null
        val f0Source = segments.filter { it.style != Style.CONSONANT }.ifEmpty { segments }
        val totalFrames = f0Source.sumOf { it.f0Hz.size }
        val voiced = f0Source.flatMap { s -> s.f0Hz.filter { it.isFinite() && it in 50f..1000f } }
        if (voiced.size < MIN_VOICED_FRAMES) return null
        val reference = com.rvc.app.VoiceAutoCalibrator.robustMedian(voiced)
        val folded = voiced.map { com.rvc.app.VoiceAutoCalibrator.foldTowards(it, reference) }.sorted()
        fun pct(p: Float) = folded[((folded.size - 1) * p).toInt()]
        val byStyle = segments.associateBy { it.style }
        val loudnessSource = byStyle[Style.FLAT] ?: segments.first()
        val loudness = activeLevelsDb(loudnessSource.pcm16k)
        val loudnessDb = median(loudness) ?: return null
        val dynamicRange = if (mode == VoiceProfile.Mode.FINE) {
            val high = byStyle[Style.HIGH]?.let { median(activeLevelsDb(it.pcm16k)) }
            val soft = byStyle[Style.SOFT]?.let { median(activeLevelsDb(it.pcm16k)) }
            if (high != null && soft != null) high - soft else spread(loudness)
        } else spread(loudness)
        val bands = com.rvc.app.RoleReferenceProfiler.spectralBands5(loudnessSource.pcm16k)
        val brightness = (bands[3] + bands[4]) / 2f - (bands[1] + bands[2]) / 2f
        val sibilance = byStyle[Style.CONSONANT]?.let { com.rvc.app.RoleReferenceProfiler.spectralBands5(it.pcm16k)[4] }
        return VoiceProfile(
            mode = mode,
            f0P10 = pct(0.10f), f0P50 = pct(0.50f), f0P90 = pct(0.90f),
            voicedRatio = (voiced.size.toFloat() / totalFrames.coerceAtLeast(1)).coerceIn(0f, 1f),
            loudnessDb = loudnessDb,
            dynamicRangeDb = dynamicRange,
            brightnessDb = brightness,
            sibilanceDb = sibilance,
            createdAt = now,
        ).takeIf { it.isSane() }
    }

    /** 20ms 帧的 dBFS 响度，只保留说话帧（高于 [SILENT_DB]）。 */
    fun activeLevelsDb(pcm: FloatArray): List<Float> {
        val out = ArrayList<Float>(pcm.size / FRAME + 1)
        var start = 0
        while (start + FRAME <= pcm.size) {
            var acc = 0.0
            for (i in start until start + FRAME) acc += pcm[i].toDouble() * pcm[i]
            val db = (10.0 * log10((acc / FRAME).coerceAtLeast(1e-12))).toFloat()
            if (db > SILENT_DB) out += db
            start += FRAME
        }
        return out
    }

    private fun median(v: List<Float>): Float? = if (v.isEmpty()) null else v.sorted()[v.size / 2]

    private fun spread(v: List<Float>): Float {
        if (v.size < 2) return 0f
        val s = v.sorted()
        return s[((s.size - 1) * 0.9f).toInt()] - s[((s.size - 1) * 0.1f).toInt()]
    }

    /** RMS（线性），测试与界面用。 */
    fun rms(pcm: FloatArray): Float = if (pcm.isEmpty()) 0f else sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size).toFloat()

}
