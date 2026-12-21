package com.rvc.app

/**
 * 离线整段变声的时间轴与分块规划（纯 JVM，不 import android.*，供单测直接验证）。
 *
 * 原生引擎是流式的：每送入一个 hop（档位块长）就产出同样长的一块 48k 输出，但输出比输入晚
 * [latencySamples]（交叉淡化保留的 50 ms + HuBERT 窗口末端 20 ms 前瞻，与声学 A4 输入包络对齐同一口径）。
 * 离线转换按下面的规则把流式结果还原成与原文件逐点对齐、等长的整段：
 *  1. 输入末尾补零，直到总输出足以覆盖「延迟 + 原长」（[hopsFor]）；
 *  2. 丢掉输出最前面 [latencySamples] 个采样，只保留原长（[OutputAligner]）。
 */
object OfflineRenderPlan {
    const val OUTPUT_RATE = 48_000
    /** 时长上限：超出部分截断（边收边写，内存不随时长增长；上限只约束耗时与导出文件体积）。 */
    const val MAX_SECONDS = 300
    const val MAX_INPUT_SAMPLES = MAX_SECONDS * OUTPUT_RATE
    /** 导出 5 分钟 48k 单声道 16 位约 27.5 MB；开始前要求缓存目录至少留出这么多空间。 */
    const val MIN_FREE_BYTES = 64L * 1024 * 1024
    /** 单块推理等待上限：超过视为引擎卡死，整段失败而不是无限等待。 */
    const val BLOCK_TIMEOUT_MS = 30_000L

    /**
     * 引擎输出相对输入的固定延迟（采样）：窗口长 [window48]，本块输出取自窗口内
     * `(t - xfFrames - blockFrames) × upp` 起的 `blockFrames × upp` 个采样。
     */
    fun latencySamples(window48: Int, tFrames: Int, xfFrames: Int, blockFrames: Int, upp: Int): Int {
        val emittedStart = (tFrames - xfFrames - blockFrames) * upp
        val emittedLen = blockFrames * upp
        require(emittedStart >= 0 && emittedStart + emittedLen <= window48) { "输出段越出窗口" }
        return window48 - emittedStart - emittedLen
    }

    /** 送入多少个 hop（含末尾补零）才能拿到「延迟 + 原长」的输出。 */
    fun hopsFor(inputSamples: Long, hopSamples: Int, latency: Int): Long {
        require(hopSamples > 0 && latency >= 0 && inputSamples >= 0)
        if (inputSamples == 0L) return 0L
        val need = inputSamples + latency
        return (need + hopSamples - 1) / hopSamples
    }

    /** 进度：加载占前 [loadShare]，推理占其余；未知总长时按已解码估计，始终单调落在 [0, 1)。 */
    fun progress(doneOutput: Long, expectedInput: Long, loadShare: Float = 0.06f): Float {
        if (expectedInput <= 0L) return loadShare
        val f = (doneOutput.toDouble() / expectedInput).coerceIn(0.0, 1.0)
        return (loadShare + (0.98f - loadShare) * f).toFloat()
    }

    /**
     * 把任意长度的 48k 片段攒成整 hop（解码器每次吐出的长度不固定）。
     * [emit] 收到的数组是内部复用缓冲，调用方须在返回前用完或自行复制。
     */
    class HopAssembler(private val hopSamples: Int, private val emit: (FloatArray) -> Unit) {
        private val hop = FloatArray(hopSamples)
        private var fill = 0
        var submitted = 0L
            private set

        init { require(hopSamples > 0) }

        fun push(src: FloatArray, length: Int) {
            var off = 0
            val n = length.coerceIn(0, src.size)
            while (off < n) {
                val take = minOf(hopSamples - fill, n - off)
                System.arraycopy(src, off, hop, fill, take)
                fill += take
                off += take
                if (fill == hopSamples) {
                    emit(hop)
                    submitted++
                    fill = 0
                }
            }
        }

