/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.EchidnaRack
import com.rvc.app.EchidnaRackPresets
import com.rvc.app.EngineMode
import com.rvc.app.HearingRoute
import com.rvc.app.audio.RecipeFit
import com.rvc.app.audio.Tuning
import com.rvc.app.audio.VitalityLook
import com.rvc.app.audio.VitalityPlan
import com.rvc.app.audio.VitalityPreset
import com.rvc.app.nativeengine.F0Core
import com.rvc.app.nativeengine.LiveVoiceParams
import com.rvc.app.nativeengine.VoiceParamDefaults
import com.rvc.app.rack.AirTouch
import com.rvc.app.rack.EqLimits
import com.rvc.app.rack.RackKnob
import com.rvc.app.rack.RackKnobs
import com.rvc.app.rack.RackPreset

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
        val used = LiveVoiceParams.clamped((t.pitch ?: 0).toFloat(), t.index, t.rms, t.protect, t.formant, t.vitality ?: 0, t.formantExact)
        return linkedMapOf(
            "pitch" to used.pitchShift.toInt(), "formant" to hundredths(used.formantShift), "indexRate" to hundredths(used.indexRate),
            "protect" to hundredths(used.protect), "rmsMix" to hundredths(used.rmsMix),
            "vitality" to linkedMapOf<String, Any?>("preset" to (if (used.vitality == 0) OFF else lively.preset?.name?.lowercase()), "strength" to used.vitality),
        )
    }

    /** 活力现在有没有起作用。 */
    fun lively(look: VitalityLook): String = when {
        !look.pitched -> "this_voice_has_no_pitch"
        else -> when (look.verdict) {
            VitalityPlan.Verdict.OFF -> OFF
            VitalityPlan.Verdict.NO_PROFILE -> "needs_voice_profile"
            VitalityPlan.Verdict.MISALIGNED -> "pitch_too_far"
            VitalityPlan.Verdict.READY -> "active"
        }
    }

    fun rack(live: EchidnaRack.Params): Map<String, Any?> {
        val p = live.split()
        return linkedMapOf(
            "master" to p.masterEnabled,
            "highpass" to linkedMapOf("on" to p.highpassOn, "hz" to p.highpassHz.coerceIn(RackKnobs.HIGHPASS.range)),
            "eq" to linkedMapOf(
                "on" to p.eqOn,
                "bands" to p.eqHz.indices.map { linkedMapOf("band" to it + 1, "hz" to p.eqHz[it], "gainDb" to p.eqGains[it], "q" to p.eqQ[it]) },
            ),
            "deesser" to linkedMapOf("on" to p.deesserOn, "hz" to p.deesserHz, "thresholdDb" to p.deesserThresholdDb, "maxCutDb" to p.deesserMaxCutDb),
            "compressor" to linkedMapOf(
                "on" to p.compOn, "thresholdDb" to p.compThresholdDb, "ratio" to p.compRatio, "attackMs" to p.compAttackMs,
                "releaseMs" to p.compReleaseMs, "makeupDb" to p.compMakeupDb,
            ),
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
        "rackName" to rackName(now.tuning.rack),
        "rack" to rack(now.tuning.rack),
        "phone" to linkedMapOf("appOnScreen" to now.inFront, "microphoneAllowed" to now.microphone),
    )

    private fun hundredths(v: Float): Float = Math.round(v * 100f) / 100f

    // ---- 参数表

    fun RackKnob.field(about: String = ""): Map<String, Any?> = McpSchema.number(range, listOf(label, unit.trim(), about).filter(String::isNotEmpty).joinToString("，"))

    val tuningFields: Array<Pair<String, Map<String, Any?>>> = arrayOf(
        "pitch" to McpSchema.whole(-PITCH..PITCH, "音调，半音。男声变女声常用 +8 到 +16"),
        "formant" to McpSchema.number(-VoiceParamDefaults.FORMANT_LIMIT..VoiceParamDefaults.FORMANT_LIMIT, "共振峰，半音，精确到 0.01。正数声道更细、更年轻"),
        "indexRate" to McpSchema.number(0f..1f, "音色度：多大程度往目标音色靠，没有索引文件的音色不起作用"),
        "protect" to McpSchema.number(0f..0.5f, "辅音保护：越小保护越强，0.5 是关"),
        "rmsMix" to McpSchema.number(0f..1f, "音量比：0 跟着你说话的轻重，1 是模型自己的"),
        "vitality" to McpSchema.table(
            "preset" to McpSchema.word(listOf(OFF) + vitalities.keys, "免夹嗓的档位：off 关，sassy 飒爽御姐，girl 活力少女。换档会一起换共振峰和机架，还需要 rack.write"),
            "strength" to McpSchema.whole(0..100, "只改起伏放大的强度。0 是关，关掉时机架也回到套之前，还需要 rack.write"),
            about = "免夹嗓 · 语调活力。要先在手机上录过自己的音高",
        ),
    )

    private val eqAbout = EqLimits.HZ.mapIndexed { i, hz -> "${i + 1}: ${hz.start.toInt()}–${hz.endInclusive.toInt()}" }.joinToString("，")
    val rackFields: Array<Pair<String, Map<String, Any?>>> = arrayOf(
        "master" to McpSchema.flag("机架总开关。关着时别的都听不到"),
        "preset" to McpSchema.word(presets.keys, presets.entries.joinToString("，", "先换成这一套，再照别的参数改：") { "${it.key} ${it.value.title}" }),
        "scene" to McpSchema.word(scenes.keys, scenes.entries.joinToString("，", "场景会连音调、音色度这些一起改，还需要 voice.write：") { "${it.key} ${it.value.title}" }),
        "air" to McpSchema.word(airs.keys, airs.entries.joinToString("，", "空气感：") { "${it.key} ${it.value.title}" }),
        "highpass" to McpSchema.table("on" to McpSchema.flag("开关"), "hz" to RackKnobs.HIGHPASS.field(), about = "变声后切掉低频"),
        "eq" to McpSchema.table(
            "on" to McpSchema.flag("开关"),
            "bands" to McpSchema.list(
                McpSchema.table(
                    "band" to McpSchema.whole(1..EqLimits.HZ.size, "第几段"),
                    "hz" to McpSchema.number(EqLimits.HZ.first().start..EqLimits.HZ.last().endInclusive, "中心频率 Hz，每段的范围：$eqAbout"),
                    "gainDb" to McpSchema.number(-EqLimits.GAIN_DB..EqLimits.GAIN_DB, "增益 dB"),
                    "q" to McpSchema.number(EqLimits.Q_MIN..EqLimits.Q_MAX, "窄度 Q"),
                    need = listOf("band"),
                ),
                "只写要改的那几段", EqLimits.HZ.size,
            ),
            about = "变声后的五段均衡",
        ),
        "deesser" to McpSchema.table(
            "on" to McpSchema.flag("开关"), "hz" to RackKnobs.SOFTEN_HZ.field(), "thresholdDb" to RackKnobs.SOFTEN_AT.field(), "maxCutDb" to RackKnobs.SOFTEN_MOST.field(),
            about = "去齿音",
        ),
        "compressor" to McpSchema.table(
            "on" to McpSchema.flag("开关"), "thresholdDb" to RackKnobs.SQUEEZE_AT.field(), "ratio" to RackKnobs.SQUEEZE_RATIO.field(),
            "attackMs" to RackKnobs.SQUEEZE_ATTACK.field(), "releaseMs" to RackKnobs.SQUEEZE_RELEASE.field(), "makeupDb" to RackKnobs.SQUEEZE_LIFT.field(),
            about = "压缩：音量更稳",
        ),
        "reverb" to McpSchema.table("on" to McpSchema.flag("开关"), "wetPercent" to RackKnobs.ROOM.field(), about = "混响"),
        "gate" to McpSchema.table("on" to McpSchema.flag("开关"), "thresholdDb" to RackKnobs.GATE.field(), about = "噪声门，在麦克风那一头，所有音色共用"),
        "micLowCut" to McpSchema.table("on" to McpSchema.flag("开关"), "hz" to RackKnobs.MIC_LOW_CUT.field(), about = "收麦时滤低频，所有音色共用"),
    )
}
