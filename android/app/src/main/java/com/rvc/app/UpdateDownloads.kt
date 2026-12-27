/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app


import com.rvc.app.update.Updater
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 一份安装包：版本码和完整摘要都一样，才是同一份。 */
internal data class UpdateId(val versionCode: Long, val sha256: String)

internal val Updater.Info.id: UpdateId get() = UpdateId(versionCode, sha256.lowercase())

/**
 * 全应用只有这一处在下载和安装更新：启动后的抽屉、设置里的「检查更新」看的是同一份进度（纯逻辑）。
 *
 * - 同一份安装包不管从哪里点、点几次，只下一遍；不同的版本一个下完再下另一个。
 * - 下载跟着 [scope] 走，不跟着页面走：离开设置页、收起抽屉都接着下。
 * - 下好了，人还在跟前看着它，才交给系统安装，而且只交一次；人不在跟前就先放着，由 [whenUnseen] 去请人。
 *
 * 只在主线程上用；[fetch] 报进度可以在别的线程。
 */
internal class UpdateDownloads(
    private val scope: CoroutineScope,
    private val fetch: suspend (Updater.Info, onPercent: (Int) -> Unit) -> File,
    /** 交给系统安装；返回 false 是系统还没允许鲸变安装应用。 */
    private val install: (File) -> Boolean,
) {
    /** 走到哪一步了。[busy] 时按钮点不动。 */
    sealed class Step(val busy: Boolean) {
        data object Offered : Step(busy = false)

        /** 前面还有别的版本在下。 */
        data object Queued : Step(busy = true)
        data class Downloading(val percent: Int) : Step(busy = true)

        /** 下好了，也核对过了，等人来点「安装」。 */
        data class Ready(val hint: Hint) : Step(busy = false)

        /** 已经交给系统，等它的安装界面出来，或者等人从那边回来。 */
        data object Handed : Step(busy = true)
        data class Failed(val why: String) : Step(busy = false)
    }

    enum class Hint { FRESH, AGAIN, PERMISSION }

    private val _steps = MutableStateFlow<Map<UpdateId, Step>>(emptyMap())
    val steps: StateFlow<Map<UpdateId, Step>> = _steps.asStateFlow()

    private val line = Mutex()
    private val ready = HashMap<UpdateId, File>()
    private val watching = HashMap<Any, UpdateId>()
    private var inFront = true
    private var latest: Updater.Info? = null

    /** 下好了或者没下成，而没有人在看：拿给人看。 */
    var whenUnseen: (Updater.Info) -> Unit = {}

    /** 还在下或者排着队的那一版；没有就是 null。 */
    val running: Updater.Info? get() = latest?.takeIf { step(it).let { step -> step is Step.Downloading || step is Step.Queued } }

    fun step(info: Updater.Info): Step = _steps.value[info.id] ?: Step.Offered

    /** [who] 正在给人看 [info]；不看了传 null。 */
    fun watch(who: Any, info: Updater.Info?) {
        if (info == null) watching.remove(who) else watching[who] = info.id
    }

    /** 重新拿给人看：上回没下成的话，从头说起。 */
    fun offer(info: Updater.Info) {
        if (step(info) is Step.Failed) set(info, Step.Offered)
    }

    /** 应用到了前台，或者离开了前台。从系统安装界面回来，就可以再点一次。 */
    fun front(on: Boolean) {
        inFront = on
        if (on) _steps.update { all -> all.mapValues { (_, step) -> if (step == Step.Handed) Step.Ready(Hint.AGAIN) else step } }
    }

    /** 「更新」和「安装」：没下过的先下，下好了的直接交给系统安装。 */
    fun get(info: Updater.Info) {
        if (step(info).busy) return
        latest = info
        ready[info.id]?.takeIf { it.isFile }?.let { return hand(info, it) }
        set(info, if (line.isLocked) Step.Queued else Step.Downloading(0))
        scope.launch {
            try {
                val file = line.withLock {
                    set(info, Step.Downloading(0))
                    fetch(info) { percent -> set(info, Step.Downloading(percent)) }
                }
                ready[info.id] = file
                hand(info, file)
            } catch (cancel: CancellationException) {
                set(info, Step.Offered)
                throw cancel
            } catch (e: Exception) {
                set(info, Step.Failed(PlainWords.why(e)))
            }
            // 后来又点了别的版本的，这一版就不再去请人了。
            if (!seen(info) && latest?.id == info.id) whenUnseen(info)
        }
    }

    private fun seen(info: Updater.Info) = info.id in watching.values

    private fun hand(info: Updater.Info, file: File) {
        // 人已经切走了，或者收起来了：不突然跳出安装界面。
        if (!inFront || !seen(info)) return set(info, Step.Ready(Hint.FRESH))
        // 先记成「已经交了」再去交，这中间再点也不会交第二次。
        set(info, Step.Handed)
        if (!install(file)) set(info, Step.Ready(Hint.PERMISSION))
    }

    private fun set(info: Updater.Info, step: Step) = _steps.update { it + (info.id to step) }
}

/**
 * 更新包在缓存目录里怎么放（纯 JVM）：每次下载用自己的临时文件，谁开的谁删；
 * 顺手清掉没人在写的临时文件，和已经装上的旧安装包。
 */
internal class UpdateFiles(private val dir: File, private val installedCode: Long) {

    fun finished(info: Updater.Info): File = File(dir, "${stem(info)}.apk")

    fun begin(info: Updater.Info): File = synchronized(writing) {
        for (file in dir.listFiles().orEmpty()) {
            val spent = if (file.name.endsWith(Updater.TMP_SUFFIX)) file.path !in writing
            else name.matchEntire(file.name)?.let { it.groupValues[1].toLong() <= installedCode } == true
            if (spent) file.delete()
        }
        File(dir, "${stem(info)}-${UUID.randomUUID()}${Updater.TMP_SUFFIX}").also { writing.add(it.path) }
    }

    fun end(tmp: File) {
        synchronized(writing) {
            tmp.delete()
            writing.remove(tmp.path)
        }
    }

    private fun stem(info: Updater.Info) = "whalevc-${info.versionCode}-${info.sha256.take(16)}"

    private companion object {
        /** 正在写的临时文件。整个进程共用：不管谁来清理，都不能删掉别人还在写的。 */
        val writing = HashSet<String>()
        val name = Regex("whalevc-(\\d{1,18})-[0-9a-f]{1,16}\\.apk")
    }
}
