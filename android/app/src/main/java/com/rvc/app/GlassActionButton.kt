/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * 紧凑次要按钮。T-111 起只是 [WhaleButton] 的 SMALL 档（可见 36dp、触控 48dp）：
 * 设置页不再另画一套高度、圆角与描边都不同的胶囊。
 */
@Composable
fun GlassSmallActionButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    WhaleButton(text, onClick, modifier, tier = WhaleButtonTier.SMALL, style = WhaleButtonStyle.SECONDARY)
}

/** 整行按钮：尺寸与弹窗底部按钮一致（可见 44dp、触控 48dp）；一屏最多一个 primary。 */
@Composable
fun GlassActionButton(text: String, onClick: () -> Unit, primary: Boolean = false, modifier: Modifier = Modifier) {
    WhaleButton(
        text,
        onClick,
        modifier.fillMaxWidth(),
        tier = WhaleButtonTier.MEDIUM,
        style = if (primary) WhaleButtonStyle.PRIMARY else WhaleButtonStyle.SECONDARY,
    )
}
