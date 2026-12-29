package com.rvc.app.nativeengine

import java.io.File

/**
 * One online logical CPU, its max advertised frequency (kHz), and its sysfs L2/cluster key when readable.
 *
 * [model] 是 /proc/cpuinfo 里的 implementer 左移 12 位并上 part，编号同内核的 cputype.h。
 * [capacity] 是内核给的算力值，最强的核 1024；设备树没写时内核给每颗核都填 1024，等于没说。
 */
internal data class CpuCore(
    val id: Int,
    val maxFrequencyKHz: Long?,
    val l2ClusterKey: String? = null,
    val model: Int? = null,
    val capacity: Int? = null,
)

/** 大小核是凭什么分出来的，写进诊断报告。 */
internal enum class CoreBasis(val label: String) { MODEL("核心型号"), CAPACITY("算力值"), FREQUENCY("最高频率") }

/** 核心型号表：内核 arch/arm64/include/asm/cputype.h 里手机会用到的那些。 */
internal object CoreModels {
    private const val ARM = 0x41 shl 12
    private const val QCOM = 0x51 shl 12

    private val little = mapOf(
        ARM or 0xD03 to "A53", ARM or 0xD04 to "A35", ARM or 0xD05 to "A55", ARM or 0xD46 to "A510",
        ARM or 0xD80 to "A520", ARM or 0xD8A to "C1-Nano", ARM or 0xD8F to "A320",
        QCOM or 0x801 to "Kryo2xx银", QCOM or 0x803 to "Kryo3xx银", QCOM or 0x805 to "Kryo4xx银",
    )
    private val performance = mapOf(
        ARM or 0xD07 to "A57", ARM or 0xD08 to "A72", ARM or 0xD09 to "A73", ARM or 0xD0A to "A75", ARM or 0xD0B to "A76",
        ARM or 0xD0D to "A77", ARM or 0xD41 to "A78", ARM or 0xD4B to "A78C", ARM or 0xD47 to "A710", ARM or 0xD4D to "A715",
        ARM or 0xD81 to "A720", ARM or 0xD87 to "A725", ARM or 0xD44 to "X1", ARM or 0xD4C to "X1C", ARM or 0xD48 to "X2",
        ARM or 0xD4E to "X3", ARM or 0xD82 to "X4", ARM or 0xD85 to "X925", ARM or 0xD8B to "C1-Pro",
        ARM or 0xD90 to "C1-Premium", ARM or 0xD8C to "C1-Ultra",
        QCOM or 0x800 to "Kryo2xx金", QCOM or 0x802 to "Kryo3xx金", QCOM or 0x804 to "Kryo4xx金",
    )

    fun of(implementer: Int, part: Int): Int = (implementer shl 12) or part
    fun isLittle(model: Int?): Boolean = model != null && little.containsKey(model)
    fun isPerformance(model: Int?): Boolean = model != null && performance.containsKey(model)

    /** 表里没有的写原始编号，方便以后补进来；没读到返回空。 */
    fun name(model: Int?): String? =
        model?.let { little[it] ?: performance[it] ?: "%x:%03x".format(it shr 12, it and 0xFFF) }
}

/** Sysfs discovery and a deterministic big-core policy, kept independent of Android APIs. */
internal object CpuTopology {
    const val BIG_CORE_MIN_KHZ = 2_250_000L
    const val BIG_CORE_MIN_PERCENT_OF_MAX = 85L

    /**
     * 频率再高，低于最快核 72% 的也不算大核：骁龙 8 Gen 3 的 A520 标到 2.265 GHz，天玑 9400 的能效簇标到 2.4 GHz，
     * 只看绝对频率会被当成大核。性能核离最快核没有这么远：骁龙 870 的 A77 是 76%，骁龙 8 至尊版是 82%。
     */
    const val LITTLE_CORE_BELOW_PERCENT_OF_MAX = 72L

    /** 算力不到最强核一半的算小核；只在型号认不出时用。 */
    const val LITTLE_CORE_BELOW_PERCENT_OF_CAPACITY = 50

    /** 内核给最强的那颗核打的分。有几颗没读到时，不能拿读到的里面最高的当满分。 */
    const val FULL_CAPACITY = 1024

