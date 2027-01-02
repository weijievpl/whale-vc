/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.PitchRangeMapper
import com.rvc.app.audio.RoleRange
import com.rvc.app.audio.VitalityPlan

/**
 * T-116 P2-A1：一个角色此刻对声音生效的全部取值（不可变）——五项参数、C2 音域映射、D1 驱动与它们的修订号。
 * 特征线程每块在租到生成器之后从 [RoleVoiceCell.value] 读一次引用，整块只用这一份，不会出现「A 的参数配 B 的音域」。
 */
internal class RoleVoice(
    val params: LiveVoiceParams,
    val range: PitchRangeMapper.Config?,
    /** D1 驱动（关闭时为 null）。只改参数时沿用同一只，历史不清；中心或声纹变了才换新的。 */
    val driver: AdaptiveFrameDriver?,
    /** [RoleRange.rev]：同一角色迟到的旧音域快照不得覆盖新的。 */
    val rangeRev: Long,
    /** T-217：说话人自己的音高中位；换参数时沿用。 */
    val speakerHz: Float? = null,
    /** T-217：活力怎么算；null = 没开，或者现在算不了。参数、音域、声纹任何一样变了都重新算。 */
    val vitality: VitalityPlan? = null,
    /** T-219：哪个角色的；引擎回执要说清楚用的是谁那一份。 */
    val roleKey: String = "",
) {
    /** 音高要不要从 [VitalityShaper] 过一遍。 */
    val lively: Boolean get() = vitality != null || params.prosody.tailLift != 0f
}

/** 跟着一个生成器会话走的快照格：只有 [RoleVoiceBoard] 写，特征线程只做一次 volatile 读。 */
internal class RoleVoiceCell(
    val roleKey: String,
    initial: RoleVoice,
    /** T-219：装进来的是哪个模型（几档生成器的摘要）；空 = 没查到。给别的模型定的音域不收。 */
    val weights: Set<String> = emptySet(),
) {
    @Volatile
    var value: RoleVoice = initial
        internal set
}

/**
 * T-116 P2-A1：角色声音快照的唯一写入口（纯 JVM，可单测）。
 *
 * 每个生成器会话自带一格快照，热切换时新角色先写进「待生效」的那一格，旧角色在加载期间读不到它；
 * 切换点只换生成器一个指针，参数、C2、驱动随之同时生效。用户在加载期间的调整按角色记进待生效的那一格，
 * 因此落地时天然以用户最后一次操作为准。写者（UI、加载、切换点）用一把短锁串行，驱动在锁外预建。
 */
