/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/** 全局提示的语义等级：决定图标、描边与停留时长。 */
enum class NoticeTone { INFO, SUCCESS, WARN, ERROR }

/**
 * 全局提示的分级与停留时长（纯 JVM，可单测；第一波 1a）。
 *
 * ViewModel 里有几十处直接写 `_notice.value = "…"` 的文案，这里按关键词就地分级，
 * 不必逐个改调用点：失败类优先，其次是需要用户动手的警告，再其次是成功，其余为信息。
 */
object NoticePolicy {
    const val INFO_MS = 2_500L
    const val SUCCESS_MS = 2_500L
    const val WARN_MS = 3_500L
    const val ERROR_MS = 5_000L

    /** 长文案的阅读时间：超出 [READ_FREE_CHARS] 个字后每字加 [READ_MS_PER_CHAR]，总时长封顶 [MAX_MS]。 */
    const val READ_FREE_CHARS = 18
    const val READ_MS_PER_CHAR = 60L
    const val MAX_MS = 7_000L

    private val ERROR_WORDS = listOf(
        "失败", "错误", "无法", "异常", "断开", "不可用", "未能", "损坏",
        "没能", "打不开", "连不上", "用不了", "装不下", "出错", "出了点问题",
    )
    private val WARN_WORDS = listOf(
        "请先", "请重新", "请稍后", "请稍等", "请等", "请前往", "请填写", "需要", "未就绪", "未找到", "不完整",
        "进行中", "取消", "无效", "取代", "仅支持", "占用",
    )
    private val SUCCESS_WORDS = listOf(
        "完成", "成功", "就绪", "已保存", "已更新", "已导入", "已切换", "已选择", "已启用", "已启动",
        "已恢复", "已清理", "已复制", "已安装", "已删除", "已校验",
    )

    fun classify(text: String): NoticeTone {
        val t = text.trim()
        return when {
            t.isEmpty() -> NoticeTone.INFO
            ERROR_WORDS.any { it in t } -> NoticeTone.ERROR
            WARN_WORDS.any { it in t } -> NoticeTone.WARN
            SUCCESS_WORDS.any { it in t } -> NoticeTone.SUCCESS
            else -> NoticeTone.INFO
        }
    }

    fun durationMs(tone: NoticeTone, textLength: Int): Long {
        val base = when (tone) {
            NoticeTone.INFO -> INFO_MS
            NoticeTone.SUCCESS -> SUCCESS_MS
            NoticeTone.WARN -> WARN_MS
            NoticeTone.ERROR -> ERROR_MS
        }
        val extra = (textLength - READ_FREE_CHARS).coerceAtLeast(0) * READ_MS_PER_CHAR
        return (base + extra).coerceAtMost(MAX_MS)
    }
}

/**
 * 顶部提示胶囊的几何（纯 JVM，可单测）。
 *
 * 胶囊在 `statusBarsPadding()` 之后再下移 [extraTopDp]：顶边一律落在收起态灵动岛
 * （贴挖孔时顶边 [ISLAND_TOP_DP]、估算高度 [ISLAND_HEIGHT_DP]，与 FloatingIslandHost 同值）之下，
 * 再留 [GAP_DP]，两个胶囊不会在挖孔附近视觉撞车。
 */
object NoticeGeometry {
    const val ISLAND_TOP_DP = 6f
    const val ISLAND_HEIGHT_DP = 40f
    const val GAP_DP = 8f

    const val SIDE_DP = 24f
    const val MAX_WIDTH_DP = 520f
    const val MIN_HEIGHT_DP = 40f
    const val CORNER_DP = 20f
    const val GLYPH_DP = 22f

    /** 进场：从上方 [ENTER_RISE_DP] 处、[ENTER_SCALE] 倍落下；上滑超过 [SWIPE_DISMISS_DP] 松手即关闭。 */
    const val ENTER_RISE_DP = 14f
    const val ENTER_SCALE = 0.96f
    const val SWIPE_DISMISS_DP = 24f
    const val SWIPE_MAX_DP = 96f

    fun islandBottomDp(): Float = ISLAND_TOP_DP + ISLAND_HEIGHT_DP

    fun extraTopDp(statusBarTopDp: Float): Float =
        (islandBottomDp() - statusBarTopDp.coerceAtLeast(0f)).coerceAtLeast(0f) + GAP_DP
}
