package com.rvc.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class InjectP0SourceGuardTest {
    private fun source(path: String): String {
        val candidates = listOf(File("android/app/src/main/java/$path"), File("src/main/java/$path"))
        return candidates.firstOrNull { it.isFile }?.readText() ?: error("missing source $path")
    }

    @Test fun shizukuRecordReadUsesShellAndHasFailureNullBoundary() {
        val src = source("com/rvc/app/RvcViewModel.kt")
        val body = src.substringAfter("private fun readRecordActivity(): List<String>?").substringBefore("/** 注入实时吞吐")
        assertTrue(body.contains("InjectMode.SHIZUKU"))
        assertTrue(body.contains("WhaleShizukuLauncher.shellCmd(command)"))
        assertTrue(body.contains("DeviceGuard.suExec"))
        assertTrue(body.contains("rc != 0 || !text.contains(\"Events log: recording activity\") || !text.contains(\"AudioDeviceBroker\")"))
        assertTrue(body.contains("InjectRecordReadPolicy.Result.Unavailable -> return null"))
    }

    @Test fun failedArbiterReadReturnsBeforeDecisionOrClose() {
        val src = source("com/rvc/app/RvcViewModel.kt")
        val body = src.substringAfter("private suspend fun tickArbiter()").substringBefore("/** 仲裁器最近一次")
        val failed = body.indexOf("if (activityLines == null)")
        val decision = body.indexOf("InjectArbiter.decide")
        assertTrue(failed >= 0 && decision > failed)
        assertTrue(body.substring(failed, decision).contains("return@withContext"))
    }

    @Test fun rootHelperFastPathSkipsForceSleepAndCombinesPidWithLaunch() {
        val src = source("com/rvc/app/VirtualMicEngine.kt")
        val body = src.substringAfter("fun startHelper(").substringBefore("/** Shizuku shell 注入入口")
        val setup = body.substringAfter("val setup = ").substringBefore(".waitFor(20,")
        assertTrue(setup.contains("if alive; then"))
        assertTrue(setup.contains("if alive; then force; sleep 0.5;"))
        assertTrue(body.contains("echo ${'$'}{android.os.Process.myPid()} > '${'$'}dir/app_pid'"))
        assertFalse(body.contains("val appPidSetup ="))
    }

    @Test fun modeSwitchCancelsWatchdogAndPerformsReleaseOnIoBeforeReset() {
        val src = source("com/rvc/app/RvcViewModel.kt")
        val body = src.substringAfter("fun setInjectMode(mode: InjectMode)").substringBefore("private val _rootType")
        assertTrue(body.contains("injectWatchdog?.cancel()"))
        assertTrue(body.contains("injectReqSeq.invalidateAll()"))
        assertTrue(body.contains("_injectOpening.value = true"))
        assertTrue(body.contains("withContext(Dispatchers.IO)"))
        assertTrue(body.contains("WhaleShizukuLauncher.resetBackend(app)"))
        val ui = source("com/rvc/app/GlassVmicScreen.kt")
        assertTrue(ui.contains("clickable(enabled = !injectOpening)"))
    }

    @Test fun rootHelperPendingStartIsInvalidatedBeforeLifecycleOwnerAcquisition() {
        val src = source("com/rvc/app/VirtualMicEngine.kt")
        val body = src.substringAfter("fun startHelper(").substringBefore("/** Shizuku shell 注入入口")
        val thread = body.indexOf("Thread({")
        val reserved = body.indexOf("helperStartRequests.reserve()")
        val worker = body.substringAfter("Thread({")
        assertTrue(reserved >= 0 && thread > reserved)
        assertTrue(worker.contains("synchronized(lifecycleCleanupLock)"))
        assertTrue(worker.indexOf("helperStartRequests.isCurrent(startRequest)") < worker.indexOf("life.beginAfterCleanup"))

        val lockStart = body.indexOf("helperStartRequests.runIfCurrent(startRequest, lifecycleCleanupLock)")
        val shellLaunch = body.indexOf("suExec(su, launch.command(")
        val handshake = body.indexOf("launch.hasPid()")
        assertTrue(lockStart >= 0 && shellLaunch > lockStart && handshake > shellLaunch)
        assertTrue(body.indexOf("stageAssets(ctx)") in 0 until lockStart)
        assertTrue(body.contains("exec /system/bin/app_process"))
        assertTrue(body.contains("launch.preparedCommand()"))
        assertTrue(body.contains("startLaunch?.isPrepared()"))
        assertTrue(body.contains("fun cancelStart("))
        val terminallyFinished = body.substringAfter("} finally {").substringBefore("}, \"vmic-start\")")
        assertTrue(terminallyFinished.contains("finishStart(gen, ticket, ok, err, cancelled, onState)"))
        assertTrue(terminallyFinished.contains("pendingSocket?.close()"))
        val cancellation = body.substringAfter("fun cancelStart(").substringBefore("\n            try {")
        assertFalse(cancellation.contains("finishStart("))

        val helper = source("com/rvc/app/HelperGen.kt")
        val launch = helper.substringAfter("class RootHelperLaunch(").substringBefore("/** Request sequence")
        assertTrue(launch.indexOf("preparedCommand()") < launch.indexOf("isPrepared()"))
        assertTrue(launch.contains("permissionCheck()"))
        assertTrue(launch.contains("stopCommand()"))
        assertTrue(launch.contains("fun revokeCommand()"))
        val cleanup = src.substringAfter("private fun cleanupDetached(").substringBefore("fun release(")
        assertTrue(cleanup.contains("rootHelperLaunch?.takeIf { it.generation == gen }"))
        assertTrue(cleanup.contains("if (launch != null && rootHelperLaunch === launch)"))
        val rootRevoke = cleanup.indexOf("(launch?.revokeCommand()")
        val stopTouch = cleanup.indexOf("touch '${'$'}helperDir/stop'")
        assertTrue(rootRevoke >= 0 && stopTouch > rootRevoke)

        val gate = HelperStartRequestGate()
        val lifecycleLock = Any()
        val request = gate.reserve()
        val sideEffectEntered = java.util.concurrent.CountDownLatch(1)
        val allowSideEffectExit = java.util.concurrent.CountDownLatch(1)
        val stopAttempting = java.util.concurrent.CountDownLatch(1)
        val launchResult = java.util.concurrent.atomic.AtomicBoolean(false)
        val stopFinished = java.util.concurrent.CountDownLatch(1)
        val launcher = Thread {
            launchResult.set(gate.runIfCurrent(request, lifecycleLock) {
                sideEffectEntered.countDown()
                allowSideEffectExit.await(2, java.util.concurrent.TimeUnit.SECONDS)
                true
            })
        }
        launcher.start()
        assertTrue(sideEffectEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val stopper = Thread {
            stopAttempting.countDown()
            synchronized(lifecycleLock) { gate.invalidateAll() }
            stopFinished.countDown()
        }
        stopper.start()
        assertTrue(stopAttempting.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val blockedDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        while (stopper.state != Thread.State.BLOCKED && stopFinished.count != 0L && System.nanoTime() < blockedDeadline) {
            Thread.yield()
        }
        val observedStopperState = stopper.state
        allowSideEffectExit.countDown()
        assertEquals("release must block behind the in-flight launch", Thread.State.BLOCKED, observedStopperState)
        launcher.join(2000)
        stopper.join(2000)
        assertTrue(launchResult.get())
        assertTrue(stopFinished.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse(gate.isCurrent(request))
    }

    @Test fun shizukuStartThreadCatchesThrowableAndCompletesFailureCallback() {
        val src = source("com/rvc/app/VirtualMicEngine.kt")
        val body = src.substringAfter("fun startShizuku(").substringBefore("/** 同步版")
        assertTrue(body.contains("Thread({"))
        assertTrue(body.contains("catch (t: Throwable)"))
        assertTrue(body.contains("onState(false, err, false)"))
    }

    @Test fun rootProbeProcessIsTrackedAndRemovedForUnifiedCleanup() {
        val src = source("com/rvc/app/hotkey/RootInputTransport.kt")
        val body = src.substringAfter("private fun runAsRoot(").substringBefore("private fun startRootInputProcess")
        assertTrue(body.contains("processes += child"))
        assertTrue(body.contains("finally"))
        assertTrue(body.contains("processes.remove(it)"))
        assertTrue(body.contains("child?.let(RootProcessCleanup::destroyAndWait)"))
    }

    @Test fun shizukuCleanupGuardWrapsRootTeardown() {
        val src = source("com/rvc/app/VirtualMicEngine.kt")
        val body = src.substringAfter("private fun cleanupDetached(").substringBefore("fun release(")
        val gate = body.indexOf("InjectModeCleanupPolicy.needsRootTeardown(oldMode)")
        val teardown = body.indexOf("suExec(su, teardown)")
        assertTrue(gate >= 0 && teardown > gate)
        assertTrue(body.substring(gate - 80, gate).contains("if (helperDir.isNotEmpty()"))
    }

    @Test fun selfTestFeedsToneWhileProbeRunsAndUsesCurrentModeTransport() {
        val viewModel = source("com/rvc/app/RvcViewModel.kt")
        assertTrue(viewModel.contains("VirtualMicEngine.feedTestTone(ms = SelfTestTonePlan.TONE_MS)"))
        assertTrue(viewModel.contains("toneJob.cancelAndJoin()"))
        val engine = source("com/rvc/app/VirtualMicEngine.kt")
        assertTrue(engine.contains("if (currentMode == InjectMode.SHIZUKU)"))
        assertTrue(engine.contains("stageSelfTestDexForShizuku(ctx)"))
        assertTrue(engine.contains("WhaleShizukuLauncher.shellCmd(cmd)"))
    }

    @Test fun selfTestUiUsesStructuredCountsAndNoSubstringPassHeuristic() {
        val ui = source("com/rvc/app/GlassVmicScreen.kt")
        assertTrue(ui.contains("selfTestReport?.isFullPass == true"))
        assertTrue(ui.contains("selfTestReport?.isPartial == true"))
        assertTrue(ui.contains("selfTestReport?.passCount"))
        assertFalse(ui.contains("contains(\"通过\")"))
        assertFalse(ui.contains("contains(\"PASS\""))
    }

    @Test fun userServiceUsesOfficialShizukuDestroyTransactionAndStopAlias() {
        val src = source("com/rvc/app/hotkey/VolumeKeyUserService.kt")
        assertTrue(src.contains("const val DESTROY_TRANSACTION = 16_777_114"))
        assertTrue(src.contains("TX_STOP, DESTROY_TRANSACTION"))
    }

    @Test fun ensureBoundAlwaysPostsConnectOnMainHandler() {
        val src = source("com/rvc/app/inject/WhaleShizukuLauncher.kt")
        val body = src.substringAfter("fun ensureBound(").substringBefore("/** 上次自启成功过")
        assertTrue(body.contains("main.post { startConnect(ctx) }"))
        assertFalse(body.contains("else startConnect(ctx)"))
    }
}
