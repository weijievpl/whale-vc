/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.text.Normalizer

/** T-133：从文件名和文件夹名看出音色叫什么、索引是谁的（纯 JVM，只看字，不碰文件）。 */
internal object VoiceNames {
    private val gaps = Regex("[\\s_\\-.,+·~()（）\\[\\]【】《》「」]+")
    private val extensions = Regex("(\\.(pth|zip|index))+$", RegexOption.IGNORE_CASE)

    /** 训练工具加在名字后面的：轮数、步数、版本、采样率。 */
    private val training = Regex("e\\d{2,}|\\d{2,}e|s\\d{2,}|\\d{2,}s|\\d*ep(?:och|oth|oh)s?\\d*|\\d*steps?\\d*|best|final|latest|v[12]|\\d{2}k(hz)?|f0|rvc|rmvpe|infer")

    /** 说明不了是谁的声音的名字。 */
    private val vague = setOf(
        "model", "models", "weight", "weights", "voice", "voices", "file", "files", "download", "downloads", "output", "assets", "logs", "new",
        "模型", "音色", "声音", "权重", "推理", "索引", "推理模型", "声音模型", "音色模型", "变声模型", "rvc模型", "新建文件夹", "未命名", "未命名文件",
    )

    /** RVC 给索引起名的固定开头：added_IVF1024_Flat_nprobe_1_。 */
    private val indexHead = Regex("^(?:(?:added|trained|total)[\\s_-]+(?:ivf\\d+[\\s_-]+)?|ivf\\d+[\\s_-]+)(?:flat[\\s_-]*)?(?:nprobe[\\s_-]*\\d+[\\s_-]*)?", RegexOption.IGNORE_CASE)

    /** 训练工具没改过的默认名字，几百个角色都叫这个，说明不了是谁的。比的是去掉训练尾巴、连成一串以后的字。 */
    private val unnamed = setOf("defaultexpname", "expname", "mitest", "srcfeat")

    /** 训练存档：G_2333333.pth、D_2333333.pth、f0G40k.pth 之类。 */
    private val checkpoints = Regex("(f0)?[gd](_\\d+|\\d+k|_latest)\\.pth", RegexOption.IGNORE_CASE)

    /** 写着第几代的词：`v1`、`rvc2`、`rvcv2`，和贴在名字后面的 `alicev1`、`爱丽丝v1`。前面少于三个字母的（`tv2`）不算。 */
    private val generation = Regex("(?:.*rvc|.*(?:[a-z]{3}|[^a-z0-9])v|v)([12])")

    private const val EXACT = 1000

    /** 旁边的索引不超过这么多个，就算写着别的名字也先列出来。 */
    private const val FEW_BESIDE = 3
    private const val MAX_NAME = 48

    /** 整理条目路径；文件夹、苹果电脑和系统留下的杂物返回 null。 */
    fun tidy(entry: String): String? {
        val parts = Normalizer.normalize(entry.replace('\\', '/'), Normalizer.Form.NFC).split('/')
        if (parts.last().isEmpty() || parts.last().startsWith('.') || "__MACOSX" in parts) return null
        return parts.filter { it.isNotEmpty() && it != "." }.joinToString("/")
    }

    /** 最后一段，去掉 .pth / .zip / .index。文件夹名里别的点不动。 */
    fun base(path: String): String = path.substringAfterLast('/').replace(extensions, "").trim()

    fun checkpoint(path: String): Boolean = checkpoints.matches(path.substringAfterLast('/'))

    /** 每个模型的名字：文件名有意义就用它；叫 model.pth 之类的，往外找文件夹名，再不行用压缩包的名字。 */
    fun plain(models: List<String>, packageName: String): List<String> = models.map { full(it, packageName).take(MAX_NAME) }

    /** 同 [plain]，不截短，只拿来显示。 */
    fun full(path: String, packageName: String): String =
        (listOf(base(path)) + outward(path) + base(packageName)).firstOrNull { !isVague(it) } ?: base(path)

    /** 重名的加上原文件名或者文件夹名来区分，再不行就编号。比的是最后的角色名：「胡桃 v2」和「胡桃_v2」算同一个。 */
    fun unique(plain: List<String>, models: List<String>): List<String> {
        val count = plain.groupingBy { it }.eachCount()
        val used = HashSet<String>()
        return models.mapIndexed { i, path ->
            val name = plain[i]
            val longer = if (count.getValue(name) == 1) emptyList()
            else (listOf(base(path)) + outward(path)).map { it.take(MAX_NAME) }.filter { it != name }.map { "$name $it" }
            (longer.asSequence() + name + generateSequence(2) { it + 1 }.map { "$name $it" }).first { used.add(PthConvert.cleanVoiceId("$it.pth")) }
        }
    }

