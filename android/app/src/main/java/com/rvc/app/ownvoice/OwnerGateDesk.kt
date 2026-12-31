/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import android.content.SharedPreferences
import com.rvc.app.InputSpscRing
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 一次变声里旁路和主路共用的东西。没开时 [GateSeat.line] 是 null，采集线程一个样本都不抄。 */
internal class GateLine(val seat: GateSeat) {
    val tap = InputSpscRing(slotCount = SideListener.TAP_SLOTS)
    val board = VerdictBoard()
    @Volatile var quit = false
    /** 说好要压、可是太久没有新的判断，已经放开了（播放线程写）。 */
    @Volatile var late = false
    @Volatile var speaker = Speaker.WATCHING
}

/** 每次变声一个：采集线程和播放线程只看 [line]，不知道后面有什么。 */
internal class GateSeat {
    @Volatile var line: GateLine? = null
    /** 这一次变声不再过滤的原因；要停下来重新开始变声才会再试。 */
    @Volatile var ended: SideListener.End? = null
    /** 系统最近一次报的热状态。 */
    @Volatile var thermal = 0
}

/**
 * T-220「防串麦」的总管：同意过没有、开没开、声纹有没有、旁路什么时候起停，都只在这里定（纯 JVM，安卓的部分从外面给）。
 *
 * 旁路自己一条线程、自己一个模型，同一时间最多一个：连着开关几次，新的那条等旧的收完工才动。
 * 变声那一路从不等它；它出了任何问题，最多是「暂未过滤」。
 */
