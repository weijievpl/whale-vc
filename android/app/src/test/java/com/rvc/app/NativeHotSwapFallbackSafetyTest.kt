package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression guard: every failed role hot swap must use the complete stop transaction. */
class NativeHotSwapFallbackSafetyTest {
    private fun source(relativePath: String): String {
        val candidates = listOf(
            File("src/main/java/com/rvc/app/$relativePath"),
            File("app/src/main/java/com/rvc/app/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到源码 $relativePath，cwd=${File(".").absolutePath}")
    }

    @Test
    fun `failed and rejected hot swap force the unified lifecycle stop`() {
        val vm = source("RvcViewModel.kt")
        val roleStart = vm.indexOf("fun setCurrentRole(id: String)")
        assertTrue("找不到 setCurrentRole", roleStart >= 0)
        val roleEnd = vm.indexOf("\n    /**", roleStart).takeIf { it > roleStart } ?: vm.length
        val rolePath = vm.substring(roleStart, roleEnd)

        assertEquals(
            "异步失败回调和立即拒绝都必须强制进入统一停机",
            2,
            Regex("setHalActive\\(false, forceStop = true\\)").findAll(rolePath).count(),
        )
        assertFalse("热切回退不得只停本地试听", rolePath.contains("AppAudioPreview.stop()"))
        assertFalse("热切回退不得手工伪置 HAL 状态", rolePath.contains("_halActive.value = false"))

        val stopStart = vm.indexOf("fun setHalActive(")
        assertTrue("统一停止必须支持绕过已停本地引擎的幂等早退", stopStart >= 0)
        val stopGeneration = vm.indexOf("val stopGen = StatusSnapshot.currentGeneration()", stopStart)
        val stopPathEnd = vm.indexOf("val roleId = _currentRoleId.value", stopGeneration)
        assertTrue("找不到 setHalActive 的生命周期停机分支", stopGeneration > stopStart && stopPathEnd > stopGeneration)
        val stopPath = vm.substring(stopGeneration, stopPathEnd)
        assertTrue("停机事务必须同步停注入仲裁", stopPath.contains("stopArbiter()"))
        assertTrue("停机事务必须释放虚拟麦", stopPath.contains("VirtualMicEngine.release(getApplication())"))
        assertTrue("停机事务必须停止预览引擎", stopPath.contains("AppAudioPreview.stop()"))
        assertTrue("停机事务必须停止前台服务", stopPath.contains("RvcAudioService.stop(getApplication())"))
        assertTrue("副作用必须由生命周期锁/世代守卫包围", stopPath.contains("VoiceStop.run(") && stopPath.contains("generation = stopGen,"))
        // T-231：声音先停；等正在打开的通道、关通道都排在后面，谁也不许挪回停声音前面。
        val order = listOf(
            "sound = {", "stopArbiter()", "AppAudioPreview.stop()", "silent = {", "settle = {", "pendingInjection?.join()",
            "rest = listOf", "VirtualMicEngine.release(getApplication())", "RvcAudioService.stop(getApplication())",
        ).map { stopPath.indexOf(it) }
        assertTrue("停机的先后：$order", order.all { it >= 0 } && order == order.sorted())
        assertTrue("停机成功后必须同步清理注入运行状态", stopPath.contains("_injectRunning.value = false"))
        assertTrue("停机成功后必须同步清理注入开启状态", stopPath.contains("_injectOpening.value = false"))
        assertTrue("强制回退必须绕过常规无动作早退", vm.contains("if (!forceStop && active == voiceIsRunning"))
    }
}