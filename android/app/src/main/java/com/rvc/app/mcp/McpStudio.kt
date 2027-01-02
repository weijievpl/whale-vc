/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.DenoiseLevel
import com.rvc.app.audio.Recipe
import com.rvc.app.audio.RecipeCode
import com.rvc.app.audio.RecipeFit
import com.rvc.app.audio.Tuning
import com.rvc.app.audio.TuningExtra
import com.rvc.app.audio.VitalityLook
import com.rvc.app.audio.calm
import com.rvc.app.mcp.McpSchema.flag
import com.rvc.app.mcp.McpSchema.given
import com.rvc.app.mcp.McpSchema.list
import com.rvc.app.mcp.McpSchema.maybe
import com.rvc.app.mcp.McpSchema.orNull
import com.rvc.app.mcp.McpSchema.plain
import com.rvc.app.mcp.McpSchema.table
import com.rvc.app.mcp.McpSchema.text
import com.rvc.app.mcp.McpSchema.whole
import com.rvc.app.mcp.McpSchema.word
import com.rvc.app.nativeengine.WarmShelf
import com.rvc.app.rack.PostRackUnfit
import java.io.File
import java.util.Base64

/** 试音和档案用到的三样东西：录音和结果关在哪、试变声在哪跑、个人档案。 */
internal class McpRoom(
    /** 一次问话最多等试变声这么久；还没好就先回编号，免得对方那头先超时。 */
    val patienceMs: Long = 25_000L,
    val plaza: ModelPlaza = ModelPlaza.Live,
    dir: () -> File,
) {
    val sandbox = McpSandbox({ File(dir(), "mcp_sandbox") })
    val bench = McpBench()
    val book = McpBook({ File(dir(), "mcp_book.json") })
    val inbox = McpInbox({ File(dir(), "mcp_inbox") })
    val ops = McpOps()
}

/** 退了一步。[skipped] 是没退成的，一条一条说明。 */
internal class Rolled(val past: BookPast, val skipped: List<Map<String, Any?>>) {
    val moved: Boolean get() = past.page != null || skipped.size < past.tunings.size

    /** 给用户看的；都退成了是 null。 */
    val trouble: String? get() = skipped.joinToString("；") { "${it["what"]}没有退回：${it["reason"]}" }.ifEmpty { null }
}

/** T-235：录音素材、离线试变声、个人档案。 */
internal object McpStudio {
    /** Base64 里最多塞 3 MB；更长的走专门的上传地址。 */
    private const val MOST_INLINE = 4 * 1024 * 1024
    private const val ID_CHARS = 64
    private const val ROLE_CHARS = 200
    private const val MOST_SHOTS = 40
    private const val MOST_ROLES = 400

    /** 一次最多试几段。 */
    const val MOST_AT_ONCE = 6

    /** 上一段的引擎收尾最多等这么久，平时几十毫秒。 */
    private const val LEAVING_NS = 10_000_000_000L
    private const val WORDS = 200

    // ---- 录音

    private val clips = listOf("upload", "list", "delete")
    private val clipFace = plain("object", "clipId、name、seconds、sampleRate、channels、bytes、savedAt、metrics")

    private val clip = McpTool(
        "wv_clip", "试音录音",
        "upload 存一段干声，list 看存了哪些，delete 删掉一段。只收 16 位 PCM 的 WAV，半秒到 ${WavFacts.LONGEST_SECONDS} 秒，最多 10 MB。" +
            "Base64 放得下约 3 MB；更大的用 POST ${McpFiles.CLIPS}?name=名字，正文就是 WAV，带同一个配对码。每段都会算好声学指标，也可以存一段目标声音来对比",
        setOf(McpScope.OFFLINE, McpScope.PROFILE_WRITE), reads = false, again = false, destroys = true,
        output = given("clip" to maybe("object", "刚存的或刚删的那一段"), "clips" to list(clipFace, "现在存着的，新的在前"), "uploadPath" to plain("string", "大文件往这里传"), need = listOf("clips")),
        input = {
            table(
                "action" to word(clips, "做什么"), "name" to text(McpSandbox.MOST_NAME, "给这一段起个名字，upload 用"),
                "wavBase64" to text(MOST_INLINE, "整个 WAV 文件的 Base64，upload 用"), "clipId" to text(ID_CHARS, "要删的那一段，delete 用"), need = listOf("action"),
            )
        },
    ) { call ->
        val args = call.args.only("action", "name", "wavBase64", "clipId")
        val action = args.word("action", clips) ?: throw args.bad("要写 action")
        val name = args.text("name", McpSandbox.MOST_NAME)
        val wav = args.text("wavBase64", MOST_INLINE)
        val id = args.text("clipId", ID_CHARS)
        val room = call.desk.room
        fun done(clip: McpClip?, say: String) =
            McpDone(linkedMapOf("clip" to clip?.face(), "clips" to room.sandbox.clips().map { it.face() }, "uploadPath" to McpFiles.CLIPS), say)
        when (action) {
            "upload" -> {
                if (wav == null) throw args.bad("要写 wavBase64")
                val bytes = try {
                    Base64.getDecoder().decode(wav)
                } catch (_: IllegalArgumentException) {
                    throw args.bad("wavBase64 不是标准的 Base64")
                }
                val kept = room.sandbox.take(name) { out ->
                    call.still()
                    out.write(bytes)
                }
                done(kept, "存了一段录音「${kept.name}」")
            }
            "delete" -> {
                if (id == null) throw args.bad("要写 clipId")
                call.still()
                val gone = room.sandbox.drop(id)
                done(gone, "删了一段录音「${gone.name}」")
            }
            else -> done(null, "看了试音录音")
        }
    }

