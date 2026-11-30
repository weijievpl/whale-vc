package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rvc.app.update.Updater
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.TextButton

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
        ctx.getSharedPreferences("rvc_prefs", android.content.Context.MODE_PRIVATE)
    }
    var skipVer by remember { mutableStateOf(prefs.getString("update_skip_version", null)) }
    val override = customUrl ?: remember {
        runCatching {
            ctx.getSharedPreferences("rvc_prefs", android.content.Context.MODE_PRIVATE)
                .getString("update_url", null)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    var status by remember { mutableStateOf("当前 " + BuildConfig.VERSION_NAME + " · 点击检查") }
    var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<Updater.Info?>(null) }
    var showDialog by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var downloading by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 14.dp)
                .clickable(enabled = !busy && !downloading) {
                    busy = true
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
                            is Updater.Result.Fail -> status = r.msg
                        }
                        busy = false
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("检查更新", fontSize = 15.sp, color = GlassPalette.Ink)
            Spacer(Modifier.weight(1f))
            Text(
                status,
                fontSize = 11.sp,
                color = if (status.contains("失败") || status.contains("404")) GlassPalette.Primary
                else GlassPalette.Ink2,
                modifier = Modifier.padding(start = 12.dp),
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(GlassPalette.Line))
    }

    val info = pending
    // 说明：这里刻意不用弹窗（PopupWindow 在虚拟屏/多窗口下会被立刻取消焦点而消失），
    // 改为设置页内联展开，行为可预期、也便于无障碍读屏。
    if (showDialog && info != null) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 12.dp)
        ) {
                Text(
                    "当前 ${BuildConfig.VERSION_NAME} → ${info.version}" +
                        if (info.forces()) "（此版本为强制更新）" else "",
                    fontSize = 12.sp,
                    color = GlassPalette.Ink2,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    info.notes.take(800),
                    fontSize = 13.sp,
                    color = GlassPalette.Ink,
                )
                if (info.size > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "安装包 ${"%.1f".format(info.size / 1048576.0)} MB" +
                            if (info.sha256.isNotBlank()) " · 已启用 SHA-256 校验" else "",
                        fontSize = 11.sp,
                        color = GlassPalette.Ink2,
                    )
                }
                if (downloading) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "下载中 ${(progress * 100).toInt()}%",
                        fontSize = 12.sp,
                        color = GlassPalette.Primary,
                    )
                }
                Spacer(Modifier.height(12.dp))
                TextButton(
                    text = if (downloading) "下载中…" else "下载并安装",
                    onClick = {
                        if (downloading) return@TextButton
                        downloading = true
                        progress = 0f
                        status = "下载中…"
                        scope.launch {
                            try {
                                val f = Updater.download(ctx, info) { got, total, _ ->
                                    progress = if (total > 0) (got.toFloat() / total).coerceIn(0f, 1f) else 0f
                                }
                                status = "下载完成，正在安装…"
                                val ok = Updater.install(ctx, f)
                                if (!ok) {
                                    status = "已跳转设置：请允许「安装未知应用」后重新点检查更新"
                                }
                                showDialog = false
                            } catch (t: Throwable) {
                                status = "下载失败：" + (t.message ?: t.javaClass.simpleName)
                            } finally {
                                downloading = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    text = "跳过此版本",
                    onClick = {
                        if (downloading) return@TextButton
                        prefs.edit().putString("update_skip_version", info.version).apply()
                        skipVer = info.version
                        showDialog = false
                        status = "已跳过 ${info.version}"
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    text = "打开发布页",
                    onClick = { Updater.openReleases(ctx) },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    text = "稍后",
                    onClick = { if (!downloading) showDialog = false },
                    modifier = Modifier.fillMaxWidth(),
                )
        }
    }
}
