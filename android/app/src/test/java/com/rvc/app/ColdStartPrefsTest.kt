/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 性能 P4：冷启动期配置文件在 Application 最早期开始后台读盘；ViewModel 首次创建耗时可量化；不动构建配置。 */
class ColdStartPrefsTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun source(rel: String) = File(root, rel).readText().replace("\r\n", "\n")

    @Test
    fun startupStoresCoverWhatTheFirstFrameReads() {
        val startup = PrefStore.STARTUP
        assertEquals("ViewModel 初始化同步读取的主配置最先预读", PrefStore.MAIN, startup.first())
        assertEquals(startup.size, startup.toSet().size)
        assertTrue(startup.containsAll(listOf(PrefStore.CUSTOM_THEME, PrefStore.ISLAND, PrefStore.VOLUME_KEY_ARBITER)))
        assertEquals("历史文件名不变", "rvc_prefs", PrefStore.MAIN.fileName)
    }

    @Test
    fun applicationWarmsPrefsBeforeAnythingElse() {
        val app = source("RvcDiagnostics.kt").substringAfter("class RvcApplication").substringBefore("override fun onTrimMemory")
        val warm = app.indexOf("AppPrefs.warmUp(this)")
        assertTrue("Application.onCreate 最先触发后台读盘", warm in 0 until app.indexOf("RvcDiagnostics.install(this)"))
        val prefs = source("AppPrefs.kt").substringAfter("fun warmUp(").substringBefore("\n    }\n")
        assertTrue("预读只经 AppPrefs.of 登记，不在主线程 get 任何键", prefs.contains("of(context, store)") && !prefs.contains(".get"))
    }

    @Test
    fun viewModelCreationCostIsRecordedAndBuildConfigIsUntouched() {
        val activity = source("RvcComposeActivity.kt")
        assertTrue(activity.contains("RvcDiagnostics.record(\"RvcViewModel 获取耗时"))
        val gradle = File("build.gradle.kts").readText()
        assertFalse("P4 不在构建配置里加 profileinstaller（依赖树里已经间接带上，见 PR 说明）", gradle.contains("profileinstaller"))
    }
}
