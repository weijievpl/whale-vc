/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * T-227：流式耳朵。运行时走真实的 JNI 和 C++，底下是一份会算递推的假 ONNX Runtime；
 * 时间轴、什么时候清零、什么时候换回原来的，拿能记账的假耳朵量。
 */
class StreamEarTest {
    @get:Rule val folder = TemporaryFolder()
    private var openBefore = 0

    @Before fun attachNative() {
        HostNativeBuild.loadStreamEar()
        openBefore = StreamEarNative.nativeAlive()
    }

    @After fun nothingIsLeftOpen() = assertEquals("有没关掉的耳朵", openBefore, StreamEarNative.nativeAlive())

    // ===== 假耳朵 =====

    /** 每一行写上它管的那 20 毫秒是录音里的第几格，再记下每一步听了哪一段。 */
    private class Ledger(var cost: (Int) -> Int = { 1_000 }) : SteppingEar {
        val heard = ArrayList<FloatArray>()
        var dirty = false
        var closed = false
        private var count = 0

        override fun step(pcm: FloatArray, from: Int, out: FloatArray, to: Int): Int {
            val us = cost(count++)
            if (us < 0) return us
            dirty = true
            heard += pcm.copyOfRange(from, from + StreamEar.AUDIO)
            for (r in 0 until StreamEar.ROWS) out.fill(pcm[from + r * 320] / 320f, to + r * StreamEar.WIDTH, to + (r + 1) * StreamEar.WIDTH)
            return us
        }

        override fun reset(): Boolean = dirty.also { dirty = false }
        override fun close() { closed = true }
    }

    private val blank = FloatArray(StreamEar.WIDTH) { -7f }
    private fun listener(ear: SteppingEar) = StreamListener(ear, EarTrial(null, blank, 1_000))

    /** 第 [hop] 段到手时的整窗：每个样本的值就是它在录音里的位置。 */
    private fun window(hop: Long) = FloatArray(StreamListener.WINDOW) { ((hop + 1) * StreamEar.HOP - StreamListener.WINDOW + it).toFloat() }
    private fun rowsOf(flat: FloatArray) = List(StreamListener.ROWS) { flat[it * StreamEar.WIDTH] }

    // ===== 时间轴 =====

    /** 新的样本一个不漏、一个不重；借看的 80 个下一步开头会再听到，那时才往前走。 */
    @Test fun everySampleIsCommittedOnceAndTheLookAheadIsHeardAgain() {
        val ear = Ledger()
        val listener = listener(ear)
        val voice = Any()
        for (hop in 10L until 22L) assertNotNull(listener.hear(window(hop), hop, 0L, voice))
        val committed = ear.heard.flatMap { it.take(StreamEar.HOP) }
        for (i in 1 until committed.size) assertEquals("第 $i 个", committed[i - 1] + 1f, committed[i], 0f)
        for ((now, next) in ear.heard.zipWithNext()) {
            assertArrayEquals("借看的和下一步开头是同一段", now.copyOfRange(StreamEar.HOP, StreamEar.AUDIO), next.copyOfRange(0, StreamEar.LOOK), 0f)
        }
        // 这一步听到窗口末尾往前 240 个样本为止，和原来的耳朵最后一行听到的地方一样。
        assertEquals(22L * StreamEar.HOP - 240 - 1, ear.heard.last().last().toLong())
        assertEquals(0, EarReset.entries.sumOf { listener.resets(it) })
    }

    /** 五十行和原来的耳朵逐行管同一段声音；没听过的那些行是静音的样子，不是拿第一行去充。 */
    @Test fun fiftyRowsSitExactlyWhereTheOldOnesDid() {
        val listener = listener(Ledger())
        val voice = Any()
        for (step in 0 until 6) {
            val hop = 30L + step
            val end = (hop + 1) * StreamEar.HOP
            val lent = checkNotNull(listener.hear(window(hop), hop, 0L, voice))
            val rows = rowsOf(lent)
            // 找相近音色会直接改在交出去的那一份上，不能带进下一步。
            lent.fill(99f)
            val known = minOf(StreamListener.ROWS, StreamEar.ROWS * (step + 1))
            for (r in 0 until StreamListener.ROWS) {
                val want = if (r < StreamListener.ROWS - known) -7f else (end - StreamListener.WINDOW + 320L * r) / 320f
                assertEquals("第 $step 步第 $r 行", want, rows[r], 1e-3f)
            }
        }
    }

