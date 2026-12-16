package com.rvc.app

import android.util.Log
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 说话人音色自动适配（v0.2.8）。
 *
 * 用户需求原话：
 *   「弄一个3分钟纯人声 然后把这个发给AI处理或者算法处理
 *     把这个纯人声模拟到跟那个我们模型相近的吧,算法模拟之类的
 *     就是让更多人适配那个模型而不是手动调」
 *
 * 做法：从用户的 3 分钟纯人声里量出**基频、动态范围、噪声底、谱倾斜**四个量，
 * 再按固定规则映射成 [ModelPreset] 的四个参数。全程纯 numpy 级运算，不改模型。
 *
 * 为什么是这四个量（每个都对应一个参数，没有一个是凑数的）：
 *
 *   基频中位 → key（变调）
 *     如果用户基频落在模型训练分布的常见区间外（偏低男声 / 偏高女声），
 *     必须变调把 f0 拉进模型熟悉的范围，否则模型收到"训练时没见过"的音高，
 *     输出会崩坏。这是"适配模型"最有效的一环。
 *
 *   动态范围（p90-p10，dB） → prot（保护强度）
 *     动态范围极大 = 说话忽大忽小 → 模型容易在轻的地方气声爆，需要更强保护。
 *     动态范围小 = 说话平稳 → 保护可以放松，保留更多细节。
 *
 *   噪声底（静音段 rms） → idx（音色索引强度）
 *     底噪高的录音，ContentVec 特征被噪声污染，强索引会把噪声也映射成音色，
 *     所以降 idx；干净录音可以上调，更像参考音色。
 *
 *   谱倾斜（高频/低频能量比） → rms（包络混合）
 *     声音偏亮（高频多）→ 模型容易出齿音毛刺，让包络多主导一点压住；
 *     声音偏暗 → 放开让模型主导，否则会更糊。
 */
object VoiceProfiler {
    private const val TAG = "VoiceProfiler"

    /**
     * 【v223.3 / P5】模型 f0 中心的**经验默认值**，不是模型元数据。
     * 依据：胡桃这类女声模型的听感中点约 210 Hz；男声模型约 120 Hz。
     * 模型目录的 `config.json` 可用 `"f0_center": <Hz>` 覆盖（见 [resolveF0Center]）。
     */
    const val DEFAULT_F0_CENTER = 210f

    /**
     * 读模型的 f0 中心：优先 `config.json` 的 `f0_center`，否则用经验默认值。
     *
     * 只读文件，不写、不改模型。找不到/解析失败一律回退默认值，
     * 不允许因为配置缺失让调校流程失败。
     */
    fun resolveF0Center(modelDir: java.io.File?): Float {
        val d = modelDir ?: return DEFAULT_F0_CENTER
        val f = java.io.File(d, "config.json")
        if (!f.isFile) return DEFAULT_F0_CENTER
        return try {
            val j = org.json.JSONObject(f.readText())
            val v = j.optDouble("f0_center", Double.NaN)
            if (v.isNaN() || v <= 0.0 || v > 1000.0) DEFAULT_F0_CENTER else v.toFloat()
        } catch (t: Throwable) {
            DEFAULT_F0_CENTER
        }
    }

    data class Analysis(
        /** 基频中位（Hz），无声返回 0。 */
        val f0Median: Float,
        /** 基频 10/90 分位（Hz）。 */
        val f0P10: Float,
        val f0P90: Float,
        /** 有声帧占比 0~1。 */
        val voicedRatio: Float,
        /** 动态范围 dB（有声帧 p90-p10）。 */
        val dynamicRangeDb: Float,
        /** 静音段 rms（底噪）。 */
        val noiseFloor: Float,
        /** 谱倾斜：4k+ 能量 / 1k- 能量，dB。 */
        val spectralTiltDb: Float,
        /** 总时长秒。 */
        val durationSec: Float,
        /** 是否够长可用（>=60s 才出结果）。 */
        val usable: Boolean,
        val note: String,
    )

