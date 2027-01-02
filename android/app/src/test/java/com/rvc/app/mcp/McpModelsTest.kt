/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.CommunityAsk
import com.rvc.app.CommunityFit
import com.rvc.app.CommunitySource
import com.rvc.app.ImportTally
import com.rvc.app.ModelHubNetwork
import com.rvc.app.ModelScopeCatalog
import com.rvc.app.PreviewSession
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** T-237：搜音色、装音色、看进度。网上那一头是假的，认文件、配索引、拦不能装的都是真的。 */
class McpModelsTest {
    /** 两家网站。记下谁来问过什么。 */
    private class Shop : ModelPlaza {
        val asked = CopyOnWriteArrayList<String>()
        val cards = ArrayList<ModelScopeCatalog.ModelCard>()
        var paths = listOf("v/yujie.pth", "v/yujie.index", "loli.pth", "G_2333333.pth", "pack.zip", "readme.index")
        var down: String? = null

        /** 写了就是仓库太大、[paths] 列不全：单独看某个文件夹，才看得见里面的全部。 */
        var folders = emptyMap<String, List<String>>()
        var onFiles: () -> Unit = {}

        override suspend fun search(ask: CommunityAsk, sort: ModelScopeCatalog.SortBy): ModelScopeCatalog.SearchResult {
            asked += "search ${ask.lane.source}"
            down?.let { throw IOException(it) }
            val found = cards.filter { it.source == ask.lane.source }
            return ModelScopeCatalog.SearchResult(found, emptyList(), received = found.size, last = true)
        }

        override suspend fun find(source: CommunitySource, owner: String, name: String): ModelScopeCatalog.ModelCard? {
            asked += "find $source $owner/$name"
            return cards.firstOrNull { it.source == source && it.repoId == "$owner/$name" }
        }

        override suspend fun files(card: ModelScopeCatalog.ModelCard, folder: String): ModelHubNetwork.ModelScopeFilesResult {
            asked += "files ${card.repoId} $folder".trim()
            onFiles()
            down?.let { throw IOException(it) }
            val inside = folders[folder]
            return ModelHubNetwork.ModelScopeFilesResult((inside ?: paths).map { file(card, it) }, emptyList(), emptyList(), truncated = folders.isNotEmpty() && inside == null)
        }

        private fun file(card: ModelScopeCatalog.ModelCard, path: String): ModelHubNetwork.ModelScopeFile {
            val sha = "a".repeat(64)
            val kind = checkNotNull(ModelScopeCatalog.FileKind.of(path))
            return ModelHubNetwork.ModelScopeFile(ModelScopeCatalog.ModelFile(path, path.substringAfterLast('/'), 57_000_000L, sha, kind, checkNotNull(ModelHubNetwork.fileUrl(card, path)), card.source), sha)
        }
    }

    private val shop = Shop()
    private var desk = FakeDesk(plaza = shop)
    private val phone = desk.phone
    private var grant = McpGrant(open = true, epoch = "e1", scopes = McpScope.entries.toSet())

    private fun card(name: String, source: CommunitySource = CommunitySource.MODELSCOPE, needsAccount: Boolean = false) =
        ModelScopeCatalog.ModelCard("u/$name", name, "u", "u", 12, 3, null, emptyList(), "mit", "https://modelscope.cn/models/u/$name", source = source, needsAccount = needsAccount)

    @Before fun fresh() {
        PreviewSession.resetForTest()
        shop.cards += listOf(card("one"), card("two", CommunitySource.HUGGINGFACE))
    }

    @After fun tidy() {
        desk.room.ops.drop("单测完了")
        PreviewSession.resetForTest()
    }

    private fun call(name: String, args: String = "{}"): Map<*, *> {
        val tool = checkNotNull(McpTools.named(name))
        val done = tool.run(McpCall(desk, McpArgs(McpJson.read(args) as Map<*, *>), grant) { grant })
        val data = McpJson.read(McpJson.write(done.data)) as Map<*, *>
        assertEquals("回答和自己写的表对不上", emptyList<String>(), SchemaCheck.wrong(tool.card(grant.scopes)["outputSchema"] as Map<*, *>, data))
        return data
    }