    /** 经过真正的采集窗口和下变频：两步之间重叠的 80 个样本逐位相同，边上的滤波没有拿补零的样本充数。 */
    @Test fun theOverlapIsBitIdenticalThroughTheRealDecimator() {
        val ear = Ledger()
        val listener = listener(ear)
        val voice = Any()
        val decimator = LiveDecimator()
        val block = NativeEngineConfig.Tier.STANDARD.blockSamples
        val wide = StreamListener.WINDOW * 3
        val audio = FloatArray(wide + block * 9) { (0.4 * sin(0.0213 * it) + 0.2 * sin(0.31 * it)).toFloat() }
        for (hop in 0 until 9) {
            val end = wide + block * hop
            assertNotNull(listener.hear(decimator.process(audio.copyOfRange(end - wide, end), block), hop.toLong(), 0L, voice))
        }
        val whole = LiveDecimator().process(audio)
        ear.heard.forEachIndexed { i, step ->
            val at = StreamListener.AUDIO_AT + i * StreamEar.HOP
            assertArrayEquals("第 $i 步和整段一次算出来的一样", whole.copyOfRange(at, at + StreamEar.AUDIO), step, 0f)
        }
        for ((now, next) in ear.heard.zipWithNext()) assertArrayEquals(now.copyOfRange(StreamEar.HOP, StreamEar.AUDIO), next.copyOfRange(0, StreamEar.LOOK), 0f)
    }

    // ===== 什么时候清零 =====

    @Test fun skippedBlocksGapsAndVoiceChangesClearTheState() {
        val ear = Ledger()
        val listener = listener(ear)
        val first = Any()
        val second = Any()
        listener.skipped(EarReset.QUIET)
        assertEquals("还没听过，没什么可清", 0, listener.resets(EarReset.QUIET))
        listener.hear(window(0), 0, 0, first)
        listener.hear(window(1), 1, 0, first)

        listener.skipped(EarReset.QUIET)
        assertFalse(ear.dirty)
        listener.skipped(EarReset.QUIET)
        assertEquals("一次停顿只算一次", 1, listener.resets(EarReset.QUIET))
        assertEquals("停顿以后，前面的行是静音的样子", -7f, rowsOf(checkNotNull(listener.hear(window(4), 4, 0, first)))[34], 0f)
        listener.skipped(EarReset.ROOM)
        assertEquals(1, listener.resets(EarReset.ROOM))

        listener.hear(window(6), 6, 0, first)
        ear.dirty = true
        val swapped = rowsOf(checkNotNull(listener.hear(window(7), 7, 0, second)))
        assertEquals(1, listener.resets(EarReset.VOICE))
        assertEquals("换音色只清状态，刚才说了什么还记得", (8L * StreamEar.HOP - StreamListener.WINDOW + 320 * 20) / 320f, swapped[20], 1e-3f)

        assertNull("丢了一段，这一段由原来的算", listener.hear(window(9), 9, 0, second))
        assertEquals(1, listener.resets(EarReset.GAP))
        assertFalse(ear.dirty)
        assertNotNull(listener.hear(window(10), 10, 0, second))
        assertNull("换了一段录音", listener.hear(window(11), 11, 1, second))
        assertEquals(2, listener.resets(EarReset.GAP))
        assertNotNull("清零以后照常往下听", listener.hear(window(12), 12, 1, second))
        assertNull(listener.retired)
        assertEquals(7, ear.heard.size)
    }

