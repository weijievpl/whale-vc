/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

/**
 * T-130：从 .pth 自带的说明和张量名里认出它的来历（纯 JVM）。
 *
 * RVC、Applio 和各种改版导出的文件长得差不多，声码器、特征、说话人数却可能不同。
 * 认得出的不兼容在转换前就说清是哪一项；说明和张量对不上时以张量为准。
 */
internal object PthTraits {
    const val STANDARD_VOCODER = "HiFi-GAN"
    const val MRF_VOCODER = "MRF HiFi-GAN"
    const val UNKNOWN_VOCODER = "非标准"
    const val SPEAKER_TABLE = "emb_g.weight"
    const val PHONE_EMBEDDING = "enc_p.emb_phone.weight"
    const val PITCH_EMBEDDING = "enc_p.emb_pitch.weight"

    /** 音源里把基频和泛音合成一路的那层，形状是 [1, 基频加泛音的条数]；标准款只有基频一条。 */
    const val SOURCE_MIX = "dec.m_source.l_linear.weight"

    /** 能转换的声码器；MRF 款靠改写模板支持，见 [MrfTemplate]。 */
    val convertible = setOf(STANDARD_VOCODER, MRF_VOCODER)

    private const val RVC_SPEAKER_ROWS = 109

    private val standardNames = setOf("hifigan", "nsfhifigan", "hifigannsf", "nsf", "default")
    private val decoderModules = setOf("conv_pre", "conv_post", "cond", "ups", "resblocks", "noise_convs", "m_source")
    private val blockModules = setOf("convs", "convs1", "convs2")

    /** 和 ContentVec 不是同一套数字的特征：照样转得出来，但说的话听不清，所以导入前就拦下。 */
    private val foreignEmbedders = setOf("spin", "spin-v2", "chinese-hubert-base", "japanese-hubert-base", "korean-hubert-base")

    /** 新版 PyTorch 给权重归一化的两半换了名字，数据是同一份。 */
    fun plainName(name: String): String = name
        .replace(".parametrizations.weight.original0", ".weight_g")
        .replace(".parametrizations.weight.original1", ".weight_v")

    /** 声码器：文件自己说是别的款式就信它；说是能转换的两款之一，或者没说，再看解码器里有哪些模块。 */
    fun vocoder(declared: Any?, tensors: Set<String>): String {
        val said = (declared as? String)?.trim().orEmpty()
        val letters = said.filter(Char::isLetter).lowercase()
        val saysMrf = letters == "mrfhifigan"
        if (said.isNotEmpty() && letters !in standardNames && !saysMrf) return said
        val paths = tensors.filter { it.startsWith("dec.") }.map { it.split('.') }
        val modules = paths.map { it[1] }.toSet()
        return when {
            "mrfs" in modules || (saysMrf && modules.isEmpty()) -> MRF_VOCODER
            "mel_conv" in modules || "upsample_conv_blocks" in modules -> "RefineGAN"
            "conformers" in modules -> "RingFormer"
            "phase_convs" in modules -> "APEX-GAN"
            modules.any { it !in decoderModules } -> UNKNOWN_VOCODER
            paths.any { it[1] == "resblocks" && it.size > 3 && it[3] !in blockModules } -> UNKNOWN_VOCODER
            else -> STANDARD_VOCODER
        }
    }

    fun embedder(declared: Any?): String? = (declared as? String)?.trim()?.takeIf { it.isNotEmpty() }

    fun foreign(embedder: String?): Boolean = embedder != null && embedder.lowercase() in foreignEmbedders

    /** 有没有音高：看有没有音高表；读不到张量时才信文件自己写的（老 RVC 写 0 / 1，Applio 写真 / 假）。 */
    fun f0(declared: Any?, tensors: Set<String>): Int = when {
        PHONE_EMBEDDING in tensors -> if (PITCH_EMBEDDING in tensors) 1 else 0
        declared is Boolean -> if (declared) 1 else 0
        declared is Number -> declared.toInt()
        else -> 1
    }

    /** 只有带音高的模型才有的权重：音高表、音源，和把音源送进每一级的那几层。 */
    fun isPitchPart(name: String): Boolean =
        name == PITCH_EMBEDDING || name.startsWith("dec.m_source.") || name.startsWith("dec.noise_convs.")

    /** 整个模型一处音高都没有。缺一半留一半的不算，那是文件坏了。 */
    fun pitchless(tensors: Set<String>): Boolean = PHONE_EMBEDDING in tensors && tensors.none(::isPitchPart)

    /** 训练了几个人：Applio 写在 speakers_id 里；没写就看说话人表，RVC 不管几个人都是 109 行，看不出来，返回 0。 */
    fun trained(declared: Any?, tableRows: Int): Int {
        val said = (declared as? Number)?.toInt() ?: 0
        return if (said > 0) said else if (tableRows == RVC_SPEAKER_ROWS) 0 else tableRows
    }

    /** 音源有几条：基频加泛音。 */
    fun harmonics(shapes: Map<String, LongArray>): Int =
        shapes[SOURCE_MIX]?.getOrNull(1)?.toInt() ?: throw IllegalArgumentException("模型缺少 $SOURCE_MIX，结构和模板不一致")

    /** v1 / v2 的特征宽度是 256 / 768，漏写或写反时以张量为准；别的版本号原样返回，由准入检查拒绝。 */
    fun version(declared: Any?, phoneShape: LongArray?): String {
        val said = declared as? String
        if (said != null && said != "v1" && said != "v2") return said
        return when (phoneShape?.getOrNull(1)) {
            768L -> "v2"
            256L -> "v1"
            else -> said ?: "v1"
        }
    }

    /** 老 RVC 写「40k」，Applio 直接写 40000；都没有时返回 0。 */
    fun sampleRate(declared: Any?): Int {
        if (declared is Number) return declared.toInt()
        val said = (declared as? String)?.trim()?.lowercase().orEmpty()
        val number = said.removeSuffix("k").toIntOrNull() ?: return 0
        return if (said.endsWith("k")) number * 1000 else number
    }

    /**
     * 把说话人表补成模板要的 [rows] 行。只训练了一个人的模型（Applio 常见）表里只有一行；
     * 模板图固定取第 0 行，补的行照抄它，只为凑齐形状，不影响声音。人数更多时只留前面的。
     */
    fun speakerRows(table: FloatArray, width: Int, rows: Int): FloatArray {
        if (table.size == rows * width) return table
        val out = FloatArray(rows * width)
        for (row in 0 until rows) {
            val from = if ((row + 1) * width <= table.size) row * width else 0
            table.copyInto(out, row * width, from, from + width)
        }
        return out
    }
}
