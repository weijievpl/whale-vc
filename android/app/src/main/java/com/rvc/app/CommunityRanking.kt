/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.Locale
import kotlin.math.log10

/**
 * 社区搜索结果怎么摆（纯 JVM，只看搜索时已经拿到的名字、标签和数字，不为它多问一次网络）。
 *
 * 不推荐谁，也不藏谁：不像音色的沉到这一批的最后，一位作者连着传了几百个的先折起来，点一下就在原处摆出来。
 */
internal object CommunityRanking {
    /** 为什么往后放。[label] 写在卡片上；为 null 的卡片上已经另有说明。 */
    enum class Aside(val label: String?) {
        SHUT(null),
        PAID("写着要付费"),
        SOFTWARE("像是底模或软件"),
        OTHER("不像 RVC 音色"),
    }

    /** 训练用的底模、整套软件。`Alice_rmvpe_e200` 这种只是写了用什么训练的，不算。 */
    private val software = Regex(
        "(?<![a-z])(?:basic|base)[ _.-]?models?(?![a-z])|(?<![a-z])pre-?train(?:ed|s)?(?![a-z])|(?<![a-z])(?:windows|linux|macos|rvc)[ _.-]packages?(?![a-z])|" +
            "(?<![a-z])(?:web-?ui|installer|docker|runtime|toolkit|colab|kaggle|notebook)(?![a-z])|(?:底|基础)模型?|预训练|整合包|安装包|懒人包|运行环境|源码|一键(?:运行|启动|安装|部署)|" +
            "^(?:rvc[ _.-])?(?:rmvpe|hubert|contentvec|fcpe)(?:[ _.-](?:base|large|soft|model|onnx|pt))?$",
        RegexOption.IGNORE_CASE,
    )
    private val paid = Regex("(?<![不免非没未])(?<!无需|不用|不需)(?:付费|收费|有偿|售卖|出售)")

    /** 对方平台自己给的类别：画图的、聊天的、认图的。 */
    private val otherKinds = Regex(
        "lora|text-to-image|text-to-video|text2video.*|image-to-video|image-to-image|text-generation.*|gguf|llama.*|qwen.*|mistral|gemma.*|beit|swin|vit|peft|diffusers|" +
            "image-classification|text-classification|object-detection",
        RegexOption.IGNORE_CASE,
    )
    private val voiceKinds = setOf("rvc", "voice-conversion", "audio-to-audio", "singing-voice-conversion", "voice-changer")
    private val apple = Regex("(?<![a-z])mlx(?![a-z])", RegexOption.IGNORE_CASE)

    /** 别的变声、念字工具的模型。名字里同时写着 RVC 的不算。大写的 TTS 连在别的字后面也认，`Alan Watts` 不认。 */
    private val otherTools = Regex(
        "(?i:(?<![a-z])(?:gpt[ _.-]?)?so[ _.-]?vits|cosy[ _.-]?voice|diffsinger|f5[ _.-]?tts|fish[ _.-]?speech|bert[ _.-]?vits|(?<![a-z])x?tts(?![a-z])|(?<![a-z])lora(?![a-z]))|TTS(?![a-z])",
    )
    private val rvc = Regex("rvc", RegexOption.IGNORE_CASE)

    fun aside(card: ModelScopeCatalog.ModelCard): Aside? {
        val names = listOfNotNull(card.name, card.displayName)
        val voice = card.tags.any { it.lowercase(Locale.ROOT) in voiceKinds }
        return when {
            // VoiceModels 只收音色，标题里写着 OG Pretrain 的说的是拿什么训练的。
            card.source != CommunitySource.VOICE_MODELS && names.any(software::containsMatchIn) -> Aside.SOFTWARE
            names.any(paid::containsMatchIn) -> Aside.PAID
            apple.containsMatchIn(card.name) || card.tags.any { it.equals("mlx", ignoreCase = true) } -> Aside.OTHER
            !voice && card.tags.any(otherKinds::matches) -> Aside.OTHER
            !voice && names.none(rvc::containsMatchIn) && names.any(otherTools::containsMatchIn) -> Aside.OTHER
            !card.usable || card.needsAccount || card.outside -> Aside.SHUT
            else -> null
        }
    }

    /** 往后放的挪到这一批的最后，其余先后不变。只动刚来的这一批，已经摆出来的不挪。 */
    fun sink(batch: List<ModelScopeCatalog.ModelCard>): List<ModelScopeCatalog.ModelCard> {
        val (down, up) = batch.partition { aside(it) != null }
        return up + down
    }

    /**
     * 搜的是哪一类，就把写着那一类的往前、写着别一类的往后（[CommunityAim]），只动刚来的这一批。
     * 「综合」按权重排；按下载、收藏、时间排的，只分「对路、没写、不对路」三段，每一段里还是原来的先后。
     */
    fun aimed(batch: List<ModelScopeCatalog.ModelCard>, aim: CommunityAim, sort: ModelScopeCatalog.SortBy): List<ModelScopeCatalog.ModelCard> {
        if (aim.weights.isEmpty()) return batch
        val fit = batch.map { it to aim.of(it) }
        return fit.sortedByDescending { (_, weight) -> if (sort == ModelScopeCatalog.SortBy.OVERALL) weight else weight.compareTo(0) }.map { it.first }
    }

