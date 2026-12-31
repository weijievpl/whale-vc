/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-220 G1：声纹只以密文落盘；改一个字节、换一把钥匙、换一版都打不开；删了就真的没了。用真的 AES-GCM 跑。 */
class OwnerVaultTest {
    @get:Rule val tmp = TemporaryFolder()
    private val seal = GateKit.RealSeal()
    private val dir by lazy { File(tmp.root, "owner") }
    private val vault by lazy { OwnerVault({ dir }, seal) }
    private val file get() = File(dir, "owner_voice.bin")
    private val centre = FloatArray(VoicePrint.SIZE) { ((it * 37 % 19) - 9) / 10f }.also { VoicePrint.toUnit(it) }

    private fun loaded() = (vault.load() as OwnerVault.Ready).centre

    @Test fun whatGoesInComesOutBitForBit() {
        assertSame(OwnerVault.None, vault.load())
        assertFalse(vault.exists())
        vault.save(centre)
        assertArrayEquals(centre, loaded(), 0f)
        assertTrue("存的人手里那份不动", centre.any { it != 0f })
        assertArrayEquals("重新打开一次也一样", centre, (OwnerVault({ dir }, seal).load() as OwnerVault.Ready).centre, 0f)
    }

    @Test fun onlyCiphertextTouchesTheDiskAndItNeverRepeats() {
        vault.save(centre)
        val first = file.readBytes()
        val plain = java.nio.ByteBuffer.allocate(768).order(java.nio.ByteOrder.LITTLE_ENDIAN).also { it.asFloatBuffer().put(centre) }.array()
        assertEquals("头 6 + 随机数 12 + 密文 768 + 校验 16", 802, first.size)
        for (at in 0 until 768 - 8 step 8) {
            val piece = plain.copyOfRange(at, at + 8)
            assertFalse("第 $at 字节起能看见原文", (0..first.size - 8).any { i -> piece.indices.all { first[i + it] == piece[it] } })
        }
        vault.save(centre)
        val second = file.readBytes()
        assertFalse("同一份声纹两次存的密文不同", first.copyOfRange(18, 802).contentEquals(second.copyOfRange(18, 802)))
        assertEquals("旁边不留半成品", listOf("owner_voice.bin"), dir.list()!!.toList())
    }

    @Test fun anyChangedByteMakesItUnreadable() {
        vault.save(centre)
        val good = file.readBytes()
        for (at in listOf(0, 4, 5, 6, 17, 18, 400, 785, 801)) {
            file.writeBytes(good.copyOf().also { it[at] = (it[at] + 1).toByte() })
            assertSame("第 $at 个字节", OwnerVault.Broken, vault.load())
        }
        for (size in listOf(0, 5, 18, 801)) {
            file.writeBytes(good.copyOf(size))
            assertSame("只剩 $size 个字节", OwnerVault.Broken, vault.load())
        }
        file.writeBytes(good)
        assertArrayEquals(centre, loaded(), 0f)
    }

    @Test fun aLostKeyMeansRecordingAgainNotACrash() {
        vault.save(centre)
        seal.key = null
        assertSame(OwnerVault.Broken, vault.load())
        vault.save(centre)
        assertArrayEquals("重录一份就好", centre, loaded(), 0f)
    }

    @Test fun aFailedSaveKeepsTheOldOne() {
        vault.save(centre)
        val other = GateKit.owner()
        seal.failClose = true
        assertTrue(runCatching { vault.save(other) }.isFailure)
        seal.failClose = false
        assertArrayEquals(centre, loaded(), 0f)
        for (bad in listOf(FloatArray(VoicePrint.SIZE), FloatArray(10) { 1f }, FloatArray(VoicePrint.SIZE) { Float.NaN })) {
            assertTrue(runCatching { vault.save(bad) }.isFailure)
            assertArrayEquals(centre, loaded(), 0f)
        }
        assertEquals(listOf("owner_voice.bin"), dir.list()!!.toList())
    }

    @Test fun deletingTakesTheFileAndTheKey() {
        vault.save(centre)
        val stolen = file.readBytes()
        assertTrue(vault.delete())
        assertSame(OwnerVault.None, vault.load())
        assertEquals(null, seal.key)
        file.writeBytes(stolen)
        assertSame("就算有人留了一份密文，钥匙没了也打不开", OwnerVault.Broken, vault.load())
        assertTrue(vault.delete())
        assertTrue("本来就没有，也算删干净", vault.delete())
    }
}
