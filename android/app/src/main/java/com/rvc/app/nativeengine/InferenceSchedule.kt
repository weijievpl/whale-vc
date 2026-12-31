/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * 推理调度开关（每次开启变声时读一次，运行中不变；纯 JVM，可单测）。
 *
 * - P5 lowPriorityWorkers：特征 / 合成线程从 URGENT_AUDIO（-19）降到 DISPLAY（-4），ORT 建会话期间同样降到 -4，
 *   使 ORT 自己的 intra-op 原生工作线程不再继承建会话线程的 -16；采集 / 播放实时线程（-19）不受影响。
 *
 * - P6 parallelF0：音高（RMVPE / FCPE）放到独立线程，绑特征簇里闲置的同簇 2 核，与 HuBERT 同时算，在 protect 前汇合；
 *   凑不出同簇 2 核的机型自动回退串行。
 *
 * - P7 synthAvoidPrime（默认关）：合成阶段从超大核簇（sm8750 为 4.32 GHz 的 [6,7]）挪到次一级簇里剩余的同簇 2 核
 *   （sm8750 为 3.53 GHz 的 [4,5]），把超大核整簇留给 UI 主线程与渲染线程；没有备选同簇 2 核时留在原簇。
 *
 * - P9 workersInCluster（默认关）：ORT 工作线程收进与本阶段同一档频率的核（sm8750 上合成 → [6,7]，特征 / 音高 → [0–5]）。
 *   关着时只保证不掉到小核上；sm8750 没有小核，工作线程由系统在 8 个核里自由安排。
 *
 * 开关只在开发者选项里出现，用于真机 A/B；默认值即推荐值。
 */
data class InferenceSchedule(
    val lowPriorityWorkers: Boolean = true,
    val parallelF0: Boolean = true,
    val synthAvoidPrime: Boolean = false,
    val workersInCluster: Boolean = false,
    /** T-142：手机发烫时先省算力，见 [ThermalGovernor]。 */
    val thermalEase: Boolean = true,
    /** T-216：说话时按实测换线程的摆法，见 [SteadySchedule]。 */
    val steadyTuning: Boolean = true,
    /** T-216：特征交给合成用固定的槽，见 [FeatureSlots]。 */
    val featureSlots: Boolean = true,
    /** T-216：同一行特征不重查索引，见 [NeighbourMemo]。 */
    val neighbourMemo: Boolean = true,
)

object InferenceSchedulePolicy {
    const val KEY_LOW_PRIORITY = "perf_infer_low_priority"
    const val KEY_PARALLEL_F0 = "perf_parallel_f0"
    const val KEY_SYNTH_AVOID_PRIME = "perf_synth_avoid_prime"
    const val KEY_WORKERS_IN_CLUSTER = "perf_ort_workers_in_cluster"
    const val KEY_THERMAL_EASE = "perf_thermal_ease"
    const val KEY_STEADY_TUNING = "perf_steady_tuning"
    const val KEY_FEATURE_SLOTS = "perf_feature_slots"
    const val KEY_NEIGHBOUR_MEMO = "perf_neighbour_memo"

    /** 合成阶段实际绑的核：开关打开且有备选同簇 2 核时用备选，否则保持同簇规划给出的合成核。 */
    fun synthCores(schedule: InferenceSchedule, plannedSynCores: List<Int>, synAltCores: List<Int>): List<Int> =
        if (schedule.synthAvoidPrime && synAltCores.size >= 2) synAltCores else plannedSynCores

    /** 并行音高只在开关打开且有同簇闲置核时生效。 */
    fun parallelF0Effective(schedule: InferenceSchedule, f0Cores: List<Int>): Boolean =
        schedule.parallelF0 && f0Cores.size >= 2

    /**
     * T-216：哪几样可以边用边试。[loose] / [tight] 是收紧前后各阶段工作线程的核，空着就是 [everyCore] 都行。
     * 用户把哪一样改离了默认值，就是要它那样，不替他换；没有同簇闲置核的芯片，音高本来就只能排队。
     */
    internal fun steadyChoices(
        schedule: InferenceSchedule, f0Cores: List<Int>,
        loose: Map<InferenceStage, List<Int>>, tight: Map<InferenceStage, List<Int>>, everyCore: List<Int>,
    ): Set<SteadySchedule.Choice> = buildSet {
        if (!schedule.steadyTuning) return@buildSet
        fun masks(cores: Map<InferenceStage, List<Int>>) = cores.mapValues { CpuPin.maskOf(it.value.ifEmpty { everyCore }) }
        if (!schedule.workersInCluster && masks(loose) != masks(tight)) add(SteadySchedule.Choice.WORKERS)
        if (parallelF0Effective(schedule, f0Cores)) add(SteadySchedule.Choice.PITCH)
    }

    /** android.os.Process.THREAD_PRIORITY_DISPLAY：高于普通后台、低于 UI 主线程（-10）与渲染线程。 */
    const val WORKER_NICE_LOW = -4
    /** android.os.Process.THREAD_PRIORITY_URGENT_AUDIO：旧行为，与采集 / 播放实时线程同级。 */
    const val WORKER_NICE_LEGACY = -19

    fun workerNice(schedule: InferenceSchedule): Int =
        if (schedule.lowPriorityWorkers) WORKER_NICE_LOW else WORKER_NICE_LEGACY

    /** 建 ORT 会话时临时切到的 nice；null = 保持调用线程原值（旧行为，ORT 工作线程继承 -16）。 */
    fun sessionCreationNice(schedule: InferenceSchedule): Int? =
        if (schedule.lowPriorityWorkers) WORKER_NICE_LOW else null

    /** 遥测报告头里的一行：开关状态 + 实际生效的优先级（未测到的写「—」）。 */
    fun summary(
        schedule: InferenceSchedule,
        featNice: Int?,
        synNice: Int?,
        ortWorkerNice: Int?,
        f0Nice: Int? = null,
        featCores: List<Int> = emptyList(),
        f0Cores: List<Int> = emptyList(),
        synCores: List<Int> = emptyList(),
        synAltCores: List<Int> = emptyList(),
    ): String = buildString {
        append("P5 推理让出 UI=").append(if (schedule.lowPriorityWorkers) "开" else "关（对照）")
        append(" | nice 特征=").append(featNice?.toString() ?: "—")
        append(" 合成=").append(synNice?.toString() ?: "—")
        append(" 音高=").append(f0Nice?.toString() ?: "—")
        append(" ORT工作线程(继承)=").append(ortWorkerNice?.toString() ?: "—")
        append(" | P6 并行音高=")
        append(
            when {
                parallelF0Effective(schedule, f0Cores) -> "开"
                schedule.parallelF0 -> "开（无同簇闲置核，已回退串行）"
                else -> "关（对照）"
            },
        )
        append(" | P7 合成避开超大核=")
        append(
            when {
                schedule.synthAvoidPrime && synAltCores.size >= 2 -> "开"
                schedule.synthAvoidPrime -> "开（无备选同簇核，留在原簇）"
                else -> "关"
            },
        )
        append(" | 绑核 特征=").append(featCores).append(" 音高=").append(if (parallelF0Effective(schedule, f0Cores)) f0Cores.toString() else "随特征")
        append(" 合成=").append(synCores)
        if (!schedule.steadyTuning) append(" | 边用边选摆法=关（对照）")
        if (!schedule.featureSlots) append(" | 特征固定槽=关（对照）")
        if (!schedule.neighbourMemo) append(" | 近邻缓存=关（对照）")
        if (schedule.workersInCluster) append(" | P9 ORT 工作线程收进同簇=开")
    }
}
