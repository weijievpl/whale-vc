/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rvc.app.ui.design.WhaleTokens
import top.yukonga.miuix.kmp.basic.Text

/*
 * v0.9.0 旗舰 UI · 磨砂玻璃微胶囊 + 音频面板分区子卡
 *
 * 为什么单独立一个文件：
 *   1. AudioExperiencePanel 与 GlassRackScreen 都要用同一套胶囊语言，不能各写一份
 *      （各写一份就会漂移成两种圆角/两种描边，正是本轮要消灭的"丑白按钮"来源）；
 *   2. 视觉参数必须能被纯 JVM 单测钉住。Compose 的 Color/dp 在无 Android 的
 *      JVM 单测里不可断言，所以真正的数值放进 [GlassCapsulePolicy] /
 *      [AudioPanelTokens] 两个纯 Kotlin 对象，Composable 只做"读令牌 → 画"。
 *      这样 `UiTokenAndPresetTest` 断言的就是 UI 真正使用的那份常量，不是影子副本。
 *
 * 令牌来源（任务书 PR #77 §交付1.1）：
 *   · 未选态：GlassPalette.wellBackground() 底色 + 0.8dp GlassPalette.wellBorder() 描边
 *   · 选中态：GlassPalette.Primary.copy(alpha = 0.16f) 底色 + 1dp 柔和主色描边 + PrimaryInk 字色（与分类筛选胶囊同一套）
 *   · 组标题 13.5sp Bold / 副说明 11sp（上屏时并入 7 级字阶，标题实际 14sp）；组距 10dp / 组内距 8dp / 卡片内边距 14dp（T-225 收过一档）
 *   · 胶囊可视高度 32dp、排版占 40dp、触控热区 48dp；等分一行时底色铺满自己的格子，不再只画文字那么宽
 */

/** 音频面板的功能块（T-224：原来那张声纹标定拆成四张）。枚举而不是散落字符串：漏一个/重名一个，单测立刻红。 */
internal enum class AudioCardKey { SOUNDBOARD, DENOISE, MY_PITCH, VITALITY, OWNER_GATE, MINE_MORE, VINYL, SYSTEM_PLAYER }

/** 纯视觉常量：无 Compose 依赖，可直接在 JVM 单测里断言。 */
internal object AudioPanelTokens {
    /** 组标题字号的任务书原值（单测锁定）。半档不直接上屏：渲染时经 [WhaleTokens.Type.snap] 收敛到 14sp。 */
    const val GroupTitleSp = 13.5f
    /** 组副说明字号：角标档 11sp。 */
    const val GroupHintSp = WhaleTokens.Type.micro
    /** 组与组之间（子卡之间）的呼吸感间距：阶段 2-3 起与机架 / 模型库卡片间距一致（10dp）。 */
    const val GroupGapDp = 10
    /** 组内控件之间的间距。 */
    const val InnerGapDp = 8
    /** 子卡内边距：与总线 / 机架 / 设置的卡片同一条左边线（14dp）。 */
    const val CardPaddingDp = 14

    /** 一张子卡的纯数据描述（标题 + 一句人话副说明）。 */
    data class Card(val key: AudioCardKey, val title: String, val hint: String)

    /** 所有功能块，顺序即渲染顺序。 */
    val cards: List<Card> = listOf(
        // 【去 AI 味 G3】标题与说明只讲用户能感知的效果，不再写库名 / 采样率 / 回退策略。
        Card(AudioCardKey.SOUNDBOARD, "音效板", "点一下播放；变声时会混进你的声音里"),
        Card(AudioCardKey.DENOISE, "降噪与环境音", "压住底噪，说完话收干净，也能留一点环境音"),
        Card(AudioCardKey.MY_PITCH, "我的音高", "录一次就够，换哪个音色都按它给建议。只存统计数字，不留录音"),
        Card(AudioCardKey.VITALITY, "免夹嗓 · 语调活力", "用平常的声音说话。选一档会一起换起伏、共振峰和机架，关闭就还原"),
        Card(AudioCardKey.OWNER_GATE, "防串麦", "旁人说话时把他们压低"),
        Card(AudioCardKey.MINE_MORE, "更多", "参考音高、跟随音色音域、手选目标音高、导入参考音"),
        Card(AudioCardKey.VINYL, "伴奏", "跟着变声一起播放，音量单独调"),
        Card(AudioCardKey.SYSTEM_PLAYER, "系统播放器联动", "允许读取通知后，能在这里切歌"),
    )

