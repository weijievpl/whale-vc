package com.rvc.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleGlyphIcon
import com.rvc.app.ui.design.WhaleSegmentedControl
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.core.content.ContextCompat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

private const val PREF_GITHUB_CATALOG = "model_hub_github_catalog_url"

@Composable
internal fun GlassRealModelScreen(
    contentPadding: PaddingValues,
    onGoBus: () -> Unit,
    vm: RvcViewModel,
    onGoVmic: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val roleIssues by vm.roleIssues.collectAsStateWithLifecycle()
    val currentRole by vm.currentRoleId.collectAsStateWithLifecycle()
    val avatarRevision by vm.avatarRevision.collectAsStateWithLifecycle()
    val downloadState by vm.downloadState.collectAsStateWithLifecycle()
    val downloading by vm.downloading.collectAsStateWithLifecycle()
    // 【第二波 5b】导入进度按 5% 档位去重后再订阅：同一档内的变化不重组页面。
    val progress by remember(vm) {
        vm.downloadProgress.map { DownloadProgressPolicy.bucket(it) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = 0)
    val pthImportCancellable by vm.pthImportCancellable.collectAsStateWithLifecycle()
    var sourceTab by remember { mutableIntStateOf(0) }
    var manageTarget by remember { mutableStateOf<RoleInfo?>(null) }
    var passportOf by remember { mutableStateOf<RoleInfo?>(null) }
    val justImported by vm.importedVoice.collectAsStateWithLifecycle()
    var avatarTargetId by remember { mutableStateOf<String?>(null) }
    // T-116：等用户选原 .pth 的角色；系统选文件期间进程可能被回收，所以存进可恢复状态。
    var tail19TargetId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val developerUnlocked by DeveloperMode.unlocked.collectAsStateWithLifecycle()
    val tail19Building by vm.tail19Building.collectAsStateWithLifecycle()
    // 模型库（PR-D2b）：真实试听状态、分类元数据、筛选/搜索与弹层开关。
    val halActive by vm.halActive.collectAsStateWithLifecycle()
    // 实时变声一开启就停掉试听，绝不和实时音频抢通道。
    LaunchedEffect(halActive) { if (halActive) BuiltinPreviewPlayer.stop() }
    val roleMeta by vm.roleMeta.collectAsStateWithLifecycle()
    // 内置音色归属：目录 ID → 本地角色 ID（安装时写入的关联文件 + 老用户同名安全匹配回填）。
    val builtinLinks by vm.builtinLinks.collectAsStateWithLifecycle()
    // 未下载内置音色的下载前试听（标准 MediaPlayer，与实时变声互斥）。
    val audition by BuiltinPreviewPlayer.state.collectAsStateWithLifecycle()
    // 离开音色库 / 切到后台：立即停止并释放试听播放器。
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) BuiltinPreviewPlayer.stop()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            BuiltinPreviewPlayer.stop()
        }
    }
    var libraryFilter by remember { mutableStateOf(LibraryFilter.ALL) }
    // 【第二波 5a】三个 Tab 共用同一个搜索词：我的 / 内置实时过滤，魔搭按它检索（留空则搜默认词）。
    var query by remember { mutableStateOf("") }
    var lastCommunityQuery by remember { mutableStateOf<String?>(null) }
    var showFilters by remember { mutableStateOf(false) }
    var showImportChooser by remember { mutableStateOf(false) }
    var showParams by remember { mutableStateOf(false) }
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
    var communityProgressText by remember { mutableStateOf("正在准备…") }
    var communityProgressPercent by remember { mutableIntStateOf(0) }

    var githubInput by remember {
        mutableStateOf(AppPrefs.of(context, PrefStore.MAIN)
            .getString(PREF_GITHUB_CATALOG, null)
            ?: GitHubModelSource.fromRepository("${GitHubModelSource.DEFAULT_OWNER}/${GitHubModelSource.DEFAULT_REPO}")?.catalogUrl
            ?: ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL)
    }
    // 复审 #8：条目 / 来源 / 最近成功官方列表 / 请求代际作为一个值原子发布。
    var catalogView by remember { mutableStateOf(CatalogSources.View()) }
    val githubEntries = catalogView.entries
    val catalogOrigins = catalogView.origins
    var githubError by remember { mutableStateOf<String?>(null) }
    var githubLoading by remember { mutableStateOf(false) }
    // PR 4：自定义模型仓库订阅（默认空：只有官方源）。
    var customSources by remember {
        mutableStateOf(CatalogSources.decode(AppPrefs.of(context, PrefStore.MAIN).getString(CatalogSources.PREF_KEY, null)))
    }
    var customIssues by remember { mutableStateOf(emptyList<String>()) }
    var showSources by remember { mutableStateOf(false) }
    var sourcesChanged by remember { mutableStateOf(false) }
    var community by remember { mutableStateOf(CommunityPage()) }
    var communitySort by remember { mutableStateOf(ModelScopeCatalog.SortBy.DOWNLOADS) }
    // 上一次真正拿去搜的词：换排序、加载更多都接着它，不受输入框里没搜的半截字影响。
    var communityWords by remember { mutableStateOf(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY) }
    val searchGate = remember { LatestRequestGate() }
    var loadingMore by remember { mutableStateOf(false) }
    var moreError by remember { mutableStateOf<String?>(null) }
    var modelError by remember { mutableStateOf<String?>(null) }
    var modelLoading by remember { mutableStateOf(false) }
    var modelFiles by remember { mutableStateOf(emptyList<ModelHubNetwork.ModelScopeFile>()) }
    var filesError by remember { mutableStateOf<String?>(null) }
    var filesLoading by remember { mutableStateOf(false) }
    var fileFilter by remember { mutableStateOf("") }
    // 【第二波 5b】只订阅需要的两样：安装完成的角色 ID，与按 5% 档位去重后的内置音色下载进度
    // （下载器按数据块回调，旧版每块都会重组整页）。
    val lastInstalledRoleId by remember {
        VoicePlazaController.state.map { it.lastInstalledRoleId }.distinctUntilChanged()
    }.collectAsState(initial = VoicePlazaController.state.value.lastInstalledRoleId)
    val builtinProgress by remember {
        VoicePlazaController.state
            .map { DownloadProgressPolicy.view(it.activeImport?.voiceId, it.activeImport?.percent) }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)
    // 本页发起的内置音色下载任务：只有持有真实 Job 时才给「取消」（零假按钮）。
    var plazaJob by remember { mutableStateOf<Job?>(null) }
    var plazaCancelling by remember { mutableStateOf(false) }
    // 页面只关心「有没有内置下载」；走到百分之几由那张卡和底部浮条自己读，整页不跟着重组。
    val plazaIdle by remember { derivedStateOf { builtinProgress == null } }
    LaunchedEffect(plazaIdle) {
        if (plazaIdle) plazaCancelling = false
    }

    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::importRole)
    }
    val pthPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pthName = runCatching {
                context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    val col = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (c.moveToFirst() && col >= 0) c.getString(col) else null
                }
            }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "model.pth"
            // 在这里选了压缩包也行：索引在包里自己找，不用再问。
            if (pthName.endsWith(".zip", ignoreCase = true)) vm.importRole(uri) else pthUri = uri
        }
    }
    val indexPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val source = pthUri ?: return@rememberLauncherForActivityResult
        vm.importPth(source, uri, pthName)
        pthUri = null
    }
    // 系统照片选择器（免存储权限）；选中后居中裁方、压 WebP 存进角色目录。
    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val id = avatarTargetId
        avatarTargetId = null
        if (uri != null && id != null) vm.setCustomCover(id, uri)
    }
    val tail19Picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = tail19TargetId
        tail19TargetId = null
        if (uri != null && id != null) vm.buildTail19(id, uri)
    }
    val batchPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.importBatch(uris)
    }

    /** [force] = 订阅设置变了：即使上一次还在加载也重新发起（旧请求的结果按代际作废）。 */
    fun refreshBuiltInModels(force: Boolean = false) {
        if (githubLoading && !force) return
        githubInput = AppPrefs.of(context, PrefStore.MAIN)
            .getString(PREF_GITHUB_CATALOG, ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL)
            ?: ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL
        val begun = CatalogSources.beginRefresh(catalogView)
        catalogView = begun
        val gen = begun.requestGen
        githubLoading = true
        githubError = null
        val officialUrl = githubInput
        val enabledSources = customSources.filter { it.enabled }
        scope.launch {
            // 官方与已启用的自定义源并行拉取；合并时官方优先、同 id 先到先得（自定义条目不能冒名覆盖官方音色）。
            val (official, customs) = withContext(Dispatchers.IO) {
                coroutineScope {
                    val o = async { ModelHubNetwork.fetchGitHubCatalog(officialUrl) }
                    val c = enabledSources.map { source -> async { source to ModelHubNetwork.fetchCustomCatalog(source.url) } }
                    o.await() to c.awaitAll()
                }
            }
            // 官方这次没拉到（断网 / 超时）时沿用最近一次成功的官方列表；只认最新一代请求，且按应用时的订阅设置过滤。
            val applied = CatalogSources.applyRefresh(
                catalogView, gen, official.entries, customs.map { (source, r) -> source to r.entries }, customSources,
            ) ?: return@launch
            catalogView = applied
            vm.setCustomCatalogIds(applied.origins.keys)
            customIssues = customs.mapNotNull { (source, r) -> r.error?.let { "${source.label}：$it" } } +
                listOfNotNull(applied.droppedDuplicates.takeIf { it > 0 }?.let { "$it 个自定义音色和已有的重复，没有显示" })
            githubError = official.error
            githubLoading = false
        }
    }

    fun startBuiltinDownload(entry: UniversalVoiceCatalog.UniversalVoiceEntry) {
        val job = VoicePlazaController.launchInstall(context, entry) { message -> vm.postNotice(message) }
        // 已有下载在跑时，新任务会立刻以「已有音色正在下载」结束：保留正在跑的那个 Job 供「取消」。
        if (plazaJob?.isActive != true) {
            plazaJob = job
            plazaCancelling = false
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
                .getOrElse { ModelHubNetwork.ModelScopeFilesResult(emptyList(), emptyList(), listOf(it.message ?: it.javaClass.simpleName)) }
            if (!detailGate.isCurrent(token) || detailModel?.repoId != model.repoId) return@launch
            modelFiles = result.files
            filesError = CommunityFit.listNote(result)
            filesLoading = false
        }
    }

    fun closeModel() {
        detailGate.invalidate(); detailJob?.cancel(); detailJob = null
        detailModel = null; communityModel = null; selectedPth = null; selectedIndex = null
    }

    /** 从第一页重新搜。换词、换排序时，还在路上的旧请求回来也不算数。 */
    fun searchWords(words: String) {
        val token = searchGate.begin()
        communityWords = words
        modelLoading = true
        loadingMore = false
        modelError = null
        moreError = null
        scope.launch {
            val result = runCatching { ModelHubNetwork.searchModelScope(words, communitySort) }
                .getOrElse { ModelScopeCatalog.SearchResult(emptyList(), listOf(it.message ?: it.javaClass.simpleName)) }
            if (!searchGate.isCurrent(token)) return@launch
            community = CommunityPage().plus(result)
            // 有结果就不说哪几条没读懂；一条都没有时才说为什么。
            modelError = if (result.models.isNotEmpty()) null else result.issues.firstOrNull()?.let(PlainWords::reason) ?: "换个词试试。"
            modelLoading = false
        }
    }

    fun loadMoreModels() {
        if (modelLoading || loadingMore || !community.more) return
        val token = searchGate.begin()
        loadingMore = true
        moreError = null
        scope.launch {
            val result = runCatching { ModelHubNetwork.searchModelScope(communityWords, communitySort, community.page + 1) }
                .getOrElse { ModelScopeCatalog.SearchResult(emptyList(), listOf(it.message ?: it.javaClass.simpleName)) }
            if (!searchGate.isCurrent(token)) return@launch
            // 没拿到就停在原处，按钮还在，可以再点。
            if (result.failed) moreError = PlainWords.reason(result.issues.first()) else community = community.plus(result)
            loadingMore = false
        }
    }

    /** 粘贴了链接，或写的是「作者/仓库名」：不用搜，直接打开它的文件列表。 */
    fun openRepo(repo: ModelScopeCatalog.Input.Repo) {
        val token = searchGate.begin()
        modelLoading = true
        loadingMore = false
        modelError = null
        moreError = null
        scope.launch {
            val found = runCatching { ModelHubNetwork.findModelScopeRepo(repo.namespace, repo.name) }
            if (!searchGate.isCurrent(token)) return@launch
            val model = found.getOrNull()
            // 没有这个仓库：不是链接的话，可能本来就是个带斜杠的搜索词。
            if (model == null && found.isSuccess && !repo.fromLink) return@launch searchWords("${repo.namespace}/${repo.name}")
            community = CommunityPage(listOfNotNull(model), page = 1)
            modelError = when {
                model != null -> null
                found.isSuccess -> "没有这个仓库，可能已经删除，或没有公开。"
                else -> PlainWords.reason(found.exceptionOrNull()?.message)
            }
            modelLoading = false
            if (model != null) openModel(model)
        }
    }

    fun searchModels() {
        // 【第二波 5a】共用搜索词留空时按默认词检索，绝不因为空词让魔搭页一片空白。
        val communityQuery = ModelSearchPolicy.communityQuery(query)
        lastCommunityQuery = communityQuery
        when (val input = ModelScopeCatalog.readInput(communityQuery)) {
            is ModelScopeCatalog.Input.Repo -> openRepo(input)
            is ModelScopeCatalog.Input.Words -> searchWords(input.text)
            ModelScopeCatalog.Input.BadLink -> {
                searchGate.begin()
                modelLoading = false
                loadingMore = false
                community = CommunityPage()
                modelError = "这不是魔搭的模型页链接。要的是 modelscope.cn/models/作者/仓库名 这样的。"
            }
        }
    }

    LaunchedEffect(lastInstalledRoleId) {
        val id = lastInstalledRoleId ?: return@LaunchedEffect
        VoicePlazaController.consumeLastInstalledRole(id)
        // 归属文件与目录标签已在安装事务里落盘（角色 ID 由显示名生成，不等于目录 ID）；这里只重扫并切过去。
        vm.refreshRoles().join()
        vm.pickVoice(id)
        vm.postNotice("导入完成，在「我的音色」里")
    }
    // 拿到目录或本地角色变化后对一次账：算「已安装」，并给老版本按显示名装下的内置角色回填归属 / 标签 / 参考基频。
    LaunchedEffect(githubEntries, roles) {
        if (githubEntries.isNotEmpty()) vm.linkBuiltinCatalog(githubEntries)
    }
    LaunchedEffect(sourceTab) {
        showFilters = false
        if (sourceTab != 1) BuiltinPreviewPlayer.stop()
        // 切到「内置音色」每次都拉新；首次打开音色库（停在「我的音色」）也静默拉一次，老用户的内置角色才能及时对账回填。
        if (sourceTab == 1 || githubEntries.isEmpty()) refreshBuiltInModels()
        // 【第二波 5a】首次进入魔搭自动搜一次；之后只有共用搜索词变了才在切入时重搜，否则保留上次结果。
        if (sourceTab == 2 && !modelLoading && ModelSearchPolicy.shouldAutoSearch(lastCommunityQuery, query)) searchModels()
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) vm.setHalActive(true)
        else vm.postNotice("需要麦克风权限才能开始实时试听，请前往系统设置开启")
    }
    fun startPreviewWithPermission() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            vm.setHalActive(true)
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    // ▶/■：切换到该音色并启停真实的实时试听（halActive），绝不播放假样例。
    fun togglePreview(roleId: String) {
        when (LibraryPreviewPolicy.decide(roleId, currentRole, halActive)) {
            LibraryPreviewPolicy.Action.STOP -> vm.setHalActive(false)
            LibraryPreviewPolicy.Action.SWITCH -> vm.setCurrentRole(roleId)
            LibraryPreviewPolicy.Action.START -> startPreviewWithPermission()
            LibraryPreviewPolicy.Action.SWITCH_AND_START -> {
                vm.setCurrentRole(roleId)
                // setCurrentRole 同步校验；被拒绝（旧版角色 / 删除事务中）时当前角色不变，也就不启动。
                if (vm.currentRoleId.value == roleId) startPreviewWithPermission()
            }
        }
    }
    // 图标没变就一直是同一个对象：启停、换音色时只有一停一播那两张卡重组，其余的卡直接跳过。
    @Composable
    fun previewButton(roleId: String, name: String): CoverPreviewButton {
        val icon by remember(roleId) { derivedStateOf { LibraryPreviewPolicy.icon(roleId, currentRole, halActive) } }
        return remember(roleId, name, icon) {
            CoverPreviewButton(
                icon = icon,
                description = if (icon == LibraryPreviewPolicy.Icon.STOP) "停止实时试听：$name" else "切换到 $name 并实时试听",
                onClick = { togglePreview(roleId) },
            )
        }
    }

    val currentRoleInfo = roles.firstOrNull { it.modelId == currentRole }
    // 【第二波 5b】导入 / 下载期间底部迷你条切换为任务条（同一时刻只显示一个任务）。
    // 阶段文字一秒能变好几次：算成派生状态，只有底部浮条去读；页面只问有没有任务在跑（决定网格末尾留多少空）。
    val libraryTask = remember {
        derivedStateOf {
            LibraryTaskPolicy.current(
                builtin = builtinProgress,
                builtinName = builtinProgress?.let { p -> catalogView.entries.firstOrNull { it.id == p.voiceId }?.name },
                builtinCancellable = plazaJob?.isActive == true,
                builtinCancelling = plazaCancelling,
                communityImporting = communityImporting,
                communityStage = communityProgressText,
                communityPercent = communityProgressPercent,
                localImporting = downloading,
                localStage = downloadState,
                localPercent = progress,
                localCancellable = pthImportCancellable,
                localBuildingVariant = tail19Building,
            )
        }
    }
    val taskRunning by remember { derivedStateOf { libraryTask.value != null } }
    val miniBarVisible = currentRoleInfo != null || taskRunning
    val builtinRoleIds = remember(builtinLinks) { builtinLinks.values.toSet() }
    val visibleRoles = remember(roles, roleMeta, libraryFilter, query) {
        ModelLibraryFilter.apply(
            roles.distinctBy { it.modelId }, libraryFilter, query,
            name = { it.name },
            tags = { roleMeta[it.modelId]?.tags.orEmpty() },
            lastUsedAtMs = { roleMeta[it.modelId]?.lastUsedAtMs },
        )
    }
    val visibleEntries = remember(githubEntries, roleMeta, libraryFilter, query) {
        ModelLibraryFilter.apply(
            githubEntries.distinctBy { it.id }, libraryFilter, query,
            name = { it.name },
            tags = { it.tags.toSet() + roleMeta[it.id]?.tags.orEmpty() },
            lastUsedAtMs = { roleMeta[it.id]?.lastUsedAtMs },
        )
    }
    val communityCards = community.cards
    val sectionCount = when (sourceTab) {
        0 -> roles.size
        1 -> githubEntries.size
        else -> community.total?.toInt() ?: communityCards.size
    }
    val sectionLabel = when (sourceTab) {
        0 -> "音色"
        1 -> "内置音色"
        else -> "搜索结果"
    }
    val side = ModelLibraryGeometry.PAGE_SIDE_PADDING_DP.dp
    // 【镂空悬浮底栏】Shell 给的底部留白 = 胶囊占高 + 手势条 + 安全余量；网格末尾与贴底浮条都以它为准。
    val barClearanceDp = contentPadding.calculateBottomPadding().value
    // 顶部安全区：状态栏之外再让开收起态灵动岛；滚动内容在这条遮罩下淡出，不再压到 Tab 与状态栏图标。
    val topClearance = ModelLibraryGeometry.topClearanceDp(contentPadding.calculateTopPadding().value).dp
    val floatingBottom = FloatingBarGeometry.floatingBottomDp(barClearanceDp).dp

    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(ModelLibraryGeometry.GRID_COLUMNS),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = side,
                end = side,
                top = topClearance,
                // 迷你条可见时多留出迷你条高度 + 间距，保证最后一行能完整滚到迷你条上方。
                bottom = ModelLibraryGeometry.gridBottomPaddingDp(miniBarVisible, barClearanceDp).dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(ModelLibraryGeometry.GRID_SPACING_DP.dp),
            verticalArrangement = Arrangement.spacedBy(ModelLibraryGeometry.GRID_SPACING_DP.dp),
        ) {
            fullSpan("header") {
                ModelLibraryHeader(sectionCount, sectionLabel) { GlobalChannelPill(vm, onClick = onGoVmic) }
            }
            fullSpan("tabs") { ModelSourceTabs(sourceTab) { sourceTab = it } }
            // 【第二波 5a】标题下的控件由三行（Tab / 搜索 / 筛选胶囊排）压成两行：筛选收进搜索框右侧的一颗胶囊，
            // 点开浮出原筛选胶囊排；首屏多露一行封面。搜索词三个 Tab 共用。
            fullSpan("search") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    ModelSearchField(
                        query,
                        { query = it },
                        ModelSearchPolicy.hint(sourceTab),
                        Modifier.weight(1f),
                        onSearch = if (sourceTab == 2) ::searchModels else null,
                    )
                    if (sourceTab == 2) {
                        // 这一行直接压在雾面背景上（下面没有卡片）：按钮用正文黑，主色字留给卡片与弹层里的动作。
                        ModelActionPill(if (modelLoading) "搜索中…" else "搜索", onClick = ::searchModels)
                    } else {
                        ModelFilterButton(
                            selected = libraryFilter,
                            expanded = showFilters,
                            onToggle = { showFilters = !showFilters },
                            onSelect = { libraryFilter = it; showFilters = false },
                            onDismiss = { showFilters = false },
                        )
                        // T-119：音色多了以后不必滚到最底下才找得到导入。
                        if (sourceTab == 0) ModelActionPill("导入", onClick = { showImportChooser = true })
                    }
                }
            }
            // 【第二波 5b】导入 / 下载状态不再是网格顶部会被滚走的状态卡：改由底部任务条常驻显示，
            // 内置音色的进度另外直接画在对应封面上。

            when (sourceTab) {
                0 -> {
                    // T-135：音色多了不用一个个切过去开口试；正在搜索时让位给结果。
                    if (roles.isNotEmpty() && query.isBlank()) {
                        fullSpan("fitting") {
                            WhaleGroup {
                                WhaleRow(FittingCopy.TITLE, note = FittingCopy.ENTRY, onClick = vm::openListening, onClickLabel = FittingCopy.OPEN, last = true)
                            }
                        }
                    }
                    if (roles.isEmpty()) {
                        fullSpan("mine-empty") {
                            FirstVoiceCard(onBrowse = { sourceTab = 1 })
                        }
                    } else if (visibleRoles.isEmpty()) {
                        fullSpan("mine-filtered-empty") {
                            ModelEmptyCard(
                                if (libraryFilter == LibraryFilter.RECENT) "还没有最近用过的音色" else "没有符合条件的音色",
                                if (libraryFilter == LibraryFilter.ALL || libraryFilter == LibraryFilter.RECENT) "换个搜索词试试。"
                                else "导入的音色默认没有分类，点卡片右上角的「更多」设置。",
                            )
                        }
                    }
                    gridItems(visibleRoles, key = { "role:${it.modelId}" }) { role ->
                        val missing = roleIssues[role.modelId]
                        val selected = role.modelId == currentRole
                        val tags = roleMeta[role.modelId]?.tags.orEmpty()
                        val displayName = voiceDisplayName(role.name)
                        ModelCoverCard(
                            title = displayName,
                            subtitle = when {
                                missing != null -> "文件不全"
                                role.modelId in builtinRoleIds -> (listOf("内置") + tags).joinToString(" · ")
                                tags.isNotEmpty() -> tags.joinToString(" · ")
                                role.modelId.startsWith("disk:") -> "手机存储里的音色"
                                else -> "本机导入"
                            },
                            selected = selected,
                            subtitleWarn = missing != null,
                            subtitleLines = 1,
                            onClick = {
                                when {
                                    missing != null -> {
                                        // 缺的是哪个文件只写进诊断报告；用户要知道的是怎么办。
                                        RvcDiagnostics.record("音色 ${role.modelId} 文件不全：$missing")
                                        vm.postNotice("这个音色文件不全，用不了。先删掉，再重新导入")
                                    }
                                    selected -> showParams = true
                                    else -> vm.pickVoice(role.modelId)
                                }
                            },
                            onClickLabel = when {
                                missing != null -> "查看原因"
                                selected -> "打开音色参数"
                                else -> "使用该音色"
                            },
                            cover = { m -> RoleCoverView(role.name, role.dir, m, corner = 0.dp, revision = avatarRevision) },
                            onMenu = { manageTarget = role },
                            preview = if (missing == null) previewButton(role.modelId, displayName) else null,
                        )
                    }
                    gridItem("import-tile") { ImportModelTile(onClick = { showImportChooser = true }) }
                    fullSpan("mine-note") {
                        Text("支持 RVC 和 Applio 训练的音色。",
                            color = GlassPalette.groupFooterInk(), fontSize = WhaleType.Micro)
                    }
                }
                1 -> {
                    if (githubEntries.isNotEmpty()) {
                        // 主动刷新入口：真的重新拉一次官方目录（失败时保留当前列表并说明原因）。
                        fullSpan("builtin-refresh") {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    githubError?.let { "刷新失败，显示上次的列表：$it" } ?: if (catalogOrigins.isEmpty()) "官方精选"
                                    else "官方精选 ${catalogView.officialCount} 个 · 自定义源 ${catalogOrigins.size} 个",
                                    color = if (githubError != null) GlassPalette.WarnInk else GlassPalette.groupFooterInk(),
                                    fontSize = WhaleType.Micro,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                ModelActionPill("音色源", onClick = { showSources = true })
                                ModelActionPill(if (githubLoading) "刷新中…" else "刷新", onClick = ::refreshBuiltInModels)
                            }
                        }
                    }
                    if (customSources.any { it.enabled }) {
                        // 启用了任何自定义源：常驻免责声明与各源的刷新问题。
                        fullSpan("builtin-custom-note") {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(CatalogSources.DISCLAIMER, color = GlassPalette.WarnInk, fontSize = WhaleType.Micro, fontWeight = FontWeight(600))
                                customIssues.forEach { Text(it, color = GlassPalette.groupFooterInk(), fontSize = WhaleType.Micro, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                            }
                        }
                    }
                    if (githubLoading && githubEntries.isEmpty()) {
                        fullSpan("builtin-loading") { ModelEmptyCard("正在读取官方音色…", "第一次打开要联网。") }
                    }
                    if (!githubLoading && githubEntries.isEmpty()) {
                        fullSpan("builtin-empty") {
                            ModelSurfaceCard {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("还没读到官方音色", color = GlassPalette.Ink, fontSize = WhaleType.Body, fontWeight = FontWeight(700))
                                    Text(githubError ?: "稍后再刷新试试。",
                                        color = GlassPalette.Ink2, fontSize = WhaleType.Micro, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        ModelActionPill("刷新", accent = true, onClick = ::refreshBuiltInModels)
                                        ModelActionPill("音色源", onClick = { showSources = true })
                                    }
                                }
                            }
                        }
                    } else if (!githubLoading && visibleEntries.isEmpty()) {
                        fullSpan("builtin-filtered-empty") { ModelEmptyCard("没有符合条件的内置音色", "换个筛选或搜索词试试。") }
                    }
                    gridItems(visibleEntries, key = { "builtin:${it.id}" }) { entry ->
                        val installedRole = builtinLinks[entry.id]?.let { roleId -> roles.firstOrNull { it.modelId == roleId } }
                        val selected = installedRole != null && installedRole.modelId == currentRole
                        // 【第二波 5b】只有正在下载的那一张卡拿到进度（5% 档位）、正在试听的那一张拿到试听状态；其它卡不重组。
                        val entryProgress = remember(entry.id, installedRole == null) {
                            derivedStateOf { builtinProgress?.takeIf { installedRole == null && it.voiceId == entry.id } }
                        }.value
                        val listening = remember(entry.id) { derivedStateOf { audition.takeIf { it.voiceId == entry.id } } }.value
                        ModelCoverCard(
                            title = entry.name,
                            subtitle = when {
                                installedRole != null -> "已安装 · ${entry.license}"
                                entryProgress != null -> if (plazaCancelling) "正在取消…" else "${entryProgress.phase} · ${entryProgress.percent}%"
                                else -> ModelLibraryGeometry.builtinSizeLabel(entry.pth.size, entry.index?.size, entry.license)
                                    .let { size -> if (entry.id in catalogOrigins) "自定义源 · $size" else size }
                            },
                            selected = selected,
                            installed = installedRole != null,
                            subtitleLines = 1,
                            onClick = {
                                when {
                                    installedRole == null -> startBuiltinDownload(entry)
                                    selected -> showParams = true
                                    // 已安装：直接切过去并开始实时试听，不再重复下载。
                                    else -> togglePreview(installedRole.modelId)
                                }
                            },
                            onClickLabel = when {
                                installedRole == null -> "下载"
                                selected -> "打开音色参数"
                                else -> "切换并实时试听"
                            },
                            onDownload = if (installedRole == null && entryProgress == null) ({ startBuiltinDownload(entry) }) else null,
                            progress = entryProgress?.percent,
                            // 未下载且目录带试听音频：封面左下角「▶ 听原声 / 听转换」；已安装的照常走右下角的本地实时试听。
                            audition = entry.previewAudioUrl?.takeIf { installedRole == null && entryProgress == null }?.let { url ->
                                val source = entry.previewSource ?: PreviewAudioPolicy.Source.UNKNOWN
                                remember(entry.id, entry.name, url, source, listening) {
                                    CoverAuditionButton(
                                        active = listening != null,
                                        playing = listening?.playing == true,
                                        progress = BuiltinPreviewPlayer::progress,
                                        description = if (listening != null) "停止试听：${entry.name}" else "${source.note}：${entry.name}",
                                        label = source.chip,
                                        onClick = { BuiltinPreviewPlayer.toggle(context, entry.id, url) { message -> vm.postNotice(message) } },
                                    )
                                }
                            },
                            // 每张卡都占这两行：没装的写明试听放的是什么，装好的告诉人怎么听自己的变声。
                            note = if (installedRole != null) "已装好，点播放键听自己的变声" else entry.previewSource?.note ?: "没有试听",
                            cover = { m ->
                                // 已安装：优先本地封面（安装时已自动保存），缺失再回退远程；未安装：直接显示目录里的真实封面。
                                if (installedRole != null) RoleCoverView(installedRole.name, installedRole.dir, m, corner = 0.dp, revision = avatarRevision, fallbackCoverUrl = entry.coverUrl)
                                else RemoteCoverView(entry.name, entry.coverUrl, m)
                            },
                            preview = installedRole?.let { previewButton(it.modelId, entry.name) },
                        )
                    }
                    if (githubEntries.isNotEmpty()) {
                        fullSpan("builtin-note") {
                            Text("点封面下载。写着「原声」的是真人录音，不是变声效果；写着「转换」的是模型算出来的，但不是男声变女声。想知道自己变成什么样，要装好后点播放键听。",
                                color = GlassPalette.groupFooterInk(), fontSize = WhaleType.Micro)
                        }
                    }
                }
                else -> {
                    fullSpan("community-sort") {
                        val sorts = ModelScopeCatalog.SortBy.entries
                        WhaleSegmentedControl(
                            sorts.map { it.label }, sorts.indexOf(communitySort),
                            onSelect = { index ->
                                if (sorts[index] != communitySort) {
                                    communitySort = sorts[index]
                                    searchWords(communityWords)
                                }
                            },
                            onClickLabel = { "按「$it」排序" },
                        )
                    }
                    fullSpan("community-note") {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("搜到的是魔搭（modelscope.cn）上别人公开的模型，下载前请确认可以使用。",
                                color = GlassPalette.WarnInk, fontSize = WhaleType.Micro)
                            Text("知道是哪个仓库，可以直接粘贴它的链接，或输入「作者/仓库名」。",
                                color = GlassPalette.groupFooterInk(), fontSize = WhaleType.Micro)
                        }
                    }
                    modelError?.let { message -> fullSpan("community-error") { ModelEmptyCard("这次没有搜到", message) } }
                    gridItems(communityCards, key = { "ms:${it.repoId}" }) { model ->
                        val title = model.displayName ?: model.name
                        ModelCoverCard(
                            title = title,
                            subtitle = "${CommunityCardText.stats(model)}\n${CommunityCardText.updated(model)}",
                            selected = false,
                            onClick = { openModel(model) },
                            onClickLabel = "查看仓库文件",
                            note = "${CommunityCardText.license(model)}\n${model.author ?: model.namespace}",
                            cover = { m -> AstraArtwork(AstraArt.forVoice(title), m) },
                        )
                    }
                    if (community.more) {
                        fullSpan("community-more") {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                WhaleButton(
                                    if (loadingMore) "正在加载…" else "加载更多", ::loadMoreModels,
                                    Modifier.fillMaxWidth(), enabled = !loadingMore && !modelLoading,
                                )
                                moreError?.let { Text(it, color = GlassPalette.WarnInk, fontSize = WhaleType.Micro) }
                            }
                        }
                    } else if (community.page > 1) {
                        fullSpan("community-end") {
                            Text("已经到底了。", color = GlassPalette.groupFooterInk(), fontSize = WhaleType.Micro)
                        }
                    }
                }
            }
        }

        // 顶部安全区遮罩：状态栏与灵动岛下方实铺页面底色，滚上去的封面与 Tab 在这里淡出，不再压到状态栏图标。
        val topFade = ModelLibraryGeometry.TOP_FADE_DP.dp
        Box(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().height(topClearance + topFade)
                .background(GlassPalette.libraryTopScrim(topClearance / (topClearance + topFade))),
        )

        LibraryDock {
            val task = libraryTask.value
            if (task != null) {
                LibraryTaskBar(
                    task = task,
                    onCancel = {
                        when (task.kind) {
                            LibraryTaskPolicy.Kind.BUILTIN_DOWNLOAD -> {
                                plazaCancelling = true
                                plazaJob?.cancel()
                                vm.postNotice("已取消下载")
                            }
                            LibraryTaskPolicy.Kind.COMMUNITY_IMPORT -> communityImportJob?.cancel()
                            LibraryTaskPolicy.Kind.LOCAL_IMPORT -> if (pthImportCancellable) vm.cancelPthImport()
                        }
                    },
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .padding(horizontal = side)
                        .padding(bottom = floatingBottom),
                )
            } else if (currentRoleInfo != null) {
                CurrentVoiceMiniBar(
                    vm = vm,
                    role = currentRoleInfo,
                    avatarRevision = avatarRevision,
                    running = halActive,
                    onTogglePreview = { togglePreview(currentRoleInfo.modelId) },
                    onOpenParams = { showParams = true },
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .padding(horizontal = side)
                        .padding(bottom = floatingBottom),
                )
            }
        }
    }

    pthUri?.let { source ->
        WhaleDialog(
            title = "要一起选索引文件吗？",
            message = "已选 $pthName。有同名的 .index 就一起选上，没有就跳过。",
            onDismissRequest = { pthUri = null },
            secondary = WhaleDialogAction("跳过") { vm.importPth(source, null, pthName); pthUri = null },
            primary = WhaleDialogAction("选择 .index") { indexPicker.launch(arrayOf("*/*")) },
        )
    }
    if (confirmCommunity) {
        // 【第四波 7b】统一弹窗：「取消」在左，「我已核验，开始导入」在右。
        WhaleDialog(
            title = "下载前请确认",
            message = "这是别人公开的模型。请确认它的来源、许可和你的用途都合规，包括训练用的声音。公开可见不等于可以转发或商用。" +
                (communityModel?.let { model -> selectedPth?.let { CommunityFit.doubt(it.metadata, model) } }?.let { "\n\n另外，${it.note}。" } ?: ""),
            onDismissRequest = { confirmCommunity = false },
            secondary = WhaleDialogAction("取消") { confirmCommunity = false },
            primary = WhaleDialogAction("我已核验，开始导入") {
                confirmCommunity = false
                val model = communityModel
                val pth = selectedPth
                val index = selectedIndex
                if (model != null && pth != null && !pth.sha256.isNullOrBlank()) {
                    // 进度在页面底部的任务条上，文件列表挡着就看不见了。
                    closeModel()
                    if (pth.metadata.kind == ModelScopeCatalog.FileKind.ZIP) {
                        vm.importCommunityZip(pth)
                        return@WhaleDialogAction
                    }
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
                                index = index,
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
                            vm.postNotice(result.error ?: "已导入，在「我的音色」里")
                            if (imported != null) {
                                vm.refreshRoles().join()
                                vm.setCurrentRole(imported.roleId)
                                vm.showImported(imported.roleId)
                            }
                        } catch (_: CancellationException) {
                            vm.postNotice("导入已取消")
                        } finally {
                            communityImporting = false
                            communityImportJob = null
                        }
                    }
                }
            },
        )
    }
    manageTarget?.let { role ->
        val tail19 by androidx.compose.runtime.produceState<com.rvc.app.nativeengine.Tail19Status?>(null, role.modelId, developerUnlocked) {
            value = if (developerUnlocked && !role.modelId.startsWith("disk:")) vm.tail19StatusOf(role.modelId) else null
        }
        RoleCardMenuDialog(
            role = role,
            isCurrent = role.modelId == currentRole,
            tags = roleMeta[role.modelId]?.tags.orEmpty(),
            onDismiss = { manageTarget = null },
            onChangeCover = {
                avatarTargetId = role.modelId
                avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
            hasCustomCover = remember(role.dir, avatarRevision) { RoleManager.hasCustomCover(role.dir) },
            onRestoreCover = { vm.restoreDefaultCover(role.modelId) },
            onRename = { name, done ->
                vm.renameRole(role.modelId, name) { ok ->
                    done(ok)
                    if (ok) manageTarget = null
                }
            },
            onSetTags = { tags -> vm.setRoleTags(role.modelId, tags) },
            // 删除当前激活模型：ViewModel 删除事务先停止试听/注入，删除后自动切到下一个可用模型。
            onDelete = { vm.deleteRole(role.modelId) },
            tail19 = tail19,
            onBuildTail19 = {
                tail19TargetId = role.modelId
                tail19Picker.launch(arrayOf("*/*"))
            },
            onShowPassport = { passportOf = role },
        )
    }
    passportOf?.let { role ->
        role.passport?.let { ModelPassportSheet(role.name, it, onDismiss = { passportOf = null }) }
    }
    // 刚导入完：先看体检结果，再决定要不要用。
    justImported?.let { role ->
        role.passport?.let { passport ->
            ModelPassportSheet(
                role.name, passport,
                onDismiss = vm::dismissImported,
                onUse = if (role.modelId == currentRole) null else {
                    { vm.dismissImported(); vm.pickVoice(role.modelId) }
                },
            )
        }
    }
    if (showSources) {
        CatalogSourcesDialog(
            sources = customSources,
            officialUrl = githubInput,
            onChange = { next ->
                customSources = next
                // 停用 / 删除的源立即从列表剔除，归属表同步更新。
                catalogView = CatalogSources.withSources(catalogView, next)
                vm.setCustomCatalogIds(catalogView.origins.keys)
                sourcesChanged = true
                AppPrefs.of(context, PrefStore.MAIN).edit().putString(CatalogSources.PREF_KEY, CatalogSources.encode(next)).apply()
            },
            onDismiss = {
                showSources = false
                // 关闭时才重新拉取一次目录（连续增删不会触发多次网络请求）。
                if (sourcesChanged) {
                    sourcesChanged = false
                    refreshBuiltInModels(force = true)
                }
            },
        )
    }
    if (showImportChooser) {
        ImportChooserDialog(
            onPth = { pthPicker.launch(arrayOf("*/*")) },
            onZip = { zipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
            onBatch = { batchPicker.launch(arrayOf("*/*")) },
            onDismiss = { showImportChooser = false },
        )
    }
    val paramsRole = roles.firstOrNull { it.modelId == currentRole }
    if (showParams && paramsRole != null) {
        VoiceParamsSheet(vm = vm, roleName = paramsRole.name, onDismiss = { showParams = false })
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
                if (file.metadata.kind == ModelScopeCatalog.FileKind.INDEX) {
                    selectedIndex = if (selectedIndex?.metadata?.path == file.metadata.path) null else file
                    // 压缩包里的索引装的时候自己配，不和外面的混着选。
                    if (selectedPth?.metadata?.kind == ModelScopeCatalog.FileKind.ZIP) selectedPth = null
                } else {
                    val picked = file.takeIf { selectedPth?.metadata?.path != it.metadata.path }
                    selectedPth = picked
                    selectedIndex = picked?.let { ModelScopeSelectionPolicy.uniqueSiblingIndex(it, modelFiles) }
                }
            },
            onImport = {
                val hopeless = selectedPth?.let { CommunityFit.doubt(it.metadata, model) }?.takeIf { it.blocks }
                when {
                    // 审查 C04：没选权重时点「下载并导入」要说清楚，不能毫无反应。
                    selectedPth == null -> filesError = "请先选一个 .pth 或 .zip 文件"
                    selectedPth?.sha256.isNullOrBlank() -> filesError = "这个文件无法确认是不是原版，不能下载"
                    hopeless != null -> filesError = hopeless.note
                    selectedIndex != null && selectedIndex?.sha256.isNullOrBlank() -> filesError = "这个 .index 无法确认是不是原版，不能下载"
                    else -> confirmCommunity = true
                }
            },
            onDismiss = ::closeModel,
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
        // 弹窗直接浮在暗化层上，底必须不透明；页面里的说明卡才用半透明的分组卡材质。
        val shape = RoundedCornerShape(GlassPalette.cardRadius().dp)
        Column(
            Modifier.fillMaxWidth().heightIn(max = 720.dp).clip(shape).background(GlassPalette.sheetSurface())
                .border(1.dp, GlassPalette.sheetRim(), shape).padding(BusHomeGeometry.CARD_PADDING_DP.dp),
        ) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ModelActionPill("返回", onClick = onDismiss)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(model.displayName ?: model.name, color = GlassPalette.Ink, fontSize = WhaleType.Headline, fontWeight = FontWeight(700), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${model.author ?: model.namespace} · ${CommunityCardText.stats(model)} · ${CommunityCardText.updated(model)}", color = GlassPalette.Ink2, fontSize = WhaleType.Micro)
                    }
                }
                Text(model.description.orEmpty().ifBlank { "暂无简介" }, color = GlassPalette.Ink2, fontSize = WhaleType.Micro, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(CommunityCardText.license(model), color = GlassPalette.WarnInk, fontSize = WhaleType.Micro)
                ModelInput(filter, onFilter, "按文件名筛选")
                if (loading) {
                    Text("正在读取文件列表…", color = GlassPalette.Ink2, fontSize = WhaleType.Micro)
                } else {
                    val query = filter.trim().lowercase()
                    val visibleFiles = remember(files, query) {
                        if (query.isBlank()) files else files.filter { it.metadata.path.lowercase().contains(query) }
                    }
                    error?.let { Text(it, color = GlassPalette.WarnInk, fontSize = WhaleType.Micro) }
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        items(visibleFiles, key = { it.metadata.path }) { sourceFile ->
                            val file = sourceFile.metadata
                            val selected = (if (file.kind == ModelScopeCatalog.FileKind.INDEX) selectedIndex else selectedPth)?.metadata?.path == file.path
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = WhaleDialogPolicy.MIN_TOUCH_DP.dp).clip(WhaleRadius.Small)
                                    .background(if (selected) GlassPalette.primarySoft() else GlassPalette.SurfaceAlt)
                                    .clickable(role = Role.Checkbox, onClickLabel = if (selected) "取消选择" else "选择") { onSelect(sourceFile) }
                                    .semantics { stateDescription = if (selected) "已选" else "未选" }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                // 【第四波 8b】矢量勾选 / 空心圈，不再依赖字体里的 ✓ ○ 字符。
                                Box(
                                    Modifier.size(18.dp).clip(CircleShape)
                                        .border(1.4.dp, if (selected) GlassPalette.Primary else GlassPalette.Ink3, CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (selected) WhaleGlyphIcon(WhaleGlyph.CHECK, tint = GlassPalette.Primary, size = 12.dp)
                                }
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(file.path, color = GlassPalette.Ink2, fontSize = WhaleType.Micro, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text("${file.kind} · ${(file.sizeBytes / 1048576).coerceAtLeast(1)} MB", color = GlassPalette.Ink3, fontSize = WhaleType.Micro)
                                    remember(file, model) { CommunityFit.doubt(file, model) }?.let { Text(it.note, color = GlassPalette.WarnInk, fontSize = WhaleType.Micro) }
                                }
                            }
                        }
                    }
                }
                // T-111：弹窗本身已是一张卡，底部操作区用发丝线分开，不再卡中套卡。
                WhaleHairline()
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = selectedPth?.metadata?.path?.let { "已选 $it" } ?: "还没有选 .pth 或 .zip",
                        color = GlassPalette.Ink2,
                        fontSize = WhaleType.Micro,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    selectedIndex?.metadata?.path?.let {
                        Text("索引 $it", color = GlassPalette.Ink3, fontSize = WhaleType.Micro, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    ModelActionPill("下载并导入${if (selectedIndex != null) "（含索引）" else ""}", accent = true, onClick = onImport)
                }
            }
        }
    }
}