    /**
     * 给每个模型排出它的索引（下标），最像的在前。看不出是谁的索引不硬塞给谁：宁可没有索引，也不能配错人。
     * 只有一个模型时，包里的索引就是它的；同一个音色的不同轮次共用一个索引。
     */
    fun pair(models: List<String>, plain: List<String>, indexes: List<String>): List<List<Int>> {
        val keys = plain.map { key(it) }
        val alike = indexes.map { x -> models.indices.map { likeness(keys[it], models[it], x) } }
        val owners = indexes.mapIndexed { i, x -> owners(x, models, keys, alike[i]) }
        return models.indices.map { m ->
            val mine = indexes.indices.filter { m in owners[it] }
            // 有名字对得上的，就不再考虑写着别人名字的。
            mine.filter { alike[it][m] > 0 || keyOf(indexes[it]).isEmpty() }.ifEmpty { mine }.sortedWith(
                compareByDescending<Int> { alike[it][m] }.thenByDescending { closeness(models[m], indexes[it]) }.thenByDescending { grade(indexes[it]) },
            )
        }
    }

    /** 一起选中的散文件：每个 .pth 用哪个 .index（都是下标）。没配上的不在里面。 */
    fun pairFiles(names: List<String>): Map<Int, Int> {
        fun ending(suffix: String) = names.indices.filter { names[it].trim().endsWith(suffix, ignoreCase = true) }
        val models = ending(".pth")
        val indexes = ending(".index")
        if (models.isEmpty() || indexes.isEmpty()) return emptyMap()
        val paths = models.map { names[it].trim() }
        val pairs = pair(paths, plain(paths, ""), indexes.map { names[it].trim() })
        return buildMap { pairs.forEachIndexed { i, mine -> if (mine.isNotEmpty()) put(models[i], indexes[mine.first()]) } }
    }

    /** 一堆索引按名字登记好，再一个个问「谁和这个模型同名」：几千个文件的仓库也不用两两去比。 */
    class Namesakes(private val indexes: List<String>) {
        private val byFile = indexes.indices.groupBy { base(indexes[it]).lowercase() }
        private val byVoice = indexes.indices.groupBy { keyOf(indexes[it]) } - ""

        /** 和 [model] 同名的那一个索引（下标）：文件名一样，或去掉训练工具加的头尾以后一样。没有、或者分不出是哪一个时返回 null。 */
        fun of(model: String): Int? {
            val same = (byFile[base(model).lowercase()] ?: byVoice[key(base(model))]).orEmpty().filter { sameGeneration(model, indexes[it]) }
            if (same.isEmpty()) return null
            val best = same.maxOf { grade(indexes[it]) }
            return same.singleOrNull { grade(indexes[it]) == best }
        }
    }

    /**
     * 名字里写着的第几代对不对得上：两边都写了、却没有一个相同的，就不是一对。`Alice_v1.pth` 不拿 `Alice_v2.index`；
     * 训练工具总在索引最后加一个第几代，`Alice_v1_v2.index` 两个都写着，配得上。贴着名字写的（`AliceV1`、`RVCv1`）一样算。
     */
    fun sameGeneration(model: String, index: String): Boolean {
        fun written(path: String) = words(base(path)).mapNotNullTo(HashSet()) { generation.matchEntire(it)?.groupValues?.get(1) }
        val (mine, its) = written(model) to written(index)
        return mine.isEmpty() || its.isEmpty() || mine.any { it in its }
    }

    /**
     * 给 [model] 手动挑索引时的先后（下标）：放在一起的最前，别处同名的、或者在同名文件夹里的其次，其余的最后；一样的离得近的在前。
     * [alias] 是这个音色的另一个叫法，比如文件叫 suxi、大家叫它苏茜。
     * 几百个索引全堆在一个文件夹里时，旁边那些写着别人名字的不算「放在一起」，不然自己的那个会被埋掉。
     */
    fun ranked(model: String, indexes: List<String>, alias: String = ""): List<Int> {
        val names = listOf(key(full(model, "")), key(alias)).filter { it.isNotEmpty() }.distinct()
        val like = indexes.map { index -> names.maxOfOrNull { likeness(it, model, index) } ?: 0 }
        val beside = indexes.map { closeness(model, it) == 2 }
        val few = beside.count { it } <= FEW_BESIDE
        val group = indexes.indices.map { if (beside[it] && (few || like[it] > 0 || says(indexes[it]).isEmpty())) 0 else if (like[it] > 0) 1 else 2 }
        val shared = indexes.map { folders(model).zip(folders(it)).takeWhile { (a, b) -> a == b }.size }
        return indexes.indices.sortedWith(
            compareBy<Int> { group[it] }.thenByDescending { like[it] }.thenByDescending { shared[it] }.thenByDescending { grade(indexes[it]) },
        )
    }

