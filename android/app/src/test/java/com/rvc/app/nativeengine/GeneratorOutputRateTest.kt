package com.rvc.app.nativeengine

import com.rvc.app.RoleManager
import com.rvc.app.RvcResampler
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0（Astra 蓝图第 1 节）：生成器输出采样率与训练采样率分离。
 * pthkit 模板图尾已是 48k（每帧 480 点）；旧路径把 16,800 点截成 14,000 再按 40k 升采样，音高 ×5/6。
 */
class GeneratorOutputRateTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }
            .replace("\r\n", "\n")

    /** 过零点（线性插值定位）估计频率，跳过开头 [skip] 个样本。 */
    private fun estimateHz(x: FloatArray, rate: Int, skip: Int = 16): Double {
        val crossings = ArrayList<Double>()
        for (i in maxOf(1, skip) until x.size) {
            val a = x[i - 1]; val b = x[i]
            if (a < 0f && b >= 0f) crossings += (i - 1) + (-a / (b - a)).toDouble()
        }
        check(crossings.size >= 3) { "过零点太少" }
        return (crossings.size - 1) / ((crossings.last() - crossings.first()) / rate)
    }

    /** 生成器在一个窗口内的输出：以 [rate] 采样的 1 kHz 正弦，覆盖 [endSec − frames×10ms, endSec)。 */
    private fun generatorWindow(rate: Int, frames: Int, endSec: Double): FloatArray {
        val n = frames * rate / 100
        val start = endSec - frames / 100.0
        return FloatArray(n) { (0.5 * sin(2 * PI * 1_000.0 * (start + it.toDouble() / rate))).toFloat() }
    }

    /** 按引擎同口径跑若干块：fitTail → （非 48k 才）重采样 → 去 CUT → 取本块播出段。返回拼接的播出流与每块 y48。 */
    private fun runBlocks(rate: Int, frames: Int, tier: NativeEngineConfig.Tier, blocks: Int): Pair<FloatArray, List<FloatArray>> {
        val core = RvcResampler.Core()
        val played = ArrayList<Float>()
        val windows = ArrayList<FloatArray>()
        var end = 2.0
        repeat(blocks) {
            val raw = generatorWindow(rate, frames, end)
            val y = GeneratorOutputRate.fitTail(raw, frames, tier.len, rate)
            val y48 = if (rate == 48_000) y else FloatArray(core.maxOutputFor(y.size, rate)).let { buf ->
                buf.copyOf(core.processInto(y, y.size, rate, buf, true))
            }
            windows += y48
            val cut = y48.copyOfRange(tier.cut * 480, y48.size)
            for (i in 0 until tier.block * 480) played += cut[i]
            end += tier.blockMs / 1000.0
        }
        return played.toFloatArray() to windows
    }

    @Test fun all12TemplateTailsAreRecognisedAndAmbiguityIsRejected() {
        for (frames in listOf(GeneratorOutputRate.STD_FRAMES, GeneratorOutputRate.B50_FRAMES)) {
            assertEquals(32_000, GeneratorOutputRate.fromOutputLength(frames * 320L, frames))
            assertEquals(40_000, GeneratorOutputRate.fromOutputLength(frames * 400L, frames))
            assertEquals(48_000, GeneratorOutputRate.fromOutputLength(frames * 480L, frames))
        }
        // pthkit 的 12 个图尾：L35 → 16,800、L55 → 26,400，一律是 48k。
        assertEquals(48_000, GeneratorOutputRate.fromOutputLength(16_800, 35))
        assertEquals(48_000, GeneratorOutputRate.fromOutputLength(26_400, 55))
        // 帧数对不上、每帧点数不在 320/400/480 → 无法判定（不猜）。
        assertNull(GeneratorOutputRate.fromOutputLength(16_800, 55))
        assertNull(GeneratorOutputRate.fromOutputLength(14_000, 55))
        assertNull(GeneratorOutputRate.fromOutputLength(35 * 441L, 35))
        assertNull(GeneratorOutputRate.fromOutputLength(0, 35))
        assertNull(GeneratorOutputRate.fromOutputLength(16_800, 0))
    }

    @Test fun staticShapeWinsThenRecordThenOneProbe() {
        var probes = 0
        val probe = { probes++; 14_000L }
        assertEquals("图本身是事实：压过清单记录", 48_000, GeneratorOutputRate.resolve(16_800, 40_000, 35, probe))
        assertNull("静态维不可判定时拒绝，不回落", GeneratorOutputRate.resolve(16_801, 48_000, 35, probe))
        assertEquals(48_000, GeneratorOutputRate.resolve(null, 48_000, 35, probe))
        assertEquals(0, probes)
        assertEquals("老包：动态维 + 无记录 → 干跑一次", 40_000, GeneratorOutputRate.resolve(-1, null, 35, probe))
        assertEquals(1, probes)
        assertNull(GeneratorOutputRate.resolve(null, 44_100, 35) { null })
    }

    @Test fun tierFallbackMustHaveEnoughFrames() {
        assertTrue(GeneratorOutputRate.tierMismatchReason(35, NativeEngineConfig.Tier.POWER_SAVE.len, "省电档")!!.contains("省电档"))
        assertNull(GeneratorOutputRate.tierMismatchReason(55, NativeEngineConfig.Tier.STANDARD.len, "标准档"))
        assertNull(GeneratorOutputRate.tierMismatchReason(35, NativeEngineConfig.Tier.ADVANCED.len, "高级档"))
        // L55 图用于 35 帧档位：只保留最新的尾部 35 帧（输出与窗口末端对齐）。
        val y = FloatArray(55 * 480) { it.toFloat() }
        val tail = GeneratorOutputRate.fitTail(y, 55, 35, 48_000)
        assertEquals(35 * 480, tail.size)
        assertEquals(20f * 480, tail[0], 0f)
        assertEquals(y.last(), tail.last(), 0f)
        val same = FloatArray(35 * 480) { it.toFloat() }
        assertTrue("48k、帧数相同：原样直通", GeneratorOutputRate.fitTail(same, 35, 35, 48_000) === same)
    }

    @Test fun everyTierDeliversBlockPlusLookahead() {
        val xf = NativeRvcEngine.XF
        assertEquals(2_400, xf)
        assertEquals(14_400 + xf, GeneratorOutputRate.deliveredSamples48k(NativeEngineConfig.Tier.STANDARD))
        assertEquals(24_000 + xf, GeneratorOutputRate.deliveredSamples48k(NativeEngineConfig.Tier.POWER_SAVE))
        assertEquals(12_000 + xf, GeneratorOutputRate.deliveredSamples48k(NativeEngineConfig.Tier.ADVANCED))
        assertEquals(19_200 + xf, GeneratorOutputRate.deliveredSamples48k(NativeEngineConfig.Tier.LONG_CONTEXT))
        for (tier in NativeEngineConfig.Tier.values()) {
            assertEquals(tier.blockSamples + xf, GeneratorOutputRate.deliveredSamples48k(tier))
        }
    }

    @Test fun pthkit48kTailsKeepOneKilohertzAndTimelineAcrossBlocks() {
        val cases = listOf(
            Triple(NativeEngineConfig.Tier.STANDARD, 35, "标准档 L35"),
            Triple(NativeEngineConfig.Tier.POWER_SAVE, 55, "省电档 L55"),
            Triple(NativeEngineConfig.Tier.ADVANCED, 35, "高级档 L35 先到 48k 再切 5 帧"),
            Triple(NativeEngineConfig.Tier.LONG_CONTEXT, 55, "高音质档 L55 两头各切 5 帧"),
            Triple(NativeEngineConfig.Tier.STANDARD, 55, "标准档用 L55 图（取尾部）"),
        )
        for ((tier, frames, label) in cases) {
            val (played, windows) = runBlocks(48_000, frames, tier, 8)
            for (w in windows) assertEquals(label, tier.len * 480, w.size)
            assertEquals(label, 8 * tier.block * 480, played.size)
            val hz = estimateHz(played, 48_000, skip = 0)
            assertTrue("$label: $hz Hz", abs(hz - 1_000.0) < 1.0)
            // 跨块无跳时：拼起来的播出流逐点连续（1 kHz @48k 相邻样本最大差 ≈ 0.0654）。
            for (i in 1 until played.size) assertTrue("$label 第 $i 点跳变", abs(played[i] - played[i - 1]) < 0.07f)
        }
    }

    @Test fun trueLowRateExternalGraphsAreResampledExactlyOnce() {
        for (rate in listOf(32_000, 40_000)) {
            val (_, windows) = runBlocks(rate, 35, NativeEngineConfig.Tier.STANDARD, 6)
            for ((k, w) in windows.withIndex()) {
                // 首块因绝对时间轴起点少 1 点（旧实现同样如此，由 emit 的 fitOutput 补齐），稳态恒为 16,800。
                if (k > 0) assertEquals(16_800, w.size)
                val hz = estimateHz(w, 48_000)
                assertTrue("rate=$rate: $hz Hz", abs(hz - 1_000.0) < 1.0)
            }
        }
        // 对照旧路径：48k 图尾被当 40k → 截成 14,000 再升采样，1 kHz 变成约 833 Hz（−3.16 半音）。
        val legacy = generatorWindow(48_000, 35, 2.0).copyOf(14_000)
        val core = RvcResampler.Core()
        val buf = FloatArray(core.maxOutputFor(legacy.size, 40_000))
        val out = buf.copyOf(core.processInto(legacy, legacy.size, 40_000, buf, true))
        val legacyHz = estimateHz(out, 48_000)
        assertTrue("旧路径 $legacyHz Hz", abs(legacyHz - 833.3) < 2.0)
    }

    @Test fun conversionRecordsOutputRateAndRoleReadsItBack() {
        val filesDir = Files.createTempDirectory("role-output-sr").toFile()
        try {
            val stage = File(RoleManager.rolesDir(filesDir), ".pth-stage-mira").apply { mkdirs() }
            val std = File(stage, "mira_stream_qdq.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val b50 = File(stage, "mira_stream_b50_qdq.onnx").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            RoleManager.registerImportedRole(
                filesDir, "mira", std, b50, null, 40_000, "v2", true,
                mapOf(std.name to 48_000, b50.name to 48_000),
            )
            val dest = File(RoleManager.rolesDir(filesDir), "mira")
            val manifest = JSONObject(File(dest, "manifest.json").readText())
            assertEquals("训练率照旧", 40_000, manifest.getInt("sr"))
            assertEquals(48_000, manifest.getJSONObject("output_sr").getInt("mira_stream_qdq.onnx"))
            val role = StreamQdqRole.open(dest)
            val stdFile = role.generatorFor(NativeEngineConfig.Tier.STANDARD)
            val b50File = role.generatorFor(NativeEngineConfig.Tier.POWER_SAVE)
            assertEquals(35, role.generatorFrames(stdFile))
            assertEquals(55, role.generatorFrames(b50File))
            assertEquals("高音质档也用 55 帧的图", b50File, role.generatorFor(NativeEngineConfig.Tier.LONG_CONTEXT))
            assertEquals(stdFile, role.generatorFor(NativeEngineConfig.Tier.ADVANCED))
            assertEquals(48_000, role.recordedOutputRate(stdFile))
            assertEquals(48_000, role.recordedOutputRate(b50File))
        } finally { filesDir.deleteRecursively() }
    }

    @Test fun runtimeChainUsesOutputRateEverywhere() {
        val engine = src("nativeengine/NativeRvcEngine.kt")
        assertFalse("不得再用训练率判断直通", engine.contains("generator.role.sr == SR"))
        assertFalse("不得再用 sr/100 算帧长", engine.contains("outUpp"))
        assertTrue(engine.contains("val y48 = if (generator.outputSampleRate == SR) y else floatResampler.process(y, generator.outputSampleRate)"))
        assertTrue(engine.contains("private fun fitted(generator: GeneratorSession, y: FloatArray): FloatArray = GeneratorOutputRate.fitTail("))
        assertTrue("热切兼容按输出率比较", engine.contains("currentSampleRate = old.outputSampleRate,\n            targetSampleRate = candidate.outputSampleRate,"))
        val resolve = engine.substringAfter("private fun resolveGeneratorOutput(").substringBefore("private fun retireGeneratorSession(")
        assertTrue("先核对档位帧数", resolve.indexOf("tierMismatchReason(frames, config.tier.len, tierName)") in 0 until resolve.indexOf("GeneratorOutputRate.resolve("))
        assertTrue(resolve.contains("?: throw NativeEngineException(\"无法判定角色"))
        assertFalse(src("nativeengine/StreamQdqRole.kt").contains("val outUpp"))

        val convert = src("pthimport/PthConvert.kt")
        assertTrue(convert.contains("val dryRun = ModelCheck.dryRunQdqDetailed(env, out, emb)"))
        assertTrue(convert.contains("outputRates[out.name] = outputRate"))
        assertTrue(convert.contains("outputSampleRates = outputRates,"))
        val check = src("pthimport/ModelCheck.kt")
        assertFalse("干跑全量检查有限性", check.contains("minOf(1024"))
        assertTrue(check.contains("if (shape[0] != 1L || shape[1] != 1L)"))
        for (caller in listOf("RvcViewModel.kt", "VoicePlazaController.kt", "ModelHubNetwork.kt")) {
            assertTrue(caller, src(caller).contains("outputSampleRates"))
        }
    }

    @Test fun upgradeNoticeOnlyForAffectedRolesAndKeepsUserValues() {
        assertNull(OutputRateUpgradeNotice.message(listOf(48_000, 48_000)))
        assertNull(OutputRateUpgradeNotice.message(emptyList()))
        val msg = OutputRateUpgradeNotice.message(listOf(40_000, 32_000, 48_000))!!
        assertTrue(msg.contains("共 2 个音色"))
        assertTrue(msg.contains("没有被改动"))
        val vm = src("RvcViewModel.kt")
        assertTrue(vm.contains("core.prefs.edit().putBoolean(com.rvc.app.nativeengine.OutputRateUpgradeNotice.PREF_KEY, true).apply()"))
        assertArrayEquals(intArrayOf(32_000, 40_000, 48_000), GeneratorOutputRate.SUPPORTED.sorted().toIntArray())
    }
}
