package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/LiveRvc.kt 的 runHubert（:2171-2194）与
 *  featOut（:236），与 core/src/main/kotlin/micmask/core/LiveFeatureBuffers.kt 的 packHubertPhone），
 * 改动清单：runHubert 的会话参数由隐式字段改为显式构造参数（类 HubertFeature 持有 env/session/threads，
 *  便于单测与预热复用）；输出维读取（embOf）为 M3 新写（MicMask 的 emb 由 load() 流程赋值，
 *  M3 的引擎在建会话后直接从会话形状读，见下文）；
 * 其余（feat/feat9 输出名选择、检索混合、packHubertPhone 的最近邻 ×2 与尾窗对齐）照搬。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo

/** HuBERT 结果：[phone] 已按流式窗口对齐（可能混了检索）；[raw] 仅在 keepRaw 且用了检索时给出同布局的未检索特征（无声段保护用）。 */
internal class HubertOut(val phone: FloatArray, val indexMs: Long, val raw: FloatArray?) {
    val first get() = phone
}

/**
 * Nearest-neighbour 2x, then the same trailing-window alignment and channel padding as the synth input.
 * [retrieved] 可以只含最后几行：前面的行本来就用不上。
 */
internal fun packHubertPhone(flat: FloatArray, channels: Int, frames: Int, width: Int,
                             retrieved: Array<FloatArray>? = null): FloatArray {
    require(channels > 0 && flat.isNotEmpty() && flat.size % channels == 0)
    val rows = flat.size / channels
    val phone = FloatArray(frames * width)
    val start = maxOf(0, 2 * rows - frames)
    val unretrieved = rows - (retrieved?.size ?: rows)
    require(unretrieved in 0..start / 2)
    for (i in 0 until frames) {
        val row = minOf((start + i) / 2, rows - 1)
        if (retrieved == null) {
            System.arraycopy(flat, row * channels, phone, i * width, minOf(channels, width))
        } else {
            val mixed = retrieved[row - unretrieved]
            System.arraycopy(mixed, 0, phone, i * width, minOf(mixed.size, width))
        }
    }
    return phone
}

/**
 * HuBERT / ContentVec 特征推理（单例会话持有者）。
 * @param threads 建会话时的特征线程数（仅记录，供 perf()/诊断用；不参与推理）。
 */
internal class HubertFeature(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    val threads: Int,
) {
    companion object {
        /**
         * 从会话形状读特征维：生成器会话读 `phone` 输入维，HuBERT 会话读 `feat`/`feat9` 输出维。
         * v2 → 768，v1 → 256（MicMask LiveRvc.kt:179 `emb = 768` 默认值与 :787 的实测赋值同口径）。
         */
        fun embOf(session: OrtSession): Int {
            val phoneInfo = session.inputInfo["phone"]?.info as? TensorInfo
            val phoneDim = phoneInfo?.shape?.getOrNull(2)?.toInt()
            if (phoneDim != null && phoneDim > 0) return phoneDim
            for (name in listOf("feat", "feat9")) {
                val info = session.outputInfo[name]?.info as? TensorInfo
                val dim = info?.shape?.getOrNull(2)?.toInt()
                if (dim != null && dim > 0) return dim
            }
            throw NativeEngineException("无法从会话形状读出特征维（既无 phone 输入也无 feat/feat9 输出）")
        }
    }

    fun runHubert(x: FloatArray, ix: FaissIvfIndex? = null, rate: Float = 0f,
                  dimension: Int = embOf(session), keepRaw: Boolean = false,
                  /** 【声学 A5】每个窗口帧的检索系数（乘在 rate 上）；null = 全部帧同一比例（旧行为）。 */
                  frameIndexFactors: FloatArray? = null): HubertOut {
        val name = session.inputNames.first()
        OnnxTensor.createTensor(env, NativeFeatureInput.fill(x), longArrayOf(1, x.size.toLong())).use { tin ->
            val want = (if (dimension == 256) "feat9" else "feat").takeIf { it in session.outputNames } ?: session.outputNames.first()
            session.run(mapOf(name to tin), setOf(want)).use { res ->
                val o = res.get(0) as OnnxTensor
                val sh = (o.info as TensorInfo).shape
                val t = sh[1].toInt(); val d = sh[2].toInt()
                val flat = o.floatBuffer.takeCopiedFloats()
                require(flat.size.toLong() == t.toLong() * d) { "HuBERT 输出形状异常" }
                var indexMs = 0L
                // T-133：高音质档多听的那半秒只为把后面的行算准，它自己的行不送进生成器，也就不用检索。
                val unused = maxOf(0, t - NativeRvcEngine.T / 2)
                val mixed = if (ix != null && rate > 0.01f) {
                    val rows = Array(t - unused) { i -> flat.copyOfRange((unused + i) * d, (unused + i + 1) * d) }
                    val started = System.nanoTime()
                    val mixedRows = if (frameIndexFactors != null) {
                        val rates = FloatArray(rows.size) { r -> rate * FrameWeights.rowFactor(frameIndexFactors, NativeRvcEngine.T, t, unused + r) }
                        ix.mixPerFrame(rows, rates)
                    } else ix.mix(rows, rate)
                    mixedRows.also { indexMs = (System.nanoTime() - started) / 1_000_000 }
                } else null
                val raw = if (keepRaw && mixed != null) packHubertPhone(flat, d, NativeRvcEngine.T, dimension) else null
                return HubertOut(packHubertPhone(flat, d, NativeRvcEngine.T, dimension, mixed), indexMs, raw)
            }
        }
    }
}