        /** 输入结束：零填补到共 [totalHops] 个 hop（最后不满的那块也补零送出）。 */
        fun finish(totalHops: Long) {
            if (fill > 0) {
                hop.fill(0f, fill, hopSamples)
                emit(hop)
                submitted++
                fill = 0
            }
            hop.fill(0f)
            while (submitted < totalHops) {
                emit(hop)
                submitted++
            }
        }
    }

    /** 丢掉前 [skip] 个延迟采样，最多保留 [keep] 个；[accept] 返回本块中应写出的区间。 */
    class OutputAligner(private val skip: Int, private val keep: Long) {
        private var seen = 0L
        var written = 0L
            private set

        init { require(skip >= 0 && keep >= 0) }

        /** 返回 (起点, 长度)；长度为 0 表示本块全部丢弃。 */
        fun accept(blockLength: Int): Pair<Int, Int> {
            val start = seen
            seen += blockLength
            val from = maxOf(start, skip.toLong())
            val to = minOf(seen, skip + keep)
            if (to <= from) return 0 to 0
            val len = (to - from).toInt()
            written += len
            return (from - start).toInt() to len
        }

        val complete: Boolean get() = written >= keep
    }

    /**
     * 复审 #5：边收边写的对齐器。开头固定丢 [skip] 个延迟采样，之后来一块写一块，不等整段解码完；
     * 输入结束（EOF）后才用 [finishInput] 告知原长，只在那之后按原长裁掉末尾补零块的多余部分。
     *
     * EOF 之前送进引擎的都是整块真实输入，其输出覆盖的原始位置都小于已解码长度，所以提前写出不会越界。
     */
    class StreamingAligner(private val skip: Int) {
        private var seen = 0L
        private var keep = -1L
        var written = 0L
            private set

        init { require(skip >= 0) }

        /** EOF：原始输入共 [inputSamples] 个采样（只能设一次）。 */
        fun finishInput(inputSamples: Long) {
            require(inputSamples >= 0)
            check(keep < 0) { "原长只能设置一次" }
            keep = inputSamples
        }

        val inputKnown: Boolean get() = keep >= 0

        /** 返回本块应写出的 (起点, 长度)；长度为 0 表示本块全部丢弃。 */
        fun accept(blockLength: Int): Pair<Int, Int> {
            val start = seen
            seen += blockLength
            val from = maxOf(start, skip.toLong())
            val to = if (keep >= 0) minOf(seen, skip + keep) else seen
            if (to <= from) return 0 to 0
            val len = (to - from).toInt()
            written += len
            return (from - start).toInt() to len
        }

        /** EOF 之后还差多少个采样才与原长等长（理论上为 0；不应出现时用零补齐）。 */
        fun shortfall(): Long = if (keep < 0) 0L else (keep - written).coerceAtLeast(0L)

        val complete: Boolean get() = keep >= 0 && written >= keep
    }

    /** 交错多声道 PCM16 → 单声道 float（各声道取平均）。返回写入的帧数。 */
    fun downmixPcm16(src: ShortArray, samples: Int, channels: Int, out: FloatArray): Int {
        require(channels > 0)
        val frames = minOf(samples / channels, out.size)
        var i = 0
        for (f in 0 until frames) {
            var acc = 0f
            for (c in 0 until channels) acc += src[i++] / 32768f
            out[f] = acc / channels
        }
        return frames
    }

    /** 交错多声道 float PCM → 单声道 float。 */
    fun downmixFloat(src: FloatArray, samples: Int, channels: Int, out: FloatArray): Int {
        require(channels > 0)
        val frames = minOf(samples / channels, out.size)
        var i = 0
        for (f in 0 until frames) {
            var acc = 0f
            for (c in 0 until channels) acc += src[i++]
            out[f] = if (acc.isFinite()) acc / channels else 0f
        }
        return frames
    }
}
