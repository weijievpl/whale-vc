/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.EchidnaRack
import com.rvc.app.audio.VoicePro
import com.rvc.app.rack.Exciter
import com.rvc.app.rack.ProRack
import com.rvc.app.rack.RackPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-235：个人档案导出来、改了、再导进去、再退回，一步不差；带不出去任何钥匙和声纹。 */
class McpProfileTest {
    private val desk = FakeDesk()
    private val phone = desk.phone
    private val book get() = desk.room.book
    private var grant = McpGrant(open = true, epoch = "e1", scopes = McpScope.entries.toSet())

    private fun call(name: String, args: String = "{}"): Map<*, *> {
        val tool = checkNotNull(McpTools.named(name))
        val done = tool.run(McpCall(desk, McpArgs(McpJson.read(args) as Map<*, *>), grant) { grant })
        val data = McpJson.read(McpJson.write(done.data)) as Map<*, *>
        assertEquals("回答和自己写的表对不上", emptyList<String>(), SchemaCheck.wrong(tool.card(grant.scopes)["outputSchema"] as Map<*, *>, data))
        return data
    }

    private fun refused(args: String): McpNo = assertThrows(McpNo::class.java) { call("wv_profile", args) }
    private fun Map<*, *>.at(vararg path: Any): Any? = path.fold(this as Any?) { now, step -> if (step is Int) (now as List<*>)[step] else (now as Map<*, *>)[step] }
    private fun export(): Map<*, *> = call("wv_profile", """{"action":"export"}""")["profile"] as Map<*, *>
    private fun carried(profile: Map<*, *>): String = McpJson.write(mapOf("action" to "import", "profile" to profile))
    private fun Map<*, *>.but(vararg changes: Pair<String, Any?>): Map<Any?, Any?> = LinkedHashMap<Any?, Any?>(this).apply { putAll(changes) }

    @Test fun outChangedBackInAndUndone() {
        phone.others["b"] = phone.tuning.copy(pitch = 0, rms = 0.5f)
        call("wv_tuning_set", """{"pitch":7,"formant":0.4,"indexRate":0.6}""")
        call("wv_rack_apply", """{"preset":"near","master":true}""")
        call("wv_profile", """{"action":"update","note":"唱歌用","saveSnapshot":{"name":"甜一点"}}""")
        val mine = phone.tuning
        val saved = export()

        call("wv_tuning_set", """{"pitch":-3,"formant":0}""")
        call("wv_rack_apply", """{"preset":"radio"}""")
        call("wv_profile", """{"action":"update","note":"","dropSnapshot":{"name":"甜一点"}}""")
        phone.others["b"] = phone.others.getValue("b").copy(rms = 0.9f)
        val changed = phone.tuning
        val page = book.page()
        assertNull(page.note)
        assertEquals(0, page.shots.size)

        val done = call("wv_profile", carried(saved))
        assertEquals(emptyList<Any?>(), done["skipped"])
        assertEquals(mine.pitch, phone.tuning.pitch)
        assertEquals(mine.formant, phone.tuning.formant, 1e-3f)
        assertEquals(mine.index, phone.tuning.index, 1e-3f)
        assertEquals(0.5f, phone.others.getValue("b").rms, 1e-3f)
        assertEquals("唱歌用", book.page().note)
        assertEquals("甜一点", book.page().shots.single().name)
        assertEquals("导进去再导出来，还是那一份", saved.but("exportedAt" to 0), export().but("exportedAt" to 0))

        call("wv_profile", """{"action":"rollback"}""")
        assertEquals("整套退回导入之前，一个数都不差", changed, phone.tuning)
        assertEquals(0.9f, phone.others.getValue("b").rms, 0f)
        assertEquals(page, book.page())
    }

