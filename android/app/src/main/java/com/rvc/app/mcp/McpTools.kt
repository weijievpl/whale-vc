/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.EchidnaRack
import com.rvc.app.EchidnaRackPresets
import com.rvc.app.ReportScrub
import com.rvc.app.ReportText
import com.rvc.app.audio.Recipe
import com.rvc.app.audio.RecipeCode
import com.rvc.app.audio.RecipeFit
import com.rvc.app.audio.RecipeRow
import com.rvc.app.audio.Prosody
import com.rvc.app.audio.Tuning
import com.rvc.app.audio.VoicePro
import com.rvc.app.nativeengine.PitchBy
import com.rvc.app.nativeengine.WarmShelf
import com.rvc.app.mcp.McpSchema.flag
import com.rvc.app.mcp.McpSchema.given
import com.rvc.app.mcp.McpSchema.list
import com.rvc.app.mcp.McpSchema.maybe
import com.rvc.app.mcp.McpSchema.plain
import com.rvc.app.mcp.McpSchema.table
import com.rvc.app.mcp.McpSchema.text
import com.rvc.app.mcp.McpSchema.whole
import com.rvc.app.mcp.McpSchema.word
import com.rvc.app.rack.Band
import com.rvc.app.rack.Exciter
import com.rvc.app.rack.ProLimits
import com.rvc.app.rack.PostRackUnfit
import com.rvc.app.rack.RackKnob
import com.rvc.app.rack.RackKnobs
import com.rvc.app.rack.RackPreset
import com.rvc.app.rack.bands
import com.rvc.app.rack.withBands
import com.rvc.app.rack.withPro
import java.util.concurrent.atomic.AtomicReference

/** 这一刻给了对方什么。[epoch] 一变，之前排着队的都作废。 */
internal data class McpGrant(val open: Boolean, val epoch: String, val scopes: Set<McpScope>)

/**
 * 一扇门给出去的权限，开一次门一份（纯 JVM）。关了就一直是关着的：旧门里还没说完的请求，拿不到新门的权限。
 * 哪条线程都能叫，不等锁。
 */
internal class McpPass(scopes: Set<McpScope>, private val stamp: () -> String) {
    private val now = AtomicReference(McpGrant(open = true, epoch = stamp(), scopes = scopes))
    fun grant(): McpGrant = now.get()

    /** 排着队还没做的都作废；之后再来的照做。 */
    fun cut() {
        now.updateAndGet { it.copy(epoch = stamp()) }
    }

    fun allow(scopes: Set<McpScope>) {
        now.updateAndGet { it.copy(epoch = stamp(), scopes = scopes) }
    }

    fun shut() {
        now.updateAndGet { it.copy(open = false, epoch = stamp()) }
    }
}

/**
 * 一次调用。要改东西的都从 [write] 走：轮到它的那一刻再看一遍还准不准，排队时用户按了停就不做了；看状态也一样。
 * [cut] 让排着队的都作废，急停用。
 */
internal class McpCall(val desk: McpDesk, val args: McpArgs, private val first: McpGrant, val cut: () -> Unit = {}, private val grant: () -> McpGrant) {
    val scopes: Set<McpScope> get() = first.scopes

    fun need(scope: McpScope) {
        if (scope !in first.scopes) throw denied(scope)
    }

    fun now(): PhoneNow = look { it.now() }

    /** 看手机上的一样东西。轮到它时再核一遍：排队时收回了权限，就不给看了。 */
    fun <T> look(work: (McpPhone) -> T): T = desk.onMain { phone ->
        still()
        work(phone)
    }

    /** 动手之前再看一眼还准不准。返回这次连接的编号。 */
    fun still(): String {
        val now = grant()
        if (!now.open || now.epoch != first.epoch) throw McpNo(McpNo.CLOSED, "手机上已经停下、断开或者改过权限了，这一步没有做")
        return now.epoch
    }

    /** 动现在这个音色的调音：先把它原来的样子存进档案，再动手。没做成、或者做完什么都没变，就不留那一笔。 */
    fun <T> retune(scope: McpScope, say: String, work: (McpPhone) -> T): T {
        need(scope)
        val book = desk.room.book
        return book.alone {
            val was = now()
            val voice = was.voice ?: return@alone write(scope) { phone ->
                if (phone.now().voice != null) throw moved()
                work(phone)
            }
            val past = book.touch(say, still(), PastTuning(voice.id, voice.name, was.tuning))
            var after: Tuning? = was.tuning
            try {
                write(scope) { phone ->
                    // 留退路到动手之间，用户自己换了音色或者动了参数：记下的那一笔就对不上了。
                    phone.now().let { if (it.voice?.id != voice.id || it.tuning != was.tuning) throw moved() }
                    // 动到一半出了错，就当变过了：宁可多留一笔退路。
                    after = null
                    work(phone).also { after = phone.now().takeIf { it.voice?.id == voice.id }?.tuning }
                }
            } finally {
                book.settle(voice.id, after, past)
            }
        }
    }

    /** 这一刻的权限和编号；做完一件事以后再看一眼用。 */
    fun grantNow(): McpGrant = grant()

