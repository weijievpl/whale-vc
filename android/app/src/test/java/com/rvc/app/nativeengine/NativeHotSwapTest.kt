package com.rvc.app.nativeengine

import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertFalse
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** JVM-only coverage for the generator shadow-loader and its 30 ms transition. */
class NativeHotSwapTest {
    @Test
    fun `feature lease retries newly published generator after retirement race`() {
        val leaseLock = Any()
        val active = AtomicReference("old")
        val running = AtomicBoolean(true)
        val oldLeaseAttempted = CountDownLatch(1)
        val publishReplacement = CountDownLatch(1)
        val attempts = Collections.synchronizedList(mutableListOf<String>())
        val acquired = AtomicReference<Pair<String, String>?>(null)
        val featureWorker = Thread {
            acquired.set(
                acquirePublishedGeneratorLease(
                    leaseLock = leaseLock,
                    isRunning = running::get,
                    activeGenerator = active::get,
                ) { session ->
                    attempts += session
                    if (session == "old") {
                        oldLeaseAttempted.countDown()
                        check(publishReplacement.await(3, TimeUnit.SECONDS))
                        null // The old session entered retirement after the pointer was published.
                    } else {
                        "lease:$session"
                    }
                },
            )
        }

        featureWorker.start()
        assertTrue("feature worker did not capture the old publication", oldLeaseAttempted.await(3, TimeUnit.SECONDS))
        active.set("new")
        publishReplacement.countDown()
        featureWorker.join(3_000)

        assertFalse("feature lease worker must complete", featureWorker.isAlive)
        assertEquals(listOf("old", "new"), attempts.toList())
        assertEquals("new" to "lease:new", acquired.get())
    }

    @Test
    fun `crossfade is exactly 30 ms finite bounded and reaches the new block`() {
        assertEquals(1_440, NativeHotSwapCrossfade.FADE_SAMPLES)
        assertEquals(30, NativeHotSwapCrossfade.FADE_SAMPLES * 1_000 / NativeHotSwapCrossfade.SAMPLE_RATE)

        val previous = FloatArray(NativeHotSwapCrossfade.FADE_SAMPLES) { 0.8f }
        val next = FloatArray(NativeHotSwapCrossfade.FADE_SAMPLES + 32) { 0f }
        val out = next.copyOf().also { NativeHotSwapCrossfade.blendInPlace(previous, it) }

        assertEquals(next.size, out.size)
        assertTrue(out[0] > 0.79f)
        assertTrue(out[NativeHotSwapCrossfade.FADE_SAMPLES - 1] < 0.01f)
        assertEquals(0f, out.last(), 0f)
        for (i in 1 until NativeHotSwapCrossfade.FADE_SAMPLES) {
            assertTrue("transition must be monotone at i=$i", out[i] <= out[i - 1] + 1e-5f)
            assertTrue("discontinuity at i=$i", out[i - 1] - out[i] < 0.002f)
        }
        for (value in out) {
            assertTrue("non-finite output: $value", value.isFinite())
            assertTrue("overshoot: $value", abs(value) <= 1f)
        }
    }

    @Test
    fun `compatibility rejects sample rate role version and either embedding mismatch`() {
        fun reason(
            targetSampleRate: Int = 48_000,
            targetRoleVersion: Int = 2,
            targetDeclaredDim: Int = 768,
            targetMeasuredDim: Int = 768,
        ) = hotSwapCompatibilityReason(
            currentSampleRate = 48_000,
            targetSampleRate = targetSampleRate,
            currentRoleVersion = 2,
            targetRoleVersion = targetRoleVersion,
            currentEmbeddingDim = 768,
            targetDeclaredEmbeddingDim = targetDeclaredDim,
            targetMeasuredEmbeddingDim = targetMeasuredDim,
        )

        assertEquals(null, reason())
        assertTrue(reason(targetSampleRate = 40_000)!!.contains("采样率"))
        assertTrue(reason(targetRoleVersion = 1)!!.contains("版本"))
        assertTrue(reason(targetDeclaredDim = 256)!!.contains("声明"))
        assertTrue(reason(targetMeasuredDim = 256)!!.contains("实测"))
    }

