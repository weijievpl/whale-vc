package com.rvc.app
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog

/**
 * 变声页（v0.2.8 重构）—— 从"滑块堆"改成"模型卡片列表"。
 *
 * 用户需求原话：
 *   「我们要弄就弄简单点，把这个页面去掉好了，弄成模型界面」
 *   「我们以后也要看其他模型都是内置的」
 *   「每个模型都有一个内置的，就是已经设置好的调试吧」
 *   「让更多人适配那个模型而不是手动调」
 *
 * 设计：
 *   · 主界面就是**模型卡片列表** —— 点一下直接生效，不需要调任何东西
 *   · 每张卡片显示：模型名、当前预设来源（内置/已适配/已手动）、四个参数的小字
 *   · 参数滑块**折叠**在"高级"里 —— 给愿意折腾的人，默认看不到
 *   · 卡片上直接有「按我的声音调校」按钮 —— 3 分钟录音 → 自动算参数
 */
@Composable
fun VoiceScreen(
    contentPadding: PaddingValues,
    vm: RvcViewModel = viewModel(),
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    val halActive by vm.halActive.collectAsStateWithLifecycle()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val currentRoleId by vm.currentRoleId.collectAsStateWithLifecycle()
    val notice by vm.notice.collectAsStateWithLifecycle()

    val key by vm.debugKey.collectAsStateWithLifecycle()
    val rms by vm.debugRms.collectAsStateWithLifecycle()
    val idx by vm.debugIdx.collectAsStateWithLifecycle()
    val prot by vm.debugProt.collectAsStateWithLifecycle()

    // 高级面板展开状态（默认收起 —— 这是"简单点"的核心）
    var showAdvanced by remember { mutableStateOf(false) }
    // 调校对话框
    var showProfile by remember { mutableStateOf(false) }
    // 【v0.3.6】调校目标：点哪张卡就是哪个模型（旧版错用 currentRoleId）
    var profileTargetId by remember { mutableStateOf<String?>(null) }

    LazyColumn(contentPadding = contentPadding) {
        // ---------- 顶部：状态 ----------
        item(key = "status") {
            Card(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .background(
                                    if (halActive) UiPalette.Ok else UiPalette.Idle,
                                    CircleShape
                                )
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (halActive) "变声运行中" else "变声已停止",
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    if (notice != null) {
                        Text(
                            notice ?: "",
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }
        }

        // ---------- 模型列表（主体） ----------
        item(key = "title") {
            Text(
                "选择模型",
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }

        if (roles.isEmpty()) {
            item(key = "empty") {
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("还没有可用的模型", fontWeight = FontWeight.Medium)
                        Text(
                            "把模型目录放到 /sdcard/models/<名字>/ 下" +
                                "（需要 hutao.onnx / rmvpe.onnx / contentvec_10240.onnx）",
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }
        } else {
            items(roles, key = { it.modelId }) { role ->
                val selected = role.modelId == currentRoleId
                val preset = remember(role.modelId) {
                    PresetStore.resolve(ctx, role.modelId)
                }
                val sourceLabel = when {
                    PresetStore.hasUser(ctx, role.modelId) -> "已手动调校"
                    PresetStore.hasAuto(ctx, role.modelId) -> "已按你的声音适配"
                    else -> "内置预设"
                }
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp)
                        // 选中态加一圈主色描边：一眼能看出"现在用的是哪个"，
                        // 不用去读那小字"使用中"。
                        .then(
                            if (selected) Modifier.border(
                                width = 2.dp,
                                color = UiPalette.Accent,
                                shape = RoundedCornerShape(16.dp),
                            ) else Modifier
                        ),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // 角色头像：模型目录里放 avatar.png/cover.jpg 就会显示；
                            // 没放则用名字首字的渐变色块（不再是一行纯文字）。
                            RoleAvatarView(name = role.name, dir = role.dir)
                            Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                                Text(
                                    role.name,
                                    fontWeight = if (selected) FontWeight.Bold
                                                 else FontWeight.Medium,
                                )
                                Text(
                                    "$sourceLabel · key ${preset.key} · " +
                                        "idx ${"%.2f".format(preset.idx)} · " +
                                        "rms ${"%.2f".format(preset.rms)}",
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(top = 3.dp),
                                )
                            }
                            if (selected) {
                                Text(
                                    "使用中",
                                    fontSize = 11.sp,
                                    color = UiPalette.Ok,
                                )
                            }
                        }
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            TextButton(
                                text = if (selected) "已选中" else "用这个",
                                onClick = {
                                    // 切换模型时把该模型自己的预设灌进引擎参数
                                    val p = PresetStore.resolve(ctx, role.modelId)
                                    vm.setDebugKey(p.key.toString())
                                    vm.setDebugRms(p.rms.toString())
                                    vm.setDebugIdx(p.idx.toString())
                                    vm.setDebugProt(p.prot.toString())
                                    vm.setCurrentRole(role.modelId)
                                },
                            )
                            Spacer(Modifier.width(8.dp))
                            TextButton(
                                text = "按我的声音调校",
                                // 【v0.3.6 修：调校对象错位】
                                // 旧实现只写 showProfile = true，而对话框内部用的是
                                // currentRoleId —— 也就是说：用户点"胡桃"卡片上的
                                // 调校按钮，实际调的是"当前已选中"的那个模型。
                                // 如果两者不同，用户会以为调了 A，结果调的是 B，
                                // 而且调完还自动选中了 B，非常困惑。
                                onClick = {
                                    profileTargetId = role.modelId
                                    showProfile = true
                                },
                            )
                        }
                    }
                }
            }
        }

        // ---------- 高级参数（折叠） ----------
        item(key = "adv") {
            Card(modifier = Modifier.padding(horizontal = 12.dp).padding(top = 4.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("高级参数", fontWeight = FontWeight.Medium,
                             modifier = Modifier.weight(1f))
                        TextButton(
                            text = if (showAdvanced) "收起" else "展开",
                            onClick = { showAdvanced = !showAdvanced },
                        )
                    }
                    if (showAdvanced) {
                        ParamSlider("变调 key", key, -12f..12f, 24) {
                            vm.setDebugKey(it.toString())
                            saveCurrentManual(ctx, vm, currentRoleId)
                        }
                        ParamSlider("音量混合 rms", rms, 0f..1f, 20) {
                            vm.setDebugRms(it.toString())
                            saveCurrentManual(ctx, vm, currentRoleId)
                        }
                        ParamSlider("音色强度 idx", idx, 0f..1f, 20) {
                            vm.setDebugIdx(it.toString())
                            saveCurrentManual(ctx, vm, currentRoleId)
                        }
                        ParamSlider("保护强度 prot", prot, 0f..1f, 20) {
                            vm.setDebugProt(it.toString())
                            saveCurrentManual(ctx, vm, currentRoleId)
                        }
                        Text(
                            "调过之后就以你为准，不再被自动适配覆盖。",
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        }

        item(key = "hint") {
            Text(
                "内置预设是实测最优组合，直接选模型就能用。" +
                    "如果觉得不像，用「按我的声音调校」录 3 分钟纯人声，会自动算参数。\n\n" +
                    "想给角色配图：把 avatar.png（或 cover.jpg）放进该模型的文件夹，" +
                    "例如 /sdcard/models/胡桃/avatar.png ，卡片会自动显示这张图。",
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            )
        }
    }

    // ---------- 调校对话框 ----------
    if (showProfile) {
        VoiceProfileDialog(
            onDismiss = { showProfile = false; profileTargetId = null },
            // 【v223.3 / P5】目标模型的目录（不是当前选中），用于读 config.json 的 f0_center。
            modelDir = roles.firstOrNull { it.modelId == (profileTargetId ?: currentRoleId) }?.dir,
            onResult = { preset, note ->
                // 【v0.3.6】调校结果必须存到"用户点的那张卡"对应的模型，
                // 而不是当时的 currentRoleId。两者不同会导致调了 A 存到 B。
                val mid = profileTargetId ?: currentRoleId ?: roles.firstOrNull()?.modelId
                if (mid != null) {
                    PresetStore.saveAuto(ctx, mid, preset)
                    vm.setDebugKey(preset.key.toString())
                    vm.setDebugRms(preset.rms.toString())
                    vm.setDebugIdx(preset.idx.toString())
                    vm.setDebugProt(preset.prot.toString())
                    // 调完顺手选中它 —— 用户刚为它调过音，显然是要用它
                    if (mid != currentRoleId) vm.setCurrentRole(mid)
                }
                vm.showNotice(note)
                showProfile = false
                profileTargetId = null
            },
        )
    }
}

/** 用户手动改滑块 → 存成 user 预设（优先级最高，不会再被 auto 覆盖）。 */
private fun saveCurrentManual(
    ctx: android.content.Context, vm: RvcViewModel, modelId: String?
) {
    if (modelId == null) return
    val p = ModelPreset(
        key = vm.paramsKey(), rms = vm.paramsRms(),
        idx = vm.paramsIdx(), prot = vm.paramsProt(), source = "user",
    )
    PresetStore.saveUser(ctx, modelId, p)
}

@Composable
private fun ParamSlider(
    label: String,
    value: String,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(value, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = value.toFloatOrNull() ?: range.start,
            onValueChange = { onChange(it) },
            valueRange = range,
            steps = steps,
        )
    }
}

/** 需要 Box 组件（状态圆点用）。 */
@Composable
private fun Box(modifier: Modifier, content: @Composable () -> Unit = {}) {
    androidx.compose.foundation.layout.Box(modifier = modifier) { content() }
}
