/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ModelScopeCatalog.FileKind
import java.io.IOException
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** VoiceModels：怎么问、怎么读它那半张网页、链接怎么归成一种、问得多勤。每一行的写法照 2026-12-28 实测的回答抄。 */
class VoiceModelsCatalogTest {
    private val icon = "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24'><path d='M8 5v14l11-7z'/><title>105 MB</title></svg>"

    private fun row(id: String, title: String, url: String, who: String? = null, size: String? = null, votes: String = "", dead: Boolean = false) =
        "<tr><td><a href='/model/$id' style='color:#fff;' class='fs-5'>$title</a>" +
            who?.let { " <a href='/creator/$it' class='badge community-badge ms-2'>$it</a>" }.orEmpty() + size?.let { " <span class='badge bg-secondary text-white ms-2'>$it</span>" }.orEmpty() +
            " <a href='https://easyaivoice.com/run?url=x' target='_blank' class='btn'>${icon}Run</a></td>" +
            "<td class='model-row-actions'><button class='copy-btn btn' data-clipboard-text='$url' title='Click to copy URL'>$icon</button></td>" +
            "<td><a href='$url'>https://huggingface.co/SeoulStreamingStatio...</a>" +
            (if (dead) "<div class='small text-warning mt-1'>Original link returned 404.</div><div class='small text-info mt-1'>Auto-resolved: <a href='$url' class='text-info'>x</a></div>" else "") +
            "</td><td><div class=\"vote-container fs-5\"><a href=\"#\" class=\"favorite-toggle\" data-id=\"27356\">$icon</a><div class=\"vote-count\" id=\"fav-count-27356\">$votes</div></div></td></tr>"

    private fun answer(vararg rows: String, pages: Int = 1) = JSONObject().put("table", rows.joinToString("\n"))
        .put("pagination", (1..minOf(pages, 3)).joinToString("") { "<li><a onclick=\"event.preventDefault(); fetchData($it, 'genshin')\">$it</a></li>" } + "<li class=\"page-item last\"><a onclick=\"fetchData($pages, 'genshin')\"></a></li>")
        .toString()

    private fun read(vararg rows: String, phrase: String = "RVC") = VoiceModelsCatalog.parse(answer(*rows), phrase, 1).models
    private val zip = "https://huggingface.co/jarari/RVC-v2/resolve/main/vo_furina_kr.zip?download=true"

    // ---- 问 ----

    @Test fun theFormAsksForExactlyWhatWasTyped() {
        assertEquals("名字里都写着 RVC，等于没写：要最新的", "page=1&search=", VoiceModelsCatalog.form("RVC", 1))
        assertEquals("词里的记号不能变成别的参数", "page=3&search=hu%20tao%26page%3D9", VoiceModelsCatalog.form(" hu tao&page=9 ", 3))
        assertEquals(VoiceModelsCatalog.SEARCH, VoiceModelsCatalog.apiUrl("https://voice-models.com/fetch_data.php"))
        for (no in listOf("https://voice-models.com/", "http://voice-models.com/fetch_data.php", "https://voice-models.com.evil.example/fetch_data.php", "",
            "https://voice-models.com/model/", "https://voice-models.com/model/a/b", "https://voice-models.com/model/a?x=1", "https://voice-models.com/creator/a", "http://voice-models.com/model/a")) assertNull(no, VoiceModelsCatalog.apiUrl(no))
        assertEquals("音色自己的网页可以看，样音写在那里", "https://voice-models.com/model/a_B-1", VoiceModelsCatalog.apiUrl("https://voice-models.com/model/a_B-1"))
        assertNull("它自己不放文件，也就不从它那下", ModelHubNetwork.fileAddress(CommunitySource.VOICE_MODELS, "https://voice-models.com/a.zip"))
    }

    // ---- 读 ----

