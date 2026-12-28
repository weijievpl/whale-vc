/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import android.content.SharedPreferences
import java.io.File

/**
 * 音高算法用哪个。用户选过就照用户的；没选过的按手机给默认：只有一两个大核的手机默认 FCPE，其余默认 RMVPE。
 *
 * T-187：HuBERT 和生成器已经要各占一个大核，两个大核的手机再每段多算一份 RMVPE，排不开；
 * 而且 FCPE 只有 15 MB，RMVPE 要 95 MB。RMVPE 随时能在开发者选项里换回来。
 */
internal object F0Choice {
    const val KEY = "f0_backend"
    const val RMVPE = "rmvpe"
    const val FCPE = "fcpe"
    private const val FEW_BIG_CORES = 2

    /** 存着的选择；没选过、或者存的不认识，返回 null。 */
    fun chosen(saved: String?): String? = saved?.lowercase()?.takeIf { it == RMVPE || it == FCPE }

    /** 这部手机的默认。[bigCores] 是 0（没读出来）时不猜，照旧用 RMVPE。 */
    fun default(bigCores: Int): String = if (bigCores in 1..FEW_BIG_CORES) FCPE else RMVPE

    fun preferred(saved: String?, bigCores: Int): String = chosen(saved) ?: default(bigCores)

    /** 要用的那个文件：想用 FCPE 但手机里只有 RMVPE，就用 RMVPE，不为它再叫人下载。 */
    fun needed(preferred: String, rmvpeReady: Boolean, fcpeReady: Boolean): NativeBaseModels.Kind =
        if (preferred == FCPE && (fcpeReady || !rmvpeReady)) NativeBaseModels.Kind.FCPE else NativeBaseModels.Kind.RMVPE

    /** 交给引擎的编号：用户点名要 FCPE 就照实交，缺文件时引擎会换回 RMVPE 并说一声；默认来的就悄悄用现成的那个。 */
    fun engineKind(saved: String?, bigCores: Int, rmvpeReady: Boolean, fcpeReady: Boolean): Int {
        val asked = chosen(saved)
        if (asked != null) return if (asked == FCPE) 1 else 0
        return if (needed(default(bigCores), rmvpeReady, fcpeReady) == NativeBaseModels.Kind.FCPE) 1 else 0
    }

    /** 这部手机有几个大核；开机以后不会变，只读一次。 */
    val bigCores: Int by lazy { CpuTopology.bigCoreIds(CpuTopology.readOnlineCores()).size }

    fun preferred(prefs: SharedPreferences): String = preferred(prefs.getString(KEY, null), bigCores)

    /** 开引擎时用；要翻文件，别在主线程上调。 */
    fun engineKind(prefs: SharedPreferences, filesDir: File, store: NativeModelStore = NativeModelStore()): Int = engineKind(
        prefs.getString(KEY, null), bigCores,
        rmvpeReady = store.resolveRmvpe(filesDir) != null, fcpeReady = store.resolveFcpe(filesDir) != null,
    )
}
