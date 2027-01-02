/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File

/**
 * 把录好的一整段 48 kHz 声音过一遍实时变声的降噪：长度不变，出来的和进去的对在同一时刻。
 * 每次自己建一份，用完就关，不碰混音总线上正在用的那一份；较慢，只在后台线程上调用。怎么对齐、坏了怎么办见 [StreamDenoiser]。
 */
internal object TakeDenoiser {
    /** AI 档没有模型或跑不起来时退回轻度，和实时变声一样；轻度也不行就原样返回。 */
    fun clean(level: DenoiseLevel, aiModel: File?, take: FloatArray): FloatArray = clean(level, take) { LateDenoiser.open(it, aiModel) }

    internal fun clean(level: DenoiseLevel, take: FloatArray, open: (DenoiseLevel) -> LateDenoiser?): FloatArray {
        if (level == DenoiseLevel.OFF) return take
        val made = FloatArray(take.size)
        var at = 0
        val used = StreamDenoiser(level, open) { pcm, n ->
            pcm.copyInto(made, at, 0, n)
            at += n
        }.use {
            it.push(take, take.size)
            it.finish()
            it.used
        }
        return if (used == DenoiseLevel.OFF) take else made
    }
}
