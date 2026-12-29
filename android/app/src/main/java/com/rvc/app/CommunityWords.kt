/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.Locale

/**
 * 搜索词的中英对照（纯 JVM，全在本地，不联网翻译）。
 *
 * 魔搭上起名有中有英，HuggingFace 上几乎都是英文：打「原神」去问 HuggingFace 一个也没有，得换成 genshin。
 * 同一份对照反过来用，就能从英文仓库名里认出「女声」「日语」，写成卡片上的小标签。
 * 拿去搜的只有声音类别、语言、作品名和虚构角色（名字在 [CharacterNames]，这里只补外号）；没有真人、作者和仓库，也不替谁说好话。
 */
internal object CommunityWords {
    /** 一个说法。[label] 是卡片上的字；[zh]、[en] 是拿去搜的写法，最常用的在前；[also] 是另外认得的英文写法。 */
    class Term(
        val label: String,
        val zh: List<String>,
        val en: List<String>,
        val also: List<String> = emptyList(),
        /** 作品名：和别的词一起打的时候，也单独搜一次它。 */
        val title: Boolean = false,
        /** 写成小标签有没有用。「角色」「音乐」这种说了等于没说。 */
        val tag: Boolean = true,
        /** 魔搭上没几个作者这么写的口语（「夹子音」），再用这几个常见的中文说法问一遍。 */
        val wider: List<String> = emptyList(),
        /** 只在卡片上认、不拿去搜的写法。 */
        val marks: List<String> = emptyList(),
        /** 几乎没有作者写进名字里的，光问它等于没问，见 [phrases]。 */
        val rare: Boolean = false,
        /** 搜它的时候，写着哪几个小标签的往前、往后放，见 [CommunityAim]。 */
        val weights: Map<String, Int> = emptyMap(),
    )

    private fun voice(zh: String, en: String, also: String = "", tag: Boolean = true, marks: String = "", rare: Boolean = false, weights: Map<String, Int> = emptyMap()) =
        zh.split(' ').let { Term(it.first(), it, en.split(','), listed(also), tag = tag, marks = listed(marks), rare = rare, weights = weights) }

    private fun listed(words: String) = words.split(',').filter(String::isNotEmpty)

    /** 口语里的说法。[label] 是它归在哪一类。 */
    private fun slang(label: String, zh: String, wider: String, en: String, tag: Boolean = true) =
        Term(label, zh.split(' '), en.split(','), tag = tag, wider = wider.split(' '))

    private fun work(zh: String, en: String) = zh.split(' ').let { Term(it.first(), it, en.split(','), title = true) }

    private const val FULL_RANGE = "全音域"
    private const val SINGING = "唱歌"
    const val DIVA = "虚拟歌姬"

