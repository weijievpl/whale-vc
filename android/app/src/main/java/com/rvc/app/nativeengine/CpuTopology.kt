package com.rvc.app.nativeengine

import java.io.File

/** One online logical CPU, its max advertised frequency (kHz), and its sysfs L2/cluster key when readable. */
internal data class CpuCore(
    val id: Int,
    val maxFrequencyKHz: Long?,
    val l2ClusterKey: String? = null,
)

/** Sysfs discovery and a deterministic big-core policy, kept independent of Android APIs. */
internal object CpuTopology {
    const val BIG_CORE_MIN_KHZ = 2_250_000L
    const val BIG_CORE_MIN_PERCENT_OF_MAX = 85L

    /**
     * 频率再高，低于最快核 72% 的也算小核：骁龙 8 Gen 3 的 A520 标到 2.265 GHz，天玑 9400 的能效簇标到 2.4 GHz，
     * 只看绝对频率会被当成大核。性能核离最快核没有这么远：骁龙 870 的 A77 是 76%，骁龙 8 至尊版是 82%。
     */
    const val LITTLE_CORE_BELOW_PERCENT_OF_MAX = 72L

    /**
     * A core is considered performance-class unless it is far slower than the fastest observed core, or
     * both below the absolute floor and below 85% of it. Missing frequencies remain eligible.
     */
    fun bigCores(cores: List<CpuCore>): List<CpuCore> {
        val highest = cores.mapNotNull { it.maxFrequencyKHz }.maxOrNull()
        return cores.asSequence()
            .filter { core ->
                val frequency = core.maxFrequencyKHz
                frequency == null || highest == null || (
                    frequency * 100 >= highest * LITTLE_CORE_BELOW_PERCENT_OF_MAX &&
                        (frequency >= BIG_CORE_MIN_KHZ || frequency * 100 >= highest * BIG_CORE_MIN_PERCENT_OF_MAX)
                    )
            }
            .sortedBy { it.id }
            .toList()
    }

    fun bigCoreIds(cores: List<CpuCore>): List<Int> = bigCores(cores).map { it.id }

    /** Performance-class cores ordered fastest-first (null frequencies last, then CPU ID ascending). */
    fun bigCoreIdsByFrequencyDesc(cores: List<CpuCore>): List<Int> =
        bigCores(cores)
            .sortedWith(
                compareByDescending<CpuCore> { it.maxFrequencyKHz ?: Long.MIN_VALUE }
                    .thenBy { it.id },
            )
            .map { it.id }

    data class HomogeneousStagePlan(
        val featCores: List<Int>,
        val synCores: List<Int>,
        val featThreads: Int,
        val synThreads: Int,
    )

    /**
     * Partition performance cores into homogeneous L2/frequency clusters so no ORT intra-op
     * thread pool spans heterogeneous clusters (which caused 2x barrier slowdown on Snapdragon 8
     * Elite when mixing 4.32 GHz cpu6 and 3.53 GHz cpu0).
     *
     * Prefers real sysfs L2 cache topology (`cache/index2/shared_cpu_list`, fallback
     * `cpufreq/related_cpus`), falling back to maxFrequencyKHz grouping only when sysfs topology
     * is unavailable. Clusters are ordered by highest maxFrequencyKHz descending.
     */
    /** Homogeneous clusters ordered by highest maxFrequencyKHz descending (shared by stage planners). */
    private fun clustersOf(cores: List<CpuCore>): List<List<Int>> = bigCores(cores)
        .groupBy { core -> core.l2ClusterKey ?: "freq:${core.maxFrequencyKHz ?: -1L}" }
        .values
        .sortedWith(
            compareByDescending<List<CpuCore>> { group ->
                group.mapNotNull { it.maxFrequencyKHz }.maxOrNull() ?: Long.MIN_VALUE
            }.thenBy { group -> group.minOf { it.id } },
        )
        .map { group -> group.map { it.id }.sorted() }

    /**
     * 【性能 P6 / P7】特征簇里特征阶段没用到的同簇核：f0Cores 给并行音高线程，synAltCores 给「合成避开超大核」。
     * sm8750（6×3.53 GHz + 2×4.32 GHz）：特征 [0,1]、音高 [2,3]、合成备选 [4,5]。凑不出同簇 2 核时为空，
     * 调用方回退到原行为（音高串行 / 合成留在原簇），不跨簇。
     */
    data class AuxStagePlan(val f0Cores: List<Int>, val synAltCores: List<Int>)

    fun planAuxStages(cores: List<CpuCore>): AuxStagePlan {
        val clusters = clustersOf(cores)
        if (clusters.size >= 2 && clusters[0].size >= 2) {
            val second = clusters[1]
            return AuxStagePlan(
                f0Cores = if (second.size >= 4) second.subList(2, 4) else emptyList(),
                synAltCores = if (second.size >= 6) second.subList(4, 6) else emptyList(),
            )
        }
        return AuxStagePlan(emptyList(), emptyList())
    }