    /** T-236：配方码写不下的细处也跟着走，一样都不丢；写坏一处整份不用。 */
    @Test fun theFinerPartsTravelToo() {
        call("wv_tuning_set", """{"pitchFine":11.35,"f0Method":"fcpe","prosodyPro":{"tailLift":1.25,"rangeScale":1.4}}""")
        call("wv_rack_apply", """{"master":true,"eq":{"on":true,"bands":[{"hz":90,"gainDb":2,"type":"lowshelf"},{"hz":14000,"gainDb":-5}]},"exciter":{"drive":40}}""")
        call("wv_profile", """{"action":"update","saveSnapshot":{"name":"细的"}}""")
        val mine = phone.tuning
        val saved = export()
        val form = checkNotNull(McpTools.named("wv_profile")).card(grant.scopes)["inputSchema"] as Map<*, *>
        assertEquals(emptyList<String>(), SchemaCheck.wrong(form, McpJson.read(carried(saved))))

        call("wv_tuning_set", """{"pitch":0,"f0Method":"inherit","vitality":{"preset":"off"}}""")
        call("wv_rack_apply", """{"preset":"near"}""")
        call("wv_profile", """{"action":"update","dropSnapshot":{"name":"细的"}}""")
        val changed = phone.tuning
        assertEquals(VoicePro.NONE to null, changed.pro to changed.rack.pro)

        val role = saved.at("roles", 0) as Map<*, *>
        val shot = saved.at("snapshots", 0) as Map<*, *>
        val extra = role["extra"] as String
        assertEquals("存下的调音也带着", extra, shot["extra"])
        for (bad in listOf("{}", "不是", extra.replace("1.4", "9"), extra.replace("lowshelf", "notch"), extra.replace("fcpe", "crepe"))) {
            assertEquals(bad, McpNo.ARGUMENT, refused(carried(saved.but("roles" to listOf(role.but("extra" to bad))))).code)
            assertEquals(bad, McpNo.ARGUMENT, refused(carried(saved.but("snapshots" to listOf(shot.but("extra" to bad))))).code)
        }
        assertEquals(changed, phone.tuning)

        assertEquals(emptyList<Any?>(), call("wv_profile", carried(saved))["skipped"])
        assertEquals(listOf(11, mine.pro, mine.rack.pro), phone.tuning.let { listOf(it.pitch, it.pro, it.rack.pro) })
        assertEquals("再导出来还是那一份", saved.but("exportedAt" to 0), export().but("exportedAt" to 0))
        call("wv_profile", """{"action":"rollback"}""")
        assertEquals("退回导入之前", changed, phone.tuning)
        call("wv_profile", """{"action":"rollback"}""")
        call("wv_profile", """{"action":"rollback"}""")
        call("wv_profile", """{"action":"rollback"}""")
        assertEquals("一步一步退到调好的时候", mine, phone.tuning)
    }

    /** 机架里只开了配方写不下的那几样：导回来总开关也要开，不能说「本来就是这样」；麦克风那一头有东西等着就不替人开。 */
    @Test fun aRackWithOnlyTheNewPartsComesBackSwitchedOn() {
        val mine = EchidnaRack.Params(highpassOn = false, pro = ProRack(exciter = Exciter(drive = 40f)))
        phone.tuning = phone.tuning.copy(rack = mine)
        val saved = export()
        phone.tuning = phone.tuning.copy(rack = mine.copy(masterEnabled = false))
        assertEquals("关着就听不见，不当成还在用", null, (export().at("roles", 0) as Map<*, *>)["extra"])
        val back = call("wv_profile", carried(saved))
        assertEquals(emptyList<Any?>(), back["skipped"])
        assertTrue(phone.tuning.rack.masterEnabled)
        assertEquals(mine.pro, phone.tuning.rack.pro)
        assertTrue("再来一次就真的一样了", (call("wv_profile", carried(saved))["applied"] as List<*>).any { "本来就是这样" in it as String })

        phone.tuning = phone.tuning.copy(rack = mine.copy(masterEnabled = false, gateOn = true))
        val waiting = call("wv_profile", carried(saved))
        assertEquals("会把麦克风的噪声门一起打开，先存好不打开", false, phone.tuning.rack.masterEnabled)
        assertEquals(mine.pro, phone.tuning.rack.pro)
        assertTrue((waiting["skipped"] as List<*>).any { "总开关" in (it as Map<*, *>)["reason"] as String })
    }

    /** 边听边调过的，也从这里退。 */
    @Test fun whatTheOtherToolsDidCanBeTakenBack() {
        val was = phone.tuning
        call("wv_tuning_set", """{"pitch":7}""")
        call("wv_tuning_set", """{"pitch":9,"vitality":{"preset":"girl"}}""")
        call("wv_rack_apply", """{"preset":"near","master":true}""")
        assertEquals(1, book.depth())
        val said = call("wv_profile", """{"action":"rollback"}""")
        assertEquals(was, phone.tuning)
        assertEquals(mapOf("available" to false, "depth" to 0L, "last" to null), said["rollback"])
        assertEquals(McpNo.MISSING, refused("""{"action":"rollback"}""").code)
        call("wv_tuning_set", """{"pitch":0}""")
        assertEquals("说了等于没说的，不占一步", 0, book.depth())
    }

