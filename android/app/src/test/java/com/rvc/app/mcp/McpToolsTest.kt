/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.EchidnaRack
import com.rvc.app.EngineMode
import com.rvc.app.audio.Prosody
import com.rvc.app.audio.VoicePro
import com.rvc.app.nativeengine.F0Core
import com.rvc.app.nativeengine.PitchBy
import com.rvc.app.nativeengine.StreamEarMode
import com.rvc.app.rack.Band
import com.rvc.app.rack.BandShape
import com.rvc.app.rack.EqLimits
import com.rvc.app.rack.Exciter
import com.rvc.app.rack.RackPreset
import com.rvc.app.rack.bands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-234：九个工具在一台假手机上真的做一遍。参数怎么收、不许的怎么拒、回答合不合自己写的表，都看结果。 */
class McpToolsTest {
    private val desk = FakeDesk()
    private val phone = desk.phone
    private var grant = McpGrant(open = true, epoch = "e1", scopes = McpScope.entries.toSet())

    /** 参数和回答都真的过一遍 JSON，和从网上来的一样。 */
    private fun call(name: String, args: String = "{}"): Map<*, *> {
        val tool = checkNotNull(McpTools.named(name))
        val done = tool.run(McpCall(desk, McpArgs(McpJson.read(args) as Map<*, *>), grant) { grant })
        val data = McpJson.read(McpJson.write(done.data)) as Map<*, *>
        assertEquals("回答和自己写的表对不上", emptyList<String>(), SchemaCheck.wrong(tool.card(grant.scopes)["outputSchema"] as Map<*, *>, data))
        assertTrue("做了什么总要说一句", done.say.isNotBlank())
        return data
    }

    private fun refused(name: String, args: String = "{}"): McpNo = assertThrows(McpNo::class.java) { call(name, args) }
    private fun Map<*, *>.at(vararg path: Any): Any? = path.fold(this as Any?) { now, step -> if (step is Int) (now as List<*>)[step] else (now as Map<*, *>)[step] }

    @Test fun everyToolHasAWellFormedTable() {
        assertEquals(
            listOf("wv_status", "wv_telemetry", "wv_catalog", "wv_voice_select", "wv_engine_control", "wv_tuning_set", "wv_rack_apply", "wv_recipe", "wv_clip", "wv_offline_convert", "wv_profile", "wv_model_search", "wv_model_install", "wv_op_get", "wv_voice_blend", "wv_role_manage", "wv_emergency_stop"),
            McpTools.all.map { it.name },
        )
        fun walk(schema: Map<*, *>, at: String) {
            assertTrue("$at 要写类型", schema["type"] != null)
            (schema["properties"] as? Map<*, *>)?.let { fields ->
                (schema["required"] as? List<*>).orEmpty().forEach { assertTrue("$at 必填的 $it 没有定义", it in fields) }
                fields.forEach { (name, field) -> walk(field as Map<*, *>, "$at.$name") }
            }
            (schema["items"] as? Map<*, *>)?.let { walk(it, "$at[]") }
        }
        for (tool in McpTools.all) {
            val card = McpJson.read(McpJson.write(tool.card(McpScope.entries.toSet()))) as Map<*, *>
            val input = card["inputSchema"] as Map<*, *>
            assertEquals(tool.name, "object", input["type"])
            assertEquals("多写的参数要拒绝", false, input["additionalProperties"])
            walk(input, tool.name)
            walk(card["outputSchema"] as Map<*, *>, tool.name)
        }
    }

    @Test fun aReadingAgreesWithThePhone() {
        phone.tuning = phone.tuning.copy(pitch = 12, formant = 0.85f)
        val now = call("wv_status")
        assertEquals("a", now.at("voice", "roleId"))
        assertEquals(12L, now.at("tuning", "pitch"))
        assertEquals(0.85, now.at("tuning", "formant"))
        assertEquals("off", now.at("engine", "state"))
        assertEquals("e1", now["epoch"])
        phone.voice = null
        assertNull("没选音色就是没有，不编一个", call("wv_status")["voice"])
        phone.engine = EngineMode.INJECTING
        assertEquals("running", call("wv_status").at("engine", "state"))
    }