    // ---- 试变声

    /** 场景会连人声一起改，试听时分开写更清楚，不收。 */
    private val rackFields = McpFaces.rackFields.filter { it.first != "scene" }.toTypedArray()

    private const val AS_LIVE = "auto"
    private val denoised = DenoiseLevel.entries.map { it.pref }

    private val convert = McpTool(
        "wv_offline_convert", "离线试变声",
        "拿一段存好的录音，用手机上真正的引擎和机架变一遍，返回结果的编号和声学指标，不改用户现在的设置。默认照现在的音色和参数；" +
            "recipeCode、tuningOverride、rackOverride 只在这一次试听里生效，按这个次序叠上去。变声之前先降噪，默认用实时变声选着的那一档，denoise 可以另外指定。clipIds 一次试几段，逐段给指标，再给平均。通常十几秒，一分钟内接着用同一个音色会快一些；没做完会先给 jobId，过一会儿带着 jobId 再问。变声开着的时候不能用。指标只说得出响不响、哪一段多、音高在哪，说不出像不像、好不好听，要请用户听",
        setOf(McpScope.OFFLINE), reads = false, again = false,
        output = given(
            "state" to word(listOf("done", "running"), "做完了没有"), "jobId" to plain("string", "这一次的编号"), "progress" to plain("number", "做到哪了，0 到 1"),
            "outputId" to plain("string", "结果的编号"), "download" to plain("string", "取结果的地址，GET，带同一个配对码，最多留一天"),
            "seconds" to plain("number", "多长"), "sampleRate" to plain("integer", "采样率"),
            "metrics" to plain("object", "结果的指标：rmsDbfs、peakDbfs、crestFactorDb、clippingSamples、voicedRatio、f0MedianHz、f0P10Hz、f0P90Hz、f0IqrSemitones、bandsDb"),
            "source" to plain("object", "原来那段录音的同一组指标"),
            "denoiseUsed" to word(denoised, "变声之前实际用了哪一档降噪；手机上没有 AI 降噪的模型、或者没跑起来，会换成低一档的"),
            "engineReused" to plain("boolean", "接着用了上一次的模型，没有重新加载"), "tookMs" to plain("integer", "手机上变这一段用了多久"),
            "clips" to list(plain("object", "clipId、name、outputId、download、seconds、sampleRate、metrics、source、denoiseUsed、engineReused、tookMs；failedBlocks 大于 0 就是有几小段成了静音"), "写了 clipIds 才有：一段一份，和写的次序一样"),
            "mean" to plain("object", "写了 clipIds 才有：metrics 和 source 各段的平均，每段一样重"), "used" to plain("object", "这一次用的 voice、tuning、rackName、rack"),
            "adjusted" to list(plain("object", "field、asked、used"), "超出范围、被收回来的参数"), "notes" to list(plain("string", "一句话"), "要留意的事"),
            need = listOf("state", "jobId"),
        ),
        input = {
            table(
                "clipId" to text(ID_CHARS, "wv_clip 给的编号"),
                "clipIds" to list(text(ID_CHARS, "wv_clip 给的编号"), "一次试几段，用同一套参数挨个变，最多 $MOST_AT_ONCE 段", MOST_AT_ONCE), "roleId" to text(ROLE_CHARS, "用哪个音色，不写就是现在这个"),
                "recipeCode" to text(RecipeCode.MOST_CHARS, "先套上这份配方码"),
                "tuningOverride" to table(*McpFaces.tuningFields, about = "这一次另外改哪几样人声参数"),
                "rackOverride" to table(*rackFields, about = "这一次另外改哪几样机架"),
                "denoise" to word(listOf(AS_LIVE) + denoised, "变声之前先用哪一档降噪。$AS_LIVE 是和实时变声选的一样，off 不降噪，light 轻度，ai 是 AI 降噪。不写就是 $AS_LIVE"),
                "jobId" to text(ID_CHARS, "接着问上一次没做完的；写了它，上面几样都不用写"), "cancel" to flag("和 jobId 一起写 true，就是不做了"),
            )
        },
    ) { call ->
        call.need(McpScope.OFFLINE)
        val args = call.args.only("clipId", "clipIds", "roleId", "recipeCode", "tuningOverride", "rackOverride", "denoise", "jobId", "cancel")
        val bench = call.desk.room.bench
        val again = args.text("jobId", ID_CHARS)
        val patience = call.desk.room.patienceMs
        if (again == null) told(begin(call, args), patience) else {
            val job = bench.find(again) ?: throw McpNo(McpNo.MISSING, "没有这一次试变声，可能是太久以前的了")
            if (args.flag("cancel") == true) job.cancel.set(true)
            told(job, patience)
        }
    }