    fun <T> write(scope: McpScope, work: (McpPhone) -> T): T {
        need(scope)
        return desk.onMain { phone ->
            still()
            work(phone)
        }
    }

    companion object {
        fun moved() = McpNo(McpNo.BUSY, "用户刚才在手机上换了音色或者动了参数，这一步没有做。先看看现在的样子，再试一次")

        fun denied(scope: McpScope) = McpNo(
            McpNo.DENIED, "手机上没有允许「${scope.title}」。请用户在 设置 → AI 连接 里打开它，再试一次", mapOf("scope" to scope.key),
        )
    }
}

/** 做完了。[data] 给对方，[say] 记在手机的「最近操作」里：只写做了什么，不写配方码和编号。 */
internal class McpDone(val data: Map<String, Any?>, val say: String)

internal class McpTool(
    val name: String,
    val title: String,
    val about: String,
    /** 有其中一样就看得到它；空的 = 连上就能用。 */
    val scopes: Set<McpScope>,
    val reads: Boolean,
    /** 同样的话说两遍，和说一遍一样。 */
    private val again: Boolean = true,
    /** 会删东西，或者整份换掉。 */
    private val destroys: Boolean = false,
    /** 会去网上问。 */
    private val outward: Boolean = false,
    private val output: Map<String, Any?>,
    private val input: (Set<McpScope>) -> Map<String, Any?>,
    val run: (McpCall) -> McpDone,
) {
    fun seenWith(granted: Set<McpScope>): Boolean = scopes.isEmpty() || scopes.any { it in granted }

    fun card(granted: Set<McpScope>): Map<String, Any?> = linkedMapOf(
        "name" to name, "title" to title, "description" to about, "inputSchema" to input(granted), "outputSchema" to output,
        "annotations" to linkedMapOf("readOnlyHint" to reads, "destructiveHint" to destroys, "idempotentHint" to again, "openWorldHint" to outward),
    )
}

/** T-234：九个工具，T-235 又加三个（[McpStudio]），T-237 加上搜音色、装音色（[McpModels]）和改名字、头像（[McpRoles]）。参数先全部看懂、收进范围，再一次换上；看不懂的整个不做。 */
internal object McpTools {
    const val STOP = "wv_emergency_stop"
    private const val ROLE_CHARS = 200
    private const val GIST_BYTES = 48 * 1024

    private val tuned = given(
        *McpFaces.tuningFields.map { (name, schema) -> name to plain(schema.getValue("type") as String, name) }.toTypedArray(),
        need = McpFaces.tuningFields.map { it.first },
    )
    private val racked = plain("object", "和 wv_rack_apply 的参数同一种写法")
    private val moved = list(plain("object", "field、asked、used"), "超出范围、被收回来的参数")
    private val notes = list(plain("string", "一句话"), "要留意的事")

    private val status = McpTool(
        "wv_status", "看状态", "现在用的音色、变声开没开、耳返、音高算法、全部人声参数和机架。改东西之前先看一眼",
        setOf(McpScope.STATUS), reads = true,
        output = given(
            "epoch" to plain("string", "这次连接的编号。急停、断开、重置配对码、改权限以后会变"), "voice" to maybe("object", "现在的音色"),
            "engine" to plain("object", "state：off、starting、running、stopping、failed"), "tuning" to tuned, "rack" to racked,
            need = listOf("epoch", "voice", "engine", "tuning", "rack"),
        ),
        input = { table() },
    ) { call ->
        call.args.only()
        McpDone(McpFaces.status(call.desk, call.now(), call.grantNow()), "看了状态")
    }

    private val telemetry = McpTool(
        "wv_telemetry", "看诊断报告", "延迟、卡顿、启动用时这些。默认只给几个常看的数，full 写 true 才给整份报告。报告已经擦掉能认出人和手机的内容",
        setOf(McpScope.STATUS), reads = true,
        output = given("summary" to plain("object", "常看的几个数"), "report" to maybe("string", "整份报告"), need = listOf("summary")),
        input = { table("full" to flag("要不要整份报告")) },
    ) { call ->
        val full = call.args.only("full").flag("full") == true
        val summary = call.desk.aside { it.gist() }
        val report = if (full) call.desk.aside { it.report() }.let(ReportScrub::clean).let { ReportText.fit(it, GIST_BYTES) } else null
        McpDone(linkedMapOf("summary" to summary, "report" to report), if (full) "看了诊断报告" else "看了几个读数")
    }

