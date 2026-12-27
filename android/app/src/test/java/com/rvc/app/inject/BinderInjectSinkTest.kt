package com.rvc.app.inject

import org.junit.Assert.*
import org.junit.Test

class BinderInjectSinkTest {
    private class FakePort : BinderPushPort {
        val pushes = mutableListOf<ShortArray>()
        var bound = true
        var throwOnPush: Int? = null
        var taken = true
        override fun livePush(pcm: ShortArray, offset: Int, len: Int): Boolean { livePush(pcm.copyOfRange(offset, offset + len)); return taken }
        private var count = 0
        override fun livePush(pcm: ShortArray) {
            count++
            if (throwOnPush == count) throw IllegalStateException("fake binder death")
            pushes += pcm.copyOf()
        }
        override fun isBound() = bound
    }
    @Test fun normalMonoAndOffsetWrites() {
        val p=FakePort(); val s=BinderInjectSink(p,1)
        assertEquals(4,s.write(shortArrayOf(1,-2,32767,-32768)))
        assertArrayEquals(shortArrayOf(1,-2,32767,-32768),p.pushes.single())
        assertEquals(3,s.write(shortArrayOf(9,8,7,6,5),2,3))
        assertArrayEquals(shortArrayOf(7,6,5),p.pushes.last())
    }
    @Test fun chunksMonoPayloadAtMaxChunkBytesOverTwo() {
        val p=FakePort(); val s=BinderInjectSink(p,7)
        assertEquals(200_000,s.write(ShortArray(200_000)))
        assertEquals(2,p.pushes.size)
        assertEquals(listOf(131_072,68_928),p.pushes.map{it.size})
        assertEquals(1, run { p.pushes.clear(); s.write(ShortArray(131_072)); p.pushes.size })
        p.pushes.clear(); assertEquals(131_073,s.write(ShortArray(131_073))); assertEquals(2,p.pushes.size)
    }
    @Test fun returnSemanticsAndReleaseGeneration() {
        val p=FakePort(); val s=BinderInjectSink(p,1)
        assertTrue(s.isRunning()); s.release(2); assertTrue(s.isRunning())
        assertEquals(480,s.write(ShortArray(480))); p.bound=false
        assertEquals(0,s.write(ShortArray(1))); assertFalse(s.isRunning())
        val q=FakePort(); val t=BinderInjectSink(q,4);t.release(4)
        assertEquals(-1,t.write(ShortArray(1)));assertFalse(t.isRunning())
    }
    /** 注入进程还在，但这一次事务没成：不算送到，也不判它死。 */
    @Test fun aRefusedPushIsNotCountedAsDelivered() {
        val p = FakePort(); val sink = BinderInjectSink(p, 1); p.taken = false
        assertEquals(0, sink.write(ShortArray(480))); assertTrue(sink.isRunning())
        p.taken = true
        assertEquals(480, sink.write(ShortArray(480)))
    }
    @Test fun exactChunkBoundaryUsesSingleMonoPush() {
        val p = FakePort(); val sink = BinderInjectSink(p, 1)
        assertEquals(131_072, sink.write(ShortArray(131_072)))
        assertEquals(1, p.pushes.size)
    }
    @Test fun emptyAndInvalidSlicesAreHandled() {
        val p = FakePort(); val sink = BinderInjectSink(p, 1)
        assertEquals(0, sink.write(ShortArray(2), 1, 0))
        try { sink.write(ShortArray(2), 2, 1); fail("expected bounds validation") } catch (_: IllegalArgumentException) { }
        assertTrue(p.pushes.isEmpty())
    }
    @Test fun unboundWriteDropsButReleasedWriteIsNotRunning() {
        val p = FakePort(); p.bound = false; val sink = BinderInjectSink(p, 1)
        assertEquals(0, sink.write(ShortArray(1))); assertFalse(sink.isRunning())
    }
    @Test fun subsequentWriteAfterBinderFailureReturnsReleased() {
        val p = FakePort(); val sink = BinderInjectSink(p, 1); p.throwOnPush = 1
        assertEquals(0, sink.write(ShortArray(1))); assertEquals(-1, sink.write(ShortArray(1)))
    }
    @Test fun secondGenerationSinkUnaffectedByFirstGenerationRelease() {
        val p = FakePort(); val first = BinderInjectSink(p, 1); val second = BinderInjectSink(p, 2)
        first.release(1); assertFalse(first.isRunning()); assertTrue(second.isRunning())
    }
    @Test fun unboundFlushIsSilent() {
        val p = FakePort(); p.bound = false; val sink = BinderInjectSink(p, 1)
        sink.flushSilence(); assertTrue(p.pushes.isEmpty())
    }
    @Test fun flushStillHasMonoDurationAndZeroSamples() {
        val p = FakePort(); val sink = BinderInjectSink(p, 1)
        sink.flushSilence(); assertEquals(5_760, p.pushes.single().size); assertTrue(p.pushes.single().all { it == 0.toShort() })
    }
    @Test fun failureAndFlushSilence() {
        val p=FakePort(); val s=BinderInjectSink(p,2)
        p.throwOnPush=1; assertEquals(0,s.write(ShortArray(1))); assertEquals(-1,s.write(ShortArray(1)))
        val q=FakePort(); val t=BinderInjectSink(q,3); t.flushSilence()
        assertEquals(5_760,q.pushes.single().size); assertTrue(q.pushes.single().all{it==0.toShort()})
        t.release(3);t.flushSilence();assertEquals(1,q.pushes.size)
    }
}