    @Test fun onlyTheNamedNumbersMove() {
        val was = phone.tuning
        val after = call("wv_tuning_set", """{"pitch":12,"indexRate":0.6}""")
        assertEquals(was.copy(pitch = 12, index = 0.6f), phone.tuning)
        assertTrue("点了名的音调算亲手定的", phone.pitchPicked)
        assertEquals(12L, after.at("tuning", "pitch"))
        assertEquals(emptyList<Any?>(), after["adjusted"])
        call("wv_tuning_set", """{"formant":0.5}""")
        assertEquals(0.5f, phone.tuning.formant, 0f)
        assertTrue("共振峰是点名要的那个数，不再自动补偿", phone.tuning.formantExact)
    }

    @Test fun numbersOutOfRangeAreBroughtInAndSaidSo() {
        val after = call("wv_tuning_set", """{"pitch":99,"formant":-7.5,"protect":0.123,"rmsMix":1}""")
        assertEquals(24, phone.tuning.pitch)
        assertEquals(-2f, phone.tuning.formant, 0f)
        assertEquals(0.12f, phone.tuning.protect, 1e-6f)
        assertEquals(listOf("pitch", "formant", "protect"), (after["adjusted"] as List<*>).map { (it as Map<*, *>)["field"] })
        assertEquals(99L, after.at("adjusted", 0, "asked"))
        assertEquals(24L, after.at("adjusted", 0, "used"))
    }

    private fun Map<*, *>.number(vararg path: Any): Double = (at(*path) as Number).toDouble()

    /** T-236：音调细到 0.05；只写整数的老写法照旧，零头归零。 */
    @Test fun thePitchCanBeFinerThanASemitone() {
        val fine = call("wv_tuning_set", """{"pitchFine":11.35}""")
        assertEquals(11 to 35, phone.tuning.pitch to phone.tuning.pro.cents)
        assertEquals(listOf(11.0, 11.35), listOf(fine.number("tuning", "pitch"), fine.number("tuning", "pitchFine")))
        assertTrue("点了名的音调算亲手定的", phone.pitchPicked)
        call("wv_tuning_set", """{"indexRate":0.5}""")
        assertEquals("没点名的不动", 35, phone.tuning.pro.cents)
        assertEquals(12.0, call("wv_tuning_set", """{"pitch":12}""").number("tuning", "pitchFine"), 0.0)
        assertEquals(12 to 0, phone.tuning.pitch to phone.tuning.pro.cents)
        call("wv_tuning_set", """{"pitch":3,"pitchFine":-4.6}""")
        assertEquals("两个都写，听细的", -4.6f, phone.tuning.tone, 1e-6f)
        val said = call("wv_tuning_set", """{"pitchFine":30.02}""")
        assertEquals(24f, phone.tuning.tone, 0f)
        assertEquals(listOf("pitchFine"), (said["adjusted"] as List<*>).map { (it as Map<*, *>)["field"] })
        call("wv_tuning_set", """{"pitchFine":7.33}""")
        assertEquals("不在格上的就近", 7.35f, phone.tuning.tone, 1e-6f)
    }

    @Test fun aVoiceCanHaveItsOwnPitchModel() {
        for (by in PitchBy.entries) {
            assertEquals(by.key, call("wv_tuning_set", """{"f0Method":"${by.key}"}""").at("tuning", "f0Method"))
            assertEquals(by, phone.tuning.pro.pitchBy)
        }
        assertEquals("换算法不算动过音调", false, phone.pitchPicked)
        for (bad in listOf("\"crepe\"", "\"RMVPE\"", "1", "null")) assertEquals(McpNo.ARGUMENT, refused("wv_tuning_set", """{"f0Method":$bad}""").code)
        assertEquals(PitchBy.ASTRAF0, phone.tuning.pro.pitchBy)
    }