    private val sections = listOf("voices", "rack", "engines")
    private val catalog = McpTool(
        "wv_catalog", "看音色和预设", "装了哪些音色（换音色要用它们的 roleId）、有哪些机架预设和场景、手机里有哪些音高算法",
        setOf(McpScope.CATALOG), reads = true,
        output = given(
            "voices" to list(plain("object", "roleId、name、sampleRate、hasIndex、pitched、reference、usable；调色调出来的还有 blendRecipe"), "装着的音色"),
            "rack" to plain("object", "presets、scenes、airs、vitality"), "engines" to plain("object", "f0、streamEar"),
        ),
        input = { table("only" to list(word(sections, "哪一部分"), "只看这几部分，不写就全给", sections.size)) },
    ) { call ->
        val asked = call.args.only("only").words("only", sections) ?: sections
        val now = call.now()
        val data = linkedMapOf<String, Any?>()
        if ("voices" in asked) data["voices"] = call.desk.aside { it.shelf() }.map { item ->
            McpFaces.voice(item.voice).orEmpty() + linkedMapOf(
                "sampleRate" to item.sampleRate, "current" to (item.voice.id == now.voice?.id),
                "reference" to linkedMapOf("hz" to item.referenceHz, "from" to item.referenceFrom),
                "usable" to (item.trouble == null), "problem" to item.trouble,
            ) + item.blend?.let { mapOf("blendRecipe" to BlendFace.sources(it)) }.orEmpty()
        }
        if ("rack" in asked) data["rack"] = linkedMapOf(
            "presets" to McpFaces.presets.map { (id, it) -> linkedMapOf("id" to id, "title" to it.title, "about" to it.purpose) },
            "scenes" to McpFaces.scenes.map { (id, it) -> linkedMapOf("id" to id, "title" to it.title, "about" to it.subtitle, "changesVoiceToo" to (it.voice != null)) },
            "airs" to McpFaces.airs.map { (id, it) -> linkedMapOf("id" to id, "title" to it.title, "about" to it.note) },
            "vitality" to McpFaces.vitalities.map { (id, it) -> linkedMapOf("id" to id, "title" to it.title, "strength" to it.strength, "formant" to it.formant) },
        )
        if ("engines" in asked) {
            val ready = call.desk.aside { it.f0OnHand() }
            data["engines"] = linkedMapOf(
                "f0" to (listOf(linkedMapOf<String, Any?>("id" to McpFaces.AUTO, "name" to "自动", "installed" to ready.isNotEmpty())) +
                    McpFaces.cores.map { (id, it) -> linkedMapOf<String, Any?>("id" to id, "name" to it.label, "installed" to (it in ready)) }),
                "streamEar" to linkedMapOf("installed" to now.earReady),
            )
        }
        McpDone(data, "看了音色和预设")
    }

    private val voice = McpTool(
        "wv_voice_select", "换音色", "换成 roleId 这个音色，它自己的参数和机架也一起换上。正在变声也不用停",
        setOf(McpScope.VOICE), reads = false,
        output = given("voice" to plain("object", "换好以后的音色"), "tuning" to tuned, "rack" to racked, need = listOf("voice", "tuning", "rack")),
        input = { table("roleId" to text(ROLE_CHARS, "wv_catalog 给的 roleId"), need = listOf("roleId")) },
    ) { call ->
        val id = call.args.only("roleId").text("roleId", ROLE_CHARS) ?: throw call.args.bad("要写 roleId")
        val after = call.write(McpScope.VOICE) { phone ->
            if (phone.now().voice?.id != id) phone.wearVoice(id)?.let { throw McpNo(McpNo.MISSING, it) }
            phone.now()
        }
        McpDone(snapshot(after), "换成「${after.voice?.name.orEmpty()}」")
    }

    private val engine = McpTool(
        "wv_engine_control", "开关变声和耳返",
        "running 开始或停止实时变声；earback、earbackVolume 管耳返；f0、streamEar 换引擎，变声中不能换。开始变声要几秒，之后用 wv_status 看 engine.state",
        setOf(McpScope.ENGINE), reads = false,
        output = given(
            "done" to list(plain("string", "参数名"), "照办了的"), "refused" to list(plain("object", "field、reason"), "没照办的"),
            "engine" to plain("object", "和 wv_status 一样"), need = listOf("done", "refused", "engine"),
        ),
        input = {
            table(
                "running" to flag("true 开始变声，false 停止。开始时鲸变要正开在手机屏幕上"),
                "earback" to flag("从耳机里听变声后的自己。没接耳机时不会打开，免得啸叫"),
                "earbackVolume" to whole(0..100, "耳返音量，百分比"),
                "f0" to word(listOf(McpFaces.AUTO) + McpFaces.cores.keys, "音高算法"),
                "streamEar" to flag("流式新耳朵"),
            )
        },
    ) { call ->
        val args = call.args.only("running", "earback", "earbackVolume", "f0", "streamEar")
        val running = args.flag("running")
        val earback = args.flag("earback")
        val volume = args.whole("earbackVolume", 0..100)
        val f0 = args.word("f0", listOf(McpFaces.AUTO) + McpFaces.cores.keys)
        val ear = args.flag("streamEar")
        if (args.empty) throw args.bad("至少写一个参数")
        if (running == true) call.desk.room.ops.busy()?.let { throw it }
        val done = ArrayList<String>()
        val refused = ArrayList<Map<String, Any?>>()
        val after = call.write(McpScope.ENGINE) { phone ->
            fun tried(field: String, why: String?) {
                if (why == null) done += field else refused += linkedMapOf("field" to field, "reason" to why)
            }
            // 先停再换；要开始的话放在最后，换好了才开。
            if (running == false) tried("running", phone.run(false))
            f0?.let { tried("f0", phone.f0(McpFaces.cores[it])) }
            ear?.let { tried("streamEar", phone.streamEar(it)) }
            earback?.let { tried("earback", phone.earback(it)) }
            volume?.let { phone.earbackVolume(it); done += "earbackVolume" }
            if (running == true) tried("running", if (refused.isEmpty()) phone.run(true) else "前面有没照办的，先不开始")
            phone.now()
        }
        val face = McpFaces.status(call.desk, after, call.grantNow())
        if (done.isEmpty()) throw McpNo(McpNo.CANNOT, refused.joinToString("；") { it["reason"].toString() }, mapOf("refused" to refused))
        McpDone(
            linkedMapOf("done" to done, "refused" to refused, "adjusted" to args.adjusted, "engine" to face["engine"], "earback" to face["earback"], "f0" to face["f0"], "streamEar" to face["streamEar"]),
            listOfNotNull(
                running?.takeIf { "running" in done }?.let { if (it) "开始变声" else "停止变声" }, earback?.takeIf { "earback" in done }?.let { if (it) "开耳返" else "关耳返" },
                volume?.let { "耳返音量 $it%" }, f0?.takeIf { "f0" in done }?.let { "音高算法 ${McpFaces.cores[it]?.label ?: "自动"}" },
                ear?.takeIf { "streamEar" in done }?.let { if (it) "开流式新耳朵" else "关流式新耳朵" },
            ).joinToString("，"),
        )
    }

