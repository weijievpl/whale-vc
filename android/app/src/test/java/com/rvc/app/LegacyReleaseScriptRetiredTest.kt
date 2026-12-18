package com.rvc.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审查 D01：旧本地发布脚本 tools/release.sh 的 --dry-run 也会覆盖仓库根目录 update.json，
 * 且生成的 update.json 指向 app-debug.apk，与正式通道（release.yml 签名 app-release.apk）不一致。
 * 已退役：正式发版只走 .github/workflows/release.yml。
 */
class LegacyReleaseScriptRetiredTest {
    /** 测试 cwd 是 android/app/：逐级向上找到含 .github 的仓库根。 */
    private val repoRoot: File by lazy {
        generateSequence(File(".").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, ".github/workflows").isDirectory }
            ?: error("找不到仓库根，cwd=${File(".").absolutePath}")
    }

    private fun repoFile(rel: String): File = File(repoRoot, rel)

    @Test fun onlyTheCiReleaseWorkflowPublishes() {
        assertFalse("旧本地发布脚本不得回归", repoFile("tools/release.sh").exists())
        val workflow = repoFile(".github/workflows/release.yml")
        assertTrue(workflow.exists())
        assertTrue(workflow.readText().contains("app-release.apk"))
    }
}
