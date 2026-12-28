package com.rvc.app.nativeengine

/** Pure-Kotlin device/thread recommendations; device names are never used, and only [offersLongContext] looks at the chip. */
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

    /** T-187：真模型在这部手机上跑得动吗。 */
    enum class Fit { SMOOTH, TIGHT, OVER }

    /**
     * 整数循环量不出中端机的真实差距，所以第一次开变声时拿真模型试跑一段：[workMs] 是算完一段的用时，[blockMs] 是一段的时长。
     * 试跑时手机是凉的、也没有别的线程抢，真用起来只会更慢，所以八成以上就算吃紧，算不完就是跟不上。
     */
    fun fit(workMs: Long, blockMs: Int): Fit {
        val share = workMs * 100 / blockMs.coerceAtLeast(1)
        return when {
            share >= 100 -> Fit.OVER
            share >= TIGHT_SHARE -> Fit.TIGHT
            else -> Fit.SMOOTH
        }
    }

    private const val TIGHT_SHARE = 80

    /** 试跑结果记一次就够；换了手机、音色规格、音高算法或线程数，[config] 就变了，旧结果不作数。 */
    fun rememberFit(config: String, workMs: Long): String = "$workMs|$config"
    fun recallFit(saved: String?, config: String): Long? =
        saved?.takeIf { it.substringAfter('|', "") == config }?.substringBefore('|')?.toLongOrNull()?.takeIf { it > 0 }

    /** Backward-compatible mapping for existing persisted tiers. */
    fun recommendTier(eligibleCoreCount: Int): NativeEngineTier = when {
        eligibleCoreCount <= 2 -> NativeEngineTier.POWER_SAVE
        eligibleCoreCount >= 6 -> NativeEngineTier.ADVANCED
        else -> NativeEngineTier.STANDARD
    }

    enum class NativeEngineTier { POWER_SAVE, STANDARD, ADVANCED }

    /**
     * T-133：高音质档每秒要算的比标准档多一成半。真机耗时只有骁龙 8 Elite（SM8750）的，标准档中位用掉块长的一半；
     * 所以只在这一代和更新的旗舰芯片上给这个选项，同级的天玑从 9400（MT6991）算起。[soc] 是系统报的型号，读不到就不给。
     */
    fun offersLongContext(soc: String?): Boolean {
        val model = soc.orEmpty().trim().uppercase()
        fun since(family: String, first: Int) = model.startsWith(family) && (model.drop(2).take(4).toIntOrNull() ?: 0) >= first
        return since("SM8", 8750) || since("MT69", 6991)
    }
}
