/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-187：大小核按型号分。每颗芯片都写成一棵假的 sysfs 加一份 /proc/cpuinfo，走和真机一样的读取路径。 */
class CoreSplitRealChipsTest {
    /** 同一档的几颗核。[part] 空 = cpuinfo 里没有这一项；[sharedL2] = 整簇共用二级缓存，否则每颗核各有各的。 */
    private data class Group(val ids: IntRange, val khz: Long, val part: String?, val implementer: String = "0x41", val sharedL2: Boolean = false)

    private class Chip(val name: String, val big: List<Int>, val power: DeviceTierAutoTuner.Profile?, vararg val groups: Group)

    private val a55 = "0xd05"
    private val sd4Gen4 = Chip("骁龙 4 Gen 4（红米 Note 17）", listOf(6, 7), DeviceTierAutoTuner.Profile.LOW_2BIG,
        Group(0..5, 1_958_400L, a55), Group(6..7, 2_304_000L, "0xd41"))
    private val dimensity1080 = Chip("天玑 1080", listOf(6, 7), DeviceTierAutoTuner.Profile.LOW_2BIG,
        Group(0..5, 2_000_000L, a55), Group(6..7, 2_600_000L, "0xd41"))
    private val helioG99 = Chip("Helio G99", listOf(6, 7), DeviceTierAutoTuner.Profile.LOW_2BIG,
        Group(0..5, 2_000_000L, a55), Group(6..7, 2_200_000L, "0xd0b"))
    /** Oryon 不在型号表里，走的是算力值或频率。 */
    private val sd8Elite = Chip("骁龙 8 至尊版", (0..7).toList(), DeviceTierAutoTuner.Profile.FLAGSHIP,
        Group(0..5, 3_532_800L, "0x001", "0x51", sharedL2 = true), Group(6..7, 4_320_000L, "0x001", "0x51", sharedL2 = true))
    private val sd8Gen3 = Chip("骁龙 8 Gen 3", (2..7).toList(), null,
        Group(0..1, 2_265_600L, "0xd80"), Group(2..4, 3_148_800L, "0xd81"), Group(5..6, 2_956_800L, "0xd81"), Group(7..7, 3_302_400L, "0xd82"))
    private val sd870 = Chip("骁龙 870", (4..7).toList(), null,
        Group(0..3, 1_804_800L, "0x805", "0x51"), Group(4..6, 2_419_200L, "0xd0d"), Group(7..7, 3_187_200L, "0xd0d"))
    private val chips = listOf(sd4Gen4, dimensity1080, helioG99, sd8Elite, sd8Gen3, sd870)

