package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelPresetPitchHintTest {
    @Test
    fun `accepts p and pitch tags with sign`() {
        assertEquals(12, ModelPreset.parsePitchHint("胡桃_p+12"))
        assertEquals(-4, ModelPreset.parsePitchHint("御姐_pitch-4"))
        assertEquals(7, ModelPreset.parsePitchHint("role p7"))
    }

    @Test
    fun `accepts st tags`() {
        assertEquals(12, ModelPreset.parsePitchHint("萝莉_+12st"))
        assertEquals(-3, ModelPreset.parsePitchHint("大叔 (-3st)"))
    }

    @Test
    fun `strips disk prefix`() {
        assertEquals(12, ModelPreset.parsePitchHint("disk:胡桃_p+12"))
    }

    @Test
    fun `rejects technical tokens that look numeric`() {
        listOf("v2", "40k", "fp16", "10240", "hutao_v2-48k", "model_768", "x10240").forEach {
            assertNull("不应把 $it 当变调：${ModelPreset.parsePitchHint(it)}", ModelPreset.parsePitchHint(it))
        }
    }

    @Test
    fun `rejects out of range and blank`() {
        assertNull(ModelPreset.parsePitchHint("p+25"))
        assertNull(ModelPreset.parsePitchHint("p-25"))
        assertNull(ModelPreset.parsePitchHint(""))
        assertNull(ModelPreset.parsePitchHint(null))
    }

    @Test
    fun `boundary values accepted`() {
        assertEquals(24, ModelPreset.parsePitchHint("p+24"))
        assertEquals(-24, ModelPreset.parsePitchHint("p-24"))
    }
}