    private val tuning = McpTool(
        "wv_tuning_set", "调人声参数", "只改写出来的那几样，马上听得到，也会记给现在这个音色。超出范围的会收进来，并在 adjusted 里说明",
        setOf(McpScope.VOICE), reads = false,
        output = given("tuning" to tuned, "vitalityState" to plain("string", "免夹嗓现在有没有起作用"), "prosodyState" to plain("string", "prosodyPro 现在有没有起作用"), "adjusted" to moved, "notes" to notes, need = listOf("tuning", "adjusted", "notes")),
        input = { table(*McpFaces.tuningFields) },
    ) { call ->
        val args = call.args.only(*McpFaces.tuningFields.map { it.first }.toTypedArray())
        val change = TuningAsk.of(args)
        if (change.movesRack) call.need(McpScope.RACK)
        val (before, after) = call.retune(McpScope.VOICE, "调人声参数") { phone ->
            val was = phone.now()
            if (was.voice == null) throw McpNo(McpNo.MISSING, "还没选音色，先用 wv_voice_select 选一个")
            change.on(phone)
            was to phone.now()
        }
        McpDone(
            linkedMapOf(
                "voice" to McpFaces.voice(after.voice), "tuning" to McpFaces.tuning(after.tuning, after.vitality), "vitalityState" to McpFaces.lively(after.vitality), "prosodyState" to McpFaces.prosody(after.vitality),
                "rackName" to McpFaces.rackName(after.tuning.rack), "adjusted" to args.adjusted, "notes" to change.notes(after),
            ),
            change.say(before, after),
        )
    }

    private val rack = McpTool(
        "wv_rack_apply", "调机架", "换预设，或者只改写出来的那几样；先换预设再改细节。马上听得到。超出范围的会收进来，并在 adjusted 里说明",
        setOf(McpScope.RACK), reads = false,
        output = given("rackName" to plain("string", "听起来是哪一套"), "rack" to racked, "adjusted" to moved, "notes" to notes, need = listOf("rackName", "rack", "adjusted", "notes")),
        input = { granted -> table(*McpFaces.rackFields.filter { it.first != "scene" || McpScope.VOICE in granted }.toTypedArray()) },
    ) { call ->
        val args = call.args.only(*McpFaces.rackFields.map { it.first }.toTypedArray())
        val change = RackAsk.of(args)
        if (change.scene?.voice != null) call.need(McpScope.VOICE)
        val after = call.retune(McpScope.RACK, "调机架") { phone ->
            change.on(phone)
            phone.now()
        }
        McpDone(
            linkedMapOf(
                "rackName" to McpFaces.rackName(after.tuning.rack), "rack" to McpFaces.rack(after.tuning.rack), "tuning" to McpFaces.tuning(after.tuning, after.vitality),
                "adjusted" to args.adjusted, "notes" to listOfNotNull(
                    "机架总开关关着，现在听不到这些效果；要打开就写 master: true".takeIf { !after.tuning.rack.masterEnabled && change.master != false },
                    change.unheard(after.tuning.rack),
                    "均衡现在这个样子，在手机上只能看、不能拖；用户在机架页点「去掉」就回到原来的五段".takeIf { after.tuning.rack.proBands != null },
                ),
            ),
            "机架：${McpFaces.rackName(after.tuning.rack)}",
        )
    }

