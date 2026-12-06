package com.rvc.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 【可移植性防回退护栏】仓库里被跟踪的构建配置**不得**再出现本机专属路径。
 *
 * 背景：`gradle-wrapper.properties` 曾写死 `distributionUrl=file:///home/coomi/...`，
 * `gradle.properties` 曾写死 `org.gradle.java.home=/home/coomi/...` 与
 * `android.aapt2FromMavenOverride=/home/coomi/...`。结果**除作者本机外任何环境**
 * （GitHub Actions runner、独立审计机器、其他贡献者）clone 下来都跑不了 `./gradlew`，
 * 早期 CI 只能靠 `sed` 临时打补丁绕过。
 *
 * 这个测试把「不能再退回去」钉死：谁把个人路径写回跟踪文件，CI 立刻红。
 */
class BuildConfigPortabilityTest {

    private fun tracked(rel: String): String {
        val candidates = listOf(File("../$rel"), File(rel), File("android/$rel"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到构建配置 $rel，cwd=${File(".").absolutePath}")
    }

    private val forbidden = listOf("file://", "/home/", "/Users/", "C:\\\\")

    @Test
    fun `wrapper properties use the official https distribution and pin its sha256`() {
        val text = tracked("gradle/wrapper/gradle-wrapper.properties")
        forbidden.forEach { bad ->
            assertFalse("gradle-wrapper.properties 不得含本机路径 [$bad]", text.contains(bad))
        }
        assertTrue(
            "distributionUrl 必须是官方 https 地址",
            text.contains("distributionUrl=https\\://services.gradle.org/distributions/gradle-"),
        )
        assertTrue("必须校验下载的 Gradle 发行版", text.contains("validateDistributionUrl=true"))
        val sum = Regex("distributionSha256Sum=([0-9a-f]{64})").find(text)?.groupValues?.get(1)
        assertTrue("必须固定官方 distributionSha256Sum（64 位小写 hex）", sum != null)
    }

    @Test
    fun `gradle properties contain no machine specific paths`() {
        val text = tracked("gradle.properties")
        forbidden.forEach { bad ->
            assertFalse("gradle.properties 不得含本机路径 [$bad]", text.contains(bad))
        }
        assertFalse(
            "org.gradle.java.home 必须由环境变量/个人 ~/.gradle 决定，不能写进仓库",
            text.contains("org.gradle.java.home"),
        )
        assertFalse(
            "android.aapt2FromMavenOverride 必须由环境变量/个人 ~/.gradle 决定，不能写进仓库",
            text.contains("android.aapt2FromMavenOverride"),
        )
    }

    @Test
    fun `verify script only adds the aapt2 override off x86_64`() {
        val text = tracked("../tools/verify.sh")
        assertTrue("verify.sh 必须支持 AAPT2_OVERRIDE", text.contains("AAPT2_OVERRIDE"))
        assertTrue(
            "x86_64 上必须显式跳过覆盖（不能污染标准机器）",
            text.contains("x86_64|amd64"),
        )
        assertTrue(
            "必须把探测结果作为 -P 参数传给 gradlew",
            text.contains("android.aapt2FromMavenOverride="),
        )
    }

    @Test
    fun `ci workflow carries no local path patch step`() {
        val text = tracked("../.github/workflows/verify.yml")
        assertFalse("CI 不得再用 sed 改仓库跟踪文件绕过本机路径", text.contains("sed -i"))
        assertFalse("CI 不得再引用 /home/coomi", text.contains("/home/coomi"))
    }
}
