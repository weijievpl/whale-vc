/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app


/**
 * 「试机音色」抽屉里从上到下有哪几行，每行叫什么（纯 JVM）。
 *
 * 列表里不能有两行同名，不然一打开就崩。音色的编号是别人起的，自己加的源里完全可能有一个就叫 more，
 * 所以音色和界面自己的行各带各的前缀，永远撞不上。
 */
internal sealed interface StarterRow {
    val key: String

    data class Voice(val entry: UniversalVoiceCatalog.UniversalVoiceEntry) : StarterRow {
        override val key: String get() = "voice:${entry.id}"
    }

    enum class Fixed : StarterRow {
        /** 刚才说了什么。 */
        SAID,
        SEARCH,

        /** 搜不到。 */
        NONE,
        CANCEL,

        /** 自己加的音色源：免责声明和这次出的问题。 */
        CUSTOM,
        MORE,
        SOURCE,
        ;

        override val key: String get() = "ui:${name.lowercase()}"
    }

    companion object {
        /** [voices] 是还没筛过的全部音色；搜索框在不在看它，不看筛完剩几个，不然搜着搜着输入框就没了。 */
        fun of(
            voices: List<UniversalVoiceCatalog.UniversalVoiceEntry>,
            query: String,
            said: Boolean,
            cancellable: Boolean,
            custom: Boolean,
        ): List<StarterRow> {
            val shown = ModelLibraryFilter.apply(
                voices.distinctBy { it.id }, LibraryFilter.ALL, query, name = { it.name }, tags = { it.tags.toSet() }, lastUsedAtMs = { null },
            )
            return buildList {
                if (said) add(Fixed.SAID)
                if (voices.size > StarterVoices.SEARCH_FROM) add(Fixed.SEARCH)
                shown.mapTo(this, ::Voice)
                if (shown.isEmpty()) add(Fixed.NONE)
                if (cancellable) add(Fixed.CANCEL)
                if (custom) add(Fixed.CUSTOM)
                add(Fixed.MORE)
                add(Fixed.SOURCE)
            }
        }
    }
}
