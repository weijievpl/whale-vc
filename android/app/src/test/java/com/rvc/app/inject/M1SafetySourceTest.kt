package com.rvc.app.inject

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class M1SafetySourceTest {
    private fun source(path: String): String = File(path).readText()
    private fun src(path: String): String = File("src/main/java/$path").let { if (it.exists()) it.readText() else File("android/app/src/main/java/$path").readText() }

    @Test fun tcpSinkUsesNonRecursiveTcpReadinessProbe() {
        val tcp = src("com/rvc/app/inject/TcpInjectSink.kt")
        val engine = src("com/rvc/app/VirtualMicEngine.kt")
        assertTrue(tcp.contains("override fun isRunning(): Boolean = VirtualMicEngine.isTcpReady()"))
        assertTrue(engine.contains("internal fun isTcpReady(): Boolean = registered && sinkStream != null"))
    }

    @Test fun tcpSinkAndEngineIsRunningCallWithoutRecursing() {
        assertFalse(TcpInjectSink(1).isRunning())
        assertFalse(com.rvc.app.VirtualMicEngine.isRunning())
    }

    @Test fun txArmRejectsMissingExtensionAndBoundsPresetCount() {
        val service = src("com/rvc/app/inject/WhaleInjectorService.kt")
        assertTrue(service.contains("if (data.dataAvail() < 4)"))
        assertTrue(service.contains("pn !in 0..32"))
        assertTrue(service.contains("版本不匹配"))
    }

    @Test fun binderPayloadIsMonoAndServiceUpmixesStereo() {
        val sink = src("com/rvc/app/inject/BinderInjectSink.kt")
        val service = src("com/rvc/app/inject/WhaleInjectorService.kt")
        assertTrue(sink.contains("maxChunkBytes / 2"))
        // PR-D3C：按区间推送，不再为每个分块 new ShortArray。
        assertTrue(sink.contains("port.livePush(pcm, off, chunk)"))
        assertFalse(sink.contains("ShortArray(chunk)"))
        assertTrue(service.contains("bytes[4 * i]"))
        assertTrue(service.contains("bytes[4 * i + 2] = bytes[4 * i]"))
    }

    @Test fun livePushUsesBoundedParcelPolicyAndCallerUidGate() {
        val service = src("com/rvc/app/inject/WhaleInjectorService.kt")
        assertTrue(service.contains("LivePushParcelPolicy.validPayload(length, data.dataAvail())"))
        assertTrue(service.contains("LivePushParcelPolicy.allowedCaller(callingUidNow, registeredUid)"))
        assertTrue(service.contains("val lengthPosition = data.dataPosition()"))
        assertTrue(service.contains("if (data.dataAvail() < 4)"))
    }

    @Test fun releaseFallbackUsesCachedApplicationContext() {
        val engine = src("com/rvc/app/VirtualMicEngine.kt")
        assertTrue(engine.contains("ctx ?: cachedAppCtx"))
        assertTrue(engine.contains("life.beginAfterCleanup"))
    }

    @Test fun d3aGenerationAndTrackGuardsPreserveWechatA11yBoost() {
        val service = src("com/rvc/app/inject/WhaleInjectorService.kt")
        val policy = src("com/rvc/app/inject/InjectorGenerationPolicy.kt")
        assertTrue(policy.contains("data class InjectorOpToken"))
        assertTrue(service.contains("activeRebuildId"))
        assertTrue(service.contains("armGen++"))
        assertTrue(service.contains("WRITE_BLOCKING"))
        assertTrue(service.contains("sysA11yUids"))
        assertTrue(service.contains("a11yBoost"))
    }
}
