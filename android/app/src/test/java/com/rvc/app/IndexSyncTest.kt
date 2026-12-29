/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-206 S05：离线精标的更新。没变只问一句；签名、摘要、大小、先后有一样不对就不换；写到一半被杀掉，原来那份还在。钥匙都是现做的。 */
class IndexSyncTest {
    private val root = Files.createTempDirectory("index-sync").toFile()
    private val home = File(root, "search_index")
    private var clock = 1_800_000_000_000L
    private val now get() = clock / 1000

    private fun pair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val mine = pair()
    private val next = pair()
    private val stranger = pair()
    private val keys = mapOf("k1" to mine.public, "k2" to next.public)

    private val ms = CommunitySource.MODELSCOPE
    private val cast = listOf("胡桃", "钟离", "甘雨", "可莉", "温迪", "神里绫华", "雷电将军", "八重神子")
    private fun rows(count: Int, repo: String = "a/one") = List(count) { IndexKit.One(ms, repo, "f$it.pth", "原神", cast[it % cast.size]) }
    private val first = IndexKit.text(rows(40), sequence = 1)
    private val second = IndexKit.text(rows(41), sequence = 2)
    private val third = IndexKit.text(rows(42), sequence = 3)

    /** 下载源上放着什么。没有的是 404。 */
    private val shop = HashMap<String, IndexSync.Reply>()
    private val asked = ArrayList<Pair<String, String?>>()
    private var bytes = 0

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private fun store() = IndexStore({ home }, { IndexKit.pack(first) }, keys)

    private fun sync(store: IndexStore, origin: String = "https://example.test", with: Map<String, java.security.PublicKey> = keys) = IndexSync(origin, with, store, { url, etag, most ->
        asked += url.removePrefix("https://example.test/search/v1/") to etag
        val reply = shop[url.removePrefix("https://example.test/search/v1/")] ?: IndexSync.Reply(404)
        if (reply.bytes.size > most) throw IOException("比说好的大")
        if (reply.code == 200 && etag != null && etag == reply.etag) IndexSync.Reply(304) else reply.also { bytes += it.bytes.size }
    }, { clock })

    private fun pack(path: String, text: ByteArray, packed: ByteArray = IndexKit.pack(text)): JSONObject {
        shop[path] = IndexSync.Reply(200, packed)
        return JSONObject().put("path", path).put("bytes", packed.size).put("sha256", IndexText.sha256(packed)).put("contentBytes", text.size).put("contentSha256", IndexText.sha256(text))
    }

    private fun payload(text: ByteArray, sequence: Int, rows: Int, delta: JSONObject? = null): JSONObject =
        JSONObject().put("project", "whale-vc").put("channel", "stable").put("schema", 1).put("sequence", sequence).put("minReader", 1).put("issuedAt", now - 60).put("expiresAt", now + 30 * 86_400)
            .put("rowCount", rows).put("full", pack("full/$sequence.bin", text)).apply { if (delta != null) put("delta", delta) }

    private fun seal(payload: JSONObject, keyId: String = "k1", key: KeyPair = mine): ByteArray {
        val said = payload.toString().toByteArray()
        val signed = Signature.getInstance("SHA256withECDSA").run { initSign(key.private); update(said); sign() }
        val base64 = Base64.getEncoder()
        return JSONObject().put("keyId", keyId).put("payloadBase64", base64.encodeToString(said)).put("signatureBase64", base64.encodeToString(signed)).toString().toByteArray()
    }

    private fun publish(envelope: ByteArray, etag: String = "\"e\"") {
        shop["manifest.json"] = IndexSync.Reply(200, envelope, etag)
    }

    private fun lines(text: ByteArray) = String(text).trimEnd('\n').split('\n')

    /** 从 [from] 到 [to] 差在哪。 */
    private fun change(from: ByteArray, to: ByteArray): ByteArray {
        val old = lines(from).drop(1).toSet()
        val new = lines(to).drop(1).toSet()
        return (listOf(IndexDelta.MAGIC, lines(to).first()) + (old - new).map { "-$it" } + (new - old).map { "+$it" }).joinToString("") { "$it\n" }.toByteArray()
    }

