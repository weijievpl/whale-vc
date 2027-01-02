/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.CommunityAsk
import com.rvc.app.CommunitySource
import com.rvc.app.DenoiseLevel
import com.rvc.app.EarbackState
import com.rvc.app.EchidnaRack
import com.rvc.app.EchidnaRackPresets
import com.rvc.app.EngineMode
import com.rvc.app.ModelHubNetwork
import com.rvc.app.ModelScopeCatalog
import com.rvc.app.PreviewSession
import com.rvc.app.audio.Recipe
import com.rvc.app.audio.RecipeCode
import com.rvc.app.audio.RecipeFit
import com.rvc.app.audio.RecipeReach
import com.rvc.app.audio.Tuning
import com.rvc.app.audio.VitalityLook
import com.rvc.app.audio.VitalityPlan
import com.rvc.app.audio.VitalityPreset
import com.rvc.app.audio.calm
import com.rvc.app.nativeengine.F0Core
import com.rvc.app.nativeengine.LiveVoiceParams
import com.rvc.app.nativeengine.StreamEarMode
import com.rvc.app.rack.RackPreset
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals

/** 一台假手机：参数真的记得住、机架和配方用真的规矩算，声音只记开没开。 */
internal class FakePhone : McpPhone {
    val shelf = mutableListOf(
        PhoneShelfItem(PhoneVoice("a", "小鲸", pitched = true, indexed = true), 40_000, 220f, "catalog", null),
        PhoneShelfItem(PhoneVoice("b", "平声", pitched = false, indexed = false), 48_000, null, null, null),
    )
    var voice: PhoneVoice? = shelf[0].voice
    var tuning = Tuning(0, 0.3f, 0.33f, 1f, 0f, EchidnaRack.Params())
    var look = VitalityLook()
    var engine = EngineMode.OFF
    var ears = EarbackState()
    var volume = 100
    var f0: F0Core? = null
    var ear = StreamEarMode.OFF
    var earReady = true
    var inFront = true
    var recipeOpen = false
    var startRefusal: String? = null
    var report = "一切正常"

    /** 按次序记下改过什么。 */
    val did = ArrayList<String>()
    var pitchPicked = false

    /** 没在用的音色各自的调音；用着的那个在 [tuning]。 */
    val others = HashMap<String, Tuning>()
    var facts: Map<String, Any?>? = null
    var wearRefusal: String? = null

    /** 试变声收到的，按次序。 */
    val orders = CopyOnWriteArrayList<PhoneOrder>()

    /** 装音色收到的，按次序。 */
    val asked = CopyOnWriteArrayList<PhoneImport>()

    /** 装一个音色时手机怎么做；单测换成别的样子。 */
    @Volatile var fits: (AtomicBoolean, (OpPhase, String, Int) -> Unit) -> PhoneInstalled = { _, _ -> PhoneInstalled(listOf(PhoneInstalled.Role("new", "新来的"))) }

    override fun install(ask: PhoneImport, cancel: AtomicBoolean, step: (OpPhase, String, Int) -> Unit): PhoneInstalled {
        asked += ask
        return fits(cancel, step)
    }

    /** 调音色收到的，按次序；[mixes] 是手机怎么做，单测换成别的样子。 */
    val blends = CopyOnWriteArrayList<PhoneBlend>()
    @Volatile var mixes: (AtomicBoolean, (OpPhase, String, Int) -> Unit) -> PhoneInstalled = { _, _ -> PhoneInstalled(listOf(PhoneInstalled.Role("mix", "新调的"))) }

    override fun blend(ask: PhoneBlend, cancel: AtomicBoolean, step: (OpPhase, String, Int) -> Unit): PhoneInstalled {
        blends += ask
        return mixes(cancel, step)
    }

    /** true = 变到一半停在那，等单测放行或者取消。 */
    @Volatile var hold = false

