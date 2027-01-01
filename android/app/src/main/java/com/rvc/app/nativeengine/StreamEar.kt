/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.QuiescentSlot
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.math.abs
import kotlin.math.sqrt

/** T-227：流式耳朵的 JNI。实现在 `cpp/whale_stream_ear.hpp`，编进既有的 libwhale_dsp.so；签名须与 `whale_stream_ear_jni.cpp` 同步。 */
internal object StreamEarNative {
    /** 现在开着几只，单测查漏放用。 */
    external fun nativeAlive(): Int
    /** 0 = 打不开，原因按 UTF-8 写进 [why]，剩下的地方是 0。 */
    external fun nativeOpen(library: String, model: String, threads: Int, why: ByteArray): Long
    /**
     * 听 [pcm] 从 [from] 起的 4,880 个样本，十五行特征写到 [out] 从 [to] 起的地方，返回用了多少微秒。
     * 负数是没算成：[StreamEar.FAILED]、[StreamEar.NOT_FINITE]，这时状态已经清零，[out] 没有动过；[WhaleHotPath.REJECTED] = 参数不对。
     */
    external fun nativeStep(handle: Long, pcm: FloatArray, from: Int, out: FloatArray, to: Int): Int
    /** 状态清零；本来就是干净的返回 false。 */
    external fun nativeReset(handle: Long): Boolean
    external fun nativeFacts(handle: Long, into: LongArray)
    external fun nativeClose(handle: Long)
}

/** 一步一步往前听的耳朵。单测拿假的换进来。 */
internal interface SteppingEar : AutoCloseable {
    /** 同 [StreamEarNative.nativeStep]。 */
    fun step(pcm: FloatArray, from: Int, out: FloatArray, to: Int): Int
    fun reset(): Boolean
    /** 状态几对、多大，写进诊断报告。 */
    fun facts(): String = ""
}

/** 打开了的一份流式模型。只有一条线程拿它算；别的线程可以随时关：正算着的那一步算完才放，关了以后每一步都是 [FAILED]。 */
internal class StreamEar private constructor(handle: Long) : SteppingEar {
    private class Area(val handle: Long)

    private val slot = QuiescentSlot<Area> { StreamEarNative.nativeClose(it.handle) }.also { it.install(Area(handle)) }
    private val states: Long
    private val bytes: Long

    init {
        val facts = LongArray(4).also { StreamEarNative.nativeFacts(handle, it) }
        states = facts[0]
        bytes = facts[1]
    }

    override fun step(pcm: FloatArray, from: Int, out: FloatArray, to: Int): Int {
        var result = FAILED
        slot.use { result = StreamEarNative.nativeStep(it.handle, pcm, from, out, to) }
        return result
    }

    override fun reset(): Boolean {
        var cleared = false
        slot.use { cleared = StreamEarNative.nativeReset(it.handle) }
        return cleared
    }

    override fun facts(): String = String.format(Locale.US, "%d 对状态，%.1f MB × 2", states, bytes / 1048576.0)

    override fun close() {
        slot.clear()
    }

    companion object {
        const val FAILED = -1
        const val NOT_FINITE = -2
        /** 每步新的样本，和右边借看的。 */
        const val HOP = 4_800
        const val LOOK = 80
        const val AUDIO = HOP + LOOK
        const val ROWS = 15
        const val WIDTH = 768
        /** 应用里原来就带着的那一份。 */
        const val RUNTIME = "libonnxruntime.so"

        /** 打不开就抛，话是能直接给人看的。[library] 按名字找，找到的就是应用里已经在用的那一份。 */
        fun open(model: File, threads: Int, library: String = RUNTIME): StreamEar {
            val why = ByteArray(1_024)
            val handle = StreamEarNative.nativeOpen(library, model.absolutePath, maxOf(1, threads), why)
            if (handle == 0L) {
                val said = String(why, 0, why.indexOf(0).let { if (it < 0) why.size else it }, Charsets.UTF_8)
                throw NativeEngineException(said.ifEmpty { "内存不够" })
            }
            return StreamEar(handle)
        }
    }
}

/** 流式耳朵怎么用，开发者选项里选。 */
enum class StreamEarMode(val key: String, val label: String) {
    OFF("off", "关"),
    /** 两边都算，出声的还是原来的那份，只比一比差多少。 */
    SHADOW("shadow", "只对照"),
    LIVE("live", "试用");

    companion object {
        const val KEY = "stream_ear_mode"
        fun of(key: String?): StreamEarMode = entries.firstOrNull { it.key == key } ?: OFF
    }
}

