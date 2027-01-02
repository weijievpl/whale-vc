/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rvc.app.mcp.BookPast
import com.rvc.app.mcp.McpCard
import com.rvc.app.mcp.McpClip
import com.rvc.app.mcp.McpDoor
import com.rvc.app.mcp.McpEntry
import com.rvc.app.mcp.McpHost
import com.rvc.app.mcp.McpLink
import com.rvc.app.mcp.McpLook
import com.rvc.app.mcp.McpNo
import com.rvc.app.mcp.McpOutcome
import com.rvc.app.mcp.McpPort
import com.rvc.app.mcp.McpReach
import com.rvc.app.mcp.McpScope
import com.rvc.app.mcp.McpSeen
import com.rvc.app.mcp.McpService
import com.rvc.app.mcp.OpKind
import com.rvc.app.ui.design.WhaleSegmentedControl
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

/** 「AI 连接」说的话（纯 JVM）。 */
internal object McpCopy {
    const val TITLE = "AI 连接（MCP）"
    const val LAN_TITLE = "同一个网络里的设备都能来敲门"
    const val LAN_RISK = "配对码和指令在这个网络里是不加密传的，别人抓得到。只在自己家的网络里开，用完就关；公共 Wi-Fi 千万别开。"
    const val CABLE = "电脑用数据线连着手机时，先在电脑上运行："

    fun status(look: McpLook, seen: McpSeen): String = when {
        !look.on -> "已关闭"
        seen.client == null -> "等它来连"
        else -> "已连接"
    }

    /** 首页和本页最上面那一句。 */
    fun line(seen: McpSeen, clock: (Long) -> String): String = when {
        seen.client == null -> "还没有人连上"
        else -> seen.entries.firstOrNull { it.at == seen.lastAt }.let { last -> if (last == null) "${seen.client}，${clock(seen.lastAt)} 来过" else "${seen.client}，${clock(last.at)} ${last.say}" }
    }

    fun outcome(entry: McpEntry): String = listOfNotNull(
        when (entry.outcome) {
            McpOutcome.DONE -> null
            McpOutcome.DENIED -> "没有允许"
            McpOutcome.FAILED -> "没做成"
        },
        "${entry.times} 次".takeIf { entry.times > 1 },
    ).joinToString(" · ")

    /** 能退回的那一次是什么。 */
    fun past(it: BookPast, clock: (Long) -> String): String =
        "${clock(it.at)} ${it.say}" + it.tunings.takeIf { all -> all.isNotEmpty() }?.joinToString("、", "：") { past -> past.roleName }.orEmpty()

    fun cable(port: Int) = "adb forward tcp:$port tcp:$port"
}

private fun clock(at: Long): String = SimpleDateFormat("HH:mm", Locale.US).format(Date(at))

/** 配对码是秘密：告诉系统别在剪贴板预览里显示出来。 */
private fun copySecret(context: Context, text: String): Boolean = runCatching {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching false
    clipboard.setPrimaryClip(
        ClipData.newPlainText("鲸变 AI 连接", text).apply {
            description.extras = PersistableBundle().apply { putBoolean(SENSITIVE, true) }
        },
    )
    true
}.getOrDefault(false)

/** 就是 ClipDescription.EXTRA_IS_SENSITIVE；那个常量 Android 13 才有，键名在老系统上没人认，也没有害处。 */
private const val SENSITIVE = "android.content.extra.IS_SENSITIVE"

/** 设置 → 常用 里的入口。 */
@Composable
internal fun McpRow(vm: RvcViewModel) {
    val context = LocalContext.current
    val host = remember { McpLink.host(context) }
    val look by host.look.collectAsStateWithLifecycle()
    val seen by host.log.look.collectAsStateWithLifecycle()
    WhaleRow(McpCopy.TITLE, value = McpCopy.status(look, seen), note = "让你自己的 AI 助手换音色、调参数，默认关着", onClick = vm::openMcpPage, onClickLabel = "打开 AI 连接")
}

/** 首页的一行：只在开着的时候出现。看得见有没有人连着、刚做了什么，伸手就能停。 */
@Composable
internal fun McpHomeCard(vm: RvcViewModel) {
    val context = LocalContext.current
    val host = remember { McpLink.host(context) }
    val look by host.look.collectAsStateWithLifecycle()
    if (!look.on) return
    val seen by host.log.look.collectAsStateWithLifecycle()
    WhaleGroup {
        WhaleRow("AI 连接", value = McpCopy.status(look, seen), note = McpCopy.line(seen, ::clock), onClick = vm::openMcpPage, onClickLabel = "打开 AI 连接")
        WhaleGroupBlock(last = true) { StopLine(context) }
    }
}

