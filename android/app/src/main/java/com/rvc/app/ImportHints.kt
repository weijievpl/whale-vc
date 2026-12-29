/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.Locale

/**
 * 导入成功卡底下的「试试这些搜索词」（纯 JVM，只查安装包里带的词表，不联网）。
 *
 * 只照写着的字来：名字里认得出作品的，给作品；写着什么声线、什么风格的，拼起来给。什么都认不出来就一个也不给。
 */
internal object ImportHints {
    const val MOST = 5

    /** [name] 是音色的名字，[tags] 是写在它上面的标签。 */
    fun words(name: String, tags: List<String>, about: ImportAbout): List<String> {
        val said = listOf(name) + tags + about.said
        val out = ArrayList<String>()
        val work = workOf(name, said)
        val voice = CommunityWords.voiceIn((listOf(name) + tags).joinToString("\n")) ?: CommunityWords.voiceIn(about.said.joinToString("\n"))
        val styles = CommunityWords.stylesIn(said.joinToString("\n"))
        work?.let { out += it }
        if (voice != null) styles.take(2).forEach { out += "$voice $it" }
        // 说不出是什么声线的，风格单独给；拼过的不再单给。
        styles.getOrNull(if (voice != null) 2 else 0)?.let { out += it }
        work?.let { out += "$it ${CommunityTopic.SINGING.word}" }
        val skip = (listOf(name) + about.skip).mapTo(HashSet(), ::key)
        return out.distinctBy(::key).filter { key(it).isNotEmpty() && key(it) !in skip }.take(MOST)
    }

    /** 说得准是哪一部才给：名字自己认得出来的先算；写着好几部又认不出是谁的，不猜。 */
    private fun workOf(name: String, said: List<String>): String? {
        val near = CharacterNames.works(name)
        val around = said.drop(1).flatMapTo(LinkedHashSet(), CharacterNames::works)
        val known = CharacterNames.find(name, CharacterNames.scope(near, around))?.work ?: near.singleOrNull() ?: around.singleOrNull()
        return known?.let(CharacterNames::asWords)
    }

    private fun key(text: String): String = text.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
}