    fun card(key: AudioCardKey): Card = cards.first { it.key == key }
}

/** 胶囊视觉策略：纯函数 + 常量，Composable 与单测共用同一份口径。 */
internal object GlassCapsulePolicy {
    /** 选中态主色底 alpha（任务书：Primary.copy(alpha = 0.16f)）。 */
    const val SelectedFillAlpha = 0.16f
    /** 选中态描边宽度。 */
    const val SelectedBorderDp = 1.0f
    /** 未选态描边宽度。 */
    const val UnselectedBorderDp = 0.8f
    /** 禁用态文字/内容 alpha。 */
    const val DisabledContentAlpha = 0.38f
    /** 禁用态底色相对未选态的 alpha 倍率（未选态底色本身自带 alpha，故用倍率而非绝对值）。 */
    const val DisabledFillScale = 0.55f
    /** 胶囊可视高度（"微"胶囊，保持紧凑）。 */
    const val VisualHeightDp = 32f
    /** 排版里占的高度；热区由 Compose 补到 48dp，见 [WhaleDialogPolicy.SLOT_DP]。 */
    const val SlotHeightDp = WhaleDialogPolicy.SLOT_DP
    /** 左右内边距与弹窗里的 32dp 小按钮一致（[WhaleButtonTier.SMALL]），360dp 宽时三个一行放得下。 */
    const val HorizontalPaddingDp = 12f
    /** 胶囊文字字号：说明档 12sp，与 32dp 小按钮一致（原 12.5sp 半档并入字阶）。 */
    const val LabelSp = WhaleTokens.Type.caption

    /**
     * 底色 alpha。
     *
     * 未选态返回 1f：因为 [GlassPalette.wellBackground] 本身就是带 alpha 的槽底色，
     * 再乘一次会把浅色模式压到几乎透明（老板反馈的"玻璃看不出来"）。
     */
    fun fillAlpha(selected: Boolean, enabled: Boolean): Float = when {
        !enabled -> DisabledFillScale
        selected -> SelectedFillAlpha
        else -> 1f
    }

    /** 描边宽度：选中 1dp，未选 0.8dp。 */
    fun borderDp(selected: Boolean): Float = if (selected) SelectedBorderDp else UnselectedBorderDp

    /** 文字 alpha：只有禁用态才压暗，选中态靠主色而非透明度区分。 */
    fun contentAlpha(enabled: Boolean): Float = if (enabled) 1f else DisabledContentAlpha

    /** TalkBack 朗读的状态描述（选中态不写进按钮文字，避免读屏重复念"选中"）。 */
    fun stateDescription(selected: Boolean): String = if (selected) "已选中" else "未选中"

    /** 禁用胶囊不得响应点击。 */
    fun handlesClick(enabled: Boolean): Boolean = enabled
}

/**
 * 磨砂玻璃微胶囊（动作型）。
 *
 * @param enabled false 时：不响应点击、文字压暗到 0.38、读屏朗读"已禁用"。
 */
@Composable
fun GlassMicroCapsule(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    GlassCapsuleBase(
        text = text,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        selectable = false,
        selected = false,
    )
}

/**
 * 磨砂玻璃微胶囊（选择型）。
 *
 * 选中态只改视觉 + `selected` 语义，不改按钮文字——文字里塞"· 选中"会让读屏
 * 把状态念两遍，而且换语言就废。
 */
