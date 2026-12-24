/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

/**
 * T-133：一份 .pth 该用哪套转换模板（纯 JVM）。
 *
 * RVC 每秒固定 100 帧，各级放大倍数连乘就是每帧的点数，所以采样率由结构决定，文件自己写的只作参考。
 * 张量形状能查出大多数对不上的模型。查不出的是「倍数不同、卷积核却一样大」：形状全对，转出来却是杂音，在这里拦下。
 */
internal object TemplateFit {
    /** 一套模板的上采样：每级的倍数和卷积核大小。 */
    class Upsampling(val rates: List<Int>, val kernels: List<Int>) {
        /** 第一级音源卷积的核，是后面几级倍数连乘的两倍；v1 的 32k 和 48k 只能靠它区分。 */
        val sourceKernel: Int get() = 2 * rates.drop(1).fold(1, Int::times)
        val sampleRate: Int get() = rates.fold(FRAMES_PER_SECOND, Int::times)
    }

    private const val FRAMES_PER_SECOND = 100

    val templates: Map<String, Upsampling> = mapOf(
        "v1_32k" to Upsampling(listOf(10, 4, 2, 2, 2), listOf(16, 16, 4, 4, 4)),
        "v1_40k" to Upsampling(listOf(10, 10, 2, 2), listOf(16, 16, 4, 4)),
        "v1_48k" to Upsampling(listOf(10, 6, 2, 2, 2), listOf(16, 16, 4, 4, 4)),
        "v2_32k" to Upsampling(listOf(10, 8, 2, 2), listOf(20, 16, 4, 4)),
        "v2_40k" to Upsampling(listOf(10, 10, 2, 2), listOf(16, 16, 4, 4)),
        "v2_48k" to Upsampling(listOf(12, 10, 2, 2), listOf(24, 20, 4, 4)),
    )

    fun base(version: String, sr: Int): String = "${version}_${sr / 1000}k"

    /** 先看上采样层的形状，再看配置里写的倍数；都认不出来返回 null，由调用方用文件自己写的采样率。 */
    fun sampleRate(version: String, shapes: Map<String, LongArray>, upsample: List<Any?>): Int? {
        val kernels = kernelsOf(shapes)
        val source = shapes["dec.noise_convs.0.weight"]?.getOrNull(2)?.toInt()
        val fits = templates.filter { (base, t) ->
            base.startsWith(version) && t.kernels == kernels && (source == null || source == t.sourceKernel)
        }.values
        val rates = ratesOf(upsample)
        return fits.singleOrNull()?.sampleRate
            ?: templates.values.firstOrNull { it.rates == rates }?.sampleRate
    }

    /** 不能套用对应模板的原因；能套用返回 null。版本和采样率由调用方先查。 */
    fun problem(info: PthImport.Info): String? {
        val name = base(info.version, info.sr)
        val expected = templates[name]?.rates ?: return null
        val rates = ratesOf(info.upsample)
        return if (rates.isEmpty() || rates == expected) null else PthImportErrors.otherUpsampling(rates, name, expected)
    }

    /** 配置里的上采样倍数；看着不像倍数（个数或大小离谱）就当没写。 */
    private fun ratesOf(upsample: List<Any?>): List<Int> {
        val rates = upsample.map { (it as? Number)?.toInt() ?: return emptyList() }
        return if (rates.size in 2..8 && rates.all { it in 1..64 }) rates else emptyList()
    }

    private fun kernelsOf(shapes: Map<String, LongArray>): List<Int> {
        val out = ArrayList<Int>()
        while (true) {
            val stage = listOf("dec.ups", "dec.upsamples").flatMap { listOf("$it.${out.size}.weight_v", "$it.${out.size}.weight") }
            out += stage.firstNotNullOfOrNull { shapes[it]?.getOrNull(2) }?.toInt() ?: return out
        }
    }
}