    @Test
    fun `newer generation wins when an older shadow load is still in flight`() {
        val applyQueue = ConcurrentLinkedQueue<Runnable>()
        val oldStarted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val retired = Collections.synchronizedList(mutableListOf<String>())
        val loadedIds = Collections.synchronizedList(mutableListOf<String>())
        val applied = Collections.synchronizedList(mutableListOf<String>())
        val fallbackCount = AtomicInteger(0)
        val coordinator = NativeRoleHotSwapCoordinator(
            load = { request, _ ->
                loadedIds += request.roleId
                if (request.roleId == "old") {
                    oldStarted.countDown()
                    check(releaseOld.await(3, TimeUnit.SECONDS))
                }
                request.roleId
            },
            applyExecutor = ExecutorCapture(applyQueue),
            applyCandidate = { _, candidate -> applied += candidate; null },
            retireCandidate = { retired += it },
            onState = {},
            onFallback = { _, reason ->
                fallbackCount.incrementAndGet()
                fail("stale load must not fall back: $reason")
            },
            threadName = "test-inflight-generation",
        )
        try {
            assertTrue(coordinator.request(NativeHotSwapRequest("old", java.io.File("old"))))
            assertTrue(oldStarted.await(3, TimeUnit.SECONDS))
            assertTrue(coordinator.request(NativeHotSwapRequest("stale-queued", java.io.File("stale-queued"))))
            assertTrue(coordinator.request(NativeHotSwapRequest("new", java.io.File("new"))))
            releaseOld.countDown()
            awaitCondition { applyQueue.size == 1 }
            applyQueue.remove().run()
            awaitCondition { retired.contains("old") }
            assertEquals(listOf("old", "new"), loadedIds.toList())
            assertEquals(listOf("old"), retired.toList())
            assertEquals(listOf("new"), applied.toList())
            assertEquals(0, fallbackCount.get())
            assertEquals(NativeHotSwapState.Applied("new"), coordinator.state)
        } finally {
            releaseOld.countDown()
            coordinator.shutdown()
            coordinator.closeRetireExecutor()
        }
    }

    @Test
    fun `cancelling a target retires it without applying`() {
        val applyQueue = ConcurrentLinkedQueue<Runnable>()
        val loaded = CountDownLatch(1)
        val retired = Collections.synchronizedList(mutableListOf<String>())
        val applied = Collections.synchronizedList(mutableListOf<String>())
        val coordinator = NativeRoleHotSwapCoordinator(
            load = { request, _ -> loaded.countDown(); request.roleId },
            applyExecutor = ExecutorCapture(applyQueue),
            applyCandidate = { _, candidate -> applied += candidate; null },
            retireCandidate = { retired += it },
            onState = {},
            onFallback = { _, reason -> fail("unexpected fallback: $reason") },
            threadName = "test-return-to-current",
        )
        try {
            assertTrue(coordinator.request(NativeHotSwapRequest("B", java.io.File("B"))))
            assertTrue(loaded.await(3, TimeUnit.SECONDS))
            awaitCondition { applyQueue.size == 1 }
            coordinator.cancelPending()
            applyQueue.remove().run()
            awaitCondition { retired.contains("B") }
            assertTrue(applied.isEmpty())
            assertEquals(listOf("B"), retired.toList())
            assertEquals(NativeHotSwapState.Idle, coordinator.state)
        } finally {
            coordinator.shutdown()
            coordinator.closeRetireExecutor()
        }
    }

    @Test
    fun `crossfade sanitizes nan infinity and out of range input`() {
        val previous = FloatArray(NativeHotSwapCrossfade.FADE_SAMPLES) { Float.POSITIVE_INFINITY }
        val next = FloatArray(NativeHotSwapCrossfade.FADE_SAMPLES + 2) { Float.NaN }
        next[next.lastIndex] = 7f

        val out = next.copyOf().also { NativeHotSwapCrossfade.blendInPlace(previous, it) }
        for (value in out) {
            assertTrue("non-finite output: $value", value.isFinite())
            assertTrue("overshoot: $value", abs(value) <= 1f)
        }
        assertEquals(1f, out.last(), 0f)
    }