@Composable
private fun StopLine(context: Context) = Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    WhaleButton("停声音并断开", onClick = { McpService.halt(context) }, Modifier.weight(1f), style = WhaleButtonStyle.DANGER)
    WhaleButton("只断开", onClick = { McpService.off(context) }, Modifier.weight(1f))
}

/** 设置 → AI 连接。 */
@Composable
internal fun McpSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val host = remember { McpLink.host(context) }
    val look by host.look.collectAsStateWithLifecycle()
    val seen by host.log.look.collectAsStateWithLifecycle()
    var said by remember { mutableStateOf<String?>(null) }
    // 没允许发通知也照样开，只是下拉时看不到那条。
    val notices = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { McpService.on(context) }

    WhaleSheet(title = McpCopy.TITLE, onDismiss = onDismiss, scrollable = true) {
        WhaleGroup(footer = "打开后，你自己的 AI 助手就能在这台手机上换音色、调参数。默认关着，只认你给的配对码；关掉鲸变也会断开。") {
            WhaleSwitchRow(
                "允许 AI 连接", checked = look.on,
                onCheckedChange = { on ->
                    said = null
                    when {
                        !on -> McpService.off(context)
                        AppPermissions.notifications(context) -> McpService.on(context)
                        else -> notices.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
                note = if (look.on) McpCopy.line(seen, ::clock) else null, last = !look.on,
            )
            if (look.on) WhaleGroupBlock(last = true) { StopLine(context) }
        }
        (said ?: look.trouble)?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontSize = WhaleType.Caption, color = GlassPalette.DangerInk) }
        Reach(look) { said = it }
        Pairing(host, look) { said = it }
        Allowed(look)
        Importing(host)
        Studio(host, seen) { said = it }
        Recent(seen, host)
    }
}

/** 谁能连进来，走哪个端口。 */
@Composable
private fun Reach(look: McpLook, onSaid: (String?) -> Unit) {
    val context = LocalContext.current
    var asking by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }
    WhaleGroup(header = "谁能连进来", footer = if (look.reach == McpReach.LAN) McpCopy.LAN_RISK else null) {
        WhaleGroupBlock {
            WhaleSegmentedControl(
                McpReach.entries.map { it.title }, look.reach.ordinal,
                onSelect = { picked -> if (McpReach.entries[picked] == McpReach.LAN && look.reach != McpReach.LAN) asking = true else McpService.change(context) { it.reach(McpReach.entries[picked]) } },
                Modifier.fillMaxWidth(),
            )
            if (look.reach == McpReach.LOCAL) {
                Text("只有这台手机上的程序连得进来。${McpCopy.CABLE}", fontSize = WhaleType.Caption, color = GlassPalette.Ink2)
                Text(McpCopy.cable(look.port), fontSize = WhaleType.Caption, color = GlassPalette.Ink)
            }
        }
        WhaleRow("端口", value = look.port.toString(), onClick = { typing = true }, onClickLabel = "改端口", last = true)
    }
    if (asking) WhaleDialog(
        title = McpCopy.LAN_TITLE, message = McpCopy.LAN_RISK, onDismissRequest = { asking = false },
        primary = WhaleDialogAction("知道了，打开") {
            asking = false
            McpService.change(context) { it.reach(McpReach.LAN) }
        },
        secondary = WhaleDialogAction("先不开") { asking = false },
    )
    if (typing) PortDialog(look.port, onDismiss = { typing = false }) { next ->
        typing = false
        onSaid(null)
        McpService.change(context) { it.port(next) }
    }
}

