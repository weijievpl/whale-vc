/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.concurrent.atomic.AtomicLong

/** 特征线程算好、合成线程要用的一块。谁借走的谁还，还了别人才能写。 */
internal class FeatureSlot(frames: Int, width: Int) {
    /** 送进生成器的特征，[frames] × [width]。 */
    val phone = FloatArray(frames * width)
    /** 检索之前的样子，无声段保护要用；没有索引的音色用不上，也就不占内存。只在特征线程上用。 */
    val raw: FloatArray by lazy(LazyThreadSafetyMode.NONE) { FloatArray(frames * width) }
    val pitch = LongArray(frames)
    val pitchf = FloatArray(frames)

    private val holder = AtomicLong(FREE)

    fun take(block: Long): Boolean = holder.compareAndSet(FREE, block)

    /** 只认借走它的那一块：还两次、迟到的旧块来还，都不作数。返回还成了没有。 */
    fun giveBack(block: Long): Boolean = holder.compareAndSet(block, FREE)

    private companion object {
        const val FREE = Long.MIN_VALUE
    }
}

/**
 * T-216：特征线程交给合成线程的固定几个槽。以前每块新分配两份特征（768 维的一份 300 KiB），一秒三四次，全靠垃圾回收收拾。
 *
 * [lend] 只由特征线程调用；还由合成线程做，推理用完、连同出错和停机的路都要还。在途的块数本来就有上限，槽数和它一样多，
 * 正常不会不够；真不够时另开一份顶上，不等也不抢，只记一笔。
 */
internal class FeatureSlots(private val count: Int, private val frames: Int) {
    private var width = 0
    private var slots: Array<FeatureSlot> = emptyArray()

    /** 借出去几次、其中几次槽不够另开的。 */
    @Volatile var lent = 0L
        private set
    @Volatile var spilled = 0L
        private set

    /** 换到另一种特征宽度的音色时整套换新；还没用完的旧槽由借走它的块自己拿着，还了也不会再借出去。 */
    fun lend(block: Long, width: Int): FeatureSlot {
        if (width != this.width) {
            slots = Array(count) { FeatureSlot(frames, width) }
            this.width = width
        }
        lent++
        for (slot in slots) if (slot.take(block)) return slot
        spilled++
        return FeatureSlot(frames, width).also { it.take(block) }
    }

    fun describe(): String = "固定 $count 个槽，借出 $lent 次" + if (spilled > 0) "，不够另开 $spilled 次" else ""
}
