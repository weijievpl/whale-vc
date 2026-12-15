package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 配置读写入口收口 + 高危非空断言清理的回归守卫。 */
class AppPrefsAndNullSafetyGuardTest {
    private val mainRoot: File by lazy {
        File("src/main/java/com/rvc/app").takeIf { it.isDirectory } ?: File("android/app/src/main/java/com/rvc/app")
    }
    private val sources: List<File> by lazy { mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
    private fun rel(f: File) = f.relativeTo(mainRoot).invariantSeparatorsPath

    /** 老用户的设置就存在这些文件里：改名 / 删除 = 升级后设置丢失。 */
    @Test fun historicalPreferenceFileNamesArePinned() {
        assertEquals(
            mapOf(
                PrefStore.MAIN to "rvc_prefs",
                PrefStore.CATALOG to "whalevc",
                PrefStore.LIVE_INJECT to "live",
                PrefStore.ISLAND to "island",
                PrefStore.CUSTOM_THEME to "custom_theme",
                PrefStore.ROOT_VOLUME_INPUT to "root_volume_input",
                PrefStore.VOLUME_KEY_ARBITER to "volume_key_arbiter",
            ),
            PrefStore.values().associateWith { it.fileName },
        )
    }

    @Test fun preferenceFileNamesAreUniqueAndDocumented() {
        val names = PrefStore.values().map { it.fileName }
        assertEquals(names.size, names.toSet().size)
        assertTrue(PrefStore.values().all { it.purpose.isNotBlank() })
    }

    @Test fun everySharedPreferencesAccessGoesThroughAppPrefs() {
        val offenders = sources.filter { rel(it) != "AppPrefs.kt" && it.readText().contains("getSharedPreferences(") }.map(::rel)
        assertEquals("只能经 AppPrefs.of / AppPrefs.main 获取 SharedPreferences", emptyList<String>(), offenders)
        val allText = sources.filter { rel(it) != "AppPrefs.kt" }.joinToString("\n") { it.readText() }
        for (store in PrefStore.values()) {
            assertTrue("登记的 ${store.name} 没有任何调用点（死条目）", allText.contains("PrefStore.${store.name}") || (store == PrefStore.MAIN && allText.contains("AppPrefs.main(")))
        }
    }

    /** 非空断言棘轮：生产代码只允许下列已审查的 `!!`，其余文件一律为 0（只降不升）。 */
    @Test fun nonNullAssertionsOnlyRemainWhereReviewed() {
        val allowed = mapOf(
            // 三处都是同一函数内刚赋值的局部变量，且被 PR-D3B 源码守卫按原文锚定。
            "AppAudioPreview.kt" to 3,
        )
        val bang = Regex("!!(?!=)")
        val actual = sources.associate { rel(it) to bang.findAll(it.readText()).count() }.filterValues { it > 0 }
        for ((file, count) in actual) {
            val limit = allowed[file] ?: 0
            assertTrue("$file 有 $count 处 !!（上限 $limit）", count <= limit)
        }
    }

    @Test fun formerlyHighRiskFilesAreFreeOfNonNullAssertions() {
        for (path in listOf(
            "ModelHubNetwork.kt", "nativeengine/NativeRvcEngine.kt", "pthimport/PthTemplateKit.kt",
            "inject/WhaleShellMain.kt", "nativeengine/QnnPack.kt", "UniversalVoiceCatalog.kt",
            "OrtQnnProbe.kt", "nativeengine/NativeOrtLoad.kt", "GlassSettingsScreen.kt",
        )) {
            assertTrue("$path 仍含 !!", !File(mainRoot, path).readText().contains("!!"))
        }
        val kit = File(mainRoot, "pthimport/PthTemplateKit.kt").readText()
        assertTrue("模板缺失必须返回 null 而不是抛 NPE", kit.contains("found[leaf] ?: return null"))
    }
}
