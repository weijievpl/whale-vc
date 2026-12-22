/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-121：音色库滚动时的开销。封面缓存按真实行为测（真的跑组合与重组），页面接线用源码守卫。 */
class LibraryHotPathTest {

    // ---------------------------------------------------------------- 按字节封顶的缓存

    @Test fun overBudgetTheLeastRecentlyShownCoverGoesFirst() {
        val cache = ByteLru<String, Long>(10_000L) { it }
        cache.put("a", 4_000L)
        cache.put("b", 4_000L)
        assertEquals(4_000L, cache.get("a"))
        cache.put("c", 4_000L)
        assertNull("a 刚看过，最久没看的是 b", cache.get("b"))
        assertNotNull(cache.get("a"))
        assertNotNull(cache.get("c"))
        cache.clear()
        assertNull(cache.get("a"))
        cache.put("d", 9_000L)
        assertNotNull("清空以后预算也跟着还回来", cache.get("d"))
    }

    @Test fun budgetCountsEveryCoverExactlyOnce() {
        val cache = ByteLru<String, Long>(10_000L) { it }
        repeat(50) { cache.put("same", 6_000L) }
        cache.put("other", 4_000L)
        assertEquals("同一张反复放进去只算一份，两张正好放满", listOf(6_000L, 4_000L), listOf(cache.get("same"), cache.get("other")))
        cache.put("huge", 20_000L)
        assertNull("比整个预算还大的图不留", cache.get("huge"))
        val empty = ByteLru<Int, Long>(10 * ByteLru.MIN_ENTRY_BYTES) { it }
        repeat(1_000) { empty.put(it, 0L) }
        assertEquals("没有封面的角色再多，这张表也有上限", 10, (0 until 1_000).count { empty.get(it) != null })
    }

    // ---------------------------------------------------------------- 封面

    /** 假的角色目录：图片用一句话代替，顺便数清楚每一步各做了几次。 */
    private class Shelf {
        val files = HashMap<String, CoverOrigin>()
        val links = HashMap<String, String>()
        var online = true
        var looks = 0
        var decodes = 0
        var fetches = 0

        val cache = CoverCache<String>(
            maxBytes = 1_000_000L,
            bytesOf = { it.length.toLong() },
            worker = Dispatchers.Unconfined,
            find = { dir -> looks++; files[dir] },
            decode = { file, px -> decodes++; "${file.path}#${file.modifiedMs}@$px" },
            linkedUrl = { dir -> links[dir] },
        )

        fun fetch(url: String, px: Int): String? {
            fetches++
            return if (online) "$url@$px" else null
        }

        fun load(request: CoverRequest): CoverLoad<String> = runBlocking { cache.load(request) { url, px -> fetch(url, px) } }
    }

    private val rio = CoverRequest("/roles/rio", 640, null)

    @Test fun anUnchangedCoverIsDecodedOnceAndStaysTheSameObject() {
        val shelf = Shelf()
        shelf.files["/roles/rio"] = CoverOrigin("cover.webp", modifiedMs = 1, bytes = 9)
        assertFalse("还没取过：先铺底板，不先闪一张插画", shelf.cache.peek(rio).done)
        val first = shelf.load(rio)
        assertEquals("cover.webp#1@640", first.image)
        assertSame("再进屏幕时第一帧就有图", first, shelf.cache.peek(rio))
        repeat(20) { assertSame(first, shelf.load(rio)) }
        assertEquals("滚回来二十次：文件核对二十次，解码只有第一次", 21 to 1, shelf.looks to shelf.decodes)
        assertEquals("小头像按自己的尺寸另取一份", "cover.webp#1@96", shelf.load(rio.copy(targetPx = 96)).image)
        assertSame(first, shelf.cache.peek(rio))
    }

