package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PR-D3B 源码守卫：试听会话 owner CAS 与输入路由恢复必须接在真实采集链路上。 */
class PreviewHandoffSourceGuardTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }

    private val preview by lazy { src("AppAudioPreview.kt") }

    @Test fun globalRackAndDpdfAreReleasedOnlyThroughSessionOwner() {
        // 唯一的裸 EchidnaRack.release() / resetDpdf() 收尾在 owner 门控的 helper 里。
        assertEquals(1, Regex("EchidnaRack\\.release\\(\\)").findAll(preview).count())
        val helper = preview.substringAfter("private fun releaseGlobalCaptureResources(sid: Int)").substringBefore("\n    }")
        assertTrue(helper.contains("globalCaptureResources.releaseIfOwner(sid)"))
        assertTrue(helper.contains("EchidnaRack.release()"))
        assertTrue(helper.contains("AudioMixBus.resetDpdf()"))
        val close = preview.substringAfter("val captureClose = DelayedCloseHandoff {").substringBefore("val playbackClose")
        assertTrue(close.contains("releaseGlobalCaptureResources(sid)"))
        assertFalse(close.contains("EchidnaRack.release()"))
        // 复审 #3：shell 并发麦只按本会话 token 停止，由控制线程在远端调用返回后执行一次。
        assertTrue("会话收尾交给控制线程", close.contains("shellControl.shutdown()"))
        assertTrue(preview.contains("override fun stop(token: Long) = WhaleShizukuLauncher.stopShellMic(token)"))
        assertTrue(preview.contains("PreviewSession.publishIfOwner(sid) { globalCaptureResources.claim(sid) }"))
    }

    @Test fun nativeEngineIsPublishedOnlyAfterOwnerRecheck() {
        val afterStart = preview.substringAfter("nativeEngine!!.start()").substringBefore("onStatus(\"原生角色就绪")
        assertTrue(afterStart.contains("PreviewSession.publishIfOwner(sid) { activeNativeEngine = engineToPublish }"))
        assertTrue(afterStart.contains("throw PreviewSupersededException(\"原生引擎启动\")"))
        assertFalse(preview.contains("activeNativeEngine = nativeEngine"))
    }

    @Test fun recorderIsPublishedOnlyAfterStartRecordingOwnerRecheck() {
        val beforeStart = preview.substringAfter("val builtRecord = openLocalRecord()").substringBefore("mic.startRecording()")
        assertFalse("startRecording 之前不得发布共享 recorder", beforeStart.contains("recorder = rec"))
        val afterStart = preview.substringAfter("mic.startRecording()").substringBefore("noteCaptureRoute(mic)")
        assertTrue(afterStart.contains("PreviewSession.publishIfOwner(sid)"))
        assertTrue(afterStart.contains("recorder = recToPublish"))
        assertTrue(afterStart.contains("throw PreviewSupersededException(\"AudioRecord.startRecording\")"))
        // 被取代不是失败：不向用户报“试听失败”。
        val catchBlock = preview.substringAfter("if (t is PreviewSupersededException) {").substringBefore("} else {")
        assertFalse(catchBlock.contains("onStatus("))
    }

    @Test fun routeRecoveryRebuildIsOwnerGatedAndSingleWriter() {
        val rebuild = preview.substringAfter("fun rebuildLocalRecord(): Boolean {").substringBefore("\n            try {")
        assertTrue(rebuild.contains("openRecoveryRecord()"))
        assertTrue(rebuild.contains("PreviewSession.publishIfOwner(sid)"))
        assertTrue(rebuild.contains("routeRecovery.onRebuildFailed("))
        assertTrue(rebuild.contains("routeRecovery.onRebuildSucceeded()"))
        assertTrue("重建后输出落在外放时必须重挂 AEC", rebuild.contains("AcousticEchoCanceler.create(fresh.record.audioSessionId)"))
        val capture = preview.substringAfter("val n = if (usingShellMic) {").substringBefore("if (!readPolicy.onRead(n)) continue")
        assertTrue(capture.contains("routeRecovery.poll(SystemClock.elapsedRealtime())"))
        assertTrue(capture.contains("InputRouteRecoveryPolicy.Decision.FATAL"))
        assertTrue("DEAD_OBJECT 必须先于致命读策略被拦截", capture.contains("if (r == AudioRecord.ERROR_DEAD_OBJECT && !sess.stopping)"))
        assertFalse(capture.contains("本地 AudioRecord 不可用"))
    }

    @Test fun deviceCallbackIsRegisteredAndStrictlyUnregisteredAndDecoupledFromNoisy() {
        assertTrue(preview.contains("am.registerAudioDeviceCallback(callback, null)"))
        assertTrue(preview.contains("override fun onAudioDevicesRemoved("))
        val fin = preview.substringAfter("// PR-D3B：先严格注销输入路由监听")
        assertTrue(fin.substringBefore("runCatching { localOutputSafety?.close() }").contains("unregisterAudioDeviceCallback(cb)"))
        // 输入路由恢复与输出侧 ACTION_AUDIO_BECOMING_NOISY 静音完全解耦。
        assertFalse(preview.contains("BECOMING_NOISY"))
        val noisy = src("LocalAudioOutputMonitor.kt")
        assertTrue(noisy.contains("ACTION_AUDIO_BECOMING_NOISY"))
        assertFalse(noisy.contains("AudioDeviceCallback"))
        val policy = src("PreviewHandoffPolicies.kt")
        assertFalse("策略保持纯 JVM", policy.contains("import android."))
    }

    /** T-133：引擎加载要几秒，期间拖的滑杆先记住、发布之后补送；新一次启动不带上一次没送出去的。 */
    @Test fun slidersMovedWhileTheEngineLoadsAreNotLost() {
        assertTrue(preview.substringAfter("fun updateLiveParams(").substringBefore("fun start(").contains("return startupParams.offer(roleDir to params) {"))
        val afterStart = preview.substringAfter("nativeEngine!!.start()").substringBefore("onStatus(\"原生角色就绪")
        assertTrue("先发布再补送", afterStart.indexOf("activeNativeEngine = engineToPublish") in 0 until afterStart.indexOf("startupParams.flush {"))
        val claim = preview.substringAfter("RvcDiagnostics.record(\"AppAudioPreview.start requested\")").substringBefore("prev = session")
        assertTrue("占位之前先清掉旧的", claim.indexOf("startupParams.clear()") in 0 until claim.indexOf("running = true"))
        val started = src("RvcViewModel.kt").substringAfter("AppAudioPreview.start(").substringBefore("val alive = AppAudioPreview.isRunning()")
        assertTrue("取参数之后、占位之前改的也补上", started.contains("onVoiceParamsChanged()"))
    }
}