    private fun check(store: IndexStore = store()): IndexSync.Result = runBlocking { sync(store).check(store.load()) }.also { clock += IndexSync.DAY_MS }

    private fun refused(why: String) {
        val before = store().load()
        val got = check()
        assertNull(why, got.held)
        assertTrue("$why：要说得出原因", !got.why.isNullOrEmpty())
        assertEquals("$why：原来那份照用", before.sha, store().load().sha)
        assertEquals("$why：没有留下半截的", emptyList<String>(), home.list().orEmpty().filter { it.endsWith(".part") })
    }

    @Test fun withoutASourceNothingIsAsked() = runBlocking {
        val store = store()
        assertNull(sync(store, origin = "").check(store.load()).held)
        assertNull(sync(store, with = emptyMap()).check(store.load()).held)
        assertEquals("一个请求都不发", 0, asked.size)
        assertFalse("一个文件都不写", home.exists())
        assertEquals("应用里现在就没有配下载源", "" to 0, SearchIndexConfig.ORIGIN to SearchIndexConfig.keys().size)
    }

    @Test fun aNewVersionIsTakenOnceAndThenOnlyAskedAbout() {
        publish(seal(payload(second, 2, 41)))
        val got = check()
        assertEquals(2, got.held?.index?.sequence)
        val saved = store().load()
        assertEquals("重启以后还是新的", Triple(2, 41, true), Triple(saved.index.sequence, saved.index.size, saved.downloaded))
        assertEquals(listOf("manifest.json", "full/2.bin"), asked.map { it.first })
        asked.clear()
        bytes = 0
        val again = check()
        assertNull(again.held)
        assertNull("没变不算出错", again.why)
        assertEquals("带着上次的记号，只问一句", listOf("manifest.json" to "\"e\""), asked)
        assertEquals("一个字节的数据都不下", 0, bytes)
    }

    @Test fun onceADayAndNeverWhileBusy() = runBlocking {
        publish(seal(payload(second, 2, 41)))
        val store = store()
        sync(store).check(store.load()) { false }
        assertEquals("正忙着，不看", 0, asked.size)
        shop.clear()
        assertTrue(sync(store).check(store.load()).why.orEmpty().contains("404"))
        val count = asked.size
        sync(store).check(store.load())
        clock += IndexSync.DAY_MS - 1
        sync(store).check(store.load())
        assertEquals("没成的也等到明天", count, asked.size)
        clock += 1
        sync(store).check(store.load())
        assertEquals(count + 1, asked.size)
    }

    /** 只下差别，拼出来和整份一个字节不差。 */
    @Test fun aSmallChangeIsPatched() {
        val big = IndexKit.text(rows(400) + rows(300, "b/two"), 1)
        val bigger = IndexKit.text(rows(401) + rows(299, "b/two"), 2)
        assertEquals("拼出来的就是那一份", String(bigger), String(IndexDelta.apply(big, change(big, bigger))))
        val store = IndexStore({ home }, { IndexKit.pack(big) }, keys)
        val delta = pack("delta/1-2.bin", change(big, bigger)).put("fromSequence", 1).put("baseContentSha256", IndexText.sha256(big))
        publish(seal(payload(bigger, 2, 700, delta)))
        assertEquals(IndexText.sha256(bigger), check(store).held?.sha)
        assertEquals("整份没有下", listOf("manifest.json", "delta/1-2.bin"), asked.map { it.first })
    }

    @Test fun aBadPatchFallsBackToTheWholeFileOnce() {
        val big = IndexKit.text(rows(400), 1)
        val bigger = IndexKit.text(rows(401), 2)
        val store = IndexStore({ home }, { IndexKit.pack(big) }, keys)
        // 去掉一行原来没有的。
        val broken = (String(change(big, bigger)) + "-R\t1\t1\tzzz.pth\t1\t0\t0\t0\t0\t0\t0\t0\n").toByteArray()
        publish(seal(payload(bigger, 2, 401, pack("delta/1-2.bin", broken).put("fromSequence", 1).put("baseContentSha256", IndexText.sha256(big)))))
        assertEquals(IndexText.sha256(bigger), check(store).held?.sha)
        assertEquals(listOf("manifest.json", "delta/1-2.bin", "full/2.bin"), asked.map { it.first })
    }

