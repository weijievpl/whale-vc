/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.PreviewSession
import com.rvc.app.pthimport.BlendMade
import com.rvc.app.pthimport.BlendPart
import com.rvc.app.pthimport.BlendRecipe
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** T-239：AI 调音色。手机那头真的怎么调由 VoiceBlenderTest 管，这里管权限、参数、进度、取消和给 AI 的回话。 */
class McpBlendTest {
    private var desk = FakeDesk()
    private val phone = desk.phone
    private var grant = McpGrant(open = true, epoch = "e1", scopes = McpScope.entries.toSet())
    private val recipe = BlendRecipe.of(listOf(BlendPart("a", "小鲸", 3.0), BlendPart("b", "平声", 1.0)))
    private val made = BlendMade("mix", "鲸声", recipe, 48_000, hasIndex = true, hasFastDecoder = false, tookMs = 1234, notes = listOf("要留意的"))

    @Before fun fresh() {
        PreviewSession.resetForTest()
        phone.mixes = { _, step ->
            step(OpPhase.BLENDING, "正在调和音色", 30)
            PhoneInstalled(listOf(PhoneInstalled.Role("mix", "鲸声")), made.notes, made)
        }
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
    private fun ask(sources: String = two, name: String = "鲸声", more: String = "") = """{"sources":$sources,"name":"$name"$more}"""
    private fun sources(vararg of: Pair<String, String>) = of.joinToString(",", "[", "]") { (id, weight) -> """{"roleId":"$id","weight":$weight}""" }
    private val two = sources("a" to "3", "b" to "1")

    /** 手机那头调到一半停住，等人说停。返回这一次的编号。 */
    private fun stuck(): String {
        desk = FakeDesk(phone, patienceMs = 50)
        phone.mixes = { cancel, step ->
            step(OpPhase.BLENDING, "正在调和音色", 40)
            while (!cancel.get()) Thread.sleep(2)
            throw McpNo(McpNo.CANNOT, "调色已取消")
        }
        val id = call("wv_voice_blend", ask())["opId"] as String
        val end = System.nanoTime() + 5_000_000_000
        while (desk.room.ops.live.value?.phase != OpPhase.BLENDING && System.nanoTime() < end) Thread.sleep(2)
        return id
    }

    @Test fun aBlendIsMadeAndDescribed() {
        val done = call("wv_voice_blend", ask())
        assertEquals(listOf("done", "blending", listOf("要留意的")), listOf("state", "phase", "notes").map { done[it] })
        assertEquals("和装来的音色一样列在 roles 里", listOf("mix" to "鲸声"), (done["roles"] as List<*>).map { it as Map<*, *> }.map { it["roleId"] to it["name"] })
        val blend = done["blend"] as Map<*, *>
        assertEquals(listOf("mix", "鲸声", 48_000L, true, false, 1234L), listOf("roleId", "name", "sampleRate", "hasIndex", "hasFastDecoder", "tookMs").map { blend[it] })
        assertEquals("比例归一以后给", listOf(Triple("a", "小鲸", 0.75), Triple("b", "平声", 0.25)), (blend["sources"] as List<*>).map { it as Map<*, *> }.map { Triple(it["roleId"], it["name"], it["weight"]) })
        assertEquals("过后再问也是这个", done, call("wv_op_get", """{"opId":"${done["opId"]}"}"""))
        assertEquals(PhoneBlend(listOf("a" to 3.0, "b" to 1.0), "鲸声", includeIndex = true), phone.blends.single())
        call("wv_voice_blend", ask(name = " 另一个 ", more = ""","includeIndex":false"""))
        assertEquals("名字前后的空格去掉；说了不要索引就不要", "另一个" to false, phone.blends.last().let { it.name to it.includeIndex })
        assertEquals("调好不替用户换过去", "a", phone.voice?.id)
    }

    /** 装音色的回话里没有调色那一组。 */
    @Test fun onlyABlendCarriesABlend() {
        val op = desk.room.ops.start("御姐") { PhoneInstalled(listOf(PhoneInstalled.Role("r", "御姐"))) }
        op.await(5_000)
        val told = call("wv_op_get", """{"opId":"${op.id}"}""")
        assertEquals("done", told["state"])
        assertNull(told["blend"])
    }

    @Test fun badAsksNeverReachThePhone() {
        val bad = listOf(
            """{"name":"x"}""", ask("[]"), ask(sources("a" to "1")), ask(sources("a" to "1", "a" to "2")),
            ask((1..7).joinToString(",", "[", "]") { """{"roleId":"r$it","weight":1}""" }),
            ask(sources("a" to "0", "b" to "1")), ask(sources("a" to "-1", "b" to "1")), ask(sources("a" to "\"1\"", "b" to "1")), ask(sources("a" to "null", "b" to "1")),
            ask("""[{"weight":1},{"roleId":"b","weight":1}]"""), ask("""[{"roleId":"a","weight":1,"path":"x"},{"roleId":"b","weight":1}]"""),
            """{"sources":$two}""", ask(name = ""), ask(name = "  "), ask(name = "../x"), ask(name = "a\\\\b"), ask(name = "a\\nb"), ask(name = "长".repeat(33)), ask(more = ""","force":true"""),
        )
        for (args in bad) assertEquals(args, McpNo.ARGUMENT, refused("wv_voice_blend", args).code)
        assertEquals("没有这个音色", McpNo.MISSING, refused("wv_voice_blend", ask(sources("a" to "1", "zz" to "1"))).code)
        phone.shelf[1] = phone.shelf[1].copy(trouble = "文件不全")
        assertEquals(McpNo.CANNOT to "文件不全", refused("wv_voice_blend", ask()).let { it.code to it.say })
        assertEquals(0, phone.blends.size)
        assertNull("一次都没有开始", desk.room.ops.latest())
    }

    @Test fun aLongNameIsCountedByCharactersNotHalves() {
        val name = "\uD83D\uDC33".repeat(32)
        call("wv_voice_blend", ask(name = name))
        assertEquals(name, phone.blends.single().name)
    }

    /** 和装音色是同一个权限，默认不给；没给就当没有这个工具。 */
    @Test fun itNeedsTheInstallPermission() {
        assertFalse(McpScope.MODELS.atFirst)
        grant = grant.copy(scopes = McpScope.entries.toSet() - McpScope.MODELS)
        assertEquals(McpNo.DENIED, refused("wv_voice_blend", ask()).code)
        assertEquals(0, phone.blends.size)
    }

    @Test fun progressCanBeAskedAndStopped() {
        val id = stuck()
        val op = call("wv_op_get", """{"opId":"$id"}""")
        assertEquals(listOf("running", "blending", 0.4, "鲸声", null), listOf("state", "phase", "progress", "name", "blend").map { op[it] })
        val stopped = call("wv_op_get", """{"opId":"$id","cancel":true}""")
        assertEquals("cancelled" to "AI 取消了", stopped["state"] to stopped["problem"])
        phone.mixes = { _, _ -> throw McpNo(McpNo.CANNOT, "这几个音色的内部结构不一样") }
        desk = FakeDesk(phone)
        assertEquals("failed" to "这几个音色的内部结构不一样", call("wv_voice_blend", ask()).let { it["state"] to it["problem"] })
    }

    /** 调着的时候别的都等，说得出是谁占着；用户要用声音，就让出来。 */
    @Test fun everythingElseWaitsAndTheUserComesFirst() {
        val id = stuck()
        assertTrue(desk.room.ops.blending())
        for ((name, args) in listOf("wv_voice_blend" to ask(), "wv_engine_control" to """{"running":true}""")) {
            val no = refused(name, args)
            assertEquals(name, listOf(McpNo.BUSY, PhoneBusy.BLEND, id), listOf(no.code, no.more["holder"], no.more["opId"]))
            assertTrue(no.say, "正在调「鲸声」" in no.say)
        }
        assertFalse(phone.live)
        assertTrue(desk.room.ops.giveWay())
        val look = checkNotNull(desk.room.ops.find(id)).await(5_000)
        assertEquals(OpState.CANCELLED to OpKind.BLEND.yielded, look.state to look.why)
        assertFalse(desk.room.ops.blending())
        assertFalse("没有在做的，没什么可让", desk.room.ops.giveWay())
    }

    @Test fun aPhoneThatIsSpeakingIsLeftAlone() {
        PreviewSession.begin()
        assertEquals(PhoneBusy.LIVE, refused("wv_voice_blend", ask()).more["holder"])
        PreviewSession.resetForTest()
        PreviewSession.acquireExclusiveLease(PreviewSession.BLEND_HOLDER).use {
            assertEquals("用户自己在调色盘上调着", PhoneBusy.BLEND, refused("wv_voice_blend", ask()).more["holder"])
        }
        assertEquals(0, phone.blends.size)
    }

    @Test fun theCatalogShowsWhereABlendCameFrom() {
        phone.shelf[0] = phone.shelf[0].copy(blend = recipe)
        val voices = (call("wv_catalog", """{"only":["voices"]}""")["voices"] as List<*>).map { it as Map<*, *> }
        assertEquals(listOf(0.75, 0.25), (voices[0]["blendRecipe"] as List<*>).map { (it as Map<*, *>)["weight"] })
        assertFalse("装来的音色没有这一项", "blendRecipe" in voices[1])
    }
}