    /** 排在前面的先当标签。 */
    val TERMS: List<Term> = listOf(
        voice("女声 女生 女音", "female,girl", also = "girl,woman,lady,princess,waifu"),
        slang("女声", "少女 萌妹 萌妹子 妹子 甜妹 软妹", "女声", "girl,female"),
        slang("女声", "御姐 御姐音 女王音", "女声", "female,woman"),
        slang("女声", "夹子音 夹子", "女声 少女", "girl,cute"),
        voice("男声 男生 男音", "male,boy", also = "boy,man,guy"),
        slang("男声", "少年 少年音", "男声", "boy,male"),
        slang("男声", "大叔 大叔音 低音炮", "男声", "male,guy"),
        voice("童声 小孩", "child,kid"),
        slang("童声", "正太", "童声 少年", "kid,boy"),
        slang("童声", "萝莉", "童声 少女", "kid,girl"),
        slang("温柔", "温柔 软糯", "女声", "soft,female", tag = false),
        slang("甜美", "甜美 甜甜", "女声", "sweet,female", tag = false),
        // T-165：平时常这么说、作者却很少写进名字里的。
        slang("女声", "奶音 奶声 娃娃音", "女声 少女", "baby,girl", tag = false),
        slang("女声", "傲娇", "女声 少女", "tsundere,girl", tag = false),
        slang("女声", "病娇", "女声 少女", "yandere,girl", tag = false),
        slang("女声", "元气 活泼", "女声 少女", "energetic,girl", tag = false),
        slang("女声", "高冷 清冷", "女声", "cold,female", tag = false),
        slang("女声", "辣妹", "女声 少女", "gyaru,girl", tag = false),
        slang("女声", "慵懒", "女声", "lazy,female", tag = false),
        slang("女声", "治愈", "女声", "healing,soft", tag = false),
        slang("女声", "空灵", "女声", "ethereal,female", tag = false),
        slang("男声", "磁性", "男声", "deep,male", tag = false),
        slang("男声", "气泡音", "男声", "vocal fry,male", tag = false),
        slang("男声", "烟嗓 沙哑", "男声 女声", "raspy,male", tag = false),
        slang("男声", "反派", "男声", "villain,male", tag = false),
        work("原神", "genshin"),
        work("星穹铁道 崩铁 星铁", "star rail,honkai"),
        work("崩坏 崩坏3 崩坏三", "honkai"),
        work("绝区零", "zenless"),
        work("鸣潮", "wuthering"),
        work("明日方舟", "arknights"),
        work("蔚蓝档案 碧蓝档案", "blue archive"),
        work("碧蓝航线", "azur lane"),
        work("赛马娘", "uma musume"),
        work("我的世界", "minecraft"),
        work("宝可梦 精灵宝可梦 口袋妖怪", "pokemon"),
        work("索尼克", "sonic"),
        work("马里奥", "mario"),
        work("塞尔达", "zelda"),
        work("英雄联盟", "league of legends"),
        work("无畏契约 瓦罗兰特", "valorant"),
        work("守望先锋", "overwatch"),
        work("玩具熊", "fnaf"),
        work("东方project", "touhou"),
        voice("动漫 二次元 动画 番剧", "anime,vtuber", also = "manga"),
        voice("虚拟主播", "vtuber,hololive", also = "hololive"),
        voice("卡通", "cartoon"),
        // T-194：「全音域」说的是高低音都稳，不是唱歌，更不是虚拟歌姬，三样分开。
        voice(
            "全音域 宽音域", "full range,wide range", also = "fullrange,wide range", rare = true,
            weights = mapOf(FULL_RANGE to 3, SINGING to -2, DIVA to -2),
        ),
        // 对方按字母找，sing 搜得到的已经包括 singing。
        voice(
            "唱歌 歌声 演唱", "sing,song,vocal", also = "singing,singer,song,songs,vocal", marks = "cover,covers",
            weights = mapOf(DIVA to 4, SINGING to 3),
        ),
        // 初音未来、洛天依只在卡片上认：打这两个名字是在找这个角色，照角色去搜。
        Term(
            DIVA, listOf("歌姬", "虚拟歌姬", "虚拟歌手"), listOf("vocaloid", "utau", "sing"), wider = listOf(SINGING),
            marks = listOf("初音未来", "洛天依", "vocaloid", "utau", "utauloid", "virtual singer", "hatsune", "luo tianyi", "luotianyi"),
            weights = mapOf(DIVA to 4, SINGING to 2, FULL_RANGE to -1),
        ),
        slang("唱歌", "翻唱", "唱歌 演唱", "sing,cover"),
        slang("唱歌", "戏腔 戏曲 京剧", "唱歌", "opera,sing"),
        slang("唱歌", "古风 国风", "唱歌 演唱", "ancient,sing", tag = false),
        slang("唱歌", "清唱", "唱歌 演唱", "acapella,sing"),
        // 「高音质」里也有「高音」，写成小标签会认错。
        slang("唱歌", "高音 海豚音", "唱歌 女声", "soprano,sing", tag = false),
        slang("唱歌", "说唱 饶舌", "唱歌", "rap,sing"),
        voice("歌手", "singer", tag = false),
        voice("旁白 解说 播音", "narrator,announcer", also = "announcer"),
        slang("旁白", "播音腔 新闻腔 新闻", "播音 解说", "news,announcer", tag = false),
        slang("旁白", "电台", "播音 旁白", "radio,announcer", tag = false),
        slang("旁白", "有声书 讲故事", "旁白 解说", "audiobook,narrator", tag = false),
        slang("旁白", "广播剧", "旁白 动漫", "drama,narrator", tag = false),
        slang("旁白", "耳语 轻声", "温柔 女声", "asmr,whisper", tag = false),
        voice("机器人 机械音", "robot"),
        voice("怪物", "monster"),
        voice("日语 日文 日配", "japanese", also = "ja,jp,jpn"),
        voice("中文 国语 普通话 中配", "chinese", also = "zh,cn,mandarin"),
        voice("英语 英文 英配", "english", also = "en,eng"),
        voice("韩语 韩文", "korean", also = "ko,kr"),
        voice("粤语 广东话", "cantonese"),
        slang("中文", "台湾腔 台湾", "中文", "taiwanese,chinese", tag = false),
        voice("游戏", "game,character", tag = false),
        voice("角色 人物", "character", tag = false),
        voice("音乐", "music", tag = false),
    )