    /** 比对用的名字：小写，去掉训练尾巴和分隔符。`Suxi_e200.pth` 和 `suxi` 一样；看不出是谁的为空。 */
    fun stem(path: String): String = key(base(path))

    /** 索引的文件名里写着谁的名字，写法同 [stem]；只有训练工具加的默认名字时为空。 */
    fun says(index: String): String = keyOf(index)

    /** 两个 [stem] 说的可能是同一个：一样，或者一个包着另一个。 */
    fun akin(a: String, b: String): Boolean = overlap(a, b) > 0

    private fun owners(index: String, models: List<String>, keys: List<String>, alike: List<Int>): List<Int> {
        if (models.size == 1) return listOf(0)
        val best = alike.maxOrNull() ?: 0
        if (best > 0) return models.indices.filter { alike[it] == best }
        // 名字看不出来就看位置：从它所在的文件夹往外找，第一个有模型的文件夹里只有一个音色，那就是它的。
        var folder = index
        do {
            folder = folder.substringBeforeLast('/', "")
            val near = models.indices.filter { folder.isEmpty() || models[it].startsWith("$folder/") }
            if (near.isNotEmpty()) return if (near.size == 1 || sameVoice(near.map { models[it] }, near.map { keys[it] })) near else emptyList()
        } while (folder.isNotEmpty())
        return emptyList()
    }

    /** 同一个音色的不同轮次才能共用索引。1.pth、2.pth 这种只有数字的，看不出是不是同一个人。 */
    private fun sameVoice(models: List<String>, keys: List<String>): Boolean =
        keys.distinct().size == 1 && models.none { path -> words(base(path)).all { it.all(Char::isDigit) } }

    /** 索引的文件名或文件夹名和模型有多像。两边共用的上层文件夹说明不了什么，不算。 */
    private fun likeness(voice: String, model: String, index: String): Int {
        if (closeness(model, index) == 2 && base(model).equals(base(index), ignoreCase = true)) return 4 * EXACT
        val above = folders(index)
        val shared = folders(model).zip(above).takeWhile { (a, b) -> a == b }.size
        val byFolder = above.drop(shared).maxOfOrNull { overlap(voice, key(it)) } ?: 0
        return maxOf(2 * overlap(voice, keyOf(index)), byFolder)
    }

    private fun keyOf(index: String): String = key(base(index).replace(indexHead, ""))

    private fun overlap(a: String, b: String): Int = when {
        a.isEmpty() || b.isEmpty() -> 0
        a == b -> EXACT
        minOf(a.length, b.length) >= 2 && (a in b || b in a) -> minOf(a.length, b.length)
        else -> 0
    }

    /** 同一个文件夹 2，一个在另一个的里层 1，其余 0。 */
    private fun closeness(model: String, index: String): Int {
        val a = model.substringBeforeLast('/', "")
        val b = index.substringBeforeLast('/', "")
        return if (a == b) 2 else if (a.isEmpty() || b.isEmpty() || b.startsWith("$a/") || a.startsWith("$b/")) 1 else 0
    }

    private fun grade(index: String): Int {
        val name = base(index).lowercase()
        return if (name.startsWith("added")) 2 else if (name.startsWith("trained")) 0 else 1
    }

    /** 比对用的名字：小写，去掉训练尾巴和分隔符。说明不了是谁的为空。 */
    private fun key(name: String): String =
        if (isVague(name)) "" else words(base(name)).dropLastWhile { training.matches(it) }.joinToString("")

    private fun isVague(name: String): Boolean {
        val words = words(name)
        return words.all { it in vague || training.matches(it) || it.all(Char::isDigit) } || words.dropLastWhile { training.matches(it) }.joinToString("") in unnamed
    }

    private fun words(name: String): List<String> = name.lowercase().split(gaps).filter { it.isNotEmpty() }

    private fun folders(path: String): List<String> = path.split('/').dropLast(1)

    private fun outward(path: String): List<String> = folders(path).asReversed().map { base(it) }
}