    val live get() = engine == EngineMode.PREVIEW
    private val reach: RecipeReach get() = reach(voice)
    private fun reach(of: PhoneVoice?) = RecipeReach(pitched = of?.pitched != false, indexed = of?.indexed != false, profiled = false)

    override fun now() = PhoneNow(
        voice, engine, null, "shizuku", false, ears, volume, f0, if (live) "RMVPE" else null, ear, earReady, tuning, look, reach, inFront, true,
    )

    override fun wearVoice(id: String): String? {
        voice = shelf.firstOrNull { it.voice.id == id }?.voice ?: return "没有这个音色"
        did += "voice $id"
        return null
    }

    override fun tune(next: Tuning, pitchPicked: Boolean) {
        tuning = next
        look = look.copy(pro = next.pro, proVerdict = if (next.pro.prosody.shapes) VitalityPlan.Verdict.NO_PROFILE else VitalityPlan.Verdict.OFF)
        this.pitchPicked = this.pitchPicked || pitchPicked
        did += "tune"
    }

    override fun vitality(preset: VitalityPreset?) {
        tuning = tuning.calm().copy(vitality = preset?.strength ?: 0, formant = preset?.formant ?: 0f)
        look = VitalityLook(preset?.strength ?: 0, preset, if (preset == null) VitalityPlan.Verdict.OFF else VitalityPlan.Verdict.NO_PROFILE)
        did += "vitality $preset"
    }

    override fun vitality(strength: Int) {
        tuning = if (strength == 0) tuning.calm() else tuning.copy(vitality = strength)
        did += "strength $strength"
    }

    override fun rack(preset: RackPreset) {
        tuning = tuning.copy(rack = preset.on(tuning.rack))
        did += "preset ${preset.id}"
    }

    override fun rack(change: (EchidnaRack.Params) -> EchidnaRack.Params) {
        tuning = tuning.copy(rack = change(tuning.rack))
        did += "rack"
    }

    override fun scene(preset: EchidnaRackPresets.Preset) {
        tuning = tuning.copy(rack = preset.params.copy(masterEnabled = true))
        did += "scene ${preset.id}"
    }

    override fun recipe(code: String): String? {
        if (recipeOpen) return "用户正在看配方"
        val recipe: Recipe = (RecipeCode.read(code) as RecipeCode.Read.Good).recipe
        tuning = RecipeFit.of(recipe, tuning, reach).next
        did += "recipe"
        return null
    }

    override fun run(on: Boolean): String? {
        if (on) startRefusal?.let { return it }
        engine = if (on) EngineMode.PREVIEW else EngineMode.OFF
        did += if (on) "start" else "stop"
        return null
    }

    override fun earback(on: Boolean): String? {
        ears = ears.copy(wanted = on)
        did += "earback $on"
        return null
    }

    override fun earbackVolume(percent: Int) {
        volume = percent
    }

    override fun f0(core: F0Core?): String? {
        if (live) return "变声中不能换音高算法"
        f0 = core
        did += "f0 ${core?.key}"
        return null
    }

    override fun streamEar(on: Boolean): String? {
        if (on && !earReady) return "还没下载"
        ear = if (on) StreamEarMode.LIVE else StreamEarMode.OFF
        return null
    }

    override fun shelf(): List<PhoneShelfItem> = shelf
    override fun f0OnHand() = setOf(F0Core.RMVPE)
    override fun report() = report
    override fun gist(): Map<String, Any?> = linkedMapOf("blocks" to 12, "workMs" to null)

    override fun role(id: String?): PhoneRole? {
        val item = shelf.firstOrNull { it.voice.id == (id ?: voice?.id) } ?: return null
        val now = if (item.voice.id == voice?.id) tuning else others[item.voice.id] ?: Tuning(0, 0.3f, 0.33f, 1f, 0f, EchidnaRack.Params())
        return PhoneRole(item.voice, now, now.calm(), reach(item.voice), item.trouble)
    }