    /** 大家平时怎么叫这些角色。右边是 [CharacterNames] 里的中文名。 */
    private const val NICKNAMES =
        "鲨鲨 古拉=噶呜·古拉|阿夸=凑阿库娅|玛琳 玛琳船长=宝钟玛琳|佩克拉=兔田佩克拉|星街=星街彗星|小粥=猫又小粥|" +
            "草神 小草神 小吉祥草王=纳西妲|雷神 雷电影=雷电将军|帝君 岩王帝君 岩王爷 岩神=钟离|芙芙 水神=芙宁娜|风神 巴巴托斯=温迪|火神=玛薇卡|神子=八重神子|堂主=胡桃|" +
            "绫华=神里绫华|绫人=神里绫人|万叶=枫原万叶|心海=珊瑚宫心海|一斗=荒泷一斗|国崩 阿帽=散兵|椰羊=甘雨|公子=达达利亚|大黑塔=黑塔|卡妈=卡芙卡|初音=初音未来|" +
            "白子=砂狼白子|星野=小鸟游星野|未花=圣园未花|优香=早濑优香|日奈=空崎日奈|" +
            "波奇 波奇酱 小孤独=后藤一里|虹夏=伊地知虹夏|爱音=千早爱音|爽世 素世=长崎爽世|祥子 大祥老师=丰川祥子|立希=椎名立希|五条老师=五条悟"

    /** 一部作品在词表里的那一条，写着大家在两边站上都怎么打它；[label] 是 [CharacterNames] 里的叫法。没有的为 null。 */
    fun title(label: String): Term? = TERMS.firstOrNull { it.title && (label in it.zh || CharacterNames.titles.firstOrNull { t -> t.label == label }?.names.orEmpty().any { name -> name in it.zh }) }

    /** 这部作品的别的中文叫法。 */
    fun alsoCalled(label: String): List<String> = title(label)?.zh.orEmpty()

    /** 外号 → 正式的中文名。 */
    val nicknames: Map<String, String> = NICKNAMES.split('|').flatMap { line -> line.substringBefore('=').split(' ').map { it to line.substringAfter('=') } }.toMap()

    /** 一个角色当成一个说法：连作品一起打时，也单独搜一次。外号把正式的中文名也带上。 */
    private val PEOPLE: List<Term> = CharacterNames.asked.map { (chinese, english) -> Term(chinese, listOf(chinese), english, title = true, tag = false) } +
        NICKNAMES.split('|').map { line ->
            val name = line.substringAfter('=')
            Term(name, line.substringBefore('=').split(' '), CharacterNames.asked.getValue(name), title = true, tag = false, wider = if ('·' in name) emptyList() else listOf(name))
        }

    /** 打的字里认出来的一段。[said] 是原来的写法。 */
    private class Part(val term: Term?, val said: String, val chinese: Boolean)

