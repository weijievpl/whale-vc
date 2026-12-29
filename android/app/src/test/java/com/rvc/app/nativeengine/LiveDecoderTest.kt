/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.InputSpscRing
import com.rvc.app.nativeengine.NativeEngineConfig.Tier
import com.rvc.app.pthimport.DecoderPack
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

/** T-189：出货的 C++ 声码器按实时引擎的节奏一块一块喂：接得上时和整段算的一样，断过就和全新的声码器一个字节都不差。 */
class LiveDecoderTest {
    @get:Rule val folder = TemporaryFolder()
    private val shape = DecoderFixtures.small("v2_40k")
    private val pack by lazy { packed(DecoderFixtures.weights("v2_40k", shape)) }
    private val total = 6 * 50 + NativeRvcEngine.T
    private val z = java.util.Random(11).let { r -> FloatArray(shape.features * total) { r.nextGaussian().toFloat() } }
    private val pitch = FloatArray(total) { if (it % 47 > 40) 0f else (210 + 70 * Math.sin(it * 0.21)).toFloat() }

    @Before fun attachNative() = HostNativeBuild.loadDecoder()

    private fun packed(weights: Map<String, OnnxReference.Tensor>): DecoderPack.Opened {
        val file = folder.newFile()
        val pack = DecoderPack(shape, file)
        for ((name, t) in weights) pack.offer(name, FloatArray(t.v.size) { t.v[it].toFloat() }, t.dims.toList())
        pack.finish(DecoderFixtures.resampler("v2_40k"))
        return DecoderPack.open(file)!!
    }

    private fun direct(values: FloatArray): ByteBuffer =
        ByteBuffer.allocateDirect(4 * values.size).order(ByteOrder.nativeOrder()).also { it.asFloatBuffer().put(values) }

    /** 和 ORT 1.22 的 `OnnxTensor.getByteBuffer()` 一样：普通内存里的一份拷贝，JNI 拿不到地址。 */
    private fun fromOrt(values: FloatArray): ByteBuffer =
        ByteBuffer.allocate(4 * values.size).order(ByteOrder.nativeOrder()).also { it.asFloatBuffer().put(values) }

    private fun decoder(tier: Tier, given: Int = tier.len, kind: Int = DecoderNative.FLOAT, pack: DecoderPack.Opened = this.pack) =
        SpanDecoder(NativeDecoder.open(pack, tier.len, 2, kind), tier, given)

    /** 第 [hop] 段录音进来时，前半张图会给出的特征和这个窗口的音高。 */
    private inner class Window(val tier: Tier, val given: Int, val hop: Long) {
        private val from = (hop * tier.block).toInt()
        val pitchf = pitch.copyOfRange(from, from + NativeRvcEngine.T)
        val features = fromOrt(FloatArray(shape.features * given) { i ->
            z[(i / given) * total + from + NativeRvcEngine.T - given + i % given]
        })
    }

    private fun SpanDecoder.take(w: Window, stream: Long, carry: PhaseCarry): FloatArray {
        decode(w.features, w.pitchf, w.hop, stream, carry)
        val at = (w.tier.emittedStart - (NativeRvcEngine.T - w.tier.len)) * NativeRvcEngine.UPP
        return wave.copyOfRange(at, wave.size)
    }

    private fun match(want: FloatArray, got: FloatArray, frames: Int): Double {
        var signal = 0.0
        var error = 0.0
        for (i in 0 until frames * NativeRvcEngine.UPP) { signal += want[i].toDouble() * want[i]; error += (want[i] - got[i]).toDouble().let { it * it } }
        return 10 * Math.log10(signal / error)
    }

