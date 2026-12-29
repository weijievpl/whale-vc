/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.VoiceNames
import java.util.Locale

/** 仓库里的一个文件名收拾干净以后的样子（纯 JVM，只管显示）。真正认文件的还是完整路径。 */
internal data class VoiceTitle(
    /** `神里绫华 · ayaka`；认不出是谁的就是原名。 */
    val text: String,
    /** 出处、语言、第几代、采样率、练了多少轮。 */
    val tags: List<CommunityTag> = emptyList(),
    /** 文件名只是一串编号，也没有别处写着是谁。 */
    val unnamed: Boolean = false,
)

/**
 * 把 `prezipped/v2/ayaka-jp 104 epochs 48k v2.zip` 读成「神里绫华 · ayaka」和「原神、日语、v2、48k、104ep」。
 * 去掉的都是训练工具和作者加的参数；去完什么都不剩，就用原来的名字。
 */
internal class VoiceTitles(private val card: ModelScopeCatalog.ModelCard) {
    /** 仓库的名字和标签里提到的作品。 */
    private val around = CharacterNames.works((listOf(card.name, card.displayName.orEmpty()) + card.tags).joinToString(" "))

    /** 同一个文件夹里往往有很多文件，读过一次就记着。 */
    private val folders = HashMap<String, Clean>()

    /**
     * [index] 是和它自动配好的索引，第几代常常只写在索引的名字里。
     * [alone] 为 false 是同一个文件夹里还放着别人的音色，文件夹上的名字就不是它的。
     * [only] 为真是整个仓库就这一个音色，只有编号的文件可以跟着仓库叫。
     */
    fun of(path: String, index: String? = null, alone: Boolean = true, only: Boolean = false): VoiceTitle {
        val own = VoiceNames.base(path)
        val repo = VoiceNames.base(card.displayName ?: card.name)
        val above = path.split('/').dropLast(1).asReversed()
        val blank = VoiceNames.checkpoint(path) || VoiceNames.stem(path).isEmpty()
        // 文件名就是一串编号，或者编号写在外面的文件夹上、里面叫 model.pth。
        val code = own.takeIf(::isCoded) ?: if (blank) above.firstOrNull(::isCoded) else null
        // 一长串编号写全了没人看，留开头几个字分得清就行；完整的文件名就在标题下面。
        val short = if (code == own) own.take(CODE_SHOWN) else own
        val outward = above.map { folder -> folders.getOrPut(folder) { clean(folder) } }
        val near = CharacterNames.works(path)
        val here = CharacterNames.scope(near, around)
        // model.pth、训练存档（G_2333333.pth）和一串编号说明不了是谁的：往外找第一个写着名字的文件夹，写着作品、语言、「合集」的不算；再没有才用仓库的名字。
        val nameless = blank || code != null
        val lender = if (nameless) above.indices.firstOrNull { lends(above[it], outward[it], here) } else null
        val borrowed = if (nameless) lender?.let(above::get) ?: repo.takeIf { VoiceNames.stem(it).isNotEmpty() && (code == null || only && !isCoded(it)) } else null
        val unnamed = code != null && borrowed == null
        val raw = borrowed ?: own
        val name = if (unnamed) NOTHING else clean(raw)
        val lent = lender?.let { calledBy(outward[it], here) }
        val shown = if (unnamed) (if (path.endsWith(".zip", ignoreCase = true)) "未命名压缩包" else "未命名音色")
        else lent ?: CharacterNames.withoutWorks(name.words).joinToString(" ").ifEmpty { respelt(raw).replace(gaps, " ").trim() }.ifEmpty { raw }
        val seen = CharacterNames.scope(near + CharacterNames.works(raw), around)
        // 分门别类放着一堆 model.pth 的：谁都认不出来，写上仓库和原来的文件名，不拿分类冒充名字。
        val sorted = above.indices.any { VoiceNames.stem(above[it]).isNotEmpty() && (outward[it].words.isNotEmpty() || outward[it].speech.isNotEmpty()) }
        val unsure = nameless && lender == null && raw != own && sorted && CharacterNames.find(shown, seen) == null
        val chinese = shown.any(::isChinese)
        val folder = if (chinese || !alone) null else outward.firstOrNull()?.let { calledBy(it, seen) }
        // 文件夹上的中文是作者自己写的。对照表只有在路径或仓库里也看得到出处时才比它准。
        val known = if (unnamed) null else CharacterNames.find(shown, seen)?.takeIf { folder == null || it.work in seen.works }
        val called = known?.chinese ?: folder
        val work = known?.work ?: near.singleOrNull() ?: folder?.let { CharacterNames.find(it, seen)?.work } ?: name.origin?.let { CharacterNames.works(it).singleOrNull() ?: it }
        val said = name.speech.ifEmpty { outward.firstOrNull { it.speech.isNotEmpty() }?.speech.orEmpty() }
        fun either(part: (Clean) -> String?): String? = part(name) ?: outward.firstNotNullOfOrNull(part)
        // 采样率说明不了是第几代：40k 的也有 v2。只认名字里明明白白写着的，没写就不标。
        val version = name.version ?: index?.let { clean(VoiceNames.base(it)).version } ?: either { it.version } ?: name.edition?.takeIf { it == "1" || it == "2" }
        val text = if (called == null || chinese) shown else both(called, shown)
        return VoiceTitle(
            // 几个 1.pth、2.pth 放在同一个文件夹里：借来的名字都一样，带上原来的文件名才分得清。
            text = if (unnamed) "$shown · ${code?.take(CODE_SHOWN)}" else if (unsure) "$repo · $short" else if (nameless && !alone && raw != own) "$text · $short" else text,
            tags = buildList {
                work?.let { add(CommunityTag(it, CommunityHue.VIOLET)) }
                said.forEach { add(CommunityTag(it, CommunityHue.TEAL)) }
                version?.let { add(CommunityTag("v$it", CommunityHue.SLATE)) }
                name.edition?.takeIf { it != version }?.let { add(CommunityTag("第${it}版", CommunityHue.SLATE)) }
                either { it.rate }?.let { add(CommunityTag("${it}k", CommunityHue.SLATE)) }
                name.rounds?.let { add(CommunityTag("${it}ep", CommunityHue.SLATE)) }
            },
            unnamed = unnamed,
        )
    }