    @Test fun aRowBecomesACard() {
        val card = read(row("1mvIfVWQWFm", "<span style='background-color: #063AA4;'>Genshin</span> Impact Furina / Focalors KR RVC v2 300 Epoch", zip, "SnazzyArtist22", "139.21 MB", "19")).single()
        assertEquals("Genshin Impact Furina / Focalors KR RVC v2 300 Epoch", card.name)
        assertEquals("VOICE_MODELS:voice-models/1mvIfVWQWFm", card.key)
        assertEquals("https://voice-models.com/model/1mvIfVWQWFm", card.modelUrl)
        assertEquals(listOf("SnazzyArtist22", 19L, null, null, null), listOf(card.author, card.likes, card.downloads, card.license, card.updatedAtSec))
        assertEquals(139.21 * 1_048_576, card.bytes!!.toDouble(), 1.0)
        assertEquals(VoiceLink.Hosted("jarari", "RVC-v2", "vo_furina_kr.zip"), card.link)
        assertEquals(setOf(FileKind.ZIP), card.inside)
        assertTrue(card.usable && !card.dead && !card.outside)
        assertEquals("139.2 MB · 文件在 HuggingFace 的 jarari/RVC-v2", CommunityCardText.intro(card))
        assertEquals("芙宁娜 · ${card.name}", VoiceTitles(card).ofRepo().text)
    }

    @Test fun whatIsNotWrittenStaysEmpty() {
        val card = read(row("9uw", "Girl Model", "https://huggingface.co/Ktrezzy/girl/tree/main", who = "Community")).single()
        assertEquals("Community 不是人名，图标里的字也不是大小", listOf(null, null, null, null), listOf(card.author, card.likes, card.bytes, card.inside))
        assertEquals("没写是谁传的", card.by)
        assertTrue(card.usable)
        assertFalse("没有数字就不写", CommunityCardText.tags(card).any { "收藏" in it.text || "下载" in it.text })
    }

    @Test fun oddTitlesAreReadAsText() {
        fun title(html: String, phrase: String = "RVC") = read(row("a", html, zip), phrase = phrase).single().name
        assertEquals("Girlfriend (Friday Night Funkin'/FNF & Tom's) \"x\"", title("Girlfriend (Friday Night Funkin&#039;/FNF &amp; Tom&#x27;s) &quot;x&quot;"))
        assertEquals("只还原一遍", "&lt;b&gt; <script>alert(1)</script>", title("&amp;lt;b&amp;gt; &lt;script&gt;alert(1)&lt;/script&gt;"))
        assertEquals("涂在词中间的颜色不会把词拆开", "HuTaoJP", title("Hu<span style='x'>Tao</span>JP", "tao"))
        assertEquals("把整行字倒过来的记号去掉", "abc def", title("abc&#8238; \n\t def&#0;").removeSuffix("&#0;"))
        assertEquals("不认得的写法原样留着", "&nosuch; 푸리나 😀 &#99999999;", title("&nosuch; 푸리나 &#128512; &#99999999;"))
        assertEquals(200, title("长".repeat(5_000)).length)
        assertEquals("没有收尾的标签", "Alice", title("Alice<span"))
    }

    @Test fun oneBrokenRowDoesNotSpoilTheOthers() {
        val good = row("ok1", "Alice", zip)
        val got = VoiceModelsCatalog.parse(
            answer(
                "<tr><td>广告</td></tr>", "<tr><td><a href='/model/../../etc'>坏编号</a></td></tr>", row("e1", "", zip), row("e2", "没有链接", ""), row("e3", "骗人的", "javascript:alert(1)"),
                "<tr><td><a href='/model/cut' class='fs-5'>断在半", good, row("ok1", "Alice 又来一遍", zip), "<tr><td><a href='/model/end'>没说完",
            ), "RVC", 1,
        )
        assertEquals(listOf("Alice"), got.models.map { it.name })
        assertFalse(got.failed)
        val unclosed = VoiceModelsCatalog.parse(JSONObject().put("table", good + "<tr><td><svg><path d='" + "9".repeat(50_000)).toString(), "RVC", 1)
        assertEquals("图标没有收尾，前面的照样读", 1, unclosed.models.size)
    }

