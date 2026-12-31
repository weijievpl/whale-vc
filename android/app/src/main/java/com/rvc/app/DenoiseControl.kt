/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.GtcrnAssets
import com.rvc.app.nativeengine.NativeModelStore
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 降噪那张卡的唯一管家（T-130）：档位、尾音收口、人声检测和环境音都从这里存下、生效；也看 AI 模型在不在、下载它。
 * 机架卡片和「一键下载必备资源」用同一份，不会同时下两遍；换页、切段都不打断下载。
 */
class DenoiseControl internal constructor(
    private val scope: CoroutineScope,
    private val work: Work,
    private val background: CoroutineContext = Dispatchers.IO,
) {
    internal interface Work {
        fun level(): DenoiseLevel
        fun saveLevel(level: DenoiseLevel)
        fun tailGate(): Boolean
        fun saveTailGate(on: Boolean)
        fun speechOnly(): Boolean
        fun saveSpeechOnly(on: Boolean)
        fun ambient(): Float
        fun saveAmbient(share: Float)
        /** 开着人声检测就把它的模型装好。 */
        fun armSpeechDetector()
        fun modelReady(): Boolean
        fun download(onProgress: (Long, Long?) -> Unit): Boolean
        /** 让存下来的档位生效。[retry] = 用户自己点的，AI 档这次就算之前没跑起来也再试一遍。 */
        fun activate(retry: Boolean)
    }

    constructor(scope: CoroutineScope, core: RvcCore) : this(scope, CoreWork(core))

    private val _state = MutableStateFlow(
        DenoiseState(work.level(), work.tailGate(), speechOnly = work.speechOnly(), ambient = work.ambient()),
    )
    val state: StateFlow<DenoiseState> = _state.asStateFlow()

    /** 下载和换档各排各的队：不会同时下两遍，下载途中换档也不用等它下完。 */
    private val fetching = Mutex()
    private val switching = Mutex()

    init {
        scope.launch { fetching.withLock { checkModel() } }
        if (_state.value.speechOnly) arm()
    }

    fun choose(level: DenoiseLevel) {
        work.saveLevel(level)
        _state.update { it.copy(level = level) }
        scope.launch { activate(retry = true) }
    }

    fun setTailGate(on: Boolean) {
        work.saveTailGate(on)
        _state.update { it.copy(tailGate = on) }
    }

    /** 人声检测：只在说话时开麦。 */
    fun setSpeechOnly(on: Boolean) {
        work.saveSpeechOnly(on)
        _state.update { it.copy(speechOnly = on) }
        if (on) arm()
    }

    /** 被降噪去掉的那部分留回来多少。 */
    fun setAmbient(share: Float) {
        work.saveAmbient(share)
        _state.update { it.copy(ambient = work.ambient()) }
    }

    private fun arm() {
        scope.launch { withContext(background) { work.armSpeechDetector() } }
    }

    fun download(onFailed: () -> Unit) {
        scope.launch { if (!fetch()) onFailed() }
    }

    /** 模型不在就下载，下好马上按存下的档位生效。返回模型最后在不在。 */
    suspend fun fetch(): Boolean = fetching.withLock {
        if (checkModel()) return@withLock true
        _state.update { it.copy(percent = 0) }
        val saved = withContext(background) {
            work.download { done, total ->
                if (total != null && total > 0) _state.update { it.copy(percent = (done * 100 / total).toInt().coerceIn(0, 100)) }
            }
        }
        _state.update { it.copy(model = if (saved) DenoiseModel.READY else DenoiseModel.MISSING, percent = null) }
        if (saved) activate(retry = true)
        saved
    }

    /** 别处动过降噪（开发者的深度降噪实验关掉之后），按存下的档位重新生效。 */
    fun reapply() {
        scope.launch { activate(retry = false) }
    }

    /** 真正动手时才去读存下的是哪一档：连着点几下，最后生效的一定是最后点的那一档。 */
    private suspend fun activate(retry: Boolean) = switching.withLock { withContext(background) { work.activate(retry) } }

    private suspend fun checkModel(): Boolean {
        val ready = withContext(background) { work.modelReady() }
        _state.update { it.copy(model = if (ready) DenoiseModel.READY else DenoiseModel.MISSING) }
        return ready
    }

    private class CoreWork(private val core: RvcCore) : Work {
        override fun level() = core.denoiseLevel()
        override fun saveLevel(level: DenoiseLevel) = core.prefs.edit().putString(DenoiseLevel.KEY, level.pref).apply()
        override fun tailGate() = core.tailGateEnabled()
        override fun saveTailGate(on: Boolean) {
            core.prefs.edit().putBoolean(com.rvc.app.audio.TailGate.KEY, on).apply()
            AudioMixBus.tailGate.enabled = on
        }
        override fun speechOnly() = core.micHabits.speechOnly()
        override fun saveSpeechOnly(on: Boolean) = MicHabits.live.setSpeechOnly(core.micHabits, on)
        override fun ambient() = core.micHabits.ambient()
        override fun saveAmbient(share: Float) = MicHabits.live.setAmbient(core.micHabits, share)
        override fun armSpeechDetector() = core.armSpeechDetector()
        override fun modelReady() = NativeModelStore().resolveGtcrn(core.filesDir) != null
        override fun download(onProgress: (Long, Long?) -> Unit) = GtcrnAssets.download(core.filesDir, onProgress) != null
        override fun activate(retry: Boolean) {
            core.prepareDenoise(retry)
        }
    }
}
