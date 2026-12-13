package com.rvc.app.nativeengine

import java.io.File

/** One online logical CPU and its maximum advertised frequency, in kHz when known. */
internal data class CpuCore(val id: Int, val maxFrequencyKHz: Long?)

/** Sysfs discovery and a deterministic big-core policy, kept independent of Android APIs. */
internal object CpuTopology {
    const val BIG_CORE_MIN_KHZ = 2_250_000L
    const val BIG_CORE_MIN_PERCENT_OF_MAX = 85L

    /**
     * A core is considered performance-class unless it is both below the absolute floor
     * and below 85% of the fastest observed core. Missing frequencies remain eligible.
     */
    fun bigCores(cores: List<CpuCore>): List<CpuCore> {
        val highest = cores.mapNotNull { it.maxFrequencyKHz }.maxOrNull()
        return cores.asSequence()
            .filter { core ->
                val frequency = core.maxFrequencyKHz
                frequency == null || highest == null ||
                    !(frequency < BIG_CORE_MIN_KHZ && frequency * 100 < highest * BIG_CORE_MIN_PERCENT_OF_MAX)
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
     * Partition performance cores into homogeneous same-frequency clusters so no ORT intra-op
     * thread pool ever spans heterogeneous L2/frequency clusters (which caused 2x barrier
     * slowdown on Snapdragon 8 Elite when mixing 4.32 GHz cpu6 and 3.53 GHz cpu0).
     *
     * On Snapdragon 8 Elite (6x3.53G + 2x4.32G):
     * - syn (heavier vocoder) -> [6, 7] (2 threads sharing the 4.32 GHz Prime 12 MB L2 cluster)
     * - feat (HuBERT + F0)    -> [0, 1] (2 threads sharing the 3.53 GHz Performance cluster)
     * - cpu2..cpu5 remain free for capture, playback, Bluetooth, WeChat, and UI.
     */
    fun planHomogeneousStages(cores: List<CpuCore>): HomogeneousStagePlan {
        val eligible = bigCores(cores)
        if (eligible.isEmpty()) return HomogeneousStagePlan(emptyList(), emptyList(), 1, 1)
        val clusters = eligible
            .groupBy { it.maxFrequencyKHz ?: -1L }
            .entries
            .sortedByDescending { it.key }
            .map { entry -> entry.value.map { it.id }.sorted() }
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
            else -> HomogeneousStagePlan(
                featCores = flat,
                synCores = flat,
                featThreads = 1,
                synThreads = 1,
            )
        }
    }

    /** Read online CPU IDs and per-CPU cpufreq values; callers can inject a list for JVM tests. */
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
            CpuCore(id, readFrequency(dir))
        }
    }

    private fun readFrequency(cpuDir: File): Long? {
        val cpufreq = File(cpuDir, "cpufreq")
        return readLong(File(cpufreq, "cpuinfo_max_freq"))
            ?: readLong(File(cpufreq, "scaling_max_freq"))
    }

    private fun readLong(file: File): Long? = runCatching {
        if (file.isFile) file.readText().trim().toLongOrNull() else null
    }.getOrNull()

    private val CPU_DIRECTORY = Regex("cpu([0-9]+)")
}