    @Test fun aReplacedOrRemovedCoverShowsUpOnTheNextLook() {
        val shelf = Shelf()
        shelf.files["/roles/rio"] = CoverOrigin("cover.webp", modifiedMs = 1, bytes = 9)
        shelf.load(rio)
        shelf.files["/roles/rio"] = CoverOrigin("cover_custom.webp", modifiedMs = 2, bytes = 9)
        assertEquals("cover_custom.webp#2@640", shelf.load(rio).image)
        shelf.files["/roles/rio"] = CoverOrigin("cover_custom.webp", modifiedMs = 3, bytes = 9)
        assertEquals("同名文件换了一张", "cover_custom.webp#3@640", shelf.load(rio).image)
        shelf.files["/roles/rio"] = CoverOrigin("cover_custom.webp", modifiedMs = 3, bytes = 10)
        shelf.load(rio)
        assertEquals("大小变了也算换过", 4, shelf.decodes)
        shelf.files.remove("/roles/rio")
        val gone = shelf.load(rio)
        assertTrue("封面删掉了，也没有远程封面：换成默认插画", gone.done && gone.image == null)
    }

    @Test fun localCoverWinsThenTheGivenUrlThenTheLinkedCatalogCover() {
        val shelf = Shelf()
        val given = rio.copy(fallbackUrl = "https://a/given.webp")
        shelf.links["/roles/rio"] = "https://a/linked.webp"
        assertEquals("https://a/linked.webp@640", shelf.load(rio).image)
        assertEquals("https://a/given.webp@640", shelf.load(given).image)
        repeat(5) { shelf.load(rio); shelf.load(given) }
        assertEquals("地址没变就不再取", 2, shelf.fetches)
        shelf.links["/roles/rio"] = "https://a/linked-v2.webp"
        assertEquals("目录换了图跟着换", "https://a/linked-v2.webp@640", shelf.load(rio).image)
        shelf.files["/roles/rio"] = CoverOrigin("cover.webp", modifiedMs = 1, bytes = 9)
        assertEquals("cover.webp#1@640", shelf.load(rio).image)
        assertEquals("cover.webp#1@640", shelf.load(given).image)
    }

    @Test fun aCoverThatCannotBeFetchedIsRetriedWithoutRedrawing() {
        val shelf = Shelf()
        shelf.online = false
        shelf.links["/roles/rio"] = "https://a/linked.webp"
        val offline = shelf.load(rio)
        assertTrue(offline.done && offline.image == null)
        repeat(3) { assertSame("还是没有网：同一个对象，界面不动", offline, shelf.load(rio)) }
        assertEquals("但每次都真的再试", 4, shelf.fetches)
        shelf.online = true
        assertEquals("https://a/linked.webp@640", shelf.load(rio).image)
        val nobody = CoverRequest(null, 640, null)
        val nothing = shelf.load(nobody)
        assertTrue("没有当前音色：不查文件，也不联网", nothing.done && nothing.image == null)
        assertSame(nothing, shelf.load(nobody))
        assertEquals(5 to 5, shelf.looks to shelf.fetches)
    }

    /** 真的跑一遍组合：卡片滚出去再滚回来，第一帧就是照片，后台核对完也不再重组。 */
    @Test fun aCardScrolledBackShowsItsPhotoInTheVeryFirstFrame() {
        val shelf = Shelf()
        shelf.files["/roles/rio"] = CoverOrigin("cover.webp", modifiedMs = 1, bytes = 9)
        val revision = mutableLongStateOf(0L)
        fun visit(during: (ComposeStage) -> Unit = {}): List<String?> {
            val shown = ArrayList<String?>()
            ComposeStage().use { stage ->
                stage.show {
                    val cover by shelf.cache.observe(rio, revision.longValue) { url, px -> shelf.fetch(url, px) }
                    shown += cover.image
                }
                repeat(3) { stage.frame() }
                during(stage)
            }
            return shown
        }
        assertEquals("第一次见：先底板，再照片", listOf(null, "cover.webp#1@640"), visit())
        assertEquals("滚回来：只组合一次，一上来就是照片", listOf("cover.webp#1@640"), visit())
        val touched = visit { stage ->
            revision.longValue++
            repeat(3) { stage.frame() }
        }
        assertEquals("别的角色换了封面：只为刷新次数本身走一遍，图还是那一张", listOf("cover.webp#1@640", "cover.webp#1@640"), touched)
        assertEquals("从头到尾只解码过一次", 1, shelf.decodes)
        val replaced = visit { stage ->
            shelf.files["/roles/rio"] = CoverOrigin("cover_custom.webp", modifiedMs = 2, bytes = 9)
            revision.longValue++
            repeat(3) { stage.frame() }
        }
        assertEquals("自己换了封面：新图到了再换上", "cover_custom.webp#2@640", replaced.last())
        assertFalse("换图途中不闪回底板", replaced.contains(null))
    }