    @Test fun aPatchForAnotherVersionIsNotEvenFetched() {
        publish(seal(payload(third, 3, 42, pack("delta/2-3.bin", change(second, third)).put("fromSequence", 2).put("baseContentSha256", IndexText.sha256(second)))))
        assertEquals(3, check().held?.index?.sequence)
        assertEquals(listOf("manifest.json", "full/3.bin"), asked.map { it.first })
    }

    @Test fun onlyTheKeysInTheAppCount() {
        publish(seal(payload(second, 2, 41), "k1", stranger))
        refused("别人签的")
        publish(seal(payload(second, 2, 41), "k9", stranger))
        refused("没见过的钥匙")
        val honest = JSONObject(String(seal(payload(second, 2, 41))))
        val other = Base64.getEncoder().encodeToString(payload(third, 3, 42).toString().toByteArray())
        publish(honest.put("payloadBase64", other).toString().toByteArray())
        refused("签完又改过内容")
        publish(JSONObject(String(seal(payload(second, 2, 41)))).put("publicKey", "自己带来的").toString().toByteArray())
        refused("清单里多塞了东西")
        publish(seal(payload(second, 2, 41), "k2", next))
        assertEquals("换成下一把钥匙，照样认", 2, check().held?.index?.sequence)
    }

    @Test fun whatIsSaidMustBeForThisAppAndForNow() {
        for ((why, change) in listOf<Pair<String, (JSONObject) -> Any>>(
            "给别的应用的" to { it.put("project", "other") }, "别的渠道" to { it.put("channel", "beta") }, "没见过的格式" to { it.put("schema", 2) }, "要新版应用" to { it.put("minReader", 2) },
            "过期了" to { it.put("expiresAt", now) }, "还没到时候" to { it.put("issuedAt", now + 3 * 86_400) }, "条数对不上" to { it.put("rowCount", 40) },
            "想拿别处的文件" to { it.getJSONObject("full").put("path", "../../secret.bin") }, "写着别家的网址" to { it.getJSONObject("full").put("path", "https://evil.test/a.bin") },
            "说好的就超过上限" to { it.getJSONObject("full").put("bytes", 300_000) }, "展开也超过上限" to { it.getJSONObject("full").put("contentBytes", IndexText.MOST_BYTES + 1) },
            "缺了整份" to { it.remove("full") }, "版本号和内容不一样" to { it.put("sequence", 5) },
        )) {
            publish(seal(payload(second, 2, 41).also { change(it) }))
            refused(why)
        }
    }

    @Test fun theFileMustBeWhatWasPromised() {
        publish(seal(payload(second, 2, 41)))
        val good = shop.getValue("full/2.bin").bytes
        for ((why, reply) in listOf(
            "少了一截" to IndexSync.Reply(200, good.copyOf(good.size - 3)), "多了一截" to IndexSync.Reply(200, good + 1.toByte()), "换了内容" to IndexSync.Reply(200, good.copyOf().also { it[20] = (it[20] + 1).toByte() }),
            "让去别处拿" to IndexSync.Reply(302), "没有了" to IndexSync.Reply(404),
        )) {
            shop["full/2.bin"] = reply
            refused(why)
        }
        shop["full/2.bin"] = IndexSync.Reply(200, good)
        publish(seal(payload(second, 2, 41).also { it.getJSONObject("full").put("contentBytes", second.size - 1) }))
        refused("展开比说好的大")
        shop["manifest.json"] = IndexSync.Reply(302)
        refused("清单让去别处拿")
        shop["manifest.json"] = IndexSync.Reply(304)
        refused("没带记号，却说没变")
        publish(ByteArray(IndexManifest.MOST_BYTES + 1))
        refused("清单太大")
    }

