package com.rvc.app.nativeengine

import java.math.BigInteger

/** Best-effort affinity policy for the current worker and ORT's intra-op workers. */
internal object CpuPin {
    private const val TASKSET = "/system/bin/taskset"
    private const val APPLY_TIMEOUT_MS = 250L

    /** Stable CPU mask for taskset; null means no usable CPU IDs were supplied. */
    fun affinityMask(coreIds: List<Int>): String? {
        val valid = coreIds.filter { it >= 0 }.distinct()
        if (valid.isEmpty()) return null
        val mask = valid.fold(BigInteger.ZERO) { result, id -> result.setBit(id) }
        return "0x${mask.toString(16)}"
    }

    /** ORT affinity syntax has one semicolon-separated CPU list per worker (caller excluded). */
    fun ortThreadAffinities(threadCount: Int, coreIds: List<Int>, startOffset: Int = 0): String? {
        if (threadCount <= 1 || coreIds.isEmpty()) return null
        val cpus = coreIds.filter { it >= 0 }.distinct().sorted()
        if (cpus.isEmpty()) return null
        val offset = Math.floorMod(startOffset, cpus.size)
        return (0 until threadCount - 1).joinToString(";") { index ->
            (cpus[(index + offset) % cpus.size] + 1).toString()
        }
    }

    /**
     * Disjoint, frequency-prioritized ORT worker affinities (1-based IDs).
     * Preserves caller ordering (fastest cores first) and interleaves parallel stages
     * across even/odd indices so both feature and synthesis stages get a Prime core
     * without overlapping on the same physical cores.
     */
    fun ortDisjointAffinities(
        threadCount: Int,
        prioritizedCoreIds: List<Int>,
        startOffset: Int = 0,
        stride: Int = 2,
    ): String? {
        if (threadCount <= 1 || prioritizedCoreIds.isEmpty()) return null
        val cpus = prioritizedCoreIds.filter { it >= 0 }.distinct()
        if (cpus.isEmpty()) return null
        val workerCount = threadCount - 1
        val effectiveStride = if (stride > 1 && cpus.size >= workerCount * stride) stride else 1
        val offset = Math.floorMod(startOffset, cpus.size)
        return (0 until workerCount).joinToString(";") { idx ->
            (cpus[(offset + idx * effectiveStride) % cpus.size] + 1).toString()
        }
    }

    /** Disjoint Linux CPU IDs for pinning a stage's calling thread alongside its ORT workers. */
    fun stageCoreSubset(
        prioritizedCoreIds: List<Int>,
        startOffset: Int = 0,
        stride: Int = 2,
    ): List<Int> {
        val cpus = prioritizedCoreIds.filter { it >= 0 }.distinct()
        if (cpus.size < 4 || stride <= 1) return cpus
        val offset = Math.floorMod(startOffset, stride)
        val subset = cpus.filterIndexed { index, _ -> index % stride == offset }
        return if (subset.isNotEmpty()) subset else cpus
    }

    /**
     * Same-cluster ORT intra-op affinities (1-based IDs) for a stage whose caller is pinned to
     * [stageCoreIds].first(): assigns the remaining intra-op workers to stageCoreIds[1..].
     *
     * Returns null (leaving placement to the Linux scheduler) if [threadCount] exceeds the number
     * of distinct cores in [stageCoreIds], preventing oversubscribed manual configurations from
     * pinning multiple ORT workers onto the same CPU core.
     */
    fun ortStageAffinities(threadCount: Int, stageCoreIds: List<Int>): String? {
        if (threadCount <= 1) return null
        val cpus = stageCoreIds.filter { it >= 0 }.distinct()
        if (cpus.size < threadCount) return null
        return (1 until threadCount).joinToString(";") { idx ->
            (cpus[idx] + 1).toString()
        }
    }
}

/** Platform adapter isolated so the affinity policy remains a plain JVM-testable Kotlin file. */
internal object AndroidCpuPin {
    fun pinCurrentThread(coreIds: List<Int>): Boolean = runCatching {
        val ids = coreIds.filter { it >= 0 }.distinct()
        if (ids.isEmpty() || !loadLibrary()) return false
        nativePinThread(android.os.Process.myTid(), ids.toIntArray())
    }.getOrDefault(false)

    private external fun nativePinThread(threadId: Int, coreIds: IntArray): Boolean

    private fun loadLibrary(): Boolean = runCatching {
        System.loadLibrary("whale_dsp")
        true
    }.getOrDefault(false)
}
