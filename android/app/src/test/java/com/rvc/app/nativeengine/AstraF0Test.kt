/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.VoiceCalibrationF0
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-218：AstraF0 的前端、解码和对齐。黄金值是另用 numpy 双精度按 torchaudio 的公式独立算的，不是从这份实现里抄的。
 * 单测机上没有推理库，模型本身在这里用假的顶替，只验证它前后的那些事。
 */
class AstraF0Test {
    /** 220 Hz + 1330.5 Hz + 固定种子的噪声。 */
    private fun signal(n: Int): FloatArray {
        var x = 12345L
        return FloatArray(n) { i ->
            x = (x * 1103515245L + 12345L) and 0x7fffffffL
            (0.2 * sin(2 * PI * 220 * i / 16_000) + 0.1 * sin(2 * PI * 1330.5 * i / 16_000) + 0.02 * (x / 1073741824.0 - 1)).toFloat()
        }
    }

    private fun mel(pcm: FloatArray): Pair<FloatArray, Int> {
        val frames = AstraF0.frames(pcm.size)
        val out = FloatArray(AstraF0.MELS * frames)
        assertEquals(frames, AstraMel().logMel(pcm, out, frames))
        return out to frames
    }

    // ===== 前端 =====

    @Test fun theSpectrumMatchesTheReferenceNumbers() {
        val (mel, frames) = mel(signal(16_320))
        assertEquals("1.02 秒正好 103 帧", 103, frames)
        val at = intArrayOf(0, 1, 50, 101, 102)
        val want = mapOf(
            0 to floatArrayOf(-1.1175f, -1.3734f, -4.9253f, -1.7982f, -1.5539f),
            1 to floatArrayOf(-1.0380f, -1.2885f, -4.2519f, -1.6802f, -1.4314f),
            5 to floatArrayOf(-0.3786f, -0.6176f, -4.6497f, -0.9879f, -0.7492f),
            20 to floatArrayOf(-2.7882f, -3.0109f, -4.6280f, -2.7431f, -2.4983f),
            40 to floatArrayOf(-2.9141f, -3.1328f, -4.7464f, -3.0596f, -2.8134f),
            64 to floatArrayOf(-2.9730f, -3.2011f, -4.0225f, -3.5238f, -3.2916f),
            90 to floatArrayOf(-4.5441f, -4.3890f, -4.4711f, -3.9347f, -3.9753f),
            110 to floatArrayOf(-4.2163f, -4.0220f, -4.2493f, -4.7180f, -4.8091f),
            127 to floatArrayOf(-4.5655f, -4.3187f, -4.5170f, -4.5467f, -4.7824f),
        )
        for ((m, row) in want) assertArrayEquals("第 $m 个频带", row, FloatArray(at.size) { mel[m * frames + at[it]] }, 2e-4f)
        assertEquals("全表平均", -4.16349, mel.average(), 1e-4)
        assertEquals(-6.2946f, mel.min(), 2e-4f)
        assertEquals(0.8554f, mel.max(), 2e-4f)
    }

    /** 全零也不是负无穷：幅度和梅尔两处各有一个下限。 */
    @Test fun silenceStaysFiniteAndExact() {
        val (mel, frames) = mel(FloatArray(16_320))
        assertArrayEquals(floatArrayOf(-9.64924f, -9.67494f, -9.65719f), floatArrayOf(mel[0], mel[64 * frames], mel[127 * frames]), 1e-4f)
        assertTrue(mel.all { it.isFinite() })
        for (m in 0 until AstraF0.MELS) for (f in 1 until frames) assertEquals("每一帧都一样", mel[m * frames], mel[m * frames + f], 0f)
    }

    /** 不到 513 个样本的先在后面补零再镜像，帧数照原来的长度算。 */
    @Test fun aVeryShortClipKeepsItsOwnFrameCount() {
        val (mel, frames) = mel(signal(300))
        assertEquals(2, frames)
        val got = intArrayOf(0, 20, 64, 127).flatMap { m -> listOf(mel[m * frames], mel[m * frames + 1]) }.toFloatArray()
        assertArrayEquals(floatArrayOf(-1.1585f, -1.3764f, -2.7130f, -2.7313f, -2.9709f, -3.2078f, -4.6403f, -4.5400f), got, 2e-4f)
        for (n in listOf(1, 159, 160, 512, 513, 514)) {
            val (some, count) = mel(signal(n))
            assertEquals("$n 个样本", n / 160 + 1, count)
            assertTrue("$n 个样本", some.all { it.isFinite() })
        }
    }