    /**
     * 「综合」用的分数：下载和收藏取对数，再看有没有索引、写没写 48k、是不是合集、有没有许可。
     * 两家的下载数不是一回事（魔搭是累计，HuggingFace 是近 30 天），所以只在同一家的同一页里比。
     */
    fun score(card: ModelScopeCatalog.ModelCard): Double =
        30 * log10(1.0 + (card.downloads ?: 0L)) + 20 * log10(1.0 + (card.likes ?: 0L)) +
            (if (mentionsRvc(card)) 20 else 0) + (if (card.inside?.contains(ModelScopeCatalog.FileKind.INDEX) == true) 10 else 0) +
            (if (is48k(card)) 8 else 0) + (if (isCollection(card)) 6 else 0) + (if (card.license.isNullOrBlank()) 0 else 5)

    private fun mentionsRvc(card: ModelScopeCatalog.ModelCard) = rvc.containsMatchIn("${card.name} ${card.displayName.orEmpty()} ${card.tags.joinToString(" ")}")

    // ---- 卡片上的小标签 ----

    private val rate48 = Regex("(?<![0-9a-z.])48(?:\\s?k(?:hz)?|000)(?![0-9a-z])", RegexOption.IGNORE_CASE)
    private val collection = Regex("合集|大全|全角色|归档|音色库|(?<![a-z])(?:collections?|(?<!blue[ _.-])archives?|voice[ _.-]?packs?|model[ _.-]?packs?)(?![a-z])", RegexOption.IGNORE_CASE)

    /** 一个音色连训练存档也就几个 GB，过了这个数的一定装着很多个。 */
    private const val HUGE = 10L shl 30

    private fun is48k(card: ModelScopeCatalog.ModelCard) = (listOfNotNull(voiceDisplayName(card.name), card.displayName) + card.tags).any(rate48::containsMatchIn)

    private fun isCollection(card: ModelScopeCatalog.ModelCard) =
        listOfNotNull(voiceDisplayName(card.name), card.displayName).any(collection::containsMatchIn) || (card.bytes ?: 0L) >= HUGE

    /** 名字、标签、大小里看得出来的。看不出来的不猜，不像音色的不贴。 */
    fun badges(card: ModelScopeCatalog.ModelCard): List<String> =
        if (aside(card) != null) emptyList() else listOfNotNull("大合集".takeIf { isCollection(card) }, "48k".takeIf { is48k(card) })

    // ---- 同一位作者连着一大串 ----

    /** 每 [WINDOW] 个里，同一位作者最多先摆 [SHOWN] 个。 */
    const val WINDOW = 50
    const val SHOWN = 2

    /** 全搜完了，一共也没几个的，全摆出来，不折。 */
    const val FEW = 10

    /** 点开以后，框里一次先摆这么多个，再多的一批一批往下加：有人一口气传了几百个。 */
    const val BOX = 10

    /** 一位作者折起来的 [rest]，跟着他先摆出来的最后一张卡。[open] 是点开了：就摆在那张卡里的框中，列表别处不再出现。 */
    data class Fold(val author: String, val rest: List<ModelScopeCatalog.ModelCard>, val open: Boolean) {
        val count: Int get() = rest.size
    }

    /** [cards] 是列表里一张张摆的；[folds] 按卡片的 key 找那张卡里折着的。两边合起来一个不少，也没有哪个出现两次。 */
    class Crowd(val cards: List<ModelScopeCatalog.ModelCard>, val folds: Map<String, Fold>)

    /** VoiceModels 上没写是谁传的，各算各的，不能当成同一个人。 */
    fun authorOf(card: ModelScopeCatalog.ModelCard): String = whose(card)?.let { "${card.source}:$it" } ?: card.key

    private fun whose(card: ModelScopeCatalog.ModelCard): String? =
        (if (card.source == CommunitySource.VOICE_MODELS) card.author else card.namespace)?.lowercase(Locale.ROOT)

    /**
     * [words] 是搜的字：就是在找这位作者的，不折。[open] 是人点开了的那几位。[done] 是后面再没有了。
     * 谁折起来只看排在他前面的，所以往下接着加载，已经摆出来的不会忽然少一张。
     */
    fun crowd(cards: List<ModelScopeCatalog.ModelCard>, words: String?, open: Set<String>, done: Boolean): Crowd {
        if (done && cards.size <= FEW) return Crowd(cards, emptyMap())
        val wanted = words.orEmpty().lowercase(Locale.ROOT).split(' ').map(::plain).filter { it.length >= 3 && it != "rvc" }
        val had = HashMap<Pair<Int, String>, Int>()
        val anchors = HashMap<String, String>()
        val folded = LinkedHashMap<String, MutableList<ModelScopeCatalog.ModelCard>>()
        val shown = cards.filterIndexed { i, card ->
            val author = authorOf(card)
            val spot = i / WINDOW to author
            val before = had[spot] ?: 0
            had[spot] = before + 1
            when {
                before < SHOWN -> {
                    if (author !in folded) anchors[author] = card.key
                    true
                }
                wanted.any { plain(whose(card).orEmpty()).startsWith(it) } -> true
                else -> {
                    folded.getOrPut(author) { ArrayList() }.add(card)
                    false
                }
            }
        }
        return Crowd(shown, folded.entries.associate { (author, rest) -> anchors.getValue(author) to Fold(author, rest, author in open) })
    }

    private fun plain(name: String) = name.filter(Char::isLetterOrDigit)
}
