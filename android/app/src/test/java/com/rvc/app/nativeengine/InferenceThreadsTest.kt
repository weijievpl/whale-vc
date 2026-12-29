/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 测试专用：在当前线程上起一条原生线程，与 ORT 建工作线程的方式相同。 */
internal object NativeWorkerProbe {
    external fun nativeStart(): Long
    external fun nativeThreadId(handle: Long): Int
    external fun nativeStop(handle: Long)
}

/** T-130：推理线程不漂到小核。安卓版 ORT 不执行绑核配置，工作线程靠继承建会话线程的核掩码来管。 */
class InferenceThreadsTest {
    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    /** 老内核的行为：换 cpuset 时线程自己设过的核掩码一律作废。0 = 被测线程自己。 */
    private class FakeKernel(var cpuset: Long = 0xFF) : CoreMasks {
        val threads = HashMap<Int, Long>().apply { put(0, cpuset) }
        var writes = 0

        override fun read(threadId: Int): Long = threads[threadId] ?: 0L

        override fun write(mask: Long, threadId: Int): Boolean {
            writes++
            if (threadId !in threads || mask and cpuset == 0L) return false
            threads[threadId] = mask and cpuset
            return true
        }

        fun moveTo(cpus: Long) {
            cpuset = cpus
            threads.keys.toList().forEach { threads[it] = cpus }
        }
    }

    /** 出货的 C++ 桥 + 真实的 Linux 内核；单测进程里没有 libwhale_dsp.so，只能反射调它的私有入口。 */
    private object RealKernel : CoreMasks {
        private val int = Int::class.java
        private val readMask = AndroidCpuPin::class.java.getDeclaredMethod("nativeReadMask", int).apply { isAccessible = true }
        private val writeMask = AndroidCpuPin::class.java.getDeclaredMethod("nativeWriteMask", int, Long::class.java).apply { isAccessible = true }
        override fun read(threadId: Int) = readMask.invoke(AndroidCpuPin, threadId) as Long
        override fun write(mask: Long, threadId: Int) = writeMask.invoke(AndroidCpuPin, threadId, mask) as Boolean
    }

    private fun tasks(vararg names: Pair<Int, String>): File = Files.createTempDirectory("tasks").toFile().also { root ->
        for ((id, name) in names) File(root, "$id").apply { mkdirs() }.let { File(it, "comm").writeText("$name\n") }
    }

    @Test
    fun aPinnedStageThreadIsRepairedAfterACpusetSwitchWithoutFightingTheSystem() {
        val kernel = FakeKernel()
        val pin = ThreadPin(kernel)
        pin.pin(listOf(6))
        assertEquals(1L shl 6, pin.granted)
        repeat(100) { assertFalse(pin.keep()) }
        assertEquals("没被改过就只读不写", 1, kernel.writes)

        kernel.moveTo(0xFF)
        assertTrue("切一次前后台就被冲掉，下一块补回来", pin.keep())
        assertEquals(1L shl 6, kernel.read())
        assertFalse(pin.keep())

        kernel.moveTo(0x0F)
        assertTrue(pin.keep())
        assertEquals("后台不给这个核：先留在系统给的核上", 0x0FL, pin.granted)
        val writes = kernel.writes
        repeat(100) { assertFalse(pin.keep()) }
        assertEquals("不反复硬抢", writes, kernel.writes)
        kernel.moveTo(0xFF)
        assertTrue(pin.keep())
        assertEquals("回到前台又绑上", 1L shl 6, pin.granted)

        repeat(ThreadPin.MAX_CHANGES + 50) { kernel.moveTo(0xFF); pin.keep() }
        assertEquals("系统执意改回就不再跟它抢", ThreadPin.MAX_CHANGES, pin.changes)
        val unpinned = ThreadPin(FakeKernel()).apply { pin(emptyList()) }
        assertFalse("没有可绑的核就什么都不做", unpinned.keep())
    }