/** 状态为什么清的。 */
internal enum class EarReset(val label: String) {
    QUIET("停顿"), ROOM("环境音"), VOICE("换音色"), GAP("断序"), SLOW("太慢"), BROKEN("算坏")
}

/** 装上以后先试算：能不能用、停顿时的那一行长什么样、一步要多久。 */
internal class EarTrial(val problem: String?, val blank: FloatArray, val stepUs: Int) {
    companion object {
        private const val STEPS = 4

        /**
         * 先听两段静音，再听四段杂音，再从头听一遍。要求：每一步都算得出来；特征不是一条直线；
         * 前面听过什么会影响后面（不然状态是摆设）；清零以后重来的第一步和当初一样。
         */
        fun of(ear: SteppingEar): EarTrial {
            val none = FloatArray(0)
            val quiet = FloatArray(StreamEar.AUDIO)
            val out = FloatArray(StreamEar.ROWS * StreamEar.WIDTH)
            repeat(2) { if (ear.step(quiet, 0, out, 0) < 0) return EarTrial("静音算不出来", none, 0) }
            val blank = out.copyOfRange(out.size - StreamEar.WIDTH, out.size)
            ear.reset()
            val noise = SpectrumKernel.sample(StreamEar.AUDIO)
            val first = FloatArray(out.size)
            val costs = IntArray(STEPS)
            for (i in 0 until STEPS) {
                costs[i] = ear.step(noise, 0, if (i == 0) first else out, 0)
                if (costs[i] < 0) return EarTrial("第 ${i + 1} 步算不出来", none, 0)
            }
            if (first.max() - first.min() < 1e-6f) return EarTrial("特征全是同一个数", none, 0)
            if (furthest(first, out) < 1e-6f) return EarTrial("前面听过什么对后面没有影响，状态没接上", none, 0)
            ear.reset()
            if (ear.step(noise, 0, out, 0) < 0 || furthest(first, out) > REPEAT) return EarTrial("清零以后和刚打开时不一样", none, 0)
            ear.reset()
            costs.sort()
            return EarTrial(null, blank, costs[STEPS / 2])
        }

        private fun furthest(a: FloatArray, b: FloatArray): Float {
            var worst = 0f
            for (i in a.indices) worst = maxOf(worst, abs(a[i] - b[i]))
            return worst
        }

        /** 多线程的推理两遍之间末位可能不同，差这么多以内算一样。 */
        private const val REPEAT = 1e-3f
    }
}

/**
 * T-227：把流式耳朵接到现在的窗口上。只管标准档（一段 300 ms）和 768 维的音色，只由特征线程用；[describe] 任意线程读。
 *
 * 窗口还是 16,320 个 16 kHz 样本，末尾记作 E。原来的耳朵吐五十行，第 r 行管 `[E−16320+320r, +320)`，最后一行听到 E−240。
 * 流式耳朵这一步听 `[E−5120, E−240)`：前 4,800 个是新的，末尾 80 个只是借看，下一步开头会再听到它们一次，那一次才算数。
 * 吐出来的十五行正好是第 35 到 49 行，所以时间轴一格都没有挪，也不用多等。前面的三十五行是之前几步留下来的。
 */
internal class StreamListener(private val ear: SteppingEar, private val trial: EarTrial, blockMs: Int = 300, beside: Boolean = false) : AutoCloseable {
    /** 一步最多用这么久：一段的八成；[beside] = 原来的耳朵也要在同一段里算，只给一半。 */
    private val slowUs = blockMs * 1_000 * (if (beside) 4 else 8) / 10
    /** 原样的五十行，只往后接，不在上面改。 */
    private val rows = FloatArray(ROWS * StreamEar.WIDTH)
    /** 交出去的一份：找相近音色会直接改在上面。 */
    private val lent = FloatArray(rows.size)

    private var hop = Long.MIN_VALUE
    private var stream = 0L
    private var voice: Any? = null
    private var slowRun = 0
    private var brokenRun = 0
    /** 刚才那一段 [hear] 给出了特征。 */
    private var answered = false

    private val resets = AtomicIntegerArray(EarReset.entries.size)
    @Volatile private var steps = 0
    @Volatile private var broken = 0
    @Volatile private var totalUs = 0L
    @Volatile private var worstUs = 0
    @Volatile private var likeness = 0.0
    @Volatile private var tailLikeness = 0.0
    @Volatile private var compared = 0
    /** 停用的原因；空 = 还在用。停用以后这一次变声里不再试。 */
    @Volatile var retired: String? = null
        private set

