/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.EchidnaRack
import com.rvc.app.EchidnaRackPresets
import com.rvc.app.EngineMode
import com.rvc.app.HearingRoute
import com.rvc.app.audio.Prosody
import com.rvc.app.audio.RecipeFit
import com.rvc.app.audio.Tuning
import com.rvc.app.audio.VitalityLook
import com.rvc.app.audio.VitalityPlan
import com.rvc.app.audio.VitalityPreset
import com.rvc.app.nativeengine.F0Core
import com.rvc.app.nativeengine.LiveVoiceParams
import com.rvc.app.nativeengine.PitchBy
import com.rvc.app.nativeengine.VoiceParamDefaults
import com.rvc.app.rack.AirTouch
import com.rvc.app.rack.BandShape
import com.rvc.app.rack.Exciter
import com.rvc.app.rack.ProLimits
import com.rvc.app.rack.ProRack
import com.rvc.app.rack.RackKnob
import com.rvc.app.rack.RackKnobs
import com.rvc.app.rack.RackPreset
import com.rvc.app.rack.bands

/** 手机上的东西写成回答里的样子。调音和机架写出来的字段，原样就能再交给改它们的工具。 */
internal object McpFaces {
    const val AUTO = "auto"
    const val OFF = "off"
    val PITCH: Int = VoiceParamDefaults.PITCH_LIMIT.toInt()

    val vitalities: Map<String, VitalityPreset> = VitalityPreset.entries.associateBy { it.name.lowercase() }
    val presets: Map<String, RackPreset> = RackPreset.entries.associateBy { it.id }
    val airs: Map<String, AirTouch> = AirTouch.entries.associateBy { it.name.lowercase() }

    /** 场景：机架和人声参数一起换。「去闷」在机架预设里，「不加工」就是关掉总开关。 */
    val scenes: Map<String, EchidnaRackPresets.Preset> = EchidnaRackPresets.all
        .filter { it.id != EchidnaRackPresets.Id.BYPASS && it.id != EchidnaRackPresets.Id.CLEAR }.associateBy { it.id.name.lowercase() }
    val cores: Map<String, F0Core> = F0Core.entries.associateBy { it.key }
    val pitchBys: Map<String, PitchBy> = PitchBy.entries.associateBy { it.key }
    val shapes: Map<String, BandShape> = BandShape.entries.associateBy { it.key }

    fun engine(mode: EngineMode): String = when (mode) {
        EngineMode.OFF, EngineMode.BYPASS -> OFF
        EngineMode.STARTING, EngineMode.RUNNING -> "starting"
        EngineMode.PREVIEW, EngineMode.INJECTING -> "running"
        EngineMode.STOPPING -> "stopping"
        EngineMode.FAILED -> "failed"
    }

    private fun route(route: HearingRoute): String = when (route) {
        HearingRoute.HEADPHONES -> "headphones"
        HearingRoute.SPEAKER -> "speaker"
        HearingRoute.UNKNOWN -> "unknown"
    }

    fun voice(voice: PhoneVoice?): Map<String, Any?>? =
        voice?.let { linkedMapOf("roleId" to it.id, "name" to it.name, "pitched" to it.pitched, "hasIndex" to it.indexed) }

    /** 存着的数可能比能调的范围还大，报的是引擎真正用的。 */
    fun tuning(t: Tuning, lively: VitalityLook): Map<String, Any?> {
        val used = LiveVoiceParams.clamped(t.tone, t.index, t.rms, t.protect, t.formant, t.vitality ?: 0, t.formantExact, t.pro.prosody, t.pro.pitchBy)
        val prosody = used.prosody
        return linkedMapOf(
            "pitch" to (t.pitch ?: 0).coerceIn(-PITCH, PITCH), "pitchFine" to hundredths(used.pitchShift), "formant" to hundredths(used.formantShift), "indexRate" to hundredths(used.indexRate),
            "protect" to hundredths(used.protect), "rmsMix" to hundredths(used.rmsMix),
            "vitality" to linkedMapOf<String, Any?>("preset" to (if (used.vitality == 0) OFF else lively.preset?.name?.lowercase()), "strength" to used.vitality),
            "f0Method" to used.pitchBy.key,
            "prosodyPro" to linkedMapOf(
                "rangeScale" to hundredths(prosody.rangeScale), "tailLift" to hundredths(prosody.tailLift),
                "targetRefHz" to hundredths(prosody.targetHz), "compressRatio" to hundredths(prosody.compress),
            ),
        )
    }