    private fun refused(name: String, args: String = "{}"): McpNo = assertThrows(args, McpNo::class.java) { call(name, args) }
    private fun Any?.rows() = (this as List<*>).map { it as Map<*, *> }
    private fun Map<*, *>.files() = this["files"].rows().associateBy { it["path"] as String }
    private fun install(path: String = "v/yujie.pth", more: String = "", repo: String = "u/one", hub: String = "modelscope") =
        call("wv_model_install", """{"source":"community","hub":"$hub","repo":"$repo","path":"$path","licenseAccepted":true$more}""")

    /** 装到最后，或者等了五秒。 */
    private fun ended(op: Map<*, *>): OpLook = checkNotNull(desk.room.ops.find(op["opId"] as String)).await(5_000)

    /** 手机那头装到一半停住，等人说停。返回这一次的编号。 */
    private fun stuck(): String {
        desk = FakeDesk(phone, patienceMs = 50, plaza = shop)
        phone.fits = { cancel, step ->
            step(OpPhase.DOWNLOADING, "正在下载 yujie.pth", 40)
            while (!cancel.get()) Thread.sleep(2)
            throw McpNo(McpNo.CANNOT, "导入已取消")
        }
        val id = install()["opId"] as String
        until("开始下载") { desk.room.ops.live.value?.phase == OpPhase.DOWNLOADING }
        return id
    }