    /**
     * 上一块只多看了 5 到 10 帧，接缝前那几帧的中间结果本来就和看得全时差一点，所以不会逐位相同；
     * 看得全时能到 120 dB 以上，由 C++ 自测守着。这里守的是真实窗口下仍远高于半精度自己的误差。
     * 标准档和省电档从播出的第一帧解起，不留历史就对不上；另外两档本来就多解 5 帧再丢掉，从头算也接得住。
     */
    @Test fun blocksThatFollowOneAnotherSoundLikeOneLongTake() {
        val before = 29
        val longest = 64
        val all = direct(z)
        for ((tier, given) in listOf(Tier.STANDARD to 35, Tier.STANDARD to 55, Tier.POWER_SAVE to 55, Tier.ADVANCED to 35, Tier.LONG_CONTEXT to 55)) {
            // 播出的最后二十帧看不到后文，和整段算本来就不同；要查的是接缝之后。
            val sure = minOf(15, NativeRvcEngine.T - tier.emittedStart - 20)
            val carry = PhaseCarry()
            var worst = Double.MAX_VALUE
            var bestAlone = -Double.MAX_VALUE
            decoder(tier, given).use { live ->
                NativeDecoder.open(pack, longest, 2, DecoderNative.FLOAT).use { whole ->
                    for (hop in 0L until 6L) {
                        val w = Window(tier, given, hop)
                        val got = live.take(w, 0L, carry)
                        assertEquals("$tier 第 $hop 块", hop > 0, live.continued)
                        if (hop > 0) {
                            // 一整段：从接缝前 29 帧一口气算到接缝后 35 帧。
                            val seam = (hop * tier.block).toInt() + tier.emittedStart
                            val from = seam - before
                            val take = FloatArray(longest * NativeRvcEngine.UPP)
                            whole.decode(all, total, from, longest, 0, pitch, from, carry.startPhase(pitch, from, seam), from.toLong(), hop, take)
                            val want = take.copyOfRange(before * NativeRvcEngine.UPP, take.size)
                            worst = minOf(worst, match(want, got, sure))
                            bestAlone = maxOf(bestAlone, decoder(tier, given).use { match(want, it.take(w, 0L, carry), sure) })
                        }
                        carry.advance(w.pitchf, tier.emittedStart, tier.block)
                    }
                }
            }
            HostNativeBuild.note("[T-189] $tier（图长 $given 帧）接缝后 ${sure * 10} 毫秒和整段比：接着算最差 ${"%.1f".format(worst)} dB，从头算最好 ${"%.1f".format(bestAlone)} dB")
            assertTrue("$tier 接上以后和整段差到 $worst dB", worst > 45)
            if (tier.cut == 0) assertTrue("$tier 不留历史也有 $bestAlone dB，看不出接没接上", bestAlone < worst - 10)
        }
    }