    private val WORD = Regex("[a-z0-9]+(?:[._'-][a-z0-9]+)*")

    /**
     * 打的这几个字，向 [source] 该问哪几句。全是认得的词（中间夹着英文名字也行）时换成两种写法各问一遍；
     * 里面有不认得的中文，就返回 null，原样去搜。
     *
     * 「全音域」这种 [Term.rare] 的，三家的名字里一个也没有（2026-12-29 实测过）：原话照问，再把别的字单独问一遍；
     * 一个别的字都没有，就把 RVC 音色都摆出来。
     */
    fun phrases(words: String, source: CommunitySource): List<String>? {
        val parts = read(words) ?: return null
        if (parts.none { it.term != null }) return null
        val whole = asked(parts, source)
        val rest = parts.filterNot { it.term?.rare == true }
        if (rest.size == parts.size) return whole.take(MAX_PHRASES)
        val besides = if (rest.isEmpty()) listOf(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY) else asked(rest, source)
        return (whole.take(if (source == CommunitySource.VOICE_MODELS) 1 else RARE_PHRASES) + besides).distinct().take(if (source == CommunitySource.VOICE_MODELS) MAX_PLAIN else MAX_PHRASES)
    }

    /** 搜这几个字的人要的是哪一类；看不出来的为 [CommunityAim.NONE]。 */
    fun aim(words: String): CommunityAim {
        val terms = read(words).orEmpty().mapNotNull { it.term }
        if (CommunityTopic.of(words) == CommunityTopic.TALK) return TALK
        val weights = LinkedHashMap<String, Int>()
        for (term in terms) for ((label, weight) in term.weights) weights[label] = (weights[label] ?: 0) + weight
        return if (weights.isEmpty()) CommunityAim.NONE else CommunityAim(weights, CommunityAim.Scene.entries.firstOrNull { scene -> terms.any { it.label == scene.label } })
    }

    /** 找平时聊天用的。两样都写着的（全音域、又能唱）不算只管唱歌，不往后放。 */
    private val TALK = CommunityAim(mapOf(FULL_RANGE to 3, SINGING to -2, DIVA to -2), CommunityAim.Scene.TALK)

    /** 整句就是一部作品的名字，搜的时候中英文都问得到它。「Hololive 虚拟主播」只认得出是虚拟主播，不算。 */
    fun isTitle(words: String): Boolean = read(words)?.let { parts -> parts.isNotEmpty() && parts.all { it.term?.title == true } } == true

    private val voices = setOf("女声", "男声", "童声")

    /** 写着是什么声线：原话写着「少女」就是「少女」；只写了英文的，说是哪一类。没写着，或者男女都写着，为 null。 */
    fun voiceIn(text: String): String? {
        val kind = labels(text).filter { it in voices }.singleOrNull() ?: return null
        val said = TERMS.filter { it.tag && it.label == kind }.sortedBy { it.wider.isEmpty() }
        return said.firstNotNullOfOrNull { term -> term.zh.filter { it in text }.maxByOrNull { it.length } } ?: kind
    }

    /** 写着的是什么风格，照写的先后。英文写法只是拿去搜的近似，不往回认；「翻唱」说的是用途，「高音」分不清是不是「高音质」。 */
    fun stylesIn(text: String): List<String> =
        STYLES.mapNotNull { term -> term.zh.mapNotNull { word -> text.indexOf(word).takeIf { it >= 0 }?.let { it to word } }.minByOrNull { it.first } }
            .sortedBy { it.first }.map { it.second }.distinct()

    private val STYLES = TERMS.filter { it.wider.isNotEmpty() && !(it.tag && it.label in voices) && it.label != "中文" && it.label != DIVA && it.zh.none { word -> word == "翻唱" || word == "高音" } }