    /** T-236：四根细杆各动各的，出了范围的收回来并说清楚；没起作用要说为什么。 */
    @Test fun eachProsodyKnobMovesAlone() {
        val first = call("wv_tuning_set", """{"prosodyPro":{"tailLift":0.75}}""")
        assertEquals("句尾不用知道说话人多高", "active", first["prosodyState"])
        val second = call("wv_tuning_set", """{"prosodyPro":{"targetRefHz":260}}""")
        assertEquals(Prosody(tailLift = 0.75f, targetHz = 260f), phone.tuning.pro.prosody)
        assertTrue((second["notes"] as List<*>).any { "compressRatio" in it as String })
        val third = call("wv_tuning_set", """{"prosodyPro":{"rangeScale":1.4,"compressRatio":0.3}}""")
        assertEquals(Prosody(1.4f, 0.75f, 260f, 0.3f), phone.tuning.pro.prosody)
        assertEquals("needs_voice_profile", third["prosodyState"])
        assertTrue((third["notes"] as List<*>).any { "录过自己的音高" in it as String })
        assertEquals(listOf(1.4, 0.75, 260.0, 0.3), listOf("rangeScale", "tailLift", "targetRefHz", "compressRatio").map { call("wv_status").number("tuning", "prosodyPro", it) })

        val wild = call("wv_tuning_set", """{"prosodyPro":{"rangeScale":9,"tailLift":-9,"targetRefHz":20,"compressRatio":2}}""")
        assertEquals(Prosody(2f, -1.5f, 70f, 1f), phone.tuning.pro.prosody)
        assertEquals(listOf("rangeScale", "tailLift", "targetRefHz", "compressRatio").map { "prosodyPro.$it" }, (wild["adjusted"] as List<*>).map { (it as Map<*, *>)["field"] })
        assertEquals("0 就是不要目标", emptyList<Any?>(), call("wv_tuning_set", """{"prosodyPro":{"targetRefHz":0}}""")["adjusted"])
        assertEquals(0f, phone.tuning.pro.prosody.targetHz, 0f)
        val was = phone.tuning
        for (bad in listOf("{}", """{"range":1}""", """{"tailLift":"高一点"}""", "1")) assertEquals(bad, McpNo.ARGUMENT, refused("wv_tuning_set", """{"pitch":3,"prosodyPro":$bad}""").code)
        assertEquals(was, phone.tuning)

        // 整份交回去一样都不变。
        assertEquals(emptyList<Any?>(), call("wv_tuning_set", McpJson.write((call("wv_status")["tuning"] as Map<*, *>).filterKeys { it != "vitality" }))["adjusted"])
        assertEquals(was, phone.tuning.copy(formantExact = was.formantExact))
        call("wv_tuning_set", """{"prosodyPro":{"rangeScale":1.5}}""")
        val again = McpArgs(McpJson.read("""{"vitality":{"preset":"girl"},"prosodyPro":{"tailLift":1}}""") as Map<*, *>)
        val line = checkNotNull(McpTools.named("wv_tuning_set")).run(McpCall(desk, again, grant) { grant }).say
        assertEquals("换一档就从头来，同一次里点了名的算数", Prosody(tailLift = 1f), phone.tuning.pro.prosody)
        assertTrue("记录里说的是改完的样子：$line", "韵律 ${VoicePro(prosody = Prosody(tailLift = 1f)).say()}" in line && "起伏 ×" !in line)
    }

