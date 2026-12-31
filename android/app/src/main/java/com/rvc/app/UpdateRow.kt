package com.rvc.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import top.yukonga.miuix.kmp.basic.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.UpdateDownloads.Step
import com.rvc.app.update.Updater
import kotlinx.coroutines.launch

/** [UpdateDownloads.watch] 用的名字：设置页正给人看着某一版。 */
private const val SETTINGS = "settings"

/**
 * 设置页「检查更新」行：检查 → 展示更新说明 → 下载（多镜像回退 + SHA-256 校验）→ 拉起系统安装器。
 * 下载和安装走 [UpdateDownloads]，和启动后的抽屉是同一份：在那边下到一半的，这里接着看。
 */
@Composable
internal fun UpdateRow(vm: RvcViewModel) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var status by remember { mutableStateOf("当前 " + BuildConfig.VERSION_NAME + " · 点击检查") }
    // 红字看结果，不从文案里猜：「没找到更新信息」里没有失败两个字，也是失败。
    var failed by remember { mutableStateOf(false) }
    // 文字和颜色一起换：只换文字会把红色留给下一句。
    fun say(text: String, bad: Boolean = false) {
        status = text
        failed = bad
    }
    var busy by remember { mutableStateOf(false) }
    // 摊开给人看的那一版。离开设置页再回来，还在下的接着显示。
    var pending by remember { mutableStateOf(vm.updates.running) }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                // 先可点、后留白：整行都能点，不再只有文字那一条能点中。
                .heightIn(min = WhaleGroupPolicy.ROW_MIN_HEIGHT_DP.dp)
                .clip(WhaleRadius.Small)
                .clickable(enabled = !busy, role = Role.Button, onClickLabel = "检查更新") {
                    busy = true
                    say("检查中…")
                    scope.launch {
                        when (val r = vm.checkUpdate()) {
                            is Updater.Result.Latest ->
                                say("已是最新（${BuildConfig.VERSION_NAME}）")
                            is Updater.Result.Newer -> {
                                vm.updates.offer(r.info)
                                // 亲手点的检查，跳过的那一版也照样给看，不然就再也装不上它了。
                                pending = r.info
                                say("发现新版本 ${r.info.version}" + if (vm.updateMemory.skips(r.info)) "（之前跳过了）" else "")
                            }
                            is Updater.Result.Fail -> say(r.msg, bad = true)
                        }
                        busy = false
                    }
                }
                .padding(vertical = WhaleGroupPolicy.ROW_PADDING_V_DP.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("检查更新", fontSize = WhaleType.Body, color = GlassPalette.Ink, maxLines = 1)
            Text(
                status,
                fontSize = WhaleType.Caption,
                color = if (failed) GlassPalette.DangerInk else GlassPalette.Ink2,
                textAlign = TextAlign.End,
                style = WhaleType.Tabular,
                modifier = Modifier.weight(1f).padding(start = 10.dp),
            )
        }
        WhaleHairline()
    }

    // 说明：这里刻意不用弹窗（PopupWindow 在虚拟屏/多窗口下会被立刻取消焦点而消失），
    // 改为设置页内联展开，行为可预期、也便于无障碍读屏。
    pending?.let { info ->
        val steps by vm.updates.steps.collectAsStateWithLifecycle()
        val step = steps[info.id] ?: Step.Offered
        DisposableEffect(info) {
            vm.updates.watch(SETTINGS, info)
            onDispose { vm.updates.watch(SETTINGS, null) }
        }
        Column(
            Modifier.fillMaxWidth().padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "当前 ${BuildConfig.VERSION_NAME} → ${info.version}" +
                    if (info.forces()) "（这个版本必须更新）" else "",
                fontSize = WhaleType.Body,
                color = GlassPalette.Ink,
                fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG),
            )
            Text(
                info.notes.take(800),
                fontSize = WhaleType.Callout,
                color = GlassPalette.Ink2,
            )
            Text(
                UpdateCopy.status(step, info.size),
                fontSize = WhaleType.Caption,
                color = if (step is Step.Failed) GlassPalette.DangerInk else GlassPalette.Ink2,
                style = WhaleType.Tabular,
            )
            WhaleButton(
                UpdateCopy.action(step),
                onClick = { vm.updates.get(info) },
                modifier = Modifier.fillMaxWidth(),
                style = WhaleButtonStyle.PRIMARY,
                enabled = !step.busy,
            )
            // 三个次要出口并排一行，不再和上面那颗堆成四个同样重的整行按钮。
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WhaleButton(
                    "跳过此版",
                    onClick = {
                        vm.updateMemory.skippedCode = info.versionCode
                        pending = null
                        say("已跳过 ${info.version}")
                    },
                    modifier = Modifier.weight(1f),
                    tier = WhaleButtonTier.SMALL,
                    enabled = !step.busy,
                )
                WhaleButton(
                    "打开发布页",
                    onClick = { Updater.openReleases(ctx) },
                    modifier = Modifier.weight(1f),
                    tier = WhaleButtonTier.SMALL,
                )
                WhaleButton(
                    if (step.busy) "收起" else "以后再说",
                    onClick = { pending = null },
                    modifier = Modifier.weight(1f),
                    tier = WhaleButtonTier.SMALL,
                )
            }
        }
        WhaleHairline()
    }
}
