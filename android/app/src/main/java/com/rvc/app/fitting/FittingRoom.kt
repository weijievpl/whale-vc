/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.fitting

import com.rvc.app.PlainWords
import com.rvc.app.audio.WaveformRing
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 一段可能还没写完的成品：算好多少，播多少。 */
internal class Clip(val samples: FloatArray, ready: Int = 0) {
    @Volatile var ready: Int = ready
}

/**
 * 试衣间要真机帮忙的事。[enter] 很快，在界面线程上调用；其余都会卡住调用的线程，在后台调用。
 * [record] 的 done、其余的 cancelled 一变真，就尽快收尾返回。
 */
internal interface FittingStage {
    /** 占住麦克风和喇叭。已经占着也算成功，返回 null；占不到就返回原因。 */
    fun enter(): String?

    /** 引擎和麦克风全部放掉。 */
    fun leave()

    /** 趁录音先把引擎开好。 */
    fun warm(voice: String)

    /** 录到 [done] 变真或者录满为止，返回录到的部分。 */
    fun record(onLevel: (Float) -> Unit, done: () -> Boolean): FloatArray

    /** 降噪、收口、过前级机架，再掐头去尾。 */
    fun tidy(raw: FloatArray): Take

    /** 听出这段话多高，听不出来返回 null。 */
    fun pitchOf(take: Take): Float?

    /** 把 [take] 变成 [look]，写进 [into]；每写好一截用 [onReady] 报一共写到哪儿。 */
    fun dress(take: Take, look: Look, into: FloatArray, cancelled: () -> Boolean, onReady: (Int) -> Unit)

    fun play(clip: Clip, cancelled: () -> Boolean, onPosition: (Float) -> Unit)
}

/** 音色架：每个音色从哪一套起步，移多少半音正好对上它的参考音高。 */
internal interface FittingShelf {
    fun startingLook(voice: String, sampleHz: Float?): Look

    /** 这个音色没有参考音高、或者不知道你的音高时返回 null。 */
    fun matchingPitch(voice: String, sampleHz: Float?): Int?
}

internal enum class FittingStep { EMPTY, RECORDING, TIDYING, READY }

internal enum class FittingSound { ORIGINAL, DRESSED }

/** 录好的样本给界面看的样子。 */
internal class SampleCard(val seconds: Float, val bars: FloatArray)

internal data class FittingState(
    val step: FittingStep = FittingStep.EMPTY,
    val sample: SampleCard? = null,
    /** 正穿着哪一套。 */
    val look: Look? = null,
    /** 移多少半音正好对上这个音色的参考音高；算不出来为 null。 */
    val matchingPitch: Int? = null,
    /** 正在出声的是哪一个；没出声为 null。 */
    val sound: FittingSound? = null,
    /** 这一套算到百分之几；不在算为 null。 */
    val percent: Int? = null,
    /** 出了什么问题，下一次动作时自己消失。 */
    val message: String? = null,
)

/**
 * T-135「听自己的变声」：录一段原声，换音色、调参数都拿这一段来听，不用反复开口。
 *
 * 同一时刻只做一件事，新的一来旧的立刻收尾；算好的成品留着，来回对比一点就响。
 * 样本和成品只在内存里，关门就没了。所有方法都在界面线程上调用。
 */