    init {
        require(trial.problem == null && trial.blank.size == StreamEar.WIDTH)
        forgetRows()
    }

    /**
     * 听这一段。[window] 是 16 kHz 的整窗，[hop] / [stream] 是它在样本时钟上的位置，[voice] 是现在的音色。
     * 返回五十行特征，下一次叫之前有效；返回 null 就是这一段得用原来的耳朵。
     */
    fun hear(window: FloatArray, hop: Long, stream: Long, voice: Any): FloatArray? {
        answered = false
        if (retired != null) return null
        require(window.size == WINDOW) { "流式耳朵要 $WINDOW 个样本，来了 ${window.size}" }
        val gap = this.hop != Long.MIN_VALUE && (stream != this.stream || hop != this.hop + 1)
        val swapped = this.voice != null && voice !== this.voice
        this.hop = hop
        this.stream = stream
        this.voice = voice
        if (gap) {
            // 中间缺的那一截没听过，可它有几行还要出声。这一段让听得到整窗的原来那份算，下一段再接着它的往下听。
            clear(EarReset.GAP)
            forgetRows()
            return null
        }
        // 前面那些行只跟说了什么有关，跟换成谁的声音无关，留着；要清的是模型里的状态。
        if (swapped) clear(EarReset.VOICE)

        System.arraycopy(rows, FRESH_AT, rows, 0, FRESH_START)
        val us = ear.step(window, AUDIO_AT, rows, FRESH_START)
        if (us < 0) {
            broken++
            brokenRun++
            slowRun = 0
            resets.incrementAndGet(EarReset.BROKEN.ordinal)
            ear.reset()
            forgetRows()
            if (brokenRun >= BROKEN_LIMIT || broken >= BROKEN_TOTAL) retired = if (us == StreamEar.NOT_FINITE) "算出来的数不正常" else "好几步算不成"
            return null
        }
        brokenRun = 0
        steps++
        totalUs += us
        if (us > worstUs) worstUs = us
        slowRun = if (us > slowUs) slowRun + 1 else 0
        if (slowRun >= SLOW_LIMIT) {
            clear(EarReset.SLOW)
            retired = "连着 $SLOW_LIMIT 段都超过 ${slowUs / 1_000} ms"
        }
        System.arraycopy(rows, 0, lent, 0, rows.size)
        answered = true
        return lent
    }

    /** 这一段没有推理就跳过去了。状态停在跳过之前，接着用就是错的，当场清掉。 */
    fun skipped(why: EarReset) {
        if (hop == Long.MIN_VALUE) return
        clear(why)
        forgetRows()
        hop = Long.MIN_VALUE
        voice = null
    }

    /**
     * 这一段原来的耳朵也算了，[old] 是它的五十行，还没找过相近音色。
     * 这边也给出了特征就比一比；没给出来（断序、算坏），就把它的行接过来，下一段前面那几行才不会是空的。
     */
    fun beside(old: FloatArray) {
        if (old.size != rows.size) return
        if (answered) compare(old) else if (retired == null) System.arraycopy(old, 0, rows, 0, rows.size)
    }

    /** 开始变声之前量一步要多久用：听一段杂音，再清零。 */
    fun rehearse() {
        if (ear.step(SpectrumKernel.sample(StreamEar.AUDIO), 0, lent, 0) < 0) throw NativeEngineException("流式耳朵试跑没成")
        ear.reset()
    }

    /** 最后十五行，方向有多一致。 */
    private fun compare(old: FloatArray) {
        var all = 0.0
        var tail = 0.0
        for (r in ROWS - StreamEar.ROWS until ROWS) {
            val same = cosine(rows, old, r * StreamEar.WIDTH)
            all += same
            if (r >= ROWS - TAIL_ROWS) tail += same
        }
        likeness += all / StreamEar.ROWS
        tailLikeness += tail / TAIL_ROWS
        compared++
    }

    fun describe(): String = buildString {
        append(ear.facts()).append(" · ")
        if (steps == 0) append("还没听过") else append(String.format(Locale.US, "%d 步，平均 %.1f ms，最久 %.1f ms", steps, totalUs / 1_000.0 / steps, worstUs / 1_000.0))
        append("（试算 ").append(String.format(Locale.US, "%.1f ms", trial.stepUs / 1_000.0)).append("）")
        if (compared > 0) append(String.format(Locale.US, " · 和原来的像 %.3f，末尾 40 ms %.3f", likeness / compared, tailLikeness / compared))
        val cleared = EarReset.entries.filter { resets.get(it.ordinal) > 0 }
        append(" · 清零 ").append(if (cleared.isEmpty()) "0 次" else cleared.joinToString("、") { "${it.label} ${resets.get(it.ordinal)}" })
        retired?.let { append(" · 已换回原来的：").append(it) }
    }

