/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.Deflater

/** 照 `tools/search-index/build_index.py` 的规矩，在测试里现做一份离线精标索引。 */
internal object IndexKit {
    /** 应用里带的那一份。 */
    val bundled: ByteArray get() = File("src/main/assets/search/v1/index.bin").readBytes()

    data class One(
        val source: CommunitySource, val place: String, val member: String, val work: String, val who: String,
        val gender: String = "", val voice: String = "", val styles: List<String> = emptyList(), val languages: List<String> = emptyList(), val scenes: List<String> = emptyList(),
        val wide: Boolean = false, val heat: Int = 0,
    )

    private fun bits(said: List<String>, all: List<String>) = said.sumOf { 1 shl all.indexOf(it) }

    fun text(rows: List<One>, sequence: Int = 1, date: String = "2026-12-29"): ByteArray {
        val works = rows.map { it.work }.distinct().sorted()
        val people = rows.map { it.work to it.who }.distinct().sortedWith(compareBy({ it.first }, { it.second }))
        val repos = rows.filter { it.source != CommunitySource.VOICE_MODELS }.map { it.place }.distinct().sorted()
        val words = works.mapIndexed { i, name -> "D\tw\t${i + 1}\t$name\t" } + people.mapIndexed { i, (work, who) -> "D\tc\t${i + 1}\t$who\t${works.indexOf(work) + 1}" } +
            repos.mapIndexed { i, name -> "D\tr\t${i + 1}\t$name\t" }
        val lines = rows.map { row ->
            val place = if (row.source == CommunitySource.VOICE_MODELS) row.place else (repos.indexOf(row.place) + 1).toString()
            listOf(
                "R", row.source.ordinal + 1, place, row.member, people.indexOf(row.work to row.who) + 1, SearchIndex.GENDERS.indexOf(row.gender), SearchIndex.VOICES.indexOf(row.voice),
                bits(row.styles, SearchIndex.STYLES), bits(row.languages, SearchIndex.LANGUAGES), bits(row.scenes, SearchIndex.SCENES), if (row.wide) 1 else 0, row.heat,
            ).joinToString("\t")
        }.sortedBy { IndexText.Place(it) }
        return (listOf("whale-search\t1\t$sequence\t$date\t${words.size}\t${lines.size}") + words + lines).joinToString("") { "$it\n" }.toByteArray()
    }

    fun index(rows: List<One>) = SearchIndex.read(text(rows))

    /** 普通的一段 gzip。 */
    fun pack(bytes: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true).apply { setInput(bytes); finish() }
        val body = ByteArrayOutputStream()
        val piece = ByteArray(16 * 1024)
        while (!deflater.finished()) body.write(piece, 0, deflater.deflate(piece))
        deflater.end()
        return wrap(body.toByteArray(), bytes)
    }

    /** 不压缩、照原样装进去的一段 gzip，好凑出正好多大。 */
    fun stored(bytes: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        val parts = bytes.toList().chunked(65_535)
        parts.forEachIndexed { i, part ->
            body.write(if (i == parts.lastIndex) 1 else 0)
            for (size in listOf(part.size, part.size.inv())) for (shift in listOf(0, 8)) body.write((size shr shift) and 0xff)
            body.write(part.toByteArray())
        }
        return wrap(body.toByteArray(), bytes)
    }

    private fun wrap(body: ByteArray, bytes: ByteArray): ByteArray {
        val tail = ByteArrayOutputStream()
        for (number in listOf(CRC32().apply { update(bytes) }.value, bytes.size.toLong())) for (i in 0..3) tail.write((number shr (8 * i)).toInt() and 0xff)
        return byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0, 0, 0, 0, 2, (-1).toByte()) + body + tail.toByteArray()
    }
}