    /** 文件夹 [name] 能不能拿来当音色的名字。写着中文的照 [calledBy] 判断；全是英文的，只写了作品、语言、female 这些的不算；一串编号也不算。 */
    private fun lends(name: String, folder: Clean, seen: CharacterNames.Scope): Boolean {
        if (VoiceNames.stem(name).isEmpty() || isCoded(name)) return false
        if (name.any(::isChinese)) return calledBy(folder, seen) != null
        val words = folder.words.filterNot { it.lowercase(Locale.ROOT) in groups }
        return !CharacterNames.onlyWorks(words) || CharacterNames.find(words.joinToString(" "), seen) != null
    }

    /** 文件夹上写的是谁：`苏茜`、`开拓者(女)`。只写了作品、语言、「旧版」「新版合集」「多角色」这些的，返回 null。[seen] 是看得到的出处。 */
    private fun calledBy(folder: Clean, seen: CharacterNames.Scope): String? {
        fun idle(word: String) = upkeep.matches(word) || amount.matches(word) || VoiceNames.stem(word).isEmpty()
        // 「合集」这种尾巴去掉以后，剩下的可能还是「新版」「多」。
        val words = CharacterNames.withoutWorks(folder.words.filterNot(::idle)).map { it.replace(kindTail, "") }.filterNot { it.isEmpty() || idle(it) }
        val text = words.joinToString(" ")
        if (text.length > MAX_CALLED || text.none(::isChinese)) return null
        // 角色和作品同名的（海绵宝宝），对照表里有就算。
        return text.takeIf { CharacterNames.find(it, seen) != null || CharacterNames.cutWorks(it).replace(kinds, "").any(::isChinese) }
    }