@Composable
fun GlassSelectableCapsule(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    GlassCapsuleBase(
        text = text,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        selectable = true,
        selected = selected,
    )
}

@Composable
private fun GlassCapsuleBase(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    selectable: Boolean,
    selected: Boolean,
) {
    val isSelected = selectable && selected
    val well = GlassPalette.wellBackground()
    val fill = when {
        !enabled -> well.copy(alpha = well.alpha * GlassCapsulePolicy.DisabledFillScale)
        isSelected && GlassPalette.layeredGlass() -> GlassPalette.filterChipSelectedBg()
        isSelected -> GlassPalette.Primary.copy(alpha = GlassCapsulePolicy.fillAlpha(true, true))
        else -> well
    }
    val stroke = if (isSelected) GlassPalette.filterChipSelectedRim() else GlassPalette.wellBorder()
    val label = when {
        !enabled -> GlassPalette.Ink.copy(alpha = GlassCapsulePolicy.DisabledContentAlpha)
        isSelected -> GlassPalette.filterChipSelectedInk()
        else -> GlassPalette.Ink
    }
    val press = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .heightIn(min = GlassCapsulePolicy.SlotHeightDp.dp)
            .clickable(
                interactionSource = press,
                indication = null,
                enabled = GlassCapsulePolicy.handlesClick(enabled),
                role = Role.Button,
                onClick = onClick,
            )
            .semantics {
                role = Role.Button
                if (!enabled) disabled()
                if (selectable) {
                    this.selected = isSelected
                    stateDescription = GlassCapsulePolicy.stateDescription(isSelected)
                }
            },
        // 【T-111】把外层的最小宽度传进来：调用方用 weight 等分时，底色与描边铺满整格，左右边缘才对得齐。
        propagateMinConstraints = true,
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .requiredHeightIn(min = GlassCapsulePolicy.VisualHeightDp.dp)
                .pressMark(press, GlassPalette.PillShape)
                .background(fill)
                .border(
                    width = GlassCapsulePolicy.borderDp(isSelected).dp,
                    color = stroke,
                    shape = GlassPalette.PillShape,
                )
                .padding(horizontal = GlassCapsulePolicy.HorizontalPaddingDp.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                fontSize = GlassCapsulePolicy.LabelSp.sp,
                color = label,
                style = WhaleType.Tabular,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 音频面板的磨砂玻璃分区子卡：统一标题层级 + 统一组内距。
 *
 * 标题/副说明字号与间距全部取自 [AudioPanelTokens]，改一处即全应用同步，
 * 且被 `UiTokenAndPresetTest` 钉住。[action] 是标题右侧的一个轻量动作；没有 [content] 时卡片只有标题这一行。
 */
@Composable
internal fun AudioGlassCard(
    key: AudioCardKey,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
    /** 会变的一行状态，代替固定的那句说明。 */
    hint: String = AudioPanelTokens.card(key).hint,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val card = AudioPanelTokens.card(key)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .whaleGroupSurface()
            .padding(AudioPanelTokens.CardPaddingDp.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AudioPanelTokens.InnerGapDp.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = card.title,
                    modifier = Modifier.semantics { heading() },
                    fontSize = WhaleTokens.Type.snap(AudioPanelTokens.GroupTitleSp).sp,
                    color = GlassPalette.Ink,
                    fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
                )
                Text(
                    text = hint,
                    fontSize = AudioPanelTokens.GroupHintSp.sp,
                    color = GlassPalette.Ink2,
                    maxLines = 2,
                )
            }
            action?.invoke()
        }
        if (content != null) {
            Spacer(Modifier.height(AudioPanelTokens.InnerGapDp.dp))
            Column(verticalArrangement = Arrangement.spacedBy(AudioPanelTokens.InnerGapDp.dp), content = content)
        }
    }
}
