/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.RoleReferenceStore.Confidence
import com.rvc.app.RoleReferenceStore.Probe
import com.rvc.app.RoleReferenceStore.Reference
import com.rvc.app.RoleReferenceStore.Source
import java.io.File
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 要测哪个音色：目录、装的是哪个模型。 */
internal data class ReferenceJob(val id: String, val dir: File, val digest: String)

/** 测不了，[say] 是说给用户听的原因。 */
internal class ReferenceBlocked(val say: String) : Exception(say)

/** 真正动手的那一头：手机上是推理引擎，单测里是假的。 */
internal interface ReferenceLab {
    /** 手上没有别的正事。在变声、在下载或导入、在删音色、手机发烫，都算有。 */
    fun free(): Boolean

    /** 阻塞着测，每一格之前都问一次 [wanted]；测不了抛 [ReferenceBlocked]。 */
    fun measure(job: ReferenceJob, sweep: ReferenceSweep, wanted: () -> Boolean): ReferenceSweep.End

    /** 开始测的时候，那份参考音高是第几版。 */
    fun revision(job: ReferenceJob): Long

    /** 测完了，存起来。false = 音色已经不是原来那个，作废。 */
    fun save(job: ReferenceJob, verdict: ReferenceProbe.Verdict, seen: Long): Boolean
}

/**
 * T-219：排队测参考音高（队伍只在主线程上动）。一次只测一个，别的事一来就让开，回头接着测，不重头来。
 * 只算不出声，也不联网；测成什么样都不影响音色已经装好、能用。
 */
internal class ReferenceDesk(
    private val scope: CoroutineScope,
    private val worker: CoroutineDispatcher,
    private val lab: ReferenceLab,
    /** 手机忙着的话，隔多久再看一眼；空下来以后再等多久才动手。 */
    private val lookMs: Long = 5_000L,
    private val settleMs: Long = 2_000L,
    /** 存好了，或者状态变了：界面和引擎该重新看一眼。 */
    private val onSaved: (String) -> Unit,
) {
    enum class Stage {
        /** 排着队，等手机空下来。 */
        WAITING,
        MEASURING,

        /** 时间用完了，点一下接着测。 */
        LATE,

        /** 测不了，见 [Progress.say]。 */
        STUCK,
    }

    data class Progress(val stage: Stage, val done: Int = 0, val say: String? = null)

    private val _progress = MutableStateFlow<Map<String, Progress>>(emptyMap())
    val progress: StateFlow<Map<String, Progress>> = _progress.asStateFlow()

    private val line = ArrayDeque<ReferenceJob>()

    /** 自动排过的不再自动排，免得一次次白费电；用户点的不受限。 */
    private val tried = HashSet<ReferenceJob>()

    /** 测了一半的，接着测。 */
    private val halves = HashMap<ReferenceJob, ReferenceSweep>()
    private var work: Job? = null

    /** 正在测的；换成 null 就是叫它停。后台线程每一格都看一眼。 */
    @Volatile private var running: ReferenceJob? = null

    /** 排上 [job]。[byUser] = 用户点的「测一下」。 */
    fun want(job: ReferenceJob, byUser: Boolean) {
        if (!tried.add(job) && !byUser || job in line) return
        // 换过模型的，旧的那次不算数了。
        line.removeAll { it.id == job.id }
        halves.keys.removeAll { it.id == job.id && it != job }
        running?.let { if (it.id == job.id && it != job) running = null }
        if (byUser) line.addFirst(job) else line.addLast(job)
        tell(job.id, Progress(Stage.WAITING, halves[job]?.done ?: 0))
        if (work?.isActive != true) work = scope.launch { drain() }
    }

    /** 音色删掉了，或者不用测了。 */
    fun drop(id: String) {
        line.removeAll { it.id == id }
        halves.keys.removeAll { it.id == id }
        tried.removeAll { it.id == id }
        if (running?.id == id) running = null
        _progress.value = _progress.value - id
    }

    private suspend fun drain() {
        while (true) {
            // 空下来以后再等一会儿：刚停下变声、刚导入完，手机还热着。
            val job = line.firstOrNull() ?: return
            if (!lab.free()) {
                delay(lookMs)
                continue
            }
            delay(settleMs)
            if (line.firstOrNull() != job || !lab.free()) continue
            measure(job)
        }
    }

    private suspend fun measure(job: ReferenceJob) {
        val sweep = halves.getOrPut(job) { ReferenceSweep() }
        running = job
        tell(job.id, Progress(Stage.MEASURING, sweep.done))
        val out = try {
            withContext(worker) {
                val seen = lab.revision(job)
                val end = lab.measure(job, sweep) { running == job && lab.free() }
                if (end is ReferenceSweep.End.Told && running == job) lab.save(job, end.verdict, seen)
                Result.success(end)
            }
        } catch (stop: CancellationException) {
            throw stop
        } catch (e: Throwable) {
            // 内存不够也算没测成，不能带着整个应用一起倒。
            Result.failure(e)
        } finally {
            if (running == job) running = null
        }
        // 测的时候被撤下来了，或者又排了新的：结果不要。
        if (job !in line) return
        val end = out.getOrElse {
            leave(job, Progress(Stage.STUCK, say = (it as? ReferenceBlocked)?.say ?: "这次没测成，再试一次"))
            return
        }
        when (end) {
            is ReferenceSweep.End.Told -> {
                halves.remove(job)
                leave(job, null)
                onSaved(job.id)
            }
            ReferenceSweep.End.Late -> leave(job, Progress(Stage.LATE, sweep.done))
            // 让开了：还排在原来的位置，空下来接着测。
            ReferenceSweep.End.Yielded -> tell(job.id, Progress(Stage.WAITING, sweep.done))
        }
    }

    private fun leave(job: ReferenceJob, last: Progress?) {
        line.remove(job)
        if (last == null) _progress.value = _progress.value - job.id else tell(job.id, last)
    }

    private fun tell(id: String, now: Progress) {
        _progress.value = _progress.value + (id to now)
    }
}

