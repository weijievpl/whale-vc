package com.rvc.app

import com.rvc.app.inject.InjectMode
import com.rvc.app.inject.WhaleInjectorExclusionPolicy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V090OneTapFeaturePolicyTest {
    private fun source(path: String): String {
        val candidates = listOf(File("android/app/src/main/java/$path"), File("src/main/java/$path"))
        return candidates.firstOrNull { it.isFile }?.readText() ?: error("missing source $path")
    }

    @Test fun oneTapPrefersAuthorizedShizukuFallsBackToRootAndNeverBlocksLocalMode() {
        assertEquals(
            OneTapVoiceInjectionPolicy.Action.START_SHIZUKU,
            OneTapVoiceInjectionPolicy.decide(InjectMode.SHIZUKU, shizukuReady = true, rootAvailable = false),
        )
        assertEquals(
            OneTapVoiceInjectionPolicy.Action.START_SHIZUKU,
            OneTapVoiceInjectionPolicy.decide(InjectMode.SHIZUKU, shizukuReady = true, rootAvailable = true),
        )
        assertEquals(
            OneTapVoiceInjectionPolicy.Action.SWITCH_TO_ROOT,
            OneTapVoiceInjectionPolicy.decide(InjectMode.SHIZUKU, shizukuReady = false, rootAvailable = true),
        )
        assertEquals(
            OneTapVoiceInjectionPolicy.Action.LOCAL_ONLY,
            OneTapVoiceInjectionPolicy.decide(InjectMode.SHIZUKU, shizukuReady = false, rootAvailable = false),
        )
        assertEquals(
            OneTapVoiceInjectionPolicy.Action.START_ROOT,
            OneTapVoiceInjectionPolicy.decide(InjectMode.ROOT, shizukuReady = false, rootAvailable = true),
        )
        assertEquals(
            OneTapVoiceInjectionPolicy.Action.LOCAL_ONLY,
            OneTapVoiceInjectionPolicy.decide(InjectMode.ROOT, shizukuReady = false, rootAvailable = false),
        )
        assertEquals(
            OneTapVoiceInjectionPolicy.Action.NONE,
            OneTapVoiceInjectionPolicy.decide(InjectMode.NORMAL, shizukuReady = true, rootAvailable = true),
        )

        val viewModel = source("com/rvc/app/RvcViewModel.kt")
        val startup = viewModel.substringAfter("fun setHalActive(active: Boolean)")
            .substringBefore("private var oneTapInjectionJob")
        assertTrue(startup.contains("startOneTapInjectionIfNeeded()"))
        assertTrue(startup.contains("voiceStartJob?.isActive == true"))
        assertTrue(startup.indexOf("voiceStartJob?.cancel()") < startup.indexOf("active == voiceIsRunning"))
        assertTrue(startup.contains("pendingStop?.join()"))
        assertTrue(startup.contains("pendingInjection?.join()"))
        assertTrue(startup.contains("pendingInjection == null"))
        assertTrue(viewModel.contains("if (_injectRunning.value || VirtualMicEngine.isRunning()) return null"))
        assertTrue(viewModel.contains("start = kotlinx.coroutines.CoroutineStart.LAZY"))
        assertTrue(startup.contains("VirtualMicEngine.release(getApplication())"))

        val startRequests = HelperStartRequestGate()
        val pending = startRequests.reserve()
        assertTrue(startRequests.isCurrent(pending))
        startRequests.invalidateAll()
        assertFalse(startRequests.isCurrent(pending))
        val replacement = startRequests.reserve()
        assertTrue(startRequests.isCurrent(replacement))

        val engine = source("com/rvc/app/VirtualMicEngine.kt")
        val rootStart = engine.substringAfter("fun startHelper(").substringBefore("/** Shizuku shell 注入入口")
        val reserveUnderLock = "val startRequest = synchronized(lifecycleCleanupLock) { helperStartRequests.reserve() }"
        assertTrue(rootStart.contains(reserveUnderLock))
        val rootLifecycle = rootStart.substringAfter("val startSession = runCatching {").substringBefore("}.getOrElse")
        assertTrue(rootLifecycle.contains("synchronized(lifecycleCleanupLock)"))
        assertTrue(rootLifecycle.indexOf("helperStartRequests.isCurrent(startRequest)") < rootLifecycle.indexOf("life.beginAfterCleanup"))
        assertTrue("Root fork must be serialized with release", rootStart.contains("helperStartRequests.runIfCurrent(startRequest, lifecycleCleanupLock)"))
        assertTrue("Cancellation must pass through the one-shot terminal callback", rootStart.contains("fun cancelStart("))

        val release = engine.substringAfter("fun release(ctx: Context? = null)")
            .substringBefore("fun releaseIfOwner(")
        val releaseLifecycle = release.substringAfter("val g = synchronized(lifecycleCleanupLock) {").substringBefore("\n        if (g == 0)")
        assertTrue(releaseLifecycle.indexOf("helperStartRequests.invalidateAll()") < releaseLifecycle.indexOf("val cur = synchronized(this)"))

        val shizukuStart = engine.substringAfter("fun startShizuku(").substringBefore("/** 同步版")
        assertTrue(shizukuStart.contains(reserveUnderLock))
        val shizukuLifecycle = shizukuStart.substringAfter("gen = synchronized(lifecycleCleanupLock) {").substringBefore("\n            if (gen == 0)")
        assertTrue(shizukuLifecycle.indexOf("helperStartRequests.isCurrent(startRequest)") < shizukuLifecycle.indexOf("life.beginAfterCleanup"))
        val setInject = viewModel.substringAfter("suspend fun setInjectRunning(on: Boolean)")
            .substringBefore("private fun openInjectAsync()")
        assertTrue(setInject.contains("currentCoroutineContext().isActive"))
    }

    @Test fun earbackEnabledIsTheInverseOfMuteLocalPlayback() {
        assertEquals(false, EarbackPolicy.muteLocalPlayback(earbackEnabled = true))
        assertEquals(true, EarbackPolicy.muteLocalPlayback(earbackEnabled = false))
        assertEquals(true, EarbackPolicy.earbackEnabled(muteLocalPlayback = false))
        assertEquals(false, EarbackPolicy.earbackEnabled(muteLocalPlayback = true))
        assertEquals(true, EarbackPolicy.storedEnabledOrDefault(null))

        val viewModel = source("com/rvc/app/RvcViewModel.kt")
        assertTrue(viewModel.contains("putBoolean(EarbackPolicy.PREFERENCE_KEY, earbackEnabled)"))
        assertTrue(viewModel.contains("fun setEarbackEnabled(enabled: Boolean)"))
        assertTrue(viewModel.contains("setMutePlayback(EarbackPolicy.muteLocalPlayback(enabled))"))
        val home = source("com/rvc/app/GlassBusScreen.kt")
        val island = source("com/rvc/app/island/IslandConsole.kt")
        assertTrue(home.contains("vm.setEarbackEnabled(!earbackEnabled)"))
        assertTrue(island.contains("IslandCommand.SetEarbackEnabled(!state.earbackEnabled)"))
    }

    @Test fun defaultInjectionTargetsIncludeAllSixSourcesIncludingMic() {
        assertTrue(VirtualMicEngine.Target.MIC.defaultOn)
        assertTrue(VirtualMicEngine.DEFAULT_TARGETS.contains(VirtualMicEngine.Target.MIC))
        assertEquals(VirtualMicEngine.Target.entries.toSet(), VirtualMicEngine.DEFAULT_TARGETS.toSet())
        val viewModel = source("com/rvc/app/RvcViewModel.kt")
        assertTrue(viewModel.contains("core.prefs.getStringSet(\"vm_inject_targets\", null)"))
        assertTrue(viewModel.contains("?: VirtualMicEngine.DEFAULT_TARGETS.map { it.name }.toSet()"))
    }

    @Test fun shizukuAudioPolicyExcludesOnlyTheRegisteredAppCaller() {
        assertEquals(listOf(12345), WhaleInjectorExclusionPolicy.uids(callerUid = 12345))
        assertEquals(emptyList<Int>(), WhaleInjectorExclusionPolicy.uids(callerUid = -1))
        val service = source("com/rvc/app/inject/WhaleInjectorService.kt")
        val exclusion = service.substringAfter("val ex = runCatching {").substringBefore("val built =")
        assertTrue(exclusion.contains("WhaleInjectorExclusionPolicy.uids(callerUid)"))
        assertFalse(exclusion.contains("Process.myUid()"))
        assertTrue(service.contains("val callingUidNow = Binder.getCallingUid()"))
        assertTrue(service.contains("transactInner(callingUidNow, code, data, reply, flags)"))
        assertTrue(service.contains("guardAppUid = callingUidNow"))
        assertTrue(service.contains("callerUid = callingUidNow"))
        assertFalse(service.contains("@Volatile private var callingUidNow"))
    }
}