    override fun wearOn(id: String, next: Tuning): String? {
        if (shelf.none { it.voice.id == id }) return "没有这个音色"
        wearRefusal?.let { return it }
        if (id == voice?.id) tuning = next else others[id] = next
        did += "wear $id"
        return null
    }

    /** 各音色换上的头像，和改名、换头像时手机要说的「不行」。 */
    val faces = HashMap<String, ByteArray>()
    var makeoverRefusal: String? = null

    override fun rename(id: String, name: String): String? {
        makeoverRefusal?.let { return it }
        val at = shelf.indexOfFirst { it.voice.id == id }
        shelf[at] = shelf[at].copy(voice = shelf[at].voice.copy(name = name))
        if (voice?.id == id) voice = shelf[at].voice
        did += "rename $id"
        return null
    }

    override fun dress(id: String, picture: ByteArray): String? {
        makeoverRefusal?.let { return it }
        faces[id] = picture
        did += "dress $id"
        return null
    }

    override fun undress(id: String): Boolean? = if (makeoverRefusal != null) null else faces.remove(id) != null
    override fun baseline(): Map<String, Any?>? = facts
    /** 实时变声选着哪一档降噪；[canDenoise] 是这台手机最高跑得起哪一档。 */
    var denoise = DenoiseLevel.AI
    var canDenoise = DenoiseLevel.AI
    override fun order(id: String, tuning: Tuning, denoise: DenoiseLevel?) = PhoneOrder(
        id, File("role-$id"), LiveVoiceParams.clamped(tuning.tone, tuning.index, tuning.rms, tuning.protect, tuning.formant, tuning.vitality ?: 0, tuning.formantExact, tuning.pro.prosody, tuning.pro.pitchBy), tuning.rack, null, denoise ?: this.denoise,
    )

    /** 用户点了开始变声，会话还没登记上。 */
    var starting = false

    /** 结果比原来少几个采样点。 */
    var short = 0

    /** 变完以后引擎还要这么久才收完尾，租约到那时才还。 */
    var leavingMs = 0L

    /** 每变完一段叫一次，收到的是变到第几段了。 */
    var made: (Int) -> Unit = {}
    override fun busy(): PhoneBusy? = PhoneBusy.now() ?: PhoneBusy.STARTING.takeIf { starting }

    /** 和真的一样占着会话租约，被取消就停；「变声」就是音量减半。 */
    override fun convert(order: PhoneOrder, clip: File, into: File, cancel: AtomicBoolean, progress: (stage: String, done: Float) -> Unit): PhoneTake {
        val lease = PreviewSession.acquireExclusiveLease(PreviewSession.AI_HOLDER) ?: throw checkNotNull(busy()).refuse()
        val leaving = AutoCloseable {
            if (leavingMs == 0L) lease.close() else thread(isDaemon = true) {
                Thread.sleep(leavingMs)
                lease.close()
            }
        }
        return leaving.use {
            orders += order
            progress("正在变声", 0.5f)
            while (hold && !cancel.get()) Thread.sleep(2)
            if (cancel.get()) throw McpStudio.stopped()
            val facts = WavFacts.of(clip)
            val half = facts.mono(clip).let { it.copyOf(it.size - short) }.also { x -> for (i in x.indices) x[i] *= 0.5f }
            PhoneTake(File(into, "made-${orders.size}.wav").apply { writeBytes(SoundKit.wav(half, facts.rate)) }, 0, minOf(order.denoise, canDenoise), reused = orders.size > 1, tookMs = 7).also { made(orders.size) }
        }
    }
}

/** 在另一条线程上做 [work]，等它真的卡在锁上了才往下走；没卡住就是没排队。 */
internal class Queued<T>(work: () -> T) {
    private val task = FutureTask(Callable { work() })

    init {
        val thread = Thread(task).apply { isDaemon = true }
        thread.start()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (thread.state != Thread.State.WAITING && thread.state != Thread.State.TERMINATED && System.nanoTime() < end) Thread.sleep(1)
        assertEquals("该等前一个做完的", Thread.State.WAITING, thread.state)
    }

