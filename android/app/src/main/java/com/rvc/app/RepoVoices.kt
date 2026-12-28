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
     */
    fun of(path: String, index: String? = null, alone: Boolean = true): VoiceTitle {
        // 训练存档的名字（G_2333333.pth）和 model.pth 一样，说明不了是谁的。
        val named = if (VoiceNames.checkpoint(path)) path.substringBeforeLast('/', "") + "/model.pth" else path
        val raw = VoiceNames.full(named, card.displayName ?: card.name)
        val coded = CODED.matches(raw)
        val name = clean(raw)
        val outward = path.split('/').dropLast(1).asReversed().map { folder -> folders.getOrPut(folder) { clean(folder) } }
        val near = CharacterNames.works(path)
        val shown = if (coded) raw else CharacterNames.withoutWorks(name.words).joinToString(" ").ifEmpty { raw.replace(gaps, " ").trim() }.ifEmpty { raw }
        val seen = around + near + CharacterNames.works(raw)
        val chinese = shown.any(::isChinese)
        val folder = if (chinese || !alone) null else outward.firstOrNull()?.let { calledBy(it, seen) }
        // 文件夹上的中文是作者自己写的。对照表只有在路径或仓库里也看得到出处时才比它准。
        val known = CharacterNames.find(shown, seen)?.takeIf { folder == null || it.work in seen }
        val called = known?.chinese ?: folder
        val work = known?.work ?: near.singleOrNull() ?: folder?.let { CharacterNames.find(it, seen)?.work }
        val said = name.speech.ifEmpty { outward.firstOrNull { it.speech.isNotEmpty() }?.speech.orEmpty() }
        fun either(part: (Clean) -> String?): String? = part(name) ?: outward.firstNotNullOfOrNull(part)
        // 采样率说明不了是第几代：40k 的也有 v2。只认名字里明明白白写着的，没写就不标。
        val version = name.version ?: index?.let { clean(VoiceNames.base(it)).version } ?: either { it.version }
        return VoiceTitle(
            text = if (called == null || chinese) shown else "$called · $shown",
            tags = buildList {
                work?.let { add(CommunityTag(it, CommunityHue.VIOLET)) }
                said.forEach { add(CommunityTag(it, CommunityHue.TEAL)) }
                version?.let { add(CommunityTag("v$it", CommunityHue.SLATE)) }
                either { it.rate }?.let { add(CommunityTag("${it}k", CommunityHue.SLATE)) }
                name.rounds?.let { add(CommunityTag("${it}ep", CommunityHue.SLATE)) }
            },
        )
    }

    /** 文件夹上写的是谁：`苏茜`、`开拓者(女)`。只写了作品、语言、「旧版」「女角色」这些的，返回 null。[seen] 是看得到的出处。 */
    private fun calledBy(folder: Clean, seen: Set<String>): String? {
        val words = CharacterNames.withoutWorks(folder.words.filterNot { upkeep.matches(it) || VoiceNames.stem(it).isEmpty() }).map { it.replace(kindTail, "") }.filter { it.isNotEmpty() }
        val text = words.joinToString(" ")
        if (text.length > MAX_CALLED || text.none(::isChinese)) return null
        // 角色和作品同名的（海绵宝宝），对照表里有就算。
        return text.takeIf { CharacterNames.find(it, seen) != null || CharacterNames.cutWorks(it).replace(kinds, "").any(::isChinese) }
    }

    /** 仓库本身就是某一个角色的：标题写成「刻晴 · Keqing」。认不出来的原样不动。 */
    fun ofRepo(): VoiceTitle {
        val title = card.displayName ?: card.name
        val shown = CharacterNames.withoutWorks(clean(title).words).joinToString(" ")
        val known = if (shown.isEmpty() || title.any(::isChinese)) null else CharacterNames.find(shown, around)
        return if (known == null) VoiceTitle(title) else VoiceTitle("${known.chinese} · $shown", listOf(CommunityTag(known.work, CommunityHue.VIOLET)))
    }

    private class Clean(val words: List<String>, val speech: List<String>, val version: String?, val rate: String?, val rounds: String?)

    companion object {
        private const val ALONE = "(?<![a-z0-9])"
        private const val END = "(?![a-z0-9])"
        private fun rule(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)

        /** 网盘打包时加的时间、重复下载时加的「(1)」、训练工具只留最后一份时写的 2333333。 */
        private val leftovers = rule("(?:\\.zip)?-\\d{8}T\\d{6}Z(?:-\\d+){1,3}$|\\s*\\(\\d{1,2}\\)$|[ _-]?s?2333333$")
        private val rounds = rule("${ALONE}e(\\d{1,5})[ _-]s\\d{1,7}$END|$ALONE(\\d{1,5}k?)[ _-]*(?:epochs?|eps?)$END|${ALONE}e(?:pochs?|p)?[ _-]?(\\d{2,5})$END|$ALONE(\\d{2,5})e$END")
        private val steps = rule("${ALONE}s(?:teps?)?[ _-]?\\d{3,7}$END|$ALONE\\d{1,7}k?[ _-]*steps?$END|$ALONE\\d{3,7}s$END|$ALONE[gd][ _-]\\d{3,}$END|$ALONE\\d{1,3}m\\d{1,2}s$END")
        private val rate = rule("$ALONE(32|40|44|48)k(?:hz)?$END")
        private val keys = rule("$ALONE[+-]?\\d{1,2}(?:[._]\\d{1,2})?[ _-]?keys?$END")
        private val version = rule("rvc(?:[ _.-]*v)?([12])$END|${ALONE}v([12])$END")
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

        /** 说明不了是谁的声音的词。 */
        private val noise = setOf("prezipped", "pretrained", "final", "latest", "infer", "inference", "rmvpe", "crepe", "harvest", "f0", "ov2", "model", "models", "weight", "weights", "模型", "音色")
        private val joints = setOf("and", "from", "by", "&", "+")
        private val CODED = Regex("[0-9a-f-]{20,}", RegexOption.IGNORE_CASE)

        private fun clean(text: String): Clean {
            var left = text.replace(leftovers, "")
            fun take(rule: Regex): String? {
                val hit = rule.find(left) ?: return null
                left = left.replace(rule, " ")
                return hit.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            }
            val rounds = take(rounds)
            take(steps)
            val rate = take(rate)
            take(keys)
            val version = take(version)
            take(rvc)
            val said = LinkedHashSet<String>()
            val words = ArrayList<String>()
            for (raw in left.split(gaps)) {
                val tail = glued.find(raw)?.value
                tail?.let { said += speech.getValue(it.lowercase(Locale.ROOT)) }
                val word = if (tail == null) raw else raw.dropLast(tail.length)
                val low = word.lowercase(Locale.ROOT)
                if (low in speech) said += speech.getValue(low) else if (word.any(Char::isLetterOrDigit) && low !in noise || low in joints) words += word
            }
            while (words.firstOrNull()?.lowercase(Locale.ROOT) in joints) words.removeAt(0)
            while (words.lastOrNull()?.lowercase(Locale.ROOT) in joints) words.removeAt(words.lastIndex)
            return Clean(words, said.toList(), version, rate, rounds)
        }

        /** 仓库作者记更新用的：`旧版`、`已更新5.0`、`第二批`。 */
        private val upkeep = Regex("[最全]?[新旧老]版本?|最新|(?:已|待|未)?更新[至到中]?[\\d.]*版?|第[一二三四五六七八九十\\d]+[批期弹版]")

        /** 说的是一类东西，不是一个人的名字。 */
        private const val KIND = "模型|音色|声音|声线|声库|语音|音源|音频|角色|人物|合集|合辑|全集|整合包?|系列"
        private val kindTail = Regex("的?(?:$KIND)+$")
        private val kinds = Regex(
            "$KIND|其[他它余]|未分类|分类|杂项|少[女年]|御姐|萝莉|正太|大叔|青年|成[年男女]|老人|小孩|儿童|[男女][性生声主]?|游戏|动[漫画]|番剧|二次元|三次元|虚拟|主播|歌手|明星|影视|电[影视]剧?|小说|" +
                "原创|自制|热门|常用|推荐|精[选品]|免费|分享|公[开共]|收藏|我的|主角|测试|试用|备[份用]|下载|新建|文件夹?|资源|素材|训练|翻唱|唱歌|歌声|说话|干声|配音|" +
                "正常|普通|平静|中立|温柔|开心|高兴|快乐|激动|兴奋|生气|愤怒|悲伤|难过|伤心|害怕|惊讶|情绪|情感|日常|战斗|[中日英韩国粤][文语服配区]|汉语|普通话|方言|四川话|东北话|版本?|" +
                "全部|所有|部分|单独|独立|索引|权重|底模|[的和与及声音]",
        )
        private const val MAX_CALLED = 12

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
    val doubt: CommunityFit.Doubt?,
) {
    /** 完整路径，一个仓库里不会重。 */
    val key: String get() = main.metadata.path

    /** 一共要下多少、里面有什么。[index] 是真正要一起下的那个索引，可能手动换过。 */
    fun size(index: ModelHubNetwork.ModelScopeFile? = this.index): String {
        val mb = ((main.metadata.sizeBytes + (index?.metadata?.sizeBytes ?: 0L)) / MB).coerceAtLeast(1L)
        return "$mb MB" + if (main.metadata.kind == ModelScopeCatalog.FileKind.ZIP) " · 压缩包" else if (index != null) " · 含索引" else ""
    }

    /** 搜的时候比对的字。 */
    val words: String = (listOf(key, title.text) + title.tags.map { it.text }).joinToString(" ").lowercase(Locale.ROOT)

    private companion object {
        const val MB = 1L shl 20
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
) {
    /** 给 [voice] 手动挑索引时的先后：放在一起的在前，名字像的其次。显示的中文名也拿来比，`suxi.pth` 找得到别处「苏茜」文件夹里的。 */
    fun indexesFor(voice: RepoVoice): List<ModelHubNetwork.ModelScopeFile> =
        VoiceNames.ranked(voice.key, indexes.map { it.metadata.path }, voice.title.text.substringBefore(" · ")).map(indexes::get)

    /** [folder] 是点亮的那颗胶囊，null 是「全部」；[typed] 里的几个词都要有。 */
    fun shown(folder: RepoFolder?, typed: String): List<RepoVoice> {
        val words = typed.lowercase(Locale.ROOT).split(' ').filter { it.isNotEmpty() }
        if (folder == null && words.isEmpty()) return all
        return all.filter { voice -> (folder == null || voice.folder == folder.folder) && words.all { it in voice.words } }
    }

    companion object {
        val EMPTY = RepoVoices(emptyList(), emptyList(), emptyList())

        /** 少于这么多条的一眼看得完，不用分组，也不用搜。 */
        const val MANY = 8
        private const val MAX_FOLDERS = 24

        /** [whole] 为 false 是文件列表不全，[holes] 是哪些文件夹没列全，见 [ModelScopeSelectionPolicy.siblingIndexes]。 */
        fun of(files: List<ModelHubNetwork.ModelScopeFile>, whole: Boolean, card: ModelScopeCatalog.ModelCard, holes: Set<String> = emptySet()): RepoVoices {
            val (indexes, voices) = files.partition { it.metadata.kind == ModelScopeCatalog.FileKind.INDEX }
            // 对不上原版的索引下载不了，配上了反而连音色都装不成。
            val sound = indexes.filterNot { it.sha256.isNullOrBlank() }
            val pairs = ModelScopeSelectionPolicy.siblingIndexes(files, whole, holes)
            val titles = VoiceTitles(card)
            // 里面是同一个音色（几个轮次、几种情绪也算）的文件夹，上面的名字才是这个音色的。
            val personal = voices.map { it.metadata.path }.groupBy(ModelScopeSelectionPolicy::directory).filterValues { inside ->
                val stems = inside.map(VoiceNames::stem)
                val short = stems.minBy { it.length }
                stems.size == 1 || (short.isNotEmpty() && stems.all { it.startsWith(short) })
            }.keys
            val places = places(voices.map { it.metadata.path })
            val busy = places.filterNotNull().groupingBy { it }.eachCount().filterValues { it > 1 }.entries.sortedByDescending { it.value }.take(MAX_FOLDERS)
            val rest = voices.size - busy.sumOf { it.value }
            val folders = if (voices.size < MANY || busy.size + (if (rest > 0) 1 else 0) < 2) emptyList()
            else busy.map { RepoFolder(VoiceTitles.folder(it.key), it.key, it.value) } + listOfNotNull(RepoFolder("其他", null, rest).takeIf { rest > 0 })
            val named = folders.mapNotNullTo(HashSet()) { it.folder }
            val all = voices.mapIndexed { i, file ->
                RepoVoice(
                    main = file,
                    index = pairs[file.metadata.path]?.takeUnless { it.sha256.isNullOrBlank() },
                    title = titles.of(file.metadata.path, pairs[file.metadata.path]?.metadata?.path, ModelScopeSelectionPolicy.directory(file.metadata.path) in personal),
                    folder = places[i]?.takeIf { it in named },
                    doubt = CommunityFit.doubt(file.metadata, card),
                )
            }
            // 用不了的训练存档放到最后，别挡在前面。
            return RepoVoices(all.sortedBy { it.doubt?.blocks == true }, folders, sound)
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