    @Test
    fun sessionsAreCreatedWithTheWorkersNameAndCoresAndTheCallerIsRestored() {
        val kernel = FakeKernel()
        val threads = InferenceThreads(kernel, tasks())
        threads.allowWorkers(mapOf(InferenceStage.SYNTH to listOf(6, 7), InferenceStage.FEATURE to emptyList()))
        val name = Thread.currentThread().name
        assertEquals("结果原样带回", 42, threads.creating(InferenceStage.SYNTH) {
            assertEquals(0xC0L, kernel.read())
            assertEquals("whale-ort-syn", Thread.currentThread().name)
            42
        })
        assertEquals(0xFFL, kernel.read())
        assertEquals(name, Thread.currentThread().name)
        threads.creating(InferenceStage.FEATURE) {
            assertEquals("没有限制的阶段不动核掩码，只起名字", 0xFFL, kernel.read())
            assertEquals("whale-ort-feat", Thread.currentThread().name)
        }
        assertTrue(runCatching { threads.creating(InferenceStage.SYNTH) { error("模型坏了") } }.isFailure)
        assertEquals("建会话失败也要还原", 0xFFL, kernel.read())
        assertEquals(name, Thread.currentThread().name)
        assertEquals("cpu6-7", threads.allowance(InferenceStage.SYNTH))
        assertEquals("不限", threads.allowance(InferenceStage.FEATURE))
        for (stage in InferenceStage.entries) assertTrue("线程名超过 15 个字符会被内核截断", stage.worker.length <= 15)
    }