@Composable
private fun ModelSourceTabs(selected: Int, onSelect: (Int) -> Unit) {
    WhaleSegmentedControl(listOf("我的音色", "内置音色", "魔搭社区"), selected, onSelect)
}

/** 底部浮条自成一个重组范围：任务文字变了只重组这一条，上面的网格不动。 */
@Composable
private fun LibraryDock(content: @Composable () -> Unit) = content()

/** 封面卡只和封面卡互相复用：滚出屏幕的卡片换个音色就能再用，不会被拿去改成标题行，反过来也一样。 */
private const val COVER_CARD = "cover-card"

private fun LazyGridScope.fullSpan(key: String, content: @Composable () -> Unit) =
    item(key = key, span = { GridItemSpan(maxLineSpan) }, contentType = key) { content() }

private fun LazyGridScope.gridItem(key: String, content: @Composable () -> Unit) =
    item(key = key, contentType = key) { content() }

private fun <T> LazyGridScope.gridItems(list: List<T>, key: (T) -> Any, content: @Composable (T) -> Unit) =
    items(count = list.size, key = { index -> key(list[index]) }, contentType = { COVER_CARD }) { index -> content(list[index]) }

@Composable
private fun ModelSurfaceCard(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    // T-111：与其它页面的分组卡同一块材质、同一圆角与内边距，不再是单独的 16 圆角 + 13dp 实色卡。
    Column(modifier.fillMaxWidth().whaleGroupSurface().padding(BusHomeGeometry.CARD_PADDING_DP.dp), content = content)
}

