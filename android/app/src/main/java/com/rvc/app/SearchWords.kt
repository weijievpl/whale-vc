/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.text.Normalizer
import java.util.Locale

/** 一句话里能认出来的条件，分这几样。先后就是胶囊摆的先后。 */
internal enum class WishField(val label: String) {
    SCENE("用途"), RANGE("音域"), CHARACTER("角色"), WORK("作品"), VOICE("声线"), GENDER("男女"), STYLE("风格"), LANGUAGE("语言"), TOPIC("类别")
}

/**
 * 一个条件和大家平时怎么说它。[value] 是胶囊上的字，也是记进历史的字。
 * [ask] 是向 HuggingFace 问的英文词，[single] 是向 VoiceModels 问的那一个词；没有合适的就空着，那一家不问，不拿空词去凑热门。
 */
internal class WishWord(
    val field: WishField,
    val value: String,
    val chinese: List<String>,
    val english: List<String> = emptyList(),
    val ask: String? = null,
    val single: String? = null,
    /** 「扩大搜索」时换的那个更宽的说法：魔搭写 [widerChinese]，HuggingFace 写 [widerEnglish]。 */
    val widerChinese: String? = null,
    val widerEnglish: String? = null,
    /** 说了它多半是男声还是女声。只用来排先后，不替人筛掉别的。 */
    val implies: String? = null,
)

/**
 * 听得懂的那些说法（纯 JVM，全在本地）。同一份对照：打字时拆成胶囊、联想时补全、点了搜索才换成向三家问的词。
 * 角色和作品的名字在 [CharacterNames]。T-203 的 50 句口语和它的同义词都在里面。
 */
internal object SearchWords {
    const val TALK = "通用对话"
    const val SING = "唱歌"
    const val DIVA = "虚拟歌姬"
    const val FULL_RANGE = "全音域"
    const val FEMALE = "女声"
    const val MALE = "男声"

    private fun List<String>.tidy() = filter { it.isNotEmpty() }

    private fun word(
        field: WishField, value: String, also: String, english: String = "", ask: String? = null, single: String? = null,
        wider: String? = null, implies: String? = null,
    ) = WishWord(
        field, value, (listOf(value) + also.split(' ')).tidy().distinct(), english.split(',').tidy(), ask, single,
        wider?.substringBefore('|'), wider?.substringAfter('|'), implies,
    )

    private fun style(value: String, also: String = "", english: String, ask: String = english.substringBefore(',')) =
        word(WishField.STYLE, value, also, english, ask)

