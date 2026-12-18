package com.rvc.app

import java.io.File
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

    @Test fun onboardingListsOverlayUnderOptionalAndIslandStillChecksIt() {
        val onboarding = src("OnboardingScreen.kt")
        val optional = onboarding.substringAfter("Text(\"推荐设置（可选）\"")
        assertTrue("悬浮窗行放在可选区", optional.contains("PermissionRow(\"悬浮窗权限\"") &&
            optional.substringBefore("PermissionRow(\"应用内更新安装\"").contains("optional = true"))
        assertFalse(onboarding.contains("完成 5 项必选权限"))
        // 灵动岛自身仍逐处检查悬浮窗权限，未授予时不显示。
        assertTrue(src("island/IslandOverlayService.kt").contains("Settings.canDrawOverlays(this)"))
    }
}