    /** 一份里有一处看不懂，别的也不做：不留下改了一半的声音。 */
    @Test fun oneBadArgumentStopsTheWholeCall() {
        val was = phone.tuning
        for (bad in listOf("""{"pitch":12,"formnt":1}""", """{"pitch":"12"}""", """{"pitch":12,"vitality":{"preset":"loud"}}""", """{"pitch":12,"vitality":{}}""", """{"pitch":true}""", "{}", """{"pitch":null}""")) {
            assertEquals(bad, McpNo.ARGUMENT, refused("wv_tuning_set", bad).code)
        }
        for (bad in listOf("""{"preset":"clear","scene":"m2f"}""", """{"eq":{"bands":[{"gainDb":3}]}}""", """{"eq":{"on":true,"bands":[]}}""", """{"eq":{"bands":[{"band":1,"gainDb":3},{"band":1,"gainDb":2}]}}""",
            """{"master":true,"eq":{"bands":[{"band":1,"gainDb":3},{"hz":900}]}}""", """{"master":true,"eq":{"bands":[{"band":7,"hz":9000}]}}""", """{"preset":"near","eq":{"bands":[{"band":6,"gainDb":2}]}}""",
            """{"eq":{"bands":[{"hz":900,"type":"notch"}]}}""", """{"eq":{"bands":[${List(11) { """{"hz":900}""" }.joinToString(",")}]}}""", """{"exciter":{}}""", """{"exciter":{"wet":5}}""", """{"reverb":5}""", """{"reverb":{}}""", """{"preset":"loud"}""")) {
            assertEquals(bad, McpNo.ARGUMENT, refused("wv_rack_apply", bad).code)
        }
        assertEquals(was, phone.tuning)
        assertEquals(emptyList<String>(), phone.did)
    }

    /** 活力档会带着共振峰一起换；同一次里点了名的共振峰要算数。 */
    @Test fun aNamedNumberWinsOverThePresetItCameWith() {
        val after = call("wv_tuning_set", """{"vitality":{"preset":"girl"},"formant":0.3}""")
        assertEquals(80, phone.tuning.vitality)
        assertEquals(0.3f, phone.tuning.formant, 0f)
        assertEquals("needs_voice_profile", after["vitalityState"])
        assertTrue("没有声纹时照实说不起作用", (after["notes"] as List<*>).isNotEmpty())
        call("wv_tuning_set", """{"vitality":{"preset":"off"}}""")
        assertEquals(0, phone.tuning.vitality)
    }

    @Test fun aVoiceThatCannotUseASettingSaysSo() {
        assertEquals("b", call("wv_voice_select", """{"roleId":"b"}""").at("voice", "roleId"))
        assertEquals(2, (call("wv_tuning_set", """{"pitch":3,"protect":0.2}""")["notes"] as List<*>).size)
        assertEquals(McpNo.MISSING, refused("wv_voice_select", """{"roleId":"没有这个"}""").code)
        assertEquals("b", phone.voice?.id)
        phone.voice = null
        assertEquals(McpNo.MISSING, refused("wv_tuning_set", """{"pitch":3}""").code)
    }

    @Test fun choosingTheSameVoiceAgainDoesNothing() {
        call("wv_voice_select", """{"roleId":"a"}""")
        assertEquals(emptyList<String>(), phone.did)
    }

    @Test fun rackDetailsLandOnTopOfThePreset() {
        call("wv_rack_apply", """{"preset":"near","master":true,"reverb":{"on":true,"wetPercent":12},"gate":{"on":true,"thresholdDb":-48}}""")
        val expected = RackPreset.NEAR.on(com.rvc.app.EchidnaRack.Params()).copy(masterEnabled = true, reverbOn = true, reverbWetPercent = 12f, gateOn = true, gateThresholdDb = -48f)
        assertEquals(expected, phone.tuning.rack)
    }

    /** 写出来的机架原样交回去，一样都不变：AI 看一眼、改一个数、整份交回来是常事。 */
    @Test fun whatStatusSaysCanBeHandedStraightBack() {
        call("wv_rack_apply", """{"preset":"clear","master":true,"gate":{"on":true,"thresholdDb":-50},"micLowCut":{"on":true,"hz":45},"highpass":{"on":true,"hz":90}}""")
        val was = phone.tuning.rack.split()
        val said = call("wv_status")["rack"] as Map<*, *>
        val after = call("wv_rack_apply", McpJson.write(said))
        assertEquals(emptyList<Any?>(), after["adjusted"])
        assertEquals(was, phone.tuning.rack.split())
    }