    /**
     * 分析一段 16k 单声道 float 音频。
     *
     * 全部用固定窗长，不依赖外部库 —— Chaquopy 里只有 numpy。
     */
    fun analyze(a16: FloatArray, sr: Int = 16000): Analysis {
        if (a16.size < sr) {
            return Analysis(0f, 0f, 0f, 0f, 0f, 0f, 0f,
                a16.size.toFloat() / sr, false, "音频太短（<1s）")
        }
        val dur = a16.size.toFloat() / sr
        val frame = 400          // 25ms @16k
        val hop = 160            // 10ms
        val nFrames = max(1, (a16.size - frame) / hop + 1)

        val rmsArr = FloatArray(nFrames)
        val zcrArr = FloatArray(nFrames)
        for (i in 0 until nFrames) {
            val s = i * hop
            var sum = 0.0
            var zc = 0
            var prev = a16[s]
            for (k in 0 until frame) {
                val v = a16[s + k]
                sum += v.toDouble() * v
                if ((v >= 0f) != (prev >= 0f)) zc++
                prev = v
            }
            rmsArr[i] = sqrt(sum / frame).toFloat()
            zcrArr[i] = zc.toFloat() / frame
        }

        // 噪声底估算。
        // 【踩坑记录】最初直接取 rms 的 10 分位 —— 但真实录音里 10 分位
        // 往往还是"说话的低谷"而不是"真静音"，对合成音更是灾难：
        // 实验里 95Hz 正弦被估成 noiseFloor=0.31，直接把 idx 压到 0.05。
        // 正确做法：取**最小的那一小撮帧的中位数**，并且要求它
        // 确实远低于整体有声电平，否则认为"整段都在说话、没有静音段"，
        // 这时噪声底未知，返回 0（交给后续 idx 走"干净录音"分支）。
        val sortedR = rmsArr.sortedArray()
        val lowN = max(1, sortedR.size / 20)                 // 最低 5% 帧
        val lowMed = sortedR[lowN / 2]
        val overall = if (sortedR.isEmpty()) 0f
                      else sortedR[(sortedR.size * 0.60).toInt().coerceIn(0, sortedR.size - 1)]
        // 只有"最低 5% 明显低于中位电平（>12dB）"时才认它是底噪
        val noiseFloor = if (overall > 1e-9f && lowMed < overall * 0.25f) lowMed else 0f
        // 有声判定：比噪声底高 8dB 且不是纯噪声（过零率不太高）
        val vThr = max(noiseFloor * 2.5f, 0.004f)

        val voiced = BooleanArray(nFrames) { i ->
            rmsArr[i] > vThr && zcrArr[i] < 0.35f
        }
        val nVoiced = voiced.count { it }

        // 基频：只在有声帧上做自相关（每 5 帧取一次，够用且快）
        val f0s = ArrayList<Float>(nFrames / 5 + 1)
        var i = 0
        while (i < nFrames) {
            if (voiced[i]) {
                val s = i * hop
                val f0 = autoCorrF0(a16, s, min(frame * 3, a16.size - s), sr)
                if (f0 > 60f && f0 < 900f) f0s.add(f0)
            }
            i += 5
        }
        val f0Sorted = f0s.toFloatArray().also { it.sort() }
        val f0Med = if (f0Sorted.isEmpty()) 0f else f0Sorted[f0Sorted.size / 2]
        val f0P10 = if (f0Sorted.isEmpty()) 0f else f0Sorted[(f0Sorted.size * 0.10).toInt().coerceIn(0, f0Sorted.size - 1)]
        val f0P90 = if (f0Sorted.isEmpty()) 0f else f0Sorted[(f0Sorted.size * 0.90).toInt().coerceIn(0, f0Sorted.size - 1)]

        // 动态范围：有声帧 rms 的 p90-p10（dB）
        val vRms = (0 until nFrames).filter { voiced[it] }.map { rmsArr[it] }.sorted().toFloatArray()
        val dynDb = if (vRms.size < 8) 0f else {
            val lo = vRms[(vRms.size * 0.10).toInt().coerceIn(0, vRms.size - 1)]
            val hi = vRms[(vRms.size * 0.90).toInt().coerceIn(0, vRms.size - 1)]
            20f * log10(max(hi, 1e-9f) / max(lo, 1e-9f))
        }

        // 谱倾斜：粗略用一阶差分能量比（高频能量 / 低频能量）
        // 不需要 FFT —— 一阶差分近似高频，原始近似低频，比值单调对应谱倾斜。
        var hfE = 0.0
        var lfE = 0.0
        for (fi in 0 until nFrames) {
            if (!voiced[fi]) continue
            val s = fi * hop
            var pe = 0.0
            for (k in 1 until frame) {
                val d = a16[s + k] - a16[s + k - 1]
                pe += d.toDouble() * d
            }
            hfE += pe
            var le = 0.0
            for (k in 0 until frame) {
                val v = a16[s + k]
                le += v.toDouble() * v
            }
            lfE += le
        }
        val tiltDb = if (lfE > 1e-9) (10.0 * log10(max(hfE, 1e-12) / lfE)).toFloat() else 0f

        val usable = dur >= 60f && nVoiced > nFrames * 0.05f
        val note = when {
            dur < 60f -> "有效时长 ${dur.toInt()}s < 60s，建议录满 3 分钟"
            nVoiced < nFrames * 0.05f -> "有声帧太少（${(nVoiced * 100 / nFrames)}%），像静音"
            else -> "可用：${dur.toInt()}s，有声 ${(nVoiced * 100 / nFrames)}%"
        }
        return Analysis(f0Med, f0P10, f0P90,
            nVoiced.toFloat() / nFrames, dynDb, noiseFloor, tiltDb, dur, usable, note)
    }