    @Test fun nothingFoundIsNotTheSameAsNotUnderstood() {
        val none = VoiceModelsCatalog.parse(answer("<tr><td colspan=\"4\" class=\"text-center\">No models found for \"原神\"</td></tr>"), "原神", 1)
        assertTrue("没有就是没有", none.models.isEmpty() && !none.failed && none.last == true)
        assertFalse(CommunityPage().plus(none).more)
        for (page in listOf("", "<html>Just a moment...</html>", "[]", "{}", """{"table":null}""", """{"table":7,"pagination":[]}""", """{"table":""}""", """{"error":"x"}""", answer("<tr><td>改版了</td></tr>"))) {
            val got = VoiceModelsCatalog.parse(page, "RVC", 1)
            assertTrue(page, got.failed)
            assertTrue("说的是对方，不是你的网", "对方" in PlainWords.reason(got.issues.first()))
        }
    }

    /** 问过了头，它把最后一页再给一遍，不能一直翻下去。 */
    @Test fun itStopsAtTheLastPageItNames() {
        fun last(page: Int) = VoiceModelsCatalog.parse(answer(row("a$page", "Alice", zip), pages = 9), "RVC", page).last
        assertEquals(listOf(false, false, true, true), listOf(1, 8, 9, 10).map(::last))
        assertEquals("没写有几页的就这一页", true, VoiceModelsCatalog.parse(JSONObject().put("table", row("a", "Alice", zip)).toString(), "RVC", 1).last)
    }

    @Test fun halfAWordIsNotAMatch() {
        val rows = arrayOf(row("1", "Female PMC", zip), row("2", "Male Singer Pop", zip), row("3", "Alice (male)", zip), row("4", "RusMale", zip))
        val got = VoiceModelsCatalog.parse(answer(*rows, pages = 2), "male", 1)
        assertEquals(listOf("Male Singer Pop", "Alice (male)", "RusMale"), got.models.map { it.name })
        val only = VoiceModelsCatalog.parse(answer(rows[0], pages = 2), "male", 1)
        assertTrue("这一页全不是，还能往后翻", !only.failed && CommunityPage().plus(only).more)
        assertEquals("看不出为什么找来的，照样留着", 1, read(row("5", "푸리나", zip), phrase = "furina").size)
    }

    // ---- 链接 ----

    @Test fun oneFileHasOneAddressHoweverItIsWritten() {
        val wanted = VoiceLink.Hosted("jarari", "RVC-v2", "vo_furina_kr.zip")
        val base = "https://huggingface.co/jarari/RVC-v2"
        for (raw in listOf(
            "$base/resolve/main/vo_furina_kr.zip", "$base/resolve/main/vo_furina_kr.zip?download=true", "$base/resolve/main/vo_furina_kr.zip%3Fdownload%3Dtrue?download=true",
            "$base/resolve/main/vo_furina_kr.zip?download=true?download=true", "$base/blob/main/vo_furina_kr.zip", "$base/raw/main/vo_furina_kr.zip#x", " $base/blob/main/vo_furina_kr.zip ",
            "http://www.huggingface.co/jarari/RVC-v2/blob/main/vo_furina_kr.zip", "https://hf-mirror.com/jarari/RVC-v2/resolve/main/vo_furina_kr.zip", "HTTPS://HuggingFace.co/jarari//RVC-v2/resolve/main/vo_furina_kr.zip",
        )) assertEquals(raw, wanted, VoiceLink.read(raw))
        assertEquals("$base/resolve/main/vo_furina_kr.zip", wanted.url)
        assertEquals("仓库名不分大小写，文件名分", VoiceLink.Hosted("JARARI", "rvc-V2", "vo_furina_kr.zip").same, wanted.same)
        assertFalse(VoiceLink.Hosted("jarari", "RVC-v2", "VO_furina_kr.zip").same == wanted.same)
    }