internal class FittingRoom(
    private val scope: CoroutineScope,
    private val stage: FittingStage,
    private val shelf: FittingShelf,
    private val background: CoroutineContext = Dispatchers.IO,
    private val idleMs: Long = IDLE_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val _state = MutableStateFlow(FittingState())
    val state: StateFlow<FittingState> = _state.asStateFlow()

    /** 录音时的响度。录音线程写，只在绘制时读。 */
    val levels = WaveformRing()

    /** 播到哪儿了（0 到 1）。只在绘制时读，播放期间界面不用跟着重组。 */
    @Volatile var position = 0f
        private set

    private var job: Job? = null
    /** 引擎、麦克风和喇叭一次只给一件事用；连点几下，被顶掉的只是不排队了，前一件照样收完尾才轮到下一件。 */
    private val turn = Mutex()
    private var take: Take? = null
    private var sampleHz: Float? = null
    private val wardrobe = Wardrobe()
    private val tried = HashMap<String, Look>()
    @Volatile private var saidEnough = false
    private var away = false

    /** 开始录，旧样本作废。录完马上用 [voice] 变给你听，引擎趁录音先开好；[voice] 为空就只把录音留下，等齐了再 [tryOn]。 */
    fun record(voice: String?) {
        saidEnough = false
        turnTo {
            if (!enter()) return@turnTo
            forget()
            _state.value = FittingState(FittingStep.RECORDING)
            try {
                coroutineScope {
                    if (voice != null) launch(background) { runCatching { stage.warm(voice) } }
                    val raw = withContext(background) {
                        stage.record({ levels.push(it, System.nanoTime()) }) { saidEnough || !isActive }
                    }
                    _state.update { it.copy(step = FittingStep.TIDYING) }
                    keep(withContext(background) { stage.tidy(raw) })
                }
            } finally {
                if (take == null) _state.update { it.copy(step = FittingStep.EMPTY) }
            }
            val look = lookOf(voice ?: return@turnTo)
            putOn(look)
            show(look)
        }
    }

    /** 说够了，不等录满。 */
    fun finishRecording() {
        saidEnough = true
    }

    /** 重录：样本不要了，音色留着，等人再按下录音。 */
    fun forgetTake() {
        hush()
        forget()
        _state.update { FittingState(look = it.look) }
    }

    fun playOriginal() {
        val sample = take ?: return
        turnTo { if (enter()) listen(Clip(sample.raw, sample.raw.size), FittingSound.ORIGINAL) }
    }

    /** 换成 [look] 听听。 */
    fun tryOn(look: Look) {
        if (take == null) return
        putOn(look)
        turnTo { show(look) }
    }

    /** 这个音色上次在这儿调成什么样；没调过就是它的起步那一套。 */
    fun lookOf(voice: String): Look = tried[voice] ?: shelf.startingLook(voice, sampleHz)

    /** 停下正在算和正在播的；样本和算完的成品都还在。 */
    fun hush() = turnTo {}

    /** 切到后台：停下并马上放掉引擎和麦克风，样本还在。这之后才到的操作（松手晚了一步）只记下，不出声。 */
    fun goAway() {
        away = true
        rest()
    }

    /** 又回到前台。 */
    fun comeBack() {
        away = false
    }

    /** 关门：什么都不留。 */
    fun close() {
        rest()
        forget()
        tried.clear()
        _state.value = FittingState()
    }

    /** 别处要用麦克风了：放干净才返回。没用过试衣间时什么也不做。 */
    suspend fun vacate() {
        if (job == null) return
        rest()
        job?.join()
    }

    private fun rest() = turnTo(idle = 0L) {}

    private fun turnTo(idle: Long = idleMs, work: suspend () -> Unit) {
        job?.cancel()
        job = scope.launch {
            turn.withLock {
                _state.update { it.copy(message = null) }
                try {
                    work()
                } catch (stopped: CancellationException) {
                    throw stopped
                } catch (failed: Throwable) {
                    _state.update { it.copy(message = (failed as? FittingError)?.message ?: PlainWords.why(failed)) }
                }
                // 接着换下一套时引擎还热着；放着不管就把内存和麦克风让出来。
                delay(idle)
                withContext(background) { stage.leave() }
            }
        }
    }

    private fun enter(): Boolean {
        if (away) return false
        val refused = stage.enter() ?: return true
        _state.update { it.copy(message = refused) }
        return false
    }

    private suspend fun keep(sample: Take) {
        val hz = withContext(background) { stage.pitchOf(sample) }
        val bars = FittingPolicy.bars(sample.raw, BARS)
        take = sample
        sampleHz = hz
        _state.update { it.copy(step = FittingStep.READY, sample = SampleCard(sample.seconds, bars)) }
    }

    /** 界面马上换成这一套，不等上一套收尾。 */
    private fun putOn(look: Look) {
        tried[look.voice] = look
        _state.update { it.copy(look = look, matchingPitch = shelf.matchingPitch(look.voice, sampleHz)) }
    }

    private suspend fun show(look: Look) {
        val sample = take ?: return
        if (!enter()) return
        wardrobe[look]?.let { return listen(Clip(it, it.size), FittingSound.DRESSED) }
        val clip = Clip(FloatArray(sample.clean.size))
        val lead = HeadStart(clip.samples.size)
        val mayPlay = CompletableDeferred<Unit>()
        coroutineScope {
            launch {
                mayPlay.await()
                listen(clip, FittingSound.DRESSED)
            }
            _state.update { it.copy(percent = 0) }
            try {
                withContext(background) {
                    stage.dress(sample, look, clip.samples, { !isActive }) { ready ->
                        clip.ready = ready
                        _state.update { it.copy(percent = (ready * 100L / clip.samples.size).toInt()) }
                        if (lead.enough(ready, clock())) mayPlay.complete(Unit)
                    }
                }
                wardrobe[look] = clip.samples
            } finally {
                _state.update { it.copy(percent = null) }
            }
        }
    }

    private suspend fun listen(clip: Clip, sound: FittingSound) {
        position = 0f
        _state.update { it.copy(sound = sound) }
        try {
            withContext(background) { stage.play(clip, { !isActive }) { position = it } }
        } finally {
            _state.update { it.copy(sound = null) }
        }
    }

    private fun forget() {
        take = null
        sampleHz = null
        wardrobe.clear()
        levels.clear()
    }

    companion object {
        const val BARS = 56
        const val IDLE_MS = 60_000L
    }
}
