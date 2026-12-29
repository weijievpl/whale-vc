package com.rvc.app

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import com.rvc.app.ui.design.WhaleGlyph
import com.rvc.app.ui.design.WhaleSegmentedControl
import androidx.core.content.ContextCompat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withStarted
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
    val place = vm.libraryPlace
    var sourceTab by place::tab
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
    // 从社区切到别的来源，样音也停。
    LaunchedEffect(sourceTab) { if (sourceTab != ModelSearchPolicy.COMMUNITY) SamplePlayer.stop() }
    val roleMeta by vm.roleMeta.collectAsStateWithLifecycle()
    // 试机音色归属：目录 ID → 本地角色 ID（安装时写入的关联文件 + 老用户同名安全匹配回填）。
    val builtinLinks by vm.builtinLinks.collectAsStateWithLifecycle()
    // 离开音色库 / 切到后台：立即停止并释放试听播放器。
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) BuiltinPreviewPlayer.stop()
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) SamplePlayer.stop()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            BuiltinPreviewPlayer.stop()
            SamplePlayer.stop()
        }
    }
    var libraryFilter by remember { mutableStateOf(LibraryFilter.ALL) }
    var queries by place::queries
    // 搜索、翻页和收藏都在 ViewModel 里：离开这一页、屏幕转一下，回来还是原样。
    val plaza = vm.plaza
    val community by plaza.view.collectAsStateWithLifecycle()
    var showFilters by remember { mutableStateOf(false) }
    var showImportChooser by remember { mutableStateOf(false) }
    var showParams by remember { mutableStateOf(false) }
    var pthUri by remember { mutableStateOf<Uri?>(null) }
    var pthName by remember { mutableStateOf("") }
    var confirmCommunity by remember { mutableStateOf(false) }
    var communityImportJob by remember { mutableStateOf<Job?>(null) }
    var communityImporting by remember { mutableStateOf(false) }
    var communityProgressText by remember { mutableStateOf("正在准备…") }
    var communityProgressPercent by remember { mutableIntStateOf(0) }

    // 目录地址和自己加的音色源都在后台读，读到之前先用官方的。
    var githubInput by remember { mutableStateOf(ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL) }
    // 复审 #8：条目 / 来源 / 最近成功官方列表 / 请求代际作为一个值原子发布。
    var catalogView by remember { mutableStateOf(CatalogSources.View()) }
    var githubError by remember { mutableStateOf<String?>(null) }
    var githubLoading by remember { mutableStateOf(false) }
    // PR 4：自定义模型仓库订阅（默认空：只有官方源）。
    var customSources by remember { mutableStateOf(emptyList<CatalogSources.Source>()) }
    var sourcesLoaded by remember { mutableStateOf(false) }
    var customIssues by remember { mutableStateOf(emptyList<String>()) }
    var showSources by remember { mutableStateOf(false) }
    // 「试机音色」抽屉，和它里面显示的那句话。
    var showStarters by remember { mutableStateOf(false) }
    var starterSaid by remember { mutableStateOf<String?>(null) }
    var sourcesChanged by remember { mutableStateOf(false) }
    // 【第二波 5b】只订阅需要的两样：安装完成的角色 ID，与按 5% 档位去重后的试机音色下载进度
    // （下载器按数据块回调，旧版每块都会重组整页）。
    val lastInstalledRoleId by remember {
        VoicePlazaController.state.map { it.lastInstalledRoleId }.distinctUntilChanged()
    }.collectAsState(initial = VoicePlazaController.state.value.lastInstalledRoleId)
    val builtinProgress by remember {
        VoicePlazaController.state
            .map { DownloadProgressPolicy.view(it.activeImport?.voiceId, it.activeImport?.percent) }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)
    // 本页发起的试机音色下载任务：只有持有真实 Job 时才给「取消」（零假按钮）。
    var plazaJob by remember { mutableStateOf<Job?>(null) }
    var plazaCancelling by remember { mutableStateOf(false) }
    // 页面只关心「有没有在下载」；走到百分之几由抽屉里那张卡和底部浮条自己读，整页不跟着重组。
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
        val begun = CatalogSources.beginRefresh(catalogView)
        catalogView = begun
        val gen = begun.requestGen
        githubLoading = true
        githubError = null
        scope.launch {
            val (url, saved) = withContext(Dispatchers.IO) {
                (AppPrefs.of(context, PrefStore.MAIN).getString(PREF_GITHUB_CATALOG, null) ?: ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL) to
                    CatalogSources.decode(AppPrefs.of(context, PrefStore.MAIN).getString(CatalogSources.PREF_KEY, null))
            }
            githubInput = url
            // 只有头一次拿存着的那份；之后以页面上改过的为准。
            if (!sourcesLoaded) customSources = saved
            sourcesLoaded = true
            val officialUrl = githubInput
            val enabledSources = customSources.filter { it.enabled }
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
        starterSaid = null
        val job = VoicePlazaController.launchInstall(context, entry) { message ->
            starterSaid = message
            vm.postNotice(message)
        }
        // 已有下载在跑时，新任务会立刻以「已有音色正在下载」结束：保留正在跑的那个 Job 供「取消」。
        if (plazaJob?.isActive != true) {
            plazaJob = job
            plazaCancelling = false
        }
    }

    fun cancelBuiltinDownload() {
        plazaCancelling = true
        plazaJob?.cancel()
        vm.postNotice("已取消下载")
    }

    LaunchedEffect(lastInstalledRoleId) {
        val id = lastInstalledRoleId ?: return@LaunchedEffect
        VoicePlazaController.consumeLastInstalledRole(id)
        // 归属文件与目录标签已在安装事务里落盘（角色 ID 由显示名生成，不等于目录 ID）；这里只重扫并切过去。
        vm.refreshRoles().join()
        vm.pickVoice(id)
        showStarters = false
        starterSaid = null
        vm.postNotice("安装完成，已经换成这个音色")
    }
    // 拿到目录或本地角色变化后对一次账：算「已安装」，并给老版本按显示名装下的内置角色回填归属 / 标签 / 参考基频。
    // 对账用全部认得的条目：不再摆出来的那几个，老用户装过的照样要认得。
    LaunchedEffect(catalogView.entries, catalogView.lastOfficial, roles) { vm.linkBuiltinCatalog(catalogView.known) }
    LaunchedEffect(sourceTab) {
        showFilters = false
        if (sourceTab != ModelSearchPolicy.COMMUNITY) plaza.leave()
        // 这一页会提前在后台搭好：真的打开之前，不联网也不读文件。
        lifecycleOwner.withStarted { }
        // 两个试机音色随安装包带着，先摆出来，不等网络。
        if (catalogView.bundled.isEmpty()) {
            val bundled = withContext(Dispatchers.IO) { runCatching { StarterVoices.bundled(context) }.getOrDefault(emptyList()) }
            catalogView = CatalogSources.withBundled(catalogView, bundled)
        }
        // 首次打开音色库静默拉一次官方目录，老用户以前装的音色才能及时对账回填。
        if (catalogView.requestGen == 0L) refreshBuiltInModels()
        if (sourceTab == ModelSearchPolicy.COMMUNITY) plaza.enter(queries[ModelSearchPolicy.COMMUNITY]) else plaza.warmUp()
    }
    // 从别的页或别的应用回来：列表还是那份，放太久了才悄悄换新。
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) { if (place.tab == ModelSearchPolicy.COMMUNITY) plaza.freshen() }
    }
    LaunchedEffect(community.direct) {
        if (community.direct != null) plaza.takeDirect()?.let(vm.repos::open)
    }
    // 打开抽屉时再拉一次新；两个试机音色不等它。
    LaunchedEffect(showStarters) { if (showStarters) refreshBuiltInModels() }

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
    fun liveKey(roleId: String, name: String): VoiceKey {
        val icon by remember(roleId) { derivedStateOf { LibraryPreviewPolicy.icon(roleId, currentRole, halActive) } }
        return remember(roleId, name, icon) {
            val on = icon == LibraryPreviewPolicy.Icon.STOP
            VoiceKey(
                on = on,
                description = if (on) "停止实时试听：$name" else "切换到 $name 并实时试听",
                state = if (on) "试听中" else "未试听",
                motion = if (on) VoiceMotion.Live else VoiceMotion.Rest,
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
    // 角色 → 装它的那条目录编号；不是从官方目录或音色源装的就没有。
    val catalogIds = remember(builtinLinks) { builtinLinks.entries.associate { (id, roleId) -> roleId to id } }
    val columns = ModelLibraryGeometry.columns(LocalConfiguration.current.screenWidthDp)
    val myQuery = queries[ModelSearchPolicy.MINE]
    val visibleRoles = remember(roles, roleMeta, libraryFilter, myQuery) {
        ModelLibraryFilter.apply(
            roles.distinctBy { it.modelId }, libraryFilter, myQuery,
            name = { it.name },
            tags = { roleMeta[it.modelId]?.tags.orEmpty() },
            lastUsedAtMs = { roleMeta[it.modelId]?.lastUsedAtMs },
        )
    }
    val mine = sourceTab == ModelSearchPolicy.MINE
    val side = ModelLibraryGeometry.PAGE_SIDE_PADDING_DP.dp
    // 【镂空悬浮底栏】Shell 给的底部留白 = 胶囊占高 + 手势条 + 安全余量；网格末尾与贴底浮条都以它为准。
    val barClearanceDp = contentPadding.calculateBottomPadding().value
    // 顶部安全区：状态栏之外再让开收起态灵动岛。内容滚上去时和别的页一样，只有外壳那层状态栏渐隐。
    val topClearance = ModelLibraryGeometry.topClearanceDp(contentPadding.calculateTopPadding().value).dp
    val floatingBottom = FloatingBarGeometry.floatingBottomDp(barClearanceDp).dp
    // 键盘升降时高度逐帧在变：算成「收不收」这一个结果，只在变了的那一下重画浮条。
    val ime = WindowInsets.ime
    val navigation = WindowInsets.navigationBars
    val density = LocalDensity.current
    val dockVisible = remember(ime, navigation, density) {
        derivedStateOf { FloatingBarGeometry.dockVisible(ime.getBottom(density), navigation.getBottom(density)) }
    }

    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            state = rememberLibraryGrid(place),
            columns = GridCells.Fixed(columns),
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
                ModelLibraryHeader(if (mine) "共 ${roles.size} 个音色" else CommunityCardText.header(community)) { GlobalChannelPill(vm, onClick = onGoVmic) }
            }
            fullSpan("tabs") { WhaleSegmentedControl(ModelSearchPolicy.TABS, sourceTab, { sourceTab = it }) }
            // 【第二波 5a】标题下的控件由三行（Tab / 搜索 / 筛选胶囊排）压成两行：筛选收进搜索框右侧的一颗胶囊，
            // 点开浮出原筛选胶囊排；首屏多露一行音色。
            fullSpan("search") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    ModelSearchField(
                        queries[sourceTab],
                        { queries = queries.with(sourceTab, it) },
                        ModelSearchPolicy.hint(sourceTab),
                        Modifier.weight(1f),
                        onSearch = if (mine) null else ({ plaza.submit(queries[ModelSearchPolicy.COMMUNITY]) }),
                        unsent = !mine && queries[sourceTab].isNotBlank() && ModelSearchPolicy.shouldAutoSearch(community.asked, queries[sourceTab]),
                    )
                    if (!mine) {
                        CommunityFilterButton(
                            pick = community.pick,
                            expanded = showFilters,
                            onToggle = { showFilters = !showFilters },
                            onPick = plaza::pick,
                            onDismiss = { showFilters = false },
                        )
                    } else {
                        ModelFilterButton(
                            selected = libraryFilter,
                            expanded = showFilters,
                            onToggle = { showFilters = !showFilters },
                            onSelect = { libraryFilter = it; showFilters = false },
                            onDismiss = { showFilters = false },
                        )
                        // T-119：音色多了以后不必滚到最底下才找得到导入。
                        ModelActionPill("导入", onClick = { showImportChooser = true })
                    }
                }
            }
            // 【第二波 5b】导入 / 下载状态不再是网格顶部会被滚走的状态卡：改由底部任务条常驻显示，
            // 试机音色的进度另外直接画在抽屉里对应的卡片上。

            when (sourceTab) {
                ModelSearchPolicy.MINE -> {
                    // T-135：音色多了不用一个个切过去开口试；正在搜索时让位给结果。
                    if (roles.isNotEmpty() && myQuery.isBlank()) {
                        fullSpan("fitting") {
                            WhaleGroup {
                                WhaleRow(FittingCopy.TITLE, note = FittingCopy.ENTRY, onClick = vm::openListening, onClickLabel = FittingCopy.OPEN)
                                WhaleRow(StarterVoices.TITLE, value = StarterVoices.entryNote(builtinLinks), onClick = { showStarters = true }, onClickLabel = "打开试机音色", last = true)
                            }
                        }
                    }
                    if (roles.isEmpty()) {
                        fullSpan("mine-empty") {
                            FirstVoiceCard(onStarters = { showStarters = true }, onCommunity = { sourceTab = ModelSearchPolicy.COMMUNITY })
                        }
                    } else if (visibleRoles.isEmpty()) {
                        fullSpan("mine-filtered-empty") {
                            ModelEmptyCard(
                                if (libraryFilter == LibraryFilter.RECENT) "还没有最近用过的音色" else "没有符合条件的音色",
                                if (libraryFilter == LibraryFilter.ALL || libraryFilter == LibraryFilter.RECENT) "换个搜索词试试。"
                                else "导入的音色默认没有分类，点卡片右边的「更多」设置。",
                            )
                        }
                    }
                    gridItems(visibleRoles, key = { "role:${it.modelId}" }) { role ->
                        val missing = roleIssues[role.modelId]
                        val selected = role.modelId == currentRole
                        val meta = roleMeta[role.modelId]
                        val displayName = voiceDisplayName(role.name)
                        VoiceCard(
                            title = displayName,
                            labels = if (missing != null) "文件不全" else VoiceLabel.line(
                                meta?.tags.orEmpty(), VoiceLabel.originOf(role.modelId, catalogIds[role.modelId], meta?.community == true),
                            ),
                            selected = selected,
                            warn = missing != null,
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
                            key = if (missing == null) liveKey(role.modelId, displayName) else null,
                            photo = remember(role.dir, avatarRevision) { VoicePhoto(role.dir, avatarRevision) },
                            onMenu = { manageTarget = role },
                        )
                    }
                    gridItem("import-tile") { ImportModelTile(onClick = { showImportChooser = true }) }
                    fullSpan("mine-note") {
                        Text("支持 RVC 和 Applio 训练的音色。",
                            color = GlassPalette.groupFooterInk(), fontSize = WhaleType.Micro)
                    }
                }
                else -> {
                    fullSpan("community-topics") {
                        val topics = CommunityTopic.entries
                        val lit = if (community.starsOpen) 0 else CommunityTopic.of(community.asked)?.let { topics.indexOf(it) + 1 } ?: -1
                        ChoiceChips(listOf(STARS) + topics.map { it.label }, lit, onClickLabel = { if (it == STARS) "看收藏的仓库" else "搜索$it" }, firstGlyph = WhaleGlyph.STARRED) { index ->
                            if (index == 0) {
                                plaza.openStars(!community.starsOpen)
                            } else {
                                queries = queries.with(ModelSearchPolicy.COMMUNITY, topics[index - 1].word)
                                plaza.submit(topics[index - 1].word)
                            }
                        }
                    }
                    val cards = community.cards
                    if (community.starsOpen) {
                        if (cards.isEmpty()) fullSpan("community-error") { ModelEmptyCard("还没有收藏", "点仓库卡片右上角的星，常用的就留在这里，下次一点就到。") }
                    } else if (community.error != null) {
                        fullSpan("community-error") { ModelEmptyCard(if (community.results.issues.isEmpty()) "这次没有搜到" else "这次没搜成", community.error.orEmpty()) }
                    } else if (cards.isEmpty() && community.hidden > 0) {
                        fullSpan("community-error") { ModelEmptyCard("搜到的都导入不了", CommunityCardText.hidden(community).orEmpty()) }
                    } else if (cards.isNotEmpty()) {
                        CommunityCardText.unsaid(community.results)?.let { fullSpan("community-unsaid") { Text(it, color = GlassPalette.groupFooterInk(), fontSize = WhaleType.Micro) } }
                    }
                    val dated = community.pick.sort == ModelScopeCatalog.SortBy.UPDATED && !community.starsOpen
                    val open: (ModelScopeCatalog.ModelCard) -> Unit = { card ->
                        if (!card.outside) vm.repos.open(card) else if (!RepoLinks.openPage(context, card)) vm.postNotice("没找到浏览器，打不开原页")
                    }
                    items(cards.size, key = { cards[it].key }, contentType = { "community-card" }) { index ->
                        val model = cards[index]
                        val fold = community.folds[model.key]
                        CommunityCard(
                            model, starred = community.isStarred(model), dated = dated, onStar = { plaza.star(model) }, onOpen = open,
                            rank = community.ranks[model.key], fold = fold, onFold = { if (fold != null) plaza.unfold(fold) },
                            onListen = vm::listen,
                        )
                    }
                    if (!community.starsOpen) {
                        val results = community.results
                        if (results.more && !community.searching) {
                            fullSpan("community-more") {
                                val busy = community.loadingMore || results.waiting.isNotEmpty()
                                WhaleButton(
                                    if (busy) "正在加载…" else if (results.cards.isEmpty() && results.issues.isNotEmpty()) "再试一次" else "加载更多", plaza::more,
                                    Modifier.fillMaxWidth(), enabled = !busy,
                                )
                            }
                        } else if (results.turned) {
                            fullSpan("community-end") {
                                Text("已经到底了。", color = GlassPalette.groupFooterInk(), fontSize = WhaleType.Micro)
                            }
                        }
                        // 一张卡都没有时，原因已经写在上面那张卡里了。
                        val trouble = CommunityCardText.trouble(results).takeIf { results.cards.isNotEmpty() && !community.loadingMore }
                            ?: "这次没连上，摆着的是之前搜到的。".takeIf { community.old }
                        val hidden = CommunityCardText.hidden(community).takeIf { cards.isNotEmpty() }
                        if (trouble != null || hidden != null) {
                            fullSpan("community-foot") {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    trouble?.let { Text(it, color = GlassPalette.onPage(GlassPalette.WarnInk), fontSize = WhaleType.Micro) }
                                    hidden?.let { Text(it, color = GlassPalette.groupFooterInk(), fontSize = WhaleType.Micro) }
                                }
                            }
                        }
                    }
                }
            }
        }

        LibraryDock {
            val task = libraryTask.value
            if (!dockVisible.value) {
                // 正在打字：浮条让开，收起键盘就回来。
            } else if (task != null) {
                LibraryTaskBar(
                    task = task,
                    onCancel = {
                        when (task.kind) {
                            LibraryTaskPolicy.Kind.BUILTIN_DOWNLOAD -> cancelBuiltinDownload()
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
        val chosen = remember { vm.repos.view.value }
        // 【第四波 7b】统一弹窗：「取消」在左，「我已核验，开始导入」在右。
        WhaleDialog(
            title = "下载前请确认",
            message = "这是别人公开的模型。请确认它的来源、许可和你的用途都合规，包括训练用的声音。公开可见不等于可以转发或商用。" +
                chosen?.picked?.doubt?.let { "\n\n另外，${it.note}。" }.orEmpty(),
            onDismissRequest = { confirmCommunity = false },
            secondary = WhaleDialogAction("取消") { confirmCommunity = false },
            primary = WhaleDialogAction("我已核验，开始导入") {
                confirmCommunity = false
                val model = chosen?.card
                val pth = chosen?.picked?.main
                val index = chosen?.index
                if (model != null && pth != null && !pth.sha256.isNullOrBlank()) {
                    // 进度在页面底部的任务条上，文件列表挡着就看不见了。
                    vm.repos.close()
                    if (pth.metadata.kind == ModelScopeCatalog.FileKind.ZIP) {
                        vm.importCommunityZip(model, pth)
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
                            if (imported == null) vm.repos.forget(model)
                            vm.postNotice(result.error ?: "已导入，在「我的音色」里")
                            if (imported != null) {
                                vm.markCommunityVoices(listOf(imported.roleId))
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
    if (showSources && sourcesLoaded) {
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
    if (showStarters) {
        StarterSheet(
            vm = vm,
            view = catalogView,
            desk = StarterDesk(
                refreshing = githubLoading,
                offline = githubError,
                customNotes = customIssues.takeIf { customSources.any { it.enabled } },
                said = starterSaid,
                cancelling = plazaCancelling,
                cancellable = { plazaJob?.isActive == true },
            ),
            onSay = { starterSaid = it },
            onDownload = ::startBuiltinDownload,
            onCancel = ::cancelBuiltinDownload,
            onUse = { role -> showStarters = false; vm.pickVoice(role.modelId) },
            onSources = { showSources = true },
            onRefresh = ::refreshBuiltInModels,
            onCommunity = { showStarters = false; sourceTab = ModelSearchPolicy.COMMUNITY },
            onDismiss = { showStarters = false; starterSaid = null },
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
    RepoSheet(vm, onImport = { if (vm.repos.mayImport()) confirmCommunity = true })
}

/** 底部浮条自成一个重组范围：任务文字变了只重组这一条，上面的网格不动。 */
@Composable
private fun LibraryDock(content: @Composable () -> Unit) = content()

/** 常用词最前面那颗：不是搜索，是看自己收藏的。 */
private const val STARS = "收藏"

/** 音色卡只和音色卡互相复用：滚出屏幕的卡片换个音色就能再用，不会被拿去改成标题行，反过来也一样。 */
private const val VOICE_CARD = "voice-card"

private fun LazyGridScope.fullSpan(key: String, content: @Composable () -> Unit) =
    item(key = key, span = { GridItemSpan(maxLineSpan) }, contentType = key) { content() }

private fun LazyGridScope.gridItem(key: String, content: @Composable () -> Unit) =
    item(key = key, contentType = key) { content() }

private fun <T> LazyGridScope.gridItems(list: List<T>, key: (T) -> Any, content: @Composable (T) -> Unit) =
    items(count = list.size, key = { index -> key(list[index]) }, contentType = { VOICE_CARD }) { index -> content(list[index]) }

@Composable
private fun ModelSurfaceCard(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    // T-111：与其它页面的分组卡同一块材质、同一圆角与内边距，不再是单独的 16 圆角 + 13dp 实色卡。
    Column(modifier.fillMaxWidth().whaleGroupSurface().padding(BusHomeGeometry.CARD_PADDING_DP.dp), content = content)
}

/** 一个音色都没有时的第一步：先装一个试机音色，或者直接去社区广场挑；导入自己的在下面那张卡。 */
@Composable
private fun FirstVoiceCard(onStarters: () -> Unit, onCommunity: () -> Unit) {
    ModelSurfaceCard {
        Text("添加第一个音色", color = GlassPalette.Ink, fontSize = WhaleType.Headline, fontWeight = FontWeight(WhaleGroupPolicy.WEIGHT_STRONG))
        Text(
            "先装一个试机音色把变声试通，或者去社区广场挑喜欢的。",
            Modifier.padding(top = 4.dp), color = GlassPalette.Ink2, fontSize = WhaleType.Callout,
        )
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WhaleButton("试机音色", onClick = onStarters, modifier = Modifier.weight(1f), style = WhaleButtonStyle.PRIMARY)
            WhaleButton("社区广场", onClick = onCommunity, modifier = Modifier.weight(1f))
        }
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
