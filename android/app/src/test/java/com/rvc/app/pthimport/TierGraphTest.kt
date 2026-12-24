/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.RoleManager
import com.rvc.app.nativeengine.NativeEngineConfig.Tier
import com.rvc.app.nativeengine.StreamQdqRole
import java.io.File
import java.util.zip.ZipFile
import kotlin.io.path.createTempDirectory
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-133：换到另一档时，从已有的那张生成器图补出缺的那张，不用重新导入。 */
class TierGraphTest {
    private val kit = listOf(File("src/main/assets/pthkit.zip"), File("android/app/src/main/assets/pthkit.zip")).first { it.isFile }
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
    private fun kitFile(leaf: String): ByteArray = ZipFile(kit).use { z -> z.getInputStream(z.getEntry(leaf)).use { it.readBytes() } }

    private fun <R> inFiles(block: (File) -> R): R {
        val dir = createTempDirectory("tier-graph").toFile()
        try {
            return block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 走一遍真正的写盘步骤：[template] 后面接上几张小权重。 */
    private fun converted(template: ByteArray): ByteArray = inFiles { dir ->
        val plan = PthImport.parsePlan(
            listOf(
                "R\tn.conv\tconv.weight\tplain\t4,3,5", "W\tn.conv\t0", "R\tn.table\temb_g.weight\tplain\t2,8", "F\tn.table",
                "R\tn.conv.bias\tconv.bias\tplain\t4", "B\tn.conv.bias\tact_in\tn.conv", "A\tact_in",
            ).joinToString("\n"),
        )
        val quantized = File(dir, "int8")
        val f32 = File(dir, "f32.tpl").apply { writeBytes(ByteArray(64)) }
        val pending = PthImport.assemble(plan, { sink ->
            sink.onWeight("n.conv", FloatArray(60) { (it - 30) / 7f }, listOf(4, 3, 5))
            sink.onWeight("n.table", FloatArray(16) { it / 3f }, listOf(2, 8))
            sink.onWeight("n.conv.bias", FloatArray(4) { it - 1.5f }, listOf(4))
        }, f32, File(dir, "f32"), quantized)
        val out = File(dir, "out.onnx")
        val ranges = PthImport.Ranges(mapOf("act_in" to -0.7f), mapOf("act_in" to 1.9f))
        PthImport.finish(plan, File(dir, "qdq.tpl").apply { writeBytes(template) }, ranges, pending, quantized, out)
        out.readBytes()
    }

    private fun install(filesDir: File, id: String, graph: ByteArray, frames: Int = 35, sr: Int = 40_000, version: String = "v2"): StreamQdqRole {
        val stage = File(RoleManager.rolesDir(filesDir), ".pth-stage-$id").apply { mkdirs() }
        val made = File(stage, id + PthInstall.suffixes[if (frames == 35) 0 else 1]).apply { writeBytes(graph) }
        RoleManager.registerImportedRole(filesDir, id, made.takeIf { frames == 35 }, made.takeIf { frames == 55 }, null, sr, version, true, mapOf(made.name to 48_000))
        return StreamQdqRole.open(File(RoleManager.rolesDir(filesDir), id))
    }

    private fun make(filesDir: File, role: StreamQdqRole, frames: Int, free: Long = Long.MAX_VALUE, dryRun: (File) -> ModelCheck.DryRun = { ModelCheck.DryRun(null, frames * 480L) }) =
        TierGraph.make(filesDir, role, frames, { kit.inputStream() }, { free }, dryRun)

    /** 补图能成立，靠的就是这两条。 */
    @Test fun bothFrameCountsShareOneRecipeAndDifferOnlyInConstants() {
        for (base in TemplateFit.templates.keys) {
            assertArrayEquals("$base 的权重清单", kitFile("${base}_L35.plan"), kitFile("${base}_L55.plan"))
            val short = OnnxGraph.read(kitFile("${base}_L35_qdq.onnx")).nodes
            val long = OnnxGraph.read(kitFile("${base}_L55_qdq.onnx")).nodes
            assertEquals(short.map { listOf(it.op, it.inputs, it.outputs) }, long.map { listOf(it.op, it.inputs, it.outputs) })
            val differ = short.indices.filter { !short[it].raw.contentEquals(long[it].raw) }
            assertTrue("$base 两张图不一样", differ.isNotEmpty())
            assertEquals("$base 只差常量", setOf("Constant"), differ.map { short[it].op }.toSet())
        }
    }

    /** 补出来的图，和用同样的校准值重新转换一遍逐字节相同；两个方向都行，原来的那张不动。 */
    @Test fun theOtherGraphIsWhatAFreshConversionWouldGive() = inFiles { files ->
        val short = converted(kitFile("v2_40k_L35_qdq.onnx"))
        val long = converted(kitFile("v2_40k_L55_qdq.onnx"))
        val mira = install(files, "mira", short)
        assertTrue(TierGraph.has(mira, Tier.STANDARD) && TierGraph.has(mira, Tier.ADVANCED))
        assertFalse(TierGraph.has(mira, Tier.POWER_SAVE))
        val both = make(files, mira, 55)
        val made = both.generatorFor(Tier.POWER_SAVE)
        assertEquals("mira_stream_b50_qdq.onnx", made.name)
        assertArrayEquals(long, made.readBytes())
        assertEquals("输出采样率按干跑的长度记", 48_000, both.recordedOutputRate(made))
        assertArrayEquals("原来的图不动", short, both.generatorFor(Tier.STANDARD).readBytes())
        assertEquals("输出采样率的老记录还在", 48_000, both.recordedOutputRate(both.generatorFor(Tier.STANDARD)))
        assertTrue(Tier.entries.all { TierGraph.has(both, it) })
        assertEquals("验签的清单里是两张", 2, JSONObject(File(both.dir, "manifest.json").readText()).getJSONArray("files").length())

        val nova = make(files, install(files, "nova", long, frames = 55), 35)
        assertArrayEquals(short, nova.generatorFor(Tier.STANDARD).readBytes())
        assertEquals("没留下暂存目录", setOf("mira", "nova"), RoleManager.rolesDir(files).list()?.toSet())
    }

    /** MRF 款的模板是在手机上改出来的，补图时照样改一遍。 */
    @Test fun anMrfVoiceIsRecognisedByItsOwnTemplate() = inFiles { files ->
        val harmonics = 9
        val mix = PthImport.initMsg("n.${PthTraits.SOURCE_MIX}", PthImport.FLOAT, listOf(1, harmonics), ByteArray(4 * harmonics))
        val short = MrfTemplate.quantized(kitFile("v2_32k_L35_qdq.onnx"), harmonics) + mix
        val long = MrfTemplate.quantized(kitFile("v2_32k_L55_qdq.onnx"), harmonics) + mix
        val role = make(files, install(files, "mrf", short, sr = 32_000), 55)
        assertArrayEquals(long, role.generatorFor(Tier.POWER_SAVE).readBytes())
        val file = role.generatorFor(Tier.STANDARD)
        assertEquals(listOf(1, harmonics), InitializerDigests.shape(file, "n.${PthTraits.SOURCE_MIX}"))
        assertNull(InitializerDigests.shape(file, "n.no_such_tensor"))
    }

    /** 任何一步不对，装好的音色一个字节都不能变。 */
    @Test fun nothingInstalledChangesWhenItCannotBeDone() = inFiles { files ->
        val role = install(files, "mira", converted(kitFile("v2_40k_L35_qdq.onnx")))
        val foreign = install(files, "pc", kitFile("v2_48k_L35_qdq.onnx") + ByteArray(8))
        fun snapshot() = RoleManager.rolesDir(files).walkTopDown().filter { it.isFile }.associate { it.relativeTo(files).path to sha256Of(it) }
        val before = snapshot()

        val full = assertThrows(TierGraph.Refused::class.java) { make(files, role, 55, free = 1_000) }
        assertTrue("说清是空间不够、要多少：${full.message}", full.message.orEmpty().let { "存储空间不足" in it && "约需 3 MB" in it })
        val failures = listOf(
            "别处转换的图" to { make(files, foreign, 55) },
            "干跑报错" to { make(files, role, 55) { ModelCheck.DryRun("输出不是有限数", 0) } },
            "长度对不上" to { make(files, role, 55) { ModelCheck.DryRun(null, 16_801) } },
        )
        for ((case, attempt) in failures) {
            val e = assertThrows(case, IllegalStateException::class.java) { attempt() }
            assertFalse("$case 不当成空间问题", e is TierGraph.Refused)
        }
        assertEquals(before, snapshot())
    }

    /** 外部目录里的音色只读；哪怕应用里装着同名的，也不能补到它头上。补到一半音色被换掉，同样不登记。 */
    @Test fun onlyTheVeryVoiceItWasMadeFromGetsTheGraph() = inFiles { files ->
        val graph = converted(kitFile("v2_40k_L35_qdq.onnx"))
        val role = install(files, "mira", graph)
        val outside = File(files, "sdcard/mira")
        role.dir.copyRecursively(outside)
        val copy = StreamQdqRole.open(outside)
        assertThrows(IllegalStateException::class.java) { make(files, copy, 55) }
        val candidate = File(files, "candidate").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        fun register(dir: File, from: String?) = RoleManager.addGenerator(files, dir, candidate, 55, 48_000, from)
        val digest = role.generatorSha256(role.generatorFor(Tier.STANDARD))
        assertFalse("外部目录", register(outside, digest))
        assertFalse("原图已经换掉", register(role.dir, "0".repeat(64)))
        assertFalse(register(role.dir, null))
        assertFalse("音色已删除", register(File(role.dir.parentFile, "gone"), digest))
        assertTrue("候选图还在原处", candidate.isFile)
        assertFalse(JSONObject(File(role.dir, "manifest.json").readText()).has("generator_b50"))
        assertTrue(register(role.dir, digest))
        assertTrue(TierGraph.has(StreamQdqRole.open(role.dir), Tier.POWER_SAVE))
    }

    @Test fun everyWayInMakesTheGraphBeforeItIsNeeded() {
        val start = src("RvcViewModel.kt").substringAfter("fun setHalActive(active: Boolean, forceStop: Boolean = false) {").substringBefore("private var oneTapInjectionJob")
        val steps = listOf(
            "timeline.step(\"角色校验\")", "TierGraph.has(opened, tier)", "_engineStartStatus.value = com.rvc.app.pthimport.TierGraph.PROGRESS",
            "TierGraph.ensure(getApplication(), opened, tier)", "} finally {", "reportStartFailure(refused.message)", "EngineStartFailure.tierPreflight(", "RvcAudioService.start(",
        ).map { start.indexOf(it) }
        assertTrue("先补图，再预检，再开麦：$steps", steps.all { it >= 0 } && steps == steps.sorted())
        val engine = src("nativeengine/NativeRvcEngine.kt")
        assertTrue("离线转换也从这里进", engine.contains("role = timeline.step(\"角色复核\") { withTierGraph(StreamQdqRole.open(config.roleDir)) }"))
        assertTrue("运行中换音色", engine.contains("val targetRole = withTierGraph(StreamQdqRole.open(request.roleDir))"))
        val warm = src("nativeengine/EngineWarmUp.kt")
        val order = listOf("角色验签", "档位模型", "模型缓存").map { warm.indexOf("WarmStart.Step(\"$it\")") }
        assertTrue("空闲时先补好，再给它建缓存：$order", order.all { it > 0 } && order == order.sorted())
        assertTrue("换了档位也重新预热", src("RvcViewModel.kt").contains("combine(_roles, _currentRoleId, _baseModelStatus, _nativeTierSetting)"))
    }
}