    /** 真的 C++ 状态：停顿、断序、换音色以后，这一步和冷启动的第一步逐位一样。 */
    @Test fun afterEveryResetTheNextStepEqualsAColdStart() {
        val model = model()
        val fresh = { hop: Long ->
            StreamEar.open(model, 2, library()).use { ear -> FloatArray(StreamEar.ROWS * StreamEar.WIDTH).also { ear.step(voiced(hop), StreamListener.AUDIO_AT, it, 0) } }
        }
        fun tail(flat: FloatArray?) = checkNotNull(flat).copyOfRange((StreamListener.ROWS - StreamEar.ROWS) * StreamEar.WIDTH, flat.size)
        val ear = StreamEar.open(model, 2, library())
        listener(ear).use { listener ->
            val a = Any()
            val b = Any()
            assertArrayEquals(fresh(0), tail(listener.hear(voiced(0), 0, 0, a)), 0f)
            assertFalse("接着听和从头听不一样", fresh(1).contentEquals(tail(listener.hear(voiced(1), 1, 0, a))))
            listener.skipped(EarReset.QUIET)
            assertArrayEquals("停顿以后", fresh(3), tail(listener.hear(voiced(3), 3, 0, a)), 0f)
            listener.hear(voiced(4), 4, 0, a)
            listener.skipped(EarReset.ROOM)
            assertArrayEquals("环境音以后", fresh(6), tail(listener.hear(voiced(6), 6, 0, a)), 0f)
            listener.hear(voiced(7), 7, 0, a)
            assertArrayEquals("换音色以后", fresh(8), tail(listener.hear(voiced(8), 8, 0, b)), 0f)
            assertNull(listener.hear(voiced(10), 10, 0, b))
            assertArrayEquals("丢了一段以后", fresh(11), tail(listener.hear(voiced(11), 11, 0, b)), 0f)
            for (why in listOf(EarReset.QUIET, EarReset.ROOM, EarReset.VOICE, EarReset.GAP)) assertEquals(why.label, 1, listener.resets(why))
        }
    }

    /**
     * 断序或算坏的那一段由原来的耳朵算，它的行要接过来：下一段出声的前 50 毫秒用的是第 32 到 34 行，不能是静音的样子。
     * 看的是交出去的整整五十行。
     */
    @Test fun afterAnInterruptionTheOldRowsFillTheHistory() {
        fun whole(hop: Long) = List(StreamListener.ROWS) { ((hop + 1) * StreamEar.HOP - StreamListener.WINDOW + 320L * it) / 320f }
        fun old(hop: Long) = FloatArray(StreamListener.ROWS * StreamEar.WIDTH) { whole(hop)[0] + it / StreamEar.WIDTH }
        fun check(what: String, want: List<Float>, flat: FloatArray?) {
            val rows = rowsOf(checkNotNull(flat))
            for (r in want.indices) assertEquals("$what 第 $r 行", want[r], rows[r], 1e-3f)
        }
        val voice = Any()
        val listener = listener(Ledger { if (it == 2) StreamEar.FAILED else 1_000 })
        for (hop in 0L until 2L) listener.hear(window(hop), hop, 0, voice)
        assertNull("第三步算坏", listener.hear(window(2), 2, 0, voice))
        listener.beside(old(2))
        check("算坏以后", whole(3), listener.hear(window(3), 3, 0, voice))
        assertNull("缺了第 4 段", listener.hear(window(5), 5, 0, voice))
        listener.beside(old(5))
        check("断序以后", whole(6), listener.hear(window(6), 6, 0, voice))
        // 两边都算出来的时候只比，不拿原来的顶替。
        listener.beside(FloatArray(StreamListener.ROWS * StreamEar.WIDTH) { 5f })
        check("比过以后", whole(7), listener.hear(window(7), 7, 0, voice))
        assertTrue(listener.describe(), listener.describe().contains("和原来的像"))
    }

    // ===== 什么时候换回原来的 =====