    /** 拿以前签过的老清单来，换不回去；同一个版本号换了内容，也不收。 */
    @Test fun oldOnesNeverComeBack() {
        publish(seal(payload(third, 3, 42)))
        assertEquals(3, check().held?.index?.sequence)
        publish(seal(payload(second, 2, 41)), etag = "\"old\"")
        refused("比现在的旧")
        publish(seal(payload(IndexKit.text(rows(30), 3), 3, 30)), etag = "\"other\"")
        refused("版本号一样，内容不一样")
        // 手机里的都坏了，退回应用里带的那份以后，也不收更旧的。
        File(home, "v3/index.tsv").writeText("坏了")
        assertEquals(1, store().load().index.sequence)
        publish(seal(payload(second, 2, 41)), etag = "\"old\"")
        refused("比收下过的旧")
        publish(seal(payload(third, 3, 42)))
        assertEquals("收过的那一版可以再下一次", 3, check().held?.index?.sequence)
        assertEquals("坏了就不带记号，要整份的", null, asked.last { it.first == "manifest.json" }.second)
        assertEquals(3, store().load().index.sequence)
    }

    @Test fun aBrokenCopyStepsBackOneVersion() {
        publish(seal(payload(second, 2, 41)))
        check()
        publish(seal(payload(third, 3, 42)), etag = "\"3\"")
        check()
        assertEquals("留着上一版，更早的清掉", setOf("v2", "v3", "state.json"), home.list().orEmpty().toSet())
        File(home, "v3/index.tsv").appendText("x")
        assertEquals("这一版坏了用上一版", 2, store().load().index.sequence)
        File(home, "v2/manifest.json").writeBytes(seal(payload(second, 2, 41), "k1", stranger))
        assertEquals("上一版的签名也不对，用应用里带的", 1, store().load().index.sequence)
        File(home, "state.json").writeText("{")
        assertEquals(1, store().load().index.sequence)
    }

    /** 写到一半被杀掉：半截的文件夹、写好了还没认的文件夹，下次打开都当没有。 */
    @Test fun beingKilledHalfwayChangesNothing() {
        publish(seal(payload(second, 2, 41)))
        check()
        File(home, "v3.part").mkdirs()
        File(home, "v3.part/index.tsv").writeBytes(third.copyOf(100))
        File(home, "v3").mkdirs()
        File(home, "v3/index.tsv").writeBytes(third)
        assertEquals(2, store().load().index.sequence)
        publish(seal(payload(third, 3, 42)), etag = "\"3\"")
        assertEquals("接着更新也没事", 3, check().held?.index?.sequence)
        assertEquals(setOf("v2", "v3", "state.json"), home.list().orEmpty().toSet())
    }

    /** 存不下：该放文件夹的地方放着一个删不掉的东西，就当是手机满了。 */
    @Test fun whenItCannotBeStoredTheOldOneStays() {
        val blocked = File(root, "file").apply { writeText("这里不是文件夹") }
        val store = IndexStore({ File(blocked, "inside") }, { IndexKit.pack(first) }, keys)
        publish(seal(payload(second, 2, 41)))
        val got = runBlocking { sync(store).check(store.load()) }
        assertNull(got.held)
        assertEquals("没能存下来", got.why)
        assertEquals(1, store.load().index.sequence)
    }

    /** 装了新版应用，里面带的比下载过的还新：用新的。 */
    @Test fun aNewerAppBringsItsOwn() {
        publish(seal(payload(second, 2, 41)))
        check()
        val updated = IndexStore({ home }, { IndexKit.pack(third) }, keys)
        assertEquals(3 to false, updated.load().let { it.index.sequence to it.downloaded })
        assertNull("应用里带的没有记号", updated.load().etag)
        val got = runBlocking { sync(updated).check(updated.load()) }
        assertNull("下载源还是旧的，不换回去", got.held)
    }
}