    /** 手上拖到挨着邻居的地方，频率会带小数：看一眼再交回来，还是那个数，五个点也还拖得动。 */
    @Test fun aBandDraggedAgainstItsNeighbourSurvivesTheRoundTrip() {
        val dragged = EqLimits.set(EqLimits.set(phone.tuning.rack, 0, hz = 220f, gainDb = 2.5f), 1, hz = 180f)
        assertEquals(246.4f, dragged.eqHz[1], 1e-3f)
        phone.tuning = phone.tuning.copy(rack = dragged)
        val back = call("wv_rack_apply", """{"eq":${McpJson.write(call("wv_status").at("rack", "eq"))}}""")
        assertEquals(emptyList<Any?>(), back["adjusted"])
        assertEquals(dragged.split(), phone.tuning.rack.split())
        call("wv_rack_apply", """{"eq":{"bands":[{"band":5,"gainDb":-1.25}]}}""")
        assertNull(phone.tuning.rack.pro)
        assertEquals(dragged.eqHz to -1.25f, phone.tuning.rack.eqHz to phone.tuning.rack.eqGains[4])
    }

    /** 激励混 0% 等于没开：别的也都关着，就还是「不加工」。 */
    @Test fun anExciterThatMixesNothingIsNotProcessing() {
        phone.tuning = phone.tuning.copy(rack = EchidnaRack.Params(masterEnabled = true, highpassOn = false))
        assertEquals("不加工", call("wv_rack_apply", """{"exciter":{"on":true,"mix":0}}""")["rackName"])
        assertEquals("自定义", call("wv_rack_apply", """{"exciter":{"mix":5}}""")["rackName"])
    }

    @Test fun fourBandsCanMovePastWhereTheirNeighboursWere() {
        call("wv_rack_apply", """{"eq":{"on":true,"bands":[{"band":1,"hz":210},{"band":2,"hz":640},{"band":3,"hz":1700}]}}""")
        assertEquals(listOf(210f, 640f, 1700f), phone.tuning.rack.eqHz.take(3))
        call("wv_rack_apply", """{"eq":{"bands":[{"band":3,"hz":700},{"band":2,"hz":250},{"band":1,"hz":60}]}}""")
        assertEquals(listOf(60f, 250f, 700f), phone.tuning.rack.eqHz.take(3))
        assertNull("都还在页面上拖得动的范围里", phone.tuning.rack.pro)
        val crowded = call("wv_rack_apply", """{"eq":{"bands":[{"band":1,"hz":220},{"band":2,"hz":180}]}}""")
        assertEquals("页面上摆不下也照要的来，并说清楚", listOf(220f, 180f, 700f, 3_000f, 8_000f), phone.tuning.rack.bands().map { it.hz })
        assertEquals(emptyList<Any?>(), crowded["adjusted"])
        assertTrue((crowded["notes"] as List<*>).any { "只能看" in it as String })
    }