    /** T-172 P1-B：指明了 main 以外的版本，就是另一份文件。鲸变只会照 main 查，所以不接，原来的地址一个字不改。 */
    @Test fun aLinkToAnotherRevisionIsNeverTurnedIntoMain() {
        val base = "https://huggingface.co/jarari/RVC-v2"
        val main = listOf("/resolve/main/vo_furina_kr.zip", "/tree/main/KR", "").map { VoiceLink.read(base + it)!!.same }
        val commit = "0123456789abcdef0123456789abcdef01234567"
        val known = HashSet<String>()
        for (revision in listOf("v1.0", "dev", "Main", "main2", commit, commit.take(7), "refs%2Fpr%2F1")) for (kind in listOf("resolve", "blob", "raw", "tree")) {
            for (tail in listOf("/vo_furina_kr.zip", "/vo_furina_kr.zip?download=true", "/KR/vo%20furina.zip", "", "/")) {
                val raw = "$base/$kind/$revision$tail"
                val link = VoiceLink.read(raw)!!
                assertEquals(VoiceLink.Outside(raw, "huggingface.co"), link)
                assertEquals("存下来再读，还是它", link, VoiceLink.read(link.url))
                assertTrue("和 main、和别的版本都不算同一个：$raw", known.add(link.same) && link.same !in main)
            }
        }
        for (page in listOf("commit/$commit", "commits/v1.0", "blame/v1.0/a.pth")) assertEquals(VoiceLink.Outside("$base/$page", "huggingface.co"), VoiceLink.read("$base/$page"))
        assertEquals("镜像上的也一样", VoiceLink.Outside("https://hf-mirror.com/a/b/resolve/v1.0/x.zip", "hf-mirror.com"), VoiceLink.read("http://www.hf-mirror.com/a/b/resolve/v1.0/x.zip"))
        assertEquals("main 的提交记录，说的还是这个仓库", VoiceLink.Hosted("jarari", "RVC-v2"), VoiceLink.read("$base/commits/main"))
    }

    /** T-176 P1-B：版本名里可以有斜杠，写进网址就是 %2F。`main%2Farchive` 是一个标签，不是 main 里的 archive 文件夹。 */
    @Test fun aSlashInsideTheRevisionIsNotAFolder() {
        val base = "https://huggingface.co/unit/voices"
        val known = HashSet<String>()
        for (kind in listOf("resolve", "blob", "raw", "tree")) {
            val plain = VoiceLink.read("$base/$kind/main/archive/Alice.zip")
            assertEquals("真在 main 里的照常认", VoiceLink.Hosted("unit", "voices", "archive/Alice.zip", folder = kind == "tree"), plain)
            for (slash in listOf("%2F", "%2f", "%252F", "%252f", "%25252F")) for (tail in listOf("/Alice.zip", "/Alice.zip?download=true", "/Alice.zip%3Fdownload%3Dtrue?download=true", "/", "")) {
                val raw = "$base/$kind/main${slash}archive$tail"
                val link = VoiceLink.read(raw)!!
                assertEquals("地址一个字不改", VoiceLink.Outside(raw, "huggingface.co"), link)
                assertEquals("存下来再读，还是它", link, VoiceLink.read(link.url))
                assertTrue("和谁都不算同一个：$raw", known.add(link.same) && link.same != plain!!.same)
            }
        }
    }

    /** 该是版本、页面、仓库名的地方写得说不准，就不猜成 main。 */
    @Test fun whatCannotBeReadForSureIsLeftAlone() {
        val base = "https://huggingface.co/unit/voices"
        for (raw in listOf(
            "$base/resolve%2Fv1.0%2FAlice.zip", "$base/resolve%2Fmain%2FAlice.zip", "$base/%72esolve/v1.0/Alice.zip", "$base/resolve/%6Dain/Alice.zip", "$base/resolve/main%2F/Alice.zip",
            "$base/commits/main%2Farchive", "$base/blame/main%2Farchive/Alice.pth", "$base/../other/resolve/main/Alice.zip", "https://huggingface.co/unit%2Fvoices/resolve/main/Alice.zip",
        )) assertEquals(VoiceLink.Outside(raw, "huggingface.co"), VoiceLink.read(raw))
        for (raw in listOf(base, "$base/", "$base/tree", "$base/tree/main", "$base/tree/main/", "$base/discussions/3")) assertEquals("没提版本的，还是这个仓库：$raw", VoiceLink.Hosted("unit", "voices"), VoiceLink.read(raw))
    }

