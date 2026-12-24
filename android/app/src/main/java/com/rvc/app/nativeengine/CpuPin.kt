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

    /** 第 n 位 = cpu n；没有可用的核时为 0。 */
    fun maskOf(coreIds: List<Int>): Long =
        coreIds.fold(0L) { mask, id -> if (id in 0 until Long.SIZE_BITS) mask or (1L shl id) else mask }

    /** 给人看的写法：「cpu0-5,7」。 */
    fun describe(mask: Long): String {
        val ids = (0 until Long.SIZE_BITS).filter { (mask ushr it) and 1L == 1L }
        if (ids.isEmpty()) return "未读到"
        val ranges = ArrayList<String>()
        var first = ids[0]
        for ((index, id) in ids.withIndex()) {
            if (ids.getOrNull(index + 1) == id + 1) continue
            ranges += if (first == id) "$id" else "$first-$id"
            first = ids.getOrElse(index + 1) { id }
        }
        return ranges.joinToString(",", prefix = "cpu")
    }
}

/** 读、写线程的核掩码：第 n 位 = cpu n；线程号 0 = 当前线程。 */
internal interface CoreMasks {
    /** 读不到时为 0。 */
    fun read(threadId: Int = 0): Long
    /** 内核会与进程的 cpuset 取交集，实际生效的核要写完再读一次。 */
    fun write(mask: Long, threadId: Int = 0): Boolean
}

/** Platform adapter isolated so the affinity policy remains a plain JVM-testable Kotlin file. */
internal object AndroidCpuPin : CoreMasks {
    /** 顺手试读一次：库在但符号对不上时也当作不可用，不会在推理线程上抛错。 */
    private val usable: Boolean by lazy { runCatching { System.loadLibrary("whale_dsp"); nativeReadMask(0) }.isSuccess }

    override fun read(threadId: Int): Long = if (usable) nativeReadMask(threadId) else 0L
    override fun write(mask: Long, threadId: Int): Boolean = usable && nativeWriteMask(threadId, mask)

    fun pinCurrentThread(coreIds: List<Int>): Boolean = write(CpuPin.maskOf(coreIds))

    private external fun nativeReadMask(threadId: Int): Long
    private external fun nativeWriteMask(threadId: Int, mask: Long): Boolean
}