    /** 自相关估基频（60~900Hz）。返回 0 表示不可信。 */
    private fun autoCorrF0(x: FloatArray, start: Int, len: Int, sr: Int): Float {
        if (len < sr / 60) return 0f
        val maxLag = min(sr / 60, len - 1)
        val minLag = max(2, sr / 900)
        var bestLag = 0
        var bestVal = 0.0
        var e0 = 0.0
        for (k in 0 until len) e0 += x[start + k].toDouble() * x[start + k]
        if (e0 < 1e-9) return 0f
        for (lag in minLag..maxLag) {
            var sum = 0.0
            var e1 = 0.0
            for (k in 0 until len - lag) {
                sum += x[start + k].toDouble() * x[start + k + lag]
                e1 += x[start + k + lag].toDouble() * x[start + k + lag]
            }
            val norm = sum / sqrt(max(e0 * e1, 1e-12))
            if (norm > bestVal) { bestVal = norm; bestLag = lag }
        }
        // 相关度太低说明是无周期噪声
        if (bestVal < 0.35) return 0f
        return sr.toFloat() / bestLag
    }

    /**
     * 把分析结果映射成该模型的预设参数。
     *
     * @param modelF0Center 目标模型"舒服"的基频中心（Hz）。
     *
     * 【v223.3 / P5】口径修正：210 Hz **是经验值，不是模型元数据**。
     * 实测 `config.json` 只有 `{name, sr, version, f0, feat_dim, frames}`，
     * 里面没有任何训练集 f0 统计；RVC 的 `.pth` 也不导出该字段。
     * 所以 210 这个数来自"胡桃这类女声模型的听感中点"，属于人工标定。
     *
     * 覆盖方式：在模型目录的 `config.json` 里加 `"f0_center": 180`，
     * 由 [resolveF0Center] 读取；没有该键时用 [DEFAULT_F0_CENTER]。
     * 引擎推理路径完全不读这个值，它只影响"按我的声音调校"算出的 key。
     *
     * @param base 该模型的内置预设（作为起点，只在需要时改动）
     */
    fun toPreset(a: Analysis, modelF0Center: Float = DEFAULT_F0_CENTER,
                 base: ModelPreset = ModelPreset.DEFAULT): ModelPreset {
        if (!a.usable || a.f0Median <= 0f) return base

        // ① key：把用户基频拉到模型中心附近，按半音取整并限幅 ±12
        val semis = (12.0 * ln(modelF0Center.toDouble() / a.f0Median) / ln(2.0)).toFloat()
        val key = kotlin.math.round(semis.coerceIn(-12f, 12f)).toInt()

        // ② prot：动态范围 12dB 是"正常说话"，更大就需要更多保护。
        //    【声学 A5】引擎里 protect 数值越小保护越强、0.5 = 关闭；旧写法方向反了（还会超过 0.5 被静默关掉）。
        val prot = when {
            a.dynamicRangeDb > 26f -> 0.18f
            a.dynamicRangeDb > 18f -> 0.24f
            a.dynamicRangeDb > 12f -> 0.30f
            else -> 0.36f
        }

        // ③ idx：底噪高于 -45dBFS 就降索引（噪声会被映射成音色）
        val nf = a.noiseFloor
        val idx = when {
            nf > 0.018f -> 0.05f      // 很吵
            nf > 0.009f -> 0.12f
            nf > 0.004f -> 0.18f
            else -> 0.24f             // 干净录音可以更贴参考音色
        }

        // ④ rms：谱倾斜越高（越亮）越让包络主导，压齿音毛刺
        val rms = when {
            a.spectralTiltDb > -8f -> 0.42f
            a.spectralTiltDb > -14f -> 0.32f
            else -> 0.22f
        }

        Log.i(TAG, "适配结果 key=$key prot=$prot idx=$idx rms=$rms " +
            "(f0=${a.f0Median.toInt()}Hz dyn=${a.dynamicRangeDb.toInt()}dB " +
            "nf=%.4f tilt=%.1fdB)".format(nf, a.spectralTiltDb))
        return ModelPreset(key, rms, idx, prot, base.f0Method, "auto")
    }
}
