/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape

/**
 * 能点的范围比看得见的胶囊大的时候用：胶囊约 32dp 高，手指按的地方要补到 48dp。
 *
 * 外层只管接手指，写成 `clickable(interactionSource = press, indication = null, …)`；按下去变深的那一层画在里面，
 * 由这里裁成胶囊的形状。直接画在外层的话，胶囊外面会露出一块深色的方框。
 */
@Composable
internal fun Modifier.pressMark(press: InteractionSource, shape: Shape): Modifier = clip(shape).indication(press, LocalIndication.current)