    @Test fun brokenStepsHandTheBlockBackAndTwoInARowRetireTheEar() {
        val ear = Ledger { if (it == 2 || it == 5 || it == 6) StreamEar.NOT_FINITE else 1_000 }
        val listener = listener(ear)
        val voice = Any()
        val given = (0L until 9L).map { listener.hear(window(it), it, 0, voice) != null }
        assertEquals(listOf(true, true, false, true, true, false, false, false, false), given)
        assertEquals("算出来的数不正常", listener.retired)
        assertEquals("停用以后不再去算", 4, ear.heard.size)
        assertEquals(3, listener.resets(EarReset.BROKEN))
        assertTrue(listener.describe(), listener.describe().contains("已换回原来的：算出来的数不正常"))

        val shaky = listener(Ledger { if (it % 3 == 2) StreamEar.FAILED else 1_000 })
        for (hop in 0L until 9L) shaky.hear(window(hop), hop, 0, voice)
        assertEquals("零零星星坏三次也不用了", "好几步算不成", shaky.retired)
    }

    @Test fun threeSlowStepsInARowRetireTheEar() {
        val voice = Any()
        val almost = listener(Ledger { if (it % 3 == 2) 1_000 else 260_000 })
        for (hop in 0L until 12L) assertNotNull(almost.hear(window(hop), hop, 0, voice))
        assertNull("没有连着三次", almost.retired)
        val cut = listener(Ledger { if (it == 2) StreamEar.FAILED else 240_001 })
        for (hop in 0L until 5L) cut.hear(window(hop), hop, 0, voice)
        assertNull("中间坏了一次，慢的要重新数", cut.retired)
        cut.hear(window(5), 5, 0, voice)
        assertNotNull(cut.retired)
        val slow = listener(Ledger { 240_001 })
        val given = (0L until 5L).map { slow.hear(window(it), it, 0, voice) != null }
        assertEquals("算出来的这几段照用，之后才换", listOf(true, true, true, false, false), given)
        assertEquals(1, slow.resets(EarReset.SLOW))
        assertTrue(checkNotNull(slow.retired).contains("240 ms"))
    }

    /** 试算就超时的，开始变声之前就说出来；只对照时两边都要算，只给一半的时间。 */
    @Test fun aSlowTrialIsKnownBeforeAnySoundAndComparingGetsHalfTheTime() {
        fun after(trialUs: Int, beside: Boolean) = StreamListener(Ledger(), EarTrial(null, blank, trialUs), beside = beside).tooSlow
        assertNull(after(240_000, beside = false))
        assertEquals("试算一步要 241 ms，超过 240 ms", after(241_000, beside = false))
        assertNull(after(120_000, beside = true))
        assertEquals("试算一步要 121 ms，超过 120 ms", after(121_000, beside = true))

        val voice = Any()
        val comparing = StreamListener(Ledger { 130_000 }, EarTrial(null, blank, 1_000), beside = true)
        for (hop in 0L until 3L) comparing.hear(window(hop), hop, 0, voice)
        assertTrue("变声中也按一半算", checkNotNull(comparing.retired).contains("120 ms"))
        val alone = listener(Ledger { 130_000 })
        for (hop in 0L until 9L) assertNotNull(alone.hear(window(hop), hop, 0, voice))
        assertNull(alone.retired)
    }

    /** C++ 里真算出 NaN：那一段还给原来的耳朵，下一段从干净的状态接着听。 */
    @Test fun aRealNotANumberNeverReachesTheVoice() {
        val ear = StreamEar.open(model(extra = "nan 3"), 2, library())
        listener(ear).use { listener ->
            val voice = Any()
            val given = (0L until 6L).map { hop -> listener.hear(voiced(hop), hop, 0, voice)?.also { rows -> assertTrue(rows.all { it.isFinite() }) } != null }
            assertEquals(listOf(true, true, false, true, true, true), given)
            assertNull(listener.retired)
            assertEquals(1, listener.resets(EarReset.BROKEN))
        }
    }

