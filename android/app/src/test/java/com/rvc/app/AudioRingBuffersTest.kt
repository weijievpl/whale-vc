package com.rvc.app

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class AudioRingBuffersTest {
    @Test fun inputFifoAndWraparound500Slots() {
        val ring=InputSpscRing(slotCount=64,slotSamples=4,dropBatchSlots=11)
        val dst=FloatArray(4)
        repeat(500) { n ->
            assertTrue(ring.offer(floatArrayOf(n.toFloat(),(n+1).toFloat(),(n+2).toFloat(),(n+3).toFloat())))
            assertEquals(4,ring.poll(dst));assertEquals(n.toFloat(),dst[0])
        }
        assertEquals(0,ring.poll(dst));assertEquals(0L,ring.droppedSlots())
    }

    @Test fun inputOfferCopiesRequestedOffsetAndLength() {
        val ring = InputSpscRing(slotCount = 4, slotSamples = 3)
        assertTrue(ring.offer(floatArrayOf(10f, 11f, 12f, 13f, 14f), 1, 3))
        val dst = FloatArray(3)
        assertEquals(3, ring.poll(dst))
        assertArrayEquals(floatArrayOf(11f, 12f, 13f), dst, 0f)
    }

    @Test fun inputOfferRejectsOutOfBoundsSlice() {
        val ring = InputSpscRing(slotCount = 4, slotSamples = 3)
        try {
            ring.offer(floatArrayOf(1f, 2f, 3f), 2, 2)
            fail("expected bounds validation")
        } catch (_: IllegalArgumentException) { }
        assertEquals(0, ring.bufferedSlots())
    }

    @Test fun inputEmptyReadAndFullRejectDoNotCorruptUnreadData() {
        val ring=InputSpscRing()
        val dst=FloatArray(960)
        assertEquals(0,ring.poll(dst))
        repeat(64){assertTrue(ring.offer(FloatArray(960){it.toFloat()}))}
        assertFalse(ring.offer(FloatArray(960){-1f}))
        assertEquals(1L,ring.overrunCount());assertEquals(64,ring.bufferedSlots())
        assertEquals(960,ring.poll(dst));assertEquals(0f,dst[0]);assertEquals(959f,dst[959])
    }

    @Test fun consumerSkipsOldestElevenSlotsExactly() {
        val ring=InputSpscRing()
        repeat(20){ n -> assertTrue(ring.offer(FloatArray(960){ n.toFloat() })) }
        assertEquals(11,ring.skipOldest())
        assertEquals(11L,ring.droppedSlots())
        val dst=FloatArray(960)
        assertEquals(960,ring.poll(dst));assertEquals(11f,dst[0])
    }

    @Test fun inputBufferedAndPeakMillisecondsUseSlotGeometry() {
        val ring=InputSpscRing(slotCount=64,slotSamples=960)
        repeat(10){ring.offer(FloatArray(960))}
        assertEquals(200,ring.bufferedMs());assertEquals(200,ring.peakBufferedMs())
    }

    @Test fun inputSpscConcurrencyPreservesSequence() {
        val ring=InputSpscRing(slotCount=64,slotSamples=1,dropBatchSlots=11)
        val done=CountDownLatch(1);val error=AtomicReference<Throwable?>(null);val count=10_000
        val producer=Thread {
            try { for(i in 0 until count){val a=floatArrayOf(i.toFloat());while(!ring.offer(a)) Thread.yield()} }
            catch(t:Throwable){error.set(t)} finally {done.countDown()}
        }
        val consumer=Thread {
            try { var expected=0;val dst=FloatArray(1)
                while(expected<count){if(ring.poll(dst)==0){Thread.yield();continue};if(dst[0]!=expected.toFloat())error.set(AssertionError("expected $expected got ${dst[0]}"));expected++}
            }catch(t:Throwable){error.set(t)}
        }
        producer.start();consumer.start();producer.join(5000);consumer.join(5000)
        assertFalse(producer.isAlive);assertFalse(consumer.isAlive);assertNull(error.get())
    }

    @Test fun outputWraparoundAndOverflowPreserveAcceptedPrefix() {
        val ring=OutputSpscRing(capacitySamples=8,fadeSamples=4);val src=FloatArray(8){it.toFloat()}
        assertEquals(8,ring.write(src));val dst=FloatArray(5)
        assertEquals(5,ring.read(dst));assertArrayEquals(floatArrayOf(0f,1f,2f,3f,4f),dst,0f)
        val extra=floatArrayOf(8f,9f,10f,11f,12f,13f)
        assertEquals(5,ring.write(extra));assertEquals(1L,ring.overrunCount())
        val rest=FloatArray(8);assertEquals(8,ring.read(rest));assertArrayEquals(floatArrayOf(5f,6f,7f,8f,9f,10f,11f,12f),rest,1e-6f)
    }

    @Test fun outputLongWraparoundPreservesOrder() {
        val ring=OutputSpscRing(capacitySamples=257,fadeSamples=20);val out=FloatArray(31)
        var expected=0
        repeat(5000){
            val n=minOf(31,257-ring.bufferedSamples())
            if(n>0){val src=FloatArray(n){(expected+it).toFloat()};assertEquals(n,ring.write(src));expected+=n}
            val got=ring.read(out,0,17)
            repeat(got){i->assertEquals((expected-ring.bufferedSamples()-got+i).toFloat(),out[i],0f)}
        }
    }

    @Test fun outputUnderrunFadesFromLastSampleToSilence() {
        val ring=OutputSpscRing(capacitySamples=32,fadeSamples=8)
        ring.write(FloatArray(8){1f});val first=FloatArray(8);assertEquals(8,ring.read(first))
        val under=FloatArray(8);assertEquals(0,ring.read(under));assertEquals(1L,ring.underrunCount())
        assertTrue(kotlin.math.abs(under[0]-1f)<.1f);assertEquals(0f,under.last(),1e-6f)
        assertTrue(kotlin.math.abs(under[1]-under[0])<.2f)
    }

    @Test fun outputRecoveryFadesInAndCapacityMetricsAreCorrect() {
        val ring=OutputSpscRing(capacitySamples=64,fadeSamples=8)
        ring.write(FloatArray(4){1f});ring.read(FloatArray(8))
        ring.write(FloatArray(8){1f});val recovered=FloatArray(8);assertEquals(8,ring.read(recovered))
        assertEquals(0f,recovered[0],1e-6f);assertTrue(recovered[7]>.9f)
        ring.write(FloatArray(40));assertEquals(0,ring.bufferedMs());assertEquals(0,ring.peakBufferedMs())
        assertEquals(1,ring.bufferedMs(40_000));assertEquals(1,ring.peakBufferedMs(40_000))
    }

    @Test fun outputConsumerCanDiscardStalePrefixAndFadeInRetainedTail() {
        val ring = OutputSpscRing(capacitySamples = 32, fadeSamples = 4)
        ring.write(FloatArray(16) { (it + 1).toFloat() })
        assertEquals(12, ring.discardOldest(12))
        assertEquals(4, ring.bufferedSamples())
        val kept = FloatArray(4)
        assertEquals(4, ring.read(kept))
        assertEquals(0f, kept.first(), 0f)
        assertTrue(kept.last() > 12f)
    }

    /** T-215：跳过一小截以后接着放，接口处从原来的声音慢慢过渡过去，不会突然跳一下。 */
    @Test fun skippingAFewSamplesBlendsAcrossTheSeam() {
        val ring = OutputSpscRing(capacitySamples = 64, fadeSamples = 8)
        // 让读写位置都绕过环尾，交叉淡化也得从头上取得到。
        ring.write(FloatArray(50)); ring.read(FloatArray(50))
        ring.write(FloatArray(40) { it.toFloat() })
        val out = FloatArray(16)
        assertEquals(16, ring.readSkipping(out, 4))
        assertEquals("从没跳过的那一个开始", 0f, out[0], 0f)
        for (i in 1 until 8) assertTrue("第 $i 个在两边之间", out[i] > i && out[i] < i + 4f)
        for (i in 8 until 16) assertEquals("过渡完就是跳过以后的", i + 4f, out[i], 0f)
        for (i in 1 until 16) assertTrue("一步都没有往回跳", out[i] > out[i - 1] && out[i] - out[i - 1] < 2.5f)
        assertEquals(20, ring.bufferedSamples())
        assertEquals(70L, ring.consumed())
        val next = FloatArray(4)
        ring.read(next)
        assertArrayEquals("接着往下，不再淡入", floatArrayOf(20f, 21f, 22f, 23f), next, 0f)
        assertEquals(0L, ring.underrunCount())
    }

    @Test fun skippingNeedsEverythingItReadsToBeThere() {
        val ring = OutputSpscRing(capacitySamples = 64, fadeSamples = 4)
        ring.write(FloatArray(19) { 1f })
        val out = FloatArray(16) { 7f }
        assertEquals("差一个就不跳", 0, ring.readSkipping(out, 4))
        assertEquals(19, ring.bufferedSamples())
        assertEquals("也没有动过别人的数组", 7f, out[0], 0f)
        ring.write(FloatArray(20) { 1f })
        ring.hush()
        assertEquals("正要从静音淡入，不能拿没淡入的声音当起点", 0, ring.readSkipping(out, 4))
    }

    @Test fun quietMeansEverySampleIsThereAndBelowTheLine() {
        val ring = OutputSpscRing(capacitySamples = 64, fadeSamples = 4)
        ring.write(FloatArray(16) { if (it % 2 == 0) 0.001f else -0.001f })
        assertTrue(ring.quietAhead(16, 0.001f))
        assertFalse("还没写到的不能当成安静", ring.quietAhead(17, 0.001f))
        ring.write(floatArrayOf(0.0011f))
        assertTrue(ring.quietAhead(16, 0.001f))
        assertFalse(ring.quietAhead(17, 0.001f))
        ring.read(FloatArray(17))
        ring.write(floatArrayOf(Float.NaN))
        assertFalse("坏数也不算安静", ring.quietAhead(1, 0.001f))
    }

    @Test fun outputSpscConcurrencyPreservesSequence() {
        // 只验证并发下的可见性/顺序：消费前先等够整块，避免触发欠载淡入（淡入会按设计
        // 缩放样本幅度，不能再用"逐样本精确相等"去断言）。
        val ring=OutputSpscRing(capacitySamples=4096,fadeSamples=32);val count=200_000
        val error=AtomicReference<Throwable?>(null)
        val producer=Thread {
            try {var i=0;while(i<count){val n=minOf(128,count-i);val a=FloatArray(n){(i+it).toFloat()};i+=ring.write(a);if(n==0)Thread.yield()}}
            catch(t:Throwable){error.set(t)}
        }
        val consumer=Thread {
            try {var expected=0;val a=FloatArray(173)
                while(expected<count){
                    val want=minOf(a.size,count-expected)
                    if(ring.bufferedSamples()<want){Thread.yield();continue}
                    val n=ring.read(a,0,want)
                    for(i in 0 until n){if(a[i]!=expected.toFloat())throw AssertionError("sequence $expected got ${a[i]}");expected++}
                }}
            catch(t:Throwable){error.set(t)}
        }
        producer.start();consumer.start();producer.join(15_000);consumer.join(15_000)
        assertFalse(producer.isAlive);assertFalse(consumer.isAlive);assertNull(error.get())
        assertEquals(0L,ring.underrunCount())
    }

    @Test fun defaultTripleThreadSwitchIsOnAndEmptySnapshotIsSafe() {
        val source=File("src/main/java/com/rvc/app/AppAudioPreview.kt").let { if(it.exists())it else File("android/app/src/main/java/com/rvc/app/AppAudioPreview.kt") }.readText()
        assertTrue(Regex("@Volatile\\s+var useTripleThreading: Boolean = true").containsMatchIn(source))
        val metrics=AppAudioPreview.threadingMetricsSnapshot()
        assertEquals("single",metrics.threadingMode)
        assertEquals(0L,metrics.inputOverruns); assertEquals(0,metrics.outRingPeakMs)
    }
}
