/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.nativeengine.OnnxPieces
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.math.abs

/**
 * T-189：快速声码器的权重在音色文件夹里怎么放、怎么找（纯 JVM）。
 *
 * 只在音色文件夹里多放一个文件，不登记进 manifest：原来的模型、索引、图片和记录一个字节都不动，
 * 这个文件没有、坏了、或者退回旧版本，音色都照常用原来的 8 位模型。
 */
internal object FastDecoder {
    const val FILE = "fast_decoder.bin"
    /** 没做成时留一句原因，诊断报告里能看到。 */
    const val NOTE = "fast_decoder.txt"
    const val OLD_VOICE = "这个音色没有快速声码器的权重，用原来的 .pth 重新导入一次就能用上"

    const val NO_HALF = "这颗芯片没有半精度指令"

    class Found(val pack: DecoderPack.Opened?, val reason: String?)

    private val intact = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 音色文件夹里能用的权重；第一次要读完整个文件核对内容，只在后台线程调用。 */
    fun find(roleDir: File): Found {
        val file = File(roleDir, FILE)
        if (!file.isFile) return Found(null, note(roleDir) ?: OLD_VOICE)
        val pack = DecoderPack.open(file) ?: return Found(null, "快速声码器的权重文件认不出来，重新导入原来的 .pth 可以修好")
        val stamp = "${file.length()}@${file.lastModified()}"
        if (intact[file.absolutePath] != stamp) {
            if (!DecoderPack.intact(file, pack)) return Found(null, "快速声码器的权重文件坏了，重新导入原来的 .pth 可以修好")
            intact[file.absolutePath] = stamp
        }
        return Found(pack, null)
    }

    private fun note(roleDir: File): String? = File(roleDir, NOTE).takeIf { it.isFile && it.length() < 4096 }?.let { runCatching { it.readText().trim() }.getOrNull() }?.ifEmpty { null }

    /**
     * 又导入了一次已经装过的音色：新做的模型丢掉，快速声码器的权重留给装好的那份，别的文件一个都不动。
     * 装好的那份已经有能用的就不重写。[voice] 是装好的模型里认音色的摘要，对不上就不放；两份模型已经逐字节比过的不用给。
     * 返回 null = 这次根本没做这个文件，没什么可说的。
     */
    fun adopt(staged: File, installed: File, voice: String? = null): FastPatch? {
        if (find(installed).pack != null) return FastPatch(FastPatch.Outcome.ALREADY)
        val made = File(staged, FILE)
        val pack = find(staged).let { it.pack ?: return notMade(staged, installed, it.reason) }
        if (voice != null && pack.voice != voice) return FastPatch(FastPatch.Outcome.OTHER_VOICE)
        val target = File(installed, FILE)
        return try {
            Files.move(made.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            intact.remove(target.absolutePath)
            // 放进去以后再读一遍，读得出来才算补上了。
            find(installed).let {
                if (it.pack == null) return FastPatch(FastPatch.Outcome.FAILED, it.reason)
            }
            File(installed, NOTE).delete()
            FastPatch(FastPatch.Outcome.ADDED)
        } catch (e: java.io.IOException) {
            FastPatch(FastPatch.Outcome.FAILED, "文件没能写进手机")
        }
    }

    private fun notMade(staged: File, installed: File, reason: String?): FastPatch? {
        val why = File(staged, NOTE)
        if (!why.isFile && !File(staged, FILE).isFile) return null
        if (why.isFile) runCatching { why.copyTo(File(installed, NOTE), overwrite = true) }
        return FastPatch(FastPatch.Outcome.FAILED, reason)
    }
}

/** T-196：给装好的音色补快速声码器，结果是什么就说什么。 */
data class FastPatch(val outcome: Outcome, val reason: String? = null) {
    enum class Outcome { ADDED, ALREADY, OTHER_VOICE, FAILED }
}

/**
 * T-189：导入 .pth 时顺手做出快速声码器的权重。权重从 .pth 里读出来时就在旁边抄一份，不多读一遍文件。
 * 哪一步做不成都只记下原因，音色照样装好、用原来的 8 位模型。
 */
internal class DecoderImport private constructor(private val dir: File, private var pack: DecoderPack?, private var reason: String?) {
    /** 权重先抄一份，再交给原来的 [sink]。 */
    fun beside(sink: PthImport.WeightSink) = PthImport.WeightSink { name, data, dims ->
        attempt { it.offer(name, data, dims) }
        sink.onWeight(name, data, dims)
    }

    /** 到现在为止没做成的原因，还好好的就是 null。 */
    val problem: String? get() = reason

    /** 已经从 .pth 里认出是哪个音色了没有。 */
    val voice: String? get() = pack?.voiceSoFar

    /**
     * 校准语料上每个激活的范围。半精度最大 65504，32 点变换里最多会把 32 个数加在一起；
     * 再给说话更响、音更高的时候留四倍余量。
     */
    fun measured(low: Map<String, Float>, high: Map<String, Float>) = attempt {
        for ((name, top) in high) {
            if (!name.startsWith("/dec/")) continue
            val peak = maxOf(abs(top), abs(low[name] ?: 0f))
            if (!(peak < PEAK_LIMIT)) throw DecoderPack.Unfit("声音中间的数值太大（${name.removePrefix("/dec/")} 到了 $peak），半精度装不下")
        }
    }

    /** 收尾，[floatTemplate] 是同一个模型的浮点模板，重采样滤波器在里面。返回没做成的原因，做成了是 null。 */
    fun finish(floatTemplate: File): String? {
        attempt { pack ->
            pack.finish(resampler(OnnxPieces(ByteBuffer.wrap(floatTemplate.readBytes()))))
            val made = DecoderPack.open(File(dir, FastDecoder.FILE))
            if (made == null) throw DecoderPack.Unfit("写出来的文件认不出来")
        }
        pack = null
        reason?.let { why -> runCatching { File(dir, FastDecoder.NOTE).writeText(why) } }
        return reason
    }

    private fun attempt(step: (DecoderPack) -> Unit) {
        val current = pack ?: return
        try {
            step(current)
        } catch (e: Exception) {
            reason = e.message ?: e.javaClass.simpleName
            pack = null
            File(dir, FastDecoder.FILE).delete()
        }
    }

    companion object {
        const val PEAK_LIMIT = 65504f / 32 / 4
        private const val RESAMPLER = "rs.weight"

        /** 只认六种标准结构；别的声码器、没有音高的模型一律走原来的路。 */
        fun start(dir: File, vocoder: String, hasPitch: Boolean, shape: DecoderShape?): DecoderImport {
            val why = when {
                vocoder != PthTraits.STANDARD_VOCODER -> "$vocoder 声码器只能用原来的引擎"
                !hasPitch -> "没有音高的模型只能用原来的引擎"
                shape == null -> "不认识的声码器结构，只能用原来的引擎"
                else -> null
            }
            if (why != null || shape == null) return DecoderImport(dir, null, why)
            return try {
                DecoderImport(dir, DecoderPack(shape, File(dir, FastDecoder.FILE)), null)
            } catch (e: java.io.IOException) {
                DecoderImport(dir, null, e.message ?: "写不了文件")
            }
        }

        internal fun resampler(template: OnnxPieces): FloatArray {
            if (RESAMPLER !in template.constants) return FloatArray(0)
            val values = template.values(RESAMPLER).asFloatBuffer()
            return FloatArray(values.remaining()) { values.get() }
        }
    }
}
