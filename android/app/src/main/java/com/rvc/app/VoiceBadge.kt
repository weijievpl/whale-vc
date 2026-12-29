/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Locale

/**
 * 社区仓库的徽章和单条音色的声纹环该是什么样（纯 JVM，可单测）。
 *
 * 没有头像的仓库都是一圈细渐变环，底下透着淡淡的同色，里面几根按名字算出来的声纹；是哪一类声音只看环的颜色。
 * 不画人脸、不冒充角色图。颜色用的是强调色带上的位置（0..1），真正的颜色由 [GlassPalette.badgeTone] 给出。
 */
internal object VoiceBadgePolicy {
    /** 一个仓库主要是哪一类。[at] 是这一类在色带上的位置。 */
    enum class Kind(val at: Float) {
        /** 里面不止一种声音。 */
        SET(.09f),

        /** 唱歌、虚拟歌姬。 */
        SONG(.72f),
        FEMALE(.90f),
        MALE(.58f),
    }

    /** 渐变的另一头在色带上再走这么远。 */
    const val SPREAD = .07f

    private val SETS = Regex("合集|合辑|整合|大全|全角色|多角色|(?<![a-z])(?:collections?|packs?|bundle|(?<!blue[ _.-])archive|models|voices)(?![a-z])", RegexOption.IGNORE_CASE)

    /** 说明不了是哪一类时为 null，环的颜色就全按名字算。[labels] 是 [CommunityWords.labels] 认出来的类别。 */
    fun kindOf(title: String, labels: Collection<String>): Kind? = when {
        SETS.containsMatchIn(voiceDisplayName(title)) || ("女声" in labels && "男声" in labels) -> Kind.SET
        "唱歌" in labels || CommunityWords.DIVA in labels -> Kind.SONG
        "女声" in labels -> Kind.FEMALE
        "男声" in labels -> Kind.MALE
        else -> null
    }

    fun kindOf(card: ModelScopeCatalog.ModelCard): Kind? = kindOf("${card.name} ${card.displayName.orEmpty()}", CommunityWords.labels(card))

    /** 常见作品固定用这几种颜色，尽量贴近大家的印象；没列在这里的按名字取一个，每次都一样。 */
    internal val THEMES = mapOf(
        "原神" to .47f, "崩坏：星穹铁道" to .70f, "崩坏3" to .60f, "鸣潮" to .43f, "绝区零" to .13f, "明日方舟" to .54f,
        "蔚蓝档案" to .51f, "碧蓝航线" to .57f, "赛马娘" to .92f, "我的世界" to .33f, "宝可梦" to .20f, "英雄联盟" to .17f,
    )

    /** 作品在色带上的位置。 */
    fun themeOf(work: String): Float = THEMES[work] ?: spot(work, salt = 1)

    /** 名字算出来的位置：同一个名字到哪都一样。大小写和前后空格不算不同。 */
    fun spot(name: String, salt: Int = 0): Float {
        var hash = name.trim().lowercase(Locale.ROOT).hashCode() + salt * 7919
        hash = (hash xor (hash ushr 16)) * -2_048_144_789
        hash = (hash xor (hash ushr 13)) * -1_028_477_387
        return ((hash xor (hash ushr 16)) ushr 8) / 16_777_216f
    }

    /** 一条音色的记号。 */
    data class Seal(
        /** 环或底色从色带上的这里开始，到 [until] 为止。 */
        val at: Float,
        val until: Float,
        /** 出自认得出的作品：整块铺作品的颜色；不是的只有一圈自己的渐变环。 */
        val filled: Boolean,
    )

    /** [work] 是认出来的作品，没有就是原创或说不清出处的声音，颜色和环都按 [name] 算，几乎不会重样。 */
    fun sealOf(name: String, work: String?): Seal {
        if (work != null) return themeOf(work).let { Seal(it, it + SPREAD, filled = true) }
        val at = spot(name)
        return Seal(at, at + .16f + spot(name, salt = 2) * .22f, filled = false)
    }

    /** 同一类的仓库，环从这一类颜色的左右各这么远开始：看得出是一类，又不是一模一样。 */
    const val SWAY = .025f

    /** 没有头像的仓库：说得清是哪一类声音的，环就是那一类的颜色；说不清的按仓库名算。 */
    fun sealOf(card: ModelScopeCatalog.ModelCard): Seal {
        val kind = kindOf(card) ?: return sealOf(card.name, work = null)
        val at = kind.at + (spot(card.name) * 2f - 1f) * SWAY
        return Seal(at, at + .10f + spot(card.name, salt = 2) * .08f, filled = false)
    }

    /** 标题下面那排标签里写着的作品；没有写作品的为 null。 */
    fun workOf(title: VoiceTitle): String? = title.tags.firstOrNull { CharacterNames.isWork(it.text) }?.text
}

/** 没有头像的作者：一圈细渐变环，颜色说明这个仓库是哪一类声音，里面是按仓库名算出来的声纹。旁边都写着字，这里不重复朗读。 */
@Composable
internal fun RepoBadge(card: ModelScopeCatalog.ModelCard, side: Dp) = SealMark(card.name, remember(card) { VoiceBadgePolicy.sealOf(card) }, side)

/** 仓库里的一条音色：作品的颜色作底，或者自己独有的一圈渐变环；里面都是按名字算出来的几根声纹。 */
@Composable
internal fun VoiceSeal(name: String, work: String?, side: Dp) = SealMark(name, remember(name, work) { VoiceBadgePolicy.sealOf(name, work) }, side)

@Composable
private fun SealMark(name: String, seal: VoiceBadgePolicy.Seal, side: Dp) {
    val top = GlassPalette.badgeTone(seal.at)
    val foot = GlassPalette.badgeTone(seal.until, deep = seal.filled)
    val look = SealLook(name, top, foot, if (seal.filled) GlassPalette.badgeInk() else GlassPalette.Ink2, GlassPalette.badgeRim(), seal.filled)
    Spacer(Modifier.size(side).clip(CircleShape).drawCached(look, SealDraw))
}

private data class SealLook(val name: String, val top: Color, val foot: Color, val ink: Color, val rim: Color, val filled: Boolean)

private const val SEAL_BARS = 5

private val SealDraw: CacheDrawScope.(SealLook) -> DrawResult = { look ->
    val side = size.minDimension
    val slope = Brush.linearGradient(listOf(look.top, look.foot), start = Offset.Zero, end = Offset(size.width, size.height))
    // 首尾同色，环上看不出接缝。
    val turn = Brush.sweepGradient(listOf(look.top, look.foot, look.top))
    val soft = Brush.linearGradient(listOf(look.top.copy(alpha = .16f), look.foot.copy(alpha = .10f)))
    val edge = Brush.verticalGradient(listOf(look.rim, look.rim.copy(alpha = 0f)))
    val thin = Stroke(2.dp.toPx())
    val ring = Stroke(5.dp.toPx())
    val bars = VoiceWave.bars(look.name, SEAL_BARS)
    val step = side * .44f / (SEAL_BARS - 1)
    onDrawBehind {
        drawRect(if (look.filled) slope else soft)
        if (look.filled) drawCircle(edge, style = thin) else drawCircle(turn, style = ring)
        val left = (size.width - step * (SEAL_BARS - 1)) / 2f
        for (i in 0 until SEAL_BARS) {
            val half = side * .20f * bars[i].coerceAtLeast(.25f)
            val x = left + step * i
            drawLine(look.ink, Offset(x, size.height / 2f - half), Offset(x, size.height / 2f + half), step * .42f, cap = StrokeCap.Round)
        }
    }
}
