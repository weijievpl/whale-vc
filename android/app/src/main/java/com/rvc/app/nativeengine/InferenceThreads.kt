/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File

/**
 * 推理的三个阶段，外加 C++ 声码器自己的帮手（它没有单独的阶段线程，由合成线程带着算）。
 * [worker] 是工作线程名（内核只留前 15 个字符），报告和补绑都靠它认人。
 */
internal enum class InferenceStage(val label: String, val worker: String) {
    FEATURE("特征", "whale-ort-feat"),
    PITCH("音高", "whale-ort-f0"),
    SYNTH("合成", "whale-ort-syn"),
    DECODER("声码器", "whale-dec"),
}

/**
 * 一条阶段线程的绑核。应用切到后台再回来时系统会给进程换 cpuset，6.2 以前的内核会顺手冲掉线程自己设过的核掩码，
 * 线程从此可能漂到小核上；所以每块开始时对一次，被冲掉就补绑。
 */
internal class ThreadPin(private val masks: CoreMasks) {
    private var wanted = 0L

    /** 内核实际给的核（可能比要的少：会与 cpuset 取交集）。 */
    @Volatile var granted = 0L
        private set
    /** 发现核掩码不是上次那样的次数：切一次后台再回来算两次。 */
    @Volatile var changes = 0
        private set

    /** 在被绑的那条线程上调用。 */
    fun pin(coreIds: List<Int>) {
        wanted = CpuPin.maskOf(coreIds)
        apply()
    }

    /** 每块调一次，平时只多一次系统调用。返回 true = 刚发现被系统改过，已经重新绑过。 */
    fun keep(): Boolean {
        if (wanted == 0L || changes >= MAX_CHANGES) return false
        val now = masks.read()
        if (now == 0L || now == granted) return false
        changes++
        apply()
        return true
    }

    private fun apply() {
        if (wanted != 0L) masks.write(wanted)
        granted = masks.read()
    }

    companion object {
        /** 远超一次会话里正常切换前后台的次数；还在变就说明系统另有策略在管，不再跟它抢。 */
        const val MAX_CHANGES = 500
    }
}

/**
 * 一次引擎会话里推理线程待在哪些核上：三条阶段线程各绑一个核（[ThreadPin]），ORT 自己建的工作线程另管。
 *
 * ORT 工作线程不能靠它的 `session.intra_op_thread_affinities` 配置：1.22 的 posix/env.cc 在 __ANDROID__ 下把那一段
 * 整个编译掉了，设了也不执行。工作线程只是原样继承「建会话那条线程」当时的核掩码、优先级和线程名，
 * 所以在建会话期间先把当前线程摆成它们该有的样子，建完再还原。
 */
internal class InferenceThreads(
    private val masks: CoreMasks,
    private val tasks: File = File("/proc/self/task"),
    private val background: (() -> Unit) -> Unit = { job -> Thread(job, "whale-repin").apply { isDaemon = true }.start() },
) {
    private val pins = InferenceStage.entries.map { ThreadPin(masks) }

    /** 各阶段的 ORT 工作线程允许跑在哪些核上；没列出的阶段不限制。 */
    @Volatile private var allowed: Map<InferenceStage, Long> = emptyMap()

    fun allowWorkers(cores: Map<InferenceStage, List<Int>>) {
        allowed = cores.mapValues { CpuPin.maskOf(it.value) }.filterValues { it != 0L }
    }

    /**
     * T-216：会话已经建好、线程已经在跑时换一套核。收紧和放开都要写，所以 [cores] 里没限制的阶段写成 [everyCore]。
     * 要翻线程表，不能在三条阶段线程上调。返回改动的线程数。
     */
    fun moveWorkers(cores: Map<InferenceStage, List<Int>>, everyCore: List<Int>): Int {
        allowWorkers(cores)
        val open = CpuPin.maskOf(everyCore)
        var moved = 0
        for ((stage, ids) in liveWorkers()) {
            val wanted = allowed[stage] ?: open
            if (wanted == 0L) continue
            for (id in ids) if (masks.read(id) != wanted && masks.write(wanted, id)) moved++
        }
        return moved
    }

    /** 给报告看的规划值：允许跑在哪些核上。 */
    fun allowance(stage: InferenceStage): String = allowed[stage]?.let(CpuPin::describe) ?: "不限"

    /** 在建会话的线程上调用：[block] 里诞生的 ORT 工作线程归 [stage] 所有。 */
    fun <R> creating(stage: InferenceStage, block: () -> R): R {
        val thread = Thread.currentThread()
        val name = thread.name
        val before = masks.read()
        val narrowed = before != 0L && allowed[stage]?.let { masks.write(it) } == true
        thread.name = stage.worker
        try {
            return block()
        } finally {
            thread.name = name
            if (narrowed) masks.write(before)
        }
    }

    /** 在阶段线程上调用，[coreIds] 为空时不绑。 */
    fun pin(stage: InferenceStage, coreIds: List<Int>) = pins[stage.ordinal].pin(coreIds)

    /** 阶段线程每块开始时调用；自己被系统改过，说明整个进程换过 cpuset，顺带把 ORT 工作线程也补一遍。 */
    fun keep(stage: InferenceStage) {
        if (pins[stage.ordinal].keep() && stage == InferenceStage.FEATURE && allowed.isNotEmpty()) background { repairWorkers() }
    }

    /** 返回补绑的线程数。 */
    fun repairWorkers(): Int {
        var repaired = 0
        for ((stage, ids) in liveWorkers()) {
            val wanted = allowed[stage] ?: continue
            for (id in ids) if ((masks.read(id) and wanted.inv()) != 0L && masks.write(wanted, id)) repaired++
        }
        return repaired
    }

    /** 诊断报告用的一行；都是此刻从内核读到的，不是打算绑哪。 */
    fun describe(): String = buildString {
        val pinned = InferenceStage.entries.filter { pins[it.ordinal].granted != 0L }
        append(pinned.joinToString(" ") { "${it.label}=${CpuPin.describe(pins[it.ordinal].granted)}" }.ifEmpty { "阶段线程未绑核" })
        val workers = liveWorkers()
        append(" | ORT 工作线程 ")
        append(
            InferenceStage.entries.filter { it in workers }.joinToString(" ") { stage ->
                val ids = workers.getValue(stage)
                "${stage.label} ${ids.size} 条@${ids.map { CpuPin.describe(masks.read(it)) }.distinct().joinToString("/")}"
            }.ifEmpty { "无（未在运行，或每阶段只有一条线程）" },
        )
        append(" | 核掩码被系统改动 ").append(pins.sumOf { it.changes }).append(" 次")
    }

    private fun liveWorkers(): Map<InferenceStage, List<Int>> = tasks.listFiles().orEmpty().mapNotNull { task ->
        val id = task.name.toIntOrNull() ?: return@mapNotNull null
        // 线程可能刚好在读的时候退出。
        val name = runCatching { File(task, "comm").readText().trim() }.getOrNull()
        InferenceStage.entries.firstOrNull { it.worker == name }?.let { it to id }
    }.groupBy({ it.first }, { it.second })
}