    private fun until(what: String, ready: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!ready() && System.nanoTime() < end) Thread.sleep(2)
        assertTrue(what, ready())
    }

    private fun upload(name: String = "御姐.pth"): McpUpload = desk.room.inbox.take(name, null) { it.write(byteArrayOf(0x50, 0x4B, 3, 4) + ByteArray(100)) }

    @Test fun aSearchShowsWhatCanBeInstalled() {
        val got = call("wv_model_search", """{"query":"御姐"}""")
        assertEquals(setOf("modelscope" to "u/one", "huggingface" to "u/two"), got["repos"].rows().map { it["hub"] to it["repo"] }.toSet())
        assertTrue("许可要摆出来", "mit" in got["repos"].rows().first()["license"] as String)
        val files = got["repos"].rows().first().files()
        assertEquals("索引不单独算一个音色", setOf("v/yujie.pth", "loli.pth", "G_2333333.pth", "pack.zip"), files.keys)
        assertEquals(listOf(true, "v/yujie.index", 57_000_000L, "pth", true), listOf("hasIndex", "index", "bytes", "kind", "installable").map { files.getValue("v/yujie.pth")[it] })
        assertEquals("训练存档列得出来，但说清楚装不了", false to CommunityFit.Doubt.CHECKPOINT.note, files.getValue("G_2333333.pth").let { it["installable"] to (it["notes"] as List<*>).first() })
        assertEquals("zip", files.getValue("pack.zip")["kind"])
        assertEquals("只问这两家", setOf("search MODELSCOPE", "search HUGGINGFACE"), shop.asked.filter { it.startsWith("search") }.toSet())
    }

    @Test fun aSearchCanBeNarrowed() {
        shop.cards += listOf(card("three"), card("four"))
        val few = call("wv_model_search", """{"query":"御姐","hub":"modelscope","limit":1}""")
        assertEquals(1 to 2, few["repos"].rows().size to few["others"].rows().size)
        assertEquals("没点名的那几个，文件不去问", 1, shop.asked.count { it.startsWith("files") })
        assertFalse("search HUGGINGFACE" in shop.asked)
        val named = call("wv_model_search", """{"query":"御姐","fileContains":"LOLI"}""")
        assertTrue(named["repos"].rows().all { it.files().keys == setOf("loli.pth") })
        assertEquals("一个都对不上的仓库不摆", emptyList<Any>(), call("wv_model_search", """{"query":"御姐","fileContains":"没有这种"}""")["repos"])
    }

    @Test fun oneRepositoryCanBeOpened() {
        val one = call("wv_model_search", """{"hub":"huggingface","repo":"u/two"}""")["repos"].rows().single()
        assertEquals("u/two", one["repo"])
        assertTrue("v/yujie.pth" in one.files())
        assertEquals(McpNo.MISSING, refused("wv_model_search", """{"hub":"huggingface","repo":"u/one"}""").code)
        shop.cards += card("gated", CommunitySource.HUGGINGFACE, needsAccount = true)
        assertEquals(CommunityFit.NEEDS_ACCOUNT, call("wv_model_search", """{"hub":"huggingface","repo":"u/gated"}""")["repos"].rows().single()["problem"])
    }

    /** 外面给的只能是关键词、「作者/仓库名」和仓库里的路径；像网址、像内网地址的，一次都不发出去。 */
    @Test fun addressesNeverLeaveThePhone() {
        val odd = listOf(
            "http://192.168.1.1/a", "https://evil.example/u/one", "//evil.example/one", "127.0.0.1:8080/a", "[::1]/a", "user@10.0.0.1/a", "u/one/../../x", "../one", "u/..", "u/one?x=1", "u/one#x", "u/%2e%2e", "u\\one",
            "u/", "/one", "one", "u/o ne", "u/o\nne", "file:///data/x", "",
        )
        for (repo in odd) {
            assertEquals(repo, McpNo.ARGUMENT, refused("wv_model_search", """{"hub":"modelscope","repo":${McpJson.write(repo)}}""").code)
            assertEquals(repo, McpNo.ARGUMENT, refused("wv_model_install", """{"source":"community","hub":"modelscope","repo":${McpJson.write(repo)},"path":"a.pth","licenseAccepted":true}""").code)
        }
        for (path in listOf("https://evil.example/a.pth", "../a.pth", "/data/a.pth", "a/../../b.pth", "a\\b.pth", " ")) {
            assertEquals(path, McpNo.ARGUMENT, refused("wv_model_install", """{"source":"community","hub":"modelscope","repo":"u/one","path":${McpJson.write(path)},"licenseAccepted":true}""").code)
        }
        assertEquals(McpNo.ARGUMENT, refused("wv_model_search", """{"query":"http://192.168.1.1/"}""").code)
        assertEquals(McpNo.ARGUMENT, refused("wv_model_search", """{"hub":"github","query":"御姐"}""").code)
        assertEquals("没有网址这个参数", McpNo.ARGUMENT, refused("wv_model_install", """{"source":"community","url":"https://huggingface.co/a.pth","licenseAccepted":true}""").code)
        assertEquals(emptyList<String>(), shop.asked)
        assertEquals("认得正常的名字", "someone_1" to "RVC-全音域.v2", McpModels.repo("someone_1/RVC-全音域.v2"))
    }

    @Test fun noNetworkIsSaidInWords() {
        shop.down = "java.net.SocketTimeoutException: https://huggingface.co/api?x=1 timed out"
        val no = refused("wv_model_search", """{"query":"御姐"}""")
        assertEquals(McpNo.BROKE, no.code)
        assertFalse("网址和程序里的原话不往外说：${no.say}", "http" in no.say || "Exception" in no.say)
        val one = call("wv_model_search", """{"hub":"modelscope","repo":"u/one"}""")["repos"].rows().single()
        assertNotNull("列不出来就说列不出来", one["problem"])
    }

    @Test fun anInstallUsesWhatTheSiteJustSaid() {
        val op = install()
        assertEquals("done", op["state"])
        assertEquals(listOf(mapOf("roleId" to "new", "name" to "新来的")), op["roles"])
        val order = (phone.asked.single() as PhoneImport.Community).order
        assertEquals("v/yujie.pth" to "v/yujie.index", order.main.metadata.path to order.index?.metadata?.path)
        assertTrue("地址是自己拼的", order.main.metadata.downloadUrl.startsWith("https://modelscope.cn/"))
        install(more = ""","withIndex":false""")
        assertNull((phone.asked.last() as PhoneImport.Community).order.index)
        install(path = "loli.pth", more = ""","index":"readme.index"""")
        assertEquals("readme.index", (phone.asked.last() as PhoneImport.Community).order.index?.metadata?.path)
        assertEquals("装好不自动换过去", "a", phone.now().voice?.id)
    }

    /** 仓库太大列不全的时候，模型露了面、索引没露面，也要再看一眼那个文件夹：不能悄悄少装一个索引。 */
    @Test fun aListCutShortIsLookedAtAgain() {
        shop.paths = listOf("v/yujie.pth", "loli.pth")
        shop.folders = mapOf("v" to listOf("v/yujie.pth", "v/yujie.index"), "w" to listOf("w/suxi.pth"), "x" to listOf("x/other.index"))
        fun got() = (phone.asked.last() as PhoneImport.Community).order.let { it.main.metadata.path to it.index?.metadata?.path }
        install()
        assertEquals("自动配的", "v/yujie.pth" to "v/yujie.index", got())
        install(more = ""","index":"v/yujie.index"""")
        assertEquals("点名要的", "v/yujie.pth" to "v/yujie.index", got())
        install(more = ""","index":"x/other.index"""")
        assertEquals("索引放在别的文件夹里", "v/yujie.pth" to "x/other.index", got())
        install(path = "w/suxi.pth")
        assertEquals("模型自己都没露面的", "w/suxi.pth" to null, got())
        shop.asked.clear()
        install(more = ""","withIndex":false""")
        assertEquals("不要索引就不用多问一次", 1, shop.asked.count { it.startsWith("files") })
        val only = call("wv_model_search", """{"hub":"modelscope","repo":"u/one","folder":"v"}""")["repos"].rows().single().files()
        assertEquals("只看一个文件夹", mapOf("v/yujie.pth" to "v/yujie.index"), only.mapValues { it.value["index"] })
    }

    @Test fun whatCannotBeInstalledNeverReachesThePhone() {
        shop.cards += card("gated", needsAccount = true)
        for ((op, why) in listOf(
            install("没有的.pth") to "没有这个文件", install("readme.index") to "没有这个文件", install("G_2333333.pth") to CommunityFit.Doubt.CHECKPOINT.note,
            install(repo = "u/none") to "没有这个仓库", install(repo = "u/gated") to CommunityFit.NEEDS_ACCOUNT, install("loli.pth", ""","index":"no.index"""") to "没有这个 .index",
        )) {
            val look = ended(op)
            assertEquals(OpState.FAILED, look.state)
            assertTrue("${look.why} / $why", why in checkNotNull(look.why))
        }
        assertEquals(0, phone.asked.size)
    }

    /** 许可是用户的事：AI 没说用户同意了，一步都不走。 */
    @Test fun theLicenseComesFirst() {
        for (said in listOf("", ""","licenseAccepted":false""")) {
            assertEquals(McpNo.ARGUMENT, refused("wv_model_install", """{"source":"community","hub":"modelscope","repo":"u/one","path":"v/yujie.pth"$said}""").code)
        }
        assertEquals(emptyList<String>(), shop.asked)
        assertNull(desk.room.ops.latest())
    }

    @Test fun aPackFromTheComputerIsInstalledAndCleared() {
        val pack = upload()
        phone.fits = { _, _ -> throw McpNo(McpNo.CANNOT, "这不是 RVC 的模型") }
        val failed = call("wv_model_install", """{"source":"upload","uploadId":"${pack.id}","licenseAccepted":true}""")
        assertEquals("failed" to "这不是 RVC 的模型", failed["state"] to failed["problem"])
        assertTrue("没装上，包还在，可以再试", pack.file.isFile)
        phone.fits = { _, _ -> PhoneInstalled(listOf(PhoneInstalled.Role("r9", "御姐")), listOf("索引没用上：太大")) }
        val done = call("wv_model_install", """{"source":"upload","uploadId":"${pack.id}","licenseAccepted":true}""")
        assertEquals(listOf("done", listOf("索引没用上：太大")), listOf(done["state"], done["notes"]))
        assertEquals("御姐.pth", (phone.asked.last() as PhoneImport.Upload).name)
        assertFalse(pack.file.exists())
        assertEquals(McpNo.MISSING, refused("wv_model_install", """{"source":"upload","uploadId":"${pack.id}","licenseAccepted":true}""").code)
        assertEquals(McpNo.ARGUMENT, refused("wv_model_install", """{"source":"upload","uploadId":"x","repo":"u/one","licenseAccepted":true}""").code)
    }

    @Test fun progressCanBeAskedAndStopped() {
        val id = stuck()
        val op = call("wv_op_get", """{"opId":"$id"}""")
        assertEquals(listOf("running", "downloading", 0.4, "yujie.pth"), listOf("state", "phase", "progress", "name").map { op[it] })
        assertEquals("不写编号就是最近一次", id, call("wv_op_get")["opId"])
        val stopped = call("wv_op_get", """{"opId":"$id","cancel":true}""")
        assertEquals("cancelled" to "AI 取消了", stopped["state"] to stopped["problem"])
        assertEquals("再取消一次也不算错", stopped, call("wv_op_get", """{"opId":"$id","cancel":true}"""))
        assertEquals(McpNo.MISSING, refused("wv_op_get", """{"opId":"op_没有"}""").code)
    }

    /** 断开以前发出来、晚到的一句「取消」，动不了后来新开始的那个。 */
    @Test fun aLateCancelLeavesTheNextImportAlone() {
        val late = grant
        grant = grant.copy(epoch = "e2")
        val id = stuck()
        val no = assertThrows(McpNo::class.java) {
            checkNotNull(McpTools.named("wv_op_get")).run(McpCall(desk, McpArgs(McpJson.read("""{"cancel":true}""") as Map<*, *>), late) { grant })
        }
        assertEquals(McpNo.CLOSED, no.code)
        assertEquals(OpState.RUNNING to false, checkNotNull(desk.room.ops.find(id)).look.let { it.state to it.stopping })
    }

    /** 装着的时候，第二个导入、试变声、开始变声都说忙，并且说得出是谁占着。 */
    @Test fun everythingElseWaitsForTheImport() {
        val id = stuck()
        val clip = (call("wv_clip", """{"action":"upload","wavBase64":"${Base64.getEncoder().encodeToString(SoundKit.wav(SoundKit.hum(220.0, 1.0, 16_000), 16_000))}"}""")["clip"] as Map<*, *>)["clipId"]
        val pack = upload()
        for ((name, args) in listOf(
            "wv_model_install" to """{"source":"upload","uploadId":"${pack.id}","licenseAccepted":true}""", "wv_offline_convert" to """{"clipId":"$clip"}""", "wv_engine_control" to """{"running":true}""",
        )) {
            val no = refused(name, args)
            assertEquals(name, listOf(McpNo.BUSY, PhoneBusy.IMPORT, id), listOf(no.code, no.more["holder"], no.more["opId"]))
        }
        assertFalse(phone.live)
        call("wv_engine_control", """{"running":false}""")
        call(McpTools.STOP)
        val look = checkNotNull(desk.room.ops.find(id)).await(5_000)
        assertEquals(OpState.CANCELLED to "按了全部停下", look.state to look.why)
    }

    @Test fun aPhoneThatIsSpeakingIsLeftAlone() {
        PreviewSession.begin()
        assertEquals(PhoneBusy.LIVE, refused("wv_model_install", """{"source":"community","hub":"modelscope","repo":"u/one","path":"v/yujie.pth","licenseAccepted":true}""").more["holder"])
        PreviewSession.resetForTest()
        shop.onFiles = { PreviewSession.begin() }
        assertEquals("核对文件的时候用户开始说话了", OpState.FAILED, ended(install()).state)
        assertEquals(0, phone.asked.size)
    }

    @Test fun aPermissionTakenBackWhileCheckingCounts() {
        shop.onFiles = { grant = grant.copy(epoch = "e2") }
        assertEquals(OpState.FAILED, ended(install()).state)
        assertEquals(0, phone.asked.size)
        grant = grant.copy(scopes = McpScope.entries.toSet() - McpScope.MODELS)
        for ((name, args) in listOf("wv_model_search" to """{"query":"御姐"}""", "wv_model_install" to """{"source":"upload","uploadId":"x","licenseAccepted":true}""", "wv_op_get" to "{}")) {
            assertEquals(name, McpNo.DENIED, refused(name, args).code)
            assertFalse(checkNotNull(McpTools.named(name)).seenWith(grant.scopes))
        }
    }

    @Test fun theResultIsReadHonestly() {
        val none = assertThrows(McpNo::class.java) { McpModels.installed("导入失败：手机空间不够", ImportTally(failed = 1)) { null } }
        assertEquals(McpNo.CANNOT to "手机空间不够", none.code to none.say)
        val some = ImportTally(made = listOf(ImportTally.Made("r1", "索引没用上：太大"), ImportTally.Made("r2")), failed = 1, misses = listOf(ImportTally.Miss("b.pth", "这是训练存档")))
        val got = McpModels.installed("装好了 2 个", some) { id -> "御姐".takeIf { id == "r1" } }
        assertEquals("列表里还没有名字的，用编号", listOf(PhoneInstalled.Role("r1", "御姐"), PhoneInstalled.Role("r2", "r2")), got.roles)
        assertEquals(listOf("索引没用上：太大", "「b.pth」没装上：这是训练存档"), got.notes)
        assertEquals("只补了一个文件，也算办成了", listOf("给「御姐」补上了索引"), McpModels.installed("给「御姐」补上了索引", ImportTally(patched = 1)) { null }.notes)
    }
}