    /** 活力现在有没有起作用。 */
    fun lively(look: VitalityLook): String = if (look.pitched) works(look.verdict) else FLAT

    /** T-236：韵律的几根细杆有没有起作用。句尾那一根不用知道说话人多高。 */
    fun prosody(look: VitalityLook): String = when {
        !look.pro.prosody.shapes && look.pro.prosody.tailLift == 0f -> OFF
        !look.pitched -> FLAT
        !look.pro.prosody.shapes -> works(VitalityPlan.Verdict.READY)
        else -> works(look.proVerdict)
    }

    private const val FLAT = "this_voice_has_no_pitch"
    private fun works(it: VitalityPlan.Verdict): String = when (it) {
        VitalityPlan.Verdict.OFF -> OFF
        VitalityPlan.Verdict.NO_PROFILE -> "needs_voice_profile"
        VitalityPlan.Verdict.MISALIGNED -> "pitch_too_far"
        VitalityPlan.Verdict.READY -> "active"
    }

    fun rack(live: EchidnaRack.Params): Map<String, Any?> {
        val p = live.split()
        val air = p.pro?.exciter
        return linkedMapOf(
            "master" to p.masterEnabled,
            "highpass" to linkedMapOf("on" to p.highpassOn, "hz" to p.highpassHz.coerceIn(RackKnobs.HIGHPASS.range)),
            "eq" to linkedMapOf(
                "on" to p.eqOn,
                // 不写是第几段：整份交回来就是整套换成这几段，不会和当时机架上的混在一起。
                "bands" to p.bands().map { linkedMapOf("hz" to it.hz, "gainDb" to it.gainDb, "q" to it.q, "type" to it.shape.key) },
            ),
            "deesser" to linkedMapOf("on" to p.deesserOn, "hz" to p.deesserHz, "thresholdDb" to p.deesserThresholdDb, "maxCutDb" to p.deesserMaxCutDb),
            "compressor" to linkedMapOf(
                "on" to p.compOn, "thresholdDb" to p.compThresholdDb, "ratio" to p.compRatio, "attackMs" to p.compAttackMs,
                "releaseMs" to p.compReleaseMs, "makeupDb" to p.compMakeupDb, "kneeDb" to (p.pro?.kneeDb ?: ProRack.KNEE_DB),
            ),
            "exciter" to (air ?: Exciter()).let { linkedMapOf("on" to (air != null), "freqHz" to it.hz, "drive" to it.drive, "mix" to it.mix) },
            "reverb" to linkedMapOf("on" to p.reverbOn, "wetPercent" to p.reverbWetPercent),
            "gate" to linkedMapOf("on" to p.gateOn, "thresholdDb" to p.gateThresholdDb),
            "micLowCut" to linkedMapOf("on" to (p.captureHz > 0f), "hz" to (if (p.captureHz > 0f) p.captureHz else EchidnaRack.PRE_HIGHPASS_MAX_HZ)),
        )
    }

    /** 听起来是哪一套，和机架页写的一样。 */
    fun rackName(live: EchidnaRack.Params): String = RecipeFit.rackName(live)