    @Test
    fun workersAreFoundByNameRepairedWithTheFeatureThreadAndReportedFromTheKernel() {
        val kernel = FakeKernel()
        for (id in 101..104) kernel.threads[id] = 0xFF
        val root = tasks(101 to "whale-ort-syn", 102 to "whale-ort-feat", 103 to "rvc-playback", 104 to "whale-ort-syn")
        var jobs = 0
        val threads = InferenceThreads(kernel, root, background = { jobs++; it() })
        threads.allowWorkers(mapOf(InferenceStage.SYNTH to listOf(6, 7)))
        assertEquals("阶段线程未绑核 | ORT 工作线程 特征 1 条@cpu0-7 合成 2 条@cpu0-7 | 核掩码被系统改动 0 次", threads.describe())
        assertEquals(2, threads.repairWorkers())
        assertEquals("已经在该在的核上就不再写", 0, threads.repairWorkers())
        assertEquals("别的线程一概不碰", 0xFFL, kernel.read(103))

        threads.pin(InferenceStage.FEATURE, listOf(0))
        threads.keep(InferenceStage.FEATURE)
        assertEquals("平时不扫线程表", 0, jobs)
        kernel.moveTo(0xFF)
        threads.keep(InferenceStage.FEATURE)
        assertEquals("特征线程发现自己被改过，顺带把工作线程也补上", 1, jobs)
        assertEquals("特征=cpu0 | ORT 工作线程 特征 1 条@cpu0-7 合成 2 条@cpu6-7 | 核掩码被系统改动 1 次", threads.describe())
        root.deleteRecursively()
        assertTrue("读不到线程表时照样出报告", threads.describe().contains("ORT 工作线程 无"))

        val telemetry = AudioTimelineTelemetry(capacity = 4)
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(tierName = "STANDARD", blockMs = 300), startNanoTime = 1_000_000L)
        assertTrue(telemetry.formatMarkdownReport().contains("- 实际核心（读自内核）: 未上报"))
        telemetry.updateCoreSummary(threads::describe)
        assertTrue(telemetry.formatMarkdownReport().contains("- 实际核心（读自内核）: 特征=cpu0 | ORT 工作线程"))
    }

    @Test
    fun aNativeThreadBornInsideCreatingReallyInheritsTheNameAndTheCores() {
        HostNativeBuild.load()
        val before = RealKernel.read()
        assertTrue("读得到本线程的核掩码", before != 0L)
        val core = java.lang.Long.numberOfTrailingZeros(before)
        val threads = InferenceThreads(RealKernel)
        threads.allowWorkers(mapOf(InferenceStage.SYNTH to listOf(core)))
        val worker = threads.creating(InferenceStage.SYNTH) { NativeWorkerProbe.nativeStart() }
        try {
            assertEquals("建完会话，当前线程恢复原样", before, RealKernel.read())
            val id = NativeWorkerProbe.nativeThreadId(worker)
            assertEquals("真实内核：工作线程继承核掩码", 1L shl core, RealKernel.read(id))
            assertEquals("whale-ort-syn", File("/proc/self/task/$id/comm").readText().trim())
            assertTrue(threads.describe(), threads.describe().contains("合成 1 条@cpu$core"))
            if (java.lang.Long.bitCount(before) > 1) {
                assertTrue(RealKernel.write(before, id))
                assertEquals("掩码被冲掉后按名字找回来补绑", 1, threads.repairWorkers())
                assertEquals(1L shl core, RealKernel.read(id))
            }
        } finally {
            NativeWorkerProbe.nativeStop(worker)
        }
        assertEquals("线程不在了读到 0", 0L, RealKernel.read(Int.MAX_VALUE))
        assertFalse("空掩码不写", RealKernel.write(0L))
    }

    @Test
    fun littleCoresAreRecognisedByHowMuchSlowerTheyAre() {
        fun cores(vararg groups: Pair<Int, Long>) = groups.flatMap { (count, khz) -> List(count) { khz } }.mapIndexed { id, khz -> CpuCore(id, khz) }
        val gen3 = cores(2 to 2_265_600L, 3 to 3_148_800L, 2 to 2_956_800L, 1 to 3_302_400L)
        assertEquals("骁龙 8 Gen 3：标到 2.265 GHz 的 A520 仍是小核", (2..7).toList(), CpuTopology.bigCoreIds(gen3))
        val d9400 = cores(4 to 2_400_000L, 3 to 3_300_000L, 1 to 3_626_000L)
        assertEquals("天玑 9400：能效簇不算大核", (4..7).toList(), CpuTopology.bigCoreIds(d9400))
        val s870 = cores(4 to 1_804_800L, 3 to 2_419_200L, 1 to 3_187_200L)
        assertEquals("骁龙 870：A77 是大核", (4..7).toList(), CpuTopology.bigCoreIds(s870))
        val elite = cores(6 to 3_532_800L, 2 to 4_473_600L)
        assertEquals("骁龙 8 至尊版：八个都是大核", (0..7).toList(), CpuTopology.bigCoreIds(elite))
    }

    @Test
    fun workersStayOffLittleCoresByDefaultAndInsideTheClusterForTheExperiment() {
        fun workers(cores: List<CpuCore>, sameCluster: Boolean, total: Int, stage: (CpuTopology.HomogeneousStagePlan) -> List<Int>) =
            CpuTopology.workerCores(cores, stage(CpuTopology.planHomogeneousStages(cores)), 2, total, sameCluster)
        val sm8750 = (0..5).map { CpuCore(it, 3_532_800L) } + listOf(CpuCore(6, 4_320_000L), CpuCore(7, 4_320_000L))
        assertEquals("没有小核的芯片默认不限制", emptyList<Int>(), workers(sm8750, false, 6) { it.synCores })
        assertEquals(listOf(6, 7), workers(sm8750, true, 6) { it.synCores })
        assertEquals((0..5).toList(), workers(sm8750, true, 6) { it.featCores })
        val classic = (0..3).map { CpuCore(it, 1_800_000L) } + (4..6).map { CpuCore(it, 2_800_000L) } + CpuCore(7, 3_200_000L)
        assertEquals("有小核：只能在大核里挑", (4..7).toList(), workers(classic, false, 3) { it.synCores })
        assertEquals((4..6).toList(), workers(classic, true, 3) { it.synCores })
        assertEquals("单独一颗超大核装不下两条线程，退回默认", (4..7).toList(), workers(classic, true, 3) { it.featCores })
        assertEquals("手动线程数多过大核：不把它们挤在一起", emptyList<Int>(), workers(classic, false, 5) { it.synCores })
        val privateL2 = classic.map { it.copy(l2ClusterKey = "l2:${it.id}") }
        assertEquals((4..7).toList(), workers(privateL2, false, 4) { it.synCores })
        assertEquals("每个核独占二级缓存时按频率分组", (4..6).toList(), workers(privateL2, true, 4) { it.synCores })
        val summary = InferenceSchedulePolicy.summary(InferenceSchedule(workersInCluster = true), null, null, null)
        assertTrue(summary.endsWith(" | P9 ORT 工作线程收进同簇=开"))
        assertFalse("默认关：先拿真机 A/B 数据再决定", InferenceSchedule().workersInCluster)
    }

    @Test
    fun withOnlyTwoBigCoresTheTwoStagesDoNotShareOne() {
        val dimensity1080 = (0..5).map { CpuCore(it, 2_000_000L) } + listOf(CpuCore(6, 2_600_000L), CpuCore(7, 2_600_000L))
        val plan = CpuTopology.planHomogeneousStages(dimensity1080)
        assertEquals("阶段线程绑在各自列表的第一个核上", setOf(6, 7), setOf(plan.featCores.first(), plan.synCores.first()))
    }

    @Test
    fun masksReadLikeCoreLists() {
        assertEquals(0b1101L, CpuPin.maskOf(listOf(0, 2, 3, 3, -1, 64)))
        assertEquals("cpu0,2-3", CpuPin.describe(0b1101L))
        assertEquals("cpu0-7", CpuPin.describe(0xFFL))
        assertEquals("cpu63", CpuPin.describe(1L shl 63))
        assertEquals("cpu62-63", CpuPin.describe(3L shl 62))
        assertEquals("未读到", CpuPin.describe(0L))
    }

    @Test
    fun everySessionGoesThroughCreatingAndNothingReliesOnTheIgnoredOrtOption() {
        val engine = source("nativeengine/NativeRvcEngine.kt")
        val sessions = Regex("NativeOrtLoad\\.create\\(env, |NativeQnn\\.openSession\\(").findAll(engine).count()
        assertEquals("基础图 / 热切换 / 末级 FP32 / 快速声码器的前半张 / NPU / HuBERT / v1 头 / FCPE / RMVPE", 9, sessions)
        val wrapped = Regex("inferenceThreads\\.creating\\(InferenceStage\\.\\w+\\) \\{ (NativeOrtLoad\\.create\\(env, |NativeQnn\\.openSession\\()")
        assertEquals("每一张图都在 creating 里建", sessions, wrapped.findAll(engine).count())
        assertFalse("安卓版 ORT 不执行这个选项，设了只会让人误以为绑上了", engine.contains("\"session.intra_op_thread_affinities\""))
        for (stage in listOf("FEATURE", "PITCH", "SYNTH")) {
            assertTrue(engine.contains("inferenceThreads.pin(InferenceStage.$stage, pinCores)"))
            assertTrue(engine.contains("inferenceThreads.keep(InferenceStage.$stage)"))
        }
        assertTrue(engine.contains("prefs.getBoolean(InferenceSchedulePolicy.KEY_WORKERS_IN_CLUSTER, false)"))
        assertTrue(source("GlassSettingsScreen.kt").substringAfter("private fun InferenceScheduleSwitches()")
            .contains("InferenceSchedulePolicy.KEY_WORKERS_IN_CLUSTER, on"))

        val externals = Regex("external fun (\\w+)\\(").findAll(source("nativeengine/CpuPin.kt")).map { it.groupValues[1] }.toList()
        val exported = Regex("Java_com_rvc_app_nativeengine_AndroidCpuPin_(\\w+)\\(")
            .findAll(HostNativeBuild.appFile("src/main/cpp/cpu_pin.cpp").readText()).map { it.groupValues[1] }.toList()
        assertEquals(listOf("nativeReadMask", "nativeWriteMask"), externals)
        assertEquals(externals, exported)
        assertTrue("采集线程上的人声检测只用一条线程",
            source("nativeengine/SileroVadAssets.kt").substringAfter("class SileroVadOrtAdapter(").contains("options.setIntraOpNumThreads(1)"))
    }
}
