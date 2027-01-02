/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 音色是从哪装来的。 */
internal enum class ImportFrom { LOCAL, COMMUNITY, BUILTIN, BLEND }

/** 一次导入装成了什么样（纯 JVM）：一个个数，不看那句给人看的总结。 */
internal data class ImportTally(
    /** 真正新装上的，先后和装的时候一样。 */
    val made: List<Made> = emptyList(),
    /** 本来就有，这次只补了一个文件的。 */
    val patched: Int = 0,
    /** 本来就有，一点没动的。 */
    val kept: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val cancelled: Int = 0,
    /** 没装上的是哪几个、为什么。 */
    val misses: List<Miss> = emptyList(),
) {
    /** [note] 是装好了、但要提醒的话，比如索引没用上；[file] 是从哪个文件装的。 */
    data class Made(val id: String, val note: String? = null, val file: String? = null)
    data class Miss(val name: String, val why: String)

    val unfinished: Int get() = failed + cancelled

    operator fun plus(more: ImportTally) = ImportTally(
        made + more.made, patched + more.patched, kept + more.kept, skipped + more.skipped, failed + more.failed, cancelled + more.cancelled, misses + more.misses,
    )
}

/** 「试试这些搜索词」照着什么来：[said] 是写着这个音色是谁、什么声音的字，[skip] 是不用再推荐的（刚搜过的、作者的名字）。 */
internal data class ImportAbout(val said: List<String> = emptyList(), val skip: List<String> = emptyList()) {
    companion object {
        fun of(card: ModelScopeCatalog.ModelCard, asked: String?) =
            ImportAbout(listOfNotNull(card.name, card.displayName) + card.tags, listOfNotNull(asked, card.author, card.namespace))
    }
}

/** 从社区哪个仓库下的：[hub] 是哪一家，[id] 是「作者/仓库」。 */
internal data class ImportRepo(val hub: String, val id: String) {
    companion object {
        fun of(card: ModelScopeCatalog.ModelCard) = ImportRepo(card.source.label, card.repoId)
    }
}

/** 一次导入到头了。同一次的 [op] 一样，报几遍都只算一遍。[said] 是不出卡片时说的那句话。 */
internal data class ImportDone(
    val op: String, val from: ImportFrom, val tally: ImportTally, val said: String, val about: ImportAbout = ImportAbout(), val repo: ImportRepo? = null,
)

/** 「导入成功」那张卡上的东西。 */
internal data class ImportCard(val done: ImportDone, private val roles: List<RoleInfo>) {
    data class Voice(val role: RoleInfo, val note: String?, val file: String? = null)

    val op: String get() = done.op

    /** 列表里找得到的那几个。 */
    val voices: List<Voice> = done.tally.made.mapNotNull { made -> roles.firstOrNull { it.modelId == made.id }?.let { Voice(it, made.note, made.file) } }

    /** 文件都写好了，列表里却还没有：再读一遍列表就行，不用重新导入。 */
    val pending: Int get() = done.tally.made.size - voices.size

    val title: String
        get() {
            val made = done.tally.made.size
            return if (done.tally.unfinished > 0) "已导入 $made 个，${done.tally.unfinished} 个未完成" else if (made > 1) "已导入 $made 个" else if (done.from == ImportFrom.BLEND) "新音色调好了" else "导入成功"
        }

    /** 除了新装的，别的各有几个；都没有为 null。 */
    val others: String?
        get() = with(done.tally) {
            listOf("已经有的 $kept 个" to kept, "补好 $patched 个" to patched, "跳过 $skipped 个" to skipped, "失败 $failed 个" to failed, "取消 $cancelled 个" to cancelled)
                .filter { it.second > 0 }.joinToString(" · ") { it.first }.ifEmpty { null }
        }

    companion object {
        const val PENDING = "已写入，列表待刷新"

        /** 主信息那一行：都是文件里真写着的。旧格式的没有记录，就什么都不写。 */
        fun facts(role: RoleInfo): String? = role.passport?.facts()?.joinToString(" · ")

        /** 要留意的，一句一条。导入时说过的，不拿体检结果再说一遍。 */
        fun warnings(voice: Voice): List<String> {
            val passport = voice.role.passport
            val told = voice.note?.let { note -> passport?.indexNote?.let { it in note } } == true
            return listOfNotNull(voice.note) + passport?.problems(index = !told).orEmpty()
        }
    }
}

/**
 * 导入完给人看的那张卡（纯 JVM）：每次导入最多出一张，关掉就不再弹；一张还开着又装好了别的，排在后面。
 * 没有新装上的（取消了、全没装上、只有公共文件、只给已有的补了文件）不出卡，只轻轻说一句。
 */
internal class ImportDesk {
    private val _card = MutableStateFlow<ImportCard?>(null)
    val card: StateFlow<ImportCard?> = _card.asStateFlow()

    private val ops = AtomicLong()
    private val seen = HashSet<String>()
    private val waiting = ArrayDeque<ImportCard>()

    /** 一次导入开始时拿一个号。 */
    fun begin(): String = "导入${ops.incrementAndGet()}"

    /** 到头了。[roles] 要是刚刚重读过的。返回该轻轻说的那句话；出了卡片，或者这一次早就报过了，为 null。 */
    fun finish(done: ImportDone, roles: List<RoleInfo>): String? {
        if (!seen.add(done.op)) return null
        if (done.tally.made.isEmpty()) return done.said
        val next = ImportCard(done, roles)
        if (_card.value == null) _card.value = next else waiting += next
        return null
    }

    /** 列表重读过了：名字改了的、刚才没找到的，都照新的来。 */
    fun renewed(roles: List<RoleInfo>) {
        _card.value = _card.value?.copy(roles = roles)
        for (i in waiting.indices) waiting[i] = waiting[i].copy(roles = roles)
    }

    /** 关掉哪一张。关第二下的时候已经是下一张了，不会连它一起关掉。 */
    fun close(op: String) {
        if (_card.value?.op == op) _card.value = waiting.removeFirstOrNull()
    }

    companion object {
        /**
         * 重读列表以后，正在用的是哪一个。[adopt] 为 false 是刚导入完：原来没选、或者选的那个不见了，也不替人换成别的。
         */
        fun current(saved: String?, ids: List<String>, adopt: Boolean): String? = saved?.takeIf { it in ids } ?: if (adopt) ids.firstOrNull() else null
    }
}