internal class OwnerGateDesk(
    private val prefs: SharedPreferences,
    private val vault: OwnerVault,
    /** 比对要用的模型文件，没下载或者不是原件就是 null。要读盘，不在主线程上叫。 */
    private val model: () -> File?,
    private val open: (File) -> OpenNet,
    private val launch: (body: () -> Unit) -> Unit,
    private val rest: () -> Unit,
    private val centre: Float = CALIBRATED,
) {
    enum class Enrolled { NONE, READY, BROKEN }

    data class View(val agreed: Boolean, val on: Boolean, val sensitivity: Int, val enrolled: Enrolled, val modelReady: Boolean) {
        val ready: Boolean get() = enrolled == Enrolled.READY && modelReady
    }

    enum class Look(val text: String) {
        OFF("没打开。打开后，旁人说话时会把他们压低"),
        IDLE("已打开，开始变声后起作用"),
        PREPARING("正在准备，这会儿还没过滤"),
        WATCHING("正在听是不是你，先不压"),
        OWNER("是你在说话"),
        OTHER("旁人在说话，已压低"),
        UNFILTERED("暂未过滤"),
        TOO_SLOW("手机有点吃力，这次变声不再过滤。重新开始变声可以再试"),
        TOO_HOT("手机太热，这次变声不再过滤，先保住变声"),
        CANNOT("比对出了问题，这次变声不再过滤。重新开始变声可以再试"),
    }

    interface Recorder {
        /** 开口之前听一下房间有多吵。 */
        fun room(): FloatArray

        /** 正好 7 秒。中途被叫停、换了麦克风就抛错，不返回半段。 */
        fun talk(): FloatArray

        /** 录完了，开始算。 */
        fun analyzing() = Unit
    }

    sealed interface Enrolment
    object Saved : Enrolment
    object Cancelled : Enrolment
    class Again(val why: String) : Enrolment

    private val lock = Any()
    @Volatile private var seat: GateSeat? = null
    private var current: GateLine? = null
    private var lastDone: CountDownLatch? = null
    /** 正在录的那一次，录音和中间结果都擦完了才放行。 */
    private var enrolling: CountDownLatch? = null
    /** 每存一份、每删一次加一：删之前开始的录制，不许在删之后存进来。 */
    private var changes = 0

    private val _view = MutableStateFlow(
        View(
            agreed = prefs.getBoolean(KEY_AGREED, false),
            on = prefs.getBoolean(KEY_ON, false),
            sensitivity = prefs.getInt(KEY_LEAN, DEFAULT_LEAN).coerceIn(0, 100),
            enrolled = if (vault.exists()) Enrolled.READY else Enrolled.NONE,
            modelReady = false,
        ),
    )
    val view: StateFlow<View> = _view.asStateFlow()

    /** 重新看一遍声纹和模型还在不在、打不打得开。要读盘，不在主线程上叫；读盘时不占着 [lock]。 */
    fun refresh() {
        val before = synchronized(lock) { changes }
        val ready = model() != null
        val enrolled = when (val found = vault.load()) {
            is OwnerVault.Ready -> Enrolled.READY.also { found.centre.fill(0f) }
            OwnerVault.None -> Enrolled.NONE
            OwnerVault.Broken -> Enrolled.BROKEN
        }
        synchronized(lock) {
            // 看的这会儿刚好录了新的或者删掉了：那边已经改对了，这次看到的不作数。
            _view.value = if (changes == before) _view.value.copy(enrolled = enrolled, modelReady = ready) else _view.value.copy(modelReady = ready)
            if (!_view.value.ready) switch(false)
        }
    }

    /** 看过说明、点了同意。只有这一处会记成同意。 */
    fun agree() = synchronized(lock) {
        prefs.edit().putBoolean(KEY_AGREED, true).apply()
        _view.value = _view.value.copy(agreed = true)
    }

    /** 开或关。没同意、没录过、没有模型、没有标定过的门槛，都开不了，返回 false。 */
    fun turn(on: Boolean): Boolean = synchronized(lock) {
        val now = _view.value
        if (on && !(now.agreed && now.ready && centre.isFinite())) return@synchronized false
        switch(on)
        true
    }

    /** 0 = 更保留我，100 = 更压旁人。 */
    fun lean(value: Int) = synchronized(lock) {
        val v = value.coerceIn(0, 100)
        if (v != _view.value.sensitivity) {
            prefs.edit().putInt(KEY_LEAN, v).apply()
            _view.value = _view.value.copy(sensitivity = v)
        }
    }

    /** 开始一次变声。 */
    fun attach(to: GateSeat) = synchronized(lock) {
        seat = to
        follow()
    }

    /** 这次变声结束了；已经换成下一次的就不动它。 */
    fun detach(from: GateSeat) = synchronized(lock) {
        if (seat === from) {
            seat = null
            follow()
        }
    }

    /** 界面每隔一会儿来看一眼。主线程上叫，不取锁。 */
    fun look(): Look {
        val now = seat
        val line = now?.line
        return when {
            !_view.value.on -> Look.OFF
            now == null -> Look.IDLE
            now.ended == SideListener.End.TOO_SLOW -> Look.TOO_SLOW
            now.ended == SideListener.End.TOO_HOT -> Look.TOO_HOT
            now.ended == SideListener.End.CANNOT -> Look.CANNOT
            line == null -> Look.PREPARING
            line.late -> Look.UNFILTERED
            line.speaker == Speaker.OTHER -> Look.OTHER
            line.speaker == Speaker.OWNER -> Look.OWNER
            else -> Look.WATCHING
        }
    }

    /**
     * 录一份本人的声纹。先开好模型再录音，录完当场算、当场擦，合格了才顶替旧的。在后台线程上叫，会一直等到录完。
     * [cancelled] 在存之前最后再问一次。
     */
    fun enroll(recorder: Recorder, cancelled: () -> Boolean): Enrolment {
        if (!_view.value.agreed) return Again("先看过说明、点了同意，才能录")
        val wiped = CountDownLatch(1)
        val ticket = synchronized(lock) {
            if (seat != null) return Again("正在变声，停下来再录")
            if (enrolling != null) return Again("上一次还没收拾完，稍等一下再录")
            enrolling = wiped
            changes
        }
        try {
            return record(recorder, ticket, cancelled)
        } finally {
            synchronized(lock) { enrolling = null }
            wiped.countDown()
        }
    }

    private fun record(recorder: Recorder, ticket: Int, cancelled: () -> Boolean): Enrolment {
        val file = model() ?: return Again("先下载声音比对要用的文件")
        var room: FloatArray? = null
        var talk: FloatArray? = null
        return open(file).use { net ->
            // 开模型要一会儿，这中间叫停了就不碰麦克风。
            if (cancelled()) return@use Cancelled
            val print = VoicePrint(net)
            try {
                room = recorder.room()
                val said = recorder.talk().also { talk = it }
                recorder.analyzing()
                when (val made = OwnerEnroll.of(checkNotNull(room), said, print, centre)) {
                    is OwnerEnroll.Again -> Again(made.why)
                    is OwnerEnroll.Ready -> try {
                        synchronized(lock) {
                            if (cancelled() || changes != ticket) return@use Cancelled
                            vault.save(made.centre)
                            changes++
                            _view.value = _view.value.copy(enrolled = Enrolled.READY, modelReady = true)
                        }
                        Saved
                    } finally {
                        made.centre.fill(0f)
                    }
                }
            } finally {
                room?.fill(0f)
                talk?.fill(0f)
                print.close()
            }
        }
    }

    /**
     * 删掉声纹：先让正在用的那份立刻失效，等旁路和正在录的那一次都把内存擦干净，再删文件和钥匙。
     * 返回删干净没有，等不到就说没有。在后台线程上叫。
     * 同意也一起收回，下次打开重新问。
     */
    fun forget(): Boolean {
        val leaving = synchronized(lock) {
            changes++
            prefs.edit().putBoolean(KEY_AGREED, false).apply()
            _view.value = _view.value.copy(agreed = false)
            switch(false)
            listOfNotNull(lastDone, enrolling)
        }
        val wiped = leaving.map { it.await(WIPE_WAIT_MS, TimeUnit.MILLISECONDS) }.all { it }
        return synchronized(lock) {
            val clean = vault.delete() && wiped
            _view.value = _view.value.copy(enrolled = if (vault.exists()) Enrolled.BROKEN else Enrolled.NONE)
            clean
        }
    }

    private fun switch(on: Boolean) {
        if (_view.value.on != on) {
            prefs.edit().putBoolean(KEY_ON, on).apply()
            _view.value = _view.value.copy(on = on)
        }
        follow()
    }

    /** 该不该有旁路、现在有没有，对不上就补齐。都在 [lock] 里，只起线程、改标记，不等。 */
    private fun follow() {
        val now = seat?.takeIf { it.ended == null && _view.value.on && _view.value.agreed && centre.isFinite() }
        current?.let { if (it.seat !== now) stop(it) }
        if (now != null && current == null) start(now)
    }

    /** 采集线程从下一块起就不抄了，播放线程看到没有旁路会自己平滑地放回来。 */
    private fun stop(line: GateLine) {
        line.quit = true
        if (line.seat.line === line) line.seat.line = null
        if (current === line) current = null
    }

    private fun start(to: GateSeat) {
        val line = GateLine(to)
        val before = lastDone
        val done = CountDownLatch(1)
        lastDone = done
        current = line
        launch {
            try {
                before?.await()
                if (!line.quit) work(line)
            } catch (t: Throwable) {
                synchronized(lock) { if (!line.quit) to.ended = SideListener.End.CANNOT }
            } finally {
                synchronized(lock) { stop(line) }
                done.countDown()
            }
        }
    }

    /** 旁路线程的一辈子。 */
    private fun work(line: GateLine) {
        val owner = when (val found = vault.load()) {
            is OwnerVault.Ready -> found.centre
            else -> return refresh()
        }
        try {
            val file = model() ?: return refresh()
            open(file).use { net ->
                val listener = SideListener(line.tap, line.board, VoicePrint(net), owner, centre)
                try {
                    // 都备齐了才让采集线程开始抄。
                    synchronized(lock) { if (!line.quit) line.seat.line = line }
                    while (!line.quit) {
                        val end = listener.turn(_view.value.sensitivity, line.seat.thermal)
                        line.speaker = listener.speaker
                        line.late = false
                        if (end != null) {
                            // 已经被换下来的不许说话：接替它的那条还在过滤。
                            synchronized(lock) { if (!line.quit) line.seat.ended = end }
                            return
                        }
                        rest()
                    }
                } finally {
                    listener.wipe()
                }
            }
        } finally {
            owner.fill(0f)
        }
    }

    companion object {
        /**
         * 像到什么程度算同一个人。取自模型清单 `speaker-gate-campplus-manifest.json`：int8 版在 20 人、1.5 秒片段上，
         * 认错和漏认一样多的那一点是 0.3184（两样都是 2.4%）。还没有用手机真录音标定过，换模型必须换这个数。
         */
        const val CALIBRATED = 0.32f
        const val DEFAULT_LEAN = 50
        private const val WIPE_WAIT_MS = 3_000L
        private const val KEY_AGREED = "owner_gate_agreed"
        private const val KEY_ON = "owner_gate_on"
        private const val KEY_LEAN = "owner_gate_lean"
    }
}