    @Test fun thePhoneCanTakeItBackWithoutAnyone() {
        val was = phone.tuning
        call("wv_rack_apply", """{"preset":"near","master":true}""")
        assertEquals("调机架", McpStudio.rollback(desk).past.say)
        assertEquals(was, phone.tuning)
        // T-236：专业的那几样也一起退。
        call("wv_rack_apply", """{"master":true,"eq":{"on":true,"bands":[{"hz":500,"gainDb":8}]},"exciter":{"mix":33},"compressor":{"kneeDb":1.5}}""")
        assertNotNull(phone.tuning.rack.pro)
        McpStudio.rollback(desk)
        assertEquals(was, phone.tuning)
        // 动手的那个音色后来删掉了：说清楚，不崩。
        call("wv_tuning_set", """{"pitch":5}""")
        phone.shelf.removeAt(0)
        assertEquals("没有这个音色", McpStudio.rollback(desk).skipped.single()["reason"])
        assertEquals("再也退不成的不留着挡路", 0, book.depth())
    }

    @Test fun voicesThisPhoneDoesNotHaveAreSkippedAndNamed() {
        val saved = export()
        val recipe = saved.at("roles", 0, "recipe") as String
        val shot = mapOf("name" to "旧的", "roleId" to "z", "roleName" to "没装的", "recipe" to recipe)
        val said = call("wv_profile", carried(saved.but("roles" to listOf(mapOf("roleId" to "z", "name" to "没装的", "recipe" to recipe)), "snapshots" to listOf(shot), "defaultClipId" to "c_notonthisphone")))
        assertEquals(listOf("默认试音录音", "音色「没装的」", "调音「旧的」"), (said["skipped"] as List<*>).map { (it as Map<*, *>)["what"] })
        assertEquals("什么都没用上，就不留一步", 0, book.depth())
    }

    /** 有一处看不懂，整份不用：不会换了一半。 */
    @Test fun oneBadLineStopsTheWholeImport() {
        call("wv_tuning_set", """{"pitch":7}""")
        val saved = export()
        call("wv_tuning_set", """{"pitch":0}""")
        val was = phone.tuning
        val depth = book.depth()
        phone.did.clear()
        val role = (saved["roles"] as List<*>)[0] as Map<*, *>
        for (bad in listOf(
            saved.but("roles" to listOf(role, mapOf("roleId" to "b", "recipe" to "WV1.坏的"))), saved.but("roles" to listOf(role, role)), saved.but("roles" to listOf(role, mapOf("name" to "没编号"))),
            saved.but("roles" to "全部"), saved.but("about" to mapOf("note" to "好的", "phone" to "139")), saved.but("snapshots" to listOf(mapOf("name" to "x", "roleId" to "a", "recipe" to ""))),
            saved.but("schema" to "别家的"), saved.but("schema" to null), saved.but("version" to null), saved.but("version" to "1"), saved.but("keystore" to "x"),
        )) assertEquals(McpJson.write(bad).take(200), McpNo.ARGUMENT, refused(carried(bad)).code)
        assertEquals("以后版本的写法不硬猜", McpNo.CANNOT, refused(carried(saved.but("version" to 2))).code)
        assertEquals(was, phone.tuning)
        assertEquals(emptyList<String>(), phone.did)
        assertEquals(depth, book.depth())
        assertNull(book.page().note)
    }

    /** 两边同时改档案：后到的等前一个改完再读，谁也不盖掉谁。 */
    @Test fun twoChangesAtOnceBothCount() {
        lateinit var second: Queued<Map<*, *>>
        desk.before = {
            desk.before = {}
            second = Queued { call("wv_profile", """{"action":"update","microphone":"领夹麦"}""") }
        }
        call("wv_profile", """{"action":"update","note":"唱歌用","saveSnapshot":{"name":"一"}}""")
        second.get()
        val page = book.page()
        assertEquals("唱歌用", page.note)
        assertEquals("领夹麦", page.microphone)
        assertEquals("一", page.shots.single().name)
        assertEquals(2, book.depth())
    }