    // ---------------------------------------------------------------- 接线

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    /** 卡片进屏幕时不读盘：找封面、查缺文件都在后台，组合里只查内存里的表。 */
    @Test fun cardsEnteringTheScreenNeverTouchTheDisk() {
        val view = src("RoleAvatar.kt").substringAfter("fun RoleCoverView(")
        for (disk in listOf("RoleAvatar.find(", "decodeScaled(", "lastModified()", "File(", "coverUrlOf(")) assertFalse(disk, view.contains(disk))
        val screen = src("GlassRealModelScreen.kt")
        assertFalse(screen.contains("ModelIntegrity."))
        assertTrue(screen.contains("val missing = roleIssues[role.modelId]"))
        val refresh = src("RvcViewModel.kt").substringAfter("fun refreshRoles()").substringBefore("\n    }\n")
        assertTrue("缺文件清单先到，角色列表后到：不会先写「已检测」再改口",
            refresh.indexOf("_roleIssues.value = issues") in 0 until refresh.indexOf("_roles.value = list"))
        assertTrue("清单在后台那一趟里算", refresh.indexOf("ModelIntegrity.reason(r.dir)") in 0 until refresh.indexOf("withContext(Dispatchers.Main)"))
        val remote = src("GlassModelLibrary.kt").substringAfter("internal fun RemoteCoverView(").substringBefore("\n}\n")
        assertTrue("校验地址、算 SHA-256 只在换图时做一次", remote.contains("remember { CoverImageLoader.peek(coverUrl, targetPx)?.asImageBitmap() }"))
    }

    /** 图片在后台就交给显卡；最多两张同时解码；退到后台放掉不在屏幕上的。 */
    @Test fun coversAreUploadedAheadAndReleasedInTheBackground() {
        val covers = src("RoleCovers.kt")
        assertTrue(covers.contains("worker = Dispatchers.IO.limitedParallelism(2),"))
        for ((file, text) in mapOf("RoleCovers.kt" to covers, "CoverImageLoader.kt" to src("CoverImageLoader.kt"), "AstraArtwork.kt" to src("AstraArtwork.kt"))) {
            assertTrue(file, text.contains("it.prepareToDraw()"))
            assertFalse("$file：Compose 可能还在画它，不能回收", text.contains("recycle()"))
        }
        val trim = src("RvcDiagnostics.kt").substringAfter("override fun onTrimMemory(").substringBefore("\n    }\n")
        assertTrue(trim.contains("TRIM_MEMORY_UI_HIDDEN") && trim.contains("RoleCovers.clear()") && trim.contains("CoverImageLoader.clearMemory()"))
    }

    /** 封面卡只跟封面卡互相复用；按钮对象在图标没变时不换新，卡片才跳得过去。 */
    @Test fun cardsAreReusedAsCardsAndSkippedWhenNothingChanged() {
        val screen = src("GlassRealModelScreen.kt")
        assertTrue(screen.contains("contentType = { COVER_CARD }) { index -> content(list[index]) }"))
        assertTrue(screen.contains("span = { GridItemSpan(maxLineSpan) }, contentType = key) { content() }"))
        val button = screen.substringAfter("fun previewButton(").substringBefore("\n    }\n")
        assertTrue(button.contains("derivedStateOf { LibraryPreviewPolicy.icon(roleId, currentRole, halActive) }") && button.contains("return remember(roleId, name, icon) {"))
        assertTrue("试听状态只交给正在试听的那一张", screen.contains("remember(entry.id) { derivedStateOf { audition.takeIf { it.voiceId == entry.id } } }.value"))
    }
}