    /** 声线、男女、用途和风格。一样长的，排在前面的先认。 */
    val ALL: List<WishWord> = listOf(
        word(
            WishField.SCENE, TALK, "打游戏连麦 游戏连麦 打游戏开黑 打游戏 玩游戏 连麦 开黑 开麦 语音聊天 语音连麦 游戏语音 语音 直播 聊天 日常说话 平时说话 日常聊天 平时聊天 日常 说话 讲话 对话 闲聊 唠嗑",
            "talk,talking,chat,gaming",
        ),
        word(WishField.SCENE, SING, "翻唱 k歌 演唱 歌声 唱见 唱", "singing,sing,song,vocal,cover", "singing", "singer", wider = "演唱|song"),
        word(WishField.SCENE, DIVA, "歌姬 虚拟歌手 v家 术力口", "vocaloid,utau", "vocaloid", "vocaloid", wider = "歌姬|utau"),
        word(WishField.RANGE, FULL_RANGE, "宽音域 音域广 音域宽", "fullrange,widerange"),
        word(WishField.VOICE, "萝莉", "萝莉音 小萝莉", "loli", "girl", "girl", wider = "女声|female", implies = FEMALE),
        word(WishField.VOICE, "少女", "少女音 甜妹 软妹 萌妹 萌妹子 妹子 妹妹", "", "girl", "girl", wider = "女声|female", implies = FEMALE),
        word(WishField.VOICE, "御姐", "御姐音 女王音 女王 女神音 女神 成熟女声 成熟女 成熟 大姐姐 姐姐 姐姐音", "mature", "female", "female", wider = "女声|female", implies = FEMALE),
        word(WishField.VOICE, "少御", "少御音", "", "female", "female", wider = "女声|female", implies = FEMALE),
        word(WishField.VOICE, "少年", "少年音 正太 正太音", "shota", "boy", "boy", wider = "男声|male", implies = MALE),
        word(WishField.VOICE, "青年", "青年音 青叔 青叔音 男神音 男神", "", "male", "male", wider = "男声|male", implies = MALE),
        word(WishField.VOICE, "大叔", "大叔音 叔叔 叔叔音", "uncle", "male", "male", wider = "男声|male", implies = MALE),
        word(WishField.VOICE, "播音", "播音腔 新闻腔 新闻 电台 电台音 旁白 解说 主持 主持人 有声书 讲故事", "narrator,narration,announcer", "narrator", "narrator", wider = "旁白|announcer"),
        word(WishField.GENDER, FEMALE, "女生 女音 女孩子 小姐姐 女孩 女性 女的 女 男变女 男转女 男声变女声 男声转女声 男生变女生 男生变女声", "female,girl,woman,lady", "female", "female", wider = "女生|girl"),
        word(WishField.GENDER, MALE, "男生 男音 男孩子 小哥哥 男孩 男性 男的 男 女变男 女转男 女声变男声 女声转男声 女生变男生 女生变男声", "male,boy,man,guy", "male", "male", wider = "男生|boy"),
        word(WishField.GENDER, "中性", "中性音 中性声 雌雄莫辨", "androgynous", "androgynous"),
        style("温柔", "软糯 治愈 温和 轻柔 温婉", "soft,gentle"),
        style("元气", "活泼 阳光 开朗", "energetic"),
        style("高冷", "清冷 冷艳 冷酷 冷淡 冰冷", "cold"),
        style("甜美", "甜甜 香甜 甜", "sweet"),
        style("搞怪", "搞笑 幽默 沙雕 滑稽", "funny"),
        style("低沉", "低音炮 低音 浑厚 深沉", "deep,low"),
        style("磁性", "有磁性", "magnetic", ask = "deep"),
        style("清亮", "清澈 清脆 透亮", "clear"),
        style("可爱", "萌萌 萌 卡哇伊", "cute,kawaii"),
        style("烟嗓", "沙哑", "raspy,husky"),
        style("空灵", "", "ethereal"),
        style("慵懒", "懒洋洋", "lazy"),
        style("古风", "国风", "ancient"),
        style("戏腔", "戏曲 京剧", "opera"),
        style("高音", "海豚音", "soprano"),
        style("说唱", "饶舌", "rap"),
        style("清唱", "", "acapella,acappella"),
        style("傲娇", "", "tsundere"),
        style("病娇", "", "yandere"),
        style("夹子音", "夹子 奶音 奶声奶气 奶声 娃娃音", "baby"),
        style("气泡音", "", "vocalfry", ask = "vocal fry"),
        style("耳语", "轻声 悄悄话", "whisper,asmr"),
        style("反派", "", "villain"),
        style("辣妹", "", "gyaru"),
        word(WishField.LANGUAGE, "中文", "国语 普通话 汉语 中配", "chinese,mandarin,zh,cn", "chinese", "chinese"),
        word(WishField.LANGUAGE, "日语", "日文 日配", "japanese,ja,jp,jpn", "japanese", "japanese"),
        word(WishField.LANGUAGE, "英语", "英文 英配", "english,en,eng", "english", "english"),
        word(WishField.LANGUAGE, "韩语", "韩文 韩配", "korean,ko,kr", "korean", "korean"),
        word(WishField.LANGUAGE, "粤语", "广东话", "cantonese", "cantonese", "cantonese"),
        word(WishField.TOPIC, "动漫", "二次元 动画 番剧", "anime,manga", "anime", "anime"),
        word(WishField.TOPIC, "虚拟主播", "", "vtuber", "vtuber", "vtuber"),
        word(WishField.TOPIC, "卡通", "", "cartoon", "cartoon", "cartoon"),
        word(WishField.TOPIC, "游戏", "", "game", "game", "game"),
        word(WishField.TOPIC, "童声", "小孩子 小孩 孩子 儿童", "child,kid", "child", "kid"),
        word(WishField.TOPIC, "机器人", "机械音", "robot", "robot", "robot"),
        word(WishField.TOPIC, "怪物", "", "monster", "monster", "monster"),
        word(WishField.TOPIC, "歌手", "", "singer", "singer", "singer"),
        word(WishField.TOPIC, "角色", "人物", "character", "character", "character"),
        word(WishField.TOPIC, "音乐", "", "music", "music", "music"),
        word(WishField.TOPIC, "台湾腔", "台湾", "taiwanese", "taiwanese"),
        word(WishField.TOPIC, "广播剧", "", "drama", "drama"),
    )

