/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/** 点下搜索那一刻定下来的一份。之后框里怎么改、胶囊怎么删，都不影响它。 */
internal data class SearchOrder(
    val intent: SearchIntent,
    /** 人点了「按原词搜索」：条件都不算，原话照发。 */
    val raw: Boolean = false,
) {
    val text: String get() = intent.text

    /** 只按原话去问：一个条件都没认出来，或者人就要这样。 */
    val asTyped: Boolean get() = raw || intent.plain

    /** 分得清是不是同一次搜索用的：条件不一样，就不是同一份结果。 */
    val key: String get() = if (asTyped) "原词 ${text.trim()}" else listOfNotNull(intent.words, SearchPlan.typed(intent)).joinToString("|")

    val aim: CommunityAim get() = if (asTyped) CommunityWords.aim(text) else SearchPlan.aim(intent)

    fun plan(sources: List<CommunitySource>): SearchPlan = SearchPlan.of(this, sources)
}

/**
 * 拆出来的条件，向每家问哪一句（纯 JVM）。
 *
 * 第一次每家最多一句，三家最多三句；人点了「扩大搜索」，魔搭和 HuggingFace 各再补一句更宽的，VoiceModels 不补。
 * 先问是谁，再问出自哪里，再问声线，再问男女和用途，风格最多带一个。「不要」什么、「少一点」什么、打游戏还是聊天，都只在手机里排，不发出去。
 */