    @Test fun onlyTheStandardTierAndWideVoicesQualify() {
        for (tier in NativeEngineConfig.Tier.entries) assertEquals(tier.name, tier == NativeEngineConfig.Tier.STANDARD, StreamListener.unfit(tier, 768) == null)
        assertTrue(checkNotNull(StreamListener.unfit(NativeEngineConfig.Tier.STANDARD, 256)).contains("256"))
        assertEquals("没选过、选了不认得的，都是关", StreamEarMode.OFF, StreamEarMode.of(null))
        assertEquals(StreamEarMode.OFF, StreamEarMode.of("on"))
        for (mode in StreamEarMode.entries) assertEquals(mode, StreamEarMode.of(mode.key))
    }

    // ===== 打开 =====

    @Test fun modelsThatDoNotFitAreRefusedWithAReason() {
        fun refused(model: File, library: String = library()) = checkNotNull(assertThrows(NativeEngineException::class.java) { StreamEar.open(model, 2, library).close() }.message)
        fun text(body: String) = folder.newFile().apply { writeText(body) }
        assertTrue(refused(File(folder.root, "没有.onnx")).contains("没有这个文件"))
        assertTrue(refused(text("坏的")).contains("模型打不开"))
        assertTrue(refused(text("in audio float 1,4800\nout feat float 1,15,768\n")).contains("[1,4880]"))
        assertTrue(refused(text("in audio float 1,4880\nout feat float 1,14,768\n")).contains("[1,15,768]"))
        assertTrue(refused(text("in audio float 1,4880\nin 状态 float 1,-1\nout feat float 1,15,768\nout 新状态 float 1,-1\n")).contains("状态"))
        assertTrue(refused(model(), "libno-such-runtime.so").contains("ONNX Runtime 打不开"))
    }

    // ===== T-228：正式发布的那一份，和自己练的 =====

    /** 发布页上那份 v6 的 28 个输入、28 个输出，名字、类型、长度、先后都照抄。 */
    private fun released(): List<String> {
        val kv = (0..11).flatMap { listOf("k_$it", "v_$it") }
        return listOf("in source float 1,4880", "in conv_cache float 1,640", "in pos_cache float 1,64,768", "in past_length int64 1") +
            kv.map { "in past_$it float 1,12,99,64" } +
            listOf("out feat float 1,15,768", "out next_conv_cache float 1,640 conv_cache", "out next_pos_cache float 1,64,768 pos_cache", "out next_past_length int64 1 past_length") +
            kv.map { "out next_$it float 1,12,99,64 past_$it" }
    }

    /** 套上真 .onnx 的外壳：导入时先查是不是模型文件，再拿去算。 */
    private fun wrapped(lines: List<String>): ByteArray {
        val body = ("\n" + lines.joinToString("\n") + "\n").padEnd(2_000, '\n').toByteArray()
        val length = ArrayList<Byte>()
        var rest = body.size
        while (rest >= 0x80) { length += ((rest and 0x7f) or 0x80).toByte(); rest = rest ushr 7 }
        length += rest.toByte()
        return byteArrayOf(0x08, 0x08, 0x3a, 0x02, 0x08, 0x00, 0x12) + length.toByteArray() + body
    }