@Composable
private fun PortDialog(now: Int, onDismiss: () -> Unit, onDone: (Int) -> Unit) {
    var text by remember { mutableStateOf(now.toString()) }
    val port = text.toIntOrNull()
    val trouble = McpPort.trouble(port)
    val done = { if (port != null && trouble == null) onDone(port) }
    WhaleDialog(
        title = "换端口", message = trouble ?: "改完以后，AI 那边的配置也要重新复制一次", onDismissRequest = onDismiss,
        primary = WhaleDialogAction("确定", enabled = trouble == null, onClick = done),
        secondary = WhaleDialogAction("取消", onClick = onDismiss),
    ) {
        BasicTextField(
            value = text,
            onValueChange = { typed -> text = typed.filter { it in '0'..'9' }.take(5) },
            modifier = Modifier.fillMaxWidth().heightIn(min = RackGeometry.TOUCH_TARGET_DP.dp).clip(RoundedCornerShape(GlassPalette.wellRadius().dp))
                .background(GlassPalette.SurfaceAlt).padding(10.dp).semantics { contentDescription = "端口" },
            singleLine = true,
            textStyle = TextStyle(color = GlassPalette.Ink, fontSize = WhaleType.Body),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { done() }),
        )
    }
}

/** 配对码，和给 AI 那边的配置。 */
@Composable
private fun Pairing(host: McpHost, look: McpLook, onSaid: (String?) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var shown by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf(false) }
    var renewing by remember { mutableStateOf(false) }
    // 读一次钥匙库，才知道打了星的那一行写什么；换了新的，刚才摊开的和复制过的都不算数。
    LaunchedEffect(look.masked, look.reach, look.port) {
        shown = null
        copied = false
        if (look.masked == null) withContext(Dispatchers.IO) { host.key() }
    }
    WhaleGroup(header = "配对码", footer = if (look.kept) "复制的配置里带着配对码，只贴给你自己的 AI 助手，别发给别人。" else "这台手机没能把配对码存下来，关掉鲸变以后要重新配对。") {
        WhaleGroupBlock {
            Text(shown ?: look.masked ?: "正在准备…", Modifier.semantics { if (shown == null) contentDescription = "配对码，已隐藏" }, fontSize = WhaleType.Body, color = GlassPalette.Ink)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WhaleButton(
                    if (shown == null) "显示" else "隐藏",
                    onClick = { if (shown != null) shown = null else scope.launch { shown = withContext(Dispatchers.IO) { host.key().secret } } },
                    Modifier.weight(1f), onClickLabel = if (shown == null) "显示配对码" else "隐藏配对码",
                )
                WhaleButton("换一个", onClick = { renewing = true }, Modifier.weight(1f), onClickLabel = "换一个配对码")
            }
            WhaleButton(
                if (copied) "已复制" else "复制连接配置",
                onClick = {
                    scope.launch {
                        val address = if (look.reach == McpReach.LOCAL) "127.0.0.1" else withContext(Dispatchers.IO) { McpDoor.addresses().firstOrNull() }
                        if (address == null) return@launch onSaid("没找到手机在这个网络里的地址，先连上 Wi-Fi")
                        val key = withContext(Dispatchers.IO) { host.key() }
                        copied = copySecret(context, McpCard.config(address, look.port, key))
                        onSaid(if (copied) null else "没复制成，再点一次")
                    }
                },
                Modifier.fillMaxWidth(), style = WhaleButtonStyle.PRIMARY,
            )
        }
    }
    if (renewing) WhaleDialog(
        title = "换一个配对码？", message = "旧的马上作废，正连着的会断开。AI 那边要重新复制一次配置。", onDismissRequest = { renewing = false },
        primary = WhaleDialogAction("换一个") {
            renewing = false
            McpService.change(context) { it.renew() }
        },
        secondary = WhaleDialogAction("取消") { renewing = false },
    )
}

/** 一项一项给。 */
@Composable
private fun Allowed(look: McpLook) {
    val context = LocalContext.current
    WhaleGroup(header = "允许它做什么", footer = "没给的，它看不到也做不了。改了马上算数。") {
        McpScope.ROWS.forEach { scope ->
            WhaleSwitchRow(
                scope.title, checked = scope in look.scopes, onCheckedChange = { on -> McpService.change(context) { it.allow(scope, on) } },
                note = scope.note, last = scope == McpScope.ROWS.last(),
            )
        }
    }
}

/** AI 正在装的那个音色：看得见走到哪了，随时能停。没在装就不占地方。 */
@Composable
private fun Importing(host: McpHost) {
    val ops = host.desk.room.ops
    val now by ops.live.collectAsStateWithLifecycle()
    val op = now ?: return
    val blending = op.kind == OpKind.BLEND
    WhaleGroup(
        header = if (blending) "AI 正在调新音色" else "AI 正在导入音色",
        footer = if (blending) "取消以后什么都不留下，原来的音色不受影响。" else "取消以后，下好的部分先留着，再装一次会接着下。",
    ) {
        WhaleRow(op.name, value = "${op.percent}%", note = op.stage)
        WhaleGroupBlock(last = true) {
            WhaleButton(
                if (blending) "取消调色" else "取消导入", onClick = { ops.drop("用户在手机上取消了") }, Modifier.fillMaxWidth(), enabled = !op.stopping,
                onClickLabel = if (blending) "取消 AI 的调色" else "取消 AI 的导入",
            )
        }
    }
}

