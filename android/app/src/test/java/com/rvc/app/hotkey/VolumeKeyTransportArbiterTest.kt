/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.hotkey

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class VolumeKeyTransportArbiterTest {
    @Test fun rootWinsOverReadyShizukuAndAccessibility() {
        assertEquals(VolumeKeyTransportArbiter.Channel.ROOT,
            VolumeKeyTransportArbiter.choose(true, VolumeKeyTransportArbiter.ProbeResult.AVAILABLE, true))
    }
    @Test fun shizukuWinsWhenRootUnavailable() {
        assertEquals(VolumeKeyTransportArbiter.Channel.SHIZUKU,
            VolumeKeyTransportArbiter.choose(false, VolumeKeyTransportArbiter.ProbeResult.AVAILABLE, true))
    }
    @Test fun shizukuTwoSecondTimeoutFailsClosedWithoutFallback() {
        assertEquals(2_000L, VolumeKeyTransportArbiter.SHIZUKU_PROBE_TIMEOUT_MS)
        assertNull(VolumeKeyTransportArbiter.choose(false, VolumeKeyTransportArbiter.ProbeResult.TIMEOUT, true))
    }
    @Test fun shizukuEaccesOrEpermMapsToSilentFallback() {
        listOf("java.io.IOException: EACCES", "Permission Denied: EPERM").forEach { failure ->
            val result = VolumeKeyTransportArbiter.classifyShizukuFailure(failure)
            assertEquals(VolumeKeyTransportArbiter.ProbeResult.PERMISSION_DENIED, result)
            assertTrue("$failure must fail closed", VolumeKeyTransportArbiter.shouldFallbackFromShizuku(result))
            assertNull(VolumeKeyTransportArbiter.choose(false, result, true))
        }
        assertEquals(VolumeKeyTransportArbiter.ProbeResult.TIMEOUT,
            VolumeKeyTransportArbiter.classifyShizukuFailure("binder still pending", timedOut = true))
    }
    @Test fun unavailableShizukuDoesNotUseAccessibilityFallback() {
        assertNull(VolumeKeyTransportArbiter.choose(false, VolumeKeyTransportArbiter.ProbeResult.UNAVAILABLE, true))
    }
    @Test fun noAvailableChannelFailsInsteadOfSilentlyActivatingOne() {
        assertNull(VolumeKeyTransportArbiter.choose(false, VolumeKeyTransportArbiter.ProbeResult.UNAVAILABLE, false))
    }
    @Test fun stateStartsAndPrioritizesRootProbe() {
        val a=VolumeKeyTransportArbiter(); assertEquals(VolumeKeyTransportArbiter.State.IDLE,a.state())
        assertEquals(VolumeKeyTransportArbiter.State.PROBING_ROOT,a.begin())
    }
    @Test fun rootActivationOnlyAllowedDuringRootProbe() {
        val a=VolumeKeyTransportArbiter(); assertFalse(a.rootReady())
        a.begin(); assertTrue(a.rootReady()); assertEquals(VolumeKeyTransportArbiter.Channel.ROOT,a.activeChannel())
    }
    @Test fun rootFailureMovesToShizukuProbe() {
        val a=VolumeKeyTransportArbiter(); a.begin()
        assertEquals(VolumeKeyTransportArbiter.State.PROBING_SHIZUKU,a.rootFailed())
    }
    @Test fun shizukuActivationRequiresItsProbeState() {
        val a=VolumeKeyTransportArbiter(); a.begin(); assertFalse(a.shizukuReady())
        a.rootFailed(); assertTrue(a.shizukuReady()); assertEquals(VolumeKeyTransportArbiter.Channel.SHIZUKU,a.activeChannel())
    }
    @Test fun shizukuFailureStopsWithoutAccessibilityProbe() {
        val a=VolumeKeyTransportArbiter(); a.begin(); a.rootFailed()
        assertEquals(VolumeKeyTransportArbiter.State.FAILED,a.shizukuFailed())
    }
    @Test fun rootLossInvalidatesRootBeforeStartingShizukuFallback() {
        val a=VolumeKeyTransportArbiter(); a.begin(); a.rootReady()
        assertEquals(VolumeKeyTransportArbiter.State.PROBING_SHIZUKU,a.rootFailed())
        assertFalse(a.accepts(VolumeKeyTransportArbiter.Channel.ROOT,VolumeKeyTransportArbiter.KeyEvent(114,1)))
    }
    @Test fun shizukuLossInvalidatesBinderChannelWithoutAccessibilityFallback() {
        val a=activeShizuku()
        assertEquals(VolumeKeyTransportArbiter.State.FAILED,a.shizukuFailed())
        assertFalse(a.accepts(VolumeKeyTransportArbiter.Channel.SHIZUKU,VolumeKeyTransportArbiter.KeyEvent(114,1)))
        assertFalse(a.accessibilityReady(true))
    }
    @Test fun accessibilityRouteIsDisabledEvenIfLegacyServiceIsEnabled() {
        val a=VolumeKeyTransportArbiter(); a.begin(); a.rootFailed(); a.shizukuFailed()
        assertFalse(a.accessibilityReady(false)); assertFalse(a.accessibilityReady(true))
        assertNull(a.activeChannel())
    }
    @Test fun onlyCurrentChannelCanDeliverEvents() {
        val a=VolumeKeyTransportArbiter(); a.begin(); a.rootFailed(); a.shizukuReady()
        val down=VolumeKeyTransportArbiter.KeyEvent(114,1)
        assertTrue(a.accepts(VolumeKeyTransportArbiter.Channel.SHIZUKU,down))
        assertFalse(a.accepts(VolumeKeyTransportArbiter.Channel.ROOT,down))
        assertFalse(a.accepts(VolumeKeyTransportArbiter.Channel.ACCESSIBILITY,down))
    }
    @Test fun stopInvalidatesOldChannelBeforeNextAttempt() {
        val a=VolumeKeyTransportArbiter(); a.begin(); a.rootFailed(); a.shizukuReady()
        a.stop()
        assertFalse(a.accepts(VolumeKeyTransportArbiter.Channel.SHIZUKU,VolumeKeyTransportArbiter.KeyEvent(114,1)))
        assertNull(a.activeChannel()); assertEquals(VolumeKeyTransportArbiter.State.IDLE,a.state())
    }
    @Test fun nonVolumeKeysAreDiscarded() {
        val a=activeShizuku()
        for(code in listOf(0,113,116,255)) assertFalse(a.accepts(VolumeKeyTransportArbiter.Channel.SHIZUKU,VolumeKeyTransportArbiter.KeyEvent(code,1)))
    }
    @Test fun kernelRepeatValueTwoIsDiscarded() {
        val a=activeShizuku()
        assertFalse(a.accepts(VolumeKeyTransportArbiter.Channel.SHIZUKU,VolumeKeyTransportArbiter.KeyEvent(114,2)))
    }
    @Test fun onlyPressAndReleaseValuesAreAccepted() {
        val a=activeShizuku()
        assertTrue(a.accepts(VolumeKeyTransportArbiter.Channel.SHIZUKU,VolumeKeyTransportArbiter.KeyEvent(115,0)))
        assertTrue(a.accepts(VolumeKeyTransportArbiter.Channel.SHIZUKU,VolumeKeyTransportArbiter.KeyEvent(115,1)))
        assertFalse(a.accepts(VolumeKeyTransportArbiter.Channel.SHIZUKU,VolumeKeyTransportArbiter.KeyEvent(115,3)))
    }
    @Test fun userServiceProcessCleanupForcesAndWaits() {
        class FakeProcess: Process() {
            var killed=false; var waited=false; var alive=true
            override fun getOutputStream()=ByteArrayOutputStream()
            override fun getInputStream()=ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream()=ByteArrayInputStream(byteArrayOf())
            override fun waitFor():Int { waited=true; alive=false; return 137 }
            override fun waitFor(timeout:Long,unit:java.util.concurrent.TimeUnit):Boolean { waited=true; alive=false; return true }
            override fun exitValue():Int=if(alive) throw IllegalThreadStateException() else 137
            override fun destroy() { alive=false }
            override fun destroyForcibly():Process { killed=true; alive=false; return this }
            override fun isAlive()=alive
        }
        val p=FakeProcess(); VolumeKeyUserProcessCleanup.stop(p,150)
        assertTrue(p.killed); assertTrue(p.waited); assertFalse(p.alive)
    }
    private fun activeShizuku()=VolumeKeyTransportArbiter().also { it.begin(); it.rootFailed(); it.shizukuReady() }
}