    private val recipe = McpTool(
        "wv_recipe", "配方码",
        "export 把现在这一整套调音写成 WV1. 开头的一串字；preview 看某一串会改什么，不动手；apply 整套换到现在这个音色上，手机上 5 秒内能撤销",
        setOf(McpScope.RECIPE_READ, McpScope.RECIPE_WRITE), reads = false,
        output = given("code" to maybe("string", "导出的配方码"), "rows" to list(plain("object", "name、now、wanted、next、changes、note"), "一样一样对照"), "partial" to plain("boolean", "有几样用不上")),
        input = { granted ->
            table(
                "action" to word(actions(granted), "做什么"), "code" to text(RecipeCode.MOST_CHARS, "配方码，preview 和 apply 要写"),
                "allowPartial" to flag("有几样在这个音色上用不了时，是不是只用能用的。默认不用"), need = listOf("action"),
            )
        },
    ) { call ->
        val args = call.args.only("action", "code", "allowPartial")
        val action = args.word("action", actions(McpScope.entries.toSet())) ?: throw args.bad("要写 action")
        val code = args.text("code", RecipeCode.MOST_CHARS)
        val some = args.flag("allowPartial") == true
        if (action != "export" && code == null) throw args.bad("要写 code")
        call.need(if (action == "apply") McpScope.RECIPE_WRITE else McpScope.RECIPE_READ)
        if (action == "export" || code == null) export(call.now()) else {
            val read = when (val it = RecipeCode.read(code)) {
                is RecipeCode.Read.No -> throw McpNo(McpNo.ARGUMENT, it.why.say)
                is RecipeCode.Read.Good -> it.recipe
            }
            if (action == "preview") {
                val now = voiced(call.now())
                McpDone(face(RecipeFit.of(read, now.tuning, now.reach)), "看了一份配方")
            } else call.retune(McpScope.RECIPE_WRITE, "用配方") { phone ->
                val now = voiced(phone.now())
                val fit = RecipeFit.of(read, now.tuning, now.reach)
                if (fit.partial && !some) throw McpNo(McpNo.CANNOT, "有几样在这个音色上用不了。只用能用的那几样，就再来一次，写上 allowPartial: true", face(fit))
                phone.recipe(code)?.let { throw McpNo(McpNo.BUSY, it) }
                McpDone(face(fit) + snapshot(phone.now()), if (fit.partial) "用上配方里能用的几项" else "用上一份配方")
            }
        }
    }

    private val stop = McpTool(
        STOP, "全部停下", "马上停止变声、关掉耳返和送往别的应用的声音，正在跑的试变声、导入也停。什么时候都能用，不用另外的权限",
        emptySet(), reads = false,
        output = given("silent" to plain("boolean", "声音已经停了"), "sending" to plain("boolean", "还在送往别的应用"), "earback" to plain("boolean", "耳返还开着"), need = listOf("silent", "sending", "earback")),
        input = { table() },
    ) { call ->
        // 先作废排着队的，再停：不然刚停下，排在后面的「开始变声」又把它打开了。
        call.cut()
        call.desk.room.bench.drop()
        call.desk.room.ops.drop("按了全部停下")
        WarmShelf.trial.drop()
        val now = call.desk.halt()
        McpDone(
            linkedMapOf("silent" to now.silent, "sending" to now.sending, "earback" to now.earback, "note" to haltNote(now)),
            "全部停下",
        )
    }

    private fun haltNote(now: PhoneHalt): String = when {
        !now.silent -> "已经让它停了，声音还没停下来，请用户看一眼手机"
        now.sending -> "声音已经停了，通道还在收尾，最多约 12 秒"
        else -> "都停了"
    }

    val all: List<McpTool> = listOf(status, telemetry, catalog, voice, engine, tuning, rack, recipe) + McpStudio.all + McpModels.all + McpBlend.tool + McpRoles.tool + stop
    fun named(name: String?): McpTool? = all.firstOrNull { it.name == name }

    private fun actions(granted: Set<McpScope>): List<String> = listOfNotNull(
        "export".takeIf { McpScope.RECIPE_READ in granted }, "preview".takeIf { McpScope.RECIPE_READ in granted }, "apply".takeIf { McpScope.RECIPE_WRITE in granted },
    )

    private fun snapshot(now: PhoneNow): Map<String, Any?> = linkedMapOf(
        "voice" to McpFaces.voice(now.voice), "tuning" to McpFaces.tuning(now.tuning, now.vitality), "rackName" to McpFaces.rackName(now.tuning.rack), "rack" to McpFaces.rack(now.tuning.rack),
    )

    private fun voiced(now: PhoneNow): PhoneNow = if (now.voice == null) throw McpNo(McpNo.MISSING, "还没选音色，先用 wv_voice_select 选一个") else now

    private fun export(at: PhoneNow): McpDone {
        val now = voiced(at)
        return try {
            val made = Recipe.of(now.tuning, RecipeFit.heardFormant(now.tuning, now.reach.autoFormant))
            McpDone(linkedMapOf("code" to RecipeCode.write(made), "rackName" to McpFaces.rackName(now.tuning.rack)), "导出了配方码")
        } catch (no: PostRackUnfit) {
            throw McpNo(McpNo.CANNOT, no.why)
        }
    }