    /** 第 j 帧的中心在第 160j 个样本，奇数帧、偶数帧都是：两帧拼着算不能串。 */
    @Test fun everyFrameIsCentredOnItsOwnSample() {
        for (centre in listOf(0, 1, 2, 17, 50, 101, 102)) {
            val (mel, frames) = mel(FloatArray(16_320).also { it[(centre * 160).coerceAtMost(it.size - 1)] = 0.5f })
            val loudness = FloatArray(frames) { f -> (0 until AstraF0.MELS).sumOf { m -> mel[m * frames + f].toDouble() }.toFloat() }
            assertEquals(centre, loudness.indices.maxBy { loudness[it] })
            if (centre in 5..97) for (d in 1..3) assertEquals("两边对称", loudness[centre - d], loudness[centre + d], 1e-2f)
        }
    }

    /** 起始频率不同，低频差得很远：拿 FCPE 的谱去喂 AstraF0，音高一定是错的。FCPE 自己的谱要和以前一样。 */
    @Test fun theTwoFrontEndsAreNotInterchangeable() {
        val pcm = signal(16_320)
        val fcpe = FcpeMel.logMel(pcm)
        val at = listOf(0 to 0, 0 to 20, 0 to 64, 0 to 127, 50 to 0, 50 to 20, 50 to 64, 50 to 127, 101 to 0, 101 to 20, 101 to 64, 101 to 127)
        assertArrayEquals(
            "FCPE 的谱不受这次改动影响",
            floatArrayOf(-1.3066f, -2.8604f, -2.9053f, -4.4621f, -5.0200f, -4.4537f, -3.9653f, -4.4749f, -1.8538f, -2.4774f, -3.1668f, -4.6937f),
            FloatArray(at.size) { fcpe[at[it].first * FcpeMel.N_MELS + at[it].second] }, 2e-4f,
        )
        val (mel, frames) = mel(pcm)
        val gap = (0 until 40).maxOf { m -> abs(mel[m * frames + 50] - fcpe[50 * FcpeMel.N_MELS + m]) }
        assertTrue("低频最多差 $gap", gap > 0.5f)
    }

    // ===== 解码 =====

    private fun row(vararg spots: Pair<Int, Float>) = FloatArray(AstraF0.BINS) { -12f }.also { for ((bin, v) in spots) it[bin] = v }

    private fun decode(logits: FloatArray): Pair<Float, Float> {
        val hz = FloatArray(1)
        val peak = FloatArray(1)
        AstraDecode.row(logits, 0, hz, peak, 0)
        return hz[0] to peak[0]
    }

    @Test fun decodingMatchesTheReferenceNumbers() {
        val cases = listOf(
            Triple(row(97 to -3f, 98 to -1f, 99 to 1.5f, 100 to 3f, 101 to 2f, 102 to -0.5f, 103 to -2f, 105 to 2.9f), 102.658302, 0.95257413),
            // 靠着两头：表外的格子不算，也不拿最边上的去补。
            Triple(row(0 to 2f, 1 to 1f, 2 to -1f), 32.953018, 0.88079709),
            Triple(row(359 to 1f, 358 to 0.5f, 355 to -1f), 1952.018505, 0.73105860),
            // 一样高的取低的那个。
            Triple(row(120 to 1.25f, 200 to 1.25f), 128.798647, 0.77729988),
            // 分数再大，概率到顶也就是 1：还是取低的那个，不是分数最大的那个。
            Triple(row(150 to 20f, 151 to 40f, 152 to 30f), 183.532702, 1.0),
        )
        for ((logits, hz, peak) in cases) {
            val got = decode(logits)
            assertEquals(hz, got.first.toDouble(), hz * 1e-6)
            assertEquals(peak, got.second.toDouble(), 1e-7)
        }
    }

