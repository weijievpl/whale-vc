/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.net.URI
import java.util.Locale

/** 换声之前是谁、在做什么。先列说话的，再列唱歌的。 */
internal enum class SampleVoice(val label: String, val base: String, val kind: String) {
    FEMALE_SPEAKING("女声说话", "female", "speaking"),
    MALE_SPEAKING("男声说话", "male", "speaking"),
    FEMALE_SINGING("女声唱歌", "female", "singing"),
    MALE_SINGING("男声唱歌", "male", "singing"),
}

/** 换声的时候调高了多少，按先后挑默认的那个。 */
internal enum class SamplePitch(val label: String, val steps: Long) { SAME("原调", 0L), UP("高八度", 12L), DOWN("低八度", -12L) }

internal data class SampleCell(val voice: SampleVoice, val pitch: SamplePitch)

/**
 * VoiceModels 给每个音色做好的几段样音（纯 JVM）：女声、男声，说话、唱歌，原调、高八度、低八度，有哪几样看那一页写了哪几样。
 *
 * 样音的地址只写在那个音色自己的网页里。网页当成一段字来读，只找写着样音的那一行，不执行它；
 * 地址一定要在放样音的那一个地方，别处的一概不要。没有的就是没有，不拿别的样音变个调来顶。
 */
internal class VoiceSamples private constructor(private val urls: Map<SampleCell, String>) {
    /** 一开始选哪段：先找原调，再找高八度、低八度，每一样里女声说话排最前。 */
    val first: SampleCell = SamplePitch.entries.firstNotNullOf { pitch -> SampleVoice.entries.map { SampleCell(it, pitch) }.firstOrNull { it in urls } }

    fun url(cell: SampleCell): String? = urls[cell]
    operator fun contains(cell: SampleCell): Boolean = cell in urls
    operator fun contains(voice: SampleVoice): Boolean = SamplePitch.entries.any { SampleCell(voice, it) in urls }

    /** 换成 [voice] 以后停在哪个调上：原来的还有就不动。 */
    fun nearest(voice: SampleVoice, pitch: SamplePitch): SampleCell? = (listOf(pitch) + SamplePitch.entries).map { SampleCell(voice, it) }.firstOrNull { it in urls }

    companion object {
        /** 一页最多写几段，再多就不是我们认识的那种网页了。 */
        const val MOST = 64
        private const val HOST = "s3.us-west-000.backblazeb2.com"
        private const val FOLDER = "/bbvoe3/"
        private const val LONGEST = 2_048

        private val list = Regex("\\bconst\\s+samples\\s*=\\s*(?=\\[)")

        /** 这张卡在那边的编号；不是那一家的、网页地址对不上的为 null，也就没有样音可听。 */
        fun idOf(card: ModelScopeCatalog.ModelCard): String? {
            if (card.source != CommunitySource.VOICE_MODELS) return null
            val id = card.repoId.substringAfter('/', "")
            return id.takeIf { VoiceModelsCatalog.page(it) == card.modelUrl }
        }

        /** 读不懂、写了两遍、一段能放的都没有，都为 null。 */
        fun read(html: String): VoiceSamples? {
            val at = list.findAll(html).take(2).toList().singleOrNull()?.range?.last?.plus(1) ?: return null
            val said = runCatching { StrictJson(html, at).read() }.getOrNull() as? List<*> ?: return null
            if (said.size > MOST) return null
            val urls = LinkedHashMap<SampleCell, String>()
            for (each in said) {
                val row = each as? Map<*, *> ?: continue
                if ((row["sample_id"] as? String).isNullOrBlank()) continue
                val voice = SampleVoice.entries.firstOrNull { it.base == row["base"] && it.kind == row["kind"] } ?: continue
                val pitch = SamplePitch.entries.firstOrNull { it.steps == row["pitch"] } ?: continue
                val url = (row["audio_url"] as? String)?.let(::address) ?: continue
                urls.putIfAbsent(SampleCell(voice, pitch), url)
            }
            return if (urls.isEmpty()) null else VoiceSamples(urls)
        }

        /** 只认放样音的那一个地方的 `.mp3`；带账号、带参数、往上跳、把斜杠藏起来的都不要。 */
        fun address(raw: String): String? {
            if (raw.length > LONGEST || raw.any { it <= ' ' || it > '~' || it == '\\' }) return null
            val uri = runCatching { URI(raw) }.getOrNull() ?: return null
            val path = uri.rawPath.orEmpty()
            val hidden = path.lowercase(Locale.ROOT).let { "%2f" in it || "%5c" in it || "%2e" in it || "%25" in it || "%00" in it }
            val fine = uri.scheme == "https" && uri.host == HOST && uri.port in setOf(-1, 443) && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                path.startsWith(FOLDER) && path.endsWith(".mp3") && !hidden && path.drop(1).split('/').none { it.isEmpty() || it == "." || it == ".." }
            return raw.takeIf { fine }
        }
    }
}
