package com.rvc.app

import com.rvc.app.nativeengine.WhaleHotPath

/**
 * RVC 输出（float32 @ 源采样率）→ 48k 的重采样。
 *
 * 抽成独立类的原因：这段是纯数学，必须能脱离 Android 框架单独验证。
 * 任意分块大小与整段一次性处理结果一致，无累计漂移（见 RealtimeIsolationTest / ResamplerCubicTest）。
 *
 * 关键设计（踩过的坑）：
 *  - 不要用「相对相位 + 块末补偿」记账。那样遇到某些块长会丢样本
 *    （实测 BLK=12800/3200 时 maxdiff 达 0.17~0.38，长度少 1）。
 *  - 必须用【绝对时间轴】：nextAbs 记录下一个输出点在全局源坐标中的位置，
 *    blockStart 记录当前块首样本的全局索引。这样任何块长都精确。
 *
 * 审查 E05：插值核从 2 点线性升级为 4 点 Catmull-Rom 三次插值（默认），线性保留为开发者 A/B 对照。
 *  - 两种插值共用同一条时间轴：插值点统一取 `nextAbs − 1`（固定晚 1 个源样本，40k 下约 25 µs），
 *    三次插值因此只用到本块已有的样本，不需要等下一块；每块产出的样本数与旧线性实现逐块完全相同。
 *  - 运行中切换插值核只换公式，不跳时间轴。
 *  - 这是插值，不是带限多相滤波：40k→48k 时 8 kHz 纯音的 16 kHz 镜像约从 −23 dB 降到 −30 dB，
 *    4 kHz 纯音约从 −38 dB 降到 −51 dB（离线仿真数值，人耳可闻度待真机盲听）。
 */
object RvcResampler {

    const val INJECT_RATE = 48_000

    /**
     * 开发者 A/B：true = 4 点三次插值（默认），false = 旧的 2 点线性插值。
     * 实时线程每块只读一次这个 volatile 布尔，无锁、无分配；切换在下一块生效。
     */
    @Volatile
    var cubicEnabled: Boolean = true

    /** 三次插值需要的历史样本数（全局 blockStart−3 .. blockStart−1）。 */
    const val HISTORY = 3

    /**
     * 4 点 Catmull-Rom 插值：在 y1 与 y2 之间、相对位置 t∈[0,1) 处取值。
     * 经过 y1（t=0）与 y2（t=1），一阶导数连续；对二次多项式精确。
     */
    @JvmStatic
    fun catmullRom(y0: Float, y1: Float, y2: Float, y3: Float, t: Float): Float =
        y1 + 0.5f * t * (y2 - y0 + t * (2f * y0 - 5f * y1 + 4f * y2 - y3 + t * (3f * (y1 - y2) + y3 - y0)))

    /**
     * PR-D3C：一条注入流的重采样状态，**单写者**（只由 rvc-playback 线程调用 [processInto]）。
     *
     * 旧实现是 object 级全局可变状态：启动线程在 `startHelper` / `startShizuku` 里直接 `reset()`，
     * 与 playback 线程正在执行的 `process()` 并发改写 nextAbs / blockStart，导致相位跳变甚至越界。
     * 现在其他线程只能 [requestReset]（原子代际号），由 playback 线程在**块边界**自己应用重置。
     *
     * 零逐块分配：内核扩展缓冲与 float 中转缓冲都只在遇到更大的块时增长一次；输出写入调用方复用的 ShortArray。
     */
    class Stream {
        private val core = Core().apply { allowNative = false }
        private var floatOut = FloatArray(0)
        private val resetRequest = ResetRequest()

        /** 任意线程：请求在下一块开始前重置（开始新的流）。 */
        fun requestReset() = resetRequest.request()

        /** [processInto] 处理 [srcLen] 个源样本时最多产出的样本数（调用方据此预留输出缓冲）。 */
        fun maxOutputFor(srcLen: Int, srcRate: Int): Int = core.maxOutputFor(srcLen, srcRate)

        internal fun extCapacity(): Int = core.extCapacity()

        internal fun floatCapacity(): Int = floatOut.size

        /**
         * 处理一块 RVC 输出，写入 [out]（PCM16 @ 48k），返回写入的样本数。
         * 调用方应保证 `out.size >= maxOutputFor(srcLen, srcRate)`，否则多出的样本被截断。
         */
        fun processInto(src: FloatArray, srcLen: Int, srcRate: Int, gain: Float, out: ShortArray): Int {
            if (resetRequest.consume()) core.reset()
            val n = srcLen.coerceIn(0, src.size)
            if (n == 0) return 0
            val need = core.maxOutputFor(n, srcRate)
            if (floatOut.size < need) floatOut = FloatArray(need)
            val f = floatOut
            val produced = core.processInto(src, n, srcRate, f, cubicEnabled)
            val m = minOf(produced, out.size)
            if (gain != 1f) for (i in 0 until m) f[i] *= gain
            // T-205：乘过音量、变成整数之前收在 -1 dBFS 以内；先变整数再收就已经削平了。
            com.rvc.app.audio.OutputGuard.capInPlace(f, m)
            for (i in 0 until m) out[i] = clampToShort(f[i])
            return m
        }