    /**
     * 每一种「断过」之后，下一块都必须和全新的声码器逐位相同——旧声音的尾巴一点都不能带进来，再下一块又能接着算。
     * 用的是出货的半精度内核。
     */
    @Test fun anyBreakStartsFromACleanSlate() {
        val tier = Tier.STANDARD
        val blockNs = tier.blockMs * 1_000_000L

        class Rig {
            val clock = SampleClock(tier.blockMs)
            val order = NativeBlockOrder()
            val ring = InputSpscRing(slotCount = 2, slotSamples = 4)
            var now = 5_000_000_000L
            var numbered = 0
            private var breaks = 0L
            /** 引擎收下的话返回块序号；收不下返回 null，序号不动。 */
            fun arrive(): Int? {
                if (ring.breaks != breaks) { breaks = ring.breaks; clock.broken() }
                clock.tick(now)
                now += blockNs
                return if (order.tryAcquire(tier.blockSamples, 2) == null) null else numbered++
            }
        }

        val slot = FloatArray(4)
        val breaks = linkedMapOf<String, (Rig, SpanDecoder) -> Unit>(
            "安静了一块，没有合成" to { rig, _ -> assertNotNull(rig.arrive()); rig.order.finish() },
            "丢了一块，序号照样连着" to { rig, _ ->
                rig.order.acquire(1); rig.order.acquire(1)
                assertNull("排满了，这一块收不下", rig.arrive())
                rig.order.finish(); rig.order.finish()
            },
            "录音环写满，丢了几格" to { rig, _ ->
                repeat(3) { rig.ring.offer(slot) }
                rig.ring.poll(slot); rig.ring.offer(slot); rig.ring.poll(slot); rig.ring.poll(slot)
            },
            "落后太多，跳过了旧录音" to { rig, _ -> rig.ring.offer(slot); rig.ring.skipOldest(1) },
            "换了一个麦克风" to { rig, _ -> rig.ring.tear(); rig.ring.offer(slot); rig.ring.poll(slot) },
            "停了一会儿才继续" to { rig, _ -> rig.now += 2 * blockNs },
            "试跑过" to { _, live -> live.take(Window(tier, 35, 0L), -1L, PhaseCarry()); live.forget() },
        )
        for ((what, happen) in breaks) {
            val rig = Rig()
            val carry = PhaseCarry()
            decoder(tier, kind = DecoderNative.HALF).use { live ->
                fun next(): FloatArray {
                    val id = rig.arrive()!!
                    val w = Window(tier, 35, rig.clock.hop)
                    val clean = decoder(tier, kind = DecoderNative.HALF).use { it.take(w, rig.clock.stream, carry) }
                    val got = live.take(w, rig.clock.stream, carry)
                    carry.advance(w.pitchf, tier.emittedStart, tier.block)
                    rig.order.finish()
                    if (live.continued) assertFalse("$what：第 $id 块接上了，听起来该和从头算不同", clean.contentEquals(got))
                    else assertArrayEquals("$what：第 $id 块带着旧声音", clean, got, 0f)
                    return got
                }
                next()
                assertFalse(live.continued)
                next()
                assertTrue("$what：断之前是接着算的", live.continued)
                val before = rig.numbered
                happen(rig, live)
                next()
                assertFalse("$what 之后还在接着上一块算", live.continued)
                if (what.startsWith("丢了一块")) assertEquals("块序号看不出丢过", before + 1, rig.numbered)
                next()
                assertTrue("$what：后面又能接上", live.continued)
            }
        }
    }

    /** 换音色是换一个声码器：新的从头算，和旧的互不相干；算错一块也不会让下一块接到半截历史上。 */
    /** T-192：真机上 ORT 给的特征不在直接内存里，C++ 读不到，每一块都返回 -2。 */
    @Test fun featuresAsOrtHandsThemOverAreDecoded() {
        val tier = Tier.STANDARD
        val carry = PhaseCarry()
        decoder(tier).use { live ->
            decoder(tier).use { reference ->
                for (hop in 0L until 3L) {
                    val w = Window(tier, 35, hop)
                    assertFalse("和 ORT 给的一样，不是直接内存", w.features.isDirect)
                    val got = live.take(w, 0L, carry)
                    assertTrue("真的出了声", got.any { it != 0f })
                    val same = ByteBuffer.allocateDirect(w.features.capacity()).order(ByteOrder.nativeOrder())
                    w.features.rewind(); same.put(w.features)
                    reference.decode(same, w.pitchf, hop, 0L, carry)
                    assertArrayEquals("放在哪种内存里，声音都一样", reference.wave, live.wave, 0f)
                    assertEquals(hop > 0, live.continued)
                    carry.advance(w.pitchf, tier.emittedStart, tier.block)
                }
            }
        }
        NativeDecoder.open(pack, tier.len, 1, DecoderNative.FLOAT).use { raw ->
            val w = Window(tier, 35, 0L)
            val refused = assertThrows(IllegalArgumentException::class.java) {
                raw.decode(w.features, 35, 0, 35, 0, w.pitchf, 0, 0f, 0L, 0L, FloatArray(35 * NativeRvcEngine.UPP))
            }
            assertTrue("直接说清楚，不再只给一个 -2", refused.message!!.contains("直接内存"))
        }
    }