/** 一个音色都没有时的第一步：先去装内置音色，或用下面的「导入音色」装自己的。 */
@Composable
private fun FirstVoiceCard(onBrowse: () -> Unit) {
    ModelSurfaceCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("添加第一个音色", color = GlassPalette.Ink, fontSize = WhaleType.Headline, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG))
                Text("先装一个内置音色，或者导入自己的 .pth、.zip。", color = GlassPalette.Ink2, fontSize = WhaleType.Callout)
            }
            AstraArtwork(AstraArt.Jelly, Modifier.width(112.dp).height(96.dp), plate = false)
        }
        Spacer(Modifier.height(12.dp))
        WhaleButton("浏览内置音色", onClick = onBrowse, modifier = Modifier.fillMaxWidth(), style = WhaleButtonStyle.PRIMARY)
    }
}

@Composable
private fun ModelEmptyCard(title: String, detail: String) {
    ModelSurfaceCard {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = GlassPalette.Ink, fontSize = WhaleType.Body, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG))
            Text(detail, color = GlassPalette.Ink2, fontSize = WhaleType.Micro)
        }
    }
}

@Composable
private fun ModelInput(value: String, onValue: (String) -> Unit, hint: String, modifier: Modifier = Modifier) {
    BasicTextField(value = value, onValueChange = onValue, modifier = modifier.fillMaxWidth()
        .clip(WhaleRadius.Small).background(GlassPalette.SurfaceAlt).border(1.dp, GlassPalette.LineStrong, WhaleRadius.Small)
        .padding(horizontal = 12.dp, vertical = 12.dp), singleLine = true, textStyle = androidx.compose.ui.text.TextStyle(color = GlassPalette.Ink, fontSize = WhaleType.Caption),
        decorationBox = { inner -> Box { if (value.isEmpty()) Text(hint, color = GlassPalette.Ink3, fontSize = WhaleType.Caption); inner() } })
}