    private fun asked(parts: List<Part>, source: CommunitySource): List<String> {
        val terms = parts.mapNotNull { it.term }
        val chinese = listOf(parts.joinToString(" ") { part -> if (part.term == null || part.chinese) part.said else part.term.zh.first() }) + (parts.singleOrNull()?.term?.wider.orEmpty())
        val english = if (parts.size == 1) listOfNotNull(parts.single().said.takeIf { !parts.single().chinese }) + terms.singleOrNull()?.en.orEmpty()
        // 单独再问一次的：先问是谁，再问出自哪里。
        // 自己打的英文原样留着：hololive 不换成更宽的 vtuber。
        else listOf(parts.joinToString(" ", transform = ::inEnglish)) + terms.filter { it.title }.sortedBy { it.tag }.map { it.en.first() }
        return when (source) {
            CommunitySource.MODELSCOPE -> chinese.map { "RVC $it" } + english.map { "rvc $it" }
            CommunitySource.HUGGINGFACE -> english.map { "rvc $it" }
            CommunitySource.VOICE_MODELS -> plain(parts)
        }.distinct()
    }

    /**
     * 只认标题里连着写的一串字的那一家：几个词合在一句里一个也搜不到，挑最说明问题的一样去问。
     * 先看人自己打的英文名字，再看是哪个角色，再看出自哪里；都没有才把类别合着问，再单问头一个。
     */
    private fun plain(parts: List<Part>): List<String> {
        val typed = parts.filter { it.term == null }.joinToString(" ") { it.said }
        val terms = parts.mapNotNull { it.term }
        val asked = when {
            typed.isNotEmpty() -> listOf(typed)
            else -> (terms.firstOrNull { it.title && !it.tag } ?: terms.firstOrNull { it.title })?.en
                ?: (listOf(parts.joinToString(" ", transform = ::inEnglish)) + inEnglish(parts.first()) + terms.first().en)
        }
        // raiden 搜得到的已经包括 raiden shogun，不用再问一遍。
        return asked.filterIndexed { i, long -> asked.withIndex().none { (j, short) -> j != i && short != long && long.startsWith(short) } }.distinct().take(MAX_PLAIN)
    }

    private fun inEnglish(part: Part): String = if (part.term == null || !part.chinese) part.said else part.term.en.first()