    private class Picked(val role: PhoneRole, val tuning: Tuning, val order: PhoneOrder)

    private fun begin(call: McpCall, args: McpArgs): TrialJob {
        val room = call.desk.room
        val several = args.texts("clipIds", ID_CHARS, MOST_AT_ONCE)
        val ids = (listOfNotNull(args.text("clipId", ID_CHARS)) + several.orEmpty()).distinct()
        if (ids.isEmpty()) throw args.bad("要写 clipId，先用 wv_clip 存一段录音")
        if (ids.size > MOST_AT_ONCE) throw args.bad("一次最多试 $MOST_AT_ONCE 段")
        val roleId = args.text("roleId", ROLE_CHARS)
        val dish = args.text("recipeCode", RecipeCode.MOST_CHARS)?.let { recipe(it) }
        val tuning = args.table("tuningOverride")?.only(*McpFaces.tuningFields.map { it.first }.toTypedArray())?.let { TuningAsk.of(it) }
        val rack = args.table("rackOverride")?.only(*rackFields.map { it.first }.toTypedArray())?.let { RackAsk.of(it) }
        val denoise = args.word("denoise", listOf(AS_LIVE) + denoised)?.let { asked -> DenoiseLevel.entries.firstOrNull { it.pref == asked } }
        val clips = ids.map { room.sandbox.clip(it) }
        room.ops.busy()?.let { throw it }
        // 上一次试变声还没完的，由试音台回答，带着它的编号；只是引擎还在收尾的，轮到时等它一下。
        call.desk.aside { it.busy() }?.takeIf { it.holder != PhoneBusy.TRIAL }?.let { throw it.refuse() }
        val picked = call.write(McpScope.OFFLINE) { phone ->
            val role = phone.role(roleId) ?: throw McpNo(McpNo.MISSING, if (roleId == null) "还没选音色，写上 roleId，或者先用 wv_voice_select 选一个" else "没有这个音色，先用 wv_catalog 看看装了哪些")
            role.trouble?.let { throw McpNo(McpNo.CANNOT, it) }
            val base = dish?.let { RecipeFit.of(it, role.tuning, role.reach).next }
            val sung = (base ?: role.tuning).let { now -> tuning?.over(now, bare = base?.calm() ?: role.bare) ?: now }
            val whole = rack?.let { sung.copy(rack = it.over(sung.rack)) } ?: sung
            Picked(role, whole, phone.order(role.voice.id, whole, denoise))
        }
        val now = picked.tuning
        val voice = picked.role.voice
        val reach = picked.role.reach
        val face = linkedMapOf(
            "voice" to McpFaces.voice(voice), "tuning" to McpFaces.tuning(now, VitalityLook(now.vitality ?: 0)), "rackName" to McpFaces.rackName(now.rack), "rack" to McpFaces.rack(now.rack),
        )
        val notes = listOfNotNull(
            "这个音色不能移调，音调、韵律和免夹嗓对它不起作用".takeIf { !reach.pitched && (now.tone != 0f || (now.vitality ?: 0) > 0 || !now.pro.prosody.plain) },
            "这个音色没有索引文件，音色度和辅音保护对它不起作用".takeIf { !reach.indexed && tuning != null },
            "还没在手机上录过自己的音高，免夹嗓、rangeScale 和 compressRatio 不起作用".takeIf { reach.pitched && !reach.profiled && ((now.vitality ?: 0) > 0 || now.pro.prosody.shapes) },
            TuningAsk.IDLE_TARGET.takeIf { TuningAsk.idle(now) },
            "机架总开关关着，这一遍没有经过机架".takeIf { !now.rack.masterEnabled },
            rack?.unheard(now.rack),
        )
        return room.bench.start(voice.name) { job ->
            val kept = ArrayList<String>()
            val missed = LinkedHashSet<String>()
            val told = try {
                clips.mapIndexed { i, clip ->
                    val take = one(call, job, picked.order, clip, i, clips.size)
                    if (i == clips.lastIndex) job.quiet = true
                    DenoiseLevel.missed(picked.order.denoise, take.denoised)?.let { missed += it }
                    measured(room.sandbox, job, clip, take, kept)
                }
            } catch (no: Throwable) {
                kept.forEach(room.sandbox::toss)
                // 前面变好的那几段已经把模型留下了：整件事没成，就一样不留。
                WarmShelf.trial.drop()
                throw no
            } finally {
                job.quiet = true
            }
            val lost = told.sumOf { it[LOST] as Int }
            val rest = linkedMapOf(
                "used" to face, "adjusted" to args.adjusted,
                "notes" to notes + missed + listOfNotNull("有 $lost 小段没算出来，成了静音，这次的指标不作数".takeIf { lost > 0 }),
            )
            if (several == null) told.single() - listOf("clipId", "name", LOST) + rest
            else linkedMapOf("clips" to told, "mean" to linkedMapOf("metrics" to mean(told, "metrics"), "source" to mean(told, "source"))) + rest
        }
    }