    /** 仓库本身就是某一个角色的：标题写成「刻晴 · Keqing」。认不出来的原样不动。 */
    fun ofRepo(): VoiceTitle {
        val title = card.displayName ?: card.name
        if (card.source == CommunitySource.VOICE_MODELS) return ofHeadline(title)
        val shown = CharacterNames.withoutWorks(clean(title).words).joinToString(" ")
        val known = if (shown.isEmpty() || title.any(::isChinese)) null else CharacterNames.find(shown, CharacterNames.scope(CharacterNames.works(title), around))
        return if (known == null) VoiceTitle(title) else VoiceTitle(both(known.chinese, shown), listOf(CommunityTag(known.work, CommunityHue.VIOLET)))
    }

    /** `刻晴 · Keqing`。没有中文叫法、两种写法一样的（6LACK、Herobrine），只写一遍。 */
    private fun both(called: String, shown: String) = if (called.equals(shown, ignoreCase = true)) shown else "$called · $shown"

    /**
     * VoiceModels 的标题是一整句：`Keqing - Genshin Impact JP [RVC V2 | 500 Epochs]`。后面接着的常是配音演员和训练参数，
     * 是谁只看打头写着名字的那一段，出自哪里看整句。原话照写，前面添上认出来的中文名。
     */
    private fun ofHeadline(title: String): VoiceTitle {
        if (title.any(::isChinese)) return VoiceTitle(title)
        val lead = title.split(headlineParts).map { clean(it).words }.firstOrNull { it.isNotEmpty() && !CharacterNames.onlyWorks(it) } ?: return VoiceTitle(title)
        val known = CharacterNames.find(CharacterNames.withoutWorks(lead).joinToString(" "), CharacterNames.scope(CharacterNames.works(title), emptySet())) ?: return VoiceTitle(title)
        return VoiceTitle(if (title.startsWith(known.chinese, ignoreCase = true)) title else "${known.chinese} · $title", listOf(CommunityTag(known.work, CommunityHue.VIOLET)))
    }

    /** [version] 是 RVC 的第几代；[edition] 是作者自己编的第几版（`donquixotev3`），两回事。[origin] 是括号里写着「出自哪里」的那几个字。 */
    private class Clean(
        val words: List<String>, val speech: List<String>, val version: String?, val edition: String?, val rate: String?, val rounds: String?, val origin: String? = null,
    )