    @Test
    fun `newer generation is applied and stale candidate is retired once`() {
        val applyQueue = ConcurrentLinkedQueue<Runnable>()
        val loaded = CountDownLatch(2)
        val retired = Collections.synchronizedList(mutableListOf<String>())
        val applied = Collections.synchronizedList(mutableListOf<String>())
        val states = Collections.synchronizedList(mutableListOf<NativeHotSwapState>())
        val coordinator = NativeRoleHotSwapCoordinator(
            load = { request, _ ->
                loaded.countDown()
                request.roleId
            },
            applyExecutor = ExecutorCapture(applyQueue),
            applyCandidate = { _, candidate ->
                applied += candidate
                null
            },
            retireCandidate = { retired += it },
            onState = { states += it },
            onFallback = { _, reason -> fail("unexpected fallback: $reason") },
            threadName = "test-generation-load",
        )
        try {
            assertTrue(coordinator.request(NativeHotSwapRequest("old", java.io.File("old"))))
            awaitCondition { applyQueue.size == 1 }
            assertTrue(coordinator.request(NativeHotSwapRequest("new", java.io.File("new"))))
            assertTrue("both loads did not finish", loaded.await(3, TimeUnit.SECONDS))
            awaitCondition { applyQueue.size == 2 }

            applyQueue.remove().run()
            applyQueue.remove().run()

            awaitCondition { retired.size == 1 }
            assertEquals(listOf("old"), retired.toList())
            assertEquals(listOf("new"), applied.toList())
            assertEquals(NativeHotSwapState.Applied("new"), coordinator.state)
            assertTrue(states.any { it == NativeHotSwapState.Loading("new") })
        } finally {
            coordinator.shutdown()
            coordinator.closeRetireExecutor()
        }
    }

    @Test
    fun `cancelled pending candidate is retired once even when apply task is already queued`() {
        val applyQueue = ConcurrentLinkedQueue<Runnable>()
        val loaded = CountDownLatch(1)
        val retireCount = AtomicInteger(0)
        val coordinator = NativeRoleHotSwapCoordinator(
            load = { request, _ ->
                loaded.countDown()
                request.roleId
            },
            applyExecutor = ExecutorCapture(applyQueue),
            applyCandidate = { _, _ ->
                fail("cancelled candidate must not apply")
                null
            },
            retireCandidate = { retireCount.incrementAndGet() },
            onState = {},
            onFallback = { _, reason -> fail("unexpected fallback: $reason") },
            threadName = "test-cancel-load",
        )
        try {
            assertTrue(coordinator.request(NativeHotSwapRequest("cancel", java.io.File("cancel"))))
            assertTrue(loaded.await(3, TimeUnit.SECONDS))
            awaitCondition { applyQueue.size == 1 }
            coordinator.cancelPending()
            applyQueue.remove().run()
            awaitCondition { retireCount.get() == 1 }
            assertEquals(NativeHotSwapState.Idle, coordinator.state)
        } finally {
            coordinator.shutdown()
            coordinator.closeRetireExecutor()
        }
    }

    @Test
    fun `latest load failure publishes fallback and notifies once`() {
        val failed = CountDownLatch(1)
        val fallbackCount = AtomicInteger(0)
        val coordinator = NativeRoleHotSwapCoordinator<String>(
            load = { _, _ -> throw IllegalStateException("shadow load failed") },
            applyExecutor = java.util.concurrent.Executor { it.run() },
            applyCandidate = { _, _ -> null },
            retireCandidate = {},
            onState = {},
            onFallback = { roleId, reason ->
                assertEquals("broken", roleId)
                assertEquals("shadow load failed", reason)
                fallbackCount.incrementAndGet()
                failed.countDown()
            },
            threadName = "test-failure-load",
        )
        try {
            assertTrue(coordinator.request(NativeHotSwapRequest("broken", java.io.File("broken"))))
            assertTrue("fallback was not reported", failed.await(3, TimeUnit.SECONDS))
            assertEquals(1, fallbackCount.get())
            assertEquals(
                NativeHotSwapState.Fallback("broken", "shadow load failed"),
                coordinator.state,
            )
        } finally {
            coordinator.shutdown()
            coordinator.closeRetireExecutor()
        }
    }

    private class ExecutorCapture(private val queue: ConcurrentLinkedQueue<Runnable>) : java.util.concurrent.Executor {
        override fun execute(command: Runnable) {
            queue.add(command)
        }
    }

    private fun awaitCondition(timeoutMs: Long = 3_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue("condition timed out", condition())
    }
}