    /** 正式版的接口原样走一遍：二十七对状态全配得上，试算能过，连着听和清零以后都对。 */
    @Test fun theReleasedModelsInputsAndOutputsAllPairUp() {
        val file = folder.newFile().apply { writeBytes(wrapped(released())) }
        assertNull(StreamListener.fileProblem(file, load = {}, library = library()))
        val cold = FloatArray(StreamEar.ROWS * StreamEar.WIDTH)
        StreamEar.open(file, 2, library()).use { it.step(voiced(0), StreamListener.AUDIO_AT, cold, 0) }
        StreamListener.open(file, 2, load = {}, library = library()).use { listener ->
            assertTrue(listener.describe(), listener.describe().startsWith("27 对状态，7.2 MB × 2"))
            val voice = Any()
            fun tail(flat: FloatArray?) = checkNotNull(flat).copyOfRange((StreamListener.ROWS - StreamEar.ROWS) * StreamEar.WIDTH, flat.size)
            assertArrayEquals("试算过后和刚打开时一样", cold, tail(listener.hear(voiced(0), 0, 0, voice)), 0f)
            for (hop in 1L until 12L) assertFalse("第 $hop 步带着前面的记忆", cold.contentEquals(tail(listener.hear(voiced(0), hop, 0, voice))))
            listener.skipped(EarReset.QUIET)
            assertArrayEquals("停顿以后从头开始", cold, tail(listener.hear(voiced(0), 20, 0, voice)), 0f)
            assertNull(listener.retired)
        }
    }

    /** 从手机里选一份自己练的：真的经过 C++ 那五条和试算。合格就装，不合格说出是哪一条，装着的那份不动。 */
    @Test fun importingYourOwnEarRunsTheRealChecks() {
        val root = folder.newFolder()
        val kind = NativeBaseModels.Kind.STREAM_EAR
        val store = NativeModelStore()
        fun bring(lines: List<String>) = NativeBaseModels.installFromStream(root, kind, wrapped(lines).inputStream()) { StreamListener.fileProblem(it, load = {}, library = library()) }
        // 名字和层数都不同，约定照守，就能用。
        val mine = listOf(
            "in audio float 1,4880", "in k_0_in float 1,8,50,96", "in v_0_in float 1,8,50,96", "in conv_cache float 1,640",
            "out feat float 1,15,768", "out k_0_out float 1,8,50,96 k_0_in", "out v_0_out float 1,8,50,96 v_0_in", "out new_conv_cache float 1,640 conv_cache",
        )
        bring(mine)
        assertArrayEquals(wrapped(mine), checkNotNull(store.resolveStreamEar(root)).readBytes())

        fun without(name: String) = released().filterNot { it.split(' ')[1] == name }
        fun swap(from: String, to: String) = released().map { it.replace(from, to) }
        val bad = mapOf(
            "一步吃的不是 4,880 个样本" to (swap("source float 1,4880", "source float 1,4800") to "[1,4880]"),
            "一步吐的不是十五行" to (swap("feat float 1,15,768", "feat float 1,16,768") to "[1,15,768]"),
            "状态会越来越长" to (swap("1,12,99,64", "1,12,-1,64") to "长度不固定"),
            "只进不出" to (without("next_pos_cache") to "只进不出"),
            "只出不进" to (without("past_length") to "没有对应的输入"),
            "一个状态都没有" to (listOf("in source float 1,4880", "out feat float 1,15,768") to "不是流式模型"),
            "试算时算出来的不是数" to (released() + "nan 4" to "算不出来"),
        )
        for ((what, case) in bad) {
            val said = assertThrows(what, IllegalArgumentException::class.java) { bring(case.first) }.message.orEmpty()
            assertTrue("$what：$said", said.contains(case.second))
            assertArrayEquals("$what，原来那份还在", wrapped(mine), checkNotNull(store.resolveStreamEar(root)).readBytes())
        }
        bring(released())
        assertArrayEquals("合格的顶替上去", wrapped(released()), checkNotNull(store.resolveStreamEar(root)).readBytes())
        assertEquals(listOf(kind.targetName), NativeModelStore.nativeModelsDir(root).list().orEmpty().toList())
    }