    /** T-236：十段、搁架、激励、软拐弯一次写全。 */
    @Test fun aWholeEqualizerCanBeWrittenAtOnce() {
        val bands = List(10) { """{"hz":${100 * (it + 1)},"gainDb":${it - 5},"q":1.55}""" }.toMutableList()
        bands[0] = """{"hz":60,"gainDb":2.5,"q":0.7,"type":"lowshelf"}"""
        bands[9] = """{"hz":9000,"gainDb":20,"type":"highshelf"}"""
        val said = call("wv_rack_apply", """{"master":true,"eq":{"on":true,"bands":[${bands.joinToString(",")}]},"exciter":{"freqHz":5200,"drive":35},"compressor":{"on":true,"kneeDb":9.5}}""")
        val pro = checkNotNull(phone.tuning.rack.pro)
        assertEquals(10, pro.bands.size)
        assertEquals(Band(60f, 2.5f, 0.7f, BandShape.LOW_SHELF), pro.bands.first())
        assertEquals("超过 12 dB 收回来；没写的窄度是 0.9", Band(9_000f, 12f, 0.9f, BandShape.HIGH_SHELF), pro.bands.last())
        assertEquals(listOf("eq.bands[9].gainDb"), (said["adjusted"] as List<*>).map { (it as Map<*, *>)["field"] })
        assertEquals("没写混多少就用默认的", Exciter(5_200f, 35f, 20f) to 9.5f, pro.exciter to pro.kneeDb)
        assertEquals("自定义", said["rackName"])

        // 看一眼再整份交回来，一样都不变；手机上自己换过一套以后再交回来，也还是这一份。
        val was = phone.tuning.rack.split()
        val face = McpJson.write(call("wv_status")["rack"])
        for (now in listOf(was, RackPreset.LIVE.on(was))) {
            phone.tuning = phone.tuning.copy(rack = now)
            assertEquals(emptyList<Any?>(), call("wv_rack_apply", face)["adjusted"])
            val back = phone.tuning.rack.split()
            assertEquals(was, back.copy(eqGains = was.eqGains, eqHz = was.eqHz, eqQ = was.eqQ))
            assertEquals("停着的那五段是手机上最后用的：去掉十段以后回到它", now.eqGains, back.eqGains)
            assertEquals(face, McpJson.write(call("wv_status")["rack"]))
        }
    }

    @Test fun oneBandOfTenCanBeTouchedAlone() {
        call("wv_rack_apply", """{"eq":{"on":true,"bands":[{"hz":80,"gainDb":1,"type":"lowshelf"},{"hz":900,"gainDb":-2,"q":3}]}}""")
        call("wv_rack_apply", """{"eq":{"bands":[{"band":3,"hz":5000,"gainDb":4},{"band":2,"q":6},{"band":1,"gainDb":-1}]}}""")
        assertEquals("改两段、往后加一段，没写的都留着", listOf(Band(80f, -1f, 0.9f, BandShape.LOW_SHELF), Band(900f, -2f, 6f), Band(5_000f, 4f, 0.9f)), phone.tuning.rack.proBands)
        val off = call("wv_rack_apply", """{"master":true,"eq":{"on":false,"bands":[{"band":1,"gainDb":0}]},"exciter":{"on":true}}""")
        assertTrue("写了又没打开，说一声", (off["notes"] as List<*>).any { "eq.on" in it as String })
        assertEquals(Exciter(), phone.tuning.rack.pro?.exciter)
        call("wv_rack_apply", """{"exciter":{"mix":7}}""")
        assertEquals("只改一样，别的留着", Exciter(mix = 7f), phone.tuning.rack.pro?.exciter)
        call("wv_rack_apply", """{"exciter":{"on":false,"drive":90}}""")
        assertNull(phone.tuning.rack.pro?.exciter)
        call("wv_rack_apply", """{"air":"soft"}""")
        assertNull("空气感配的是五段均衡", phone.tuning.rack.pro)
        call("wv_rack_apply", """{"preset":"clear","eq":{"bands":[{"band":6,"hz":12000,"gainDb":1}]}}""")
        assertEquals("先换预设，再接着往后加", RackPreset.CLEAR.on(phone.tuning.rack).bands() + Band(12_000f, 1f, 0.9f), phone.tuning.rack.proBands)
    }

    @Test fun aSceneAlsoMovesTheVoiceSoItNeedsBothRights() {
        grant = grant.copy(scopes = setOf(McpScope.RACK))
        assertEquals(McpNo.DENIED, refused("wv_rack_apply", """{"scene":"m2f"}""").code)
        val fields = (checkNotNull(McpTools.named("wv_rack_apply")).card(grant.scopes)["inputSchema"] as Map<*, *>)["properties"] as Map<*, *>
        assertFalse("没给的权限，表里也不提", "scene" in fields)
        call("wv_rack_apply", """{"preset":"radio"}""")
        assertEquals(listOf("preset radio"), phone.did)
    }