    private const val LOST = "failedBlocks"

    @Suppress("UNCHECKED_CAST")
    private fun mean(told: List<Map<String, Any?>>, name: String) = VoiceMetrics.mean(told.map { it[name] as Map<String, Any?> })

    /** 变第 [at] 段，一共 [all] 段。 */
    private fun one(call: McpCall, job: TrialJob, order: PhoneOrder, clip: McpClip, at: Int, all: Int): PhoneTake {
        ourTurn(call, job)
        // 刚才到现在之间急停过、断开过、用户自己点了开始的，也不开始。
        call.still()
        val room = call.desk.room
        return call.desk.aside { phone ->
            phone.convert(order, room.sandbox.clipFile(clip.id), room.sandbox.workDir(), job.cancel) { stage, done ->
                job.stage = if (all > 1) "第 ${at + 1} 段，共 $all 段，$stage" else stage
                job.progress = (at + done) / all * 0.95f
            }
        }
    }

    /** 上一段的引擎还在收尾就等它；声音这一路被别人占了就不做了。 */
    private fun ourTurn(call: McpCall, job: TrialJob) {
        val end = System.nanoTime() + LEAVING_NS
        while (true) {
            if (job.cancel.get()) throw stopped()
            val busy = call.desk.aside { it.busy() } ?: return
            if (busy.holder != PhoneBusy.TRIAL || System.nanoTime() > end) throw busy.refuse()
            Thread.sleep(10)
        }
    }

    /** 量一量，搬进沙箱。[kept] 记下搬进去的编号。 */
    private fun measured(sandbox: McpSandbox, job: TrialJob, clip: McpClip, take: PhoneTake, kept: MutableList<String>): Map<String, Any?> = try {
        if (job.quiet) job.stage = "正在量"
        // 换过采样率，正好半秒的可能少了一个点：已经收下的录音，不因为这个又不要了。
        val facts = WavFacts.of(take.file, slack = 0.2)
        val metrics = VoiceMetrics.of(facts.mono(take.file), facts.rate)
        if (job.cancel.get()) throw stopped()
        val made = sandbox.keep(take.file).also { kept += it }
        linkedMapOf(
            "clipId" to clip.id, "name" to clip.name, "outputId" to made, "download" to McpFiles.OUTPUTS + made, "seconds" to Math.round(facts.seconds * 100) / 100.0,
            "sampleRate" to facts.rate, "metrics" to metrics, "source" to clip.metrics, "denoiseUsed" to take.denoised.pref, "engineReused" to take.reused, "tookMs" to take.tookMs, LOST to take.failedBlocks,
        )
    } finally {
        take.file.delete()
    }

    fun stopped() = McpNo(McpNo.CLOSED, "这一次试变声停下了，没有留结果")

    private fun told(job: TrialJob, patience: Long): McpDone {
        val result = job.await(patience) ?: return McpDone(
            linkedMapOf("state" to "running", "jobId" to job.id, "progress" to Math.round(job.progress * 100) / 100.0, "notes" to listOf("${job.stage}，过几秒带着 jobId 再问")), "正在用「${job.say}」试变声",
        )
        result.exceptionOrNull()?.let { throw it as? McpNo ?: McpNo(McpNo.BROKE, "没能试成，过一会儿再来一次") }
        return McpDone(linkedMapOf<String, Any?>("state" to "done", "jobId" to job.id, "progress" to 1) + result.getOrThrow(), "用「${job.say}」试变了一段")
    }

