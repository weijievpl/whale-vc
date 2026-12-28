/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.CustomCoverPolicy
import com.rvc.app.RoleAvatar
import com.rvc.app.RoleManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-163：作者自己放在 .zip 里的封面。认得准、归得对、来路不正的不碰，用户自己放的那张永远不换掉。 */
class PackedPictureTest {
    private val root = createTempDirectory("packed-picture").toFile()

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(40) { it.toByte() }
    private val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(30)
    private val webp = "RIFF".toByteArray() + ByteArray(4) + "WEBPVP8 ".toByteArray() + ByteArray(30)
    private val model = "model".toByteArray()

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, bytes) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** 每个音色用上的是哪张：名字 → 包里的路径。 */
    private fun <T> open(bytes: ByteArray, block: (VoicePackage) -> T): T {
        val work = File(root, "work").apply { deleteRecursively(); mkdirs() }
        return VoicePackage.open(File(root, "in.zip").apply { writeBytes(bytes) }, "合集.zip", work).use(block)
    }

    private fun covers(vararg entries: Pair<String, ByteArray>): Map<String, String?> =
        open(zip(*entries)) { pack -> pack.items.filterIsInstance<VoicePackage.Voice>().associate { it.name to it.picture?.path } }

    // ---- 认哪些 ----

    @Test fun onlyFilesThatSayTheyAreTheCover() {
        val best = listOf("cover.png", "a/Cover.JPG", "keqing_cover.webp", "cover-v2.jpeg", "avatar.png", "thumb.jpg", "icon.webp", "封面.jpg")
        for (path in best) assertNotNull(path, PackedPicture.rank(path))
        assertTrue("封面比图标更像", PackedPicture.rank("cover.png")!! < PackedPicture.rank("icon.png")!!)
        for (path in listOf("截图.png", "readme.png", "discover.png", "cover.gif", "cover.svg", "cover.pth", "cover", "iconic.jpg", "covers/a.png")) assertNull(path, PackedPicture.rank(path))
    }

    @Test fun theContentHasToBeAPictureToo() {
        for (good in listOf(png, jpg, webp)) assertTrue(PackedPicture.genuine(good))
        for (bad in listOf(ByteArray(0), byteArrayOf(0x89.toByte()), "GIF89a".toByteArray(), "<svg/>".toByteArray(), "RIFF....WAVE".toByteArray(), model)) assertFalse(PackedPicture.genuine(bad))
        open(zip("a.pth" to model, "cover.png" to "<html>".toByteArray())) { pack ->
            val picture = (pack.items.single() as VoicePackage.Voice).picture!!
            assertEquals("不是能用的图片", assertThrows(IllegalArgumentException::class.java) { picture.read() }.message)
        }
    }

    // ---- 归谁 ----

    @Test fun aVoiceGetsThePictureInItsOwnFolder() {
        assertEquals(mapOf("胡桃" to "cover.png"), covers("weights/胡桃.pth" to model, "cover.png" to png))
        assertEquals(
            "一人一个文件夹，各用各的",
            mapOf("胡桃" to "甲/images/cover.png", "神里" to "乙/avatar.jpg", "刻晴" to null),
            covers("甲/胡桃.pth" to model, "甲/images/cover.png" to png, "乙/神里.pth" to model, "乙/avatar.jpg" to jpg, "丙/刻晴.pth" to model),
        )
        assertEquals("里面的压缩包也一样", mapOf("胡桃" to "胡桃.zip/icon.webp"), covers("胡桃.zip" to zip("胡桃.pth" to model, "icon.webp" to webp)))
        assertEquals("放得近的在前，一样近的看哪张更像封面", mapOf("胡桃" to "cover.png"), covers("胡桃.pth" to model, "a/cover.png" to png, "icon.png" to png, "cover.png" to png))
    }

    @Test fun aPictureForSeveralPeopleIsNobodys() {
        assertEquals("说不清是谁的，宁可没有", mapOf("胡桃" to null, "神里" to null), covers("胡桃.pth" to model, "神里.pth" to model, "cover.png" to png))
        assertEquals(mapOf("胡桃" to "甲/cover.png", "神里" to null), covers("甲/胡桃.pth" to model, "甲/cover.png" to png, "神里.pth" to model, "avatar.png" to png))
        assertEquals("同一个人的几个轮次共用", mapOf("胡桃_e100" to "cover.png", "胡桃_e200" to "cover.png"), covers("胡桃_e100.pth" to model, "胡桃_e200.pth" to model, "cover.png" to png))
        val role = zip("manifest.json" to "{}".toByteArray())
        assertEquals("旁边还有别的角色包", mapOf("胡桃" to null), covers("胡桃.pth" to model, "角色.zip" to role, "cover.png" to png))
    }

    // ---- 来路不正的 ----

    @Test fun namesThatClimbOutAreLeftAlone() {
        for (bad in listOf("../cover.png", "a/../../cover.png", "..\\cover.png", "/data/cover.png", "C:\\cover.png", "a/../cover.png")) {
            assertFalse(bad, PackedPicture.contained(bad))
            assertEquals(bad, mapOf("胡桃" to null), covers("胡桃.pth" to model, bad to png))
        }
        assertTrue(PackedPicture.contained("图 片/cover..png"))
    }

    @Test fun aPictureThatIsTooBigIsNeverRead() {
        val limit = PackedPicture.MAX_BYTES
        assertEquals("声明得太大的看都不看", mapOf("胡桃" to null), covers("胡桃.pth" to model, "cover.png" to png + ByteArray(limit)))
        assertEquals("正好两兆的可以", limit, open(zip("胡桃.pth" to model, "cover.png" to png + ByteArray(limit - png.size))) { (it.items.single() as VoicePackage.Voice).picture!!.read().size })
        // 声明只有一百个字节，解出来有八兆。
        val bomb = zip("胡桃.pth" to model, "cover.png" to png + ByteArray(8 shl 20))
        val le = ByteBuffer.wrap(bomb).order(ByteOrder.LITTLE_ENDIAN)
        val at = (0..bomb.size - 46).last { le.getInt(it) == 0x02014b50 }
        le.putInt(at + 24, 100)
        open(bomb) { pack ->
            val picture = (pack.items.single() as VoicePackage.Voice).picture!!
            assertTrue(assertThrows(IllegalArgumentException::class.java) { picture.read() }.message!!.contains("实际解压大小超过声明"))
        }
    }

    @Test fun aFolderFullOfPicturesDoesNotSlowTheScanDown() {
        val many = (1..2_000).map { "p$it/cover.png" to png }.toTypedArray()
        assertEquals(1, covers("胡桃.pth" to model, *many).size)
    }

    // ---- 放上去 ----

    @Test fun theUsersOwnPictureIsNeverReplaced() {
        val dir = File(root, "role").apply { mkdirs() }
        fun temp(text: String) = File(dir, ".cover-out-$text.tmp").apply { writeText(text) }
        assertTrue("还没有图片时放上", RoleManager.placeCover(temp("author"), dir, keepOld = true))
        assertEquals("author", RoleAvatar.find(dir)!!.readText())
        assertTrue("用户自己选的，直接换", RoleManager.placeCover(temp("mine"), dir, keepOld = false))
        assertFalse("再来一个同名的包，也不换掉用户的", RoleManager.placeCover(temp("again"), dir, keepOld = true))
        assertEquals("mine", File(dir, CustomCoverPolicy.FILE_NAME).readText())
    }

    @Test fun addingToAVoiceThatIsGoneOrAlreadyHasOneDoesNothing() {
        val files = File(root, "files")
        assertFalse(RoleManager.addPackedCover(files, "nobody", png))
        val dir = File(RoleManager.rolesDir(files), "mira").apply { mkdirs() }
        File(dir, "manifest.json").writeText("""{"model_id":"mira"}""")
        val mine = File(dir, CustomCoverPolicy.FILE_NAME).apply { writeText("mine") }
        assertEquals("真的是一个装好的音色", dir.canonicalFile, RoleManager.resolveRoleDir(files, "mira")?.canonicalFile)
        assertFalse(RoleManager.addPackedCover(files, "mira", png))
        assertEquals("mine", mine.readText())
        assertEquals("一个多余的文件都没留下", setOf(CustomCoverPolicy.FILE_NAME, "manifest.json"), dir.list()!!.toSet())
    }
}