    @Test fun aNewVoiceAndAFailedBlockAlsoStartClean() {
        val tier = Tier.ADVANCED
        val carry = PhaseCarry()
        val other = packed(DecoderFixtures.weights("v2_40k", shape).mapValues { (name, t) ->
            if (name == "n.dec.conv_pre.weight") OnnxReference.Tensor(t.dims, DoubleArray(t.v.size) { t.v[it] * 0.5 }) else t
        })
        decoder(tier).use { first ->
            first.take(Window(tier, 35, 0L), 0L, carry)
            first.take(Window(tier, 35, 1L), 0L, carry)
            assertTrue(first.continued)
            decoder(tier, pack = other).use { second ->
                val w = Window(tier, 35, 2L)
                val got = second.take(w, 0L, carry)
                assertFalse(second.continued)
                assertArrayEquals(decoder(tier, pack = other).use { it.take(w, 0L, carry) }, got, 0f)
                assertFalse("确实是另一个声音", got.contentEquals(first.take(w, 0L, carry)))
            }
            val broken = fromOrt(FloatArray(shape.features * 35) { Float.NaN })
            val failures = listOf<Pair<Class<out Throwable>, ByteBuffer>>(
                IllegalArgumentException::class.java to ByteBuffer.allocate(16),
                NativeDecoder.Failed::class.java to broken,
            )
            var hop = 3L
            for ((kind, features) in failures) {
                assertThrows(kind) { first.decode(features, Window(tier, 35, hop).pitchf, hop, 0L, carry) }
                hop++
                val w = Window(tier, 35, hop)
                val got = first.take(w, 0L, carry)
                assertFalse(first.continued)
                assertArrayEquals(decoder(tier).use { it.take(w, 0L, carry) }, got, 0f)
                hop++
            }
        }
        assertThrows(IllegalArgumentException::class.java) { decoder(Tier.POWER_SAVE, given = 35) }
    }

    @Test fun theClockCountsWhatWasNotTaken() {
        val clock = SampleClock(300)
        var now = 1L
        fun tick(afterMs: Long) { now += afterMs * 1_000_000L; clock.tick(now) }
        tick(0)
        assertEquals(0L, clock.hop)
        repeat(5) { tick(300) }
        tick(590)
        assertEquals("到得晚一点不算断", 0L, clock.stream)
        assertEquals(6L, clock.hop)
        tick(601)
        assertEquals("隔了两段还没到就是停过", 1L, clock.stream)
        tick(20)
        assertEquals("补到的几段连着来，不算断", 1L, clock.stream)
        clock.broken()
        assertEquals(2L, clock.stream)
        assertEquals("位置照样往前走", 8L, clock.hop)
    }

    @Test fun theRingRemembersWhereRecordingIsMissing() {
        val ring = InputSpscRing(slotCount = 4, slotSamples = 2)
        val out = FloatArray(2)
        fun put(v: Int) = ring.offer(floatArrayOf(v.toFloat(), v.toFloat()))
        repeat(4) { assertTrue(put(it)) }
        assertFalse(put(4))
        repeat(4) { ring.poll(out) }
        assertEquals("丢的那一格在后面，前面这几格是连着的", 0L, ring.breaks)
        put(5)
        assertEquals(0L, ring.breaks)
        ring.poll(out)
        assertEquals(5f, out[0])
        assertEquals("读到缺口后面的第一格才算", 1L, ring.breaks)
        put(6); ring.poll(out)
        assertEquals("只算一次", 1L, ring.breaks)
        ring.skipOldest(2)
        assertEquals("没有可跳的不算", 1L, ring.breaks)
        put(7); put(8); ring.skipOldest(1); ring.poll(out)
        assertEquals(8f, out[0])
        assertEquals(2L, ring.breaks)
        ring.tear(); put(9); ring.poll(out)
        assertEquals(3L, ring.breaks)
    }
}