    private fun recipe(code: String): Recipe = when (val it = RecipeCode.read(code)) {
        is RecipeCode.Read.No -> throw McpNo(McpNo.ARGUMENT, it.why.say)
        is RecipeCode.Read.Good -> it.recipe
    }

    // ---- 个人档案

    private const val SCHEMA = "whalevc.profile"
    private const val VERSION = 1
    private const val EXTRA = "配方码写不下的细处，原样带回来就好"
    private const val MOST_EXTRA = 2_000
    private val actions = listOf("get", "update", "export", "import", "rollback")
    private val about = arrayOf(
        "note" to text(WORDS, "备注；写空的就是清掉"), "microphone" to text(WORDS, "用的什么麦克风"), "environment" to text(WORDS, "在什么环境里用"),
    )

    private val profile = McpTool(
        "wv_profile", "个人档案",
        "get 看音高统计、备注、试音录音、存下的调音和每个音色现在的配方码；update 改备注、存一套有名字的调音、定默认试音录音；export 导出成一份 JSON；import 把导出的那份用上，" +
            "手机上没有的音色会跳过并说明；rollback 退回上一次改动之前，连 wv_tuning_set、wv_rack_apply、wv_recipe 调过的也能退。改之前都会先留好退路",
        setOf(McpScope.PROFILE_READ, McpScope.PROFILE_WRITE), reads = false, again = false, destroys = true,
        output = given(
            "profile" to plain("object", "档案"), "applied" to list(plain("string", "一句话"), "照办了的"), "skipped" to list(plain("object", "what、reason"), "没照办的"),
            "rollback" to plain("object", "available、depth、last：还能退几次，上一次是什么"), need = listOf("rollback"),
        ),
        input = { granted ->
            val writes = McpScope.PROFILE_WRITE in granted
            table(
                "action" to word(actions.filter { if (it == "get" || it == "export") McpScope.PROFILE_READ in granted else writes }, "做什么"),
                *about,
                "defaultClipId" to text(ID_CHARS, "默认用哪段试音录音，写空的就是不要默认"),
                "saveSnapshot" to table("name" to text(McpSandbox.MOST_NAME, "起个名字；同一个音色里重名的会换掉"), "roleId" to text(ROLE_CHARS, "哪个音色，不写就是现在这个"), need = listOf("name"), about = "把这个音色现在的调音存一份"),
                "dropSnapshot" to table("name" to text(McpSandbox.MOST_NAME, "名字"), "roleId" to text(ROLE_CHARS, "哪个音色，不写就是现在这个"), need = listOf("name"), about = "删掉存过的一份"),
                "profile" to table(
                    "schema" to word(listOf(SCHEMA), "固定写法"), "version" to whole(VERSION..VERSION, "版本"), "exportedAt" to plain("integer", "导出时间，不看"),
                    "about" to table(*about.map { (name, each) -> name to orNull(each) }.toTypedArray()), "baseline" to maybe("object", "音高统计，只给人看，不会导入"), "defaultClipId" to maybe("string", "默认试音录音"),
                    "roles" to list(table("roleId" to text(ROLE_CHARS, "音色"), "name" to text(ROLE_CHARS, "名字"), "recipe" to maybe("string", "配方码"), "extra" to maybe("string", EXTRA), need = listOf("roleId")), "每个音色的调音", MOST_ROLES),
                    "snapshots" to list(
                        table(
                            "name" to text(McpSandbox.MOST_NAME, "名字"), "roleId" to text(ROLE_CHARS, "音色"), "roleName" to text(ROLE_CHARS, "音色名"),
                            "recipe" to text(RecipeCode.MOST_CHARS, "配方码"), "extra" to maybe("string", EXTRA), "savedAt" to plain("integer", "什么时候存的"), need = listOf("name", "roleId", "recipe"),
                        ),
                        "存下的调音", MOST_SHOTS,
                    ),
                    need = listOf("schema", "version"), about = "export 给的那一份，import 用",
                ),
                need = listOf("action"),
            )
        },
    ) { call ->
        val args = call.args.only("action", "note", "microphone", "environment", "defaultClipId", "saveSnapshot", "dropSnapshot", "profile")
        when (args.word("action", actions) ?: throw args.bad("要写 action")) {
            "get" -> {
                call.need(McpScope.PROFILE_READ)
                McpDone(linkedMapOf("profile" to sheet(call, outside = false), "rollback" to way(call)), "看了个人档案")
            }
            "export" -> {
                call.need(McpScope.PROFILE_READ)
                McpDone(linkedMapOf("profile" to sheet(call, outside = true), "rollback" to way(call)), "导出了个人档案")
            }
            // 从读到存中间插不进别的改动，两边同时改也不会互相盖掉。
            "update" -> call.desk.room.book.alone { update(call, args) }
            "import" -> call.desk.room.book.alone { bring(call, args) }
            else -> {
                call.need(McpScope.PROFILE_WRITE)
                val done = rollback(call.desk) { call.still() }
                val said = if (done.moved) "退回到「${done.past.say}」之前" else "没能退回「${done.past.say}」"
                McpDone(linkedMapOf("applied" to listOfNotNull(said.takeIf { done.moved }), "skipped" to done.skipped, "rollback" to way(call)), said)
            }
        }
    }

