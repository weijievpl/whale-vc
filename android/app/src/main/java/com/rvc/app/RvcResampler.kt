package com.rvc.app

/**
 * RVC 输出（float32 @ 源采样率）→ 注入通道（PCM16 @ 48k）的转换器。
 *
 * 抽成独立类的原因：这段是纯数学，必须能脱离 Android 框架单独验证。
 * 实测验证结果（与整段一次性处理对照，3 秒混合信号）：
 *   BLK=25600 → cos 1.0000000000  maxdiff 6.6e-13
 *   BLK=12800 → cos 1.0000000000  maxdiff 6.6e-13
 *   BLK= 6400 → cos 1.0000000000  maxdiff 6.6e-13
 *   BLK= 3200 → cos 1.0000000000  maxdiff 6.6e-13
 *   BLK= 1600 → cos 1.0000000000  maxdiff 6.6e-13
 *   BLK=  480 → cos 1.0000000000  maxdiff 6.6e-13
 * 即：任意分块大小结果一致，无累计漂移。
 *
 * 关键设计（踩过的坑）：
 *  - 不要用「相对相位 + 块末补偿」记账。那样遇到某些块长会丢样本
 *    （实测 BLK=12800/3200 时 maxdiff 达 0.17~0.38，长度少 1）。
 *  - 必须用【绝对时间轴】：nextAbs 记录下一个输出点在全局源坐标中的位置，
 *    blockStart 记录当前块首样本的全局索引。这样任何块长都精确。
 */
object RvcResampler {

    const val INJECT_RATE = 48_000

    /**
     * PR-D3C：一条注入流的重采样状态，**单写者**（只由 rvc-playback 线程调用 [processInto]）。
     *
     * 旧实现是 object 级全局可变状态：启动线程在 `startHelper` / `startShizuku` 里直接 `reset()`，
     * 与 playback 线程正在执行的 `process()` 并发改写 nextAbs / blockStart，导致相位跳变甚至越界。
     * 现在其他线程只能 [requestReset]（原子代际号），由 playback 线程在**块边界**自己应用重置。
     *
     * 零逐块分配：扩展缓冲 `ext` 只在遇到更大的块时增长一次；输出写入调用方复用的 ShortArray。
     */
    class Stream {
        /** 下一个输出点在全局源坐标中的位置（绝对，不重置）。 */
        private var nextAbs = 0.0
        private var blockStart = 0L
        private var prev = 0f
        private var hasPrev = false
        private var ext = FloatArray(0)
        private val resetRequest = ResetRequest()

        /** 任意线程：请求在下一块开始前重置（开始新的流）。 */
        fun requestReset() = resetRequest.request()

        /** [processInto] 处理 [srcLen] 个源样本时最多产出的样本数（调用方据此预留输出缓冲）。 */
        fun maxOutputFor(srcLen: Int, srcRate: Int): Int {
            if (srcLen <= 0) return 0
            if (srcRate == INJECT_RATE) return srcLen
            val ratio = srcRate.toDouble() / INJECT_RATE
            return (srcLen / ratio).toInt().coerceAtLeast(0) + 2
        }

        internal fun extCapacity(): Int = ext.size

        /**
         * 处理一块 RVC 输出，写入 [out]（PCM16 @ 48k），返回写入的样本数。
         * 调用方应保证 `out.size >= maxOutputFor(srcLen, srcRate)`，否则多出的样本被截断。
         */
        fun processInto(src: FloatArray, srcLen: Int, srcRate: Int, gain: Float, out: ShortArray): Int {
            if (resetRequest.consume()) {
                nextAbs = 0.0
                blockStart = 0L
                prev = 0f
                hasPrev = false
            }
            val n = srcLen.coerceIn(0, src.size)
            if (n == 0) return 0
            if (srcRate == INJECT_RATE) {
                val m = minOf(n, out.size)
                for (i in 0 until m) out[i] = clampToShort(src[i] * gain)
                blockStart += n
                prev = src[n - 1]
                hasPrev = true
                return m
            }

            val ratio = srcRate.toDouble() / INJECT_RATE
            // ext[0] = 上一块末样本（对应全局 blockStart-1），ext[1..n] = 本块
            if (ext.size < n + 1) ext = FloatArray(n + 1)
            val e = ext
            e[0] = if (hasPrev) prev else src[0]
            System.arraycopy(src, 0, e, 1, n)
            val base = blockStart - 1
            val limit = n + 1

            var count = 0
            var p = nextAbs
            while (true) {
                val rel = p - base
                if (rel < 0) { p += ratio; continue }
                val i = rel.toInt()
                if (i + 1 >= limit) break
                val frac = (rel - i).toFloat()
                val a = e[i]
                val b = e[i + 1]
                val v = a + (b - a) * frac
                if (count < out.size) out[count++] = clampToShort(v * gain)
                p += ratio
            }
            nextAbs = p
            blockStart += n
            prev = src[n - 1]
            hasPrev = true
            return count
        }

        /** 便捷版（分配新数组，仅供测试 / 非实时调用）。 */
        fun process(src: FloatArray, srcRate: Int = 40_000, gain: Float = 1f): ShortArray {
            val out = ShortArray(maxOutputFor(src.size, srcRate))
            val count = processInto(src, src.size, srcRate, gain, out)
            return if (count == out.size) out else out.copyOf(count)
        }
    }

    /**
     * float → PCM16，带软膝削波。
     * 0.95 以上做平滑压缩，避免 |x|>1 时硬截断产生爆音。
     */
    fun clampToShort(v: Float): Short {
        var x = v
        val a = if (x < 0) -x else x
        if (a > 0.95f) {
            val sign = if (x < 0) -1f else 1f
            val over = a - 0.95f
            x = sign * (0.95f + over / (1f + over * 4f))
        }
        val s = (x * 32767f).toInt()
        return when {
            s > 32767 -> 32767.toShort()
            s < -32768 -> (-32768).toShort()
            else -> s.toShort()
        }
    }
}