    /** 留好退路、还没动手，用户先换了音色或者拨了滑杆：这一步不做，也不留一笔。 */
    @Test fun whatTheUserDidMeanwhileStopsTheStep() {
        for (meanwhile in listOf<() -> Unit>({ phone.tuning = phone.tuning.copy(pitch = 3) }, { phone.wearVoice("b") })) {
            phone.did.clear()
            desk.before = { if (book.depth() > 0) meanwhile() }
            val no = assertThrows(McpNo::class.java) { call("wv_tuning_set", """{"pitch":7}""") }
            desk.before = {}
            assertEquals(McpNo.BUSY, no.code)
            assertFalse("tune" in phone.did)
            assertEquals(0, book.depth())
        }
        assertEquals("用户拨的还在", 3, phone.tuning.pitch)
    }

    /** 导入也一样：看懂到动手之间用户动过，整份不换，档案也退回去。 */
    @Test fun anImportStepsAsideForTheUser() {
        call("wv_tuning_set", """{"pitch":7}""")
        val saved = export().but("about" to mapOf("note" to "新的"))
        McpStudio.rollback(desk)
        desk.before = { if (book.depth() > 0) phone.tuning = phone.tuning.copy(pitch = 3) }
        assertEquals(McpNo.BUSY, refused(carried(saved)).code)
        desk.before = {}
        assertEquals(3, phone.tuning.pitch)
        assertNull(book.page().note)
        assertEquals(0, book.depth())
    }

    /** 这会儿退不回去的，退路还在；能退的时候再退。 */
    @Test fun aRefusedRollbackCanBeTriedAgain() {
        call("wv_tuning_set", """{"pitch":7}""")
        phone.wearRefusal = "只能在用着它的时候调"
        val said = call("wv_profile", """{"action":"rollback"}""")
        assertEquals(emptyList<Any?>(), said["applied"])
        assertTrue("只能在用着它的时候调" in said.at("skipped", 0, "reason") as String)
        assertEquals(1, book.depth())
        assertTrue("小鲸" in checkNotNull(McpStudio.rollback(desk).trouble))
        phone.wearRefusal = null
        assertNull(McpStudio.rollback(desk).trouble)
        assertEquals(0, phone.tuning.pitch)
        assertEquals(0, book.depth())
    }

    /** 收回权限那一刻还在排队、还在拼的，一个字都不交出去；已经改好的照样说改了。 */
    @Test fun aPermissionTakenBackStopsWhatIsBeingRead() {
        val full = grant
        for (nth in 1..3) {
            grant = full
            var left = nth
            desk.before = { if (--left == 0) grant = full.copy(epoch = "e2", scopes = emptySet()) }
            assertEquals("第 $nth 次读的时候", McpNo.CLOSED, refused("""{"action":"export"}""").code)
        }
        grant = full
        desk.before = { grant = full.copy(epoch = "e2", scopes = emptySet()) }
        val said = call("wv_profile", """{"action":"update","note":"写好了"}""")
        assertEquals(listOf("备注"), said["applied"])
        assertFalse("profile" in said)
        assertEquals("写好了", book.page().note)
    }

    /** 导出来是什么样，导入的表里就得收什么样，空着的也算。 */
    @Test fun whatComesOutFitsTheFormForGoingIn() {
        val form = checkNotNull(McpTools.named("wv_profile")).card(grant.scopes)["inputSchema"] as Map<*, *>
        assertEquals(emptyList<String>(), SchemaCheck.wrong(form, McpJson.read(carried(export()))))
        call("wv_profile", """{"action":"update","note":"有字的","saveSnapshot":{"name":"一"}}""")
        phone.facts = linkedMapOf("f0MedianHz" to 132.5f)
        assertEquals(emptyList<String>(), SchemaCheck.wrong(form, McpJson.read(carried(export()))))
    }

    /** 档案先存好了、调音还在排队，这时用户按了断开：两样都不算。 */
    @Test fun anImportCutOffHalfwayLeavesNothing() {
        call("wv_tuning_set", """{"pitch":7}""")
        val saved = export().but("about" to mapOf("note" to "新的"))
        McpStudio.rollback(desk)
        val was = phone.tuning
        desk.before = { if (book.depth() > 0) grant = grant.copy(epoch = "e2") }
        assertEquals(McpNo.CLOSED, refused(carried(saved)).code)
        assertEquals(was, phone.tuning)
        assertNull(book.page().note)
        assertEquals(0, book.depth())
    }

