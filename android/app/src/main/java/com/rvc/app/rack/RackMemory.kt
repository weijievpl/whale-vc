/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import com.rvc.app.RoleTags
import com.rvc.app.ShelfFile
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** 一个装好的音色。[weights] 是它几档生成器的摘要：改名、换封面、换索引都不变，换了模型就变。null = 音色列表还没读出来。 */
internal data class RackVoice(val id: String, val weights: Set<String>?, val tags: Set<String> = emptySet())

/**
 * 一个音色自己的机架。[before] 是打开「去闷」之前它自己的那一份；没有的话关掉以后跟着默认走。
 * 关掉润色也是一份：[rack] 的总开关是关的。
 */
internal data class RackNote(val weights: Set<String>, val rack: EchidnaRack.Params, val before: EchidnaRack.Params? = null) {
    /** 是不是给这个模型记的。后来补出来一档生成器，也还是它。 */
    fun fits(voice: RackVoice): Boolean = voice.weights != null && (weights == voice.weights || weights.any { it in voice.weights })
}

/**
 * T-205：每个音色记着的机架，存在应用自己的目录里，不进导出和诊断。
 * 整份先写到旁边再换上去；哪一条坏了只丢那一条，那个音色回到默认。
 */
internal class RackMemory(private val file: File) {
    fun load(): Map<String, RackNote> {
        val voices = ShelfFile.read(file)?.optJSONObject("voices") ?: return emptyMap()
        val out = HashMap<String, RackNote>()
        for (id in voices.keys()) {
            val note = voices.optJSONObject(id) ?: continue
            val rack = RackCodec.decode(note.optString("rack")) ?: continue
            val weights = note.optJSONArray("weights")?.let { list -> List(list.length()) { list.optString(it) }.toSet() }.orEmpty()
            if (weights.isNotEmpty()) out[id] = RackNote(weights, rack, RackCodec.decode(note.optString("before")))
        }
        return out
    }

    /** false = 没存上，原来那份还在。 */
    fun save(notes: Map<String, RackNote>): Boolean {
        val voices = JSONObject()
        for ((id, note) in notes) {
            val entry = JSONObject().put("weights", JSONArray(note.weights)).put("rack", RackCodec.encode(note.rack))
            note.before?.let { entry.put("before", RackCodec.encode(it)) }
            voices.put(id, entry)
        }
        return ShelfFile.write(file, JSONObject().put("schema", 1).put("voices", voices).toString().toByteArray())
    }

    companion object {
        fun forFilesDir(filesDir: File) = RackMemory(File(filesDir, "model_library/rack_memory.json"))
    }
}

/** 没调过的音色按标签挑一套：说得准的才挑，拿不准一律「自然清亮」。电竞、直播、K 歌只能自己选。 */
internal object RackMatch {
    private val sweet = listOf("甜美", "少女", "少御")
    private val deep = listOf("低沉", "磁性", "播音")

    fun pick(tags: Set<String>): RackPreset {
        fun any(words: List<String>) = tags.any { tag -> words.any { it in tag } }
        val female = RoleTags.FEMALE in tags
        val male = RoleTags.MALE in tags
        return when {
            female == male -> RackPreset.CLEAR
            female && any(sweet) && !any(deep) -> RackPreset.NEAR
            male && any(deep) && !any(sweet) -> RackPreset.RADIO
            else -> RackPreset.CLEAR
        }
    }
}
