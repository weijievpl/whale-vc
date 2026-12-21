package com.rvc.app.pthimport

import com.rvc.app.nativeengine.GeneratorBudget
import com.rvc.app.nativeengine.RouteController
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * T-107 F4（Astra v0.9.6 规格 2B）：末级 19 层 FP32 配方从 APK 自带 QDQ 骨架推导——12 套模板拓扑、
 * 17 入 / 19 出、19 W / 18 B 改 F、精确 A/F 计数、conv_post 无偏置、五级图拒绝、改图后无悬空输入。
 */
class Tail19PlanTest {
    private val kit = listOf(File("src/main/assets/pthkit.zip"), File("android/app/src/main/assets/pthkit.zip")).first { it.isFile }

    private fun <T> withTemplate(stem: String, block: (OnnxGraph.Model, PthImport.Plan, ByteArray) -> T): T = ZipFile(kit).use { z ->
        fun entry(leaf: String) = z.entries().toList().first { it.name.substringAfterLast('/') == leaf }
        val graph = z.getInputStream(entry("${stem}_qdq.onnx")).readBytes()
        val plan = PrecisionPlan.parseStrict(z.getInputStream(entry("$stem.plan")).readBytes().toString(Charsets.UTF_8))
        block(OnnxGraph.read(graph), plan, graph)
    }

    private val fourStage = listOf("v1_40k", "v2_32k", "v2_40k", "v2_48k").flatMap { b -> listOf("${b}_L35", "${b}_L55") }
    private val fiveStage = listOf("v1_32k", "v1_48k").flatMap { b -> listOf("${b}_L35", "${b}_L55") }

    @Test fun fourStageTemplatesDeriveTheExactSpecTopologyAndCounts() {
        for (stem in fourStage) withTemplate(stem) { model, plan, _ ->
            val d = Tail19Recipe.derive(model, plan)
            assertEquals(stem, 4, d.stages)
            assertEquals("$stem：19 个目标（18 残差卷积 + conv_post）", 19, d.targets.size)
            assertEquals("$stem：18 个偏置，conv_post 不造偏置", 18, d.biases.size)
            assertTrue(d.biases.none { it.contains("conv_post") })
            assertEquals("$stem：输入去重 17 组", 17, d.inputs.size)
            assertEquals("$stem：输出 19 组", 19, d.outputs.size)
            assertEquals("$stem：移除 36 个 Q", 36, d.removedQ)
            assertEquals("$stem：移除 73 个 DQ（36 + 19 + 18）", 73, d.removedDq)
            val rewritten = Tail19Recipe.rewritePlan(plan, d)
            assertEquals("$stem：R/W/B/A/F 353/152/151/277/50 → 353/133/133/241/87",
                mapOf('R' to 353, 'W' to 133, 'B' to 133, 'A' to 241, 'F' to 87), PrecisionPlan.counts(rewritten))
            val again = PrecisionPlan.parseStrict(Tail19Recipe.planText(rewritten))
            assertEquals("改写后的配方过严格解析（每个 R 恰一去向）", PrecisionPlan.counts(rewritten), PrecisionPlan.counts(again))
        }
    }

    @Test fun fiveStageTemplatesAreRejectedAndStayQdq() {
        for (stem in fiveStage) withTemplate(stem) { model, plan, _ ->
            assertEquals(5, Tail19Recipe.stagesOf(plan))
            try {
                Tail19Recipe.derive(model, plan)
                fail("$stem：五级图不得套用 9–11")
            } catch (e: Tail19Recipe.Rejected) {
                assertTrue(e.message!!.contains("12–14"))
            }
        }
    }

    private fun plannedInitializers(plan: PthImport.Plan): Set<String> = plan.rows.flatMap { r ->
        when (r.kind) {
            'W' -> listOf("${r.name}_quantized", "${r.name}_scale", "${r.name}_zero_point")
            'B' -> listOf("${r.name}_quantized", "${r.name}_quantized_scale", "${r.name}_quantized_zero_point")
            'A' -> listOf("${r.name}_scale", "${r.name}_zero_point")
            'F', 'H' -> listOf(r.name)
            else -> emptyList()
        }
    }.toSet()

