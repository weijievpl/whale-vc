package com.rvc.app

import androidx.compose.runtime.Composable
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * 模型页入口：转发到真实数据的音色库 [GlassRealModelScreen]。
 * 【第四波 8b】旧版轮播 + 四滑块模型页（约 1100 行）及其专用的
 * 角色菜单 / 声音调校弹窗、广场网格等死代码已删除；音色库的全部真实能力都在 GlassRealModelScreen。
 */
@Composable
fun GlassModelScreen(
    contentPadding: androidx.compose.foundation.layout.PaddingValues,
    onGoBus: () -> Unit = {},
    onGoVmic: () -> Unit = {},
    vm: RvcViewModel = viewModel(),
) = GlassRealModelScreen(contentPadding, onGoBus, vm, onGoVmic)
