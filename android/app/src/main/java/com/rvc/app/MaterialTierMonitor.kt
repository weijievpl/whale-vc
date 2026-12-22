/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn

/**
 * T-121 材质档要看的系统状态：手机配置读一次，省电模式跟着系统的开关走。
 * 界面可见时才监听，不轮询，也不需要任何权限。
 */
internal object MaterialTierMonitor {
    /** 小米 / 红米 / POCO 的省电开关还会记在这一项里（1 = 开着），标准状态不一定同步。读不到就当没开。 */
    private const val XIAOMI_POWER_SAVER = "POWER_SAVE_MODE_OPEN"
    private val xiaomi: Boolean get() = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)

    fun device(context: Context): MaterialDevice = MaterialDevice(
        lowRam = context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true,
        ramMb = runCatching { Os.sysconf(OsConstants._SC_PHYS_PAGES) * Os.sysconf(OsConstants._SC_PAGESIZE) / (1024L * 1024L) }.getOrDefault(0L),
        cores = Runtime.getRuntime().availableProcessors(),
        sdk = Build.VERSION.SDK_INT,
        performanceClass = if (Build.VERSION.SDK_INT >= 31) Build.VERSION.MEDIA_PERFORMANCE_CLASS else 0,
        soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.orEmpty() else "",
    )

    fun powerSaverOn(context: Context): Boolean {
        val standard = runCatching { context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true }.getOrDefault(false)
        if (standard || !xiaomi) return standard
        return runCatching { Settings.System.getInt(context.contentResolver, XIAOMI_POWER_SAVER, 0) == 1 }.getOrDefault(false)
    }

    /** 先报一次现状，之后系统的开关一变就报；停止收集时两处监听都注销。 */
    fun powerSaver(context: Context): Flow<Boolean> = callbackFlow {
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                trySend(powerSaverOn(app))
            }
        }
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                trySend(powerSaverOn(app))
            }
        }
        runCatching {
            ContextCompat.registerReceiver(app, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        if (xiaomi) runCatching { app.contentResolver.registerContentObserver(Settings.System.getUriFor(XIAOMI_POWER_SAVER), false, observer) }
        trySend(powerSaverOn(app))
        awaitClose {
            runCatching { app.unregisterReceiver(receiver) }
            runCatching { app.contentResolver.unregisterContentObserver(observer) }
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
}