    /** 退回 AI 上次动手之前。手机上的按钮走的也是这一条，[only] 是用户点头时看到的那一次。 */
    fun rollback(desk: McpDesk, only: BookPast? = null, still: () -> Unit = {}): Rolled {
        val skipped = ArrayList<Map<String, Any?>>()
        val past = desk.room.book.back(only) { past ->
            if (past.tunings.isEmpty()) {
                still()
                emptyList()
            } else desk.onMain { phone ->
                still()
                past.tunings.filter { each ->
                    val gone = phone.role(each.roleId) == null
                    val no = if (gone) "没有这个音色" else phone.wearOn(each.roleId, each.tuning)
                    if (no != null) skipped += skip("音色「${each.roleName}」", if (gone) no else "$no。这一步还留着，之后可以再退")
                    // 删掉了的再也退不成，不留着挡路；别的以后还能再退。
                    no != null && !gone
                }
            }
        }
        return Rolled(past, skipped)
    }

    private fun skip(what: String, why: String) = linkedMapOf("what" to what, "reason" to why)

    private fun way(call: McpCall): Map<String, Any?> = call.desk.room.book.let { book ->
        val depth = book.depth()
        val last = book.last.value
        linkedMapOf("available" to (depth > 0), "depth" to depth, "last" to last?.let { linkedMapOf("at" to it.at, "what" to it.say, "voices" to it.tunings.map { past -> past.roleName }) })
    }

    /** 配方码写不下的由 [TuningExtra] 另外带着，不算写不下来。 */
    private fun code(role: PhoneRole): Pair<String?, String?> = try {
        RecipeCode.write(Recipe.of(TuningExtra.bare(role.tuning), RecipeFit.heardFormant(role.tuning, role.reach.autoFormant))) to null
    } catch (no: PostRackUnfit) {
        null to no.why
    }

    /** [outside] = 要带出手机：只留导入时用得上的。 */
    private fun sheet(call: McpCall, outside: Boolean): Map<String, Any?> {
        val page = call.desk.room.book.page()
        val (baseline, current) = call.look { it.baseline() to it.now().voice?.id }
        val out = linkedMapOf<String, Any?>()
        if (outside) out += linkedMapOf("schema" to SCHEMA, "version" to VERSION, "exportedAt" to System.currentTimeMillis())
        out["about"] = linkedMapOf("note" to page.note, "microphone" to page.microphone, "environment" to page.environment)
        out["baseline"] = baseline
        out["defaultClipId"] = page.clipId
        if (!outside) out["clips"] = call.desk.room.sandbox.clips().map { it.face() }
        // 一个一个问，免得音色多的时候把界面卡住。
        out["roles"] = call.desk.aside { it.shelf() }.mapNotNull { item -> call.look { it.role(item.voice.id) } }.map { role ->
            val (code, why) = code(role)
            linkedMapOf<String, Any?>("roleId" to role.voice.id, "name" to role.voice.name, "recipe" to code).apply {
                TuningExtra.of(role.tuning)?.let { put("extra", it.encode()) }
                if (outside) return@apply
                put("current", role.voice.id == current)
                put("problem", role.trouble ?: why)
            }
        }
        out["snapshots"] = page.shots.map {
            linkedMapOf<String, Any?>("name" to it.name, "roleId" to it.roleId, "roleName" to it.roleName, "recipe" to it.code, "savedAt" to it.at).apply { it.extra?.let { extra -> put("extra", extra) } }
        }
        // 拼好的工夫里收回了权限，就不交出去了。
        call.still()
        return out
    }

    /** 改完以后的样子。改都改了，这时才断开的话照样说改了什么，只是档案不再给看。 */
    private fun sheetAfter(call: McpCall): Map<String, Any?> = try {
        linkedMapOf("profile" to sheet(call, outside = false))
    } catch (no: McpNo) {
        if (no.code != McpNo.CLOSED) throw no
        emptyMap()
    }

