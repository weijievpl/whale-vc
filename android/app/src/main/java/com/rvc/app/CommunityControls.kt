/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.rememberWhaleHaptics
import top.yukonga.miuix.kmp.basic.Text

/** 社区广场搜索框右边的胶囊：写着现在搜哪家、怎么排，点开一起改。来源和排序选完马上生效，面板不收，方便接着改下一样。 */
@Composable
internal fun CommunityFilterButton(pick: PlazaPick, expanded: Boolean, onToggle: () -> Unit, onPick: (PlazaPick) -> Unit, onDismiss: () -> Unit) {
    FilterCapsule(
        label = pick.label,
        active = pick != PlazaPick(),
        expanded = expanded,
        stateDescription = "来源和排序：${pick.label}",
        onToggle = onToggle,
        onDismiss = onDismiss,
    ) {
        Column(Modifier.padding(vertical = 8.dp)) {
            val sources = listOf<CommunitySource?>(null) + CommunitySource.entries
            PanelTitle("来源")
            ChoiceChips(sources.map { it?.label ?: PlazaPick.ALL }, sources.indexOf(pick.source), onClickLabel = { "搜索来源换成「$it」" }) { onPick(pick.copy(source = sources[it])) }
            val sorts = ModelScopeCatalog.SortBy.entries
            PanelTitle("排序")
            ChoiceChips(sorts.map { it.label }, sorts.indexOf(pick.sort), onClickLabel = { "按「$it」排序" }) { onPick(pick.copy(sort = sorts[it])) }
            ChoiceSwitch(PlazaPick.HIDE, "标题写着加密的，和里面没有音色文件的", pick.onlyUsable) { onPick(pick.copy(onlyUsable = it)) }
        }
    }
}

@Composable
private fun PanelTitle(text: String) {
    Text(text, color = GlassPalette.Ink3, fontSize = WhaleType.Micro)
}

/** 收藏用的星：点一下收藏，再点一下取消。热区 48dp，只画一颗星，不带底。 */
@Composable
internal fun StarKey(starred: Boolean, name: String, onStar: () -> Unit) {
    val haptics = rememberWhaleHaptics()
    Box(
        Modifier.size(WhaleDialogPolicy.MIN_TOUCH_DP.dp)
            .toggleable(value = starred, role = Role.Checkbox) { on ->
                haptics.toggled(on)
                onStar()
            }
            .semantics { contentDescription = "收藏 $name" },
        contentAlignment = Alignment.Center,
    ) {
        WhaleGlyphIcon(if (starred) WhaleGlyph.STARRED else WhaleGlyph.STAR, tint = if (starred) GlassPalette.Primary else GlassPalette.Ink3, size = 20.dp)
    }
}

/** 从仓库详情去别的应用。都是人点了才去，鲸变自己不翻译、也不把内容发给谁。 */
internal object RepoLinks {
    /** 在浏览器里打开作者写的那一页。官网连不上、在用备用地址时，打开的也是备用地址。没有浏览器返回 false。 */
    fun openPage(context: Context, card: ModelScopeCatalog.ModelCard): Boolean = go(context, Intent(Intent.ACTION_VIEW, Uri.parse(pageOf(card, HuggingFaceCatalog.hosts.current))))

    /** 不认识的名字，用浏览器去搜一下。 */
    fun lookUp(context: Context, words: String): Boolean = go(context, Intent(Intent.ACTION_VIEW, Uri.parse(searchFor(words))))

    fun searchFor(words: String): String = "https://cn.bing.com/search?q=" + ModelScopeCatalog.encode(words)

    fun pageOf(card: ModelScopeCatalog.ModelCard, host: String): String =
        if (card.source == CommunitySource.HUGGINGFACE) HuggingFaceCatalog.onHost(card.modelUrl, host) else card.modelUrl

    /** 把简介交给手机里的翻译应用；没有专门的翻译应用，就让人自己挑一个能翻译的。 */
    fun translate(context: Context, text: String): Boolean {
        if (go(context, Intent(Intent.ACTION_TRANSLATE).putExtra(Intent.EXTRA_TEXT, text))) return true
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        return go(context, Intent.createChooser(share, "选一个能翻译的应用"))
    }

    private fun go(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
