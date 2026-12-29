/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * T-196：音调滑条旁边的两颗快捷胶囊（纯 JVM）。不懂半音的人只要知道自己是男生还是女生，点一下就对。
 * 同性别不用动，跨性别差一个八度。只在点的时候写一次，和自己拖滑杆是同一条路、按音色各存各的。
 */
internal object QuickPitch {
    const val OCTAVE = 12

    /** 说话的人自己是什么嗓子。 */
    enum class Speaker(val label: String) { MAN("男生原声"), WOMAN("女生原声") }

    /** 音色是什么嗓子。认不出来的按女声算：社区里绝大多数是女声。 */
    enum class Voice { FEMALE, MALE, UNSURE }

    /**
     * 先看用户和目录打的标签，再看名字里写没写，最后看参考音有多高。[refHz] 是参考音的音高，没有就是 null。
     * 写着「全音域」、或者男声女声都写了的，不猜。
     */
    fun voice(tags: Set<String>, name: String, refHz: Float?): Voice {
        val known = RoleTags.normalizeAll(tags)
        if (RoleTags.FULL_RANGE in known) return Voice.UNSURE
        return either(known) ?: either(CommunityWords.labels(name)) ?: when {
            refHz == null -> Voice.UNSURE
            refHz >= FEMALE_FROM_HZ -> Voice.FEMALE
            refHz <= MALE_UP_TO_HZ -> Voice.MALE
            else -> Voice.UNSURE
        }
    }

    private fun either(words: Collection<String>): Voice? {
        val female = RoleTags.FEMALE in words
        val male = RoleTags.MALE in words
        return when {
            female && male -> Voice.UNSURE
            female -> Voice.FEMALE
            male -> Voice.MALE
            else -> null
        }
    }

    /** 这个人用这个音色，音调该调到几。 */
    fun shift(speaker: Speaker, voice: Voice): Int = when {
        voice == Voice.MALE -> if (speaker == Speaker.MAN) 0 else -OCTAVE
        speaker == Speaker.MAN -> OCTAVE
        else -> 0
    }

    fun text(speaker: Speaker, voice: Voice): String = "${speaker.label}（${BusHomeCopy.signed(shift(speaker, voice))}）"

    /** 女声、音调还是 0、又从来没亲手定过：多半是男生没调。只提醒一句，不替他改。 */
    fun hint(voice: Voice, key: Int, picked: Boolean): String? =
        if (voice == Voice.FEMALE && key == 0 && !picked) "男生用这个女声要升 $OCTAVE 个半音，点一下「${Speaker.MAN.label}」就好" else null

    private const val FEMALE_FROM_HZ = 165f
    private const val MALE_UP_TO_HZ = 145f
}
