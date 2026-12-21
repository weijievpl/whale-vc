package com.rvc.app

import com.rvc.app.audio.VoiceProfile
import com.rvc.app.nativeengine.NativeEngineConfig
import com.rvc.app.nativeengine.StreamQdqRole
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-107 R1（Astra 规格 Part 1 · P2 + 1.2 覆盖安装四组数据）：
 * - 机架门限释放时间 `rack_gate_rel` 冷启动前级 / 热下发 / 离线转换同一口径，预设的 200 / 220 / 300 ms 不再回到 120 ms；
 * - 0.9.5 → 0.9.6 覆装时，旧角色（无 output_sr）、声纹 v1、自定义源偏好照旧可读。
 */
class RackGateReleaseUpgradeTest {
    private fun src(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    /** 只读内存 SharedPreferences：类型不符时与 Android 一样抛 ClassCastException。 */
    private class MapPrefs(private val data: Map<String, Any?>) : android.content.SharedPreferences {
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = if (data.containsKey(key)) data[key] as String? else defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = if (data.containsKey(key)) data[key] as Int else defValue
        override fun getLong(key: String?, defValue: Long): Long = if (data.containsKey(key)) data[key] as Long else defValue
        override fun getFloat(key: String?, defValue: Float): Float = if (data.containsKey(key)) data[key] as Float else defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = if (data.containsKey(key)) data[key] as Boolean else defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): android.content.SharedPreferences.Editor = throw UnsupportedOperationException()
        override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    @Test fun gateReleaseDecodeMatchesTheNativeClamp() {
        assertEquals(120f, EchidnaRack.decodeGateReleaseMs(null), 0f)
        assertEquals(120f, EchidnaRack.decodeGateReleaseMs(Float.NaN), 0f)
        assertEquals(120f, EchidnaRack.decodeGateReleaseMs(Float.POSITIVE_INFINITY), 0f)
        assertEquals(120f, EchidnaRack.decodeGateReleaseMs(Float.NEGATIVE_INFINITY), 0f)
        assertEquals("越下界收敛到 5 ms", 5f, EchidnaRack.decodeGateReleaseMs(1f), 0f)
        assertEquals("负数也收敛", 5f, EchidnaRack.decodeGateReleaseMs(-40f), 0f)
        assertEquals("越上界收敛到 2000 ms", 2000f, EchidnaRack.decodeGateReleaseMs(5000f), 0f)
        for (v in listOf(120f, 200f, 220f, 300f)) assertEquals(v, EchidnaRack.decodeGateReleaseMs(v), 0f)
        assertEquals(EchidnaRack.Params().gateReleaseMs, EchidnaRack.GATE_RELEASE_DEFAULT_MS, 0f)
        val native = File("src/main/cpp/whale_dsp_rack.hpp").readText()
        assertTrue("与原生 clampFinite(5, 2000, 120) 同口径", native.contains("clampFinite(config->gateReleaseMs, 5.0f, 2000.0f, 120.0f)"))
    }

    @Test fun coldStartAndOfflineReadTheSavedReleaseTime() {
        for (v in listOf(120f, 200f, 220f, 300f)) {
            val prefs = MapPrefs(mapOf("rack_enabled" to true, "rack_gate_on" to true, EchidnaRack.PREF_GATE_RELEASE to v))
            val params = EchidnaRack.fromPreferences(prefs)
            assertEquals("$v ms 冷启动不再回到 120", v, params.gateReleaseMs, 0f)
            assertTrue("前级 JSON 带上 release_ms=$v", params.toPreJson().contains("\"release_ms\":$v"))
        }
        assertEquals("旧版没有这个键：沿用 120 ms", 120f, EchidnaRack.fromPreferences(MapPrefs(emptyMap())).gateReleaseMs, 0f)
        assertEquals("存成了别的类型：当缺失处理，不崩", 120f,
            EchidnaRack.fromPreferences(MapPrefs(mapOf(EchidnaRack.PREF_GATE_RELEASE to "300"))).gateReleaseMs, 0f)
        assertEquals("NaN 落盘也不带进原生", 120f,
            EchidnaRack.fromPreferences(MapPrefs(mapOf(EchidnaRack.PREF_GATE_RELEASE to Float.NaN))).gateReleaseMs, 0f)
    }

    @Test fun everyGatedPresetSurvivesAColdRestart() {
        val gated = EchidnaRackPresets.all.filter { it.params.gateOn }
        assertTrue("至少有 200 / 220 / 300 ms 三个带门限的预设", gated.map { it.params.gateReleaseMs }.toSet().containsAll(listOf(200f, 220f, 300f)))
        for (preset in gated) {
            val p = preset.params
            val prefs = MapPrefs(mapOf("rack_gate_on" to p.gateOn, "rack_gate_th" to p.gateThresholdDb, EchidnaRack.PREF_GATE_RELEASE to p.gateReleaseMs))
            assertEquals("${preset.id} 热态与冷启动一致", p.gateReleaseMs, EchidnaRack.fromPreferences(prefs).gateReleaseMs, 0f)
        }
    }

    @Test fun hotColdAndOfflineShareOneDecoder() {
        val rack = src("EchidnaRack.kt")
        val decode = rack.substringAfter("fun fromPreferences(").substringBefore("\n        )")
        assertTrue(decode.contains("gateReleaseMs = readGateReleaseMs(prefs),"))
        val vm = src("RvcViewModel.kt")
        assertTrue("热下发的初值同口径", vm.contains("MutableStateFlow(EchidnaRack.readGateReleaseMs(core.prefs))"))
        assertTrue("套用预设同口径", vm.contains("_gateReleaseMs.value = EchidnaRack.decodeGateReleaseMs(p.gateReleaseMs)"))
        assertTrue("预设照旧落盘", vm.contains(".putFloat(\"rack_gate_rel\", p.gateReleaseMs)"))
        assertTrue("冷启动前级", src("RvcCore.kt").contains("EchidnaRack.captureJson(EchidnaRack.fromPreferences(prefs))"))
        assertTrue("离线转换", src("OfflineAudioConverter.kt").contains("EchidnaRack.fromPreferences(prefs)"))
    }

    @Test fun voiceProfileV1GoldenStillDecodesAfterUpgrade() {
        val golden = "v1|FINE|98.000|112.500|141.000|0.640|-27.300|18.200|-3.100|-31.400|1734567890123"
        val p = VoiceProfile.decode(golden)
        assertNotNull("0.9.5 写入的 v1 档案照旧可读", p)
        assertEquals(112.5f, p!!.f0P50, 1e-3f)
        assertEquals(VoiceProfile.Mode.FINE, p.mode)
        assertEquals("重编码逐字一致（不批量重写）", golden, p.encode())
        val quick = "v1|QUICK|180.000|210.000|260.000|0.500|-30.000|20.000|0.000|-|1734567890000"
        assertEquals(quick, VoiceProfile.decode(quick)?.encode())
        assertNull("空档案 = 软映射关闭，不要求重录", VoiceProfile.decode(null))
        assertNull(VoiceProfile.decode("v2|FINE|1|2|3|4|5|6|7|8|9"))
        assertEquals("偏好键不变", "voice_profile_v1", VoiceProfile.PREF_KEY)
    }

    @Test fun upgradeFromReleaseSeesOnlyTheOfficialCatalog() {
        assertEquals("custom_catalog_sources_v1", CatalogSources.PREF_KEY)
        assertTrue("0.9.5 没有这个键：只见官方", CatalogSources.decode(null).isEmpty())
        assertTrue(CatalogSources.decode("").isEmpty())
        assertTrue("坏 JSON 读成空，不崩", CatalogSources.decode("{not json").isEmpty())
    }

    @Test fun legacyStreamQdqRoleWithoutOutputRateStillOpens() {
        val filesDir = Files.createTempDirectory("t107-r1-role").toFile()
        try {
            val stage = File(RoleManager.rolesDir(filesDir), ".pth-stage-old").apply { mkdirs() }
            val std = File(stage, "old_stream_qdq.onnx").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            RoleManager.registerImportedRole(filesDir, "old", std, null, null, 40_000, "v2", true)
            val roleDir = File(RoleManager.rolesDir(filesDir), "old")
            val manifest = File(roleDir, StreamQdqRole.MANIFEST_NAME).readText()
            assertTrue("旧包形态：没有 output_sr", !manifest.contains("output_sr"))
            val role = StreamQdqRole.open(roleDir)
            val gen = role.generatorFor(NativeEngineConfig.Tier.STANDARD)
            assertNull("无记录 → 运行时按图推定，不要求重导", role.recordedOutputRate(gen))
            assertEquals("old", role.vid)
        } finally {
            filesDir.deleteRecursively()
        }
    }
}