/** 参考音高这一行：现在是多少、哪里来的，测出来的能不能用。 */
internal data class ReferenceLook(val title: String, val note: String? = null, val action: Action? = null) {
    enum class Action(val label: String) {
        USE("使用"),
        MEASURE("测一下"),
        RESUME("接着测"),
        AGAIN("重测"),
    }

    companion object {
        fun of(reference: Reference, weights: Set<String>, progress: ReferenceDesk.Progress?, pitched: Boolean): ReferenceLook {
            if (!pitched) return ReferenceLook("这个音色不能移调，不用参考音高")
            val hz = reference.usable(weights)
            val title = when {
                hz != null -> "参考音高 ${hz.roundToInt()} Hz · ${if (reference.confirmed) "自己确认过" else reference.source.title}"
                reference.known -> "参考音高是给换掉的那个模型定的"
                else -> Source.NONE.title + "音高"
            }
            when (progress?.stage) {
                ReferenceDesk.Stage.WAITING -> return ReferenceLook(title, "等手机空下来就测参考音高，不会出声")
                ReferenceDesk.Stage.MEASURING -> return ReferenceLook(title, "正在测参考音高…")
                ReferenceDesk.Stage.LATE -> return ReferenceLook(title, "这台手机测得慢，还没测完", Action.RESUME)
                ReferenceDesk.Stage.STUCK -> return ReferenceLook(title, progress.say, Action.AGAIN)
                null -> Unit
            }
            val probe = reference.probe?.takeIf { it.digest in weights }
                ?: return ReferenceLook(title, if (hz == null) "手机可以自己测一次，不会出声" else null, Action.MEASURE)
            return told(title, hz, reference, probe)
        }

        private fun told(title: String, hz: Float?, reference: Reference, probe: Probe): ReferenceLook {
            if (probe.hz <= 0f) return ReferenceLook(title, "手机测过，拿不准：${probe.why ?: "没有结论"}", Action.AGAIN)
            if (hz != null && abs(st(probe.hz, hz)) < 0.05f) return ReferenceLook(title, null, Action.AGAIN)
            val found = "手机测出来是 ${probe.hz.roundToInt()} Hz"
            val doubt = if (probe.confidence == Confidence.HIGH) "" else "，但拿不准：${probe.why ?: "把握不大"}"
            val gap = hz?.let { "，和现在的差 ${"%.1f".format(java.util.Locale.ROOT, abs(st(probe.hz, it)))} 半音" }.orEmpty()
            return ReferenceLook(title, found + gap + doubt, Action.USE)
        }

        private fun st(a: Float, b: Float): Float = (12 * ln(a.toDouble() / b) / ln(2.0)).toFloat()
    }
}