    private const val MAX_PLAIN = 2
    private val RVC_WORD = Regex("(?<![A-Za-z0-9])rvc(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)

    /** 只收 RVC 的那一家不用再写 RVC，写了反而搜不到。只写了 RVC 的原样留着。 */
    fun withoutRvc(words: String): String = words.replace(RVC_WORD, " ").replace(Regex("\\s+"), " ").trim().ifEmpty { ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY }

    private const val MAX_PHRASES = 5

    /** 几乎没人写的那句，原话最多问这么多遍，剩下的留给别的字。 */
    private const val RARE_PHRASES = 3

    /** 逐段认；认不出的英文单词原样留着，认不出的中文返回 null。 */
    private fun read(words: String): List<Part>? {
        val text = words.trim().lowercase(Locale.ROOT)
        val parts = ArrayList<Part>()
        var at = 0
        while (at < text.length) {
            val here = text[at]
            if (!here.isLetterOrDigit()) {
                at++
                continue
            }
            val hit = longest(text, at) ?: return null
            if (hit.said != "rvc") parts += hit
            at += hit.said.length
        }
        return parts
    }

    /**
     * 按头一个字分好：角色有一千多个，不用每打一个字都过一遍。类别和作品排在角色前面，一样长的先认它们。
     * 口语的英文写法只是拿去搜的近似，人自己打的 cold、deep 不往回认，原样去搜。
     */
    private val KNOWN: Map<Char, List<Part>> = (
        TERMS.flatMap { term -> term.zh.map { Part(term, it, chinese = true) } + (if (term.wider.isEmpty()) term.en + term.also else emptyList()).distinct().map { Part(term, it, chinese = false) } } +
            PEOPLE.flatMap { term -> term.zh.map { Part(term, it, chinese = true) } }
        ).groupBy { it.said.first() }

    /** 从 [at] 开始认得的最长一段；英文要整个单词对上。 */
    private fun longest(text: String, at: Int): Part? = KNOWN[text[at]].orEmpty()
        .filter { text.startsWith(it.said, at) && (it.chinese || at + it.said.length == text.length || !isWord(text[at + it.said.length])) }
        .maxByOrNull { it.said.length }
        ?: WORD.matchAt(text, at)?.let { Part(null, it.value, chinese = false) }

    private fun isWord(char: Char) = char in 'a'..'z' || char in '0'..'9'

    private val HUMP = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|(?<=[A-Za-z]{3})(?=[0-9])")
    private val OUTSIDE = Regex("[^A-Za-z0-9]+")

    /** 名字里正好带着「歌姬」两个字的角色，不是唱歌的。 */
    private const val UTAHIME = "庵歌姬"

    /**
     * 从仓库名、中文名和作者打的标签里认出来的类别，按 [TERMS] 的先后。
     * 英文要整个单词对上：female 里的 male、Mangle 里的 man 都不算。
     */
    fun labels(card: ModelScopeCatalog.ModelCard): List<String> = labels("${card.name} ${card.displayName.orEmpty()}", card.tags)

    /** 英文按单词拆开，前后各留一个空格：`SweetGirl_v2` → ` sweet girl v 2 `。 */
    fun apart(text: String): String = " " + text.replace(HUMP, " ").replace(OUTSIDE, " ").lowercase(Locale.ROOT) + " "

    fun labels(title: String, tags: List<String> = emptyList()): List<String> {
        val chinese = title.lowercase(Locale.ROOT).replace(UTAHIME, " ")
        val english = apart("$title ${tags.joinToString(" ")}")
        // 口语的英文写法只是拿去搜的近似，不能反过来认：名字里有 opera 的不一定是戏腔。
        fun written(term: Term) = term.marks + if (term.wider.isEmpty()) term.also + term.en.first() else emptyList()
        return TERMS.filter { term ->
            term.tag && (term.zh.any { it in chinese } || written(term).any { if (CommunityTopic.chinese(it)) it in chinese else " $it " in english })
        }.map { it.label }.distinct()
    }
}

/**
 * 搜的人要的是哪一类。[weights] 是卡片上写着哪个小标签就加多少、减多少；没写着的都是 0。
 * [scene] 是拿来做什么用的，列表上面照它说一句什么在前、什么在后。
 */
data class CommunityAim(
    val weights: Map<String, Int> = emptyMap(),
    val scene: Scene? = null,
    /** 说了「不要」的：名字里写着它的，或者带着它那个小标签的，干脆不摆。 */
    val without: Set<String> = emptySet(),
    /** 上面那几样在名字里还会怎么写：甜美 → `sweet`。 */
    val spellings: Map<String, List<String>> = emptyMap(),
) {
    /** [label] 是卡片上写着这一类的小标签；没有作者会写「通用对话」。一起打了几样时，排在前面的说了算。 */
    enum class Scene(val label: String) { TALK("通用对话"), FULL_RANGE("全音域"), DIVA(CommunityWords.DIVA), SINGING("唱歌") }

    fun of(card: ModelScopeCatalog.ModelCard): Int = if (weights.isEmpty()) 0 else Written(card).let { card -> weights.entries.sumOf { (label, points) -> if (card.says(label)) points else 0 } }

    fun refuses(card: ModelScopeCatalog.ModelCard): Boolean = without.isNotEmpty() && Written(card).let { without.any(it::says) }

    /** 一张卡片上写着什么：小标签，和名字本身。 */
    private inner class Written(card: ModelScopeCatalog.ModelCard) {
        private val labels = CommunityWords.labels(card)
        private val name = "${card.name} ${card.displayName.orEmpty()}"
        private val chinese = name.lowercase(Locale.ROOT)
        private val english by lazy { CommunityWords.apart(name) }

        fun says(label: String): Boolean =
            label in labels || spellings[label].orEmpty().any { if (CommunityTopic.chinese(it)) it in chinese else " $it " in english }
    }

    companion object {
        val NONE = CommunityAim()
    }
}