    companion object {
        private const val ALONE = "(?<![a-z0-9])"
        private const val END = "(?![a-z0-9])"
        private fun rule(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)
        private val headlineParts = Regex("[()\\[\\]{}|:;,/]+|\\s+[-–—~]+\\s+")

        /** 网盘打包时加的时间、重复下载时加的「(1)」、训练工具只留最后一份时写的 2333333。 */
        private val leftovers = rule("(?:\\.zip)?-\\d{8}T\\d{6}Z(?:-\\d+){1,3}$|\\s*\\(\\d{1,2}\\)$|[ _-]?s?2333333$|[ _-]zip(?:-[0-9a-f]{8}){1,2}$")

        /** 下载站加在文件名上的网址，不是角色的名字。 */
        private val stamp = rule("$ALONE(?:www[ ._-])?weights[ ._-]?gg(?:[ ._-]com)?$END")

        /** 打错的 epoch：`250Epoth`、`epohs`。前后还连着字母的（Epothilone）是别的词。 */
        private val misspelt = rule("(?<![a-z])ep(?:oth|oh)(s?)(?![a-z])")
        private fun respelt(text: String) = text.replace(misspelt) { "Epoch" + it.groupValues[1] }

        /** `(From_Oshi_no_Ko)`、`(tord_from_eddsworld)`：说的是出自哪里，不是名字。没有括号的 `A_From_B` 说不准，不动。 */
        private val source = rule("[(（](?:[^()（）]*[^a-z0-9()（）])?from[ _]+([^()（）]*)[)）]")
        private const val MAX_ORIGIN = 24
        private val rounds = rule("${ALONE}e(\\d{1,5})[ _-]s\\d{1,7}$END|$ALONE(\\d{1,5}k?)[ _-]*(?:epochs?|eps?)$END|${ALONE}e(?:pochs?|p)?[ _-]?(\\d{2,5})$END|$ALONE(\\d{2,5})e$END")
        private val steps = rule("${ALONE}s(?:teps?)?[ _-]?\\d{3,7}$END|$ALONE\\d{1,7}k?[ _-]*steps?$END|$ALONE\\d{3,7}s$END|$ALONE[gd][ _-]\\d{3,}$END|$ALONE\\d{1,3}m\\d{1,2}s$END")
        private val rate = rule("$ALONE(32|40|44|48)k(?:hz)?$END")
        private val keys = rule("$ALONE[+-]?\\d{1,2}(?:[._]\\d{1,2})?[ _-]?keys?$END")
        private val version = rule("rvc(?:[ _.-]*v)?([12])$END")
        private val bareVersion = rule("${ALONE}v([12])$END(?!\\.\\d)")

        /** `v3`、`v1.1`，和贴在名字后面的 `GuraTalkV2`。前面至少三个字母，不然 `tv2` 也算了。 */
        private val edition = rule("(?:$ALONE|(?<=[a-z]{3}))v0?([1-9]\\d?(?:\\.\\d{1,2})?)$END")
        private val rvc = rule("${ALONE}rvc$END")
        private val gaps = Regex("[\\s_\\-,·~()（）\\[\\]【】《》「」]+")

        /** `ShenheJP`：贴在名字后面的语言。 */
        private val glued = Regex("(?<=[a-z])(JPN?|CN|ENG?|KR)$")
        private val speech = mapOf(
            "jp" to "日语", "jpn" to "日语", "ja" to "日语", "japanese" to "日语", "日语" to "日语", "日文" to "日语", "日配" to "日语",
            "cn" to "中文", "zh" to "中文", "chinese" to "中文", "mandarin" to "中文", "中文" to "中文", "中配" to "中文",
            "en" to "英语", "eng" to "英语", "english" to "英语", "英语" to "英语", "英文" to "英语", "英配" to "英语",
            "kr" to "韩语", "kor" to "韩语", "korean" to "韩语", "韩语" to "韩语", "韩文" to "韩语",
        )

        /** 标签上的这个字是不是语种。 */
        fun isSpeech(label: String): Boolean = label in speeches
        private val speeches = speech.values.toSet()

        /** 说明不了是谁的声音的词。 */
        private val noise = setOf("prezipped", "pretrained", "final", "latest", "infer", "inference", "rmvpe", "crepe", "harvest", "f0", "ov2", "model", "models", "weight", "weights", "模型", "音色")
        private val joints = setOf("and", "from", "by", "&", "+")

        /** 落在末尾、后面本该还有字的：`Ai Hoshino From`、`… From The`。 */
        private fun dangling(words: List<String>): Int {
            fun low(back: Int) = words.getOrNull(words.size - back)?.lowercase(Locale.ROOT)
            return if (low(1) in joints) 1 else if (low(1) == "the" && low(2) == "from") 2 else 0
        }

        /** 一长串编号：`1976517e-2071-4f3c-abe2-bedf914c8244`、下载站给的一串字母数字。 */
        private val CODED = Regex("(?=.*\\d)[0-9a-f]{8}[0-9a-f-]{12,}", RegexOption.IGNORE_CASE)
        private const val CODE_SHOWN = 8
        private val NOTHING = Clean(emptyList(), emptyList(), null, null, null, null)

        private fun isCoded(name: String) = CODED.matches(name.replace(leftovers, ""))

        /** `AkaneSonozaki`：前一个词的最后一个字母小写，后一个词的开头大写。 */
        private val hump = Regex("(?<=\\p{Ll})(?=\\p{Lu}\\p{Ll})")

        /** 姓里本来就连着写的（McKinnon、DeLaCruz、LeBron），和习惯写成一个词的，不拆。 */
        private val prefixes = setOf("Mc", "Mac", "De", "La", "Le", "Da", "Di", "Du", "El", "Al", "Fitz")
        private val oneWord = setOf("spongebob", "youtube", "youtuber", "pewdiepie", "tiktok", "deepfake", "fromsoftware")

        /** 连着写的名字按大小写断开：`ErikaRatUmi` 是三个词。 */
        private fun apart(word: String): List<String> {
            if (word.lowercase(Locale.ROOT) in oneWord) return listOf(word)
            val words = ArrayList<String>()
            for (piece in word.split(hump)) {
                val before = words.lastOrNull()
                // `erikaRatUmi` 的头一段一个大写都没有，那就说不上是哪个姓的开头。
                val capital = before?.indexOfLast(Char::isUpperCase) ?: -1
                val glued = before != null && (before.length == 1 || capital >= 0 && before.drop(capital) in prefixes)
                if (glued) words[words.lastIndex] = before + piece else words += piece
            }
            return words
        }

        private fun clean(text: String): Clean {
            var left = text.replace(leftovers, "").replace(stamp, " ").let(::respelt)
            val origin = source.find(left)?.groupValues?.get(1)?.replace(gaps, " ")?.trim()?.take(MAX_ORIGIN)?.trim()?.ifEmpty { null }
            left = left.replace(source, " ")
            fun take(rule: Regex): String? {
                val hit = rule.find(left) ?: return null
                left = left.replace(rule, " ")
                return hit.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            }
            val rounds = take(rounds)
            take(steps)
            val rate = take(rate)
            take(keys)
            val said = take(version)
            val bare = take(bareVersion)
            val edition = take(edition) ?: bare.takeIf { said != null }
            val version = said ?: bare
            take(rvc)
            val spoken = LinkedHashSet<String>()
            val words = ArrayList<String>()
            for (raw in left.split(gaps).flatMap(::apart)) {
                val tail = glued.find(raw)?.value
                tail?.let { spoken += speech.getValue(it.lowercase(Locale.ROOT)) }
                val word = if (tail == null) raw else raw.dropLast(tail.length)
                val low = word.lowercase(Locale.ROOT)
                if (low in speech) spoken += speech.getValue(low) else if (word.any(Char::isLetterOrDigit) && low !in noise || low in joints) words += word
            }
            // 打头的 From 后面还有字，那就是名字的一部分：From The Depths。
            while (words.firstOrNull()?.lowercase(Locale.ROOT).let { it in joints && (it != "from" || words.size == 1) }) words.removeAt(0)
            while (dangling(words) > 0) repeat(dangling(words)) { words.removeAt(words.lastIndex) }
            return Clean(words, spoken.toList(), version, edition, rate, rounds, origin)
        }

        /**
         * 放在同一个文件夹里的 [paths] 是不是同一个人。去掉训练参数后一样的算；后面还多几个字的，
         * 多出来的得是情绪、编号、第几版（`suxi`、`suxi_happy`、`苏茜2`）。`ling` 和 `linghua` 只是开头一样，不算。
         */
        fun samePerson(paths: List<String>): Boolean {
            if (paths.size == 1) return true
            val names = paths.map { path -> clean(VoiceNames.base(path)).words.map { it.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit) }.filter { it.isNotEmpty() } }
            val who = names.map { it.joinToString("") }.minBy { it.length }
            // 只有编号的（1.pth、11.pth）看不出是不是同一个人。
            return who.any { !it.isDigit() } && names.all { words ->
                val read = words.runningReduce { left, word -> left + word }.indexOf(who)
                if (read >= 0) words.drop(read + 1).all(::minor)
                else words.joinToString("").let { it.startsWith(who) && !(who.last().isDigit() && it[who.length].isDigit()) && minor(it.removePrefix(who)) }
            }
        }