    /** 备注是对方写的：去掉看不见的字，也擦掉像配对码、手机号这样的东西。没写是 null，写空的是清掉。 */
    private fun McpArgs.words(name: String, most: Int = WORDS): String? = text(name, most)?.let { McpLog.tidy(it, most).orEmpty() }

    private fun BookPage.about(from: McpArgs): BookPage = copy(
        note = from.words("note").over(note), microphone = from.words("microphone").over(microphone), environment = from.words("environment").over(environment),
    )

    private fun String?.over(was: String?): String? = if (this == null) was else ifEmpty { null }

    private fun update(call: McpCall, args: McpArgs): McpDone {
        call.need(McpScope.PROFILE_WRITE)
        val book = call.desk.room.book
        val was = book.page()
        var next = was.about(args)
        val applied = ArrayList<String>()
        if (next != was) applied += "备注"
        args.text("defaultClipId", ID_CHARS)?.let { id ->
            next = next.copy(clipId = if (id.isEmpty()) null else call.desk.room.sandbox.clip(id).id)
            applied += "默认试音录音"
        }
        fun named(field: String): Pair<String, PhoneRole>? = args.table(field)?.only("name", "roleId")?.let { from ->
            val name = from.words("name", McpSandbox.MOST_NAME)?.ifEmpty { null } ?: throw from.bad("「$field.name」要写")
            val id = from.text("roleId", ROLE_CHARS)
            name to (call.look { it.role(id) } ?: throw McpNo(McpNo.MISSING, if (id == null) "还没选音色，写上 roleId" else "没有这个音色，先用 wv_catalog 看看装了哪些"))
        }
        named("dropSnapshot")?.let { (name, role) ->
            val rest = next.shots.filterNot { it.name == name && it.roleId == role.voice.id }
            if (rest.size == next.shots.size) throw McpNo(McpNo.MISSING, "「${role.voice.name}」没有叫「$name」的调音")
            next = next.copy(shots = rest)
            applied += "删掉调音「$name」"
        }
        named("saveSnapshot")?.let { (name, role) ->
            val (code, why) = code(role)
            if (code == null) throw McpNo(McpNo.CANNOT, why ?: "这套调音存不下来")
            next = next.copy(shots = next.shots.with(BookShot(name, role.voice.id, role.voice.name, code, System.currentTimeMillis(), TuningExtra.of(role.tuning)?.encode())))
            applied += "存下调音「$name」"
        }
        if (applied.isEmpty() && about.none { (name) -> args.text(name, WORDS) != null }) {
            throw args.bad("要写改什么：note、microphone、environment、defaultClipId、saveSnapshot 或 dropSnapshot")
        }
        val epoch = call.still()
        if (next != was) book.turn("改个人档案", epoch, next)
        return McpDone(sheetAfter(call) + linkedMapOf("applied" to applied, "skipped" to emptyList<Any>(), "rollback" to way(call)), "改了个人档案：${applied.joinToString("、").ifEmpty { "和原来一样" }}")
    }

    private fun List<BookShot>.with(shot: BookShot): List<BookShot> {
        val rest = filterNot { it.name == shot.name && it.roleId == shot.roleId }
        if (rest.size >= MOST_SHOTS) throw McpNo(McpNo.CANNOT, "最多存 $MOST_SHOTS 套调音，先删掉不用的")
        return rest + shot
    }

    private class Asked(val id: String, val name: String, val recipe: Recipe?, val extra: TuningExtra?)

    private fun McpArgs.extra(): TuningExtra? = text("extra", MOST_EXTRA)?.let { TuningExtra.decode(it) ?: throw bad("extra 看不懂，要原样交回 export 给的那一段") }

    private class Plan(val role: PhoneRole, val next: Tuning, val notes: List<String>)

