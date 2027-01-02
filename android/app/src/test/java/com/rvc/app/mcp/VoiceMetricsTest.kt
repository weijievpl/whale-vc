/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-235：指标要对得上纸上算得出来的答案，同一段声音每次都一样。 */
class VoiceMetricsTest {
    private fun Map<String, Any?>.db(name: String) = getValue(name) as Double

    @Test fun aSineMeasuresWhatTheBookSays() {
        val said = VoiceMetrics.of(SoundKit.tone(200.0, 1.0, 48_000), 48_000)
        assertEquals(-9.03, said.db("rmsDbfs"), 0.011)
        assertEquals(-6.02, said.db("peakDbfs"), 0.011)
        assertEquals(3.01, said.db("crestFactorDb"), 0.011)
        assertEquals(0, said["clippingSamples"])
    }

    @Test fun samplesAgainstTheCeilingAreCounted() {
        val x = SoundKit.tone(200.0, 1.0, 48_000, level = 0.9)
        x[100] = 1f
        x[200] = -1f
        x[300] = 32_767f / 32_768f
        x[400] = 0.999f
        val said = VoiceMetrics.of(x, 48_000)
        assertEquals(3, said["clippingSamples"])
        assertEquals(0.0, said.db("peakDbfs"), 0.0)
    }

    /** 没有声音也要答得出来：不是负无穷、不是 NaN，编不出的写 null。 */
    @Test fun silenceHasNoPitchAndNoInfinity() {
        val said = VoiceMetrics.of(FloatArray(48_000), 48_000)
        assertEquals(VoiceMetrics.FLOOR_DB, said.db("rmsDbfs"), 0.0)
        assertNull(said["crestFactorDb"])
        assertEquals(0.0, said.db("voicedRatio"), 0.0)
        for (name in listOf("f0MedianHz", "f0P10Hz", "f0P90Hz", "f0IqrSemitones")) assertNull(name, said[name])
        assertTrue((said["bandsDb"] as Map<*, *>).values.all { it == VoiceMetrics.FLOOR_DB })
        assertTrue("写得进 JSON", McpJson.write(said).isNotEmpty())
    }

    @Test fun eachToneLandsInItsOwnBand() {
        for ((hz, name) in listOf(200.0 to "low", 1_000.0 to "body", 3_000.0 to "presence", 7_000.0 to "air")) {
            val said = VoiceMetrics.bands(SoundKit.tone(hz, 1.0, 48_000), 48_000)
            assertEquals(listOf("low", "body", "presence", "air"), said.keys.toList())
            assertEquals("$hz", 0.0, said.getValue(name)!!, 0.05)
            said.filterKeys { it != name }.forEach { (other, db) -> assertTrue("$hz 漏进了 $other：$db", db!! < -40) }
        }
    }

    @Test fun aNarrowRecordingSaysWhatItCannotHold() {
        val said = VoiceMetrics.bands(SoundKit.tone(3_000.0, 1.0, 8_000), 8_000)
        assertEquals(0.0, said.getValue("presence")!!, 0.05)
        assertNull("8 kHz 的录音里没有 5000 Hz 以上", said["air"])
    }

    @Test fun pitchIsFoundAtAnySampleRate() {
        for (rate in listOf(8_000, 16_000, 22_050, 44_100, 48_000, 96_000)) {
            val said = VoiceMetrics.pitch(SoundKit.hum(220.0, 1.0, rate), rate)
            for (name in listOf("f0P10Hz", "f0MedianHz", "f0P90Hz")) assertEquals("$rate $name", 220.0, said.db(name), 1.5)
            assertTrue("$rate", said.db("voicedRatio") > 0.95)
            assertTrue("$rate", said.db("f0IqrSemitones") < 0.1)
        }
    }

    @Test fun twoNotesShowTheirDistance() {
        val said = VoiceMetrics.pitch(SoundKit.hum(200.0, 1.0, 16_000) + SoundKit.hum(300.0, 1.0, 16_000), 16_000)
        assertEquals(200.0, said.db("f0P10Hz"), 1.5)
        assertEquals(300.0, said.db("f0P90Hz"), 1.5)
        assertEquals("纯五度是 7.02 个半音", 7.02, said.db("f0IqrSemitones"), 0.15)
    }

    @Test fun theSameSoundAlwaysMeasuresTheSame() {
        val x = SoundKit.hum(180.0, 1.5, 44_100)
        assertEquals(VoiceMetrics.of(x, 44_100), VoiceMetrics.of(x.copyOf(), 44_100))
    }

    /** 降采样之前没滤干净的高频会折回来，冒充音高。 */
    @Test fun resamplingKeepsWhatFitsAndDropsTheRest() {
        fun middle(x: FloatArray) = x.copyOfRange(1_000, x.size - 1_000)
        fun rms(x: FloatArray) = sqrt(x.sumOf { it.toDouble() * it } / x.size)
        for (rate in listOf(44_100, 48_000)) {
            val kept = middle(VoiceMetrics.to16k(SoundKit.tone(1_000.0, 1.0, rate), rate))
            val wanted = middle(SoundKit.tone(1_000.0, 1.0, 16_000))
            assertTrue("$rate", kept.indices.all { abs(kept[it] - wanted[it]) < 0.005f })
            assertTrue("$rate", rms(middle(VoiceMetrics.to16k(SoundKit.tone(10_000.0, 1.0, rate), rate))) < 0.0035)
        }
    }
}