        /** 跟在名字后面、说的还是同一个人的词。 */
        private fun minor(word: String): Boolean = word.all(Char::isDigit) || word in moods || upkeep.matches(word) || word.replace(kinds, "").isEmpty()

        /** 仓库作者记更新用的：`旧版`、`已更新5.0`、`第二批`。 */
        private val upkeep = Regex("[最全]?[新旧老]版本?|最新|(?:已|待|未)?更新[至到中]?[\\d.]*版?|第[一二三四五六七八九十\\d]+[批期弹版]")

        /** 说的是一类东西，不是一个人的名字。 */
        private const val KIND = "模型|音色|声音|声线|声库|语音|音源|音频|角色|人物|合集|合辑|全集|整合包?|系列"
        /** 「多角色」「三人合集」去掉尾巴以后剩下的。 */
        private val amount = Regex("[多单双各全几数两新旧老大小]人?|[一二两三四五六七八九十百\\d]+[个位种人名]")
        private val kindTail = Regex("的?(?:$KIND)+$")
        private val kinds = Regex(
            "$KIND|其[他它余]|未分类|分类|杂项|少[女年]|御姐|萝莉|正太|大叔|青年|成[年男女]|老人|小孩|儿童|[男女][性生声主]?|游戏|动[漫画]|番剧|二次元|三次元|虚拟|主播|歌手|明星|影视|电[影视]剧?|小说|" +
                "原创|自制|热门|常用|推荐|精[选品]|免费|分享|公[开共]|收藏|我的|主角|测试|试用|备[份用]|下载|新建|文件夹?|资源|素材|训练|翻唱|唱歌|歌声|说话|干声|配音|" +
                "正常|普通|平静|中立|温柔|开心|高兴|快乐|激动|兴奋|生气|愤怒|悲伤|难过|伤心|害怕|惊讶|情绪|情感|日常|战斗|[中日英韩国粤][文语服配区]|汉语|普通话|方言|四川话|东北话|版本?|" +
                "全部|所有|部分|单独|独立|索引|权重|底模|[的和与及声音]",
        )
        private const val MAX_CALLED = 12