    fun status(desk: McpDesk, now: PhoneNow, grant: McpGrant): Map<String, Any?> = linkedMapOf(
        "app" to linkedMapOf("version" to desk.version, "build" to desk.build),
        "epoch" to grant.epoch,
        "granted" to grant.scopes.map { it.key },
        "voice" to voice(now.voice),
        "engine" to linkedMapOf("state" to engine(now.engine), "channel" to now.channel, "sending" to now.sending, "problem" to now.trouble),
        "earback" to linkedMapOf("on" to now.earback.on, "wanted" to now.earback.wanted, "volume" to now.earbackVolume, "output" to route(now.earback.route)),
        "f0" to linkedMapOf("choice" to (now.f0?.key ?: AUTO), "inUse" to now.f0InUse),
        "streamEar" to linkedMapOf("on" to (now.ear == com.rvc.app.nativeengine.StreamEarMode.LIVE), "ready" to now.earReady),
        "tuning" to tuning(now.tuning, now.vitality),
        "vitalityState" to lively(now.vitality),
        "prosodyState" to prosody(now.vitality),
        "rackName" to rackName(now.tuning.rack),
        "rack" to rack(now.tuning.rack),
        "phone" to linkedMapOf("appOnScreen" to now.inFront, "microphoneAllowed" to now.microphone),
    )

    private fun hundredths(v: Float): Float = Math.round(v * 100f) / 100f

    // ---- 参数表

    fun RackKnob.field(about: String = ""): Map<String, Any?> = McpSchema.number(range, listOf(label, unit.trim(), about).filter(String::isNotEmpty).joinToString("，"))

    val tuningFields: Array<Pair<String, Map<String, Any?>>> = arrayOf(
        "pitch" to McpSchema.whole(-PITCH..PITCH, "音调，半音。男声变女声常用 +8 到 +16。只写它，微调的零头就归零"),
        "pitchFine" to McpSchema.number(-VoiceParamDefaults.PITCH_LIMIT..VoiceParamDefaults.PITCH_LIMIT, "同一个音调，细到 0.05 半音，比如 11.35。写了它就听它的，pitch 不用写"),
        "formant" to McpSchema.number(-VoiceParamDefaults.FORMANT_LIMIT..VoiceParamDefaults.FORMANT_LIMIT, "共振峰，半音，精确到 0.01。正数声道更细、更年轻"),
        "indexRate" to McpSchema.number(0f..1f, "音色度：多大程度往目标音色靠，没有索引文件的音色不起作用"),
        "protect" to McpSchema.number(0f..0.5f, "辅音保护：越小保护越强，0.5 是关"),
        "rmsMix" to McpSchema.number(0f..1f, "音量比：0 跟着你说话的轻重，1 是模型自己的"),
        "vitality" to McpSchema.table(
            "preset" to McpSchema.word(listOf(OFF) + vitalities.keys, "免夹嗓的档位：off 关，sassy 飒爽御姐，girl 活力少女。换档会一起换共振峰和机架，还需要 rack.write"),
            "strength" to McpSchema.whole(0..100, "只改起伏放大的强度。0 是关，关掉时机架也回到套之前，还需要 rack.write"),
            about = "免夹嗓 · 语调活力。要先在手机上录过自己的音高。换档或关掉会把 prosodyPro 清回默认",
        ),
        "f0Method" to McpSchema.word(pitchBys.keys, "这个音色自己用哪个音高算法：inherit 跟着手机设置，auto 按手机自动选。变声中也能换，声音不停；手机里没有的会用别的顶上"),
        "prosodyPro" to McpSchema.table(
            "rangeScale" to McpSchema.number(Prosody.RANGE, "语调起伏乘几倍，1 是原样，小于 1 更平。和 vitality 的放大乘在一起"),
            "tailLift" to McpSchema.number(Prosody.TAIL, "一句话收尾时抬几个半音，负数是压低，0 是不动"),
            "targetRefHz" to McpSchema.number(0f..Prosody.TARGET_HZ.endInclusive, "朝哪个音高收拢，Hz，70 到 450；0 是用音色自己的中心。要配 compressRatio 才听得出来"),
            "compressRatio" to McpSchema.number(Prosody.COMPRESS, "往那个音高收拢多少：0 不收，0.3 左右自然，1 就是一条平线"),
            about = "比免夹嗓更细的韵律。除了 tailLift，都要先在手机上录过自己的音高",
        ),
    )