internal class RoleVoiceBoard(
    /** C2 音域映射开着没有：关了，活力就不看角色的音域。 */
    private val rangeOn: () -> Boolean = { true },
    /** 按角色中心与快照键建一只新驱动；D1 关闭时返回 null。 */
    private val newDriver: (centerHz: Float, snapshotKey: String) -> AdaptiveFrameDriver?,
) {
    private val lock = Any()
    @Volatile private var active: RoleVoiceCell? = null
    private var pending: RoleVoiceCell? = null

    /** 当前生效角色的音域映射（报告用）。 */
    val activeRange: PitchRangeMapper.Config? get() = active?.value?.range

    /** 当前生效角色的整份取值（报告用）。 */
    val activeVoice: RoleVoice? get() = active?.value

    /** 当前生效角色的参数（报告用）。 */
    val activeParams: LiveVoiceParams? get() = active?.value?.params

    /** 冷启动：建好即生效。[roleRefHz] 是启动线程从角色目录读到的参考音高，读不到时用快照里的。 */
    fun start(roleKey: String, params: LiveVoiceParams, range: RoleRange?, roleRefHz: Float?, weights: Set<String> = emptySet()): RoleVoiceCell {
        val own = ownRange(roleKey, range, weights)
        val cell = RoleVoiceCell(roleKey, build(params, if (roleRefHz != null) own.copy(roleRefHz = roleRefHz) else own), weights)
        synchronized(lock) {
            active = cell
            pending = null
        }
        return cell
    }

    /** 热切换请求：新角色的快照先待生效，后来的请求取代先前的；当前角色不受影响。 */
    fun request(roleKey: String, params: LiveVoiceParams, range: RoleRange?, weights: Set<String> = emptySet()): RoleVoiceCell {
        val cell = RoleVoiceCell(roleKey, build(params, ownRange(roleKey, range, weights)), weights)
        synchronized(lock) { pending = cell }
        return cell
    }

    /**
     * 加载途中用户又选回当前角色：放弃待生效的快照，把恢复出的取值写回当前角色。
     * 当前生效的已经不是它（切换恰好先落地）时返回 false，由调用方按普通热切换处理。
     */
    fun returnToActive(roleKey: String, params: LiveVoiceParams, range: RoleRange?): Boolean {
        synchronized(lock) {
            val cell = active?.takeIf { it.roleKey == roleKey } ?: return false
            pending = null
            val now = cell.value
            cell.value = voice(cell.roleKey, params, now.range, now.driver, now.rangeRev, now.speakerHz)
        }
        if (range != null) updateRange(range)
        return true
    }

    /** 切换点（合成线程）：新生成器已发布，它的那一格从此就是当前角色。 */
    fun activate(cell: RoleVoiceCell) {
        synchronized(lock) {
            active = cell
            if (pending === cell) pending = null
        }
    }

    /** 用户调参：写给参数所属的角色（待生效优先）。已经不相干的角色返回 false；[roleKey] 为空时写给最近选中的角色。 */
    fun updateParams(roleKey: String?, params: LiveVoiceParams): Boolean = synchronized(lock) {
        val cell = cellFor(roleKey) ?: return false
        val now = cell.value
        cell.value = voice(cell.roleKey, params, now.range, now.driver, now.rangeRev, now.speakerHz)
        true
    }

    /**
     * 标签、参考音高或声纹变了：只更新它所属的角色；修订号更旧的忽略。
     * 中心与声纹都没变时沿用原驱动（不无故清 25 秒历史）。
     */
    fun updateRange(range: RoleRange): Boolean {
        val seen = synchronized(lock) { cellFor(range.roleKey)?.value } ?: return false
        val key = driverKey(range)
        val prebuilt = if (seen.driver?.snapshotKey == key) null else newDriver(center(range), key)
        synchronized(lock) {
            val cell = cellFor(range.roleKey) ?: return false
            val now = cell.value
            if (range.rev < now.rangeRev || !range.fits(cell.weights)) return false
            val driver = if (now.driver?.snapshotKey == key) now.driver else prebuilt ?: newDriver(center(range), key)
            cell.value = voice(cell.roleKey, now.params, range.config, driver, range.rev, range.speakerHz)
        }
        return true
    }

    private fun cellFor(roleKey: String?): RoleVoiceCell? =
        if (roleKey == null) pending ?: active
        else pending?.takeIf { it.roleKey == roleKey } ?: active?.takeIf { it.roleKey == roleKey }

    /** 别的角色、别的模型的音域快照一律不用。 */
    private fun ownRange(roleKey: String, range: RoleRange?, weights: Set<String>): RoleRange =
        range?.takeIf { it.roleKey == roleKey && it.fits(weights) } ?: RoleRange(roleKey)

    private fun build(params: LiveVoiceParams, range: RoleRange): RoleVoice =
        voice(range.roleKey, params, range.config, newDriver(center(range), driverKey(range)), range.rev, range.speakerHz)

    private fun voice(roleKey: String, params: LiveVoiceParams, range: PitchRangeMapper.Config?, driver: AdaptiveFrameDriver?, rev: Long, speakerHz: Float?): RoleVoice =
        RoleVoice(
            params, range, driver, rev, speakerHz,
            VitalityPlan.of(params.vitality, params.pitchShift, speakerHz, if (rangeOn()) range else null, params.prosody), roleKey,
        )

    private fun center(range: RoleRange): Float = RoleCenterPolicy.center(range.roleRefHz, range.config?.roleCenterHz)

    private fun driverKey(range: RoleRange): String = RoleCenterPolicy.snapshotKey(range.roleKey, center(range), range.profileRev)
}
