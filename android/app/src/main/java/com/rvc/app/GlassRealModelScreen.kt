package com.rvc.app

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.Slider

private const val MODEL_HUB_PREFS = "rvc_prefs"
private const val PREF_GITHUB_CATALOG = "model_hub_github_catalog_url"

@Composable
internal fun GlassRealModelScreen(
    contentPadding: PaddingValues,
    onGoBus: () -> Unit,
    vm: RvcViewModel,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val currentRole by vm.currentRoleId.collectAsStateWithLifecycle()
    val avatarRevision by vm.avatarRevision.collectAsStateWithLifecycle()
    val downloadState by vm.downloadState.collectAsStateWithLifecycle()
    val downloading by vm.downloading.collectAsStateWithLifecycle()
    val progress by vm.downloadProgress.collectAsStateWithLifecycle()
    val pthImportCancellable by vm.pthImportCancellable.collectAsStateWithLifecycle()
    var sourceTab by remember { mutableIntStateOf(0) }
    var manageTarget by remember { mutableStateOf<RoleInfo?>(null) }
    var avatarTargetId by remember { mutableStateOf<String?>(null) }
    val keyText by vm.debugKey.collectAsStateWithLifecycle()
    val rmsText by vm.debugRms.collectAsStateWithLifecycle()
    val idxText by vm.debugIdx.collectAsStateWithLifecycle()
    val protText by vm.debugProt.collectAsStateWithLifecycle()
    val keyValue = VoiceParamText.parseKey(keyText).toFloat()
    val rmsValue = VoiceParamText.parse(rmsText, com.rvc.app.nativeengine.VoiceParamDefaults.RMS_MIX)
    val idxValue = VoiceParamText.parse(idxText, com.rvc.app.nativeengine.VoiceParamDefaults.INDEX_RATE)
    val protValue = VoiceParamText.parse(protText, com.rvc.app.nativeengine.VoiceParamDefaults.PROTECT)
    var pthUri by remember { mutableStateOf<Uri?>(null) }
    var pthName by remember { mutableStateOf("") }
    var communityModel by remember { mutableStateOf<ModelScopeCatalog.ModelCard?>(null) }
    var detailModel by remember { mutableStateOf<ModelScopeCatalog.ModelCard?>(null) }
    val detailGate = remember { LatestRequestGate() }
    var detailJob by remember { mutableStateOf<Job?>(null) }
    var selectedPth by remember { mutableStateOf<ModelHubNetwork.ModelScopeFile?>(null) }
    var selectedIndex by remember { mutableStateOf<ModelHubNetwork.ModelScopeFile?>(null) }
    var confirmCommunity by remember { mutableStateOf(false) }
    var communityImportJob by remember { mutableStateOf<Job?>(null) }
    var communityImporting by remember { mutableStateOf(false) }
    var communityProgressText by remember { mutableStateOf("正在准备社区模型…") }
    var communityProgressPercent by remember { mutableIntStateOf(0) }

    var githubInput by remember {
        mutableStateOf(context.getSharedPreferences(MODEL_HUB_PREFS, Context.MODE_PRIVATE)
            .getString(PREF_GITHUB_CATALOG, null)
            ?: GitHubModelSource.fromRepository("${GitHubModelSource.DEFAULT_OWNER}/${GitHubModelSource.DEFAULT_REPO}")!!.catalogUrl)
    }
    var githubEntries by remember { mutableStateOf(emptyList<UniversalVoiceCatalog.UniversalVoiceEntry>()) }
    var githubError by remember { mutableStateOf<String?>(null) }
    var githubLoading by remember { mutableStateOf(false) }
    var modelQuery by remember { mutableStateOf("RVC") }
    var modelResults by remember { mutableStateOf(emptyList<ModelScopeCatalog.ModelCard>()) }
    var modelError by remember { mutableStateOf<String?>(null) }
    var modelLoading by remember { mutableStateOf(false) }
    var modelFiles by remember { mutableStateOf(emptyList<ModelHubNetwork.ModelScopeFile>()) }
    var filesError by remember { mutableStateOf<String?>(null) }
    var filesLoading by remember { mutableStateOf(false) }
    var fileFilter by remember { mutableStateOf("") }
    val plazaState by VoicePlazaController.state.collectAsState()

    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::importRole)
    }
    val pthPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pthUri = uri
            pthName = runCatching {
                context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    val col = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (c.moveToFirst() && col >= 0) c.getString(col) else null
                }
            }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "model.pth"
        }
    }
    val indexPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val source = pthUri ?: return@rememberLauncherForActivityResult
        vm.importPth(source, uri, pthName)
        pthUri = null
    }
    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = avatarTargetId
        avatarTargetId = null
        if (uri != null && id != null) vm.importRoleAvatar(id, uri)
    }

    fun refreshBuiltInModels() {
        githubInput = context.getSharedPreferences(MODEL_HUB_PREFS, Context.MODE_PRIVATE)
            .getString(PREF_GITHUB_CATALOG, ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL)
            ?: ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL
        githubLoading = true
        githubError = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { ModelHubNetwork.fetchGitHubCatalog(githubInput) }
            githubEntries = result.entries
            githubError = result.error
            githubLoading = false
        }
    }

    fun searchModels() {
        if (modelQuery.isBlank()) {
            modelError = "请输入搜索关键词"
            return
        }
        modelLoading = true
        modelError = null
        scope.launch {
            val result = runCatching { ModelHubNetwork.searchModelScope(modelQuery.trim()) }
                .getOrElse { ModelScopeCatalog.SearchResult(emptyList(), listOf(it.message ?: "搜索失败")) }
            modelResults = result.models
            modelError = result.issues.joinToString("；").ifBlank { if (result.models.isEmpty()) "没有找到公开模型" else null }
            modelLoading = false
        }
    }

    fun openModel(model: ModelScopeCatalog.ModelCard) {
        // 防串台：取消上一次详情请求，并只接受最后一次请求的结果。
        detailJob?.cancel()
        val token = detailGate.begin()
        detailModel = model
        communityModel = model
        modelFiles = emptyList()
        filesError = null
        filesLoading = true
        selectedPth = null
        selectedIndex = null
        fileFilter = ""
        detailJob = scope.launch {
            val result = runCatching { ModelHubNetwork.listModelScopeFiles(model) }
                .getOrElse { ModelHubNetwork.ModelScopeFilesResult(emptyList(), emptyList(), listOf(it.message ?: "读取仓库文件失败")) }
            if (!detailGate.isCurrent(token) || detailModel?.repoId != model.repoId) return@launch
            modelFiles = result.files
            filesError = (result.issues + result.rejected.take(3).map { "已过滤不安全文件：$it" }).joinToString("；")
                .ifBlank { if (result.files.isEmpty()) "仓库中没有可导入的 .pth/.index 文件" else null }
            filesLoading = false
        }
    }

    LaunchedEffect(plazaState.lastInstalledRoleId) {
        val id = plazaState.lastInstalledRoleId ?: return@LaunchedEffect
        VoicePlazaController.consumeLastInstalledRole(id)
        vm.refreshRoles().join()
        vm.setCurrentRole(id)
        vm.postNotice("模型导入完成，可在我的模型中使用")
    }
    LaunchedEffect(sourceTab) {
        if (sourceTab == 1 && !githubLoading) refreshBuiltInModels()
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(contentPadding)
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("模型库", color = GlassPalette.Ink, fontSize = 25.sp, fontWeight = FontWeight(700))
                Text("真实模型 · 安全导入 · 端上转换", color = GlassPalette.Ink2, fontSize = 11.sp)
            }
            ModelActionPill("＋ 导入", accent = true) { zipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
        }
        ModelSourceTabs(sourceTab) { sourceTab = it }
        if (downloading) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                ModelStatusCard(downloadState ?: "正在导入…", "${progress.coerceIn(0, 100)}%", Modifier.weight(1f))
                // 只有转换阶段真正可取消时才出现，不做装饰按钮。
                if (pthImportCancellable) ModelActionPill("取消") { vm.cancelPthImport() }
            }
        }
        if (communityImporting) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                ModelStatusCard(communityProgressText, "$communityProgressPercent%", Modifier.weight(1f))
                ModelActionPill("取消") { communityImportJob?.cancel() }
            }
        }

        when (sourceTab) {
            0 -> {
                Text("我的模型 · ${roles.size}", color = GlassPalette.Ink2, fontSize = 12.sp)
                if (roles.isEmpty()) {
                    ModelEmptyCard("还没有本地模型", "选择 .pth/.index 或 .zip 后，会在本机转换并显示真实状态。")
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        roles.forEach { role ->
                            val missing = ModelIntegrity.reason(role.dir)
                            ModelSurfaceCard {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    RoleAvatarView(role.name, role.dir, size = 58.dp, corner = 16.dp, revision = avatarRevision)
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text(role.name.replace('_', ' '), color = GlassPalette.Ink, fontSize = 15.sp,
                                            fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(if (missing == null) "${role.dir.name} · ${if (role.modelId.startsWith("disk:")) "外部模型已检测" else "本机导入已检测"} · ${if (role.modelId == currentRole) "使用中" else "可用"}"
                                            else "${role.dir.name} · 已检测到角色记录，但模型不完整：$missing",
                                            color = if (missing == null) GlassPalette.Ink2 else GlassPalette.Warn,
                                            fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (role.modelId != currentRole && missing == null) {
                                        ModelActionPill("使用") { vm.setCurrentRole(role.modelId) }
                                    }
                                    Spacer(Modifier.width(6.dp))
                                    ModelActionPill("⋯") { manageTarget = role }
                                }
                            }
                        }
                    }
                    val selected = roles.firstOrNull { it.modelId == currentRole }
                    if (selected != null) {
                        ModelSurfaceCard {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("音色参数 · ${selected.name}", color = GlassPalette.Ink, fontSize = 14.sp, fontWeight = FontWeight(700))
                                Text("调整后实时作用于当前角色", color = GlassPalette.Ink3, fontSize = 10.sp)
                                Text("升降调 ${keyValue.toInt()}", color = GlassPalette.Ink2, fontSize = 11.sp)
                                Slider(value = keyValue, onValueChange = { vm.setDebugKey(it.toInt().toString()) }, valueRange = -12f..12f, modifier = Modifier.fillMaxWidth())
                                Text("音量包络 RMS ${VoiceParamText.format(rmsValue)}（1 = 保留模型包络）", color = GlassPalette.Ink2, fontSize = 11.sp)
                                Slider(value = rmsValue, onValueChange = { vm.setDebugRms(VoiceParamText.format(it)) }, valueRange = 0f..1f, modifier = Modifier.fillMaxWidth())
                                Text("检索率 indexRate ${VoiceParamText.format(idxValue)}", color = GlassPalette.Ink2, fontSize = 11.sp)
                                Slider(value = idxValue, onValueChange = { vm.setDebugIdx(VoiceParamText.format(it)) }, valueRange = 0f..1f, modifier = Modifier.fillMaxWidth())
                                Text("辅音保护 ${VoiceParamText.format(protValue)}（0.5 = 关闭）", color = GlassPalette.Ink2, fontSize = 11.sp)
                                Slider(value = protValue, onValueChange = { vm.setDebugProt(VoiceParamText.format(it)) }, valueRange = 0f..0.5f, modifier = Modifier.fillMaxWidth())
                                ModelActionPill("恢复默认", onClick = { vm.resetVoiceParams() })
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ModelActionPill("导入 .pth / .index", accent = true) { pthPicker.launch(arrayOf("*/*")) }
                    ModelActionPill("导入 .zip") { zipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
                }
                Text("支持 RVC .pth + 可选 .index，以及本地角色 ZIP。只显示可检测到的真实导入状态。",
                    color = GlassPalette.Ink3, fontSize = 11.sp)
            }
            1 -> {
                Text("内置模型", color = GlassPalette.Ink, fontSize = 17.sp, fontWeight = FontWeight(700))
                Text("官方精选音色 · 一键下载并转换", color = GlassPalette.Ink2, fontSize = 11.sp)
                if (githubLoading) ModelEmptyCard("正在准备官方音色库…", "首次进入会静默读取官方精选目录。")
                if (!githubLoading && githubEntries.isEmpty()) {
                    ModelSurfaceCard {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("官方音色库筹备中，敬请期待", color = GlassPalette.Ink, fontSize = 14.sp, fontWeight = FontWeight(700))
                            Text("暂时没有可用的精选音色，请稍后再试。", color = GlassPalette.Ink2, fontSize = 11.sp)
                            ModelActionPill("刷新", accent = true, onClick = ::refreshBuiltInModels)
                        }
                    }
                }
                githubEntries.forEach { entry ->
                    UniversalEntryCard(entry, installed = roles.any { it.modelId == entry.id }) {
                        VoicePlazaController.launchInstall(context, entry) { message -> vm.postNotice(message) }
                    }
                }
            }
            else -> {
                Text("魔搭社区 · ModelScope", color = GlassPalette.Ink, fontSize = 17.sp, fontWeight = FontWeight(700))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    ModelInput(modelQuery, { modelQuery = it }, "搜索关键词，例如 RVC", Modifier.weight(1f))
                    ModelActionPill(if (modelLoading) "搜索中…" else "搜索", accent = true, onClick = ::searchModels)
                }
                Text("只检索 modelscope.cn 公开信息。开始下载前会要求确认模型来源与使用合规。",
                    color = GlassPalette.Warn, fontSize = 11.sp)
                modelError?.let { ModelEmptyCard("搜索状态", it) }
                modelResults.forEach { model ->
                    ModelSurfaceCard(Modifier.clickable { openModel(model) }) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(model.displayName ?: model.name, color = GlassPalette.Ink, fontSize = 14.sp, fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${model.author ?: model.namespace} · 下载 ${model.downloads ?: 0} · 喜欢 ${model.likes ?: 0}", color = GlassPalette.Ink2, fontSize = 10.sp)
                                }
                                ModelActionPill(if (communityModel?.repoId == model.repoId) "已展开" else "查看文件") { openModel(model) }
                            }
                            Text(model.description.orEmpty().ifBlank { "暂无简介" }, color = GlassPalette.Ink3, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("许可：${model.license ?: "未声明 · 需自行核验"}", color = GlassPalette.Warn, fontSize = 10.sp)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }

    pthUri?.let { source ->
        androidx.compose.ui.window.Dialog(onDismissRequest = { pthUri = null }) {
            ModelSurfaceCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("关联可选 .index", color = GlassPalette.Ink, fontSize = 16.sp, fontWeight = FontWeight(700))
                    Text("模型：$pthName。选择同名索引文件，或跳过直接转换。", color = GlassPalette.Ink2, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ModelActionPill("选择 .index") { indexPicker.launch(arrayOf("*/*")) }
                        ModelActionPill("跳过") { vm.importPth(source, null, pthName); pthUri = null }
                    }
                }
            }
        }
    }
    if (confirmCommunity) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { confirmCommunity = false }) {
            ModelSurfaceCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("社区模型合规确认", color = GlassPalette.Ink, fontSize = 16.sp, fontWeight = FontWeight(700))
                    Text("请自行确认模型权重及训练数据的来源、许可和用途符合当地法律及平台规则。ModelScope 的公开可见不代表自动获得再分发或商用授权。下载文件会受 HTTPS 主机、SHA-256 与 2 GiB 单文件上限保护。",
                        color = GlassPalette.Ink2, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ModelActionPill("取消") { confirmCommunity = false }
                        ModelActionPill("我已核验，开始导入", accent = true) {
                            confirmCommunity = false
                            val model = communityModel
                            val pth = selectedPth
                            if (model != null && pth != null && !pth.sha256.isNullOrBlank()) {
                                communityImporting = true
                                communityProgressPercent = 0
                                communityImportJob = scope.launch {
                                    var lastStage = ""
                                    var lastBucket = -1
                                    try {
                                        val result = ModelHubNetwork.importModelScopeFiles(
                                            context = context,
                                            card = model,
                                            pth = pth,
                                            index = selectedIndex,
                                            licenseConfirmed = true,
                                            onProgress = { state ->
                                                val pct = state.percent?.coerceIn(0, 100) ?: 0
                                                val bucket = pct / 5
                                                if (state.stage != lastStage || bucket != lastBucket) {
                                                    lastStage = state.stage
                                                    lastBucket = bucket
                                                    communityProgressText = state.stage
                                                    communityProgressPercent = pct
                                                }
                                            },
                                        )
                                        val imported = result.imported
                                        vm.postNotice(result.error ?: "ModelScope 模型已导入")
                                        if (imported != null) {
                                            vm.refreshRoles().join()
                                            vm.setCurrentRole(imported.roleId)
                                        }
                                    } catch (_: CancellationException) {
                                        vm.postNotice("社区模型导入已取消")
                                    } finally {
                                        communityImporting = false
                                        communityImportJob = null
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    manageTarget?.let { role ->
        RoleManageDialog(role, role.modelId == currentRole, onDismiss = { manageTarget = null },
            onChangeCover = {
                avatarTargetId = role.modelId
                avatarPicker.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
            }, onDelete = { vm.deleteRole(role.modelId) })
    }
    detailModel?.let { model ->
        ModelScopeDetailDialog(
            model = model,
            files = modelFiles,
            loading = filesLoading,
            error = filesError,
            filter = fileFilter,
            onFilter = { fileFilter = it },
            selectedPth = selectedPth,
            selectedIndex = selectedIndex,
            onSelect = { file ->
                if (file.metadata.kind == ModelScopeCatalog.FileKind.PTH) {
                    selectedPth = if (selectedPth?.metadata?.path == file.metadata.path) null else file
                    if (selectedPth != null) {
                        selectedIndex = ModelScopeSelectionPolicy.uniqueSiblingIndex(file, modelFiles)
                    } else {
                        selectedIndex = null
                    }
                } else {
                    selectedIndex = if (selectedIndex?.metadata?.path == file.metadata.path) null else file
                }
            },
            onImport = {
                when {
                    selectedPth == null -> Unit
                    selectedPth?.sha256.isNullOrBlank() -> filesError = "所选 .pth 没有可验证的 SHA-256，已禁用下载"
                    selectedIndex != null && selectedIndex?.sha256.isNullOrBlank() -> filesError = "所选 .index 没有可验证的 SHA-256，已禁用整单导入"
                    else -> confirmCommunity = true
                }
            },
            onDismiss = {
                detailGate.invalidate(); detailJob?.cancel(); detailJob = null
                detailModel = null; communityModel = null; selectedPth = null; selectedIndex = null
            },
        )
    }
}

@Composable
private fun ModelScopeDetailDialog(
    model: ModelScopeCatalog.ModelCard,
    files: List<ModelHubNetwork.ModelScopeFile>,
    loading: Boolean,
    error: String?,
    filter: String,
    onFilter: (String) -> Unit,
    selectedPth: ModelHubNetwork.ModelScopeFile?,
    selectedIndex: ModelHubNetwork.ModelScopeFile?,
    onSelect: (ModelHubNetwork.ModelScopeFile) -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit,
) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        ModelSurfaceCard(Modifier.fillMaxWidth().heightIn(max = 720.dp)) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ModelActionPill("‹ 返回", onClick = onDismiss)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(model.displayName ?: model.name, color = GlassPalette.Ink, fontSize = 17.sp, fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${model.author ?: model.namespace} · 下载 ${model.downloads ?: 0} · 喜欢 ${model.likes ?: 0}", color = GlassPalette.Ink2, fontSize = 10.sp)
                    }
                }
                Text(model.description.orEmpty().ifBlank { "暂无简介" }, color = GlassPalette.Ink2, fontSize = 11.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text("许可：${model.license ?: "未声明 · 需自行核验"}", color = GlassPalette.Warn, fontSize = 10.sp)
                ModelInput(filter, onFilter, "筛选目录路径 / 文件名")
                if (loading) {
                    Text("正在读取仓库文件…", color = GlassPalette.Ink2, fontSize = 11.sp)
                } else {
                    val query = filter.trim().lowercase()
                    val visibleFiles = remember(files, query) {
                        if (query.isBlank()) files else files.filter { it.metadata.path.lowercase().contains(query) }
                    }
                    error?.let { Text(it, color = GlassPalette.Warn, fontSize = 10.sp) }
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        items(visibleFiles, key = { it.metadata.path }) { sourceFile ->
                            val file = sourceFile.metadata
                            val selected = if (file.kind == ModelScopeCatalog.FileKind.PTH) {
                                selectedPth?.metadata?.path == file.path
                            } else selectedIndex?.metadata?.path == file.path
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) GlassPalette.primarySoft() else GlassPalette.SurfaceAlt)
                                    .clickable { onSelect(sourceFile) }
                                    .padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(if (selected) "✓" else "○", color = GlassPalette.Primary, fontSize = 12.sp)
                                Spacer(Modifier.width(7.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(file.path, color = GlassPalette.Ink2, fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(if (file.kind == ModelScopeCatalog.FileKind.PTH) "PTH · ${(file.sizeBytes / 1048576).coerceAtLeast(1)} MB" else "INDEX · ${(file.sizeBytes / 1048576).coerceAtLeast(1)} MB", color = GlassPalette.Ink3, fontSize = 9.sp)
                                }
                            }
                        }
                    }
                }
                ModelSurfaceCard(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            text = selectedPth?.metadata?.path?.let { "已选 PTH：$it" } ?: "尚未选择 .pth",
                            color = GlassPalette.Ink2,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        selectedIndex?.metadata?.path?.let {
                            Text("已关联 INDEX：$it", color = GlassPalette.Ink3, fontSize = 9.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        ModelActionPill("下载并导入${if (selectedIndex != null) " · 已关联 index" else ""}", accent = true, onClick = onImport)
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelSourceTabs(selected: Int, onSelect: (Int) -> Unit) {
    val labels = listOf("我的模型", "内置模型", "魔搭社区")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(GlassPalette.SurfaceAlt)
        .border(1.dp, GlassPalette.LineStrong, RoundedCornerShape(14.dp)).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        labels.forEachIndexed { index, label ->
            Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                .background(if (index == selected) GlassPalette.primarySoft() else GlassPalette.SurfaceAlt)
                .clickable { onSelect(index) }.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                Text(label, color = if (index == selected) GlassPalette.Primary else GlassPalette.Ink2,
                    fontSize = 11.sp, fontWeight = if (index == selected) FontWeight(700) else FontWeight(500), maxLines = 1)
            }
        }
    }
}

@Composable
private fun ModelSurfaceCard(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(GlassPalette.Surface)
        .border(1.dp, GlassPalette.LineStrong, RoundedCornerShape(16.dp)).padding(13.dp), content = content)
}

@Composable
private fun ModelEmptyCard(title: String, detail: String) {
    ModelSurfaceCard {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, color = GlassPalette.Ink, fontSize = 13.sp, fontWeight = FontWeight(700))
            Text(detail, color = GlassPalette.Ink2, fontSize = 11.sp)
        }
    }
}

@Composable
private fun ModelStatusCard(status: String, percent: String, modifier: Modifier = Modifier) {
    ModelSurfaceCard(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(status, Modifier.weight(1f), color = GlassPalette.Primary, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(percent, color = GlassPalette.Primary, fontSize = 11.sp, fontWeight = FontWeight(700))
        }
    }
}

@Composable
private fun ModelInput(value: String, onValue: (String) -> Unit, hint: String, modifier: Modifier = Modifier) {
    BasicTextField(value = value, onValueChange = onValue, modifier = modifier.fillMaxWidth()
        .clip(RoundedCornerShape(11.dp)).background(GlassPalette.SurfaceAlt).border(1.dp, GlassPalette.LineStrong, RoundedCornerShape(11.dp))
        .padding(horizontal = 11.dp, vertical = 10.dp), singleLine = true, textStyle = androidx.compose.ui.text.TextStyle(color = GlassPalette.Ink, fontSize = 12.sp),
        decorationBox = { inner -> Box { if (value.isEmpty()) Text(hint, color = GlassPalette.Ink3, fontSize = 12.sp); inner() } })
}

@Composable
private fun UniversalEntryCard(entry: UniversalVoiceCatalog.UniversalVoiceEntry, installed: Boolean, onInstall: () -> Unit) {
    ModelSurfaceCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(entry.name, color = GlassPalette.Ink, fontSize = 14.sp, fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${entry.license} · ${entry.sampleRate / 1000} kHz · ${(entry.pth.size / 1048576).coerceAtLeast(1)} MB${if (entry.index != null) " + index" else ""}",
                    color = GlassPalette.Ink2, fontSize = 10.sp)
                entry.attribution?.let { Text(it, color = GlassPalette.Ink3, fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
            ModelActionPill(if (installed) "已安装" else "下载并转换", accent = !installed, onClick = onInstall)
        }
    }
}
