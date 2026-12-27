/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 社区卡片上的作者头像：只去认识的地方取，取一次就留着，取不到就画首字。 */
class AuthorFacesTest {

    private val dir = Files.createTempDirectory("faces").toFile()
    private var clock = 1_000_000L
    private val asked = ArrayList<String>()

    @After fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun png(size: Int = 64) = ByteArray(size).also { byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47).copyInto(it) }
    private fun store(maxBytes: Long = 10_000, reply: (String) -> ByteArray?) =
        AuthorFaceStore(dir, maxBytes, { clock }) { asked += it; reply(it) }

    @Test fun facesAreAskedForSmallAndOnlyFromTheSiteItself() {
        for (host in listOf("resources.modelscope.cn", "resouces.modelscope.cn")) {
            assertEquals("https://$host/avatar/a679a1be.png?x-oss-process=image/resize,w_144", AuthorFacePolicy.address(" https://$host/avatar/a679a1be.png "))
        }
        for (no in listOf(
            null, "", "a679a1be.png", "http://resources.modelscope.cn/avatar/a.png",
            "https://evil.example/avatar/a.png", "https://resources.modelscope.cn.evil.example/avatar/a.png",
            "https://user@resources.modelscope.cn/avatar/a.png", "https://resources.modelscope.cn:8443/avatar/a.png",
            "https://resources.modelscope.cn/avatar/../secret.png", "https://resources.modelscope.cn/avatar/%2e%2e/secret.png",
            "https://resources.modelscope.cn/other/a.png",
            "https://resources.modelscope.cn/avatar/organization-default-avatar.png",
            "https://img.alicdn.com/imgextra/i1/O1CN01yhHrHg1Pdl3UKPhGc_!!6000000001864-2-tps-88-88.png",
        )) assertNull("$no", AuthorFacePolicy.address(no))
    }

    @Test fun aHuggingFaceFaceTakesOneMoreQuestion() {
        val real = "https://cdn-avatars.huggingface.co/v1/production/uploads/6adecf5d/-nMTHG45.jpeg"
        assertEquals(real, AuthorFacePolicy.answered("""{"avatarUrl":"$real"}"""))
        for (no in listOf(
            """{"avatarUrl":"https://huggingface.co/avatars/6449b20c.svg"}""",
            """{"avatarUrl":"https://cdn-avatars.huggingface.co/v1/production/uploads/a.svg"}""",
            """{"avatarUrl":"https://cdn-avatars.huggingface.co.evil.example/v1/production/uploads/a.png"}""",
            """{"avatarUrl":"http://cdn-avatars.huggingface.co/v1/production/uploads/a.png"}""",
            """{"error":"not found"}""", "<html>", "",
        )) assertNull(no, AuthorFacePolicy.answered(no))
        val ask = AuthorFacePolicy.lookup("ArkanDash")
        assertEquals("先当个人问，再当团队问", listOf("https://huggingface.co/api/users/ArkanDash/avatar", "https://huggingface.co/api/organizations/ArkanDash/avatar"), AuthorFacePolicy.lookups(ask))
        assertEquals("魔搭的头像直接就能取，不用问", emptyList<String>(), AuthorFacePolicy.lookups("https://resources.modelscope.cn/avatar/a.png"))
    }

    @Test fun theStandInShowsTheFirstReadableLetter() {
        assertEquals(listOf("M", "爱", "3", "音", "Q", "音"), listOf("moyun520", "爱配音", "_-3d", "🎤", "🎤 qi", "").map(AuthorFacePolicy::letter))
        assertEquals("同一个人到哪都一个颜色", AuthorFacePolicy.hue("AI Hobbyist"), AuthorFacePolicy.hue(" ai hobbyist "))
        val hues = ('a'..'z').map { AuthorFacePolicy.hue("author-$it") }.toSet()
        assertTrue("一页里不会全是一种颜色：$hues", hues.size >= 4)
    }

    @Test fun aFaceIsFetchedOnce() {
        val faces = store { png() }
        val first = faces.file("https://a/1")!!
        assertArrayEquals(png(), first.readBytes())
        assertEquals(first, faces.file("https://a/1"))
        assertEquals("换一个新的仓库对象，手机里那份还在", first, store { error("不该再去取") }.file("https://a/1"))
        assertEquals(listOf("https://a/1"), asked)
        assertNotEquals(first, faces.file("https://a/2"))
        assertTrue("文件名里没有地址里的字", first.name.matches(Regex("[0-9a-f]{32}\\.face")))
    }

    @Test fun aMissWaitsBeforeTryingAgain() {
        var online = false
        val faces = store { if (online) png() else error("offline") }
        repeat(5) { assertNull(faces.file("https://a/1")) }
        assertEquals("来回滑动不会反复去要", 1, asked.size)
        online = true
        clock += AuthorFaceStore.RETRY_MS - 1
        assertNull(faces.file("https://a/1"))
        clock += 1
        assertTrue(faces.file("https://a/1")!!.isFile)
        assertEquals(2, asked.size)
    }

    @Test fun missesAreForgottenBeforeTheyPileUp() {
        val faces = store { null }
        for (i in 0 until 150) faces.file("https://a/$i")
        assertEquals("滑过再多没头像的作者，也只记这么多", AuthorFaceStore.MAX_MISSED, faces.missing)
        asked.clear()
        faces.file("https://a/149")
        assertEquals("刚没取到的还记着", 0, asked.size)
        faces.file("https://a/0")
        assertEquals("最早的忘了，再问一次也无妨", 1, asked.size)
    }

    @Test fun halfWrittenFacesAreClearedAway() {
        val left = File(dir, AuthorFaceStore.nameOf("https://a/9") + ".part").apply { writeBytes(png()) }
        val faces = store { png() }
        assertTrue(faces.file("https://a/1")!!.isFile)
        assertTrue("上次写到一半的，第一次去取之前就清掉", !left.exists())
        // 正式的名字被一个文件夹占着，改名改不成。
        val blocked = File(dir, AuthorFaceStore.nameOf("https://a/2"))
        File(blocked, "x").apply { parentFile!!.mkdirs(); writeText("x") }
        assertNull(faces.file("https://a/2"))
        assertEquals("没存成的不留半张", listOf(true, false), listOf(blocked.isDirectory, dir.list()!!.any { it.endsWith(".part") }))
    }

    @Test fun everyRequestIsCheckedAgainRightBeforeItGoesOut() {
        val face = "https://cdn-avatars.huggingface.co/v1/production/uploads/6adecf5d/-nMTHG45.jpeg"
        val ask = AuthorFacePolicy.lookup("ArkanDash")
        val sent = ArrayList<String>()
        fun fetched(url: String, said: String = "{}"): ByteArray? = fetchFace(url) { sent += it; if ("/api/" in it) said.toByteArray() else png() }
        for (ok in listOf(AuthorFacePolicy.address("https://resources.modelscope.cn/avatar/a.png")!!, face)) assertArrayEquals(ok, png(), fetched(ok))
        assertArrayEquals(png(), fetched(ask, """{"avatarUrl":"$face"}"""))
        assertEquals(listOf(ask, face), sent.takeLast(2))
        sent.clear()
        // 地址不管从哪来，不在名单里的一个字节都不发。
        for (no in listOf(
            "https://evil.example/avatar/a.png", "http://resources.modelscope.cn/avatar/a.png", "https://127.0.0.1/avatar/a.png",
            "https://resources.modelscope.cn/avatar/a.png?x-oss-process=image/resize,w_9999", "https://huggingface.co/api/whoami-v2", "file:///data/a.png",
        )) assertNull(no, fetched(no))
        assertEquals(emptyList<String>(), sent)
        assertNull(fetched(ask, """{"avatarUrl":"https://evil.example/v1/production/uploads/a.png"}"""))
        assertEquals("问回来的地址不对，就停在问完那一步", listOf(ask), sent)
        for (odd in listOf("..", ".", "a/b", "a?x=1", "")) {
            assertTrue(odd, !AuthorFacePolicy.mayFetch("https://huggingface.co/api/users/$odd/avatar") && !AuthorFacePolicy.mayFetch("https://huggingface.co/api/organizations/$odd"))
        }
    }

    @Test fun webPagesAndOversizedPicturesAreNotKept() {
        val replies = mapOf(
            "https://a/html" to "<html>login</html>".toByteArray(), "https://a/empty" to ByteArray(0),
            "https://a/big" to png(AuthorFacePolicy.MAX_BYTES + 1), "https://a/none" to null,
        )
        val faces = store { replies[it] }
        for (url in replies.keys) assertNull(url, faces.file(url))
        assertEquals("什么都没留下", emptyList<String>(), dir.list().orEmpty().toList())
        val kinds = listOf(
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0), "GIF89a".toByteArray(), "RIFF1234WEBPVP8 ".toByteArray(), png(),
        )
        assertTrue(kinds.all(AuthorFacePolicy::looksLikeImage))
        assertTrue(listOf("RIFF1234WAVEfmt ".toByteArray(), byteArrayOf(0x89.toByte())).none(AuthorFacePolicy::looksLikeImage))
    }

    @Test fun theOldestUnusedFacesGoFirst() {
        val faces = store(maxBytes = 300) { png(100) }
        fun at(time: Long, url: String): File { clock = time; return faces.file(url)!! }
        val one = at(10_000, "https://a/1")
        val two = at(20_000, "https://a/2")
        val three = at(30_000, "https://a/3")
        at(40_000, "https://a/1")
        val stranger = File(dir, "note.txt").apply { writeText("不是头像") }
        val four = at(50_000, "https://a/4")
        assertEquals("刚看过的第一张留下，很久没看的第二张先走", listOf(true, false, true, true), listOf(one, two, three, four).map { it.isFile })
        assertTrue("不认识的文件不碰", stranger.isFile)
    }
}