    @Test fun onlyAbove006CountsAsVoiced() {
        val edge = -2.751535f
        assertEquals("差一点：清音，但概率照样报", 0f, decode(row(180 to edge - 0.001f)).first, 0f)
        assertTrue(decode(row(180 to edge - 0.001f)).second in 0.0599f..0.06f)
        assertTrue(decode(row(180 to edge + 0.001f)).first > 0f)
        assertEquals("全是很低的分", 0f, decode(row()).first, 0f)
    }

    @Test fun oneBadNumberSpoilsTheWholeWindow() {
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val pitch = AstraPitch { _, logits -> logits.fill(-12f); logits[102 * AstraF0.BINS + 359] = bad }
            assertThrows(IllegalStateException::class.java) { pitch.window(FloatArray(16_320)) }
            assertThrows("校准只取中间那几帧，两头坏了也不能信", IllegalStateException::class.java) { pitch.whole(FloatArray(16_320)) }
        }
    }

    // ===== 一窗 =====

    @Test fun aWindowIsExactlyOneHundredAndThreeFrames() {
        val pitch = AstraPitch { _, logits -> logits.fill(-12f) }
        for (n in listOf(0, 16_159, 16_480, 32_000)) assertThrows(IllegalArgumentException::class.java) { pitch.window(FloatArray(n)) }
        assertEquals(103, pitch.window(FloatArray(NativeRvcEngine.HUBERT_IN)).size)
    }

    @Test fun aWindowAllocatesNothing() {
        val pitch = AstraPitch { mel, logits -> for (i in logits.indices) logits[i] = mel[i % mel.size] }
        val pcm = signal(16_320)
        repeat(30) { HotPathSignals.allocatedBytes() }
        repeat(20) { pitch.window(pcm) }
        val before = HotPathSignals.allocatedBytes()
        val started = System.nanoTime()
        repeat(40) { pitch.window(pcm) }
        val us = (System.nanoTime() - started) / 40 / 1_000
        val each = (HotPathSignals.allocatedBytes() - before) / 40
        HostNativeBuild.note("[T-218] AstraF0 前端加解码每窗 $us 微秒，分配 $each 字节（CI 主机 JVM，不含模型，不代表手机）")
        assertTrue("每窗分配 $each 字节", each < 16)
    }

    /**
     * F2：窗口一步步往前走，每一段真正播出的那几帧，频率和概率都必须是模型在那一刻说的，一帧不差。
     * 音高核的第 0 帧比 HuBERT 早一帧，所以第 i 帧取第 i + 1 个，全程只在这一处错开。
     */
    @Test fun whatIsPlayedIsWhatTheModelSaidAtThatMoment() {
        val patterns: Map<String, (Int) -> FloatArray> = mapOf(
            "一直没有声音" to { _ -> row() },
            "台阶" to { a -> if (a / 37 % 2 == 0) row(100 to 2f) else row(220 to 1f) },
            "滑音" to { a -> row(60 + a % 240 to 1.5f, 61 + a % 240 to 0.5f + (a % 7) * 0.1f) },
            "一帧有一帧没有" to { a -> if (a % 2 == 0) row(150 to 0.3f) else row(150 to -4f) },
        )
        for (tier in NativeEngineConfig.Tier.entries) for ((name, said) in patterns) {
            var start = 0
            val pitch = AstraPitch { _, logits -> for (f in 0 until AstraF0.FRAMES) said(start + f).copyInto(logits, f * AstraF0.BINS) }
            val track = F0Track(NativeRvcEngine.T)
            val pcm = FloatArray(NativeRvcEngine.HUBERT_IN)
            repeat(6) { block ->
                start = block * tier.block
                track.fill(pitch.window(pcm), pitch.peak, AstraF0.FRAMES, AstraF0.THRESHOLD, F0Core.ASTRA.id)
                for (i in tier.emittedStart until tier.emittedStart + tier.block) {
                    val (hz, peak) = decode(said(start + i + 1))
                    assertEquals("${tier.name} $name 第 $block 段第 $i 帧", hz, track.hz[i], 0f)
                    assertEquals("${tier.name} $name 第 $block 段第 $i 帧", peak, track.peak[i], 0f)
                }
            }
            assertEquals("同一个核，前后算连着的", 1L, track.epoch)
        }
    }

    // ===== 整段录音 =====

    /** 每帧只看自己那一列谱的假模型：整段切着算，必须和不切一模一样，多长都行。 */
    @Test fun aLongRecordingKeepsEveryFrameInPlace() {
        fun said(column: (Int) -> Float): FloatArray {
            val loudest = (0 until AstraF0.MELS).maxBy(column)
            return row(40 + loudest * 2 to column(loudest) + 9f)
        }
        for (n in listOf(80, 160 * 50, 160 * 51 - 1, 160 * 51, 160 * 102, 160 * 103, 40_000)) {
            val pcm = signal(n)
            val (mel, frames) = mel(pcm)
            var windows = 0
            val got = AstraPitch { window, logits ->
                windows++
                for (f in 0 until AstraF0.FRAMES) said { m -> window[m * AstraF0.FRAMES + f] }.copyInto(logits, f * AstraF0.BINS)
            }.whole(pcm)
            assertArrayEquals("$n 个样本", FloatArray(frames) { f -> decode(said { m -> mel[m * frames + f] }).first }, got, 0f)
            assertEquals("每窗只取中间 51 帧", (frames + 50) / 51, windows)
        }
    }

    @Test fun bothEndsOfARecordingAreCarriedOutwards() {
        val pcm = signal(160 * 60)
        val (mel, frames) = mel(pcm)
        val seen = ArrayList<FloatArray>()
        AstraPitch { window, logits -> seen += window.copyOf(); logits.fill(-12f) }.whole(pcm)
        assertEquals(2, seen.size)
        for (m in listOf(0, 64, 127)) {
            for (c in 0..26) assertEquals("开头重复第一帧", mel[m * frames], seen[0][m * 103 + c], 0f)
            assertEquals(mel[m * frames + 1], seen[0][m * 103 + 27], 0f)
            for (c in 35 until 103) assertEquals("结尾重复最后一帧", mel[m * frames + frames - 1], seen[1][m * 103 + c], 0f)
        }
    }

    // ===== 装前自检 =====

    @Test fun aModelIsOnlyTurnedAwayWhenItCannotCompute() {
        val fine = AstraNet { mel, logits ->
            for (f in 0 until AstraF0.FRAMES) for (b in 0 until AstraF0.BINS) logits[f * AstraF0.BINS + b] = mel[(b % AstraF0.MELS) * AstraF0.FRAMES + f]
        }
        var heard = -1f
        assertNull(AstraCheck.problem(fine) { heard = it })
        assertTrue("听成多少只记日志，不拿来卡人", heard >= 0f)
        assertNotNull("怎么喂都一个样", AstraCheck.problem({ _, logits -> logits.fill(0f) }))
        assertNotNull("算出来不是数", AstraCheck.problem({ _, logits -> logits.fill(Float.NaN) }))
        assertNotNull("一跑就错", AstraCheck.problem({ _, _ -> throw IllegalStateException("算子不支持") }))
        val onlySound = AstraNet { mel, logits -> if (mel[0] > -9f || mel[20 * 103] > -9f) throw IllegalStateException("x") else logits.fill(-12f) }
        assertTrue("两段都要算", AstraCheck.problem(onlySound).orEmpty().contains("有声音的一段"))
    }

    // ===== 校准 =====

    @Test fun calibrationWalksTheSameListAndEndsWithAutocorrelation() {
        val pcm = signal(16_000)
        val list = listOf(F0Core.ASTRA, F0Core.FCPE, F0Core.RMVPE)
        val asked = ArrayList<F0Core>()
        fun go(answer: (F0Core) -> FloatArray) = VoiceCalibrationF0.estimate(pcm, list) { asked += it; answer(it) }
        assertEquals(F0Core.ASTRA, go { floatArrayOf(200f, 0f) }.core)
        assertEquals("第一个行就不再问", listOf(F0Core.ASTRA), asked)
        assertEquals("坏的、不是数的、空的都跳过", F0Core.RMVPE, go {
            when (it) {
                F0Core.ASTRA -> throw IllegalStateException("打不开")
                F0Core.FCPE -> floatArrayOf(200f, Float.NaN)
                F0Core.RMVPE -> floatArrayOf(180f)
            }
        }.core)
        val none = go { FloatArray(0) }
        assertNull(none.core)
        assertFalse("一个模型都没有也测得出来", none.frames.isEmpty())
        assertNull(VoiceCalibrationF0.estimate(pcm, emptyList()) { error("不该问") }.core)
    }
}