    val rackFields: Array<Pair<String, Map<String, Any?>>> = arrayOf(
        "master" to McpSchema.flag("机架总开关。关着时别的都听不到"),
        "preset" to McpSchema.word(presets.keys, presets.entries.joinToString("，", "先换成这一套，再照别的参数改：") { "${it.key} ${it.value.title}" }),
        "scene" to McpSchema.word(scenes.keys, scenes.entries.joinToString("，", "场景会连音调、音色度这些一起改，还需要 voice.write：") { "${it.key} ${it.value.title}" }),
        "air" to McpSchema.word(airs.keys, airs.entries.joinToString("，", "空气感，动的是五段均衡的第五段和去齿音；均衡换成过别的几段的话，先回到五段：") { "${it.key} ${it.value.title}" }),
        "highpass" to McpSchema.table("on" to McpSchema.flag("开关"), "hz" to RackKnobs.HIGHPASS.field(), about = "变声后切掉低频"),
        "eq" to McpSchema.table(
            "on" to McpSchema.flag("开关"),
            "bands" to McpSchema.list(
                McpSchema.table(
                    "band" to McpSchema.whole(1..ProLimits.BANDS, "改现在的第几段，从 1 数。比现有的多一段就是加一段"),
                    "hz" to McpSchema.number(ProLimits.HZ, "频率 Hz：peak 是中心，搁架是抬到一半的地方。新的一段必须写"),
                    "gainDb" to McpSchema.number(ProLimits.GAIN_DB, "增益 dB，新的一段不写是 0"),
                    "q" to McpSchema.number(ProLimits.Q, "窄度 Q，新的一段不写是 0.9。搁架超过 0.7 拐弯处会鼓起来"),
                    "type" to McpSchema.word(shapes.keys, "peak 峰，lowshelf 低处整片，highshelf 高处整片。新的一段不写是 peak"),
                ),
                "每段都写 band 是只改那几段；都不写 band 是整套换成这几段", ProLimits.BANDS, least = 1,
            ),
            about = "变声后的均衡，平时五段，最多十段。抬得太多会自动让出余量。手机页面上只拖得动五段、±6 dB 以内的，超出的在那里只能看",
        ),
        "deesser" to McpSchema.table(
            "on" to McpSchema.flag("开关"), "hz" to RackKnobs.SOFTEN_HZ.field(), "thresholdDb" to RackKnobs.SOFTEN_AT.field(), "maxCutDb" to RackKnobs.SOFTEN_MOST.field(),
            about = "去齿音",
        ),
        "compressor" to McpSchema.table(
            "on" to McpSchema.flag("开关"), "thresholdDb" to RackKnobs.SQUEEZE_AT.field(), "ratio" to RackKnobs.SQUEEZE_RATIO.field(),
            "attackMs" to RackKnobs.SQUEEZE_ATTACK.field(), "releaseMs" to RackKnobs.SQUEEZE_RELEASE.field(), "makeupDb" to RackKnobs.SQUEEZE_LIFT.field(),
            "kneeDb" to McpSchema.number(ProLimits.KNEE_DB, "拐弯有多软，dB。平时 6，0 是硬拐弯"),
            about = "压缩：音量更稳",
        ),
        "exciter" to McpSchema.table(
            "on" to McpSchema.flag("开关。写了下面的数、没写关，就是打开"),
            "freqHz" to McpSchema.number(ProLimits.AIR_HZ, "从哪里往上加，Hz"),
            "drive" to McpSchema.number(ProLimits.DRIVE, "推多狠，%"),
            "mix" to McpSchema.number(ProLimits.MIX, "混回去多少，%"),
            about = "谐波激励：给高处添一点新的泛音，适合发闷、缺气的音色",
        ),
        "reverb" to McpSchema.table("on" to McpSchema.flag("开关"), "wetPercent" to RackKnobs.ROOM.field(), about = "混响"),
        "gate" to McpSchema.table("on" to McpSchema.flag("开关"), "thresholdDb" to RackKnobs.GATE.field(), about = "噪声门，在麦克风那一头，所有音色共用"),
        "micLowCut" to McpSchema.table("on" to McpSchema.flag("开关"), "hz" to RackKnobs.MIC_LOW_CUT.field(), about = "收麦时滤低频，所有音色共用"),
    )
}
