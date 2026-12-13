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
