package com.rvc.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text

/**
 * 内置音色库「模型源」管理（v0.9.6 PR 4）：官方源固定启用；自定义公网 HTTPS catalog.json 可添加 / 停用 / 删除。
 * 所有改动只改订阅列表，由调用方保存并在关闭后重新拉取目录。
 */
@Composable
internal fun CatalogSourcesDialog(
    sources: List<CatalogSources.Source>,
    officialUrl: String,
    onChange: (List<CatalogSources.Source>) -> Unit,
    onDismiss: () -> Unit,
) {
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf<String?>(null) }

    fun submit() {
        val change = CatalogSources.add(sources, input, officialUrl)
        error = change.error
        if (change.error == null) {
            input = ""
            onChange(change.sources)
        }
    }

    WhaleDialog(
        title = "模型源",
        message = "默认只有官方精选源。可以订阅其他公开的 catalog.json，卡片、封面、试听、SHA-256 校验与下载流程与官方一致。",
        onDismissRequest = onDismiss,
        secondary = WhaleDialogAction("完成", onClick = onDismiss),
    ) {
        Text(CatalogSources.DISCLAIMER, color = GlassPalette.Warn, fontSize = WhaleType.Caption, fontWeight = FontWeight(600))

        Column(
            Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SourceRow(
                title = "官方精选 · weijievpl/whale-vc-models",
                detail = "默认启用 · 不可删除",
            ) {}
            if (sources.isEmpty()) {
                Text("还没有自定义源。", color = GlassPalette.Ink3, fontSize = WhaleType.Caption)
            }
            sources.forEach { source ->
                SourceRow(
                    title = source.label,
                    detail = (if (source.enabled) "已启用 · " else "已停用 · ") + source.url,
                ) {
                    WhaleButton(
                        if (source.enabled) "停用" else "启用",
                        onClick = { onChange(CatalogSources.setEnabled(sources, source.url, !source.enabled)) },
                        tier = WhaleButtonTier.SMALL,
                        style = WhaleButtonStyle.TONAL,
                        onClickLabel = if (source.enabled) "停用源 ${source.label}" else "启用源 ${source.label}",
                    )
                    val confirming = confirmRemove == source.url
                    WhaleButton(
                        if (confirming) "确认删除" else "删除",
                        onClick = {
                            if (confirming) {
                                confirmRemove = null
                                onChange(CatalogSources.remove(sources, source.url))
                            } else confirmRemove = source.url
                        },
                        tier = WhaleButtonTier.SMALL,
                        style = WhaleButtonStyle.DANGER,
                        onClickLabel = if (confirming) "确认删除源 ${source.label}" else "删除源 ${source.label}",
                    )
                }
            }
        }

        if (sources.size < CatalogSources.MAX_CUSTOM) {
            val fieldShape = RoundedCornerShape(GlassPalette.wellRadius().dp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicTextField(
                    value = input,
                    onValueChange = { input = it; error = null },
                    modifier = Modifier.weight(1f).heightIn(min = WhaleButtonTier.MEDIUM.visualDp.dp).clip(fieldShape)
                        .background(GlassPalette.SurfaceAlt)
                        .padding(horizontal = 12.dp, vertical = 12.dp)
                        .semantics { contentDescription = "自定义源地址（https://…/catalog.json）" },
                    singleLine = true,
                    textStyle = TextStyle(color = GlassPalette.Ink, fontSize = WhaleType.Caption),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                )
                WhaleButton(
                    "添加",
                    onClick = { submit() },
                    tier = WhaleButtonTier.MEDIUM,
                    style = WhaleButtonStyle.TONAL,
                    enabled = input.isNotBlank(),
                    onClickLabel = "添加自定义源",
                )
            }
            Text("仅支持公网 HTTPS（443 端口）且以 .json 结尾的地址，最多 ${CatalogSources.MAX_CUSTOM} 个。",
                color = GlassPalette.Ink3, fontSize = WhaleType.Micro)
        }
        error?.let { Text(it, color = GlassPalette.Danger, fontSize = WhaleType.Caption) }
    }
}

@Composable
private fun SourceRow(title: String, detail: String, actions: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = GlassPalette.Ink, fontSize = WhaleType.Caption, fontWeight = FontWeight(600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, color = GlassPalette.Ink3, fontSize = WhaleType.Micro, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        actions()
    }
}