    /** 换了一份模型，上次量的用时就不算数了：在同一个位置换上一份同样大小的也认得出来。 */
    @Test fun aDifferentEarIsTimedAgainEvenWhenItWeighsTheSame() {
        val file = folder.newFile()
        fun installed(bytes: ByteArray) = StreamListener.origin(NativeBaseModels.digestOf(file.apply { writeBytes(bytes) }))
        val first = ByteArray(4_096) { it.toByte() }
        val second = first.copyOf().also { it[2_000] = 1 }
        val mine = installed(first)
        val saved = DeviceTierAutoTuner.rememberFit("phone/ear-live-$mine", 180)
        val later = installed(second)
        val official = StreamListener.origin(NativeBaseModels.Kind.STREAM_EAR.sha256)
        assertEquals("官方版", official)
        for (other in listOf(later, official)) assertNull(other, DeviceTierAutoTuner.recallFit(saved, "phone/ear-live-$other"))
        assertEquals("换回原来那份，用时还算数", 180L, DeviceTierAutoTuner.recallFit(saved, "phone/ear-live-${installed(first)}"))
    }

    @Test fun theTrialCatchesModelsWhoseStateDoesNothing() {
        StreamEar.open(model(), 2, library()).use { ear ->
            val trial = EarTrial.of(ear)
            assertNull(trial.problem)
            assertEquals(StreamEar.WIDTH, trial.blank.size)
            assertFalse("试完是干净的", ear.reset())
            assertTrue(ear.facts(), ear.facts().startsWith("5 对状态"))
        }
        fun problem(ear: SteppingEar) = checkNotNull(EarTrial.of(ear).problem)
        fun fake(fill: (Int, FloatArray, Int) -> Int) = object : SteppingEar {
            private var n = 0
            override fun step(pcm: FloatArray, from: Int, out: FloatArray, to: Int) = fill(n++, out, to)
            override fun reset() = true
            override fun close() = Unit
        }
        assertTrue(problem(fake { _, _, _ -> StreamEar.FAILED }).contains("静音"))
        assertTrue(problem(fake { n, out, _ -> out.indices.forEach { out[it] = it.toFloat() }; if (n == 4) StreamEar.NOT_FINITE else 1 }).contains("第 3 步"))
        assertTrue(problem(fake { _, out, _ -> out.fill(1f); 1 }).contains("同一个数"))
        assertTrue(problem(fake { _, out, _ -> out.indices.forEach { out[it] = it.toFloat() }; 1 }).contains("没接上"))
        assertTrue(problem(fake { n, out, _ -> out.indices.forEach { out[it] = it.toFloat() + n }; 1 }).contains("清零以后"))
        StreamEar.open(model(extra = "nan 4"), 2, library()).use { assertNotNull(EarTrial.of(it).problem) }
    }

    /** 开始变声前量用时：真算一步，算完是干净的，也不留在后来的五十行里。 */
    @Test fun rehearsingLeavesNoTrace() {
        val ear = Ledger()
        val listener = listener(ear)
        listener.rehearse()
        assertEquals(1, ear.heard.size)
        assertFalse(ear.dirty)
        val first = rowsOf(checkNotNull(listener.hear(window(40), 40, 0, Any())))
        for (r in 0 until StreamListener.ROWS - StreamEar.ROWS) assertEquals("第 $r 行", -7f, first[r], 0f)
        assertEquals(0, EarReset.entries.sumOf { listener.resets(it) })
        assertThrows(NativeEngineException::class.java) { listener(Ledger { StreamEar.FAILED }).rehearse() }
    }

    // ===== 线程和内存 =====

    /** 正听着的时候别的线程来关：那一步算完才放，之后每一步都老老实实说算不成。 */
    @Test(timeout = 120_000) fun closingWhileListeningIsSafe() {
        val model = model()
        repeat(20) {
            val ear = StreamEar.open(model, 1, library())
            val steps = AtomicInteger()
            val stop = AtomicBoolean()
            val odd = AtomicInteger()
            val thread = Thread {
                val out = FloatArray(StreamEar.ROWS * StreamEar.WIDTH)
                val pcm = voiced(1)
                while (!stop.get()) {
                    val result = ear.step(pcm, 0, out, 0)
                    if (result < 0 && result != StreamEar.FAILED) odd.incrementAndGet()
                    steps.incrementAndGet()
                }
            }.apply { isDaemon = true; start() }
            while (steps.get() < 3) Thread.sleep(1)
            ear.close()
            ear.close()
            val after = steps.get()
            while (steps.get() < after + 2) Thread.sleep(1)
            stop.set(true)
            thread.join(20_000)
            assertFalse(thread.isAlive)
            assertEquals(0, odd.get())
            assertFalse("关了以后没什么可清", ear.reset())
        }
    }

