package com.rvc.app

import androidx.compose.runtime.Composable

// 【第四波 8b】旧版模型页专用的广场网格 / 子标签 / 下载横幅 / 角色菜单等已随旧版模型页删除，
// 本文件只保留音色库仍在使用的紧凑操作胶囊。

/** 顶栏紧凑操作胶囊（如「刷新」「返回」「音色参数」）。 */
@Composable
internal fun ModelActionPill(
    text: String,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    // 【第四波 7a】可见 36dp 紧凑胶囊，触控热区补足到 48dp（旧版只有约 28dp）。
    val shape = if (GlassPalette.skin == "eng") WhaleRadius.Small else GlassPalette.PillShape
    WhaleButton(
        text,
        onClick,
        tier = WhaleButtonTier.SMALL,
        style = if (accent) WhaleButtonStyle.TONAL else WhaleButtonStyle.SECONDARY,
        shape = shape,
    )
}