    /** 先整份看懂，再一次换上：有一处写错就整份不用；手机上没有的音色跳过，一条一条说明。 */
    private fun bring(call: McpCall, args: McpArgs): McpDone {
        call.need(McpScope.PROFILE_WRITE)
        val from = args.table("profile") ?: throw args.bad("要写 profile，就是 export 给的那一份")
        from.only("schema", "version", "exportedAt", "about", "baseline", "defaultClipId", "roles", "snapshots")
        from.word("schema", listOf(SCHEMA)) ?: throw from.bad("profile 里要写 schema：$SCHEMA")
        val version = from.long("version") ?: throw from.bad("profile 里要写 version")
        if (version != VERSION.toLong()) throw McpNo(McpNo.CANNOT, "这份档案是第 $version 版的写法，这里只认第 $VERSION 版")
        val book = call.desk.room.book
        val was = book.page()
        val applied = ArrayList<String>()
        val skipped = ArrayList<Map<String, Any?>>()
        var next = from.table("about")?.only("note", "microphone", "environment")?.let { was.about(it) } ?: was
        if (next != was) applied += "备注"
        val clipId = from.text("defaultClipId", ID_CHARS)
        if (clipId != null) {
            if (call.desk.room.sandbox.clips().any { it.id == clipId }) next = next.copy(clipId = clipId) else skipped += skip("默认试音录音", "这台手机上没有这段录音")
        }
        // 先全部读懂，再去问手机。
        val tunings = from.tables("roles", MOST_ROLES).orEmpty().map { each ->
            each.only("roleId", "name", "recipe", "extra", "problem", "current")
            val id = each.text("roleId", ROLE_CHARS) ?: throw each.bad("每个音色都要写 roleId")
            Asked(id, each.words("name", ROLE_CHARS)?.ifEmpty { null } ?: "没写名字", each.text("recipe", RecipeCode.MOST_CHARS)?.let { recipe(it) }, each.extra())
        }
        val shots = from.tables("snapshots", MOST_SHOTS).orEmpty().map { each ->
            each.only("name", "roleId", "roleName", "recipe", "extra", "savedAt")
            val code = each.text("recipe", RecipeCode.MOST_CHARS) ?: throw each.bad("每套调音都要写 recipe")
            recipe(code)
            BookShot(
                each.words("name", McpSandbox.MOST_NAME)?.ifEmpty { null } ?: throw each.bad("每套调音都要写 name"), each.text("roleId", ROLE_CHARS) ?: throw each.bad("每套调音都要写 roleId"),
                each.words("roleName", ROLE_CHARS).orEmpty(), code, each.long("savedAt") ?: System.currentTimeMillis(), each.extra()?.encode(),
            )
        }
        if (tunings.distinctBy { it.id }.size != tunings.size) throw from.bad("同一个音色写了两次")

        val here = (tunings.map { it.id } + shots.map { it.roleId }).distinct().mapNotNull { id -> call.look { it.role(id) } }.associateBy { it.voice.id }
        val plans = ArrayList<Plan>()
        for (each in tunings) {
            val role = here[each.id]
            val wanted = each.recipe
            when {
                role == null -> skipped += skip("音色「${each.name}」", "这台手机上没有这个音色")
                wanted == null -> skipped += skip("音色「${role.voice.name}」", "导出时这套调音就没写下来")
                code(role).first == RecipeCode.write(wanted) && TuningExtra.of(role.tuning) == each.extra -> applied += "「${role.voice.name}」本来就是这样"
                else -> RecipeFit.of(wanted, role.tuning, role.reach, each.extra).let { fit ->
                    plans += Plan(role, fit.next, fit.rows.mapNotNull { row -> row.note?.let { "${row.name}：$it" } })
                }
            }
        }
        for (shot in shots) {
            val role = here[shot.roleId]
            if (role == null) skipped += skip("调音「${shot.name}」", "这台手机上没有「${shot.roleName}」这个音色") else {
                next = next.copy(shots = next.shots.with(shot.copy(roleName = role.voice.name)))
                applied += "调音「${shot.name}」"
            }
        }
        if (next != was || plans.isNotEmpty()) {
            val past = book.turn("导入个人档案", call.still(), next, plans.map { PastTuning(it.role.voice.id, it.role.voice.name, it.role.tuning) })
            var begun = false
            val refused = HashSet<String>()
            try {
                if (plans.isNotEmpty()) call.write(McpScope.PROFILE_WRITE) { phone ->
                    // 看懂到动手之间用户自己动过：记下的退路就对不上了，一样都不换。
                    if (plans.any { phone.role(it.role.voice.id)?.tuning != it.role.tuning }) throw McpCall.moved()
                    begun = true
                    for (plan in plans) {
                        val name = plan.role.voice.name
                        val no = phone.wearOn(plan.role.voice.id, plan.next)
                        if (no != null) {
                            refused += plan.role.voice.id
                            skipped += skip("音色「$name」", no)
                        } else {
                            applied += "「$name」的调音"
                            plan.notes.forEach { skipped += skip("音色「$name」", it) }
                        }
                    }
                }
            } catch (no: McpNo) {
                // 一样都还没动：档案也退回去，当没导入过。
                if (!begun) book.undo(past)
                throw no
            }
            // 手机没让换的，退的时候也不去动它。
            book.amend(past, past.tunings.filterNot { it.roleId in refused })
        }
        return McpDone(linkedMapOf("applied" to applied, "skipped" to skipped, "rollback" to way(call)), "导入了个人档案，用上 ${applied.size} 项，跳过 ${skipped.size} 项")
    }

    val all: List<McpTool> = listOf(clip, convert, profile)
}
