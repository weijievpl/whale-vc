/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 零无障碍红线（PR-D2a）：WhaleVC 绝不注册、绑定或探测自己的 AccessibilityService。
 *
 * 唯一放行：inject/WhaleInjectorService.kt 的 sysA11yUids() 读取字符串键
 * "enabled_accessibility_services"。它不注册任何服务，只是把**系统里已启用的**无障碍 uid
 * 原样带回 AudioSystem.setA11yServicesUids（PR-B2.3，Shizuku uid=2000），让微信按住说话时
 * 与鲸变并发采集、互不抢麦。删掉它会直接打坏微信并发麦，所以这里反向守住它必须存在。
 */
class NoAccessibilityServiceGuardTest {
    private fun root(): File = listOf(File("src/main"), File("app/src/main"), File("android/app/src/main"))
        .firstOrNull { it.isDirectory } ?: error("missing src/main")

    private fun kotlinSources(): List<File> = File(root(), "java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private fun rel(f: File): String = f.relativeTo(File(root(), "java")).invariantSeparatorsPath

    private val forbiddenTokens = listOf(
        "AccessibilityService",
        "android.accessibilityservice",
        "BIND_ACCESSIBILITY_SERVICE",
        "ENABLED_ACCESSIBILITY_SERVICES",
        "VolumeKeyService",
        "RootAccessibilityArbiter",
        "accessibilityMayHandle",
        "accessibilityReady",
    )

    private val allowedLiteralOwner = "com/rvc/app/inject/WhaleInjectorService.kt"
    private val allowedLiteral = "\"enabled_accessibility_services\""

    @Test fun mainSourcesNeverReferenceAccessibilityServiceApis() {
        val hits = kotlinSources().flatMap { f ->
            val text = f.readText()
            forbiddenTokens.filter { text.contains(it) }.map { "${rel(f)}: $it" }
        }
        assertTrue("零无障碍红线被触碰：$hits", hits.isEmpty())
    }

    @Test fun legacyVolumeKeyAccessibilityServiceFileIsGone() {
        assertFalse(File(root(), "java/com/rvc/app/hotkey/VolumeKeyService.kt").exists())
    }

    @Test fun manifestDeclaresNoAccessibilityService() {
        val manifest = File(root(), "AndroidManifest.xml").readText()
        assertFalse(manifest.contains("BIND_ACCESSIBILITY_SERVICE"))
        assertFalse(manifest.contains("android.accessibilityservice"))
        assertFalse(manifest.contains("VolumeKeyService"))
    }

    @Test fun resourcesContainNoAccessibilityServiceConfig() {
        val res = File(root(), "res")
        val hits = res.walkTopDown().filter { it.isFile && it.extension == "xml" }
            .filter { it.readText().contains("<accessibility-service") }
            .map { it.name }.toList()
        assertTrue("不得存在 accessibility-service 配置：$hits", hits.isEmpty())
    }

    @Test fun enabledServicesLiteralIsOnlyReadByWeChatConcurrentMicPath() {
        val owners = kotlinSources().filter { it.readText().contains(allowedLiteral) }.map(::rel)
        assertEquals(listOf(allowedLiteralOwner), owners)
        val src = File(root(), "java/$allowedLiteralOwner").readText()
        assertEquals(1, Regex(Regex.escape(allowedLiteral)).findAll(src).count())
        val body = src.substringAfter("private fun sysA11yUids()").substringBefore("private fun a11yBoost(")
        assertTrue("放行的读取必须位于 sysA11yUids() 内", body.contains(allowedLiteral))
    }

    @Test fun weChatConcurrentMicA11yUidPassThroughStillExists() {
        val src = File(root(), "java/$allowedLiteralOwner").readText()
        assertTrue(src.contains("private fun sysA11yUids()"))
        assertTrue(src.contains("private fun a11yBoost("))
        assertTrue(src.contains("setA11yServicesUids"))
    }

    @Test fun volumeKeyArbiterOnlyKnowsRootAndShizuku() {
        val src = File(root(), "java/com/rvc/app/hotkey/VolumeKeyTransportArbiter.kt").readText()
        assertTrue(src.contains("enum class Channel { ROOT, SHIZUKU }"))
        assertFalse(src.contains("PROBING_ACCESSIBILITY"))
        assertFalse(src.contains("ACTIVE_ACCESSIBILITY"))
    }
}
