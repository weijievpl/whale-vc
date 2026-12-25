/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** 魔搭搜索已经拿到的结果，一页一页往后接（纯 JVM）。 */
data class CommunityPage(
    val cards: List<ModelScopeCatalog.ModelCard> = emptyList(),
    /** 已经拿到第几页，0 是还没搜。 */
    val page: Int = 0,
    /** 一共搜到多少个；对方没说时为 null。 */
    val total: Long? = null,
    val more: Boolean = false,
) {
    /**
     * 接上下一页。翻页期间榜单会变，同一个仓库可能又出现一次，只留先来的。
     * 这一页没读懂（[ModelScopeCatalog.SearchResult.failed]）时不该调用：那不是到底了，可以再试。
     */
    fun plus(result: ModelScopeCatalog.SearchResult, pageSize: Int = ModelHubNetwork.SEARCH_PAGE_SIZE): CommunityPage {
        val now = page + 1
        val all = result.total ?: total
        return CommunityPage(
            cards = (cards + result.models).distinctBy { it.repoId },
            page = now,
            total = all,
            more = result.received > 0 && now < LAST_PAGE && if (all != null) now.toLong() * pageSize < all else result.received >= pageSize,
        )
    }

    companion object {
        /** [ModelScopeCatalog.searchRequest] 收的最大页码。 */
        const val LAST_PAGE = 10_000
    }
}

/** 魔搭卡片上的几行字（纯 JVM）。对方没给的就不写，不拿 0 充数。 */
internal object CommunityCardText {
    fun count(n: Long): String = when {
        n < 10_000L -> n.toString()
        else -> String.format(Locale.ROOT, "%.1f", n / 1_000 / 10.0).removeSuffix(".0") + " 万"
    }

    fun stats(card: ModelScopeCatalog.ModelCard): String =
        listOfNotNull(card.downloads?.let { "下载 ${count(it)}" }, card.likes?.let { "收藏 ${count(it)}" }).joinToString(" · ").ifEmpty { "没有下载数据" }

    fun updated(card: ModelScopeCatalog.ModelCard, zone: ZoneId = ZoneId.systemDefault()): String =
        card.updatedAtSec?.let { "${Instant.ofEpochSecond(it).atZone(zone).toLocalDate()} 更新" } ?: "更新时间没写明"

    fun license(card: ModelScopeCatalog.ModelCard): String {
        val said = card.license?.trim().orEmpty()
        return "许可：" + when {
            said.isEmpty() -> "没写明，请自己确认"
            said.equals("other", ignoreCase = true) -> "其他，见仓库说明"
            else -> said
        }
    }
}