    /** 排队的时候用户按了断开，或者收回了权限：轮到它也不做。 */
    @Test fun aWriteThatWaitedTooLongIsDropped() {
        desk.before = { grant = grant.copy(epoch = "e2") }
        assertEquals(McpNo.CLOSED, refused("wv_tuning_set", """{"pitch":5}""").code)
        desk.before = { grant = grant.copy(open = false) }
        assertEquals(McpNo.CLOSED, refused("wv_rack_apply", """{"master":true}""").code)
        assertEquals(emptyList<String>(), phone.did)
        grant = grant.copy(open = true)
        desk.before = { grant = grant.copy(epoch = "e3", scopes = emptySet()) }
        assertEquals("看状态排队时被收回权限，也不给看", McpNo.CLOSED, refused("wv_status").code)
    }

    /** 免夹嗓换档会带着机架一起换，关掉时机架也会回去：没给机架那一项就不换。只拖强度不动机架。 */
    @Test fun aPresetThatMovesTheRackNeedsTheRackRightToo() {
        grant = grant.copy(scopes = setOf(McpScope.VOICE))
        for (asked in listOf("""{"vitality":{"preset":"girl"}}""", """{"vitality":{"preset":"off"},"pitch":3}""", """{"vitality":{"strength":0}}""")) {
            val no = refused("wv_tuning_set", asked)
            assertEquals(asked, listOf(McpNo.DENIED, "rack.write"), listOf(no.code, no.more["scope"]))
        }
        assertEquals(emptyList<String>(), phone.did)
        call("wv_tuning_set", """{"vitality":{"strength":40}}""")
        assertEquals(40, phone.tuning.vitality)
    }

    @Test fun startingComesLastAndOnlyWhenTheRestWorked() {
        call("wv_engine_control", """{"running":true,"f0":"fcpe","streamEar":true,"earbackVolume":40}""")
        assertEquals(listOf("f0 fcpe", "start"), phone.did)
        assertEquals(F0Core.FCPE, phone.f0)
        assertEquals(StreamEarMode.LIVE, phone.ear)
        assertEquals(40, phone.volume)
        val half = call("wv_engine_control", """{"f0":"auto","earbackVolume":50}""")
        assertEquals("变声中不换算法，音量照改", listOf("earbackVolume"), half["done"])
        assertEquals("f0", half.at("refused", 0, "field"))
        phone.did.clear()
        call("wv_engine_control", """{"running":false,"f0":"auto"}""")
        assertEquals("要停就先停，停了才能换", listOf("stop", "f0 null"), phone.did)
        phone.earReady = false
        phone.did.clear()
        assertEquals("该换的没换成，就先不开", McpNo.CANNOT, refused("wv_engine_control", """{"running":true,"streamEar":true}""").code)
        assertEquals(emptyList<String>(), phone.did)
    }

    @Test fun aRefusedStartExplainsItself() {
        phone.startRefusal = "系统不许在后台打开麦克风"
        val no = refused("wv_engine_control", """{"running":true}""")
        assertEquals(McpNo.CANNOT, no.code)
        assertTrue(no.say.contains("后台"))
    }

    @Test fun aRecipeGoesRoundAndBack() {
        call("wv_tuning_set", """{"pitch":7,"formant":0.4}""")
        call("wv_rack_apply", """{"preset":"near","master":true}""")
        val code = call("wv_recipe", """{"action":"export"}""")["code"] as String
        val mine = phone.tuning
        call("wv_tuning_set", """{"pitch":0,"formant":0}""")
        phone.did.clear()
        val seen = call("wv_recipe", """{"action":"preview","code":"$code"}""")
        assertTrue("看得出会改什么", (seen["rows"] as List<*>).any { (it as Map<*, *>)["changes"] == true })
        assertEquals("只是看看，不动手", emptyList<String>(), phone.did)
        call("wv_recipe", """{"action":"apply","code":"$code"}""")
        assertEquals(mine.pitch, phone.tuning.pitch)
        assertEquals(mine.formant, phone.tuning.formant, 1e-3f)
    }