    /** 试算就已经超时的说法；null = 跟得上。这样的不拿去变声，免得先卡三段再换回来。 */
    val tooSlow: String?
        get() = if (trial.stepUs <= slowUs) null else String.format(Locale.US, "试算一步要 %.0f ms，超过 %d ms", trial.stepUs / 1_000.0, slowUs / 1_000)

    fun resets(why: EarReset): Int = resets.get(why.ordinal)

    override fun close() = ear.close()

    private fun clear(why: EarReset) {
        if (ear.reset()) resets.incrementAndGet(why.ordinal)
    }

    /** 之前没听过的地方，按听到静音时的样子填。 */
    private fun forgetRows() {
        for (r in 0 until ROWS) System.arraycopy(trial.blank, 0, rows, r * StreamEar.WIDTH, StreamEar.WIDTH)
    }

    private fun cosine(a: FloatArray, b: FloatArray, at: Int): Double {
        var ab = 0.0
        var aa = 0.0
        var bb = 0.0
        for (i in at until at + StreamEar.WIDTH) {
            ab += a[i].toDouble() * b[i]
            aa += a[i].toDouble() * a[i]
            bb += b[i].toDouble() * b[i]
        }
        return if (aa > 0.0 && bb > 0.0) ab / sqrt(aa * bb) else 0.0
    }

    companion object {
        const val WINDOW = 16_320
        const val ROWS = 50
        /** 窗口末尾 320 个样本不出声，这一步的十五行到那里为止；借看的 80 个在它后面。 */
        const val AUDIO_AT = WINDOW - 320 - StreamEar.HOP
        private const val TAIL_ROWS = 2
        private const val FRESH_START = (ROWS - StreamEar.ROWS) * StreamEar.WIDTH
        private const val FRESH_AT = StreamEar.ROWS * StreamEar.WIDTH
        private const val SLOW_LIMIT = 3
        private const val BROKEN_LIMIT = 2
        private const val BROKEN_TOTAL = 3

        /** 从 .onnx 打开时，权重要先读进来再整理一遍；原来的 HuBERT 也还开着。 */
        fun memoryNeeded(modelBytes: Long): Long = modelBytes * 3 + (512L shl 20)

        private val opening = Any()

        /** 打开并试算，不能用就抛。一次只开一个：停了马上重开时，等上一个开完关掉，不会两份同时占内存。 */
        fun open(model: File, threads: Int, load: () -> Unit = { System.loadLibrary("whale_dsp") }, library: String = StreamEar.RUNTIME,
                 beside: Boolean = false): StreamListener = synchronized(opening) {
            load()
            val ear = StreamEar.open(model, threads, library)
            try {
                val trial = EarTrial.of(ear)
                trial.problem?.let { throw NativeEngineException(it) }
                StreamListener(ear, trial, beside = beside)
            } catch (t: Throwable) {
                ear.close()
                throw t
            }
        }

        /** 导入以后、装上之前试一遍。null = 能用。 */
        fun fileProblem(model: File, load: () -> Unit = { System.loadLibrary("whale_dsp") }, library: String = StreamEar.RUNTIME): String? = try {
            open(model, 2, load, library).close()
            null
        } catch (t: Throwable) {
            t.message ?: "打不开"
        }

        /**
         * 用的是哪一份，[digest] 是它的 SHA-256。写进诊断报告，也用来认「上次量的用时还算不算数」：换了一份就得重新量。
         * 自己练的几版大小往往一样，所以认内容，不认大小。
         */
        fun origin(digest: String): String =
            if (digest.equals(NativeBaseModels.Kind.STREAM_EAR.sha256, ignoreCase = true)) "官方版" else "自己导入的 ${digest.take(8)}"

        /** 这一档、这个音色能不能用流式耳朵；null = 能。 */
        fun unfit(tier: NativeEngineConfig.Tier, dimension: Int): String? = when {
            tier != NativeEngineConfig.Tier.STANDARD -> "只支持标准档"
            dimension != StreamEar.WIDTH -> "这个音色要的是 $dimension 维特征"
            else -> null
        }
    }
}
