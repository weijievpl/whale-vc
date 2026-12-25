/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 磁贴此刻的样子：亮不亮、第二行写什么（纯 JVM，可单测）。 */
internal data class TileFace(val on: Boolean, val words: String) {
    companion object {
        /**
         * [stopping]：刚在磁贴上点了停止。引擎收尾要零点几秒，这段时间一直写「正在停止」，
         * 不会先灭一下、又因为还没退完跳回「运行中」。
         */
        fun of(mode: EngineMode, engine: Boolean, inject: Boolean, stopping: Boolean = false): TileFace = when {
            (engine || inject) && (stopping || mode == EngineMode.STOPPING) -> TileFace(false, "正在停止…")
            engine && inject -> TileFace(true, "运行中 · 通道已开")
            engine -> TileFace(true, "运行中 · 试听")
            inject -> TileFace(true, "通道已开")
            mode == EngineMode.STARTING -> TileFace(true, "正在启动…")
            else -> TileFace(false, "点击开启变声")
        }
    }
}

/** 下拉控制中心里的快捷磁贴：加上了没有，没加怎么加。 */
internal object QuickTile {
    const val PREFERENCE_KEY = "quick_tile_added"
    val label: String get() = if (BuildConfig.DESIGN_BUILD) "鲸变 UI" else "鲸变变声"

    private val _added = MutableStateFlow(false)
    val added: StateFlow<Boolean> = _added.asStateFlow()

    fun load(context: Context) {
        _added.value = AppPrefs.main(context).getBoolean(PREFERENCE_KEY, false)
    }

    /** 磁贴被加上、移走，或者面板里已经看得见它时，由磁贴自己来记。 */
    fun note(context: Context, added: Boolean) {
        val prefs = AppPrefs.main(context)
        if (prefs.getBoolean(PREFERENCE_KEY, false) != added) prefs.edit().putBoolean(PREFERENCE_KEY, added).apply()
        _added.value = added
    }

    enum class Answer { ADDED, DECLINED, BY_HAND }

    /** 1000 起是「没问成」：没有这项服务、不在前台等，这时改为教用户自己加。 */
    private const val FIRST_ERROR_CODE = 1000

    /** 系统对「要不要加这个磁贴」的回答。用户没同意、直接关掉询问，都是自己的选择，不再多说一句。 */
    fun answerOf(code: Int): Answer = when {
        code == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
            code == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> Answer.ADDED
        code < FIRST_ERROR_CODE -> Answer.DECLINED
        else -> Answer.BY_HAND
    }

    /** Android 13 起可以由系统弹窗直接加；更早的版本只能自己去控制中心里拖。 */
    fun ask(context: Context, tell: (String) -> Unit) {
        val byHand = "在控制中心的编辑页里，把「${context.getString(R.string.app_name)}」拖上去就行"
        val bar = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) context.getSystemService(StatusBarManager::class.java) else null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || bar == null) return tell(byHand)
        runCatching {
            bar.requestAddTileService(
                ComponentName(context, WhaleVcTileService::class.java),
                label,
                Icon.createWithResource(context, R.drawable.ic_stat_whale),
                context.mainExecutor,
            ) { code ->
                when (answerOf(code)) {
                    Answer.ADDED -> {
                        note(context, added = true)
                        tell("快捷磁贴已添加，下拉控制中心就能用")
                    }
                    Answer.DECLINED -> Unit
                    Answer.BY_HAND -> tell(byHand)
                }
            }
        }.onFailure { tell(byHand) }
    }
}

/** 设置「悬浮与快捷」里的一行。加上以后只如实写「已添加」，不再可点。 */
@Composable
internal fun QuickTileRow(tell: (String) -> Unit) {
    val context = LocalContext.current
    val added by QuickTile.added.collectAsStateWithLifecycle()
    var asked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(context) { QuickTile.load(context) }
    WhaleRow(
        title = "控制中心快捷磁贴",
        value = if (added) "已添加" else "添加",
        note = when {
            added -> null
            asked -> "没弹出询问的话，在控制中心的编辑页里拖上去"
            else -> "下拉控制中心就能开始或停止变声"
        },
        onClick = if (added) null else ({ asked = true; QuickTile.ask(context, tell) }),
        onClickLabel = "添加到控制中心",
        last = true,
    )
}
