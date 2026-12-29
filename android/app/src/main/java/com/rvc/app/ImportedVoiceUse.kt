/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.NativeHotSwapState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 导入成功卡上的「使用此音色」（纯 JVM）。
 *
 * 没在变声：只是选中，不打开试听，也不开变声。正在变声：先问一句，点了头只换一次，
 * 正在跑的变声真的换成了这一个才算数；换不成就把原来选的和它的参数都放回去。
 */
internal class ImportedVoiceUse(private val scope: CoroutineScope, private val phone: Phone, private val waitMs: Long = 3_000L) {
    /** 要用到的那几样，都在界面线程上调。 */
    interface Phone {
        /** 正在变声，或者正要开。 */
        val live: Boolean

        /** 现在选着的。 */
        val current: String?

        /** 选中它，换上它自己的参数。不能用的返回原因，什么都不动。 */
        fun choose(id: String): String?

        /** 请正在跑的变声换成选着的这一个；没接这个请求为 null。换不成的话那边会自己停下来，再调 [failed]。 */
        fun swap(id: String, failed: (String) -> Unit): Swap?

        /** 选回 [id]，参数也是它的。 */
        fun putBack(id: String?)

        /** 变声的那一整套都停下。 */
        fun stop()

        /** 真用上了。 */
        fun used(id: String)

        /** 卡片已经关了，没换成这件事换个地方说。 */
        fun say(text: String)
    }

    /** 接下的一次换音色：[target] 是那边怎么叫它，[states] 是那边走到哪了。 */
    class Swap(val target: String, val states: StateFlow<NativeHotSwapState>)

    /** [asking] 是等人点头的那个，[switching] 是正在换过去的那个，[said] 是没成时要说的话。 */
    data class Step(val asking: String? = null, val switching: String? = null, val said: String? = null)

    private sealed interface End {
        data object Applied : End
        data object Dropped : End
        data class Failed(val why: String) : End
    }

    /** 还没换完，卡片就关了。 */
    private var away = false

    private val _step = MutableStateFlow(Step())
    val step: StateFlow<Step> = _step.asStateFlow()

    fun use(id: String) {
        val now = _step.value
        if (now.asking != null || now.switching != null || phone.current == id) return
        if (phone.live) _step.value = Step(asking = id) else pick(id)
    }

    fun cancel() {
        if (_step.value.asking != null) _step.value = Step()
    }

    /** 换了一张卡、关了卡：上次没成的话不留到下一张。还在换的接着换，没换成也要让人知道。 */
    fun forget() {
        if (_step.value.switching == null) _step.value = Step() else away = true
    }

    fun confirm() {
        val id = _step.value.asking ?: return
        // 问的这会儿变声已经停了：那就只是选中。
        if (!phone.live) return pick(id)
        val before = phone.current
        phone.choose(id)?.let { why ->
            _step.value = Step(said = why)
            return
        }
        away = false
        _step.value = Step(switching = id)
        scope.launch {
            val failed = CompletableDeferred<String>()
            val swap = phone.swap(id) { failed.complete(it) }
            val end = swap?.let { settle(id, it, failed) }
            val said = when (end) {
                End.Applied -> null.also { phone.used(id) }
                // 又换成别的了，或者人自己停了变声：以后来的为准，这里不再动。
                End.Dropped -> null
                null -> "现在换不过去，还是原来的音色".also { putBack(id, before) }
                is End.Failed -> {
                    phone.stop()
                    putBack(id, before)
                    "换音色失败：${PlainWords.reason(end.why)}；变声已停止，请重新开启"
                }
            }
            if (away) said?.let(phone::say)
            _step.value = Step(said = said.takeUnless { away })
        }
    }

    private fun pick(id: String) {
        val why = phone.choose(id)
        if (why == null) phone.used(id)
        _step.value = Step(said = why)
    }

    private fun putBack(id: String, before: String?) {
        if (phone.current == id) phone.putBack(before)
    }

    /** 等到有结果。接下请求时那边已经在装 [Swap.target]，所以看到别的，就是又有人换了。 */
    private suspend fun settle(id: String, swap: Swap, failed: CompletableDeferred<String>): End {
        val state = swap.states.first { it !is NativeHotSwapState.Loading || it.targetRoleId != swap.target }
        if (state == NativeHotSwapState.Applied(swap.target)) return End.Applied
        val broke = (state as? NativeHotSwapState.Fallback)?.takeIf { it.roleId == swap.target }
        if (broke == null && state !is NativeHotSwapState.Idle) return End.Dropped
        // 换不成的时候那边先停下、再来说原因，可能只看得到它停了：等一下那句话。
        val why = withTimeoutOrNull(waitMs) { failed.await() } ?: broke?.reason
        // 等的这会儿又换了别的、又装起来了：那是后来的事，不能拿这次的失败去停它。
        val now = swap.states.value
        if (phone.current != id || now is NativeHotSwapState.Loading || now is NativeHotSwapState.Applied) return End.Dropped
        return why?.let(End::Failed) ?: End.Dropped
    }
}