    @Test fun aRecipeThatOnlyHalfFitsAsksFirst() {
        call("wv_tuning_set", """{"pitch":7}""")
        val code = call("wv_recipe", """{"action":"export"}""")["code"] as String
        call("wv_tuning_set", """{"pitch":0}""")
        call("wv_voice_select", """{"roleId":"b"}""")
        phone.did.clear()
        assertEquals(McpNo.CANNOT, refused("wv_recipe", """{"action":"apply","code":"$code"}""").code)
        assertEquals(emptyList<String>(), phone.did)
        assertEquals(true, call("wv_recipe", """{"action":"apply","code":"$code","allowPartial":true}""")["partial"])
        phone.recipeOpen = true
        assertEquals("用户正在手机上看配方，不抢", McpNo.BUSY, refused("wv_recipe", """{"action":"apply","code":"$code","allowPartial":true}""").code)
        for (bad in listOf("""{"action":"preview"}""", """{"action":"preview","code":"WV1.坏的"}""", """{"action":"wipe"}""", "{}")) assertEquals(bad, McpNo.ARGUMENT, refused("wv_recipe", bad).code)
    }

    @Test fun readingARecipeDoesNotAllowWearingIt() {
        val code = call("wv_recipe", """{"action":"export"}""")["code"] as String
        grant = grant.copy(scopes = setOf(McpScope.RECIPE_READ))
        call("wv_recipe", """{"action":"preview","code":"$code"}""")
        assertEquals(McpNo.DENIED, refused("wv_recipe", """{"action":"apply","code":"$code"}""").code)
        grant = grant.copy(scopes = setOf(McpScope.RECIPE_WRITE))
        assertEquals(McpNo.DENIED, refused("wv_recipe", """{"action":"export"}""").code)
    }

    @Test fun theCatalogListsWhatIsReallyThere() {
        val all = call("wv_catalog")
        assertEquals(listOf("a", "b"), (all["voices"] as List<*>).map { (it as Map<*, *>)["roleId"] })
        assertEquals(true, all.at("voices", 0, "current"))
        assertEquals(40_000L, all.at("voices", 0, "sampleRate"))
        assertNull("没有参考音高就是没有", all.at("voices", 1, "reference", "hz"))
        assertEquals(listOf("auto" to true, "rmvpe" to true, "fcpe" to false, "astraf0" to false), (all.at("engines", "f0") as List<*>).map { (it as Map<*, *>)["id"] to it["installed"] })
        assertEquals(setOf("rack"), call("wv_catalog", """{"only":["rack"]}""").keys)
        assertEquals(McpNo.ARGUMENT, refused("wv_catalog", """{"only":["files"]}""").code)
    }

    /** 报告本来就擦过；万一哪一行带上了配对码，出门前还有一道。 */
    @Test fun theReportLeavesWithoutSecrets() {
        assertNull(call("wv_telemetry")["report"])
        val key = McpKey.fresh().secret
        phone.report = "第一行\n码 $key\n/storage/emulated/0/Music/我的声音.pth\n最后一行"
        val said = call("wv_telemetry", """{"full":true}""")["report"] as String
        assertTrue(said.startsWith("第一行") && said.endsWith("最后一行"))
        assertFalse(key in said || "Music" in said)
    }

    @Test fun stoppingNeedsNoPermission() {
        phone.engine = EngineMode.PREVIEW
        grant = grant.copy(scopes = emptySet())
        assertEquals(listOf(McpTools.STOP), McpTools.all.filter { it.seenWith(grant.scopes) }.map { it.name })
        assertEquals(true, call(McpTools.STOP)["silent"])
        assertEquals(1, desk.halts)
        assertFalse(phone.live || phone.ears.on)
    }
}