        /** 英文文件夹里说的是一类、不是一个人的词。 */
        private val groups = setOf(
            "voice", "voices", "female", "females", "male", "males", "girl", "girls", "boy", "boys", "woman", "women", "man", "men", "kid", "kids", "character", "characters", "game", "games", "gaming", "anime", "cartoon", "cartoons",
            "singer", "singers", "singing", "song", "songs", "vtuber", "vtubers", "public", "private", "other", "others", "misc", "old", "new", "all", "collection", "collections", "pack", "packs", "archive", "archives", "test", "tests",
        )

        /** 同一个人的几份音色，名字后面常写的英文。 */
        private val moods = setOf(
            "happy", "sad", "angry", "calm", "neutral", "normal", "soft", "gentle", "excited", "serious", "scared", "shy", "whisper", "sing", "singing", "song", "talk", "talking", "speech", "speaking",
            "battle", "daily", "test", "alt", "new", "old", "beta", "retrain", "clean",
        )

        /** 文件夹胶囊上的字：作品和语言写中文，别的去掉下划线。 */
        fun folder(name: String): String {
            val plain = name.replace(gaps, " ").trim().ifEmpty { name }
            val work = CharacterNames.works(name).singleOrNull()?.takeIf { CharacterNames.withoutWorks(plain.split(' ')).joinToString(" ") == plain }
            return (work ?: speech[plain.lowercase(Locale.ROOT)] ?: plain).take(MAX_FOLDER)
        }

        private const val MAX_FOLDER = 24
        private fun isChinese(char: Char) = char in '\u4e00'..'\u9fff'
    }
}