    private fun face(fit: RecipeFit): Map<String, Any?> = linkedMapOf("partial" to fit.partial, "rows" to fit.rows.map(::row), "notes" to fit.notes)
    private fun row(it: RecipeRow): Map<String, Any?> =
        linkedMapOf("name" to it.name, "now" to it.now, "wanted" to it.wanted, "next" to it.next, "changes" to it.changes, "note" to it.note, "detail" to it.detail)
}

/** 要改的人声参数，已经收进范围；没写的是 null。 */
internal class TuningAsk private constructor(
    private val pitch: Int?, private val formant: Float?, private val index: Float?, private val protect: Float?, private val rms: Float?,
    private val look: String?, private val strength: Int?,
    /** 细到 0.05 半音的音调，拆成整半音和零头。 */
    private val fine: Pair<Int, Int>?, private val method: PitchBy?, private val prosody: ((Prosody) -> Prosody)?,
) {
    /** 换档会带着机架一起换；关掉时机架也会回到套之前。 */
    val movesRack: Boolean get() = look != null || strength == 0

    /** 先换活力档（它会带着共振峰和机架一起换），再写点名要的数：点了名的算数。 */
    fun on(phone: McpPhone) {
        if (look != null) phone.vitality(McpFaces.vitalities[look])
        if (strength != null) phone.vitality(strength)
        val now = phone.now().tuning
        val next = named(now)
        if (next != now || pitch != null || fine != null) phone.tune(next, pitchPicked = pitch != null || fine != null)
    }

    private fun named(now: Tuning): Tuning = now.copy(
        pro = VoicePro(
            cents = fine?.second ?: if (pitch != null) 0 else now.pro.cents, pitchBy = method ?: now.pro.pitchBy, prosody = prosody?.invoke(now.pro.prosody) ?: now.pro.prosody,
        ),
        pitch = fine?.first ?: pitch ?: now.pitch, index = index ?: now.index, protect = protect ?: now.protect, rms = rms ?: now.rms,
        formant = formant ?: now.formant, formantExact = now.formantExact || formant != null,
    )

    /** 只算，不动手机；次序和 [on] 一样。[bare] 是 [now] 关掉免夹嗓以后的样子，换档都从那里出发。 */
    fun over(now: Tuning, bare: Tuning): Tuning {
        val worn = when (look) {
            null -> now
            McpFaces.OFF -> bare
            else -> McpFaces.vitalities.getValue(look).let { bare.copy(formant = it.formant, formantExact = true, vitality = it.strength, rack = it.rack(bare.rack)) }
        }
        return named(if (strength == null) worn else if (strength == 0) bare else worn.copy(vitality = strength))
    }

    fun notes(now: PhoneNow): List<String> = listOfNotNull(
        "这个音色不能移调，音调、韵律和免夹嗓对它不起作用".takeIf { !now.reach.pitched && (pitch != null || fine != null || look != null || strength != null || prosody != null) },
        "这个音色没有索引文件，音色度和辅音保护对它不起作用".takeIf { !now.reach.indexed && (index != null || protect != null) },
        now.vitality.note.takeIf { now.reach.pitched && now.vitality.strength > 0 && McpFaces.lively(now.vitality) != "active" },
        "还没在手机上录过自己的音高，rangeScale 和 compressRatio 先不起作用".takeIf { prosody != null && McpFaces.prosody(now.vitality) == "needs_voice_profile" },
        "移调以后离这个音色的音域太远，rangeScale 和 compressRatio 没有生效；先对准 pitch，或者写上 targetRefHz".takeIf { prosody != null && McpFaces.prosody(now.vitality) == "pitch_too_far" },
        IDLE_TARGET.takeIf { prosody != null && idle(now.tuning) },
    )

    fun say(before: PhoneNow, after: PhoneNow): String = listOfNotNull(
        look?.let { if (it == McpFaces.OFF) "关免夹嗓" else "免夹嗓 ${McpFaces.vitalities.getValue(it).title}" }, strength?.let { "起伏强度 ${before.tuning.vitality ?: 0} → $it" },
        pitch?.takeIf { fine == null }?.let { "音调 ${signed(before.tuning.pitch ?: 0)} → ${signed(it)}" }, formant?.let { "共振峰 ${number(before.tuning.formant)} → ${number(it)}" },
        index?.let { "音色度 ${number(before.tuning.index)} → ${number(it)}" }, protect?.let { "辅音保护 ${number(before.tuning.protect)} → ${number(it)}" },
        rms?.let { "音量比 ${number(before.tuning.rms)} → ${number(it)}" }, fine?.let { (whole, cents) -> "音调 ${number(before.tuning.tone)} → ${number(whole + cents / 100f)}" },
        method?.let { "音高算法 ${label(it)}" }, // 同一次里换了活力档，韵律是从头来的，不能拿改之前的去拼。
        prosody?.let { "韵律 ${VoicePro(prosody = after.tuning.pro.prosody).say().ifEmpty { "回到默认" }}" },
    ).joinToString("，")

    private fun label(it: PitchBy) = it.core?.label ?: if (it == PitchBy.AUTO) "自动" else "跟着设置"

    private fun signed(v: Int) = if (v > 0) "+$v" else "$v"
    private fun number(v: Float) = String.format(java.util.Locale.US, "%.2f", v)

    companion object {
        const val IDLE_TARGET = "写了 targetRefHz，但 compressRatio 是 0，还听不出来"
        fun idle(t: Tuning): Boolean = t.pro.prosody.run { targetHz > 0f && compress == 0f }

        private fun prosody(from: McpArgs): (Prosody) -> Prosody {
            from.only("rangeScale", "tailLift", "targetRefHz", "compressRatio")
            if (from.empty) throw from.bad("prosodyPro 里至少写一样")
            val range = from.number("rangeScale", Prosody.RANGE, 0.01f)
            val tail = from.number("tailLift", Prosody.TAIL, 0.05f)
            // 0 是不要目标；写了又不到 70 的收到 70。
            val target = if (from.zero("targetRefHz")) 0f else from.number("targetRefHz", Prosody.TARGET_HZ, 0.5f)
            val compress = from.number("compressRatio", Prosody.COMPRESS, 0.01f)
            return { was -> Prosody(range ?: was.rangeScale, tail ?: was.tailLift, target ?: was.targetHz, compress ?: was.compress) }
        }

        fun of(args: McpArgs): TuningAsk {
            if (args.empty) throw args.bad("至少写一个参数")
            val lively = args.table("vitality")?.only("preset", "strength")
            if (lively?.empty == true) throw args.bad("vitality 里至少写一样")
            return TuningAsk(
                args.whole("pitch", -McpFaces.PITCH..McpFaces.PITCH), args.number("formant", -2f..2f, 0.01f), args.number("indexRate", 0f..1f, 0.01f),
                args.number("protect", 0f..0.5f, 0.01f), args.number("rmsMix", 0f..1f, 0.01f),
                lively?.word("preset", listOf(McpFaces.OFF) + McpFaces.vitalities.keys), lively?.whole("strength", 0..100),
                args.number("pitchFine", -McpFaces.PITCH.toFloat()..McpFaces.PITCH.toFloat(), VoicePro.STEP)?.let(VoicePro::split),
                args.word("f0Method", McpFaces.pitchBys.keys)?.let(McpFaces.pitchBys::get), args.table("prosodyPro")?.let(::prosody),
            )
        }
    }
}