        /** 便捷版（分配新数组，仅供测试 / 非实时调用）。 */
        fun process(src: FloatArray, srcRate: Int = 40_000, gain: Float = 1f): ShortArray {
            val out = ShortArray(maxOutputFor(src.size, srcRate))
            val count = processInto(src, src.size, srcRate, gain, out)
            return if (count == out.size) out else out.copyOf(count)
        }
    }

    /**
     * float → float 的绝对时间轴重采样内核，**单写者**，零逐块分配
     * （扩展缓冲只在遇到更大的块时增长一次，输出写入调用方复用的数组）。
     * 注入口 [Stream] 与引擎内的 FloatResampler 共用它，保证两条链路的插值完全一致。
     */
    class Core {
        /**
         * T-122：非 48k 源的逐样本插值是否允许整块交给 C++（与下面的参考实现逐位一致，不可用时自动退回）。
         * 注入口 [Stream] 跑在 rvc-playback 硬实时线程上，创建时就关掉，固定留在 Kotlin，不跨 JNI。
         */
        internal var allowNative = true

        /** 下一个输出点在全局源坐标中的位置（绝对，不重置）。 */
        private var nextAbs = 0.0
        private var blockStart = 0L
        private val hist = FloatArray(HISTORY)
        private var hasHist = false
        private var ext = FloatArray(0)
        /** 传给 C++ 的时间轴（传入 / 带回），预分配。 */
        private val position = DoubleArray(1)

        fun reset() {
            nextAbs = 0.0
            blockStart = 0L
            hist.fill(0f)
            hasHist = false
        }

        internal fun extCapacity(): Int = ext.size

        /** 处理 [srcLen] 个源样本时最多产出的样本数（调用方据此预留输出缓冲）。 */
        fun maxOutputFor(srcLen: Int, srcRate: Int): Int {
            if (srcLen <= 0) return 0
            if (srcRate == INJECT_RATE) return srcLen
            val ratio = srcRate.toDouble() / INJECT_RATE
            return (srcLen / ratio).toInt().coerceAtLeast(0) + 2
        }

        /**
         * 处理一块，写入 [out]（float @ 48k），返回写入的样本数。
         * 调用方应保证 `out.size >= maxOutputFor(srcLen, srcRate)`，否则多出的样本被截断。
         */
        fun processInto(src: FloatArray, srcLen: Int, srcRate: Int, out: FloatArray, cubic: Boolean): Int {
            val n = srcLen.coerceIn(0, src.size)
            if (n == 0) return 0
            if (!hasHist) {
                hist.fill(src[0])
                hasHist = true
            }
            if (srcRate == INJECT_RATE) {
                val m = minOf(n, out.size)
                System.arraycopy(src, 0, out, 0, m)
                pushHistory(src, n)
                blockStart += n
                return m
            }

            val ratio = srcRate.toDouble() / INJECT_RATE
            if (allowNative) {
                position[0] = nextAbs
                val produced = WhaleHotPath.resample(src, n, hist, ratio, position, blockStart - HISTORY, cubic, out)
                if (produced != WhaleHotPath.REJECTED) {
                    nextAbs = position[0]
                    blockStart += n
                    pushHistory(src, n)
                    return produced
                }
            }
            // ext[0..2] = 全局 blockStart-3..blockStart-1 的历史样本，ext[3..n+2] = 本块
            if (ext.size < n + HISTORY) ext = FloatArray(n + HISTORY)
            val e = ext
            System.arraycopy(hist, 0, e, 0, HISTORY)
            System.arraycopy(src, 0, e, HISTORY, n)
            val base = blockStart - HISTORY

            var count = 0
            var p = nextAbs
            while (true) {
                // 插值点 = p − 1（固定晚 1 个源样本），在 e 中的位置 r = (p − 1) − base。
                val r = p - base - 1.0
                if (r < 1.0) { p += ratio; continue }
                val k = r.toInt()
                if (k >= n + 1) break
                val t = (r - k).toFloat()
                val v = if (cubic) {
                    catmullRom(e[k - 1], e[k], e[k + 1], e[k + 2], t)
                } else {
                    val a = e[k]
                    a + (e[k + 1] - a) * t
                }
                if (count < out.size) out[count++] = v
                p += ratio
            }
            nextAbs = p
            blockStart += n
            System.arraycopy(e, n, hist, 0, HISTORY)
            return count
        }

        /** 历史 = 「旧历史 + 本块」的最后 3 个样本。直通块也要更新，保证之后切回非 48k 源时插值连续。 */
        private fun pushHistory(src: FloatArray, n: Int) {
            if (n >= HISTORY) {
                System.arraycopy(src, n - HISTORY, hist, 0, HISTORY)
            } else {
                System.arraycopy(hist, n, hist, 0, HISTORY - n)
                System.arraycopy(src, 0, hist, HISTORY - n, n)
            }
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
