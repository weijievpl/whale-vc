package com.rvc.app.nativeengine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-108 N2（Astra v0.9.6 规格 3.1）：按 ORT profile 判定放置，证据未知绝不标 NPU。 */
class ProviderProfileTest {
    private fun run(ts: Long, dur: Long) = """{"cat":"Session","name":"model_run","ph":"X","ts":$ts,"dur":$dur}"""
    private fun node(ts: Long, provider: String?, idx: Int, dur: Long = 100, name: String = "n${idx}_kernel_time"): String {
        val p = provider?.let { ""","provider":"$it"""" } ?: ""
        return """{"cat":"Node","name":"$name","ph":"X","ts":$ts,"dur":$dur,"args":{"op_name":"Conv","node_index":"$idx"$p}}"""
    }
    private fun profile(vararg e: String) = e.joinToString(",", "[", "]")
    private val q = ProviderProfile.QNN
    private val c = ProviderProfile.CPU

    @Test fun classifiesPlacementFromNodeEventsWithinRuns() {
        val cpuOnly = ProviderProfile.parse(profile(run(0, 1000), node(10, c, 1), node(20, c, 2), run(2000, 1000), node(2010, c, 1), node(2020, c, 2)))
        assertEquals(ProviderProfile.Placement.CPU_ONLY, cpuOnly.placement)
        assertEquals(2, cpuOnly.runs)
        assertEquals(2, cpuOnly.cpuUnits)
        assertEquals(2f, cpuOnly.cpuCallsPerRun, 0f)
        val mixed = ProviderProfile.parse(profile(run(0, 1000), node(10, q, 7, 500, "QNNExecutionProvider_QNN_1_kernel_time"), node(600, c, 3)))
        assertEquals(ProviderProfile.Placement.MIXED, mixed.placement)
        assertEquals(500L, mixed.qnnUs)
        val qnnOnly = ProviderProfile.parse(profile(run(0, 1000), node(10, q, 7), node(10, q, 7), run(2000, 1000), node(2010, q, 7)))
        assertEquals(ProviderProfile.Placement.QNN_ONLY_OBSERVED, qnnOnly.placement)
        assertEquals("融合单元按 provider + node_index 去重", 1, qnnOnly.qnnUnits)
        assertEquals("同一 run 内重复事件只计一次", 1f, qnnOnly.qnnCallsPerRun, 0f)
        assertTrue(qnnOnly.npuEvidence && mixed.npuEvidence)
        assertFalse(cpuOnly.npuEvidence)
        val outside = ProviderProfile.parse(profile(run(0, 100), node(10, c, 1), node(5000, q, 9)))
        assertEquals("run 边界外的事件（建图 / 预热）不计", ProviderProfile.Placement.CPU_ONLY, outside.placement)
    }

    @Test fun anythingUnprovableIsUnknown() {
        for ((why, json) in mapOf(
            "不是 JSON" to "{",
            "没有 run" to profile(node(10, c, 1)),
            "没有节点" to profile(run(0, 100)),
            "缺 provider" to profile(run(0, 100), node(10, null, 1)),
            "未知 EP" to profile(run(0, 100), node(10, "XnnpackExecutionProvider", 1)),
            "缺 args" to profile(run(0, 100), """{"cat":"Node","name":"x_kernel_time","ph":"X","ts":10,"dur":1}"""),
            "有 run 没关联到节点" to profile(run(0, 100), node(10, q, 1), run(1000, 100)),
        )) {
            val r = ProviderProfile.parse(json)
            assertEquals(why, ProviderProfile.Placement.UNKNOWN, r.placement)
            assertFalse("$why：不标 NPU", r.npuEvidence)
            assertEquals("$why：标签 CPU", "CPU", ProviderProfile.backendLabel(r))
        }
        assertEquals(ProviderProfile.Placement.UNKNOWN, ProviderProfile.parseFile(null).placement)
        assertEquals(ProviderProfile.Placement.UNKNOWN, ProviderProfile.parseFile(File("no-such-profile.json")).placement)
    }

    @Test fun labelsAndPersistenceOnlyCarryEvidence() {
        val qnnOnly = ProviderProfile.Result(ProviderProfile.Placement.QNN_ONLY_OBSERVED, 3, 1, 0, 1f, 0f, 9000, 0)
        val mixed = qnnOnly.copy(placement = ProviderProfile.Placement.MIXED, cpuUnits = 4)
        assertEquals("NPU", ProviderProfile.backendLabel(qnnOnly))
        assertEquals("NPU+CPU", ProviderProfile.backendLabel(mixed))
        assertEquals("CPU", ProviderProfile.backendLabel(qnnOnly.copy(placement = ProviderProfile.Placement.CPU_ONLY)))
        assertEquals("CPU", ProviderProfile.backendLabel(null))
        assertEquals(mixed, ProviderProfile.decode(ProviderProfile.encode(mixed)))
        assertNull("UNKNOWN 不作为证据读回", ProviderProfile.decode(ProviderProfile.encode(ProviderProfile.unknown("x"))))
        assertNull("损坏", ProviderProfile.decode("{"))
        val root = Files.createTempDirectory("t108-n2-").toFile()
        try {
            val k = "a".repeat(64)
            assertFalse("UNKNOWN 从不落盘", QnnContextCache.writePlacement(root, k, ProviderProfile.unknown("x")))
            assertNull(QnnContextCache.readPlacement(root, k))
            assertTrue(QnnContextCache.writePlacement(root, k, mixed))
            assertEquals(mixed, QnnContextCache.readPlacement(root, k))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun engineNeverClaimsNpuWithoutEvidence() {
        fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
        val engine = src("nativeengine/NativeRvcEngine.kt")
        assertTrue(engine.contains("@Volatile var backendInUse: String = \"CPU\"; private set"))
        assertFalse("不再在建会话或 run 成功后宣称 QNN", engine.contains("backendInUse = \"QNN\""))
        // T-110 P1-5：冷启动与热切共用 CandidateFlow（无证据即关掉候选、留在 CPU，见 GeneratorOwnershipTest 的逐点注入）。
        assertTrue("无证据不启用候选", engine.contains("hasEvidence = { it.npuEvidence },"))
        assertEquals("冷启动与热切都走同一条要证据的流程", 3, engine.split("openCandidate(").size - 1)
        assertTrue("角色已换 / 已停机不安装", engine.contains("if (!wanted()) false else {") &&
            engine.contains("val wanted = { running && activeGenerator === session && probeTicket.get() == ticket }"))
        assertTrue("报告头写放置证据", engine.contains("append(\" · 放置 \").append(placement.summary())"))
        val qnn = src("nativeengine/NativeQnn.kt")
        val admit = qnn.substringAfter("fun admit(").substringBefore("const val PROBE_RUNS")
        assertTrue("已有证据直接用，不重复 profile", admit.indexOf("readPlacement(root, key)?.let { return it }") in 0 until admit.indexOf("repeat(PROBE_RUNS)"))
        assertTrue("跑完即 endProfiling 并删文件", admit.contains("path = session.endProfiling()") && admit.contains("runCatching { File(it).delete() }"))
        assertTrue("纯 CPU 记零分区冷却", admit.contains("QnnFailurePolicy.FailureClass.UNSUPPORTED"))
        assertTrue("只在需要时开 profile", qnn.contains("qnn.profileFile?.let { enableProfiling(it.absolutePath) }"))
        assertNotNull(NativeQnn.PROBE_RUNS)
    }
}
