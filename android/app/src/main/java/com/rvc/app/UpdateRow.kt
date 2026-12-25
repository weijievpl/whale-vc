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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.rvc.app.update.Updater
import kotlinx.coroutines.launch

/**
 * 设置页「检查更新」行：检查 → 展示更新说明 → 下载（多镜像回退 + SHA-256 校验）→ 拉起系统安装器。
 *
 * 设计取舍：
 *  · 不引入 WorkManager/前台服务：更新包 ~100MB，下载期间保持设置页在前台即可；
 *    切走会中断，但已下载的 APK 保留在 cache，重新点「下载并安装」会重新走（简单可靠）。
 *  · 状态全部放在本 Composable 内，不污染 ViewModel（更新与引擎状态无关）。
 */
@Composable
fun UpdateRow(customUrl: String? = null) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // 自定义更新源：prefs["update_url"]（本机联调 / 自建源），参数优先
    val prefs = remember {
        AppPrefs.of(ctx, PrefStore.MAIN)
    }
    var skipVer by remember { mutableStateOf(prefs.getString("update_skip_version", null)) }
    val override = customUrl ?: remember {
        runCatching {
            AppPrefs.of(ctx, PrefStore.MAIN)
                .getString("update_url", null)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    var status by remember { mutableStateOf("当前 " + BuildConfig.VERSION_NAME + " · 点击检查") }
    // 红字看结果，不从文案里猜：「没找到更新信息」里没有失败两个字，也是失败。
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<Updater.Info?>(null) }
    var showDialog by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var downloading by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                // 先可点、后留白：整行都能点，不再只有文字那一条能点中。
                .heightIn(min = SettingsGeometry.TOUCH_TARGET_DP.dp)
                .clickable(enabled = !busy && !downloading, role = Role.Button, onClickLabel = "检查更新") {
                    busy = true
                    failed = false
                    status = "检查中…"
                    scope.launch {
                        when (val r = Updater.check(ctx, override)) {
                            is Updater.Result.Latest ->
                                status = "已是最新（${BuildConfig.VERSION_NAME}）"
                            is Updater.Result.Newer -> {
                                pending = r.info
                                progress = 0f
                                if (r.info.version == skipVer) {
                                    showDialog = false
                                    status = "已跳过 ${r.info.version}（点此重新检查）"
                                } else {
                                    showDialog = true
                                    status = "发现新版本 ${r.info.version}"
                                }
                            }
                            is Updater.Result.Fail -> {
                                failed = true
                                status = r.msg
                            }
                        }
                        busy = false
                    }
                }
                .padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("检查更新", fontSize = WhaleType.Body, color = GlassPalette.Ink, maxLines = 1)
            Text(
                status,
                fontSize = WhaleType.Caption,
                color = if (failed) GlassPalette.DangerInk else GlassPalette.Ink2,
                textAlign = TextAlign.End,
                style = WhaleType.Tabular,
                modifier = Modifier.weight(1f).padding(start = 12.dp),
            )
        }
        WhaleHairline()
    }

    val info = pending
    // 说明：这里刻意不用弹窗（PopupWindow 在虚拟屏/多窗口下会被立刻取消焦点而消失），
    // 改为设置页内联展开，行为可预期、也便于无障碍读屏。
    if (showDialog && info != null) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 12.dp),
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
            if (info.size > 0) {
                Text(
                    "安装包 ${"%.1f".format(info.size / 1048576.0)} MB",
                    fontSize = WhaleType.Micro,
                    color = GlassPalette.Ink3,
                )
            }
            if (downloading) {
                Text(
                    "下载中 ${(progress * 100).toInt()}%",
                    fontSize = WhaleType.Caption,
                    color = GlassPalette.PrimaryInk,
                    style = WhaleType.Tabular,
                )
            }
            WhaleButton(
                if (downloading) "下载中…" else "下载并安装",
                onClick = {
                    if (!downloading) {
                        downloading = true
                        progress = 0f
                        failed = false
                        status = "下载中…"
                        scope.launch {
                            try {
                                val f = Updater.download(ctx, info) { got, total, _ ->
                                    progress = if (total > 0) (got.toFloat() / total).coerceIn(0f, 1f) else 0f
                                }
                                status = "下载完成，正在安装…"
                                val ok = Updater.install(ctx, f)
                                if (!ok) {
                                    status = "请允许「安装未知应用」，再点一次检查更新"
                                }
                                showDialog = false
                            } catch (t: Throwable) {
                                failed = true
                                status = "下载失败：" + PlainWords.why(t)
                            } finally {
                                downloading = false
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                style = WhaleButtonStyle.PRIMARY,
                enabled = !downloading,
            )
            // 三个次要出口并排一行，不再和「下载并安装」堆成四个同样重的整行按钮。
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WhaleButton(
                    "跳过此版本",
                    onClick = {
                        prefs.edit().putString("update_skip_version", info.version).apply()
                        skipVer = info.version
                        showDialog = false
                        failed = false
                        status = "已跳过 ${info.version}"
                    },
                    modifier = Modifier.weight(1f),
                    tier = WhaleButtonTier.SMALL,
                    enabled = !downloading,
                )
                WhaleButton(
                    "打开发布页",
                    onClick = { Updater.openReleases(ctx) },
                    modifier = Modifier.weight(1f),
                    tier = WhaleButtonTier.SMALL,
                )
                WhaleButton(
                    "稍后",
                    onClick = { showDialog = false },
                    modifier = Modifier.weight(1f),
                    tier = WhaleButtonTier.SMALL,
                    enabled = !downloading,
                )
            }
        }
        WhaleHairline()
    }
}
