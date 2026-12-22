/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.soundboard

import android.content.Context
import android.net.Uri
import com.rvc.app.AppPrefs
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

/**
 * 四个私有音效槽，总量 32 MiB（PR-D2a 起落盘持久化）。
 *
 * 进程内单例，绑定 AudioMixBus 的混音器：设置页与灵动岛看到的是同一份真实槽位状态。
 * 解码、写盘、恢复都在调用方的 IO 线程上完成，从不进入播放线程。
 */
class SoundboardLibrary private constructor(
    private val context: Context,
    val mixer: SoundboardMixer,
    private val store: SoundboardStore,
) {
    @Volatile private var restored = false
    private val prefs = AppPrefs.main(context)
    private val _duckMask = MutableStateFlow(prefs.getInt(KEY_DUCK_MASK, 0))
    /** 哪几格播放时压低人声（按位）；点声垫就照这一格自己的方式放，重启后仍记得。 */
    val duckMask: StateFlow<Int> = _duckMask.asStateFlow()

    fun setMode(slot: Int, mode: SoundboardMode) {
        val next = _duckMask.updateAndGet { SoundPadPolicy.withMode(it, slot, mode) }
        prefs.edit().putInt(KEY_DUCK_MASK, next).apply()
    }

    /** 进程启动后从磁盘恢复已保存的槽位到混音器（幂等）。 */
    @Synchronized
    fun restore() {
        if (restored) return
        restored = true
        val infos = store.list()
        infos.forEach { info -> if (info != null) store.load(info.slot)?.let { mixer.install(info.slot, it) } }
        publish(store.list())
    }

    fun restoreAsync() {
        Thread({ runCatching { restore() } }, "whale-soundboard-restore").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun import(slot: Int, uri: Uri, displayName: String? = null): Long {
        require(slot in 0 until SoundboardDecoder.MAX_SLOTS)
        val clip = SoundboardDecoder.decode(context, uri)
        val info = store.save(slot, displayName ?: "音效 ${slot + 1}", clip.pcm48kMono, clip.durationSeconds)
        mixer.install(slot, clip.pcm48kMono)
        publish(store.list())
        return info.bytes
    }

    @Synchronized
    fun remove(slot: Int) {
        mixer.stop(slot)
        store.remove(slot)
        setMode(slot, SoundboardMode.OVERLAY)
        publish(store.list())
    }

    fun loadedSlots(): Int = slots.value.count { it != null }
    fun durationSeconds(slot: Int): Float = slots.value.getOrNull(slot)?.durationSeconds ?: 0f
    fun isLoaded(slot: Int): Boolean = slots.value.getOrNull(slot) != null

    /** 只播放已装载的槽；空槽不会产生任何“看似可点”的效果。 */
    fun play(slot: Int, mode: SoundboardMode = SoundboardMode.OVERLAY, loop: Boolean = false): Boolean {
        if (!isLoaded(slot)) return false
        mixer.play(slot, mode, loop)
        return true
    }

    /** 已装载槽位的样本（只读），空槽返回 null。 */
    fun clip(slot: Int): FloatArray? = if (isLoaded(slot)) mixer.clip(slot) else null

    fun stopAll() { mixer.stopAll() }

    companion object {
        private const val KEY_DUCK_MASK = "soundboard_duck_mask"
        private val _slots = MutableStateFlow<List<SoundboardStore.SlotInfo?>>(List(SoundboardDecoder.MAX_SLOTS) { null })
        /** 真实槽位状态（null = 空槽），灵动岛与设置页共同订阅。 */
        val slots: StateFlow<List<SoundboardStore.SlotInfo?>> = _slots.asStateFlow()
        private fun publish(list: List<SoundboardStore.SlotInfo?>) { _slots.value = list }

        @Volatile private var instance: SoundboardLibrary? = null

        /** 应用启动时调用：连同混音总线的初始化一起放到后台线程，主线程零开销。 */
        fun restoreInBackground(context: Context) {
            val app = context.applicationContext
            Thread({ runCatching { get(app).restore() } }, "whale-soundboard-restore").apply { isDaemon = true; start() }
        }

        fun get(context: Context, mixer: SoundboardMixer = com.rvc.app.AudioMixBus.soundboard): SoundboardLibrary =
            instance ?: synchronized(this) {
                instance ?: SoundboardLibrary(
                    context.applicationContext,
                    mixer,
                    SoundboardStore(File(context.applicationContext.filesDir, "soundboard")),
                ).also { instance = it }
            }
    }
}