    fun get(): T = task.get(5, TimeUnit.SECONDS)
}

/** 当场就做，不换线程。[before] 在轮到它之前叫，单测拿来模拟「排队时用户按了停」。 */
internal class FakeDesk(val phone: FakePhone = FakePhone(), patienceMs: Long = 20_000, plaza: ModelPlaza = NoPlaza) : McpDesk {
    val home: File by lazy { Files.createTempDirectory("whale-mcp").toFile().apply { deleteOnExit() } }
    override val room = McpRoom(patienceMs, plaza) { home }
    var before: () -> Unit = {}
    var halts = 0
    override val version = "9.9.9"
    override val build = 999
    override fun <T> onMain(work: (McpPhone) -> T): T {
        before()
        return work(phone)
    }

    override fun <T> aside(work: (McpPhone) -> T): T = work(phone)
    override fun halt(): PhoneHalt {
        halts++
        phone.run(false)
        phone.earback(false)
        return PhoneHalt(silent = true, sending = false, earback = false)
    }
}

/** 单测从不上网。 */
internal object NoPlaza : ModelPlaza {
    override suspend fun search(ask: CommunityAsk, sort: ModelScopeCatalog.SortBy): ModelScopeCatalog.SearchResult = error("单测里没有网")
    override suspend fun find(source: CommunitySource, owner: String, name: String): ModelScopeCatalog.ModelCard? = error("单测里没有网")
    override suspend fun files(card: ModelScopeCatalog.ModelCard, folder: String): ModelHubNetwork.ModelScopeFilesResult = error("单测里没有网")
}

/** 照着工具自己给的表核对一份 JSON，只认表里用到的那几种写法。返回哪里对不上。 */
internal object SchemaCheck {
    private val KNOWN = setOf("type", "description", "properties", "required", "additionalProperties", "minimum", "maximum", "enum", "maxLength", "items", "maxItems")

    fun wrong(schema: Map<*, *>, value: Any?, at: String = "$"): List<String> {
        val odd = schema.keys.filter { it !in KNOWN }
        if (odd.isNotEmpty()) return listOf("$at 表里有没见过的写法 $odd")
        val types = when (val type = schema["type"]) {
            is List<*> -> type.map { it as String }
            else -> listOf(type as String)
        }
        if (types.none { fits(it, value) }) return listOf("$at 应该是 $types，给的是 $value")
        val out = ArrayList<String>()
        (schema["enum"] as? List<*>)?.let { if (value !in it) out += "$at 不在 $it 里：$value" }
        (schema["minimum"] as? Number)?.let { if ((value as Number).toDouble() < it.toString().toDouble()) out += "$at 太小：$value" }
        (schema["maximum"] as? Number)?.let { if ((value as Number).toDouble() > it.toString().toDouble()) out += "$at 太大：$value" }
        if (value is Map<*, *>) {
            val fields = schema["properties"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
            (schema["required"] as? List<*>).orEmpty().filter { it !in value }.forEach { out += "$at 少了 $it" }
            value.forEach { (name, each) ->
                val field = fields[name] as? Map<*, *>
                if (field != null) out += wrong(field, each, "$at.$name") else if (schema["additionalProperties"] == false) out += "$at 多了 $name"
            }
        }
        if (value is List<*>) (schema["items"] as? Map<*, *>)?.let { item -> value.forEachIndexed { i, each -> out += wrong(item, each, "$at[$i]") } }
        return out
    }

    private fun fits(type: String, value: Any?) = when (type) {
        "object" -> value is Map<*, *>
        "array" -> value is List<*>
        "string" -> value is String
        "boolean" -> value is Boolean
        "integer" -> value is Long
        "number" -> value is Long || value is Double
        "null" -> value == null
        else -> error("没见过的类型 $type")
    }
}