    @Test fun wrongArgumentsAreRefusedUntouched() {
        val ear = StreamEar.open(model(), 1, library())
        ear.use {
            val out = FloatArray(StreamEar.ROWS * StreamEar.WIDTH) { 5f }
            for ((size, from, to) in listOf(Triple(4_879, 0, 0), Triple(4_880, 1, 0), Triple(4_880, -1, 0), Triple(4_880, 0, 1), Triple(4_880, 0, -1), Triple(4_880, Int.MAX_VALUE, 0))) {
                assertEquals(WhaleHotPath.REJECTED, ear.step(FloatArray(size), from, out, to))
            }
            assertTrue(out.all { it == 5f })
            assertFalse("一步都没有算", ear.reset())
        }
    }

    @Test fun listeningAllocatesNothing() {
        listener(StreamEar.open(model(), 2, library())).use { listener ->
            val voice = Any()
            val windows = List(4) { voiced(it.toLong()) }
            var hop = 0L
            fun next() = checkNotNull(listener.hear(windows[(hop % 4).toInt()], hop, 0, voice)).also { hop++ }
            repeat(30) { HotPathSignals.allocatedBytes(); next() }
            val before = HotPathSignals.allocatedBytes()
            repeat(40) { next() }
            val each = (HotPathSignals.allocatedBytes() - before) / 40
            assertTrue("每段分配 $each 字节", each < 16)
            listener.beside(next().copyOf())
            assertTrue(listener.describe(), listener.describe().contains("和原来的像 1.000，末尾 40 ms 1.000"))
        }
    }

    // ===== 主机检查器 =====

    @Test fun sanitizersPass() {
        val (exit, log) = HostNativeBuild.runSanitizedStreamEarSelfTest()
        assertEquals("ASan / UBSan / LSan 自测：\n$log", 0, exit)
        assertTrue(log, log.contains("ear selftest OK"))
        val (raced, race) = HostNativeBuild.runStreamEarRaceCheck()
        assertEquals("ThreadSanitizer：\n$race", 0, raced)
        assertTrue(race, race.contains("ear race OK"))
        val (counted, count) = HostNativeBuild.runStreamEarAllocationCount()
        assertEquals(count, 0, counted)
        assertTrue(count, count.contains("ear allocations and frees in 200 steps: 0"))
        val (timed, cost) = HostNativeBuild.runStreamEarBench()
        assertEquals(cost, 0, timed)
        HostNativeBuild.note("[T-227] ${log.trim()}\n${race.trim()}\n${count.trim()}\nCI 主机上除去模型本身：${cost.trim()}")
    }

    private fun library(): String = HostNativeBuild.mockRuntime

    private fun voiced(hop: Long) = FloatArray(StreamListener.WINDOW) { (0.3 * sin(0.017 * (hop * StreamEar.HOP + it))).toFloat() }

    /** 两层的小模型：K / V 各两对，加一份卷积缓存。 */
    private fun model(extra: String = ""): File = folder.newFile().apply {
        val inputs = listOf("conv_cache float 1,640") + (0..1).flatMap { listOf("k_${it}_in float 1,12,50,64", "v_${it}_in float 1,12,50,64") }
        val outputs = listOf("new_conv_cache float 1,640 conv_cache") + (1 downTo 0).flatMap { listOf("v_${it}_out float 1,12,50,64 v_${it}_in", "k_${it}_out float 1,12,50,64 k_${it}_in") }
        writeText("in audio float 1,4880\n" + inputs.joinToString("") { "in $it\n" } + "out feat float 1,15,768\n" + outputs.joinToString("") { "out $it\n" } + extra + "\n")
    }
}