    private fun dangling(model: OnnxGraph.Model, plan: PthImport.Plan): List<String> {
        val produced = model.nodes.flatMap { it.outputs }.toSet()
        val defined = produced + model.declared + plannedInitializers(plan)
        return model.nodes.flatMap { it.inputs }.filter { it.isNotEmpty() && it !in defined }
    }

    @Test fun rewrittenGraphHasNoDanglingInputsAndTargetsSkipQdq() {
        for (stem in fourStage) withTemplate(stem) { model, plan, _ ->
            assertTrue("$stem：原图在原配方下无悬空", dangling(model, plan).isEmpty())
            val d = Tail19Recipe.derive(model, plan)
            val newModel = OnnxGraph.read(Tail19Recipe.rewriteGraph(model, d))
            val newPlan = Tail19Recipe.rewritePlan(plan, d)
            assertEquals("$stem：节点少 109 个", model.nodes.size - 109, newModel.nodes.size)
            assertEquals("$stem：无悬空输入、无缺失 scale", emptyList<String>(), dangling(newModel, newPlan))
            val outs = newModel.nodes.flatMap { it.outputs }
            assertEquals("$stem：无重复输出", outs.size, outs.toSet().size)
            val producer = newModel.nodes.flatMap { n -> n.outputs.map { it to n } }.toMap()
            for (w in d.targets) {
                val conv = newModel.nodes.single { it.op == "Conv" && it.inputs.getOrNull(1) == w }
                assertNull("$stem：$w 的输入不再来自反量化", producer[conv.inputs[0]]?.takeIf { it.op == "DequantizeLinear" })
                assertTrue("$stem：$w 的输出不再接 Q", newModel.nodes.none { it.op == "QuantizeLinear" && it.inputs.firstOrNull() == conv.outputs[0] })
            }
        }
    }

    @Test fun derivationIsReproducibleAndTheRewriterKeepsEverythingElse() {
        withTemplate("v2_40k_L35") { model, plan, bytes ->
            assertArrayEquals("不删不改时逐字节还原", bytes, OnnxGraph.rewrite(model, emptySet(), emptyMap()))
            val a = Tail19Recipe.derive(model, plan)
            val g1 = Tail19Recipe.rewriteGraph(model, a)
            val m2 = OnnxGraph.read(bytes)
            val g2 = Tail19Recipe.rewriteGraph(m2, Tail19Recipe.derive(m2, plan))
            assertArrayEquals("推导可复现：图字节一致", g1, g2)
            val text = Tail19Recipe.planText(Tail19Recipe.rewritePlan(plan, a))
            val k1 = Tail19Recipe.recipeKey("v2_40k", 35, text, g1)
            assertEquals("摘要即身份", k1, Tail19Recipe.recipeKey("v2_40k", 35, text, g2))
            assertEquals("v2_40k_L35_live_tail19_r1", k1.recipeId)
            assertTrue("比原 QDQ 骨架小（删了 109 个节点）", g1.size < bytes.size)
        }
    }

    @Test fun failedCandidateNeverHoldsAThirdSessionAndFallsBackToQdq() {
        val budget = GeneratorBudget()
        val route = RouteController(hMs = 300)
        val base = budget.tryAcquire("A-QDQ")
        assertTrue(route.beginProbe())
        val probe = budget.tryAcquire("A-19")
        assertNull("探测中再建第三张被拒（禁止三开）", budget.tryAcquire("A-QNN"))
        route.probeFailed()
        budget.release(probe)
        assertEquals("探测失败：保持基础图", RouteController.State.BASE_READY, route.state)
        assertTrue(route.beginProbe())
        val cand = budget.tryAcquire("A-19")
        route.activate()
        val action = route.onBlock(RouteController.BlockSample(route.routeEpoch, 1, true, 100f, 50f, 10f, 1, 0, hardError = true))
        assertEquals(RouteController.Action.RequestFallback(1, RouteController.Reason.HARD_ERROR), action)
        assertTrue(route.confirmCpu(1))
        budget.release(cand)
        // 换角色：先退 A 的候选、归还额度，再建 B-QDQ；A-QDQ 待关闭期间最多两张。
        val bBase = budget.tryAcquire("B-QDQ")
        assertTrue(bBase != null && budget.active == 2)
        budget.release(base)
        assertTrue("全程峰值 ≤ 2", budget.peak <= GeneratorBudget.MAX)
        budget.release(bBase)
        assertEquals(0, budget.active)
    }
}