    /** 小核 [little] 和离最快核太远的能效核都不在 [big] 里。[unsure] 是什么线索都没有的，见 [split]。 */
    data class CoreSplit(val big: List<CpuCore>, val little: List<CpuCore>, val basis: CoreBasis, val unsure: List<CpuCore> = emptyList())

    /**
     * 分大小核。先认型号：A55 标多高的频率都是小核。型号认不出再看内核给的算力值，都没有才看频率。
     *
     * T-187：以前只看频率，“达到最快核 85%”就算大核。骁龙 4 Gen 4 的 A55 是 1,958,400，A78 是 2,304,000 kHz，
     * 正好 85.000%，八颗核全成了大核，生成器被绑到小核上。Helio G99、天玑 700 这类（A55 标到大核的九成）同样中招。
     *
     * T-196：一颗一颗地认。以前只要有一颗认出是小核，其余没读到型号的就全当大核。现在没读到型号的那颗自己看算力值，
     * 再看频率，再看和它同一簇的是什么；都没有就算说不准，不拿它跑重活。一颗大核都认不出来时，才用说不准的那些。
     */
    fun split(cores: List<CpuCore>): CoreSplit {
        val strongest = (cores.mapNotNull { it.capacity }.maxOrNull() ?: 0).let { if (cores.all { core -> core.capacity != null }) it else maxOf(it, FULL_CAPACITY) }
        val graded = cores.any { it.capacity != null && it.capacity != strongest }
        // 八颗都是小核的芯片，型号分不出快慢。
        val onlyLittle = cores.all { CoreModels.isLittle(it.model) }
        val frequencies = cores.mapNotNull { it.maxFrequencyKHz }
        val highest = frequencies.maxOrNull() ?: 0L
        val lowest = frequencies.minOrNull() ?: 0L
        val fastestLittle = if (onlyLittle) 0L else cores.filter { CoreModels.isLittle(it.model) }.mapNotNull { it.maxFrequencyKHz }.maxOrNull() ?: 0L

        fun byModel(core: CpuCore): Boolean? = when {
            onlyLittle -> null
            CoreModels.isLittle(core.model) -> false
            CoreModels.isPerformance(core.model) -> true
            else -> null
        }
        fun byCapacity(core: CpuCore): Boolean? =
            if (graded) core.capacity?.let { it * 100 >= strongest * LITTLE_CORE_BELOW_PERCENT_OF_CAPACITY } else null
        fun byFrequency(core: CpuCore): Boolean? {
            val frequency = core.maxFrequencyKHz ?: return null
            // 读到的都一样、又有几颗没读到：说「它最快」没有意义。
            if (highest == lowest && frequencies.size < cores.size) return null
            if (frequency <= fastestLittle) return false
            // 不到 2.25 GHz 又是全机最慢的一档，就是小核，离最快核再近也不算。
            return frequency >= BIG_CORE_MIN_KHZ || frequency == highest ||
                (frequency > lowest && frequency * 100 >= highest * BIG_CORE_MIN_PERCENT_OF_MAX)
        }
        fun tooSlow(core: CpuCore): Boolean =
            core.maxFrequencyKHz.let { it != null && it * 100 < highest * LITTLE_CORE_BELOW_PERCENT_OF_MAX }

        val told = cores.associate { core -> core.id to (byModel(core) ?: byCapacity(core) ?: byFrequency(core))?.let { it && !tooSlow(core) } }
        fun verdict(core: CpuCore): Boolean? = told[core.id]
            ?: cores.firstOrNull { it.l2ClusterKey != null && it.l2ClusterKey == core.l2ClusterKey && told[it.id] != null }?.let { told[it.id] }

        val sorted = cores.sortedBy { it.id }
        val unsure = sorted.filter { verdict(it) == null }
        val big = sorted.filter { verdict(it) == true }.ifEmpty { unsure }
        val basis = when {
            cores.any { byModel(it) != null } -> CoreBasis.MODEL
            graded -> CoreBasis.CAPACITY
            else -> CoreBasis.FREQUENCY
        }
        return CoreSplit(big, sorted.filter { it !in big }, basis, unsure)
    }

    /** Performance-class cores ordered by CPU ID; see [split]. */
    fun bigCores(cores: List<CpuCore>): List<CpuCore> = split(cores).big