    @Test fun theFilePartIsStillReadHoweverItIsWritten() {
        val base = "https://huggingface.co/unit/voices/resolve/main"
        val wanted = VoiceLink.Hosted("unit", "voices", "archive/Alice (v2).zip")
        for (tail in listOf(
            "archive/Alice (v2).zip", "archive/Alice%20%28v2%29.zip", "archive/Alice%2520%2528v2%2529.zip", "archive%2FAlice%20(v2).zip", "archive%252FAlice%2520(v2).zip", "archive//Alice%20(v2).zip", "archive%2F%2FAlice%20(v2).zip",
            "archive/Alice%20(v2).zip?download=true?download=true", "archive/Alice%20(v2).zip%3Fdownload%3Dtrue?download=true", "archive/Alice%2520(v2).zip%253Fdownload%253Dtrue?download=true",
        )) assertEquals(tail, wanted, VoiceLink.read("$base/$tail"))
        assertEquals("往上跳的照样不认", VoiceLink.Outside("$base/%252e%252e/v1.0/Alice.zip", "huggingface.co"), VoiceLink.read("$base/%252e%252e/v1.0/Alice.zip"))
    }

    @Test fun aRowThatNamesAnotherRevisionOpensItsPage() {
        val url = "https://huggingface.co/jarari/RVC-v2/resolve/v1.0/vo_furina_kr.zip"
        val card = read(row("7", "Furina v1.0", url, size = "139.21 MB")).single()
        assertEquals(VoiceLink.Outside(url, "huggingface.co"), card.link)
        assertTrue(card.outside && card.filesOn == CommunitySource.VOICE_MODELS)
        assertNull("写不出 main 上的下载地址", ModelHubNetwork.fileUrl(card, "vo_furina_kr.zip"))
        assertEquals("https://voice-models.com/model/7", RepoLinks.pageOf(card, "hf-mirror.com"))
        assertEquals("139.2 MB · 文件在 huggingface.co，要到浏览器里去下", CommunityCardText.intro(card))
    }

    @Test fun namesWithSpacesAndBracketsSurviveTheTrip() {
        val path = "Final Fantasy/Aerith Gainsborough (Final Fantasy 7 + Remake) [v2] 爱丽丝's.zip"
        val link = VoiceLink.Hosted("Sergeantzero", "Final_Fantasy_Series", path)
        assertEquals(link, VoiceLink.read(link.url))
        assertEquals("没包好的空格", link, VoiceLink.read("https://huggingface.co/Sergeantzero/Final_Fantasy_Series/blob/main/$path"))
        assertEquals("包了两层的", link, VoiceLink.read(link.url.replace("%", "%25")))
        assertEquals("Final Fantasy", link.directory)
        assertTrue("真去下的时候，地址过得了检查", ModelHubNetwork.fileAddress(CommunitySource.HUGGINGFACE, link.url) != null)
    }

    @Test fun aLinkCanPointAtARepoOrAFolder() {
        for (raw in listOf("https://huggingface.co/Ktrezzy/girl", "https://huggingface.co/Ktrezzy/girl/", "https://huggingface.co/Ktrezzy/girl/tree/main", "https://huggingface.co/Ktrezzy/girl/blob/main/")) {
            val link = VoiceLink.read(raw) as VoiceLink.Hosted
            assertEquals(raw, listOf("Ktrezzy/girl", "", null, true), listOf("${link.owner}/${link.repo}", link.directory, link.file, link.folder))
        }
        val folder = VoiceLink.read("https://huggingface.co/Chynya/RVC_Models/tree/main/Armored_Core_6") as VoiceLink.Hosted
        assertEquals(listOf("Armored_Core_6", null, folder), listOf(folder.directory, folder.file, VoiceLink.read(folder.url)))
    }

