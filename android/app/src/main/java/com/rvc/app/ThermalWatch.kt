/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import android.os.PowerManager
import java.util.concurrent.Executor

/** T-142：变声期间听系统报的热状态。登记时会立刻收到一次现在的值；收到就直接转出去，不另开线程。 */
internal class ThermalWatch private constructor(
    private val power: PowerManager,
    private val listener: PowerManager.OnThermalStatusChangedListener,
) : AutoCloseable {
    override fun close() {
        runCatching { power.removeThermalStatusListener(listener) }
    }

    companion object {
        /** 有的系统不给热状态：返回 null，只看处理用时。 */
        fun open(context: Context, onStatus: (Int) -> Unit): ThermalWatch? = runCatching {
            val power = checkNotNull(context.applicationContext.getSystemService(PowerManager::class.java))
            val listener = PowerManager.OnThermalStatusChangedListener { onStatus(it) }
            power.addThermalStatusListener(Executor { it.run() }, listener)
            ThermalWatch(power, listener)
        }.getOrNull()
    }
}
