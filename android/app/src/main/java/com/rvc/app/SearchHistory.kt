/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 搜过什么（阻塞读写，在后台线程上调用）。只存在这台手机里，换机、备份都不带走。
 *
 * 只记点过搜索的，而且只记认得出来的那几个词（[SearchIntent.words]）：打了没搜的、网址、没认出来的长句和真人的名字，一个字都不留。
 * 读出来的每一条都按现在的词表再认一遍，以后哪个词改成不许搜了，存着的也跟着没了。
 */
internal class SearchHistory(
    private val file: () -> File,
    private val reader: () -> SearchReader = { SearchReader.shared },
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class Entry(val words: String, val at: Long)

    /** [on] 为 false 是人关掉了，不再记新的。 */
    data class Kept(val entries: List<Entry> = emptyList(), val on: Boolean = true)

    fun read(): Kept {
        val saved = ShelfFile.read(file()) ?: return Kept()
        val list = saved.optJSONArray("words") ?: JSONArray()
        val entries = (0 until minOf(list.length(), MOST * 2)).mapNotNull { list.optJSONObject(it) }.mapNotNull { item ->
            val words = item.optString("w").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Entry(words, item.optLong("at"))
        }
        return Kept(entries.filter(::stands).distinctBy { it.words }.take(MOST), saved.optBoolean("on", true))
    }

    private fun stands(entry: Entry): Boolean = now() - entry.at in 0 until EXPIRE_MS && safe(reader().read(entry.words)) == entry.words

    fun remember(kept: Kept, intent: SearchIntent): Kept {
        val words = safe(intent.copy(left = emptyList()))?.takeIf { kept.on && stands(Entry(it, now())) } ?: return kept
        return save(kept.copy(entries = (listOf(Entry(words, now())) + kept.entries.filter { it.words != words && now() - it.at in 0 until EXPIRE_MS }).take(MOST)))
    }

    fun forget(kept: Kept, words: String): Kept = save(kept.copy(entries = kept.entries.filter { it.words != words }))

    fun clear(kept: Kept): Kept = save(kept.copy(entries = emptyList()))

    /** 关掉记录，已经记着的也一起清掉。 */
    fun turn(kept: Kept, on: Boolean): Kept = save(Kept(if (on) kept.entries else emptyList(), on))

    private fun save(next: Kept): Kept {
        val list = JSONArray()
        for (entry in next.entries) list.put(JSONObject().put("w", entry.words).put("at", entry.at))
        ShelfFile.write(file(), JSONObject().put("on", next.on).put("words", list).toString().toByteArray(Charsets.UTF_8))
        return next
    }

    companion object {
        const val MOST = 20
        const val EXPIRE_MS = 30L * 24 * 3_600_000L

        /** 能记进历史的写法；不能记的为 null。 */
        fun safe(intent: SearchIntent): String? =
            if (intent.real || intent.tooLong || intent.left.isNotEmpty()) null else intent.words.takeIf { it.isNotBlank() && it.length <= SearchReader.LONGEST }
    }
}