    fun planHomogeneousStages(cores: List<CpuCore>): HomogeneousStagePlan {
        val eligible = bigCores(cores)
        if (eligible.isEmpty()) return HomogeneousStagePlan(emptyList(), emptyList(), 1, 1)
        val clusters = clustersOf(cores)
        if (clusters.size >= 2) {
            val top = clusters[0]
            val second = clusters[1]
            if (top.size >= 2) {
                val syn = top.take(2)
                val feat = second.take(2)
                return HomogeneousStagePlan(
                    featCores = feat,
                    synCores = syn,
                    featThreads = feat.size.coerceIn(1, 2),
                    synThreads = 2,
                )
            }
            // Single Prime core (e.g. 1+3+4 SoCs): keep both stages inside homogeneous clusters.
            if (second.size >= 4) {
                return HomogeneousStagePlan(
                    featCores = second.subList(2, 4),
                    synCores = second.subList(0, 2),
                    featThreads = 2,
                    synThreads = 2,
                )
            }
            if (second.size >= 2) {
                return HomogeneousStagePlan(
                    featCores = top,
                    synCores = second.take(2),
                    featThreads = 1,
                    synThreads = 2,
                )
            }
        }
        val flat = clusters.flatten()
        return when {
            flat.size >= 4 -> HomogeneousStagePlan(
                featCores = flat.subList(0, 2),
                synCores = flat.subList(2, 4),
                featThreads = 2,
                synThreads = 2,
            )
            flat.size == 3 -> HomogeneousStagePlan(
                featCores = listOf(flat[0]),
                synCores = flat.subList(1, 3),
                featThreads = 1,
                synThreads = 2,
            )
            // 只有两个大核：两个阶段各先占一个，不能都挤在第一个上、让另一个空着。
            else -> HomogeneousStagePlan(
                featCores = flat.reversed(),
                synCores = flat,
                featThreads = 1,
                synThreads = 1,
            )
        }
    }

    /**
     * 某个阶段的 ORT 工作线程允许跑在哪些核上；空 = 不限制。
     *
     * 默认只管一件事：芯片有小核、大核又够全部 [totalThreads] 条推理线程用时，不许工作线程掉到小核上。
     * [sameCluster]（开发者对照）再收进与阶段线程同一档频率的核，不必等更慢的核上那一份；装不下就退回默认。
     * 这里按频率分组而不看二级缓存：不少芯片每个核独占二级缓存，按缓存分就只剩单核了。
     */
    fun workerCores(
        cores: List<CpuCore>, stageCores: List<Int>, stageThreads: Int, totalThreads: Int, sameCluster: Boolean,
    ): List<Int> {
        if (sameCluster) {
            val home = cores.firstOrNull { it.id == stageCores.firstOrNull() }
            val peers = bigCores(cores).filter { it.maxFrequencyKHz == home?.maxFrequencyKHz }.map { it.id }
            if (home != null && peers.size >= stageThreads) return peers
        }
        val big = bigCoreIds(cores)
        return if (big.size < cores.size && big.size >= totalThreads) big else emptyList()
    }

    /** Read online CPU IDs, cpufreq max values, and sysfs L2/cpufreq cluster keys. */
    fun readOnlineCores(cpuRoot: File = File("/sys/devices/system/cpu")): List<CpuCore> {
        val cpuDirs = cpuRoot.listFiles()
            ?.mapNotNull { dir ->
                val match = CPU_DIRECTORY.matchEntire(dir.name) ?: return@mapNotNull null
                val id = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                dir to id
            }
            ?.sortedBy { it.second }
            .orEmpty()

        return cpuDirs.mapNotNull { (dir, id) ->
            val onlineFile = File(dir, "online")
            val online = readLong(onlineFile)
            if (online == 0L) return@mapNotNull null
            CpuCore(id, readFrequency(dir), readClusterKey(dir))
        }
    }

    private fun readFrequency(cpuDir: File): Long? {
        val cpufreq = File(cpuDir, "cpufreq")
        return readLong(File(cpufreq, "cpuinfo_max_freq"))
            ?: readLong(File(cpufreq, "scaling_max_freq"))
    }

    private fun readClusterKey(cpuDir: File): String? {
        val l2 = readTrimmed(File(cpuDir, "cache/index2/shared_cpu_list"))
        if (!l2.isNullOrEmpty()) return "l2:$l2"
        val related = readTrimmed(File(cpuDir, "cpufreq/related_cpus"))
        if (!related.isNullOrEmpty()) return "cpufreq:$related"
        return null
    }

    private fun readTrimmed(file: File): String? = runCatching {
        if (file.isFile) file.readText().trim().takeIf { it.isNotEmpty() } else null
    }.getOrNull()

    private fun readLong(file: File): Long? = runCatching {
        if (file.isFile) file.readText().trim().toLongOrNull() else null
    }.getOrNull()

    private val CPU_DIRECTORY = Regex("cpu([0-9]+)")
}