    /** 诊断报告里的一行：每颗核的频率、型号、算力值，凭什么分的，分成了什么样。 */
    fun describe(cores: List<CpuCore>): String {
        if (cores.isEmpty()) return "未知"
        val split = split(cores)
        val each = cores.sortedBy { it.id }.joinToString(",") { core ->
            "cpu${core.id}:${core.maxFrequencyKHz?.div(1000L) ?: "?"}M" +
                (CoreModels.name(core.model)?.let { "/$it" } ?: "") + (core.capacity?.let { "/算力$it" } ?: "")
        }
        return "$each | 识别依据=${split.basis.label} 大核=${split.big.map { it.id }} 小核=${split.little.map { it.id }}" +
            if (split.unsure.isEmpty()) "" else " 说不准=${split.unsure.map { it.id }}"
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
     * `cpufreq/related_cpus`), falling back to core model + capacity + maxFrequencyKHz only when
     * sysfs topology is unavailable. Clusters are ordered by highest maxFrequencyKHz descending.
     */
    /** Homogeneous clusters ordered by highest maxFrequencyKHz descending (shared by stage planners). */
    private fun clustersOf(cores: List<CpuCore>): List<List<Int>> = bigCores(cores)
        .groupBy { core -> core.l2ClusterKey ?: "type:${core.model}:${core.capacity}:${core.maxFrequencyKHz ?: -1L}" }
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

    /** T-189：声码器用几条线程（含合成线程自己），帮手待在哪些核上；空 = 不限制。 */
    data class DecoderCrew(val cores: List<Int>, val workers: Int)

    /**
     * 声码器只用大核。天玑 1080 上只用两颗大核，两次都在 90 ms 上下；把四颗小核也叫上，一次 77 ms、一次 162 ms，
     * 因为大核要停下来等小核手里的最后一份（T-188）。
     *
     * 有两颗大核就至少用两条线程：那颗芯片上一颗大核算完整个声码器估计要三百多毫秒，标准档一段才 300 毫秒。
     * 帮手会和特征线程抢同一颗核，但活是一小份一小份领的，它慢了主线程就多领。[exact] = 用户自己指定了条数。
     * 先用合成阶段那一簇，不够才用别的大核。
     */
    fun decoderCrew(cores: List<CpuCore>, synthCores: List<Int>, wanted: Int, exact: Boolean = false): DecoderCrew {
        val big = bigCoreIds(cores)
        val workers = (if (exact) wanted else maxOf(wanted, 2)).coerceIn(1, if (big.isEmpty()) 2 else big.size)
        val home = synthCores.filter { it in big }
        return DecoderCrew(if (home.size >= workers) home else big, workers)
    }

    /** Read online CPU IDs, cpufreq max values, sysfs L2/cpufreq cluster keys, core models and kernel capacities. */
    fun readOnlineCores(
        cpuRoot: File = File("/sys/devices/system/cpu"), cpuInfo: File = File("/proc/cpuinfo"),
    ): List<CpuCore> {
        val models = parseModels(runCatching { cpuInfo.readText() }.getOrDefault(""))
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
            CpuCore(id, readFrequency(dir), readClusterKey(dir), models[id], readLong(File(dir, "cpu_capacity"))?.toInt())
        }
    }

    /** /proc/cpuinfo 每颗在线的核一段：processor、CPU implementer、CPU part。缺一样就当没读到。 */
    internal fun parseModels(cpuInfo: String): Map<Int, Int> {
        val models = HashMap<Int, Int>()
        var id: Int? = null
        var implementer: Int? = null
        for (line in cpuInfo.lineSequence()) {
            val value = line.substringAfter(':', "").trim()
            when (line.substringBefore(':').trim()) {
                "processor" -> { id = value.toIntOrNull(); implementer = null }
                "CPU implementer" -> implementer = hex(value)
                "CPU part" -> {
                    val part = hex(value)
                    val cpu = id
                    val vendor = implementer
                    if (cpu != null && vendor != null && part != null) models[cpu] = CoreModels.of(vendor, part)
                }
            }
        }
        return models
    }

    private fun hex(value: String): Int? = value.removePrefix("0x").toIntOrNull(16)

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