private typealias RackStep = (EchidnaRack.Params) -> EchidnaRack.Params

/** 要改的机架，一样一样先看懂；真动手时一次换上。 */
internal class RackAsk private constructor(
    private val preset: RackPreset?, val scene: EchidnaRackPresets.Preset?, private val steps: List<RackStep>, val master: Boolean?,
    /** 写了均衡的哪几段。 */
    private val shaped: Boolean,
) {
    fun on(phone: McpPhone) {
        // 先算一遍：有一段写不上去就整份不做，不留下改了一半的声音。
        over(scene?.params ?: phone.now().tuning.rack)
        scene?.let { phone.scene(it) }
        preset?.let { phone.rack(it) }
        if (steps.isNotEmpty() || master != null) phone.rack(::turned)
    }

    private fun turned(live: EchidnaRack.Params): EchidnaRack.Params =
        steps.fold(live) { now, step -> step(now) }.let { if (master == null) it else it.copy(masterEnabled = master) }

    /** 只算，不动手机。场景会连人声一起改，不在这里算。 */
    fun over(live: EchidnaRack.Params): EchidnaRack.Params = turned(preset?.on(live) ?: live)

    /** 写了均衡却没打开。 */
    fun unheard(after: EchidnaRack.Params): String? =
        "均衡没有打开，写的这几段听不到；要打开就写 eq.on: true".takeIf { shaped && after.masterEnabled && !after.eqOn }

    companion object {
        fun of(args: McpArgs): RackAsk {
            if (args.empty) throw args.bad("至少写一个参数")
            val preset = args.word("preset", McpFaces.presets.keys)?.let(McpFaces.presets::get)
            val scene = args.word("scene", McpFaces.scenes.keys)?.let(McpFaces.scenes::get)
            if (preset != null && scene != null) throw args.bad("preset 和 scene 只能写一个")
            val steps = ArrayList<RackStep>()
            var shaped = false
            fun then(step: RackStep) {
                steps.add(step)
            }
            fun McpArgs.turn(name: String, knob: RackKnob) = number(name, knob.range, knob.step)?.let { to -> then { knob.set(it, to) } }
            args.word("air", McpFaces.airs.keys)?.let { McpFaces.airs[it] }?.let { air -> then { air.on(it) } }
            args.table("highpass")?.only("on", "hz")?.run {
                flag("on")?.let { on -> then { RackKnobs.highpass(it, on) } }
                turn("hz", RackKnobs.HIGHPASS)
            }
            args.table("eq")?.only("on", "bands")?.run {
                flag("on")?.let { on -> then { it.copy(eqOn = on) } }
                tables("bands", ProLimits.BANDS)?.let {
                    if (it.isEmpty()) throw bad("「eq.bands」至少写一段；只想开关均衡就只写 eq.on")
                    then(bands(it))
                    shaped = true
                }
            }
            args.table("deesser")?.only("on", "hz", "thresholdDb", "maxCutDb")?.run {
                flag("on")?.let { on -> then { it.copy(deesserOn = on) } }
                turn("hz", RackKnobs.SOFTEN_HZ)
                turn("thresholdDb", RackKnobs.SOFTEN_AT)
                turn("maxCutDb", RackKnobs.SOFTEN_MOST)
            }
            args.table("compressor")?.only("on", "thresholdDb", "ratio", "attackMs", "releaseMs", "makeupDb", "kneeDb")?.run {
                flag("on")?.let { on -> then { it.copy(compOn = on) } }
                turn("thresholdDb", RackKnobs.SQUEEZE_AT)
                turn("ratio", RackKnobs.SQUEEZE_RATIO)
                turn("attackMs", RackKnobs.SQUEEZE_ATTACK)
                turn("releaseMs", RackKnobs.SQUEEZE_RELEASE)
                turn("makeupDb", RackKnobs.SQUEEZE_LIFT)
                number("kneeDb", ProLimits.KNEE_DB, 0.1f)?.let { to -> then { it.withPro { pro -> pro.copy(kneeDb = to) } } }
            }
            args.table("exciter")?.only("on", "freqHz", "drive", "mix")?.run {
                val on = flag("on")
                val hz = number("freqHz", ProLimits.AIR_HZ, 1f)
                val drive = number("drive", ProLimits.DRIVE, 0.1f)
                val mix = number("mix", ProLimits.MIX, 0.1f)
                // 和收麦滤低频一样，关着的时候没有「先记着数」这回事。
                if (on == false) then { it.withPro { pro -> pro.copy(exciter = null) } }
                else if (!empty) then {
                    it.withPro { pro ->
                        val was = pro.exciter ?: Exciter()
                        pro.copy(exciter = Exciter(hz ?: was.hz, drive ?: was.drive, mix ?: was.mix))
                    }
                }
            }
            args.table("reverb")?.only("on", "wetPercent")?.run {
                flag("on")?.let { on -> then { it.copy(reverbOn = on) } }
                turn("wetPercent", RackKnobs.ROOM)
            }
            args.table("gate")?.only("on", "thresholdDb")?.run {
                flag("on")?.let { on -> then { it.copy(gateOn = on) } }
                turn("thresholdDb", RackKnobs.GATE)
            }
            args.table("micLowCut")?.only("on", "hz")?.run {
                val on = flag("on")
                // 关着的时候这一格就是 0，没有「先记着频率」这回事：写了频率、没写关，就是要打开。
                val to = number("hz", RackKnobs.MIC_LOW_CUT.range, RackKnobs.MIC_LOW_CUT.step)
                if (on == false) then { RackKnobs.micLowCut(it, false) }
                else if (to != null) then { RackKnobs.MIC_LOW_CUT.set(it, to) }
                else if (on == true) then { if (it.captureHz > 0f) it else RackKnobs.micLowCut(it, true) }
            }
            val master = args.flag("master")
            if (preset == null && scene == null && steps.isEmpty() && master == null) throw args.bad("至少写一个参数")
            return RackAsk(preset, scene, steps, master, shaped)
        }

        private class BandAsk(each: McpArgs) {
            val band = each.only("band", "hz", "gainDb", "q", "type").whole("band", 1..ProLimits.BANDS)
            private val hz = each.exact("hz", ProLimits.HZ)
            private val gainDb = each.exact("gainDb", ProLimits.GAIN_DB)
            private val q = each.exact("q", ProLimits.Q)
            private val shape = each.word("type", McpFaces.shapes.keys)?.let(McpFaces.shapes::get)

            fun over(was: Band): Band = Band(hz ?: was.hz, gainDb ?: was.gainDb, q ?: was.q, shape ?: was.shape)

            /** 新的一段；没写 hz 就不知道放哪，null。 */
            fun fresh(): Band? = hz?.let { over(Band(it, 0f, 0.9f)) }
        }

        /** 每段都写了 band 就只改那几段，都没写就是整套换掉。 */
        private fun bands(asked: List<McpArgs>): RackStep {
            val read = asked.map(::BandAsk)
            val at = asked.first()
            if (read.all { it.band == null }) {
                val whole = read.map { it.fresh() ?: throw at.bad("均衡整套换掉的话，每一段都要写 hz；只想改其中几段就每段都写上 band") }
                return { it.withBands(whole) }
            }
            val numbered = read.sortedBy { it.band ?: throw at.bad("band 要么每一段都写，要么都不写") }
            numbered.zipWithNext().firstOrNull { (one, next) -> one.band == next.band }?.let { (one, _) -> throw at.bad("第 ${one.band} 段写了两次") }
            return { live ->
                val now = live.bands().toMutableList()
                for (each in numbered) {
                    val i = checkNotNull(each.band) - 1
                    val more = each.fresh()
                    if (i < now.size) now[i] = each.over(now[i])
                    else if (i == now.size && more != null) now += more
                    else throw McpNo(McpNo.ARGUMENT, "现在只有 ${now.size} 段，写不到第 ${i + 1} 段；加一段要接着往下数，并写上 hz")
                }
                live.withBands(now)
            }
        }
    }
}
