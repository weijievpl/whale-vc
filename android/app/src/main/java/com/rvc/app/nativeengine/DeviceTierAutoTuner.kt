package com.rvc.app.nativeengine

/** Pure-Kotlin device/thread recommendations; no Android device-name heuristics are used. */
internal object DeviceTierAutoTuner {
    data class ThreadPlan(
        val featureThreads: Int,
        val synthThreads: Int,
        val totalThreads: Int,
        val serial: Boolean,
        val bigCoreIds: List<Int>,
    )

    /**
     * Base the parallel budget on eligible performance cores when topology is known; fall back
     * to logical cores when sysfs is unavailable. An 8-core flagship is tuned to four ORT workers.
     */
    fun recommend(
        logicalCores: Int,
        bigCoreIds: List<Int>,
        requestedFeatureThreads: Int = 0,
        requestedSynthThreads: Int = 0,
        requestedSerial: Boolean = false,
    ): ThreadPlan {
        val logical = logicalCores.coerceAtLeast(1)
        val eligible = bigCoreIds.filter { it >= 0 }.distinct().sorted()
        val capacity = if (eligible.isEmpty()) logical else minOf(logical, eligible.size)
        val (feature, synth) = if (requestedFeatureThreads != 0 || requestedSynthThreads != 0) {
            requestedFeatureThreads.coerceIn(1, 8) to requestedSynthThreads.coerceIn(1, 8)
        } else {
            when {
                capacity >= 4 -> 2 to 2
                capacity == 3 -> 1 to 2
                else -> 1 to 1
            }
        }
        return ThreadPlan(feature, synth, feature + synth, requestedSerial, eligible)
    }

    /**
     * Topology-aware recommendation preserving frequency-descending core order.
     * On 6-8 performance-core flagships (e.g. Snapdragon 8 Elite 6x3.53G + 2x4.32G),
     * allocates 3/3 threads across disjoint cores while keeping 2 cores free for audio IO and UI.
     */
    fun recommendForPrioritizedCores(
        logicalCores: Int,
        prioritizedBigCoreIds: List<Int>,
        requestedFeatureThreads: Int = 0,
        requestedSynthThreads: Int = 0,
        requestedSerial: Boolean = false,
    ): ThreadPlan {
        val logical = logicalCores.coerceAtLeast(1)
        val eligible = prioritizedBigCoreIds.filter { it >= 0 }.distinct()
        val capacity = if (eligible.isEmpty()) logical else minOf(logical, eligible.size)
        val (feature, synth) = if (requestedFeatureThreads != 0 || requestedSynthThreads != 0) {
            val baseFeat = when {
                capacity >= 6 -> 3
                capacity >= 4 -> 2
                else -> 1
            }
            val baseSynth = when {
                capacity >= 6 -> 3
                capacity >= 3 -> 2
                else -> 1
            }
            val f = if (requestedFeatureThreads != 0) requestedFeatureThreads.coerceIn(1, 8) else baseFeat
            val s = if (requestedSynthThreads != 0) requestedSynthThreads.coerceIn(1, 8) else baseSynth
            f to s
        } else {
            when {
                capacity >= 6 -> 3 to 3
                capacity >= 4 -> 2 to 2
                capacity == 3 -> 1 to 2
                else -> 1 to 1
            }
        }
        return ThreadPlan(feature, synth, feature + synth, requestedSerial, eligible)
    }

    enum class Profile { FLAGSHIP, MID, LOW_2BIG, LOW_1BIG }

    /**
     * Recommend a v0.9 default without changing an explicitly selected legacy tier.
     * RAM is a safety ceiling and the one-shot silent baseline catches unusually slow CPUs.
     */
    fun recommendProfile(bigCoreCount: Int, totalRamMb: Long, silentBaselineNanos: Long): Profile {
        val cores = bigCoreCount.coerceAtLeast(1)
        val ram = totalRamMb.coerceAtLeast(0L)
        val slow = silentBaselineNanos > 45_000_000L
        return when {
            cores <= 1 -> Profile.LOW_1BIG
            cores == 2 -> Profile.LOW_2BIG
            cores < 6 || ram < 6_000L || slow -> Profile.MID
            ram >= 8_000L && silentBaselineNanos in 1..18_000_000L -> Profile.FLAGSHIP
            else -> Profile.MID
        }
    }

    /** Small deterministic arithmetic probe; no audio I/O, model loading, or heap churn in loop. */
    fun measureSilentBaselineNanos(iterations: Int = 80_000): Long {
        val count = iterations.coerceIn(1_000, 500_000)
        var value = 0x13579BDF
        val start = System.nanoTime()
        repeat(count) { i -> value = (value xor i) * 1_664_525 + 1_013_904_223 }
        baselineSink = value
        return (System.nanoTime() - start).coerceAtLeast(1L)
    }

    @Volatile private var baselineSink: Int = 0

    /** Backward-compatible mapping for existing persisted tiers. */
    fun recommendTier(eligibleCoreCount: Int): NativeEngineTier = when {
        eligibleCoreCount <= 2 -> NativeEngineTier.POWER_SAVE
        eligibleCoreCount >= 6 -> NativeEngineTier.ADVANCED
        else -> NativeEngineTier.STANDARD
    }

    enum class NativeEngineTier { POWER_SAVE, STANDARD, ADVANCED }
}