/** 仓库里能装的一条：一个 .pth（配好了索引的连索引一起算），或者一个 .zip。 */
internal data class RepoVoice(
    val main: ModelHubNetwork.ModelScopeFile,
    val index: ModelHubNetwork.ModelScopeFile?,
    val title: VoiceTitle,
    /** 在哪个文件夹胶囊下面；null 归「其他」。 */
    val folder: String?,
    /** 看得出来的毛病，要紧的在前，见 [CommunityFit.doubts]。 */
    val doubts: List<CommunityFit.Doubt>,
) {
    /** 一定用不了，不让下。 */
    val blocked: Boolean get() = doubts.any { it.blocks }

    /** 列表里这一行要写的提醒；[CommunityFit.Doubt.quiet] 的选中了才写。 */
    fun warning(picked: Boolean): CommunityFit.Doubt? = doubts.firstOrNull { picked || !it.quiet }

    /** 完整路径，一个仓库里不会重。 */
    val key: String get() = main.metadata.path

    /** 一共要下多少、里面有什么。[index] 是真正要一起下的那个索引，可能手动换过。 */
    fun size(index: ModelHubNetwork.ModelScopeFile? = this.index): String = size(main, index)

    /** 搜的时候比对的字。 */
    val words: String = (listOf(key, title.text) + title.tags.map { it.text }).joinToString(" ").lowercase(Locale.ROOT)

    fun says(all: List<String>): Boolean = all.all { it in words }

    companion object {
        private const val MB = 1L shl 20

        fun size(main: ModelHubNetwork.ModelScopeFile, index: ModelHubNetwork.ModelScopeFile?): String {
            val mb = ((main.metadata.sizeBytes + (index?.metadata?.sizeBytes ?: 0L)) / MB).coerceAtLeast(1L)
            return "$mb MB" + if (main.metadata.kind == ModelScopeCatalog.FileKind.ZIP) " · 压缩包" else if (index != null) " · 含索引" else ""
        }
    }
}

/** 一颗文件夹胶囊。[folder] 为 null 是「其他」。 */
internal data class RepoFolder(val label: String, val folder: String?, val count: Int)

