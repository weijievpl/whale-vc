/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File

/**
 * 「人声检测」（只在说话时开麦）和「环境音」留多少（T-224，纯 JVM）：存一份、总线上用一份，两边永远说的是同一件事。
 * 以前只在内存里，应用一被清掉就悄悄回到关。没存过就是关和 0，和以前刚打开应用时一样。
 *
 * 存和放回去排同一个队：正在开始变声时拨开关，最后生效的一定是最后拨的那一下。
 */
internal class MicHabits(private val bus: Bus) {
    interface Shelf {
        fun speechOnly(): Boolean
        fun ambient(): Float
        fun saveSpeechOnly(on: Boolean)
        fun saveAmbient(share: Float)
    }

    /** 总线这一头：两个只写一个值，装模型要读文件、建会话。 */
    interface Bus {
        fun speechOnly(on: Boolean)
        fun ambient(share: Float)
        fun loadDetector(model: File)
    }

    private val loading = Any()
    private var loaded: String? = null

    @Synchronized
    fun setSpeechOnly(shelf: Shelf, on: Boolean) {
        shelf.saveSpeechOnly(on)
        bus.speechOnly(on)
    }

    @Synchronized
    fun setAmbient(shelf: Shelf, share: Float) {
        val fits = within(share)
        shelf.saveAmbient(fits)
        bus.ambient(fits)
    }

    /** 把存着的放回总线。每次开始变声都叫一遍，不管应用是怎么被拉起来的。 */
    @Synchronized
    fun restore(shelf: Shelf) {
        bus.speechOnly(shelf.speechOnly())
        bus.ambient(within(shelf.ambient()))
    }

    /**
     * 开着人声检测才装它的模型，同一个文件只装一次；没有模型时总线自己按音量判断。不在界面线程上叫。
     * 装不上返回原因，下次还会再试。
     */
    fun arm(shelf: Shelf, find: () -> File?): Throwable? {
        synchronized(loading) {
            if (!shelf.speechOnly()) return null
            val model = find() ?: return null
            val mark = "${model.path} ${model.length()} ${model.lastModified()}"
            if (mark == loaded) return null
            return runCatching { bus.loadDetector(model) }.onSuccess { loaded = mark }.exceptionOrNull()
        }
    }

    companion object {
        const val KEY_SPEECH_ONLY = "mic_speech_only"
        const val KEY_AMBIENT = "mic_ambient_share"

        /** 滑杆的头。 */
        const val AMBIENT_MOST = 0.25f

        /** 存坏了的数当作没留。 */
        fun within(share: Float): Float = if (share.isFinite()) share.coerceIn(0f, AMBIENT_MOST) else 0f

        /** 整个应用就这一份：总线也只有一条。 */
        val live = MicHabits(object : Bus {
            override fun speechOnly(on: Boolean) {
                // 重新打开时从头听起，不接着上次听到一半的判断。
                if (on && !AudioMixBus.vad.enabled) AudioMixBus.vad.requestReset()
                AudioMixBus.vad.enabled = on
            }

            override fun ambient(share: Float) { AudioMixBus.ambient.percent = share }

            override fun loadDetector(model: File) = AudioMixBus.loadVadModel(model)
        })
    }
}