internal data class SearchPlan(val first: List<CommunityLane>, val wider: List<CommunityLane>, val skipped: List<CommunitySource> = emptyList()) {
    companion object {
        /** 换词的办法变了就加一：以前存的那几份是按旧办法问来的，不再当成同一份。 */
        const val EDITION = 1
        private const val RVC = ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY

        /** 一家问的头一句，和扩大时补的那一句。 */
        private class Ask(val first: String?, val wider: String? = null)

        fun of(order: SearchOrder, sources: List<CommunitySource>): SearchPlan {
            val asks = sources.map { it to if (order.asTyped) typedOnly(order.text, it, sources.size) else ask(order.intent, it) }
            return SearchPlan(
                first = asks.mapNotNull { (source, ask) -> ask.first?.let { CommunityLane(source, it) } },
                wider = asks.mapNotNull { (source, ask) -> ask.wider?.takeIf { it != ask.first && source != CommunitySource.VOICE_MODELS }?.let { CommunityLane(source, it) } },
                skipped = asks.filter { (_, ask) -> ask.first == null }.map { it.first },
            )
        }

        private fun typedOnly(text: String, source: CommunitySource, asked: Int): Ask = when {
            source != CommunitySource.VOICE_MODELS -> Ask(text.trim())
            // 那边几乎都是英文名；只选了它一家时照样问，好让人知道是真的没有。
            asked > 1 && CommunityTopic.chinese(text) -> Ask(null)
            else -> Ask(CommunityWords.withoutRvc(text))
        }

        /** 人自己打的英文、又没认出来的，原样带上。 */
        fun typed(intent: SearchIntent): String? = intent.left.filter { it.latin }.joinToString(" ") { it.text }.ifEmpty { null }

        private fun ask(intent: SearchIntent, source: CommunitySource): Ask {
            val person = intent.wishes.firstOrNull { it.field == WishField.CHARACTER && it.stance == Stance.WANT }
            if (person != null) return forPerson(person, source)
            typed(intent)?.let { return if (source == CommunitySource.VOICE_MODELS) Ask(it) else Ask("rvc $it") }
            // 网上没有「原创声线」这部作品：还说了别的，就拿别的去问。
            val more = intent.wishes.any { it.stance == Stance.WANT && it.field != WishField.WORK }
            intent.wanted(WishField.WORK).firstOrNull { it != CharacterNames.ORIGINAL || !more }?.let { return forWork(it, source) }
            return forVoice(intent, source)
        }

        private fun forPerson(wish: Wish, source: CommunitySource): Ask {
            val written = SearchNames.shared.people(wish.value).filter { wish.works.isEmpty() || it.work in wish.works }.flatMap { it.written }.distinct()
            val apart = written.firstOrNull { ' ' in it } ?: written.firstOrNull()
            val joined = written.firstOrNull { ' ' !in it } ?: written.firstOrNull()
            return when (source) {
                // 名字中间带点的，魔搭上几乎都写英文名。
                CommunitySource.MODELSCOPE -> if ('·' in wish.value && joined != null) Ask("rvc $joined") else Ask("RVC ${wish.value}", joined?.let { "rvc $it" })
                CommunitySource.HUGGINGFACE -> Ask(apart?.let { "rvc $it" }, joined?.let { "rvc $it" })
                CommunitySource.VOICE_MODELS -> Ask(joined)
            }
        }

        private fun forWork(label: String, source: CommunitySource): Ask {
            val known = CommunityWords.title(label)
            val names = CharacterNames.titles.firstOrNull { it.label == label }?.names.orEmpty()
            val english = known?.en.orEmpty() + names.filterNot(CommunityTopic::chinese)
            val chinese = known?.zh?.first() ?: names.firstOrNull(CommunityTopic::chinese)
            val first = english.firstOrNull()
            return when (source) {
                CommunitySource.MODELSCOPE -> if (chinese != null) Ask("RVC $chinese", first?.let { "rvc $it" }) else Ask(first?.let { "rvc $it" })
                CommunitySource.HUGGINGFACE -> Ask(first?.let { "rvc $it" }, english.firstOrNull { it != first }?.let { "rvc $it" })
                CommunitySource.VOICE_MODELS -> Ask(first)
            }
        }

        private fun forVoice(intent: SearchIntent, source: CommunitySource): Ask {
            fun one(field: WishField) = intent.wanted(field).firstOrNull()?.let { SearchWords.of(field, it) }
            val voice = one(WishField.VOICE) ?: one(WishField.GENDER)
            // 「聊天用的」作者不会特意写明，不拿去问。
            val use = intent.wanted(WishField.SCENE).firstOrNull { it != SearchWords.TALK }?.let { SearchWords.of(WishField.SCENE, it) }
            val said = (listOfNotNull(voice, use) + listOfNotNull(one(WishField.TOPIC), one(WishField.LANGUAGE), one(WishField.STYLE)).take(1)).take(if (use != null && voice != null) 2 else MOST)
            val main = use?.takeIf { voice == null || it.value == SearchWords.SING || it.value == SearchWords.DIVA } ?: voice
            if (source == CommunitySource.VOICE_MODELS) return Ask((use ?: voice ?: one(WishField.TOPIC) ?: one(WishField.LANGUAGE))?.single)
            // 只说了风格、用途或音域：几乎没人写进名字里，扩大时把 RVC 都问来，在手机里排。
            if (source == CommunitySource.MODELSCOPE) {
                return if (said.isEmpty()) Ask(RVC) else Ask("RVC " + said.joinToString(" ") { it.value }, main?.widerChinese?.let { "RVC $it" } ?: RVC)
            }
            val english = said.mapNotNull { it.ask }.distinct()
            return if (english.isEmpty()) Ask("rvc") else Ask("rvc " + english.joinToString(" "), main?.widerEnglish?.let { "rvc $it" } ?: "rvc")
        }

        private const val MOST = 2

        /** 站上搜来的卡片照这个排先后：写着哪个小标签就加多少、减多少。说了「不要」的干脆不摆。 */
        fun aim(intent: SearchIntent): CommunityAim {
            val weights = LinkedHashMap<String, Int>()
            fun add(label: String, points: Int) {
                weights[label] = (weights[label] ?: 0) + points
            }
            val scenes = intent.wanted(WishField.SCENE)
            val wide = SearchWords.FULL_RANGE in intent.wanted(WishField.RANGE)
            if (wide || scenes == listOf(SearchWords.TALK)) {
                add(SearchWords.FULL_RANGE, 3)
                if (SearchWords.SING !in scenes) add(SearchWords.SING, -2)
                if (intent.wishes.none { it.value == SearchWords.DIVA }) add(SearchWords.DIVA, -2)
            }
            if (SearchWords.SING in scenes) {
                add(SearchWords.DIVA, 2)
                add(SearchWords.SING, 3)
            }
            if (SearchWords.DIVA in scenes) {
                add(SearchWords.DIVA, 4)
                add(SearchWords.SING, 2)
            }
            for (wish in intent.wishes) if (wish.stance == Stance.MAYBE) add(wish.value, 1) else if (wish.stance == Stance.LESS) add(wish.value, -1)
            val sure = intent.wanted(WishField.GENDER).singleOrNull()
            for (gender in listOf(SearchWords.FEMALE, SearchWords.MALE)) if (intent.gender != null) add(gender, (if (gender == intent.gender) 1 else -1) * (if (sure != null) 2 else 1))
            val scene = when {
                wide -> CommunityAim.Scene.FULL_RANGE
                SearchWords.DIVA in scenes -> CommunityAim.Scene.DIVA
                SearchWords.SING in scenes -> CommunityAim.Scene.SINGING
                SearchWords.TALK in scenes -> CommunityAim.Scene.TALK
                else -> null
            }
            val without = intent.wishes.filter { it.stance == Stance.NOT }.map { it.value }.toSet()
            return CommunityAim(weights.filterValues { it != 0 }, scene, without, intent.wishes.filter { it.stance != Stance.WANT }.associate { it.value to spellings(it) })
        }

        /** [wish] 在卡片名字里会怎么写。用途和音域另有小标签认，这里只认它本身，免得 `cover`、`song` 误伤。 */
        private fun spellings(wish: Wish): List<String> = listOf(wish.value) + when (wish.field) {
            WishField.CHARACTER -> SearchNames.shared.people(wish.value).flatMap { it.spellings }
            WishField.SCENE, WishField.RANGE, WishField.WORK -> emptyList()
            else -> SearchWords.of(wish.field, wish.value)?.let { word -> word.chinese.filter { it.length > 1 } + word.english.take(1) }.orEmpty()
        }
    }
}