    private val byValue = ALL.associateBy { it.field to it.value }

    fun of(field: WishField, value: String): WishWord? = byValue[field to value]

    /** 说了等于没说的。只在没被更长的说法占住的时候略过。 */
    val FILLERS: List<String> = (
        "一下 一个 一些 一样 一点 一点点 一种 有点 有点儿 点 儿 个 了 他 你 像 可以 吗 吧 听 听起来 呢 和 啊 在 声音 太 她 它 很 想 想要 感觉 我 找 推荐 是 更 有 来 比较 用于 用来 用来做 的 能 要 请 起来 " +
            "这样 适合 那样 那种 需要 音色 风格 给我 找个 来个 来点 用 用的 音 声线 声 类型 类 系 那 这 那个 这个 最好 带 带点 带着 些 会 平时 特别 非常 超级 超 真的 就 都 也 又 既 然后 而且 并且 做 当 时候 的时候 时 " +
            "帮我 变 配音 有没有 有无 是不是 要不要 能不能 可不可以 都行 都可以 行 就行 就好 求 求个 求推荐 声优 玩 打 时候 别人家 最好是 一位 位 款 种 版 版本 型 腔 调 腔调 嗓音 嗓子 语气 说 模型 变声 变声器 高音质 好听 好听的 语言 别人 游戏里 里 希望 " +
            "男女都行 男女都可以 男女不限 不限男女 我是男生 我是男的 我是男 我是女生 我是女的 我是女 我是个男的 我是个女的 本人男生 本人男 本人女生 本人女 男生用的 男生用 女生用的 女生用 适合男生用 适合女生用"
        ).split(' ')

    /** 写着训练参数的英文，和找什么音色没关系。 */
    val NOISE: Set<String> = setOf("rvc", "v1", "v2", "48k", "40k", "32k", "the", "a", "of", "voice", "model")

    /** 后面跟着的那一样不要。 */
    val NOT: List<String> = "不要 不是 别 别要 不想要 不想 不需要 不用 排除 除了 去掉 不喜欢 没有 拒绝".split(' ')

    /** 后面跟着的那一样少一点，不是完全不要。 */
    val LESS: List<String> = "不要太 别太 不想太 不想要太 不用太 不需要太 不能太 不是很 不是太 不太 不那么 别那么 不要那么 少一点 少点 少一些".split(' ')
    val OR: List<String> = listOf("或者", "或者是", "或", "还是")
    val AND: List<String> = listOf("和", "与", "跟", "以及", "加", "加上")

    /** 改口：同一样以后面说的为准。 */
    val INSTEAD: List<String> = listOf("改成", "换成", "改为", "还是要", "变成", "转成", "算了")

    /** 前面那一样有没有都行。 */
    val ALSO_FINE: List<String> = listOf("也可以", "也行", "也可", "也好", "也能接受")

    /** 转折：前面的「不要」管不到后面。 */
    val BUT: List<String> = listOf("但是", "但", "不过", "而是", "然而")

    /** 只当一个字说时，挨着不认得的字就不算：「女娲」不是女声。 */
    fun lonely(said: String): Boolean = said.length == 1

    /** 全角、大写、带音标的字母都换成平常的写法：`ＨＵＴＡＯ` → `hutao`，`rosé` → `rose`。 */
    fun flat(text: String): String = buildString {
        for (char in Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)) when (char) {
            in '\u0300'..'\u036f' -> Unit
            in '\u00c0'..'\u024f' -> Normalizer.normalize(char.toString(), Normalizer.Form.NFD).filterTo(this) { it !in '\u0300'..'\u036f' }
            else -> append(char)
        }
    }

    fun key(text: String): String = text.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
}