    @Test fun anImportThePhoneRefusesSaysSo() {
        call("wv_tuning_set", """{"pitch":7}""")
        val saved = export()
        call("wv_tuning_set", """{"pitch":0}""")
        phone.wearRefusal = "这个音色正在更新"
        val depth = book.depth()
        val said = call("wv_profile", carried(saved))
        assertEquals("这个音色正在更新", said.at("skipped", 0, "reason"))
        assertEquals(0, phone.tuning.pitch)
        assertEquals("什么都没换上，就不留一步", depth, book.depth())
    }

    /** 能带走的就这几样，多一样都不行。备注里万一写了配对码，也擦掉。 */
    @Test fun nothingSecretTravels() {
        phone.facts = linkedMapOf("f0MedianHz" to 132.5f, "voicedRatio" to 0.8f)
        val key = McpKey.fresh().secret
        call("wv_profile", """{"action":"update","note":"码是 $key","microphone":"领夹麦"}""")
        val out = export()
        assertEquals(setOf("schema", "version", "exportedAt", "about", "baseline", "defaultClipId", "roles", "snapshots"), out.keys)
        assertEquals(setOf("note", "microphone", "environment"), (out["about"] as Map<*, *>).keys)
        assertEquals("只有几个数，没有声纹", setOf("f0MedianHz", "voicedRatio"), (out["baseline"] as Map<*, *>).keys)
        assertEquals(setOf("roleId", "name", "recipe"), (out.at("roles", 0) as Map<*, *>).keys)
        for (text in listOf(McpJson.write(out), McpJson.write(call("wv_profile", """{"action":"get"}""")), java.io.File(desk.home, "mcp_book.json").readText())) {
            assertFalse(key in text)
            assertFalse("没有手机里的路径", desk.home.path in text || "/data/" in text)
        }
        assertEquals("领夹麦", out.at("about", "microphone"))
    }

    @Test fun snapshotsAreKeptByNameAndVoice() {
        call("wv_profile", """{"action":"update","saveSnapshot":{"name":"一"}}""")
        call("wv_tuning_set", """{"pitch":5}""")
        call("wv_profile", """{"action":"update","saveSnapshot":{"name":"一"}}""")
        call("wv_profile", """{"action":"update","saveSnapshot":{"name":"一","roleId":"b"}}""")
        assertEquals("同名的换掉，别的音色的不动", listOf("a", "b"), book.page().shots.map { it.roleId })
        val code = book.page().shots[0].code
        call("wv_tuning_set", """{"pitch":0}""")
        call("wv_recipe", """{"action":"apply","code":"$code"}""")
        assertEquals(5, phone.tuning.pitch)
        assertEquals(McpNo.MISSING, refused("""{"action":"update","dropSnapshot":{"name":"二"}}""").code)
        assertEquals(McpNo.MISSING, refused("""{"action":"update","defaultClipId":"c_notonthisphone"}""").code)
        assertEquals(McpNo.ARGUMENT, refused("""{"action":"update"}""").code)
        assertEquals(McpNo.ARGUMENT, refused("""{"action":"update","saveSnapshot":{"name":"  "}}""").code)
        assertEquals(2, book.page().shots.size)
    }

    @Test fun readingIsNotWriting() {
        grant = grant.copy(scopes = setOf(McpScope.PROFILE_READ))
        assertNotNull(export())
        for (args in listOf("""{"action":"update","note":"x"}""", """{"action":"rollback"}""", carried(export()))) assertEquals(McpNo.DENIED, refused(args).code)
        grant = grant.copy(scopes = setOf(McpScope.PROFILE_WRITE))
        assertEquals(McpNo.DENIED, refused("""{"action":"export"}""").code)
        val actions = checkNotNull(McpTools.named("wv_profile")).card(grant.scopes).at("inputSchema", "properties", "action", "enum")
        assertEquals("没给的权限，表里也不提", listOf("update", "import", "rollback"), actions)
    }

    /** 换音色是两步里的头一步：AI 先换了音色再调，退回去的是它调过的那个音色。 */
    @Test fun goingBackFindsTheVoiceThatWasChanged() {
        val was = phone.tuning
        call("wv_rack_apply", """{"preset":"near","master":true}""")
        phone.others["a"] = phone.tuning
        call("wv_voice_select", """{"roleId":"b"}""")
        val onB = phone.tuning
        call("wv_profile", """{"action":"rollback"}""")
        assertEquals(onB, phone.tuning)
        assertEquals(was, phone.others["a"])
        assertEquals(RackPreset.NEAR.on(was.rack), onB.rack)
    }
}