    private fun read(chip: Chip, models: Boolean = true, capacity: (Group) -> Int? = { null }): List<CpuCore> {
        val root = Files.createTempDirectory("chip").toFile()
        try {
            val info = StringBuilder()
            for (group in chip.groups) for (id in group.ids) {
                val cpu = File(root, "cpu$id")
                File(cpu, "cpufreq").mkdirs()
                File(cpu, "cache/index2").mkdirs()
                File(cpu, "cpufreq/cpuinfo_max_freq").writeText("${group.khz}\n")
                File(cpu, "cache/index2/shared_cpu_list").writeText(if (group.sharedL2) "${group.ids.first}-${group.ids.last}\n" else "$id\n")
                capacity(group)?.let { File(cpu, "cpu_capacity").writeText("$it\n") }
                info.append("processor\t: $id\nBogoMIPS\t: 38.40\nFeatures\t: fp asimd\nCPU implementer\t: ${group.implementer}\n")
                info.append("CPU architecture: 8\nCPU variant\t: 0x1\nCPU part\t: ${group.part}\nCPU revision\t: 0\n\n")
            }
            val cpuInfo = File(root, "cpuinfo").apply { writeText(if (models) info.toString() else "Hardware\t: 没有型号\n") }
            return CpuTopology.readOnlineCores(root, cpuInfo)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun everyChipIsSplitRightWhicheverClueThePhoneGives() {
        for (chip in chips) {
            assertEquals("${chip.name}：读得到型号", chip.big, CpuTopology.bigCoreIds(read(chip)))
            assertEquals("${chip.name}：只剩频率", chip.big, CpuTopology.bigCoreIds(read(chip, models = false)))
        }
    }

    @Test
    fun neitherStageNorItsWorkersEverLandOnALittleCore() {
        for (chip in chips) for (models in listOf(true, false)) {
            val cores = read(chip, models)
            val plan = CpuTopology.planHomogeneousStages(cores)
            val aux = CpuTopology.planAuxStages(cores)
            val little = cores.map { it.id } - chip.big.toSet()
            val used = plan.synCores + plan.featCores + aux.f0Cores + aux.synAltCores + CpuTopology.bigCoreIdsByFrequencyDesc(cores) +
                CpuTopology.workerCores(cores, plan.synCores, plan.synThreads, plan.featThreads + plan.synThreads, sameCluster = false)
            assertEquals("${chip.name} 型号=$models", emptyList<Int>(), used.filter { it in little })
            assertTrue(plan.synCores.isNotEmpty())
        }
    }

    @Test
    fun redmiNote17PutsTheGeneratorOnOneFastCoreAndFeaturesOnTheOther() {
        // 内核源码里这颗芯片的设备树没写算力值，这时八颗核都报 1024，不能当真。
        val cores = read(sd4Gen4) { 1024 }
        assertEquals(CoreBasis.MODEL, CpuTopology.split(cores).basis)
        val plan = CpuTopology.planHomogeneousStages(cores)
        assertEquals("阶段线程绑在列表的第一颗上", 6, plan.synCores.first())
        assertEquals(7, plan.featCores.first())
        assertEquals("八颗报一样的算力值，也不能当真", CoreBasis.FREQUENCY, CpuTopology.split(read(sd4Gen4, models = false) { 1024 }).basis)
    }

    @Test
    fun twoBigCoresPickTheHalfSecondTierAndFlagshipsKeepTheirs() {
        for (chip in chips) chip.power?.let { expected ->
            val count = CpuTopology.bigCoreIds(read(chip)).size
            assertEquals(chip.name, expected, DeviceTierAutoTuner.recommendProfile(count, totalRamMb = 8_192L, silentBaselineNanos = 1_000_000L))
        }
    }

    @Test
    fun flagshipPlansAreExactlyWhatTheyWere() {
        val elite = CpuTopology.planHomogeneousStages(read(sd8Elite))
        assertEquals(CpuTopology.HomogeneousStagePlan(featCores = listOf(0, 1), synCores = listOf(6, 7), featThreads = 2, synThreads = 2), elite)
        assertEquals(CpuTopology.AuxStagePlan(f0Cores = listOf(2, 3), synAltCores = listOf(4, 5)), CpuTopology.planAuxStages(read(sd8Elite)))
        val gen3 = CpuTopology.planHomogeneousStages(read(sd8Gen3))
        assertEquals(CpuTopology.HomogeneousStagePlan(featCores = listOf(7, 2), synCores = listOf(3, 4), featThreads = 2, synThreads = 2), gen3)
    }

    @Test
    fun kernelCapacityDecidesWhenTheModelIsUnknown() {
        fun unknown(chip: Chip) = Chip(chip.name, chip.big, null, *chip.groups.map { it.copy(part = "0xfff") }.toTypedArray())
        val note17 = read(unknown(sd4Gen4)) { if (it.ids.first == 0) 330 else 1024 }
        assertEquals(CoreBasis.CAPACITY, CpuTopology.split(note17).basis)
        assertEquals(listOf(6, 7), CpuTopology.bigCoreIds(note17))
        val elite = read(sd8Elite) { if (it.ids.first == 0) 790 else 1024 }
        assertEquals(CoreBasis.CAPACITY, CpuTopology.split(elite).basis)
        assertEquals("八个都是大核", (0..7).toList(), CpuTopology.bigCoreIds(elite))
    }

    @Test
    fun aSlowEfficiencyClusterOfPerformanceModelsStaysOut() {
        // 天玑 9400：能效簇是 A720，型号不是小核，但比最快核慢太多，推理线程等不起它。
        val d9400 = Chip("天玑 9400", (4..7).toList(), null,
            Group(0..3, 2_400_000L, "0xd81"), Group(4..6, 3_300_000L, "0xd82"), Group(7..7, 3_626_000L, "0xd85"))
        val split = CpuTopology.split(read(d9400))
        assertEquals(CoreBasis.MODEL, split.basis)
        assertEquals(d9400.big, split.big.map { it.id })
        // 八颗都是 A53：没有大核可认，按频率取快的那一半，不能一个都不剩。
        val octaA53 = Chip("八核 A53", (4..7).toList(), null, Group(0..3, 1_800_000L, "0xd03"), Group(4..7, 2_300_000L, "0xd03"))
        assertEquals(CoreBasis.FREQUENCY, CpuTopology.split(read(octaA53)).basis)
        assertEquals(octaA53.big, CpuTopology.bigCoreIds(read(octaA53)))
    }

    /** T-196：读不全型号的手机上，每颗核自己找线索。以前没读到型号的小核会被当成大核，生成器就绑上去了。 */
    @Test
    fun aLittleCoreNeverSlipsInBecauseItsModelIsMissing() {
        fun ids(cores: List<CpuCore>) = CpuTopology.bigCoreIds(cores)
        fun List<CpuCore>.forget(ids: IntRange, model: Boolean = true, frequency: Boolean = false, capacity: Boolean = false) = map {
            if (it.id !in ids) it else it.copy(
                model = if (model) null else it.model, maxFrequencyKHz = if (frequency) null else it.maxFrequencyKHz,
                capacity = if (capacity) null else it.capacity,
            )
        }
        val graded = read(sd4Gen4) { if (it.ids.first == 0) 380 else 1024 }
        val flat = read(sd4Gen4) { 1024 }
        val table = listOf(
            "T-191 反例一：1–5 号没有型号" to graded.forget(1..5),
            "T-191 反例二：0 号没有型号和频率" to graded.forget(0..0, frequency = true),
            "算力值全一样，靠频率" to flat.forget(1..5),
            "什么线索都没有的那颗，保守不用" to flat.forget(0..0, frequency = true, capacity = true),
            "小核一颗型号都没读到" to graded.forget(0..5),
            "小核的型号和算力都没有" to flat.forget(0..5, capacity = true),
            "大核的型号没读到，靠算力" to graded.forget(6..7),
            "大核的型号没读到，靠频率" to flat.forget(6..7),
            "大核里有一颗没读到" to flat.forget(7..7),
        )
        for ((case, cores) in table) {
            assertEquals(case, listOf(6, 7), ids(cores))
            val plan = CpuTopology.planHomogeneousStages(cores)
            assertEquals(case, setOf(6, 7), (plan.featCores + plan.synCores).toSet())
        }
    }

    @Test
    fun whatCannotBeToldIsSaidOutLoudAndUsedOnlyAsALastResort() {
        val cores = read(sd4Gen4)
        val blind = cores.map { if (it.id == 3) CpuCore(3, null) else it }
        assertEquals(listOf(3), CpuTopology.split(blind).unsure.map { it.id })
        assertTrue(CpuTopology.describe(blind).endsWith("大核=[6, 7] 小核=[0, 1, 2, 3, 4, 5] 说不准=[3]"))
        assertEquals(emptyList<CpuCore>(), CpuTopology.split(cores).unsure)

        // 同一簇共用缓存或频率的，认出一颗就等于认出整簇。
        val paired = cores.map { if (it.id >= 6) it.copy(l2ClusterKey = "l2:6-7") else it.copy(l2ClusterKey = "l2:0-5") }
        val oneOfEach = paired.map { if (it.id in listOf(2, 7)) CpuCore(it.id, null, it.l2ClusterKey) else it }
        assertEquals(listOf(6, 7), CpuTopology.bigCoreIds(oneOfEach))
        assertEquals(emptyList<CpuCore>(), CpuTopology.split(oneOfEach).unsure)

        // 认得出的全是小核，剩下两颗一点线索都没有：也只能是它们，但要写清楚说不准。
        val onlyLittleKnown = cores.map { if (it.id >= 6) CpuCore(it.id, null) else it }
        assertEquals(listOf(6, 7), CpuTopology.bigCoreIds(onlyLittleKnown))
        assertTrue(CpuTopology.describe(onlyLittleKnown).endsWith("说不准=[6, 7]"))

        // 只有一颗读得到频率，不能因为「它最快」就只用它。
        assertEquals((0..7).toList(), CpuTopology.bigCoreIds((0..7).map { CpuCore(it, if (it == 0) 1_958_400L else null) }))
    }

    /** 大核的算力值没读到时，读到的里面最高的那个不是满分：小核不能互相比着比成大核。 */
    @Test
    fun halfReadCapacitiesNeverPromoteTheLittleCores() {
        val cores = listOf(
            CpuCore(0, 1_958_400L, "l2:0", null, 330), CpuCore(1, 1_958_400L, "l2:1", null, 380),
            CpuCore(2, 2_304_000L, "l2:2", 0x41D41, null), CpuCore(3, 2_304_000L, "l2:3", 0x41D41, null),
        )
        assertEquals(listOf(2, 3), CpuTopology.bigCoreIds(cores))
        assertEquals("大核的型号也没读到，靠频率", listOf(2, 3), CpuTopology.bigCoreIds(cores.map { it.copy(model = null) }))
        assertEquals("读全了，照样是这两颗", listOf(2, 3), CpuTopology.bigCoreIds(cores.map { it.copy(model = null, capacity = it.capacity ?: 1024) }))
    }

    @Test
    fun halfWrittenCpuInfoIsIgnoredPerCore() {
        val text = "processor : 0\nCPU implementer : 0x41\nCPU part : 0xd05\n\nprocessor : 1\nCPU part : 0xd41\n\n" +
            "processor : 2\nCPU implementer : 0x41\nCPU part : 坏的\n\nprocessor : 3\nCPU implementer : 0x51\nCPU part : 0x001\n"
        assertEquals(mapOf(0 to 0x41D05, 3 to 0x51001), CpuTopology.parseModels(text))
        assertEquals(emptyMap<Int, Int>(), CpuTopology.parseModels(""))
        assertEquals(listOf("A55", "51:001", null), listOf(0x41D05, 0x51001, null).map(CoreModels::name))
    }

    @Test
    fun theReportSaysHowTheCoresWereToldApart() {
        val line = CpuTopology.describe(read(sd4Gen4) { 1024 })
        assertTrue(line, line.startsWith("cpu0:1958M/A55/算力1024,"))
        assertTrue(line, line.endsWith("cpu7:2304M/A78/算力1024 | 识别依据=核心型号 大核=[6, 7] 小核=[0, 1, 2, 3, 4, 5]"))
        assertTrue(CpuTopology.describe(read(sd4Gen4, models = false)).contains("cpu0:1958M,cpu1:1958M"))
        assertTrue(CpuTopology.describe(read(sd4Gen4, models = false)).contains("识别依据=最高频率 大核=[6, 7]"))
        assertEquals("未知", CpuTopology.describe(emptyList()))
    }
}