/** 一个仓库的文件列表整理成的一条条音色（纯 JVM）。几千个文件的也只过几遍。 */
internal class RepoVoices private constructor(
    val all: List<RepoVoice>,
    val folders: List<RepoFolder>,
    /** 仓库里能下的全部索引，手动挑的时候用。 */
    val indexes: List<ModelHubNetwork.ModelScopeFile>,
    /** 没列出来的运行环境压缩包有几个，见 [CommunityFit.runtime]。 */
    val runtimes: Int = 0,
    /** 又大又平的仓库才有的三行胶囊，见 [RepoSift]。 */
    val sift: RepoSift? = null,
    /** 音色很多、列表却不全：不能拿看得见的这些当全部来分类。 */
    val partial: Boolean = false,
) {
    /** 给 [voice] 手动挑索引时的先后：放在一起的在前，名字像的其次。显示的中文名也拿来比，`suxi.pth` 找得到别处「苏茜」文件夹里的。 */
    fun indexesFor(voice: RepoVoice): List<ModelHubNetwork.ModelScopeFile> =
        VoiceNames.ranked(voice.key, indexes.map { it.metadata.path }, voice.title.text.substringBefore(" · ")).map(indexes::get)

    /** [folder] 是点亮的那颗胶囊，null 是「全部」；[typed] 里的几个词都要有。 */
    fun shown(folder: RepoFolder?, typed: String): List<RepoVoice> {
        val words = asked(typed)
        if (folder == null && words.isEmpty()) return all
        return all.filter { voice -> (folder == null || voice.folder == folder.folder) && voice.says(words) }
    }

    companion object {
        val EMPTY = RepoVoices(emptyList(), emptyList(), emptyList())

        /** 搜索框里的字分成几个词，几个都要有才算。 */
        fun asked(typed: String): List<String> = typed.lowercase(Locale.ROOT).split(' ').filter { it.isNotEmpty() }

        /** 少于这么多条的一眼看得完，不用分组，也不用搜。 */
        const val MANY = 8
        private const val MAX_FOLDERS = 24

        /**
         * [whole] 为 false 是文件列表不全，[holes] 是哪些文件夹没列全，见 [ModelScopeSelectionPolicy.siblingIndexes]。
         * [root] 不是空串时，这只是其中一个文件夹的。
         * 卡片指着的就是里面一个文件的（见 [ModelScopeCatalog.ModelCard.link]），只摆那一个；旁边的照样拿来认名字、配索引，才不会配错人。
         */
        fun of(files: List<ModelHubNetwork.ModelScopeFile>, whole: Boolean, card: ModelScopeCatalog.ModelCard, holes: Set<String> = emptySet(), root: String = ""): RepoVoices {
            val only = (card.link as? VoiceLink.Hosted)?.file
            val (indexes, offered) = files.partition { it.metadata.kind == ModelScopeCatalog.FileKind.INDEX }
            val (runtimes, voices) = offered.partition { it.metadata.path != only && CommunityFit.runtime(it.metadata.path) }
            // 对不上原版的索引下载不了，配上了反而连音色都装不成。
            val sound = indexes.filterNot { it.sha256.isNullOrBlank() }
            // 标题上写的第几代，和真要一起下的那个索引，看的是同一份。
            val pairs = ModelScopeSelectionPolicy.siblingIndexes(files, whole, holes).filterValues { !it.sha256.isNullOrBlank() }
            val titles = VoiceTitles(card)
            val around = CommunityFit.Around(card, files.map { it.metadata }, whole)
            // 里面是同一个音色（几个轮次、几种情绪也算）的文件夹，上面的名字才是这个音色的。
            val personal = voices.map { it.metadata.path }.groupBy(ModelScopeSelectionPolicy::directory).filterValues { VoiceTitles.samePerson(it) }.keys
            val places = places(voices.map { it.metadata.path })
            val busy = places.filterNotNull().groupingBy { it }.eachCount().filterValues { it > 1 }.entries.sortedByDescending { it.value }.take(MAX_FOLDERS)
            val rest = voices.size - busy.sumOf { it.value }
            val folders = if (voices.size < MANY || busy.size + (if (rest > 0) 1 else 0) < 2) emptyList()
            else busy.map { RepoFolder(VoiceTitles.folder(it.key), it.key, it.value) } + listOfNotNull(RepoFolder("其他", null, rest).takeIf { rest > 0 })
            val named = folders.mapNotNullTo(HashSet()) { it.folder }
            val all = voices.mapIndexed { i, file ->
                RepoVoice(
                    main = file,
                    index = pairs[file.metadata.path],
                    title = titles.of(
                        file.metadata.path, pairs[file.metadata.path]?.metadata?.path,
                        alone = ModelScopeSelectionPolicy.directory(file.metadata.path) in personal, only = voices.size == 1 && whole && root.isEmpty(),
                    ),
                    folder = places[i]?.takeIf { it in named },
                    doubts = CommunityFit.doubts(file.metadata, card, around),
                )
            }
            if (only != null) return RepoVoices(all.filter { it.key == only }, emptyList(), sound)
            // 看不出是谁的往后放，用不了的放到最后，别挡在前面。
            val sorted = all.sortedBy { if (it.blocked) 2 else if (it.title.unnamed) 1 else 0 }
            return RepoVoices(
                sorted, folders, sound, runtimes.size,
                sift = RepoSift.of(sorted, whole, flat = places.all { it == null }), partial = !whole && sorted.size > RepoSift.MORE_THAN,
            )
        }

        /** 每个文件在哪个顶层文件夹里。大家都在同一个文件夹下面的，往里走一层再分。 */
        private fun places(paths: List<String>): List<String?> {
            val folders = paths.map { it.split('/').dropLast(1) }
            var shared = folders.firstOrNull().orEmpty()
            for (folder in folders) shared = shared.zip(folder).takeWhile { (a, b) -> a == b }.map { it.first }
            return folders.map { it.getOrNull(shared.size) }
        }
    }
}
