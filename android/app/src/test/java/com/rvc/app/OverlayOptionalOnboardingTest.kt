package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审查 F01：悬浮窗只服务灵动岛；拒绝它（或系统无法授予）也能进入主页正常变声。 */
class OverlayOptionalOnboardingTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }
            .replace("\r\n", "\n")

    @Test fun deniedOverlayNeverBlocksTheMainPage() {
        val noOverlay = PermissionSnapshot.of(true, true, true, true, 35, overlay = false)
        assertTrue(noOverlay.allRequiredGranted())
        assertFalse(RequiredPermission.OVERLAY in noOverlay.missing())
        // 其余必选项照旧阻断。
        assertFalse(PermissionSnapshot.of(false, true, true, true, 35, overlay = false).allRequiredGranted())
    }

    /** T-138：第一次打开看到的就是这一页。每项权限一行说清拿来做什么；还差几项只报一次。 */
    @Test fun eachPermissionSaysWhyInOneShortLine() {
        val page = src("OnboardingScreen.kt")
        val rows = Regex("PermissionRow\\(\"([^\"]+)\", \"([^\"]+)\"").findAll(page).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertEquals("四项必需加三项推荐", 7, rows.size)
        for ((title, why) in rows) {
            assertTrue("$title：$why", why.length in 6..20)
            assertEquals("$title：$why", null, PlainWords.JARGON.find(why)?.value)
        }
        assertEquals(1, Regex("还差 \\\$missing 项").findAll(page).count())
    }

    @Test fun onboardingListsOverlayUnderOptionalAndIslandStillChecksIt() {
        val onboarding = src("OnboardingScreen.kt")
        val optional = onboarding.substringAfter("Text(\"推荐设置（可选）\"")
        assertTrue("悬浮窗行放在可选区", optional.contains("PermissionRow(\"悬浮窗权限\"") &&
            optional.substringBefore("PermissionRow(\"安装更新\"").contains("optional = true"))
        assertFalse(onboarding.contains("完成 5 项必选权限"))
        // 灵动岛自身仍逐处检查悬浮窗权限，未授予时不显示。
        assertTrue(src("island/IslandOverlayService.kt").contains("Settings.canDrawOverlays(this)"))
    }
}