/** AI 存下的录音和它动过的调音：看得见，删得掉，退得回。两样都没有就不占地方。 */
@Composable
private fun Studio(host: McpHost, seen: McpSeen, onSaid: (String?) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val room = host.desk.room
    val past by room.book.last.collectAsStateWithLifecycle()
    var clips by remember { mutableStateOf(emptyList<McpClip>()) }
    var asking by remember { mutableStateOf<StudioAsk?>(null) }
    LaunchedEffect(seen.lastAt, seen.entries) {
        clips = withContext(Dispatchers.IO) {
            // 读过一次才知道有没有能退的；这会儿读不出来就先不显示那一行。
            runCatching { room.book.depth() }
            room.sandbox.clips()
        }
    }
    val last = past
    if (last == null && clips.isEmpty()) return
    WhaleGroup(header = "试音和回滚", footer = "录音只存在这台手机里，不会跟着系统备份走。") {
        if (last != null) WhaleRow(
            "回滚上次 AI 调音", note = McpCopy.past(last, ::clock), onClick = { asking = StudioAsk.BACK }, onClickLabel = "回滚上次 AI 调音", last = clips.isEmpty(),
        )
        if (clips.isNotEmpty()) WhaleRow(
            "试音录音", value = "${clips.size} 段", note = clips.joinToString("、") { it.name }, onClick = { asking = StudioAsk.CLEAR }, onClickLabel = "清空试音录音", last = true,
        )
    }
    when (asking) {
        null -> Unit
        StudioAsk.BACK -> WhaleDialog(
            title = "回滚上次 AI 调音？", message = last?.let { McpCopy.past(it, ::clock) }.orEmpty() + "。调音和档案都回到那之前的样子。", onDismissRequest = { asking = null },
            primary = WhaleDialogAction("回滚") {
                asking = null
                if (last != null) scope.launch {
                    onSaid(withContext(Dispatchers.IO) { runCatching { McpLink.rollback(context, last) }.fold({ it.trouble }, { (it as? McpNo)?.say ?: "没能回滚，再试一次" }) })
                }
            },
            secondary = WhaleDialogAction("取消") { asking = null },
        )
        StudioAsk.CLEAR -> WhaleDialog(
            title = "清空试音录音？", message = "${clips.size} 段都会删掉，找不回来。", onDismissRequest = { asking = null },
            primary = WhaleDialogAction("清空") {
                asking = null
                // 只删点头时看得见的这几段，后来又存进来的不算。
                val chosen = clips
                scope.launch {
                    val (rest, failed) = withContext(Dispatchers.IO) {
                        val failed = chosen.count { clip -> runCatching { room.sandbox.drop(clip.id) }.exceptionOrNull().let { it != null && (it as? McpNo)?.code != McpNo.MISSING } }
                        room.sandbox.clips() to failed
                    }
                    clips = rest
                    onSaid("有 $failed 段没能删掉，再试一次".takeIf { failed > 0 })
                }
            },
            secondary = WhaleDialogAction("取消") { asking = null },
        )
    }
}

private enum class StudioAsk { BACK, CLEAR }

/** 它刚才做了什么。 */
@Composable
private fun Recent(seen: McpSeen, host: McpHost) {
    if (seen.entries.isEmpty() && seen.turnedAway == 0) return
    WhaleGroup(
        header = "最近操作", footer = listOfNotNull("只在内存里，关掉鲸变就没了。", "有 ${seen.turnedAway} 次拿着不对的配对码来敲门，都没让进。".takeIf { seen.turnedAway > 0 }).joinToString(""),
    ) {
        seen.entries.forEach { WhaleRow(it.say, value = clock(it.at), note = McpCopy.outcome(it).ifEmpty { null }) }
        WhaleGroupBlock(last = true) { WhaleButton("清空", onClick = { host.log.clear() }, Modifier.fillMaxWidth(), onClickLabel = "清空最近操作") }
    }
}
