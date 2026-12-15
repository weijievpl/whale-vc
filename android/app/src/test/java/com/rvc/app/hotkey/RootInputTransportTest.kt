/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.hotkey

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RootInputTransportTest {
    private val monotonicSeconds = 12_345L

    private fun frame(seconds: Long=monotonicSeconds, micros: Long=250_000L, type: Int=1, code: Int=114, value: Int=1): ByteArray =
        ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(seconds).putLong(micros).putShort(type.toShort()).putShort(code.toShort()).putInt(value).array()

    @Test fun parsesNative64BitInputEventAndMapsToMonotonicMillis() {
        val event = RootInputEventParser.parseFrame(frame())!!.event!!
        assertEquals(114,event.event.code);assertEquals(1,event.event.value);assertEquals(12_345_250L,event.eventTimestampMillis)
    }
    @Test fun recognizesOnlyVolumeDownAndVolumeUpKeyCodes() {
        assertEquals(setOf(114),RootInputEventParser.parseFrame(frame(code=114))!!.event!!.let{setOf(it.event.code)})
        assertEquals(setOf(115),RootInputEventParser.parseFrame(frame(code=115))!!.event!!.let{setOf(it.event.code)})
        for(code in listOf(0,113,116,255)) assertNull(RootInputEventParser.parseFrame(frame(code=code))!!.event)
    }
    @Test fun discardsNonKeyEventTypesAndInvalidValues() {
        assertNull(RootInputEventParser.parseFrame(frame(type=0))!!.event)
        assertNull(RootInputEventParser.parseFrame(frame(value=3))!!.event)
        assertNull(RootInputEventParser.parseFrame(frame(value=-1))!!.event)
    }
    @Test fun repeatsAreParsedButTransportCanFilterThem() {
        val repeat=RootInputEventParser.parseFrame(frame(value=2))!!.event!!
        assertEquals(RootInputEventParser.VALUE_REPEAT,repeat.event.value)
    }
    @Test fun rejectsWrongFrameLengthAndInvalidTimeval() {
        assertNull(RootInputEventParser.parseFrame(ByteArray(23)))
        assertNull(RootInputEventParser.parseFrame(ByteArray(25)))
        assertNull(RootInputEventParser.parseFrame(frame(micros=1_000_000))!!.event)
        assertNull(RootInputEventParser.parseFrame(frame(seconds=-1))!!.event)
    }
    @Test fun handlesArithmeticOverflowInKernelTime() {
        assertNull(RootInputEventParser.parseFrame(frame(seconds=Long.MAX_VALUE,micros=999_999))!!.event)
    }
    @Test fun readerHandlesShortReadsUntilWhole24ByteRecord() {
        val data=frame()
        val chunks=object:ByteArrayInputStream(data){
            override fun read(b:ByteArray,off:Int,len:Int):Int=super.read(b,off,minOf(len,3))
        }
        assertArrayEquals(data,RootInputEventParser.readFrame(chunks))
        assertNull(RootInputEventParser.readFrame(ByteArrayInputStream(byteArrayOf())))
    }
    @Test fun candidateRequiresEventHandlerAndVolumeBitmapEvidence() {
        val proc="""I: Bus=0019 Vendor=0000 Product=0000 Version=0000
N: Name="volume keys"
H: Handlers=kbd event7
B: KEY=00040000000000000000000000000000

I: Bus=0019 Vendor=0000 Product=0000 Version=0000
N: Name="other input"
H: Handlers=kbd event8
B: KEY=00000000000000000000000000000000
"""
        val candidates=RootInputDeviceDiscovery.parse(proc)
        assertEquals(1,candidates.size);assertEquals("/dev/input/event7",candidates.single().eventPath)
        assertEquals(setOf(114),candidates.single().evidence)
    }
    @Test fun namedVolumeKeyEvidenceFindsCandidate() {
        val proc="""I: Bus=0019
N: Name="volume"
H: Handlers=event2
B: KEY_VOLUMEUP KEY_VOLUMEDOWN
"""
        assertEquals(setOf(114,115),RootInputDeviceDiscovery.parse(proc).single().evidence)
    }
    @Test fun bitmapDecodesLinuxKeyCode114And115() {
        assertEquals(setOf(114),RootInputDeviceDiscovery.volumeCodesFromBitmap("00040000000000000000000000000000"))
        assertEquals(setOf(115),RootInputDeviceDiscovery.volumeCodesFromBitmap("00080000000000000000000000000000"))
    }
    @Test fun recognizes64BitProcKeyBitmapWords() {
        assertEquals(setOf(114),RootInputDeviceDiscovery.volumeCodesFromBitmap("4000000000000 0"))
        assertEquals(setOf(115),RootInputDeviceDiscovery.volumeCodesFromBitmap("8000000000000 0"))
    }
    @Test fun missingOrInvalidKeyBitmapDoesNotCreateCandidate() {
        assertTrue(RootInputDeviceDiscovery.volumeCodesFromBitmap("xyz").isEmpty())
        val proc="I: Bus=0019\nH: Handlers=event1\nB: KEY=00000000000000000000000000000000\n"
        assertTrue(RootInputDeviceDiscovery.parse(proc).isEmpty())
    }
    @Test fun convertsKernelTimevalToMonotonicUptimeMilliseconds() {
        assertEquals(12_345_250L,RootInputClock.eventTimeMillis(monotonicSeconds,250_000L))
        assertNull(RootInputClock.eventTimeMillis(Long.MAX_VALUE,999_999L))
    }
    @Test fun monotonicTimestampRemainsInUptimeDomain() {
        assertEquals(12_345_250L,RootInputClock.toMonotonicMillis(monotonicSeconds,250_000L,1_700_000_000_000L,12_345_300L))
    }
    @Test fun realtimeTimestampIsShiftedIntoUptimeDomain() {
        assertEquals(12_345_250L,RootInputClock.toMonotonicMillis(1_700_000_000L,0L,1_700_000_000_050L,12_345_300L))
    }
    @Test fun timestampsFarFromBothClocksAreRejected() {
        assertNull(RootInputClock.toMonotonicMillis(100L,0L,1_700_000_000_000L,12_345L))
    }
    @Test fun rootPreferenceIsDisabledByDefault() {
        assertFalse(RootInputTransport.DEFAULT_ENABLED)
        assertFalse(RootInputSingleFlight.tryStartRoot(RootInputTransport.DEFAULT_ENABLED))
        assertFalse(RootInputSingleFlight.isRootActive())
    }
    @Test fun singleFlightRejectsDisabledStart() {
        RootInputSingleFlight.rootStopped()
        assertFalse(RootInputSingleFlight.tryStartRoot(false))
        assertFalse(RootInputSingleFlight.isRootActive())
    }
    @Test fun singleFlightAllowsOnlyOneRootReaderUntilStopped() {
        RootInputSingleFlight.rootStopped()
        assertTrue(RootInputSingleFlight.tryStartRoot(true))
        assertTrue(RootInputSingleFlight.isRootActive())
        assertFalse(RootInputSingleFlight.tryStartRoot(true))
        RootInputSingleFlight.rootStopped()
        assertFalse(RootInputSingleFlight.isRootActive())
        assertTrue(RootInputSingleFlight.tryStartRoot(true))
        RootInputSingleFlight.rootStopped()
    }
    @Test fun candidatesPrioritizeGpioThenPmicThenNumericEventOrderAndCapAtFour() {
        val input = listOf(
            RootInputDeviceDiscovery.Candidate("/dev/input/event9", "volume misc", setOf(114)),
            RootInputDeviceDiscovery.Candidate("/dev/input/event7", "pmic_pon", setOf(115)),
            RootInputDeviceDiscovery.Candidate("/dev/input/event5", "gpio-keys", setOf(114,115)),
            RootInputDeviceDiscovery.Candidate("/dev/input/event2", "gpio-keys", setOf(114)),
            RootInputDeviceDiscovery.Candidate("/dev/input/event1", "gpio-keys", setOf(115)),
            RootInputDeviceDiscovery.Candidate("/dev/input/event8", "unknown key", setOf(115)),
        )
        assertEquals(listOf("/dev/input/event1", "/dev/input/event2", "/dev/input/event5", "/dev/input/event7"), RootInputDeviceDiscovery.prioritize(input).map { it.eventPath })
    }
    @Test fun rootProbeRequiresZeroUidAndExplainsDeniedOrMissingDevices() {
        assertFalse(RootInputRootProbe.isUidZero("uid=2000(shell)", 0))
        assertFalse(RootInputRootProbe.isUidZero("uid=0(root)", 1))
        assertTrue(RootInputRootProbe.isUidZero("uid=0(root) gid=0(root)", 0))
        assertTrue(RootInputRootProbe.failureReason(1,"uid=2000(shell)",emptyList()).contains("KernelSU"))
        assertTrue(RootInputRootProbe.failureReason(0,"uid=0(root)",emptyList()).contains("未发现"))
    }
    @Test fun rootProbeReportsReadyDeviceCount() {
        val devices = listOf(RootInputDeviceDiscovery.Candidate("/dev/input/event3","gpio-keys",setOf(114)))
        assertTrue(RootInputRootProbe.failureReason(0,"uid=0(root)",devices).contains("已发现"))
    }
    @Test fun eventNodePrioritizationDeduplicatesAndHonorsRequestedCap() {
        val c = RootInputDeviceDiscovery.Candidate("/dev/input/event2","gpio-keys",setOf(114))
        assertEquals(listOf(c),RootInputDeviceDiscovery.prioritize(listOf(c,c),4))
        assertTrue(RootInputDeviceDiscovery.prioritize(listOf(c),0).isEmpty())
    }

    @Test fun temporaryProbeProcessIsForciblyDestroyedAndWaited() {
        class ProbeProcess : Process() {
            var destroyed = false
            var waited = false
            private var alive = true
            override fun getOutputStream() = java.io.ByteArrayOutputStream()
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun waitFor(): Int { waited = true; alive = false; return 137 }
            override fun waitFor(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean {
                waited = true; alive = false; return timeout >= 0L
            }
            override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 137
            override fun destroy() { alive = false }
            override fun destroyForcibly(): Process { destroyed = true; alive = false; return this }
            override fun isAlive(): Boolean = alive
        }
        val process = ProbeProcess()
        RootProcessCleanup.destroyAndWait(process, 150)
        assertTrue(process.destroyed)
        assertTrue(process.waited)
        assertFalse(process.isAlive)
    }

    @Test fun doubleTapCommandMustNotBeMistakenForLongPressStart() {
        val mUp = VolumeKeyStateMachine()
        mUp.onEvent(VolumeKeyStateMachine.Key.VOLUME_UP, VolumeKeyStateMachine.Action.DOWN, 0)
        mUp.onEvent(VolumeKeyStateMachine.Key.VOLUME_UP, VolumeKeyStateMachine.Action.UP, 10)
        val secondUp = mUp.onEvent(VolumeKeyStateMachine.Key.VOLUME_UP, VolumeKeyStateMachine.Action.DOWN, 100)
        assertEquals(VolumeKeyStateMachine.Command.ToggleExpand, secondUp.command)
        assertFalse(mUp.shouldScheduleLongPress(wasDown = false, key = VolumeKeyStateMachine.Key.VOLUME_UP, action = VolumeKeyStateMachine.Action.DOWN, result = secondUp))

        val mDown = VolumeKeyStateMachine(expandKey = VolumeKeyStateMachine.Key.VOLUME_DOWN)
        mDown.onEvent(VolumeKeyStateMachine.Key.VOLUME_DOWN, VolumeKeyStateMachine.Action.DOWN, 0)
        mDown.onEvent(VolumeKeyStateMachine.Key.VOLUME_DOWN, VolumeKeyStateMachine.Action.UP, 10)
        val secondDown = mDown.onEvent(VolumeKeyStateMachine.Key.VOLUME_DOWN, VolumeKeyStateMachine.Action.DOWN, 100)
        assertEquals(VolumeKeyStateMachine.Command.ToggleExpand, secondDown.command)
        assertFalse(mDown.shouldScheduleLongPress(wasDown = false, key = VolumeKeyStateMachine.Key.VOLUME_DOWN, action = VolumeKeyStateMachine.Action.DOWN, result = secondDown))
    }

    @Test fun resetClearsRootActiveKeyTimerState() {
        val m=VolumeKeyStateMachine();m.onEvent(VolumeKeyStateMachine.Key.VOLUME_DOWN,VolumeKeyStateMachine.Action.DOWN,100)
        assertTrue(m.isDown());m.reset();assertFalse(m.isDown())
        assertFalse(m.onLongPress(1000).consume)
    }
    @Test fun volumeUpReleaseCannotCancelVolumeDownLongPress() {
        val m=VolumeKeyStateMachine();m.onEvent(VolumeKeyStateMachine.Key.VOLUME_DOWN,VolumeKeyStateMachine.Action.DOWN,100)
        assertFalse(m.onEvent(VolumeKeyStateMachine.Key.VOLUME_UP,VolumeKeyStateMachine.Action.UP,250).consume)
        assertTrue(m.isDown())
        assertEquals(VolumeKeyStateMachine.Command.ToggleBypass,m.onLongPress(600).command)
        assertTrue(m.onEvent(VolumeKeyStateMachine.Key.VOLUME_DOWN,VolumeKeyStateMachine.Action.UP,610).consume)
    }
    @Test fun repeatDownDoesNotResetOriginalLongPressDeadline() {
        val m=VolumeKeyStateMachine();m.onEvent(VolumeKeyStateMachine.Key.VOLUME_DOWN,VolumeKeyStateMachine.Action.DOWN,100)
        m.onEvent(VolumeKeyStateMachine.Key.VOLUME_DOWN,VolumeKeyStateMachine.Action.DOWN,400)
        assertEquals(VolumeKeyStateMachine.Command.ToggleBypass,m.onLongPress(600).command)
    }
    @Test fun upEventWithoutMatchingDownCannotBecomeTap() {
        val m=VolumeKeyStateMachine()
        assertFalse(m.onEvent(VolumeKeyStateMachine.Key.VOLUME_DOWN,VolumeKeyStateMachine.Action.UP,500).consume)
        assertFalse(m.onEvent(VolumeKeyStateMachine.Key.VOLUME_DOWN,VolumeKeyStateMachine.Action.DOWN,510).consume)
    }
}