    @Test fun otherPlacesAreNamedAndLiesAreRefused() {
        fun host(raw: String) = (VoiceLink.read(raw) as? VoiceLink.Outside)?.host
        assertEquals("drive.google.com", host("https://drive.google.com/file/d/1abc/view?usp=sharing"))
        assertEquals("mega.nz", host("https://www.mega.nz/file/abc#key"))
        assertEquals("数据集不是音色仓库", "huggingface.co", host("https://huggingface.co/datasets/a/b/resolve/main/x.zip"))
        assertEquals("往上跳的路径不当成文件", "huggingface.co", host("https://huggingface.co/a/b/resolve/main/%2e%2e/%2e%2e/x.zip"))
        for (no in listOf(
            "", "  ", "javascript:alert(1)", "data:text/html,x", "file:///sdcard/x.zip", "ftp://a.example/x.zip", "https://", "https:///x", "//huggingface.co/a/b", "huggingface.co/a/b",
            "https://huggingface.co@evil.example/a/b", "https://huggingface.co:8443/a/b", "https://127.0.0.1/x.zip", "https://localhost/x", "https://a.example/" + "x".repeat(3_000),
        )) assertNull(no.take(60), VoiceLink.read(no))
        assertEquals("长得像的不是那一家", "huggingface.co.evil.example", host("https://huggingface.co.evil.example/a/b/resolve/main/x.zip"))
    }

    // ---- 问得多勤 ----

    /** 一家假的网站：钟只在等的时候走。 */
    private inner class Site(var reply: suspend (Int) -> String = { answer(row("a$it", "Alice", zip), pages = 99) }) {
        var clock = 1_800_000_000_000L
        val forms = ArrayList<String>()
        val waits = ArrayList<Long>()
        val desk = VoiceModelsDesk(now = { clock }, pause = { waits += it; clock += it }) { form -> forms += form; reply(forms.size) }

        fun refuse(code: Int, waitMs: Long? = null): Nothing = throw HttpRefused(code, waitMs, "VoiceModels请求失败（HTTP $code）")
        fun fails(phrase: String = "x", page: Int = 1): String = runBlocking { runCatching { desk.search(phrase, page) }.exceptionOrNull()!!.message!! }
    }

    @Test fun oneQuestionAtATimeWithABreakInBetween() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var open = 0
        var most = 0
        val site = Site()
        site.reply = { n -> open++; most = maxOf(most, open); if (n == 1) gate.await() else delay(1); open--; answer(row("a$n", "Alice", zip)) }
        val all = listOf("hutao", "genshin", "girl").map { async { site.desk.search(it, 1) } }
        delay(20)
        assertEquals("前一句没答完，不问下一句", 1, site.forms.size)
        gate.complete(Unit)
        all.forEach { it.await() }
        assertEquals(1, most)
        assertEquals(listOf(VoiceModelsDesk.GAP_MS, VoiceModelsDesk.GAP_MS), site.waits)
    }

    @Test fun aPageAskedBeforeIsNotAskedAgain() = runBlocking {
        val site = Site()
        val first = site.desk.search("HuTao", 1)
        assertEquals(first, site.desk.search("hutao ", 1))
        assertEquals("换排序、切来切去都不再打扰它", 1, site.forms.size)
        site.desk.search("hutao", 2)
        assertEquals(2, site.forms.size)
        site.clock += PlazaHeld.FRESH_MS
        site.desk.search("hutao", 1)
        assertEquals("十分钟后算旧的", 3, site.forms.size)
        site.reply = { "<html>" }
        assertTrue(site.desk.search("kazuha", 1).failed)
        site.desk.search("kazuha", 1)
        assertEquals("没读懂的不记着", 5, site.forms.size)
    }

    @Test fun whenToldToSlowDownItWaitsLongerEachTime() = runBlocking {
        val site = Site()
        site.reply = { n -> if (n <= 2) site.refuse(429) else answer(row("a", "Alice", zip)) }
        assertEquals("等两回以后答上来了", 1, site.desk.search("x", 1).models.size)
        assertEquals(listOf(1_500L, 3_000L), site.waits)
        assertEquals("它说要等几秒，就按它说的", 5_000L, Site().let { other -> other.reply = { n -> if (n == 1) other.refuse(503, 5_000) else answer(row("a", "Alice", zip)) }; other.desk.search("x", 1); other.waits.single() })
    }

    @Test fun ifItKeepsRefusingItIsLeftAlone() {
        val site = Site()
        site.reply = { site.refuse(if (it % 2 == 0) 403 else 429) }
        assertEquals(VoiceModelsDesk.TOO_OFTEN, site.fails())
        assertEquals(1 + VoiceModelsDesk.RETRIES, site.forms.size)
        assertEquals("歇着的时候一句都不问", VoiceModelsDesk.TOO_OFTEN, site.fails("别的词"))
        assertEquals(3, site.forms.size)
        assertEquals("这句话能直接给人看", VoiceModelsDesk.TOO_OFTEN, PlainWords.reason(VoiceModelsDesk.TOO_OFTEN))
        site.clock += VoiceModelsDesk.FIRST_REST_MS
        site.fails()
        assertEquals("歇完了再试", 6, site.forms.size)
        site.clock += VoiceModelsDesk.FIRST_REST_MS
        site.fails()
        assertEquals("第二回歇得更久", 6, site.forms.size)
        site.clock += VoiceModelsDesk.FIRST_REST_MS
        site.reply = { answer(row("a", "Alice", zip)) }
        assertEquals(1, runBlocking { site.desk.search("x", 1) }.models.size)
        val far = Site().also { other -> other.reply = { other.refuse(429, 3_600_000) } }
        far.fails()
        assertEquals("要等一个钟头的，不让人在那干等", listOf(1, 0), listOf(far.forms.size, far.waits.size))
        far.clock += VoiceModelsDesk.LONGEST_REST_MS
        far.fails()
        assertEquals(2, far.forms.size)
    }

    /** 看一个音色的网页和搜索排同一个队：隔一会儿、不重试，它说太勤了就一起歇着。 */
    @Test fun lookingAtOneVoiceFollowsTheSameManners() = runBlocking {
        val visits = ArrayList<String>()
        var clock = 1_800_000_000_000L
        val waits = ArrayList<Long>()
        var refuse = false
        var searches = 0
        val desk = VoiceModelsDesk(
            now = { clock }, pause = { waits += it; clock += it },
            visit = { id -> visits += id; if (refuse) throw HttpRefused(429, null, "VoiceModels请求失败（HTTP 429）") else "网页 $id" },
        ) { searches++; answer(row("a", "Alice", zip)) }
        desk.search("x", 1)
        assertEquals("网页 a", desk.page("a"))
        assertEquals("和上一句隔开", listOf(VoiceModelsDesk.GAP_MS), waits)
        refuse = true
        clock += VoiceModelsDesk.GAP_MS
        assertEquals(VoiceModelsDesk.TOO_OFTEN, runCatching { desk.page("b") }.exceptionOrNull()?.message)
        assertEquals("不自己重来", listOf("a", "b"), visits)
        assertEquals(VoiceModelsDesk.TOO_OFTEN, runCatching { desk.search("y", 1) }.exceptionOrNull()?.message)
        assertEquals("搜索也跟着歇", 1, searches)
    }

    @Test fun aLostConnectionIsToldOnceAndRetriedSoon() {
        val site = Site()
        site.reply = { throw UnknownHostException("Unable to resolve host \"voice-models.com\"") }
        val why = site.fails("hutao")
        assertEquals("另一句不用再等一遍", why, site.fails("genshin"))
        assertEquals(1, site.forms.size)
        assertEquals("连不上下载地址，请检查网络后再试", PlainWords.reason(why))
        site.clock += VoiceModelsDesk.OFFLINE_REST_MS
        site.reply = { answer(row("a", "Alice", zip)) }
        assertEquals(1, runBlocking { site.desk.search("hutao", 1) }.models.size)
        val broken = Site().also { other -> other.reply = { other.refuse(500) } }
        assertTrue(runCatching { runBlocking { broken.desk.search("x", 1) } }.exceptionOrNull() is IOException)
        broken.fails()
        assertEquals("它自己坏了不算嫌我们烦，再点就再问", 2, broken.forms.size)
    }

    @Test fun leavingInTheMiddleDoesNotBlockTheNextQuestion() = runBlocking {
        val site = Site()
        site.reply = { n -> if (n == 1) delay(60_000); answer(row("a$n", "Alice", zip)) }
        val gone = async { site.desk.search("hutao", 1) }
        delay(20)
        gone.cancel()
        assertEquals("不等走掉的那一句", 1, site.desk.search("genshin", 1).models.size)
    }
}
