package com.rvc.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rvc.app.audio.calm
import com.rvc.app.pthimport.BlendMade
import com.rvc.app.pthimport.BlendRefused
import com.rvc.app.pthimport.ModelCheck
import com.rvc.app.pthimport.VoiceBlender
import com.rvc.app.rack.withMicOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt
import com.rvc.app.inject.InjectMode
import com.rvc.app.inject.WhaleShizukuLauncher
import com.rvc.app.pthimport.IndexConvert
import com.rvc.app.pthimport.PthConvert
import com.rvc.app.pthimport.PthImportCancelled
import com.rvc.app.pthimport.PthImportErrors
import com.rvc.app.pthimport.PthInstall
import com.rvc.app.pthimport.VoiceNames
import com.rvc.app.pthimport.VoicePackage
import com.rvc.app.pthimport.VoiceSource
import com.rvc.app.update.Updater
import com.rvc.app.nativeengine.NativeBaseModels
import com.rvc.app.nativeengine.NativeModelStore
import org.json.JSONObject

/** 反复用到的提示只写一处，说法才不会越写越不一样。 */
private const val BUSY = "正在下载或导入，请等它完成"

/** 调色没做成时那句话的开头，AI 那边不要它。 */
internal const val BLEND_FAILED = "没能调成："
private const val PICK_VOICE = "请先在「音色」页选一个音色"
private const val VOICE_GONE = "未找到这个音色，可能已经被删除"
private const val OLD_VOICE = "旧版音色无法使用，请用原来的 .pth 重新导入"
private const val NEED_SHIZUKU = "请先在 Shizuku 里授权鲸变，或改用 Root、仅试听"
/** 通道在这台手机上接通过一次：之后再接不上就是断了，不是还没设置。 */
private const val CHANNEL_WORKED = "channel_worked_once"

/** 拖着机架的时候多久往声音那边送一次；「撤销」留多久。 */
private const val RACK_SEND_MS = 33L
private const val RACK_UNDO_MS = 5_000L

/** 多久核对一次通道（只读内存）；不在了多久才算真断；每几次问一回注入进程。 */
private const val ROUTE_LOOK_MS = 500L
private const val ROUTE_GONE_MS = 3_000L
private const val ASK_EVERY = 4
private const val LISTEN_ONLY = "「仅试听」不接管麦克风，需要换成 Shizuku 或 Root"

/**
 * P2:Compose 新 UI 的 ViewModel。
 *
 * 持有 RvcCore(纯业务,applicationContext,无泄漏),把 UI 需要的状态
 * 暴露为 StateFlow;动作方法内部开后台线程调 RvcCore/RoleManager/Catalog。
 *
 * 生命周期:AndroidViewModel(持 Application,随 Activity 销毁重建)。
 */
class RvcViewModel(application: Application) : AndroidViewModel(application) {

    val core = RvcCore(application)

    /**
     * 【第一波 1b】启动期提示分流：进度写 [engineStartStatus]，警告 / 失败与运行期事件照常弹全局提示。
     * 放在所有 init 之前：构造期任何路径（含 viewModelScope 立即执行的协程）读到它都已初始化。
     */
    private val startNoticeGate = EngineStartNoticeGate()
    private val _engineStartStatus = MutableStateFlow<String?>(null)
    /** 非 null = 正在启动变声引擎，首页 Hero 在示波器标签处显示这句进度；启动期结束、失败或停机即清空。 */
    val engineStartStatus: StateFlow<String?> = _engineStartStatus.asStateFlow()

    private val _engineStartError = MutableStateFlow<String?>(null)
    /**
     * T-101：最近一次变声启动失败的原因（「变声启动失败：…」）。全局提示几秒后会消失，这里常驻到下一次
     * 启动或改档位为止，首页 Hero 用它显示「启动失败」，不会静默回到「待命」。
     */
    val engineStartError: StateFlow<String?> = _engineStartError.asStateFlow()

    /** 通道这一趟走到哪了、麦克风有没有声音；界面只看由它们得出的 [micCheck]。 */
    private val _channel = MutableStateFlow(ChannelTrack())
    private val _micTrouble = MutableStateFlow<MicTrouble?>(null)

    /** T-187：手机跟不上，正在换档或者已经暂停；平时 null。 */
    private val _strain = MutableStateFlow<StrainStep?>(null)

    private val _fitHint = MutableStateFlow<FitHint?>(null)
    internal val fitHint: StateFlow<FitHint?> = _fitHint.asStateFlow()

    fun dismissFitHint() {
        _fitHint.value = null
        core.prefs.edit().putBoolean(fitHintOff(), true).apply()
    }

    /** 每一档各记各的：标准档说过一次，换到省电档还跟不上要再说。 */
    private fun fitHintOff(): String = "realtime_fit_hint_off_" + com.rvc.app.nativeengine.NativeEngineConfig.Tier.fromPref(core.prefs.getString("tier", "standard")).name

    /** 引擎线程上来的，只转交，不在那边做事。停止以后才到的不算。 */
    private val strainListener = object : com.rvc.app.nativeengine.StrainListener {
        override fun measured(workMs: Long, blockMs: Int) = whileRunning {
            val tier = com.rvc.app.nativeengine.NativeEngineConfig.Tier.fromPref(core.prefs.getString("tier", "standard"))
            _fitHint.value = if (core.prefs.getBoolean(fitHintOff(), false)) null else RealtimeCopy.hint(workMs, blockMs, tier)
        }

        override fun eased(step: com.rvc.app.nativeengine.Relief) = whileRunning {
            when (step) {
                com.rvc.app.nativeengine.Relief.POWER_SAVE -> _strain.value = StrainStep.SWITCHING
                com.rvc.app.nativeengine.Relief.PAUSE -> {
                    _strain.value = StrainStep.PAUSED
                    _fitHint.value = null
                }
                else -> Unit
            }
            _notice.value = RealtimeCopy.eased(step, connected = _injectRunning.value)
        }

        override fun switched(lighter: Boolean) = whileRunning {
            _strain.value = null
            if (lighter) {
                // 换成了就把设置也改过来：界面上写的要和正在用的一样，下次也不用再断一回。
                _nativeTierSetting.value = "power_save"
                core.prefs.edit().putString("tier", "power_save").apply()
            }
            _notice.value = RealtimeCopy.switched(lighter)
            // 换的这几秒里动过的滑杆补给新引擎。
            onVoiceParamsChanged()
        }

        override fun stuck() = whileRunning {
            _strain.value = StrainStep.PAUSED
            _fitHint.value = null
            _notice.value = RealtimeCopy.stuck(connected = _injectRunning.value)
        }

        private fun whileRunning(work: () -> Unit) {
            viewModelScope.launch { if (AppAudioPreview.isRunning()) work() }
        }
    }

    private val _offlineAsked = MutableStateFlow(false)
    val offlineAsked: StateFlow<Boolean> = _offlineAsked.asStateFlow()

    /** 去「文件变声」：先把实时变声停下，两边用的是同一套模型。 */
    fun goOffline() {
        ReplayPlayer.stop()
        SamplePlayer.stop()
        _fitHint.value = null
        if (_halActive.value || AppAudioPreview.isRunning()) setHalActive(false)
        _offlineAsked.value = true
    }

    fun offlineOpened() {
        _offlineAsked.value = false
    }

    /** T-101：启动失败统一出口——停在待命态、结束启动期进度，原因同时进全局提示与 Hero 常驻状态。 */
    private fun reportStartFailure(reason: String?, starting: Boolean = true) {
        val msg = EngineStartFailure.notice(reason?.let { PlainWords.reason(it) }, starting)
        _halActive.value = false
        startNoticeGate.end()
        _engineStartStatus.value = null
        _engineStartError.value = msg
        _notice.value = msg
        WhaleCommandCoordinator.startFailed(starting)
    }

    init {
        // M3 preferences replace the old Python block-size selector. Migrate once,
        // preserving only the old default/experimental tier intent.
        migrateNativeTierPreference()
        // 存着的音高算法认不出来就当没选过，交给这部手机的默认。
        if (com.rvc.app.nativeengine.F0Choice.requested(core.prefs) == null) {
            core.prefs.edit().remove(com.rvc.app.nativeengine.F0Choice.KEY).apply()
        }
        core.prefs.edit().putBoolean("engine_onnx", true).apply()
        VirtualMicEngine.currentMode = runCatching { InjectMode.valueOf(core.prefs.getString("vm_inject_mode", "SHIZUKU") ?: "SHIZUKU") }.getOrDefault(InjectMode.SHIZUKU)
        Earback.attach(getApplication())
        AppAudioPreview.earbackGain = EarbackVolume.gain(core.prefs.getInt(EarbackVolume.PREFERENCE_KEY, EarbackVolume.DEFAULT_PERCENT))
        val telemetryOn = core.prefs.getBoolean(
            com.rvc.app.nativeengine.AudioTimelineTelemetry.PREFERENCE_KEY,
            com.rvc.app.nativeengine.AudioTimelineTelemetry.DEFAULT_ENABLED,
        )
        com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.enabled = telemetryOn
        UiFrameTracker.shared.enabled = telemetryOn
    }

    private val _telemetryEnabled = MutableStateFlow(
        core.prefs.getBoolean(
            com.rvc.app.nativeengine.AudioTimelineTelemetry.PREFERENCE_KEY,
            com.rvc.app.nativeengine.AudioTimelineTelemetry.DEFAULT_ENABLED,
        ),
    )
    val telemetryEnabled: StateFlow<Boolean> = _telemetryEnabled.asStateFlow()

    fun setTelemetryEnabled(enabled: Boolean) {
        _telemetryEnabled.value = enabled
        com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.enabled = enabled
        UiFrameTracker.shared.enabled = enabled
        core.prefs.edit().putBoolean(com.rvc.app.nativeengine.AudioTimelineTelemetry.PREFERENCE_KEY, enabled).apply()
    }

    fun resetTelemetrySamples() {
        com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.reset()
        UiFrameTracker.shared.reset()
        postNotice("性能记录已清空")
    }

    private val _reportDesk = MutableStateFlow(ReportDeskState())
    internal val reportDesk: StateFlow<ReportDeskState> = _reportDesk.asStateFlow()

    /** 刚才没传成的那一份。[ReportSender.SAME_REPORT_MS] 里再点一次，传的还是它，服务器不会记两遍；隔久了就重新做一份。 */
    private class UnsentReport(val text: String, val requestId: String, val atMs: Long)
    private var unsentReport: UnsentReport? = null

    /** 在后台生成一份擦掉隐私的诊断报告，回主线程交给 [use]。要问系统服务、读好几个文件，不能让界面等。 */
    fun withReport(use: (String) -> Unit) {
        if (_reportDesk.value.making) return
        _reportDesk.update { it.copy(making = true) }
        viewModelScope.launch {
            val report = try {
                withContext(Dispatchers.IO) { runCatching { ReportScrub.clean(buildTelemetryReportMarkdown()) }.getOrNull() }
            } finally {
                _reportDesk.update { it.copy(making = false) }
            }
            if (report == null) {
                _notice.value = ReportCopy.NOT_MADE
                return@launch
            }
            use(report)
        }
    }

    fun copyReport() = withReport { report ->
        _notice.value = if (ReportFiles.copy(getApplication(), "鲸变诊断报告", report)) ReportCopy.COPIED else ReportCopy.NOT_MADE
    }

    fun copyReportCode(code: String) {
        if (ReportFiles.copy(getApplication(), "报告编号", code)) _notice.value = ReportCopy.codeCopied(code)
    }

    fun saveReport() = withReport { report ->
        viewModelScope.launch {
            val path = withContext(Dispatchers.IO) { ReportFiles.save(getApplication(), ReportText.fileName(java.util.Date()), report) }
            _reportDesk.update { it.copy(savedTo = path) }
            _notice.value = path?.let(ReportCopy::saved) ?: ReportCopy.NOT_SAVED
        }
    }

    /** 用户在确认框里点过「确认上传」才会走到这里。只发纯文本，结果留在按钮下面。 */
    fun uploadReport() {
        val again = unsentReport?.takeIf { android.os.SystemClock.elapsedRealtime() - it.atMs < ReportSender.SAME_REPORT_MS }
        if (again != null) send(again.text, again.requestId) else withReport { send(it, java.util.UUID.randomUUID().toString()) }
    }

    private fun send(report: String, requestId: String) {
        if (_reportDesk.value.uploading) return
        _reportDesk.update { it.copy(uploading = true, result = null) }
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { ReportSender.send(ReportInbox.ADDRESS, report, requestId) }
            } finally {
                _reportDesk.update { it.copy(uploading = false) }
            }
            unsentReport = if (result == ReportResult.Failed(ReportResult.OFFLINE)) UnsentReport(report, requestId, android.os.SystemClock.elapsedRealtime()) else null
            _reportDesk.update { it.copy(result = result) }
        }
    }

    fun buildTelemetryReportMarkdown(): String = buildString {
        loadLatencyReading()
        // 导出前再同步一次机架总开关与模块：报告反映导出这一刻的真实开关，而不是最多 1 秒前的快照。
        com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.updateSessionRuntimeFlags(
            rackMasterEnabled = rackEnabled.value,
            rackModules = rackTelemetryModules(),
        )
        append(com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.formatMarkdownReport(recentLimit = 24))
        append(UiFrameTracker.shared.formatMarkdownSection())
        append("\n## 5. 构建与状态快照\n")
        append("- 版本: ").append(core.appVersionName()).append(" (").append(BuildConfig.GIT_BUILD_METADATA).append(")\n")
        append("- 界面皮肤/主题: skin=").append(_glassSkin.value)
            .append(" theme=").append(_glassThemeMode.value)
            .append(" reduceMotion=").append(_glassReduceMotion.value)
            .append(" material=").append(GlassPalette.material.tier.name)
            .append('/').append(GlassPalette.material.reason.name).append('\n')
        val latency = _latencyMeter.value
        append("- 声学回环: ").append(latency.reading?.describe() ?: "还没量过")
            .append(if (latency.voiceMs > 0) "；变声本身 ${latency.voiceMs} ms（按最近一次变声的用时算，不是用声音量的）" else "").append('\n')
        append("- 其他应用怎么录音: ")
            .append(micSightings.describe(RomAdaptationHelper.classify(android.os.Build.MANUFACTURER, android.os.Build.BRAND))).append('\n')
        append("- 当前通道状态: halActive=").append(_halActive.value)
            .append(" injectMode=").append(_injectMode.value.name)
            .append(" injectRunning=").append(_injectRunning.value)
            .append(" earback=").append(Earback.state.value.describe())
            .append(" earbackVolume=").append(_earbackVolume.value).append("%\n")
        append("- 当前音色与注入目标: role=").append(_currentRoleId.value ?: "none")
            .append(" injectGain=").append(AppAudioPreview.injectGain)
            .append(" targets=").append(core.prefs.getStringSet("vm_inject_targets", null)?.sorted()?.joinToString(",") ?: "DEFAULT_ALL")
            .append('\n')
        append("\n## 6. Shizuku 注入服务实况与日志 (WhaleInjectorService)\n")
        append("- shell 状态: ").append(com.rvc.app.inject.WhaleShizukuLauncher.queryInjectorStatus()).append('\n')
        val shellLogs = com.rvc.app.inject.WhaleShizukuLauncher.dumpShellLogs(maxLines = 80)
        if (shellLogs.isEmpty()) {
            append("- shell 实时日志: 当前未连接，断连前日志与死因见下方黑匣子\n")
        } else {
            append("```text\n")
            shellLogs.forEach { append(it).append('\n') }
            append("```\n")
        }
        append("\n## 7. 最近事件\n```text\n")
        RvcDiagnostics.recentEvents().forEach { append(it).append('\n') }
        append("```\n")
        // 黑匣子：App 侧镜像，注入进程退成 unbound 后仍保留最后 30 行真实日志、死因、拉起路径与 shell 麦结果
        append(com.rvc.app.inject.InjectorBlackBox.shared.formatMarkdown())
        com.rvc.app.nativeengine.G0Bench.saved(core.filesDir)?.let { append('\n').append(it) }
    }

    private val _glassSkin = MutableStateFlow(
        core.prefs.getString("glass_skin", "frost") ?: "frost"
    )
    val glassSkin: StateFlow<String> = _glassSkin.asStateFlow()

    private val _glassThemeMode = MutableStateFlow(
        core.prefs.getString("glass_theme_mode", "dark") ?: "dark"
    )
    val glassThemeMode: StateFlow<String> = _glassThemeMode.asStateFlow()

    private val _glassReduceMotion = MutableStateFlow(
        core.prefs.getBoolean(REDUCE_MOTION_KEY, false)
    )
    val glassReduceMotion: StateFlow<Boolean> = _glassReduceMotion.asStateFlow()

    fun setGlassSkin(value: String) {
        if (value !in setOf("eng", "frost", "clay")) return
        _glassSkin.value = value
        core.prefs.edit().putString("glass_skin", value).apply()
    }

    fun setGlassThemeMode(value: String) {
        if (value !in setOf("auto", "dark", "light")) return
        _glassThemeMode.value = value
        core.prefs.edit().putString("glass_theme_mode", value).apply()
    }

    fun setGlassReduceMotion(value: Boolean) {
        _glassReduceMotion.value = value
        core.prefs.edit().putBoolean(REDUCE_MOTION_KEY, value).apply()
    }

    // ---------------- 角色(① 转化脚本角色:本地已导入) ----------------

    private val _roles = MutableStateFlow<List<RoleInfo>>(emptyList())

    /** 上一次读成的音色列表；null = 还没读成过。库是空的也算读成了。 */
    @Volatile private var lastScan: List<RoleInfo>? = null
    val roles: StateFlow<List<RoleInfo>> = _roles.asStateFlow()

    /** 缺文件的角色 → 缺什么。要读清单、核对好几个文件，所以跟角色列表同一趟后台扫描、同一刻发布；界面只查表。 */
    private val _roleIssues = MutableStateFlow<Map<String, String>>(emptyMap())
    val roleIssues: StateFlow<Map<String, String>> = _roleIssues.asStateFlow()

    private val _avatarRevision = MutableStateFlow(0L)
    val avatarRevision: StateFlow<Long> = _avatarRevision.asStateFlow()

    /** T-237：AI 改名字、换头像走这里；换一次图片，[avatarRevision] 也加一。 */
    internal val makeover = VoiceMakeover({ core.filesDir }, _avatarRevision, RoleManager::squeezeCover)

    private val _currentRoleId = MutableStateFlow<String?>(null)
    val currentRoleId: StateFlow<String?> = _currentRoleId.asStateFlow()

    // 模型库（PR-D2b）：分类标签 + 最近使用时间，落盘于 filesDir/model_library/role_meta.json。
    private val roleMetaStore by lazy { RoleMetaStore.forFilesDir(core.filesDir) }
    private val rackMemory by lazy { com.rvc.app.rack.RackMemory.forFilesDir(core.filesDir) }
    private val _roleMeta = MutableStateFlow<Map<String, RoleMeta>>(emptyMap())
    val roleMeta: StateFlow<Map<String, RoleMeta>> = _roleMeta.asStateFlow()

    private fun updateRoleMeta(onFailure: String? = null, success: String? = null, change: RoleMetaStore.() -> Map<String, RoleMeta>) {
        viewModelScope.launch(Dispatchers.IO) {
            val next = runCatching { roleMetaStore.change() }
                .onFailure { RvcDiagnostics.record("RoleMetaStore write failed: ${it.javaClass.simpleName}") }
                .getOrNull()
            withContext(Dispatchers.Main) {
                if (next != null) {
                    _roleMeta.value = next
                    openRack()
                    success?.let { _notice.value = it }
                } else if (onFailure != null) {
                    _notice.value = onFailure
                }
            }
        }
    }

    /** 菜单「编辑分类标签」。 */
    fun setRoleTags(modelId: String, tags: Set<String>) {
        updateRoleMeta(onFailure = "分类标签保存失败", success = "分类标签已更新") { setTags(modelId, tags) }
        // 【声学 C2】改了当前模型的「角色 / 全音域」标签：音域映射随之更新（已保存的音色参数不动）。
        if (modelId == _currentRoleId.value) updateRangeSession(tagsOverride = tags)
    }

    // 内置音色归属：目录 ID → 本地角色 ID（读角色目录里的 builtin_voice.json；老用户同名安装由 linkBuiltinCatalog 回填）。
    private val _builtinLinks = MutableStateFlow<Map<String, String>>(emptyMap())
    val builtinLinks: StateFlow<Map<String, String>> = _builtinLinks.asStateFlow()

    /**
     * 拿到内置目录后对一次账：按关联文件 / 同名安全匹配算出「已安装」，并给老版本按显示名装下的内置角色
     * 回填归属文件、目录标签与参考基频（已有的用户标签与用户提取的参考音一律不覆盖）。
     */
    fun linkBuiltinCatalog(entries: List<UniversalVoiceCatalog.UniversalVoiceEntry>) {
        if (entries.isEmpty()) return
        val customIds = customCatalogIds
        viewModelScope.launch(Dispatchers.IO) {
            val roles = _roles.value
            val refs = roles.map { r ->
                BuiltinVoiceLink.RoleRef(r.modelId, BuiltinVoiceLink.read(r.dir)?.catalogId, RoleManager.isStreamQdqRole(r.dir))
            }
            // PR 4：自定义源的条目只按安装时写下的关联文件（catalogId）认领，不做「同名」回填，
            // 防止第三方目录用同名条目给用户自己的角色挂上标签。
            val matches = BuiltinVoiceLink.match(entries.map { it.id to it.name }, refs)
                .filter { (entryId, m) -> !m.legacy || entryId !in customIds }
            var backfilled = false
            for ((entryId, m) in matches) {
                if (!m.legacy) continue
                val entry = entries.firstOrNull { it.id == entryId } ?: continue
                val role = roles.firstOrNull { it.modelId == m.roleId } ?: continue
                runCatching { BuiltinVoiceLink.write(role.dir, BuiltinVoiceLink.identityOf(entry)) }
                runCatching { roleMetaStore.seedTagsIfEmpty(role.modelId, entry.tags) }
                val ref = entry.refF0Hz
                // 盖不过用户自己的参考音，见 [RoleReferenceStore]。
                if (ref != null) {
                    runCatching { RoleReferenceProfiler.writeCatalogReference(role.dir, ref) }
                }
                backfilled = true
            }
            val links = matches.mapValues { it.value.roleId }
            val meta = if (backfilled) runCatching { roleMetaStore.load() }.getOrNull() else null
            withContext(Dispatchers.Main) {
                _builtinLinks.value = _builtinLinks.value + links
                if (meta != null) {
                    _roleMeta.value = meta
                    updateRangeSession()
                }
            }
        }
    }

    /** 当前合并目录里来自自定义源的条目 id（音色库刷新目录时设置）。 */
    @Volatile private var customCatalogIds: Set<String> = emptySet()

    fun setCustomCatalogIds(ids: Set<String>) {
        customCatalogIds = ids
    }

    /** 从社区导入的记一笔，卡片上写「社区导入」。要在刷新角色列表之前调用；记不上也不影响使用。 */
    suspend fun markCommunityVoices(ids: List<String>) {
        withContext(Dispatchers.IO) { runCatching { roleMetaStore.markCommunity(ids) } }
    }

    /** 内置目录下载完成后用目录标签做初值；用户已编辑过的标签不覆盖。 */
    fun seedRoleTags(modelId: String, tags: List<String>) {
        if (tags.isEmpty()) return
        updateRoleMeta { seedTagsIfEmpty(modelId, tags) }
    }

    /** SAF 导入后的回调结果(成功/失败消息,UI 弹 toast/日志)。 */
    private val _importResult = MutableStateFlow<String?>(null)
    val importResult: StateFlow<String?> = _importResult.asStateFlow()

    /** R3：默认 CPU，只有 R1 运行时对拍通过后才允许改 HTP。 */
    private val _f0BackendSetting =
        MutableStateFlow(com.rvc.app.nativeengine.F0Choice.requested(core.prefs)?.key ?: com.rvc.app.nativeengine.F0Choice.AUTO)
    val f0BackendSetting: StateFlow<String> = _f0BackendSetting.asStateFlow()

    /** M3 block tier: STANDARD 300ms / POWER_SAVE 500ms / ADVANCED 250ms / LONG_CONTEXT 400ms. */
    private val _nativeTierSetting = MutableStateFlow(
        core.prefs.getString("tier", "standard") ?: "standard"
    )
    val nativeTierSetting: StateFlow<String> = _nativeTierSetting.asStateFlow()

    private val _spliceModeSetting = MutableStateFlow(
        core.prefs.getString("splice_mode", "AUTO") ?: "AUTO"
    )
    val spliceModeSetting: StateFlow<String> = _spliceModeSetting.asStateFlow()

    private val _nativePerf = MutableStateFlow<String?>(null)
    val nativePerf: StateFlow<String?> = _nativePerf.asStateFlow()

    private val _qnnStatus = MutableStateFlow("检查中…")
    val qnnStatus: StateFlow<String> = _qnnStatus.asStateFlow()
    private val _qnnProgress = MutableStateFlow(0)
    val qnnProgress: StateFlow<Int> = _qnnProgress.asStateFlow()
    private val _qnnBusy = MutableStateFlow(false)
    val qnnBusy: StateFlow<Boolean> = _qnnBusy.asStateFlow()
    private val _qnnEnabledSetting = MutableStateFlow(core.prefs.getBoolean("qnn_enabled", false))
    val qnnEnabledSetting: StateFlow<Boolean> = _qnnEnabledSetting.asStateFlow()
    private val _qnnConsentAccepted = MutableStateFlow(core.prefs.getBoolean("qnn_license_agreed", false))
    val qnnConsentAccepted: StateFlow<Boolean> = _qnnConsentAccepted.asStateFlow()

    /** T-130：降噪档位、AI 降噪模型与尾音收口，机架卡片直接用它。 */
    val denoise = DenoiseControl(viewModelScope, core)

    /** T-135：听自己的变声。不跟着 viewModelScope 走：页面没了也要等引擎关干净。 */
    internal val fitting = com.rvc.app.fitting.FittingRoom(
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate),
        com.rvc.app.fitting.FittingDevice(getApplication(), core, ::outfitOf),
        FittingRoomShelf(),
    )

    // ---- 【OPT-B】流式块长/前瞻（生产 RVCStream 路径） ----
    // Optional DPDFNet stays session-only and requires an explicit Debug-page action.
    private val _dpdfStatus = MutableStateFlow("未下载可选 DPDFNet 模型")
    val dpdfStatus: StateFlow<String> = _dpdfStatus.asStateFlow()
    private val _dpdfBusy = MutableStateFlow(false)
    val dpdfBusy: StateFlow<Boolean> = _dpdfBusy.asStateFlow()
    private val _dpdfEnabled = MutableStateFlow(AudioMixBus.isDpdfActive())
    val dpdfEnabled: StateFlow<Boolean> = _dpdfEnabled.asStateFlow()

    fun refreshDpdfStatus() {
        if (!BuildConfig.DEBUG || _dpdfBusy.value) return
        _dpdfBusy.value = true
        viewModelScope.launch {
            try {
                val verified = withContext(Dispatchers.IO) {
                    com.rvc.app.nativeengine.DpdfAssets.isVerified(
                        com.rvc.app.nativeengine.DpdfAssets.target(core.filesDir),
                    )
                }
                _dpdfEnabled.value = AudioMixBus.isDpdfActive()
                _dpdfStatus.value = when {
                    _dpdfEnabled.value -> "DPDFNet 已启用（仅本次进程；与 GTCRN / RNNoise 互斥）"
                    verified -> "模型已通过 SHA-256 校验；需手动启用"
                    else -> "模型未下载或校验失败（可选下载 10,596,848 字节）"
                }
            } finally {
                _dpdfBusy.value = false
            }
        }
    }

    fun prepareAndEnableDpdf() = changeDpdfExperiment(enable = true)
    fun disableDpdfExperiment() = changeDpdfExperiment(enable = false)

    private fun changeDpdfExperiment(enable: Boolean) {
        if (!BuildConfig.DEBUG || _dpdfBusy.value) return
        if (!com.rvc.app.nativeengine.DpdfExperimentPolicy.canChangeModel(AppAudioPreview.isRunning())) {
            _dpdfStatus.value = "请先停止试听，再切换降噪模型"
            return
        }
        _dpdfBusy.value = true
        _dpdfStatus.value = if (enable) "正在准备可选 DPDFNet 模型…" else "正在关闭 DPDFNet…"
        viewModelScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching {
                        val lease = PreviewSession.acquireDiagLease()
                            ?: error("试听或诊断仍占用音频资源，请稍后重试")
                        lease.use {
                            check(com.rvc.app.nativeengine.DpdfExperimentPolicy.canChangeModel(AppAudioPreview.isRunning())) {
                                "试听正在启动，请先停止试听"
                            }
                            if (enable) {
                                val model = com.rvc.app.nativeengine.DpdfAssets.download(core.filesDir) { done, total ->
                                    val percent = total?.takeIf { it > 0L }?.let { (done * 100L / it).coerceIn(0L, 100L) }
                                    _dpdfStatus.value = "下载 DPDFNet · ${percent?.let { "$it%" } ?: "$done 字节"}"
                                } ?: error("模型下载或 SHA-256 校验失败")
                                check(com.rvc.app.nativeengine.DpdfExperimentPolicy.canEnable(
                                    AppAudioPreview.isRunning(),
                                    com.rvc.app.nativeengine.DpdfAssets.isVerified(model),
                                )) { "试听已启动或模型验签失败" }
                                AudioMixBus.enableDpdf(model)
                            } else {
                                AudioMixBus.disableDpdf()
                            }
                        }
                    }
                }
                _dpdfEnabled.value = AudioMixBus.isDpdfActive()
                if (!_dpdfEnabled.value) denoise.reapply()
                _dpdfStatus.value = outcome.fold(
                    onSuccess = {
                        if (_dpdfEnabled.value) "DPDFNet 已启用；下一次试听使用（仅本次进程）"
                        else "DPDFNet 已关闭；下一次试听恢复原降噪路径"
                    },
                    onFailure = { "操作失败：${PlainWords.why(it)}" },
                )
            } finally {
                _dpdfBusy.value = false
            }
        }
    }

    /** One-time migration required by PR68: 0.64→STANDARD, 0.32→ADVANCED, else STANDARD. */
    private fun migrateNativeTierPreference() {
        val prefs = core.prefs
        val existing = prefs.getString("tier", null)
        val tier = when (existing?.lowercase()) {
            "standard", "power_save", "advanced", "long_context" -> existing.lowercase()
            else -> when (prefs.getString("block_sec", null)) {
                "0.32" -> "advanced"
                "0.64" -> "standard"
                else -> {
                    // First-run only: use core topology, RAM and a quiet arithmetic baseline.
                    // Once persisted, the auto result is not recomputed over user changes.
                    val topology = com.rvc.app.nativeengine.CpuTopology.bigCoreIds(
                        com.rvc.app.nativeengine.CpuTopology.readOnlineCores(),
                    )
                    val logical = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
                    val bigCount = if (topology.isEmpty()) logical else topology.size
                    val memory = android.app.ActivityManager.MemoryInfo()
                    runCatching {
                        getApplication<Application>().getSystemService(android.app.ActivityManager::class.java)
                            ?.getMemoryInfo(memory)
                    }
                    val ramMb = memory.totalMem / (1024L * 1024L)
                    val profile = com.rvc.app.nativeengine.DeviceTierAutoTuner.recommendProfile(
                        bigCount,
                        ramMb,
                        com.rvc.app.nativeengine.DeviceTierAutoTuner.measureSilentBaselineNanos(),
                    )
                    when (profile) {
                        com.rvc.app.nativeengine.DeviceTierAutoTuner.Profile.FLAGSHIP -> "advanced"
                        com.rvc.app.nativeengine.DeviceTierAutoTuner.Profile.MID -> "standard"
                        com.rvc.app.nativeengine.DeviceTierAutoTuner.Profile.LOW_2BIG,
                        com.rvc.app.nativeengine.DeviceTierAutoTuner.Profile.LOW_1BIG -> "power_save"
                    }
                }
            }
        }
        prefs.edit().putString("tier", tier).putBoolean("tier_auto_initialized", true).remove("block_sec").apply()
        // 【声学 A3】拼接默认改为「自动」：旧默认 FIXED_FADE（多数是自动写入的默认值）一次性迁移到 AUTO；
        // 相位锁定生效的模型在 AUTO 下仍是固定淡化，听感不变。手动选过 SOLA 的保留。
        if (!prefs.getBoolean("splice_auto_migrated", false)) {
            val current = prefs.getString("splice_mode", null)
            val edit = prefs.edit().putBoolean("splice_auto_migrated", true)
            if (current == null || current == "FIXED_FADE") edit.putString("splice_mode", "AUTO")
            edit.apply()
        }
        if (prefs.getString("splice_mode", null) !in setOf("AUTO", "FIXED_FADE", "SOLA")) {
            prefs.edit().putString("splice_mode", "AUTO").apply()
        }
    }

    fun setNativeTier(value: String) {
        if (value !in setOf("standard", "power_save", "advanced", "long_context")) return
        if (AppAudioPreview.isRunning()) { _notice.value = "请先停止变声，再换处理档位"; return }
        _nativeTierSetting.value = value
        core.prefs.edit().putString("tier", value).apply()
        // T-101：换了档位，上一次因档位不匹配的启动失败不再适用。
        _engineStartError.value = null
    }

    fun setSpliceMode(value: String) {
        if (value !in setOf("AUTO", "FIXED_FADE", "SOLA")) return
        if (AppAudioPreview.isRunning()) { _notice.value = "请先停止变声，再换拼接方式"; return }
        _spliceModeSetting.value = value
        core.prefs.edit().putString("splice_mode", value).apply()
    }

    fun refreshNativePerf() {
        _nativePerf.value = runCatching { AppAudioPreview.nativePerf() }.getOrNull()
    }

    fun refreshQnnStatus() {
        val arch = com.rvc.app.nativeengine.QnnPack.deviceArch()
        if (arch == null) {
            _qnnStatus.value = "这台手机的芯片用不了 NPU 加速"
            return
        }
        val dirs = com.rvc.app.nativeengine.QnnPack.appDirs(getApplication(), arch, allowInternal = false)
        val installed = com.rvc.app.nativeengine.QnnPack.installedDir(dirs, arch)
        _qnnStatus.value = (if (installed != null) "已安装" else "未下载") +
            if (com.rvc.app.nativeengine.QnnPack.verified(arch)) "" else "，这款芯片还没实测过"
    }

    /** Called only after the user explicitly accepts Qualcomm's license in the UI. */
    fun acceptQnnLicenseAndDownload() {
        val arch = com.rvc.app.nativeengine.QnnPack.deviceArch()
        if (arch == null) { refreshQnnStatus(); _notice.value = _qnnStatus.value; return }
        if (_qnnBusy.value) return
        _qnnConsentAccepted.value = true
        core.prefs.edit().putBoolean("qnn_license_agreed", true).apply()
        _qnnBusy.value = true
        _qnnProgress.value = 0
        _qnnStatus.value = "正在准备 NPU 组件…"
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val ctx = getApplication<Application>()
                    val dir = com.rvc.app.nativeengine.QnnPack.download(
                        primary = com.rvc.app.nativeengine.QnnPack.appDir(ctx, arch),
                        arch = arch,
                        fallback = null,
                        recreate = { ctx.getExternalFilesDir(null) },
                        storageState = { android.os.Environment.getExternalStorageState() },
                        onProgress = { p ->
                            _qnnProgress.value = if (p.total > 0L) ((p.done * 100L) / p.total).toInt().coerceIn(0, 100) else 0
                            _qnnStatus.value = "正在下载 ${_qnnProgress.value}%"
                        },
                    )
                    dir
                }
            }
            _qnnBusy.value = false
            outcome.onSuccess {
                refreshQnnStatus()
                _notice.value = "NPU 组件已安装，可以打开 NPU 加速了"
            }.onFailure {
                _qnnStatus.value = "下载失败：${PlainWords.why(it)}"
                _notice.value = _qnnStatus.value
            }
        }
    }

    fun deleteQnnComponents() {
        if (_qnnBusy.value) return
        if (AppAudioPreview.isRunning()) { _notice.value = "请先停止变声，再删除 NPU 组件"; return }
        val arch = com.rvc.app.nativeengine.QnnPack.deviceArch()
        if (arch == null) { refreshQnnStatus(); _notice.value = _qnnStatus.value; return }
        viewModelScope.launch(Dispatchers.IO) {
            val ok = runCatching {
                com.rvc.app.nativeengine.QnnPack.deleteAll(
                    com.rvc.app.nativeengine.QnnPack.appDirs(getApplication(), arch, allowInternal = false),
                )
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                _qnnEnabledSetting.value = false
                core.prefs.edit().putBoolean("qnn_enabled", false).apply()
                refreshQnnStatus()
                _notice.value = if (ok) "NPU 组件已删除，改用 CPU" else "NPU 组件未能删干净，请重启应用后再试"
            }
        }
    }

    /** T-108 N1：清除所有 NPU 失败记录（含旧版 bad.json），下次开启变声重新尝试；不需要先通过会被冷却拦截的准备步骤。 */
    fun clearQnnFailures() {
        if (AppAudioPreview.isRunning()) { _notice.value = "请先停止变声，再清除 NPU 记录"; return }
        viewModelScope.launch(Dispatchers.IO) {
            val n = runCatching { com.rvc.app.nativeengine.NativeQnn.clearFailures(getApplication()) }.getOrDefault(0)
            withContext(Dispatchers.Main) {
                _notice.value = if (n > 0) "已清除，下次开始变声会再试一次 NPU" else "没有要清除的记录"
            }
        }
    }

    fun setQnnEnabled(enabled: Boolean) {
        if (AppAudioPreview.isRunning()) { _notice.value = "请先停止变声，再开关 NPU 加速"; return }
        if (enabled) {
            val arch = com.rvc.app.nativeengine.QnnPack.deviceArch()
            val installed = arch?.let {
                com.rvc.app.nativeengine.QnnPack.installedDir(
                    com.rvc.app.nativeengine.QnnPack.appDirs(getApplication(), it, allowInternal = false), it,
                )
            }
            if (!_qnnConsentAccepted.value || installed == null) {
                _notice.value = if (!_qnnConsentAccepted.value) "请先同意高通许可，再下载 NPU 组件" else "请先下载 NPU 组件"
                refreshQnnStatus()
                return
            }
        }
        _qnnEnabledSetting.value = enabled
        core.prefs.edit().putBoolean("qnn_enabled", enabled).apply()
    }

    // ---- T-116：实时末级 19 层 FP32（实验） ----

    private val _liveTail19Enabled = MutableStateFlow(core.prefs.getBoolean(com.rvc.app.nativeengine.LivePrecisionPolicy.KEY, false))
    val liveTail19Enabled: StateFlow<Boolean> = _liveTail19Enabled.asStateFlow()
    private val _tail19Status = MutableStateFlow<com.rvc.app.nativeengine.Tail19Status>(com.rvc.app.nativeengine.Tail19Status.Checking)
    /** 当前角色在当前档位下能不能用末级 FP32。 */
    val tail19Status: StateFlow<com.rvc.app.nativeengine.Tail19Status> = _tail19Status.asStateFlow()
    private val _tail19Building = MutableStateFlow(false)
    val tail19Building: StateFlow<Boolean> = _tail19Building.asStateFlow()

    /** 某个已安装角色的附图状态（要核对文件摘要，在 IO 线程做）。 */
    suspend fun tail19StatusOf(roleId: String?): com.rvc.app.nativeengine.Tail19Status = withContext(Dispatchers.IO) {
        val app = getApplication<Application>()
        try {
            com.rvc.app.nativeengine.LiveTail19.status(
                core.filesDir, roleId?.let { RoleManager.resolveRoleDir(core.filesDir, it) },
                com.rvc.app.nativeengine.NativeEngineConfig.Tier.fromPref(_nativeTierSetting.value),
            ) { app.assets.open("pthkit.zip") }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            com.rvc.app.nativeengine.Tail19Status.Unsupported("这个音色读取失败，用不了高精度实验")
        }
    }

    /** 设置页的开发者选项打开、换角色、换档位、生成完成后调用。 */
    suspend fun refreshTail19Status() {
        _tail19Status.value = com.rvc.app.nativeengine.Tail19Status.Checking
        _tail19Status.value = tail19StatusOf(_currentRoleId.value)
    }

    fun setLiveTail19(enabled: Boolean) {
        if (AppAudioPreview.isRunning()) { _notice.value = "请先停止变声，再开关高精度实验"; return }
        if (enabled) {
            com.rvc.app.nativeengine.LivePrecisionPolicy.refuseEnable(_qnnEnabledSetting.value, _tail19Status.value)?.let {
                _notice.value = it
                return
            }
        }
        _liveTail19Enabled.value = enabled
        core.prefs.edit().putBoolean(com.rvc.app.nativeengine.LivePrecisionPolicy.KEY, enabled).apply()
    }

    /** 用原 .pth 给已安装的角色生成附图；不改角色包，可取消，与导入 / 下载互斥。 */
    fun buildTail19(roleId: String, uri: Uri) {
        if (_downloading.value) { _notice.value = BUSY; return }
        val roleDir = RoleManager.resolveRoleDir(core.filesDir, roleId) ?: run { _notice.value = VOICE_GONE; return }
        _downloading.value = true
        _tail19Building.value = true
        _downloadProgress.value = 0
        _downloadState.value = "正在准备…"
        _pthImportCancellable.value = true
        pthImportJob = viewModelScope.launch {
            try {
                val app = getApplication<Application>()
                withContext(Dispatchers.IO) {
                    val job = coroutineContext[kotlinx.coroutines.Job]
                    com.rvc.app.pthimport.Tail19Convert.run(
                        app, roleDir,
                        openSource = { app.contentResolver.openInputStream(uri) },
                        progress = { stage, pct ->
                            _downloadProgress.value = pct.coerceIn(0, 100)
                            _downloadState.value = stage
                        },
                        isCancelled = { job?.isActive == false },
                    )
                }
                _notice.value = "高精度实验要用的文件已生成，可在开发者选项里打开"
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                _notice.value = "已取消生成，音色没有改动"
                throw cancelled
            } catch (e: Exception) {
                _notice.value = com.rvc.app.pthimport.Tail19Build.userMessage(e)
            } catch (oom: OutOfMemoryError) {
                _notice.value = "手机内存不够，没能生成，音色没有改动"
            } finally {
                _pthImportCancellable.value = false
                pthImportJob = null
                _tail19Building.value = false
                _downloading.value = false
                _downloadProgress.value = 0
                _downloadState.value = null
            }
        }
    }

    fun setF0Backend(value: String) {
        val picked = com.rvc.app.nativeengine.F0Core.named(value)
        if (picked == null && value != com.rvc.app.nativeengine.F0Choice.AUTO) return
        if (AppAudioPreview.isRunning()) { _notice.value = "请先停止变声，再换音高算法"; return }
        _f0BackendSetting.value = value
        // 「自动」就是没点过名：把存着的删掉。
        core.prefs.edit().apply {
            if (picked == null) remove(com.rvc.app.nativeengine.F0Choice.KEY) else putString(com.rvc.app.nativeengine.F0Choice.KEY, picked.key)
        }.apply()
        // 必备的是哪个音高模型跟着变。
        refreshBaseModelStatus()
    }

    private val _astraFirst = MutableStateFlow(core.prefs.getBoolean(com.rvc.app.nativeengine.F0Choice.KEY_ASTRA_FIRST, false))
    /** 开发者开关：「自动」要不要先用 AstraF0。 */
    val astraFirst: StateFlow<Boolean> = _astraFirst.asStateFlow()

    fun setAstraFirst(on: Boolean) {
        _astraFirst.value = on
        core.prefs.edit().putBoolean(com.rvc.app.nativeengine.F0Choice.KEY_ASTRA_FIRST, on).apply()
        refreshBaseModelStatus()
    }

    private val _streamEar = MutableStateFlow(com.rvc.app.nativeengine.StreamEarMode.of(core.prefs.getString(com.rvc.app.nativeengine.StreamEarMode.KEY, null)))
    /** 流式新耳朵怎么用。「引擎与资源」的开关和开发者选项里的三选一看的是同一个值；引擎下次开始变声时读。 */
    val streamEar: StateFlow<com.rvc.app.nativeengine.StreamEarMode> = _streamEar.asStateFlow()

    fun setStreamEar(mode: com.rvc.app.nativeengine.StreamEarMode) {
        _streamEar.value = mode
        core.prefs.edit().putString(com.rvc.app.nativeengine.StreamEarMode.KEY, mode.key).apply()
    }

    init {
        // 开过就一直摆着；展没展开不记。
        if (core.prefs.getBoolean(DeveloperMode.KEY_SHOWN, false)) DeveloperMode.show()
    }

    /** 设置页最后摆不摆「开发者选项」。 */
    fun setDeveloperOptionsShown(on: Boolean) {
        if (on) DeveloperMode.show() else DeveloperMode.hide()
        core.prefs.edit().putBoolean(DeveloperMode.KEY_SHOWN, on).apply()
        _notice.value = if (on) "已开启开发者选项，在这一页最下面" else "已隐藏开发者选项"
    }

    // ---------------- 动作 ----------------

    /**
     * 重扫本地已导入角色 + 当前选中。
     *
     * 【v0.3.3 流畅度修复】scanRoles 现在会扫 /sdcard/models 与 /sdcard/源码/模型 两个目录
     * （为了发现磁盘上已有的模型），这是**磁盘 IO**。之前它在主线程跑，
     * 每次切到模型页都要走一遍目录树 —— 外部存储慢的时候会明显掉帧。
     * 改成后台线程扫，结果回主线程写 StateFlow。
     *
     * [adopt]：选着的那个不在了，就换成第一个。刚导入完传 false：装了新音色，不等于要用它。
     */
    fun refreshRoles(adopt: Boolean = true): kotlinx.coroutines.Job {
        return viewModelScope.launch(Dispatchers.IO) {
            // 旧版缓存的内置封面，现在音色不配图，用不上了。
            File(getApplication<Application>().cacheDir, "model-covers").deleteRecursively()
            val scan = runCatching<List<RoleInfo>> { RoleManager.scanRoles(core.filesDir) }
            val list: List<RoleInfo> = scan.getOrElse { if (adopt) emptyList() else _roles.value }
            val saved = RoleManager.currentRoleId(core.prefs)
            val pick = ImportDesk.current(saved, list.map { it.modelId }, adopt)
            if (pick != null && pick != saved) RoleManager.setCurrentRole(core.prefs, pick)
            val meta = runCatching { roleMetaStore.load() }.getOrDefault(emptyMap())
            val links = list.mapNotNull { r -> BuiltinVoiceLink.read(r.dir)?.let { it.catalogId to r.modelId } }.toMap()
            val rackNotes = rackMemory.load()
            val issues = list.mapNotNull { r -> ModelIntegrity.reason(r.dir)?.let { r.modelId to it } }.toMap()
            // T-219：这次才装进来的，缺参考音高就排队测。和上一次读成的列表比；头一次读时全都是「刚出现」，不算。
            val seen = lastScan
            val arrived = if (seen == null) emptyList() else list.filter { r -> seen.none { it.modelId == r.modelId && it.weights == r.weights } && r.modelId !in issues }
            // P0：本版修正 32k / 40k 角色的输出采样率。装有这类角色的老用户只提示一次：移调自定义值原样保留。
            val outputRateNotice = if (core.prefs.getBoolean(com.rvc.app.nativeengine.OutputRateUpgradeNotice.PREF_KEY, false)) {
                null
            } else {
                val trainingRates = list.mapNotNull { r -> runCatching { manifestTrainingRate(r.dir) }.getOrNull() }
                com.rvc.app.nativeengine.OutputRateUpgradeNotice.message(trainingRates)
                    .also { core.prefs.edit().putBoolean(com.rvc.app.nativeengine.OutputRateUpgradeNotice.PREF_KEY, true).apply() }
            }
            withContext(Dispatchers.Main) {
                outputRateNotice?.let { _notice.value = it }
                _roleIssues.value = issues
                _roles.value = list
                if (scan.isSuccess) lastScan = list
                _roleMeta.value = meta
                _builtinLinks.value = links
                rack.load(rackNotes)
                turnTo(pick)
                importDesk.renewed(list)
                // 【v223.3 / P4】启动/刷新时载入当前模型的已保存参数。
                restoreParams(pick)
            }
            measureMissing(arrived)
        }
    }

    /** 角色清单里的训练采样率（stream-qdq 角色才有）；读不到返回 null。 */
    internal fun manifestTrainingRate(dir: File): Int? {
        if (!RoleManager.isStreamQdqRole(dir)) return null
        val file = File(dir, "manifest.json")
        if (!file.isFile || file.length() > com.rvc.app.nativeengine.StreamQdqRole.MAX_MANIFEST_BYTES) return null
        return org.json.JSONObject(file.readText(Charsets.UTF_8)).optInt("sr", 0).takeIf { it > 0 }
    }

    /** Select a native stream-qdq role; legacy role data remains visible but cannot run in M3. */
    // T-197：导入成功的卡片，全应用就这一张；本地、压缩包、社区、试机音色装完都走这里。
    internal val importDesk = ImportDesk()

    /** 卡片上的「使用此音色」。 */
    internal val importUse by lazy {
        ImportedVoiceUse(viewModelScope, object : ImportedVoiceUse.Phone {
            override val live: Boolean get() = _halActive.value || voiceStartJob?.isActive == true
            override val current: String? get() = _currentRoleId.value

            override fun choose(id: String): String? {
                val role = _roles.value.firstOrNull { it.modelId == id }
                return when {
                    roleDeletionInProgress -> "正在删除音色，请稍后再换"
                    role == null -> VOICE_GONE
                    !RoleManager.isStreamQdqRole(role.dir) -> OLD_VOICE
                    else -> null.also {
                        persistParams()
                        com.rvc.app.rack.LiveRack.expect(role.dir.name)
                        select(id)
                    }
                }
            }

            override fun swap(id: String, failed: (String) -> Unit): ImportedVoiceUse.Swap? {
                val dir = _roles.value.firstOrNull { it.modelId == id }?.dir ?: return null
                val states = AppAudioPreview.nativeHotSwapState() ?: return null
                val now = params()
                val taken = AppAudioPreview.requestNativeRoleHotSwap(dir, now, failed)
                if (taken) rackStays(dir)
                return if (taken) ImportedVoiceUse.Swap(dir.name, states) else null
            }

            override fun putBack(id: String?) {
                com.rvc.app.rack.LiveRack.giveUp()
                select(id)
            }

            private fun select(id: String?) {
                RoleManager.setCurrentRole(core.prefs, id)
                turnTo(id)
                restoreParams(id)
            }

            override fun stop() = setHalActive(false, forceStop = true)

            override fun used(id: String) {
                val at = System.currentTimeMillis()
                updateRoleMeta { markUsed(id, at) }
            }

            override fun say(text: String) {
                _notice.value = text
            }
        })
    }

    /**
     * 一次导入到头了：先重读列表，再决定出不出卡片。返回该轻轻说的那句话；出了卡片的为 null。
     * 新装的绝不替人换上，要用得自己点。
     */
    internal suspend fun finishImport(done: ImportDone): String? {
        refreshRoles(adopt = false).join()
        return importDesk.finish(done, _roles.value)
    }

    fun closeImportCard(op: String) {
        importDesk.close(op)
        importUse.forget()
    }

    /** 试机音色装好了。首次引导里点的是「下载并使用」，那就用上，不出卡片。 */
    private suspend fun starterInstalled(done: VoicePlazaController.Installed) {
        VoicePlazaController.consumeLastInstalledRole(done.roleId)
        val made = ImportTally.Made(done.roleId, done.said.takeIf { done.renamed })
        val tally = if (done.fresh) ImportTally(made = listOf(made)) else ImportTally(kept = 1)
        if (done.use) {
            refreshRoles(adopt = false).join()
            setCurrentRole(done.roleId)
        } else {
            finishImport(ImportDone("试机${done.token}", ImportFrom.BUILTIN, tally, done.said))?.let { _notice.value = it }
        }
    }

    // ---------------- 听自己的变声 → 用到别的应用 ----------------

    /** 全站唯一一处「听自己的变声」；首页、音色库、工坊、换音色都打开同一个。 */
    private val _listening = MutableStateFlow(false)
    val listening: StateFlow<Boolean> = _listening.asStateFlow()

    fun openListening() {
        refreshBaseModelStatus()
        _listening.value = true
    }

    fun closeListening() {
        _listening.value = false
    }

    /** 装好后头一次打开：不先要一堆权限，直接请人说 5 秒。只此一次。 */
    fun listenOnFirstOpen() {
        if (core.prefs.getBoolean("onboarded", false)) return
        firstOpen = true
        core.prefs.edit().putBoolean("onboarded", true).apply()
        // 从文件管理器点着音色包进来的，先让它导完。
        if (!_downloading.value) openListening()
    }

    /** 这次打开是装好后的头一次。横竖屏切换会重走一遍启动，所以记在这里，不能只看上面那个标记。 */
    private var firstOpen = false

    /** 音色页停在哪；页面重建后回到原处。 */
    internal val libraryPlace = LibraryPlace(::boxChanged)

    private fun boxChanged(text: String, drafting: Boolean) = searchDesk.follow(text, drafting)

    /** 社区搜索框：打字、联想、删条件都只在手机里算，点了搜索才交给 [plaza]。 */
    internal val searchDesk: SearchDesk by lazy {
        val app = getApplication<Application>()
        SearchDesk(
            scope = viewModelScope,
            // 换机、备份都不带走。
            history = SearchHistory({ File(app.noBackupFilesDir, "search_history.json") }),
            send = { text, order -> libraryPlace.search(plaza, text, order) },
            put = { text -> libraryPlace.queries = libraryPlace.queries.with(ModelSearchPolicy.COMMUNITY, text) },
            notice = ::postNotice,
        )
    }

    /** 应用里带的离线精标，没有网也能查。 */
    private val localVoices by lazy {
        val app = getApplication<Application>()
        val keys = SearchIndexConfig.keys()
        // 换机、备份都不带走。
        val store = IndexStore({ File(app.noBackupFilesDir, "search_index") }, baseline = { app.assets.open("search/v1/index.bin").use { it.readBytes() } }, keys)
        LocalVoices(store, IndexSync(SearchIndexConfig.ORIGIN, keys, store, fetch = { url, etag, most -> IndexSync.download(url, etag, most) }), record = RvcDiagnostics::record)
    }

    /** 社区广场：搜到哪、翻到哪、收藏了什么，离开再回来都还在。 */
    internal val plaza by lazy {
        val app = getApplication<Application>()
        CommunityPlaza(
            scope = viewModelScope,
            shelf = PlazaShelf(starsFile = { File(app.filesDir, "community_stars.json") }, lists = { File(app.cacheDir, "community_lists") }),
            search = { ask, sort -> ModelHubNetwork.searchCommunity(ask, sort) },
            look = { source, owner, name -> ModelHubNetwork.findCommunityRepo(source, owner, name) },
            local = localVoices::find,
            seek = { card -> ModelHubNetwork.findLocalCard(card) },
            notice = ::postNotice,
        )
    }

    /** 正在看的那个社区仓库：有哪些音色、选了哪个。 */
    internal val repos by lazy {
        val app = getApplication<Application>()
        RepoBrowser(viewModelScope, RepoFileShelf({ File(app.cacheDir, "community_files") }), fetch = { card, root -> ModelHubNetwork.listCommunityFiles(card, root) })
    }

    /** 更新包的下载和安装，全应用就这一份：启动后的抽屉和设置里的「检查更新」都从这里走。 */
    internal val updates by lazy {
        val app = getApplication<Application>()
        UpdateDownloads(
            scope = viewModelScope,
            fetch = { info, onPercent ->
                Updater.download(app, info) { got, total, _ -> if (total > 0L) onPercent((got * 100 / total).toInt().coerceIn(0, 100)) }
            },
            install = { apk -> Updater.install(app, apk) },
        )
    }

    internal val updateMemory: UpdateMemory by lazy { PrefsUpdateMemory(core.prefs) }

    /** 启动后查到的新版本；规矩见 [UpdatePrompt]，设置里的「检查更新」不受它限制。 */
    internal val updatePrompt by lazy {
        UpdatePrompt(updateMemory, currentCode = BuildConfig.VERSION_CODE.toLong(), check = { checkUpdate() }, downloads = updates)
    }

    /** 自建更新源（`update_url`）排在官方后面。 */
    internal suspend fun checkUpdate(): Updater.Result =
        Updater.check(getApplication(), core.prefs.getString("update_url", null)?.takeIf { it.isNotBlank() })

    /** 离线精标有没有新的。没配下载源时一个请求都不发；正在变声、正在打字时也不去看。 */
    fun lookForIndex() {
        viewModelScope.launch { localVoices.renew { !_halActive.value && !searchDesk.view.value.open } }
    }

    fun lookForUpdate() {
        // 界面预览版的包名不同，装不上正式版，不去查。
        if (BuildConfig.DESIGN_BUILD) return
        viewModelScope.launch { updatePrompt.look(firstOpen) }
    }

    fun installUpdate() = updatePrompt.update()

    /** 用户亲手换的音色。头一次用它就带去听一遍；正在变声时不打断。 */
    fun pickVoice(id: String) {
        if (_currentRoleId.value == id) return
        val used = paramPrefKey(id, "key")?.let(core.prefs::contains) == true
        val live = _halActive.value || voiceStartJob?.isActive == true
        setCurrentRole(id)
        if (_currentRoleId.value == id && ListenFlow.opensAfterPicking(live, used)) openListening()
    }

    private val _otherAppsGuide = MutableStateFlow(false)
    val otherAppsGuide: StateFlow<Boolean> = _otherAppsGuide.asStateFlow()

    fun openOtherAppsGuide() {
        _otherAppsGuide.value = true
    }

    /** T-198：省电设置去过一次，首页就不再提；通道抽屉里还留着，直到系统放行。 */
    private val _powerHintVisited = MutableStateFlow(core.prefs.getBoolean("power_hint_visited", false))
    val powerHintVisited: StateFlow<Boolean> = _powerHintVisited.asStateFlow()

    fun openPowerSettings(context: android.content.Context) {
        if (!AppPermissions.openDetails(context)) return
        core.prefs.edit().putBoolean("power_hint_visited", true).apply()
        _powerHintVisited.value = true
    }

    fun closeOtherAppsGuide() {
        _otherAppsGuide.value = false
    }

    private val _mcpPage = MutableStateFlow(false)
    /** 「AI 连接」那一页开着没有。 */
    val mcpPage: StateFlow<Boolean> = _mcpPage.asStateFlow()

    fun openMcpPage() {
        _mcpPage.value = true
    }

    fun closeMcpPage() {
        _mcpPage.value = false
    }

    /** 用到别的应用之前差什么。会问系统和 Shizuku，不在界面线程上调用。 */
    internal fun otherAppsFacts(): OtherAppsFacts {
        val app = getApplication<Application>()
        return OtherAppsFacts(
            sdk = android.os.Build.VERSION.SDK_INT,
            rooted = UserFacingLabels.hasRoot(_rootType.value),
            installed = runCatching { app.packageManager.getPackageInfo(OtherAppsGuide.SHIZUKU_PACKAGE, 0) }.isSuccess,
            running = WhaleShizukuLauncher.shizukuRunning(),
            allowed = WhaleShizukuLauncher.shizukuPermitted(app),
            blocked = WhaleShizukuLauncher.gateBlockedReason(app)?.let(PlainWords::reason),
            notifications = AppPermissions.notifications(app),
            background = AppPermissions.background(app),
        )
    }

    /** 准备好了，开始在别的应用里用：先换到能用的那条路，再开变声，通道会跟着接上。 */
    fun startForOtherApps() {
        viewModelScope.launch {
            val facts = withContext(Dispatchers.IO) { otherAppsFacts() }
            if (!OtherAppsGuide.ready(facts)) return@launch
            val mode = if (facts.allowed && facts.blocked == null) InjectMode.SHIZUKU else InjectMode.ROOT
            if (_injectMode.value != mode) {
                setInjectMode(mode)
                _injectOpening.first { !it }
            }
            if (_halActive.value) setInjectRunning(true)?.let { _notice.value = it } else setHalActive(true)
        }
    }

    fun setCurrentRole(id: String) {
        if (roleDeletionInProgress) {
            _notice.value = "正在删除音色，请稍后再换"
            return
        }
        val selected = _roles.value.firstOrNull { it.modelId == id }
        if (selected == null) { _notice.value = VOICE_GONE; return }
        if (!RoleManager.isStreamQdqRole(selected.dir)) {
            _notice.value = OLD_VOICE
            return
        }
        persistParams()
        RoleManager.setCurrentRole(core.prefs, id)
        com.rvc.app.rack.LiveRack.expect(selected.dir.name)
        turnTo(id)
        // 「最近使用」只记录真实切换成功的时间。
        val usedAt = System.currentTimeMillis()
        updateRoleMeta { markUsed(id, usedAt) }
        restoreParams(id)
        if (AppAudioPreview.isRunning()) {
            val restored = params()
            val accepted = AppAudioPreview.requestNativeRoleHotSwap(selected.dir, restored) { reason ->
                // The preview bridge has already stopped its local workers. Force the regular
                // lifecycle-serialized stop transaction as well, so injection/service state is
                // released instead of being left behind by a local-only stop.
                setHalActive(false, forceStop = true)
                _notice.value = "换音色失败：${PlainWords.reason(reason)}；变声已停止，请重新开启"
            }
            if (accepted) rackStays(selected.dir)
            if (!accepted) {
                setHalActive(false, forceStop = true)
                _notice.value = "音色已切换，请重新开启变声"
            }
        }
    }

    /**
     * 删除角色。若删除的是当前角色且桥接运行中 → 停止并提示。
     *
     * 【A3】文件递归删除与 `recoveryLock` 都搬到 `Dispatchers.IO`：旧实现在 UI 回调线程
     * 同步做磁盘操作，后台正在导入大音色包时会阻塞主线程甚至触发 ANR。
     */
    fun deleteRole(modelId: String) {
        if (roleDeletionInProgress) {
            _notice.value = "正在删除另一个音色，请稍等"
            return
        }
        roleDeletionInProgress = true
        viewModelScope.launch {
            var stoppedCurrentRole = false
            try {
                val ok = try {
                    RoleDeletionTransaction.run(
                        isCurrentRole = modelId == _currentRoleId.value,
                        stopAndAwait = {
                            setHalActive(false, forceStop = true)
                            voiceStopJob?.join()
                            check(!AppAudioPreview.isRunning() && !VirtualMicEngine.isRunning()) {
                                "变声还没有完全停下"
                            }
                            stoppedCurrentRole = true
                        },
                        delete = {
                            withContext(Dispatchers.IO) {
                                // 后台预热可能正往这个角色目录里写 .ort 缓存，等它放手再删，免得删到一半又冒出新文件。
                                runCatching { warmUp.excluding { RoleManager.deleteRole(core.filesDir, core.prefs, modelId) } }
                                    .getOrDefault(false)
                            }
                        },
                    )
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    RvcDiagnostics.record("Role deletion transaction failed: ${failure.javaClass.simpleName}")
                    false
                }
                if (ok) withContext(Dispatchers.IO) { runCatching { roleMetaStore.remove(modelId) } }
                if (ok) {
                    rack.forget(modelId)
                    ledger.forget(modelId)
                    references.drop(modelId)
                }
                // Keep start/switch gated until the post-delete role scan has committed its state.
                refreshRoles().join()
                _notice.value = when {
                    ok && stoppedCurrentRole -> "音色已删除，变声已停止"
                    ok -> "音色已删除"
                    else -> "删除失败，请停止变声后再试一次"
                }
            } finally {
                roleDeletionInProgress = false
            }
        }
    }

    /**
     * 重命名角色（异步）。结果切回主线程刷新角色并回调 [onResult]（UI 用它决定是否关窗）。
     *
     * 【A3】`renameRole` 现在持 `recoveryLock` 并做原子写回，绝不能在主线程同步跑。
     */
    fun renameRole(modelId: String, newName: String, onResult: (Boolean) -> Unit = {}) {
        val old = _roles.value.firstOrNull { it.modelId == modelId }?.name.orEmpty()
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { makeover.rename(modelId, old, newName) == null }.getOrDefault(false) }
            if (ok) refreshRoles()
            _notice.value = if (ok) "已重命名为 ${newName.trim()}" else "重命名失败"
            onResult(ok)
        }
    }

    /** T-237：AI 改的名字，不弹提示。列表刷新好了才回来，不在主线程上叫。返回没改成的原因。 */
    internal fun renameQuietly(modelId: String, newName: String): String? {
        val old = _roles.value.firstOrNull { it.modelId == modelId }?.name ?: return "没有这个音色"
        makeover.rename(modelId, old, newName)?.let { return it }
        kotlinx.coroutines.runBlocking { refreshRoles(adopt = false).join() }
        return null
    }

    // ---------------- 【A3】无 journal 残留共享件备份：只读统计 + 受控清理 ----------------

    private val _retainedShared = MutableStateFlow(
        SafeZipInstaller.RetainedSharedSummary(emptyList(), 0L),
    )
    /** 当前被保守保留的孤立共享件备份；为空时设置页不显示任何入口。 */
    internal val retainedSharedSummary: StateFlow<SafeZipInstaller.RetainedSharedSummary> =
        _retainedShared.asStateFlow()

    /** 在 IO 线程刷新残留备份统计（启动、导入后、清理后调用）。 */
    fun refreshRetainedSharedSummary() {
        viewModelScope.launch(Dispatchers.IO) {
            val summary = runCatching { RoleManager.retainedSharedSummary(core.filesDir) }
                .getOrDefault(SafeZipInstaller.RetainedSharedSummary(emptyList(), 0L))
            withContext(Dispatchers.Main) { _retainedShared.value = summary }
        }
    }

    /** 清理孤立残留备份（IO 线程），完成后刷新统计并提示释放量。 */
    fun purgeRetainedSharedTransactions() {
        viewModelScope.launch(Dispatchers.IO) {
            val before = runCatching { RoleManager.retainedSharedSummary(core.filesDir) }.getOrNull()
            val removed = runCatching { RoleManager.purgeRetainedSharedTransactions(core.filesDir) }.getOrDefault(0)
            val after = runCatching { RoleManager.retainedSharedSummary(core.filesDir) }
                .getOrDefault(SafeZipInstaller.RetainedSharedSummary(emptyList(), 0L))
            val freedMb = (((before?.totalBytes ?: 0L) - after.totalBytes).coerceAtLeast(0L)) / (1024 * 1024)
            withContext(Dispatchers.Main) {
                _retainedShared.value = after
                _notice.value = if (removed > 0) {
                    "已清理 $removed 份旧备份，腾出约 $freedMb MB"
                } else {
                    "没有可清理的旧备份"
                }
            }
        }
    }

    /**
     * 「⋯ → 放一张自己的图片」：系统照片选择器的图片居中裁方、压成 WebP 存进角色目录；
     * 递增 avatarRevision，「我的模型」卡片、迷你条与总线首页 Hero 同时刷新。
     */
    fun setCustomCover(modelId: String, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                RoleManager.importCustomCover(getApplication(), uri, core.filesDir, modelId)
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    _avatarRevision.value++
                    _notice.value = "图片已换上"
                }
            }.onFailure { error ->
                withContext(Dispatchers.Main) {
                    _notice.value = "图片没换成：${PlainWords.why(error)}"
                }
            }
        }
    }

    /** 「去掉这张图片」：删掉用户自己放的那张，回到声纹记号。 */
    fun restoreDefaultCover(modelId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val removed = runCatching { RoleManager.restoreDefaultCover(core.filesDir, modelId) }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                if (removed) _avatarRevision.value++
                _notice.value = if (removed) "图片已去掉" else "这个音色没有放过图片"
            }
        }
    }

    // ---------------- 一次性提示(跨页全局,如首页/模型包共用) ----------------

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    /** 发一条一次性提示(UI 展示后调 consumeNotice 清除)。 */
    fun postNotice(msg: String) {
        _notice.value = msg
    }

    fun consumeNotice() {
        _notice.value = null
    }

    /** SAF 端上原版 .pth + 可选 .index 导入；仅提示变声状态，不控制引擎。 */
    fun importPth(uri: Uri, indexUri: Uri?, displayName: String) {
        if (_downloading.value) { _importResult.value = BUSY; return }
        _downloading.value = true
        _downloadProgress.value = 0
        _downloadState.value = "正在准备导入…"
        _pthImportCancellable.value = true
        val op = importDesk.begin()
        pthImportJob = viewModelScope.launch {
            _importResult.value = null
            try {
                val app = getApplication<Application>()
                val result = withContext(Dispatchers.IO) {
                    val importJob = coroutineContext[kotlinx.coroutines.Job]
                    convertAndRegisterPth(
                        app, pickedVoice(app, uri, indexUri, displayName),
                        stage = { stage, pct ->
                            _downloadProgress.value = pct.coerceIn(0, 100)
                            _downloadState.value = stage
                        },
                        onFail = { message -> _importResult.value = message },
                        isCancelled = { importJob?.isActive == false },
                        // 过了这一步就进入注册阶段，不再允许中途取消，避免半注册的角色。
                        onRegistering = { _pthImportCancellable.value = false },
                    )
                }
                if (result != null) {
                    val tally = if (result.patched) ImportTally(patched = 1) else ImportTally(made = listOf(ImportTally.Made(result.id, result.note, displayName)))
                    // 出了卡片就不再另外提示一遍。
                    _importResult.value = finishImport(ImportDone(op, ImportFrom.LOCAL, tally, result.note.orEmpty()))
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                _importResult.value = "导入已取消"
                throw cancelled
            } catch (e: Throwable) {
                _importResult.value = "导入失败：${PlainWords.why(e)}"
            } finally {
                PthInstall.invalidate(uri.toString(), displayName)
                // Issue #195 / 真机反馈：结果（成功 / 失败原因 / 取消）同时发全局提示——
                // 从模型页导入时不再「静默返回」，失败原因用 PthImportErrors 的人话文案。
                _importResult.value?.let { _notice.value = it }
                _pthImportCancellable.value = false
                pthImportJob = null
                _downloading.value = false
                _downloadProgress.value = 0
                _downloadState.value = null
            }
        }
    }

    /** 取消正在进行的本地 .pth 转换；已进入注册阶段时不再可取消。批量和压缩包导入时：当前 .pth 转换立即停，已在注册 / 解包的那个做完后停。 */
    fun cancelPthImport() {
        val batch = batchCancel
        if (batch != null) {
            batch.set(true)
            _downloadState.value = "正在取消导入…"
            return
        }
        if (_pthImportCancellable.value) pthImportJob?.cancel()
    }

    /** 文件选择器里选的 .pth，和（可选的）它的 .index。 */
    private fun pickedVoice(app: Application, uri: Uri, indexUri: Uri?, displayName: String): VoiceSource = VoiceSource(
        request = uri.toString(),
        displayName = displayName,
        open = { app.contentResolver.openInputStream(uri) },
        convertIndex = indexUri?.let { index -> { dir: File, dim: Int -> IndexConvert.run(app, index, dir, dim).outputFile } },
    )

    /** 压缩包里的一个音色：模型和索引都直接从包里读。 */
    private fun packedVoice(app: Application, uri: Uri, voice: VoicePackage.Voice): VoiceSource = VoiceSource(
        request = "$uri!/${voice.path}",
        displayName = "${voice.name}.pth",
        open = { voice.open() },
        convertIndex = voice.indexes.takeIf { it.isNotEmpty() }?.let {
            { dir: File, dim: Int ->
                val index = voice.indexFor(dim)
                index.open().use { IndexConvert.runStream(app, it, index.size, dir, dim).outputFile }
            }
        },
        indexNote = voice.indexNote,
    )

    /** 一个 .pth 装完了：[note] 是要提醒用户的话。[patched] = 本来就有这个音色，这次只给它补了快速声码器。 */
    private class VoiceDone(val id: String, val note: String?, val patched: Boolean = false)

    /**
     * 单个 .pth：转换 → （可选）关联索引 → 注册角色。必须在 IO 线程调用。
     * 转换失败时经 [onFail] 给出原因并返回 null；取消时抛 CancellationException（PthImportCancelled）。
     * T-196：手机里的同名音色好好的、只差快速声码器，又是同一份 .pth 时，只补那一个文件。
     */
    private fun convertAndRegisterPth(
        app: Application,
        source: VoiceSource,
        stage: (String, Int) -> Unit,
        onFail: (String) -> Unit,
        isCancelled: () -> Boolean,
        onRegistering: () -> Unit,
    ): VoiceDone? {
        // 转换要一两分钟：重名的一开始就说，不等转完才发现。
        val wanted = PthConvert.cleanVoiceId(source.displayName)
        val gap = if (com.rvc.app.nativeengine.DecoderNative.ready) RoleManager.decoderGap(core.filesDir, wanted) else null
        check(gap != null || RoleManager.resolveRoleDir(core.filesDir, wanted) == null) { PthImportErrors.ERR_VOICE_EXISTS }
        val converted = PthConvert.run(
            app, source,
            progress = stage,
            onFail = onFail,
            preferredTier = gap?.tier ?: if (com.rvc.app.nativeengine.NativeEngineConfig.Tier.fromPref(_nativeTierSetting.value).len >
                com.rvc.app.nativeengine.GeneratorOutputRate.STD_FRAMES) "b50" else "std",
            buildBothTiers = false,
            isCancelled = isCancelled,
            patchVoice = gap?.voice,
        ) ?: return null
        onRegistering()
        if (gap != null) {
            stage("正在补上快速声码器…", 98)
            val patch = converted.primaryGenerator.parentFile?.let { RoleManager.patchDecoder(core.filesDir, gap, it) }
            RvcDiagnostics.record("补快速声码器：${gap.id} → ${patch?.outcome}${patch?.reason?.let { "（$it）" } ?: ""}")
            return VoiceDone(gap.id, RoleRegistrationPolicy.patchNotice(gap.name, patch), patched = true)
        }
        val existingRole = RoleManager.resolveRoleDir(core.filesDir, converted.vid)
        if (existingRole != null) {
            runCatching {
                val staging = converted.primaryGenerator.parentFile
                if (staging != null && staging.name.startsWith(".pth-stage-") &&
                    staging.canonicalFile.parentFile == RoleManager.rolesDir(core.filesDir).canonicalFile
                ) staging.deleteRecursively()
            }
            throw IllegalStateException(PthImportErrors.ERR_VOICE_EXISTS)
        }
        var index = converted.indexBin
        var indexNote = source.indexNote
        if (source.convertIndex != null) {
            stage("正在处理索引…", 97)
            val stagingDir = converted.primaryGenerator.parentFile
            if (stagingDir == null || !stagingDir.name.startsWith(".pth-stage-")) {
                throw IllegalStateException(PthImportErrors.ERR_VOICE_EXISTS)
            }
            // 索引只影响像不像：它有问题时音色照装，原因记进体检身份证。
            runCatching { source.convertIndex.invoke(stagingDir, converted.featureDim) }
                .onSuccess { index = it }
                .onFailure { indexNote = PlainWords.why(it) }
        }
        val done = RoleManager.registerImportedRoleDetailed(core.filesDir, converted.vid, converted.generatorStd, converted.generatorB50, index, converted.sr, converted.version, true, converted.outputSampleRates, converted.info, indexNote)
        val finalId = done.id
        // T-107 F1：缓存只认注册事务确认的最终角色（复用 / 重名另存后的 ID）。
        converted.buildKey?.let { PthInstall.bindFinal(it, finalId) }
        val warnings = listOfNotNull(
            if (done.damaged) RoleRegistrationPolicy.damagedKept(converted.vid) else null,
            indexNote?.let { "索引没用上：$it" },
        )
        stage("导入完成", 100)
        return VoiceDone(finalId, warnings.joinToString("；").ifEmpty { null })
    }

    @Volatile private var batchCancel: java.util.concurrent.atomic.AtomicBoolean? = null

    /** 一次能取消的导入。[cancel] 是用户按的取消；[isCancelled] 还包括页面整个关掉。[byAi] 是 AI 请求的。 */
    private class ImportTask(val app: Application, val cancel: java.util.concurrent.atomic.AtomicBoolean, val byAi: Boolean, val isCancelled: () -> Boolean) {
        /** 公共文件所有音色都在用，AI 不能换。 */
        fun refuseShared(zip: File) {
            if (byAi && RoleManager.isSharedPackage(zip)) error("这个包里是鲸变的公共文件，不是音色，要用户自己导入")
        }
    }

    /** T-237：替 AI 装音色时，走到哪了、最后怎么样，往这里报。 */
    internal interface ImportWatch {
        val cancel: java.util.concurrent.atomic.AtomicBoolean
        fun step(fetching: Boolean, text: String, percent: Int)

        /** 一定会叫一次，就算页面整个关掉了。[said] 是给人看的总结。 */
        fun ended(said: String, tally: ImportTally)
    }

    @Volatile private var importWatch: ImportWatch? = null

    /** 音色页自己在装社区里的 .pth：那一个任务跟着页面走，不经过 [startImport]。 */
    @Volatile internal var pageImporting = false

    /** 正在装音色，不管是谁请求的。 */
    internal val importing: Boolean get() = batchCancel != null || pthImportJob?.isActive == true || pageImporting

    /** 导入结束：[message] 是不出卡片时说的话，[tally] 里有新装上的才出卡片。 */
    private class ImportEnd(val message: String, val tally: ImportTally = ImportTally())

    /**
     * 批量导入：文件选择器多选的 .pth / .zip 按顺序排队转换（同一时刻只转一个，避免内存与 CPU 叠加）；
     * 一起选上的 .index 按名字配给模型。任务条显示「第 x/y 个」与总进度；取消在安全点生效。
     */
    fun importBatch(uris: List<Uri>) {
        if (uris.isEmpty()) return
        startImport("正在准备导入…") { task ->
            val names = uris.map { displayNameOf(task.app, it) }
            val indexOf = VoiceNames.pairFiles(names)
            val queue = names.indices.filter { it !in indexOf.values }
            val plan = BatchImportPlan(queue.map { BatchImportPlan.Item(uris[it].toString(), names[it]) })
            plan.runEach(task.cancel, ::showProgress) { i, item, stage ->
                val uri = uris[queue[i]]
                when (BatchImportPlan.kindOf(item.name)) {
                    BatchImportPlan.Kind.SKIP -> {
                        plan.skip(i, if (item.name.trim().endsWith(".index", ignoreCase = true)) "索引要和同名的 .pth 一起选" else "不是 .pth / .zip")
                        null
                    }
                    BatchImportPlan.Kind.ZIP -> {
                        installZip(task, uri, item.name, stage).plan.foldInto(plan, i)
                        null
                    }
                    BatchImportPlan.Kind.PTH -> installVoice(task, pickedVoice(task.app, uri, indexOf[queue[i]]?.let { uris[it] }, item.name), stage).also { plan.record(i, it) }.note
                }
            }
            ImportEnd(plan.summary(), plan.tally())
        }
    }

    private fun BatchImportPlan.record(i: Int, done: VoiceDone) = if (done.patched) patched(i) else made(i, done.id)

    /** 转换并注册一个音色；不成功时抛出原因。 */
    private fun installVoice(task: ImportTask, source: VoiceSource, stage: (String, Int) -> Unit): VoiceDone {
        var reason: String? = null
        try {
            return convertAndRegisterPth(
                task.app, source,
                stage = stage,
                onFail = { reason = it },
                isCancelled = task.isCancelled,
                onRegistering = {},
            ) ?: error(reason ?: "转换失败")
        } finally {
            PthInstall.invalidate(source.request, source.displayName)
        }
    }

    /** 批量导入和压缩包导入的共同外壳：与别的下载、导入互斥，可以取消，收尾一定复位任务条。[work] 在 IO 线程上跑。 */
    private fun startImport(firstStage: String, from: ImportFrom = ImportFrom.LOCAL, about: ImportAbout = ImportAbout(), repo: ImportRepo? = null, watch: ImportWatch? = null, work: (ImportTask) -> ImportEnd): Boolean {
        if (_downloading.value || pageImporting) {
            if (watch == null) {
                _importResult.value = BUSY
                _notice.value = BUSY
            }
            return false
        }
        val cancel = watch?.cancel ?: java.util.concurrent.atomic.AtomicBoolean(false)
        batchCancel = cancel
        importWatch = watch
        _downloading.value = true
        _pthImportCancellable.value = true
        _importResult.value = null
        showStep(firstStage, 0, fetching = from == ImportFrom.COMMUNITY)
        val app = getApplication<Application>()
        val op = importDesk.begin()
        var last = ImportEnd("导入已取消")
        val job = viewModelScope.launch {
            var said: String? = last.message
            try {
                val end = withContext(Dispatchers.IO) {
                    val batchJob = coroutineContext[kotlinx.coroutines.Job]
                    val task = ImportTask(
                        app,
                        cancel,
                        byAi = watch != null,
                        isCancelled = { cancel.get() || batchJob?.isActive == false },
                    )
                    work(task)
                }
                last = end
                said = finishImport(ImportDone(op, from, end.tally, end.message, about, repo))
            } finally {
                batchCancel = null
                importWatch = null
                _pthImportCancellable.value = false
                pthImportJob = null
                _downloading.value = false
                _downloadProgress.value = 0
                _downloadState.value = null
                // 出了卡片的，成败都写在卡片上；没出的走一次性提示，在哪一页都看得到。
                _importResult.value = said
                said?.let { _notice.value = it }
            }
        }
        pthImportJob = job
        job.invokeOnCompletion { watch?.ended(last.message, last.tally) }
        return true
    }

    private fun showProgress(text: String, percent: Int) = showStep(text, percent, fetching = false)
    private fun showStep(text: String, percent: Int, fetching: Boolean) {
        _downloadProgress.value = percent.coerceIn(0, 100)
        _downloadState.value = text
        importWatch?.step(fetching, text, percent)
    }

    /**
     * T-237：AI 请求装的一个音色。和用户自己点导入是同一条路、同一把锁，任务条和「导入成功」的卡片也一样。
     * 在主线程上叫；返回没开始的原因。
     */
    internal fun importForAi(ask: com.rvc.app.mcp.PhoneImport, watch: ImportWatch): String? {
        val started = when (ask) {
            is com.rvc.app.mcp.PhoneImport.Upload -> importUpload(ask, watch)
            is com.rvc.app.mcp.PhoneImport.Community ->
                if (ask.order.main.metadata.kind == ModelScopeCatalog.FileKind.ZIP) importCommunityZip(ask.order, watch) else importCommunityVoice(ask.order, watch)
        }
        return if (started) null else BUSY
    }

    /** 电脑传过来的一个 .pth 或 .zip。 */
    private fun importUpload(ask: com.rvc.app.mcp.PhoneImport.Upload, watch: ImportWatch): Boolean = startImport("正在准备导入…", watch = watch) { task ->
        val uri = Uri.fromFile(ask.file)
        if (ask.name.endsWith(".zip", ignoreCase = true)) endOfZip(task, "电脑传来的/${ask.name}".take(120)) { installZip(task, uri, ask.name, ::showProgress, local = ask.file) }
        else endOfVoice(task) {
            val done = installVoice(task, pickedVoice(task.app, uri, null, ask.name), ::showProgress)
            ImportEnd(done.note ?: "音色已导入", if (done.patched) ImportTally(patched = 1) else ImportTally(made = listOf(ImportTally.Made(done.id, done.note, ask.name))))
        }
    }

    /** 社区里的一个 .pth，连配好的索引。下载核对和转换都是 [ModelHubNetwork.importModelScopeFiles] 做的，和音色页同一份。 */
    private fun importCommunityVoice(order: ImportOrder, watch: ImportWatch): Boolean =
        startImport("正在下载音色…", ImportFrom.COMMUNITY, ImportAbout.of(order.card, null), ImportRepo.of(order.card), watch) { task ->
            endOfVoice(task) {
                val result = stoppable(task.isCancelled) { registering ->
                    ModelHubNetwork.importModelScopeFiles(
                        task.app, order, licenseConfirmed = true,
                        onProgress = { now ->
                            val percent = now.percent ?: 0
                            showStep(now.stage, if (now.fetching) ArchiveProgress.downloading(percent.toLong(), 100L) else ArchiveProgress.installing(percent), now.fetching)
                        },
                        onRegistering = registering,
                    )
                }
                val made = result.imported
                if (made == null) {
                    repos.forget(order.card)
                    error(result.error ?: "没能装上，请再试一次")
                }
                runCatching { roleMetaStore.markCommunity(listOf(made.roleId)) }
                ImportEnd("已导入，在「我的音色」里", ImportTally(made = listOf(ImportTally.Made(made.roleId, file = order.main.metadata.name))))
            }
        }

    /**
     * T-239：拿几个装好的音色按份额调出一个新的。和导入是同一个外壳：同一把锁、同一条进度、同一张「装好了」的卡片；
     * 另外占住声音那条路的租约，变声、转换文件、试变声都和它抢不到一起。[asked] 是编号和份额，[onEnd] 收调出来的音色，没调成就是 null 和原因。
     * 在主线程上叫；返回没开始的原因。
     */
    internal fun blendVoices(asked: List<Pair<String, Double>>, name: String, includeIndex: Boolean, watch: ImportWatch? = null, onEnd: (BlendMade?, String) -> Unit): String? {
        if (PreviewSession.ownerSession != 0 || turning == true) return "请先停止变声，再调音色"
        PreviewSession.exclusiveHolder()?.let { return "${it}还没结束，等它完成再调" }
        val chosen = asked.map { (id, weight) -> (_roles.value.firstOrNull { it.modelId == id } ?: return "选的音色里有一个不在了，重新选一下").let { it.copy(name = voiceDisplayName(it.name)) } to weight }
        val started = startImport("正在核对这几个音色", ImportFrom.BLEND, watch = watch) { task ->
            val lease = PreviewSession.acquireExclusiveLease(PreviewSession.BLEND_HOLDER)
            var made: BlendMade? = null
            val end = if (lease == null) ImportEnd("$BLEND_FAILED${PreviewSession.exclusiveHolder()?.let { "${it}还没结束" } ?: "正在变声"}，停了再调") else try {
                made = lease.use { blend(task, chosen, name, includeIndex) }
                ImportEnd("「${made.name}」调好了，在「我的音色」里", ImportTally(made = listOf(ImportTally.Made(made.id, made.notes.firstOrNull(), made.recipe.brief()))))
            } catch (c: java.util.concurrent.CancellationException) {
                if (!task.cancel.get()) throw c
                ImportEnd("调色已取消")
            } catch (refused: BlendRefused) {
                ImportEnd("$BLEND_FAILED${refused.say}")
            } catch (e: Throwable) {
                ImportEnd("$BLEND_FAILED${PlainWords.why(e)}")
            }
            onEnd(made, end.message)
            end
        }
        return if (started) null else BUSY
    }

    /** 调色盘上选着的，关掉再打开还在。只在主线程上改。 */
    internal val blendPicks = MutableStateFlow(BlendPicks())
    private val _blendRun = MutableStateFlow(BlendRun())
    internal val blendRun: StateFlow<BlendRun> = _blendRun.asStateFlow()

    /** 打开调色盘：上一次的结果不再提，正在调的接着看。 */
    internal fun openBlend() {
        if (!_blendRun.value.running) _blendRun.value = BlendRun()
    }

    /** 调色盘上点了「调出新音色」。 */
    internal fun blendPicked(name: String, includeIndex: Boolean) {
        _blendRun.value = BlendRun(running = true)
        blendVoices(blendPicks.value.run { ids.zip(shares) }, name, includeIndex) { made, said -> _blendRun.value = BlendRun(why = said.takeIf { made == null }, made = made != null) }
            ?.let { _blendRun.value = BlendRun(why = it) }
    }

    private fun blend(task: ImportTask, chosen: List<Pair<RoleInfo, Double>>, name: String, includeIndex: Boolean): BlendMade {
        val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
        val blender = VoiceBlender(task.app.filesDir, { file, features -> ModelCheck.dryRunVoiced(env, file, features) })
        return blender.make(chosen, name, includeIndex, _roles.value.mapTo(HashSet()) { it.name }, object : VoiceBlender.Watch {
            override fun stopped(): Boolean = task.isCancelled()
            override fun step(stage: String, percent: Int) = showStep(stage, percent, fetching = false)
            override fun registering() { if (task.isCancelled()) throw PthImportCancelled() }
            override fun paint(staged: File) = BlendCover.paint(staged, chosen.map { it.second })
        })
    }

    /** 装一个 .pth，取消和没装上都说成一句话。 */
    private fun endOfVoice(task: ImportTask, install: () -> ImportEnd): ImportEnd = try {
        install()
    } catch (c: java.util.concurrent.CancellationException) {
        if (!task.cancel.get()) throw c
        ImportEnd("导入已取消")
    } catch (e: Throwable) {
        ImportEnd("导入失败：${PlainWords.why(e).removePrefix("导入失败：")}")
    }

    private fun displayNameOf(app: Application, uri: Uri): String = runCatching {
        app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            val col = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (c.moveToFirst() && col >= 0) c.getString(col) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: (uri.lastPathSegment?.substringAfterLast('/') ?: "未命名文件")

    /** 文件选择器里挑的压缩包。 */
    fun importRole(uri: Uri) {
        importZip(uri, outside = false)
    }

    /**
     * 外部「用鲸变打开 / 分享」.zip 导入入口。
     *
     * 【A2】这里**不再**单独 `openInputStream(uri)` 做魔数预检：微信 / QQ 等一次性管道
     * provider 对同一 URI 第二次打开会直接失败，旧写法因此必然导入失败；且旧预检的
     * 单次 `read(ByteArray(4))` 不保证读满 4 字节，分片流会把合法 ZIP 误判成非法。
     * 魔数校验与 2 GiB 有界拷贝统一由 `RoleManager.importUri` →
     * `BoundedStreams.copyZipStreamBounded` 在**同一条流**里完成。
     */
    fun importExternalZip(uri: Uri) {
        importZip(uri, outside = true)
    }

    private fun importZip(uri: Uri, outside: Boolean) {
        if (outside) _notice.value = "正在导入压缩包…"
        startImport("正在读取压缩包…") { task ->
            // 【顺手建议】URI 可能超长（content:// 带查询串），只留
            // scheme+host+lastPathSegment 并限长 120，避免污染诊断日志。
            val safeUri = runCatching {
                "${uri.scheme}://${uri.host ?: "?"}/${uri.lastPathSegment ?: ""}".take(120)
            }.getOrDefault(uri.toString().take(120))
            endOfZip(task, safeUri) { installZip(task, uri, displayNameOf(task.app, uri), ::showProgress) }
        }
    }

    /** 装一个压缩包，把结果说成一句话。[from] 只写进诊断。 */
    private fun endOfZip(task: ImportTask, from: String, install: () -> ZipResult): ImportEnd = try {
        val result = install()
        val only = result.ids.firstOrNull()
        when {
            result.plan.size > 1 -> ImportEnd(result.plan.summary(), result.plan.tally())
            only == null && result.plan.outcome(0) == BatchImportPlan.Outcome.SKIPPED -> ImportEnd("没有导入：${result.plan.reason(0)}")
            // 没有新装的，但事情办成了：只给已有的音色补了一个文件。
            only == null && result.plan.outcome(0) == BatchImportPlan.Outcome.OK -> ImportEnd(result.plan.reason(0).orEmpty(), result.plan.tally())
            only == null -> error(result.plan.reason(0) ?: "没能装上")
            only == "shared" -> ImportEnd("公共文件已导入")
            else -> ImportEnd("音色已导入：$only" + (result.plan.reason(0)?.let { "；$it" } ?: ""), result.plan.tally())
        }
    } catch (c: java.util.concurrent.CancellationException) {
        if (!task.cancel.get()) throw c
        ImportEnd("导入已取消")
    } catch (e: Throwable) {
        // 【0.5.1 热修】导入失败不能只有 UI 提示（Glass 壳此前连提示都丢了），
        // 必须同时留一条可查诊断，真机排障才有据可依。
        val detail = "${e.javaClass.simpleName}: ${e.message ?: ""}".take(200)
        android.util.Log.w("RvcViewModel", "importExternalZip failed uri=$from -> $detail")
        RvcDiagnostics.record("外部 ZIP 导入失败 uri=$from -> $detail")
        ImportEnd("导入失败：${PlainWords.why(e).removePrefix("导入失败：")}")
    }

    /** 装完一个压缩包：[ids] 是装好的角色，[plan] 是里面每一个的成败。 */
    private class ZipResult(val ids: List<String>, val plan: BatchImportPlan)

    /**
     * 一个压缩包：鲸变自己的角色包、共享件照原来的办法装；别的当成装着 .pth / .index 的普通压缩包，里面的音色一个个转换。
     * 必须在 IO 线程调用。整个包都不能用时抛出原因。[local] 是已经下载到自己缓存里的包，不用再拷一份。
     */
    private fun installZip(task: ImportTask, uri: Uri, name: String, stage: (String, Int) -> Unit, local: File? = null): ZipResult {
        stage("正在读取压缩包…", 0)
        val ids = ArrayList<String>()
        val plan = borrowZip(task, uri, local) { zip ->
            if (RoleManager.isRolePackage(zip)) {
                task.refuseShared(zip)
                // 已经在自己手里的包不用再拷一份，也就没有别的地方会看一眼取消。
                if (task.isCancelled()) throw PthImportCancelled()
                stage("正在解压…", 0)
                BatchImportPlan(listOf(BatchImportPlan.Item(uri.toString(), name))).apply {
                    try {
                        ids += RoleManager.importZipFile(zip, core.filesDir)
                        ids.last().takeIf { it != "shared" }?.let { made(0, it) }
                        ok(0)
                    } catch (kept: VoiceKept) {
                        keep(0, kept.message.orEmpty())
                    }
                }
            } else {
                // 同一时刻只有一个导入，用固定的文件夹：上次中途被杀掉留下的，这次开头就清了。
                val work = File(task.app.cacheDir, "zipimport")
                try {
                    work.deleteRecursively()
                    check(work.isDirectory || work.mkdirs()) { "无法创建临时文件夹" }
                    VoicePackage.open(zip, name, work, task.isCancelled).use { pack -> installPackage(task, uri, pack, stage, ids) }
                } finally {
                    work.deleteRecursively()
                }
            }
        }
        if (ids.isEmpty() && task.cancel.get()) throw PthImportCancelled()
        return ZipResult(ids, plan)
    }

    private fun <T> borrowZip(task: ImportTask, uri: Uri, local: File?, install: (File) -> T): T =
        if (local != null) install(local) else RoleManager.importUri(task.app, uri, core.filesDir, task.isCancelled, install)

    /**
     * 社区里打包成 .zip 的音色：下载核对完，走和本地压缩包同一条路——拆包、配索引、挨个转换。
     * 下载和安装是同一个任务，随时能取消，离开页面也不断。调用前必须已经让用户确认过许可。
     */
    internal fun importCommunityZip(order: ImportOrder, watch: ImportWatch? = null): Boolean {
        val file = order.main
        return startImport("正在下载压缩包…", ImportFrom.COMMUNITY, ImportAbout.of(order.card, plaza.view.value.asked.takeIf { watch == null }), ImportRepo.of(order.card), watch) { task ->
            // 同一时刻只有一个导入，用固定的文件夹：上次中途被杀掉留下的，这次开头就清了。
            val dir = File(task.app.cacheDir, "modelzip")
            try {
                endOfZip(task, "${file.metadata.source.name.lowercase()}/${file.metadata.name}".take(120)) {
                    var note: String? = null
                    var percent = 0
                    val zip = try {
                        ModelHubNetwork.downloadModelScopeArchive(
                            order, dir, ModelHubNetwork.partsDir(task.app.cacheDir),
                            checkActive = { if (task.isCancelled()) throw PthImportCancelled() },
                            say = { said -> note = said; said?.let { showStep(it, percent, fetching = true) } },
                            onProgress = { done, total ->
                                percent = ArchiveProgress.downloading(done, total)
                                showStep(note ?: "正在下载压缩包…", percent, fetching = true)
                            },
                        )
                    } catch (e: Exception) {
                        if (e !is PthImportCancelled) repos.forget(order.card)
                        throw e
                    }
                    installZip(task, Uri.fromFile(zip), file.metadata.name, { text, pct -> showProgress(text, ArchiveProgress.installing(pct)) }, local = zip)
                        .also { result -> runCatching { roleMetaStore.markCommunity(result.ids.filter { it != "shared" }) } }
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    private fun installPackage(task: ImportTask, uri: Uri, pack: VoicePackage, stage: (String, Int) -> Unit, ids: MutableList<String>): BatchImportPlan {
        val plan = BatchImportPlan(pack.items.map { BatchImportPlan.Item(it.path, it.name) })
        plan.runEach(task.cancel, stage) { i, _, report ->
            when (val item = pack.items[i]) {
                is VoicePackage.Broken -> error(item.reason)
                is VoicePackage.Pack -> {
                    task.refuseShared(item.file)
                    report("正在解压…", 0)
                    ids += RoleManager.importZipFile(item.file, core.filesDir)
                    ids.last().takeIf { it != "shared" }?.let { plan.made(i, it) }
                    null
                }
                is VoicePackage.Voice -> {
                    val done = installVoice(task, packedVoice(task.app, uri, item), report)
                    plan.record(i, done)
                    // 只补了一个文件的那个本来就是用户的：不算新装的，封面也不换。
                    if (!done.patched) {
                        ids += done.id
                        item.picture?.let { useAuthorsPicture(done.id, it) }
                    }
                    done.note
                }
            }
        }
        return plan
    }

    /** 包里有作者自己的封面，就给刚装好的音色用上。图片坏了不要紧，音色照常能用。 */
    private fun useAuthorsPicture(id: String, picture: com.rvc.app.pthimport.PackedPicture) {
        runCatching { RoleManager.addPackedCover(core.filesDir, id, picture.read()) }
            .onSuccess { placed -> if (placed) _avatarRevision.update { it + 1 } }
            .onFailure { android.util.Log.w("RvcViewModel", "packed cover skipped: ${it.message}") }
    }

    // ---------------- 离线音频/视频文件变声（借鉴 mobile-rvc，免 Root） ----------------

    data class OfflineConvertUiState(
        val running: Boolean = false,
        val stage: String = "",
        val progress: Float = 0f,
        val detail: String = "",
        val result: OfflineAudioConverter.Result? = null,
        val error: String? = null,
    )

    private val _offlineConvert = MutableStateFlow(OfflineConvertUiState())
    val offlineConvert: StateFlow<OfflineConvertUiState> = _offlineConvert.asStateFlow()

    @Volatile private var offlineCancelFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    // T-107 F3：离线高精度（混合 FP16）只是本次工坊会话的选择，不落盘、不进全局偏好，实时永远读不到。
    private val _offlineVariant = MutableStateFlow<com.rvc.app.pthimport.GeneratorAsset?>(null)
    val offlineVariant: StateFlow<com.rvc.app.pthimport.GeneratorAsset?> = _offlineVariant.asStateFlow()
    private val _offlineHighPrecision = MutableStateFlow(false)
    val offlineHighPrecision: StateFlow<Boolean> = _offlineHighPrecision.asStateFlow()

    /** T-238：转文件前先照实时变声那一档降噪。和高精度一样只管这一次打开应用，不落盘。 */
    private val _offlineFollowsDenoise = MutableStateFlow(true)
    val offlineFollowsDenoise: StateFlow<Boolean> = _offlineFollowsDenoise.asStateFlow()

    fun setOfflineFollowsDenoise(on: Boolean) {
        _offlineFollowsDenoise.value = on
    }

    fun setOfflineHighPrecision(on: Boolean) {
        _offlineHighPrecision.value = on && _offlineVariant.value != null
    }

    /** 查当前角色、当前档位有没有已验收的离线混合 FP16 附图（APK 未带配方时立即得到 null）。 */
    fun refreshOfflineQuality() {
        viewModelScope.launch(Dispatchers.IO) {
            val roleDir = RoleManager.currentRoleDir(core.filesDir, core.prefs)?.let { File(it) }
            val tier = com.rvc.app.nativeengine.NativeEngineConfig.Tier.fromPref(core.prefs.getString("tier", "standard"))
            val found = roleDir?.let { runCatching { OfflineAudioConverter.offlineVariantFor(getApplication(), it, tier) }.getOrNull() }
            _offlineVariant.value = found
            if (found == null) _offlineHighPrecision.value = false
        }
    }

    fun startOfflineConvert(uri: Uri) {
        if (_offlineConvert.value.running) return
        if (AppAudioPreview.isRunning()) {
            _offlineConvert.value = _offlineConvert.value.copy(
                error = "请先停止变声，再转换文件",
            )
            return
        }
        val roleDir = RoleManager.currentRoleDir(core.filesDir, core.prefs)?.let { File(it) }
        if (roleDir == null || !RoleManager.isStreamQdqRole(roleDir)) {
            _offlineConvert.value = _offlineConvert.value.copy(
                error = PICK_VOICE,
            )
            return
        }
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        offlineCancelFlag = cancel
        val roleName = _roles.value.firstOrNull { it.modelId == _currentRoleId.value }?.name ?: "当前音色"
        val p = params()
        val denoise = if (_offlineFollowsDenoise.value) core.denoiseLevel() else DenoiseLevel.OFF

        _offlineConvert.value = OfflineConvertUiState(
            running = true,
            stage = "准备转换…",
            progress = 0.01f,
            detail = roleName,
            result = _offlineConvert.value.result,
            error = null,
        )

        com.rvc.app.mcp.McpLink.yieldTrial()
        val job = viewModelScope.launch {
            fitting.vacate()
            val outcome = withContext(Dispatchers.IO) {
                com.rvc.app.mcp.McpLink.awaitTrialGone()
                runCatching {
                    OfflineAudioConverter.convert(
                        context = getApplication(),
                        core = core,
                        sourceUri = uri,
                        roleDir = roleDir,
                        roleName = roleName,
                        voice = p,
                        rack = rack.view.value.settled,
                        cancelFlag = cancel,
                        variant = _offlineVariant.value.takeIf { _offlineHighPrecision.value },
                        denoise = denoise,
                        onProgress = { prog ->
                            _offlineConvert.value = _offlineConvert.value.copy(
                                running = true,
                                stage = prog.stage,
                                progress = prog.fraction,
                                detail = prog.detail,
                            )
                        },
                    )
                }
            }
            outcome.onSuccess { res ->
                val failedTag = if (res.failedBlocks > 0) " · 有 ${res.failedBlocks} 小段没算出来，成了静音" else ""
                // T-107 F3：如实说明实际生效的精度与回退原因。
                val precisionTag = when {
                    res.fallbackReason != null -> " · 高精度没用上，已按标准精度完成"
                    res.precisionUsed != com.rvc.app.pthimport.Precision.QDQ -> " · 高精度"
                    else -> ""
                }
                _offlineConvert.value = OfflineConvertUiState(
                    running = false,
                    stage = "转换完成",
                    progress = 1f,
                    detail = "${"%.1f".format(res.outputDurationSec)} 秒$failedTag$precisionTag",
                    result = res,
                    error = null,
                )
            }.onFailure { err ->
                _offlineConvert.value = _offlineConvert.value.copy(
                    running = false,
                    stage = if (err is OfflineAudioConverter.Cancelled) "已取消" else "",
                    progress = 0f,
                    detail = "",
                    error = if (err is OfflineAudioConverter.Cancelled) null else PlainWords.why(err),
                )
            }
        }
        // 页面 / ViewModel 销毁时让阻塞中的转换线程尽快收尾（释放引擎与机架句柄、删除半成品）。
        job.invokeOnCompletion { if (it != null) cancel.set(true) }
    }

    /** 把已生成的 WAV 复制到用户在系统文件选择器里选定的位置（「保存到文件」）。 */
    fun exportOfflineResult(target: Uri) {
        val res = _offlineConvert.value.result ?: return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val resolver = getApplication<Application>().contentResolver
                    val out = resolver.openOutputStream(target, "w") ?: throw IllegalStateException("无法写入所选位置")
                    out.use { o -> res.outputFile.inputStream().use { it.copyTo(o) } }
                }
            }
            _notice.value = ok.fold(
                onSuccess = { "已保存" },
                onFailure = { "保存失败：${PlainWords.why(it)}" },
            )
        }
    }

    fun cancelOfflineConvert() {
        offlineCancelFlag.set(true)
        if (_offlineConvert.value.running) {
            _offlineConvert.value = _offlineConvert.value.copy(stage = "正在取消…")
        }
    }

    fun clearOfflineConvertError() {
        _offlineConvert.value = _offlineConvert.value.copy(error = null)
    }

    // ---------------- T-117：回听片段的保存 / 分享 / 清空 ----------------

    /** 打开「⋯」时定格的片段：之后继续变声也不影响这次要保存的内容。 */
    private val _replayExport = MutableStateFlow<ReplayClip?>(null)
    internal val replayExport: StateFlow<ReplayClip?> = _replayExport.asStateFlow()
    private val _replayExporting = MutableStateFlow(false)
    val replayExporting: StateFlow<Boolean> = _replayExporting.asStateFlow()

    fun openReplayExport() {
        viewModelScope.launch {
            val clip = withContext(Dispatchers.Default) { LiveReplay.shelf.current() }
            if (clip == null) _notice.value = ReplayPolicy.EMPTY else _replayExport.value = clip
        }
    }

    fun closeReplayExport() {
        _replayExport.value = null
    }

    fun clearReplay() {
        ReplayPlayer.stop()
        LiveReplay.shelf.clear()
        _replayExport.value = null
    }

    /** 保存到系统文件选择器选定的位置。 */
    fun saveReplay(target: Uri) = exportReplay("保存") { file ->
        withContext(Dispatchers.IO) {
            val out = getApplication<Application>().contentResolver.openOutputStream(target, "w")
                ?: throw IllegalStateException("无法写入所选位置")
            out.use { o -> file.inputStream().use { it.copyTo(o) } }
        }
        _notice.value = "变声录音已保存"
    }

    /** 写好 WAV 后回到主线程交给 [open]（由界面拉起系统分享）。 */
    fun shareReplay(open: (File) -> Unit) = exportReplay("分享") { file -> open(file) }

    private fun exportReplay(action: String, deliver: suspend (File) -> Unit) {
        val clip = _replayExport.value
        if (clip == null) {
            _notice.value = "这段声音已经不在内存里了，请重新录一段"
            return
        }
        if (!_replayExporting.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    ReplayExport.write(File(OfflineAudioConverter.outputDir(getApplication()), ReplayExport.DIR), clip, System.currentTimeMillis())
                }
                deliver(file)
                _replayExport.value = null
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (t: Exception) {
                _notice.value = "${action}失败：${PlainWords.why(t)}"
            } finally {
                _replayExporting.value = false
            }
        }
    }

    /** 清除 importResult(UI 消费后调用,防止重复 toast)。 */
    fun consumeImportResult() {
        _importResult.value = null
    }

    private val _downloadState = MutableStateFlow<String?>(null)   // 状态文案
    private val _downloadProgress = MutableStateFlow(0)            // 0..100
    private val _downloading = MutableStateFlow(false)
    val downloadState: StateFlow<String?> = _downloadState.asStateFlow()
    val downloadProgress: StateFlow<Int> = _downloadProgress.asStateFlow()
    val downloading: StateFlow<Boolean> = _downloading.asStateFlow()
    /** 本地 .pth 导入可取消时为 true：界面只在此时显示真实的“取消”按钮。 */
    private val _pthImportCancellable = MutableStateFlow(false)
    val pthImportCancellable: StateFlow<Boolean> = _pthImportCancellable.asStateFlow()
    private var pthImportJob: kotlinx.coroutines.Job? = null
    data class BaseModelStatus(
        val hubertReady: Boolean, val vadReady: Boolean,
        /** 手机里有哪几个音高模型。 */
        val pitchReady: Set<com.rvc.app.nativeengine.F0Core>,
        /** 这次开始变声会用哪个，见 [com.rvc.app.nativeengine.F0Choice]。 */
        val pitch: com.rvc.app.nativeengine.F0Plan,
        /** 防串麦用的比对模型。主线程上第一眼不看它，等后台核对过再说有。 */
        val ownerReady: Boolean = false,
        /** 流式耳朵的模型。第一眼只看文件在不在，[earOwn]（不是官方那份，是自己导入的）要等后台核对过。 */
        val earReady: Boolean = false,
        val earOwn: Boolean = false,
    )

    /** 单独下载或导入的那一个资源走到哪了。[failure] = 没装上，为什么。 */
    data class ResourceWork(val kind: NativeBaseModels.Kind, val running: Boolean, val failure: String? = null)

    private val _resourceWork = MutableStateFlow<ResourceWork?>(null)
    /** [downloading] 只说有没有任务；这里说是哪一个，页面才能把进度和失败原因写在它自己那一行下面。 */
    val resourceWork: StateFlow<ResourceWork?> = _resourceWork.asStateFlow()

    private val _baseModelStatus = MutableStateFlow(readBaseModels(NativeModelStore::glimpse))
    val baseModelStatus: StateFlow<BaseModelStatus> = _baseModelStatus.asStateFlow()

    private fun readBaseModelStatus(): BaseModelStatus {
        val ear = NativeModelStore().resolveStreamEar(core.filesDir)
        return readBaseModels(NativeModelStore::resolve).copy(
            ownerReady = NativeModelStore().resolveOwnerVoice(core.filesDir) != null,
            earOwn = ear != null && !NativeBaseModels.isGenuine(ear, NativeBaseModels.Kind.STREAM_EAR),
        )
    }

    /** [locate] 在主线程上第一次看时只对大小，后面在后台看的都核对内容。 */
    private fun readBaseModels(locate: NativeModelStore.(com.rvc.app.nativeengine.F0Core, File) -> File?): BaseModelStatus {
        val store = NativeModelStore()
        val ready = com.rvc.app.nativeengine.F0Core.entries.filterTo(LinkedHashSet()) { store.locate(it, core.filesDir) != null }
        return BaseModelStatus(
            hubertReady = store.resolveHubert(core.filesDir) != null,
            vadReady = store.resolveSileroVad(core.filesDir) != null,
            pitchReady = ready,
            pitch = com.rvc.app.nativeengine.F0Choice.plan(core.prefs, ready),
            earReady = store.resolveStreamEar(core.filesDir) != null,
        )
    }

    private val baseModelRead = FreshRead(viewModelScope, Dispatchers.IO, ::readBaseModelStatus) { _baseModelStatus.value = it }

    /** 重新看一遍手机里有哪些基础模型。要翻好几个文件，在后台做；要等结果的 join 一下。 */
    fun refreshBaseModelStatus() = baseModelRead.refresh()

    /** 点了开始却缺基础模型：由外壳上的弹窗接手，把缺哪个文件、怎么补一次说清。 */
    private val _missingModelPrompt = MutableStateFlow(false)
    val missingModelPrompt: StateFlow<Boolean> = _missingModelPrompt.asStateFlow()

    fun dismissMissingModelPrompt() {
        _missingModelPrompt.value = false
    }

    /** 还没点开始就知道缺基础模型的地方（试衣间）也用同一个弹窗。 */
    fun showMissingModels() {
        viewModelScope.launch {
            refreshBaseModelStatus().join()
            _importResult.value = null
            _missingModelPrompt.value = true
        }
    }

    /** 本地 SAF 选择的基础模型，校验后安装到 app 私有 native-models 目录。 */
    fun importBaseModel(uri: Uri, kind: NativeBaseModels.Kind) {
        if (_downloading.value) { _importResult.value = BUSY; return }
        _downloading.value = true
        _downloadProgress.value = 0
        _downloadState.value = "正在导入 ${kind.title}…"
        _importResult.value = null
        _resourceWork.value = ResourceWork(kind, running = true)
        viewModelScope.launch {
            val failure = withContext(Dispatchers.IO) {
                try {
                    val input = getApplication<Application>().contentResolver.openInputStream(uri)
                        ?: throw IllegalArgumentException("无法读取所选文件")
                    NativeBaseModels.installFromStream(core.filesDir, kind, input)
                    null
                } catch (e: Throwable) {
                    "${kind.title} 导入失败：${PlainWords.why(e)}"
                }
            }
            val message = failure ?: "${kind.title} 已导入"
            _downloadState.value = message
            _importResult.value = message
            _downloadProgress.value = 100
            // 先换上新状态再说「下完了」：反过来会闪一下「还缺」。
            refreshBaseModelStatus().join()
            _resourceWork.value = ResourceWork(kind, running = false, failure = failure)
            _downloading.value = false
        }
    }

    /** 只由设置页“下载”按钮主动调用，不在启动/状态刷新时自动联网。 */
    fun downloadBaseModel(kind: NativeBaseModels.Kind) {
        if (_downloading.value) { _importResult.value = BUSY; return }
        _downloading.value = true
        _downloadProgress.value = 0
        _downloadState.value = "正在下载 ${kind.title}…"
        _importResult.value = null
        _resourceWork.value = ResourceWork(kind, running = true)
        viewModelScope.launch {
            var stuck = ""
            val got = withContext(Dispatchers.IO) {
                NativeBaseModels.fetch(core.filesDir, kind, stuck = { stuck = it }, onProgress = { done, total ->
                    val pct = if (total != null && total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
                    _downloadProgress.value = pct
                    _downloadState.value = "${kind.title}：${done / 1048576} MB / ${(total ?: kind.size) / 1048576} MB"
                })
            }
            val message = when (got) {
                NativeBaseModels.Fetched.READY -> "${kind.title} 已下载"
                NativeBaseModels.Fetched.FAILED -> "${kind.title} 下载失败，请检查网络后再试，或从手机里导入"
                NativeBaseModels.Fetched.UNUSABLE -> "${kind.title} 在这部手机上用不了，没有装上：${PlainWords.reason(stuck)}"
            }
            _downloadState.value = message
            _importResult.value = message
            _downloadProgress.value = if (got == NativeBaseModels.Fetched.READY) 100 else 0
            refreshBaseModelStatus().join()
            _resourceWork.value = ResourceWork(kind, running = false, failure = message.takeIf { got != NativeBaseModels.Fetched.READY })
            _downloading.value = false
        }
    }

    /** 面向普通用户的一键准备：按稳定顺序补齐 HuBERT 和这部手机要用的音高模型，再顺带取回 AI 降噪的小模型。 */
    fun downloadAllRequiredBaseModels() {
        if (_downloading.value) { _importResult.value = BUSY; return }
        _downloading.value = true
        _downloadProgress.value = 0
        _importResult.value = null
        viewModelScope.launch {
            var unusable: String? = null
            val success = withContext(Dispatchers.IO) {
                val kinds = MissingModels.missing(readBaseModelStatus())
                val tally = DownloadTally(kinds.map { it.size })
                kinds.withIndex().all { (index, kind) ->
                    showProgress(tally.text(index, 0L), tally.percent(index, 0L))
                    val got = NativeBaseModels.fetch(core.filesDir, kind, { done, _ -> showProgress(tally.text(index, done), tally.percent(index, done)) })
                    if (got == NativeBaseModels.Fetched.UNUSABLE) unusable = kind.title
                    got == NativeBaseModels.Fetched.READY
                }
            }
            _downloadProgress.value = if (success) 100 else _downloadProgress.value
            // T-130：AI 降噪只有 523 KB，拿不到也不影响变声，如实说一声，先用内置的轻度降噪。
            if (success) _downloadState.value = "正在下载 AI 降噪…"
            val denoiseReady = !success || denoise.fetch()
            _downloadState.value = when {
                unusable != null -> "$unusable 在这部手机上用不了，没有装上；请到设置里换一种音高算法"
                !success -> "必备资源下载失败，请检查网络后再试"
                denoiseReady -> "必备资源已就绪"
                else -> "必备资源已就绪；AI 降噪没下载成功，先用轻度降噪"
            }
            _importResult.value = _downloadState.value
            refreshBaseModelStatus().join()
            _downloading.value = false
        }
    }

    // ---------------- App 内试听 / SoC ----------------

    private val _halActive = MutableStateFlow(false)
    /** 保留旧字段名以最小化 UI 改动；实际含义为 App 内试听是否运行。 */
    val halActive: StateFlow<Boolean> = _halActive.asStateFlow()

    /** 设备检测结果仅保留给诊断页；App 内试听不依赖 HAL/root。 */
    private val _guard = MutableStateFlow<DeviceGuard.Result?>(null)
    val guard: StateFlow<DeviceGuard.Result?> = _guard.asStateFlow()

    /** 模块安装流程状态文案(操作记录,UI 展示)。 */
    private val _installLog = MutableStateFlow<String?>(null)
    val installLog: StateFlow<String?> = _installLog.asStateFlow()

    /** 是否已提交安装等待重启。 */
    private val _installPendingReboot = MutableStateFlow(false)
    val installPendingReboot: StateFlow<Boolean> = _installPendingReboot.asStateFlow()

    private val _soc = MutableStateFlow<String?>(null)
    val soc: StateFlow<String?> = _soc.asStateFlow()

    fun refreshHalState() {
        // App 内模式：状态只反映本 App 的 AudioRecord -> RVC -> AudioTrack 会话。
        _halActive.value = AppAudioPreview.isRunning()
        _soc.value = RoleManager.effectiveSoc().ifEmpty { null }
    }

    // ==================== 【v0.3.6 后台让出麦克风】 ====================
    // 用户报的致命问题："这个软件直接抢了我的麦克风，导致其他软件发不出语音"。
    // Android 的 AudioRecord 是独占资源；本 App 一直在 startRecording，
    // 切到微信/录音机后对方就抢不到麦克风。
    //
    // 修法：注入通道没开时（即没有目标 App 需要喂声音），
    // 退到后台立刻停引擎释放麦克风，回前台自动恢复。
    // 注入通道开着则必须保持 —— 那是用户明确要的用法，且已由前台服务保活。
    @Volatile private var suspendedByBackground = false

    fun isSuspendedByBackground(): Boolean = suspendedByBackground

    /** Activity.onStop 回调。
     *
     * ============ 【v0.4.11a / P1-D】重写：不再切后台就自杀 ============
     *
     * 历史：v0.4.1 为了让出麦克风，在这里把引擎 + 注入 + 前台服务**全部停掉**
     * （见下方旧注释）。它确实解决了「录音机撞上麦克风占用」，但代价是
     * 这个 App 的核心场景直接作废 —— 变声是为了在微信/游戏里说话，
     * 而那些场景**必然要求 App 在后台继续工作**。
     *
     * 真机证据（2026-11-10 07:54，v0.4.10a）：
     *   AppOps: RECORD_AUDIO: foreground      ← 只允许前台录音
     *   topResumedActivity: com.ss.android.ugc.aweme
     *   dumpsys activity services com.rvc.app → 空（前台服务没在跑）
     *   rvc_py.log: ①read n=960 rms=0.00000 pk=0.00000   ← 系统给静音
     * 于是静音门每块都判"没说话" → 返回 np.zeros → UI 报「5 秒无输出」。
     * 用户听到的是"喂喂喂它听不见"。
     *
     * 正确的取舍：
     *   · 变声正在跑（引擎或注入开着）→ 切后台时**保持前台服务**，
     *     并声明 FOREGROUND_SERVICE_TYPE_MICROPHONE。
     *     Android 因此把本进程视为"正在录音的活跃进程"，
     *     AppOps 从 foreground 升级为前台录音身份，AudioRecord 不再被静音。
     *   · 变声没在跑 → 什么都不做（本来就没占麦克风）。
     *   · 用户主动"停止变声" → setHalActive(false) 那条路径**仍然**会停服务，
     *     "让出麦克风"的诉求在那里满足，不再靠 onStop 兜底。
     *
     * 这样两个需求不再冲突：想用录音机就点停止（服务立刻撤掉），
     * 想在微信里用就保持开启（服务常驻，麦克风权限保住）。
     */
    private var suspendedLocalPreview = false

    fun setSuspendedByBackground(suspend: Boolean) {
        RvcDiagnostics.record("ViewModel.setSuspendedByBackground suspend=$suspend")
        if (suspend == suspendedByBackground) return
        if (!suspend) return
        val injectOn = VirtualMicEngine.isRunning()
        val engineOn = AppAudioPreview.isRunning()
        when (BackgroundMicPolicy.decide(engineOn, injectOn, _injectOpening.value)) {
            BackgroundMicPolicy.Action.NO_OP -> {
                // 没在跑 → 本来就不占麦克风，任何额外动作都是多余
                suspendedByBackground = false
                suspendedLocalPreview = false
                return
            }
            BackgroundMicPolicy.Action.KEEP_ALIVE_FOR_INJECTION -> {
                suspendedByBackground = true
                suspendedLocalPreview = false
                // 注入通道已开或正在开启：保持前台服务常驻，保证微信/游戏等目标应用持续收到变声。
                runCatching { RvcAudioService.start(getApplication()) }
                debugLog("[lifecycle] onStop → 保持引擎+注入+前台服务（后台续跑）" +
                    " engineOn=$engineOn injectOn=$injectOn")
            }
            BackgroundMicPolicy.Action.RELEASE_LOCAL_PREVIEW -> {
                // 仅本机试听（未向其他应用注入）：退后台立刻释放麦克风，避免系统录音机等应用报“麦克风被占用”。
                setHalActive(false)
                suspendedByBackground = true
                suspendedLocalPreview = true
                debugLog("[lifecycle] onStop → 仅试听退后台释放麦克风 engineOn=$engineOn injectOn=false")
            }
        }
    }

    /** Foreground must not reuse a stale native/audio state after background process pressure. */
    fun reconcileAfterForeground() {
        val engineActual = AppAudioPreview.isRunning()
        val injectActual = VirtualMicEngine.isRunning()
        val uiEngine = _halActive.value
        val uiInject = _injectRunning.value
        RvcDiagnostics.record("foreground reconcile uiEngine=$uiEngine actualEngine=$engineActual uiInject=$uiInject actualInject=$injectActual")
        if ((uiEngine && !engineActual) || (uiInject && !injectActual)) {
            _halActive.value = false
            _injectRunning.value = false
            _injectOpening.value = false
            _notice.value = "变声在后台被系统停掉了，请重新开启"
            RvcDiagnostics.record("状态回落 Stopped: stale audio/native handle avoided")
        }
    }

    /** Activity.onStart 回调。 */
    fun resumeFromBackground() {
        if (!suspendedByBackground) return
        val shouldRestoreLocal = suspendedLocalPreview
        suspendedByBackground = false
        suspendedLocalPreview = false
        if (shouldRestoreLocal) {
            if (!AppAudioPreview.isRunning()) {
                setHalActive(true)
            }
            _notice.value = "试听已恢复"
            debugLog("[lifecycle] onStart → 恢复退后台前暂停的本机试听")
            return
        }
        // 注入后台续跑期间引擎未中断，回前台无需重建，也不用说什么；停掉了才要告诉用户。
        if (!AppAudioPreview.isRunning() && !VirtualMicEngine.isRunning()) _notice.value = "变声已停止，需要时再开启"
        debugLog("[lifecycle] onStart → 不重建引擎（后台未中断）")
    }

    @Volatile private var roleDeletionInProgress = false
    /** 后台预热在别的线程上看它，用户一点开始就让路。 */
    @Volatile private var voiceStartJob: kotlinx.coroutines.Job? = null
    private val warmUp = com.rvc.app.nativeengine.EngineWarmUp(getApplication<Application>(), core)

    /**
     * T-130：当前角色、档位或基础模型一变就在后台把一键变声要用的东西备好。停留够久才动手，连着换角色时不白做；
     * 正在变声、正在启动、正在下载或导入、正在删角色、诊断或离线转换占着时都不做。
     */
    private suspend fun keepWarm() {
        combine(_roles, _currentRoleId, _baseModelStatus, _nativeTierSetting) { roles, id, models, tier -> listOf(roles.any { it.modelId == id }, id, models, tier) }
            .distinctUntilChanged()
            .collectLatest {
                kotlinx.coroutines.delay(com.rvc.app.nativeengine.EngineWarmUp.SETTLE_MS)
                withContext(Dispatchers.IO) {
                    val roleDir = RoleManager.currentRoleDir(core.filesDir, core.prefs)?.let(::File)
                    warmUp.run(roleDir?.takeIf { RoleManager.isStreamQdqRole(it) }) { isActive && mayWarmUp() }
                }
            }
    }

    private fun mayWarmUp(): Boolean = !AppAudioPreview.isRunning() && voiceStartJob?.isActive != true &&
        !_downloading.value && !roleDeletionInProgress && !PreviewSession.isDiagActive()
    private var voiceStopJob: kotlinx.coroutines.Job? = null

    /** 听一段 VoiceModels 的样音。正在变声、正要开始变声的时候不放，两边会抢喇叭和麦克风。 */
    internal fun listen(card: ModelScopeCatalog.ModelCard) {
        val live = voiceStartJob?.isActive == true || AppAudioPreview.isRunning()
        SamplePlayer.toggle(getApplication(), card, if (live) "正在变声，停下来以后再试听" else null)
    }

    /** true = 正在开始，false = 正在停，null = 都不是。 */
    internal val turning: Boolean? get() = when {
        voiceStartJob?.isActive == true -> true
        voiceStopJob?.isActive == true -> false
        else -> null
    }

    internal fun streamEarReady(): Boolean = _baseModelStatus.value.earReady

    /** 先启动本机变声，再按当前模式和授权状态自动建立注入。 */
    fun setHalActive(active: Boolean, forceStop: Boolean = false) {
        UiFrameContext.noteAction(if (active) "开始变声" else "停止变声", android.os.SystemClock.uptimeMillis())
        if (active && roleDeletionInProgress) {
            _notice.value = "正在删除音色，请稍后再开启"
            WhaleCommandCoordinator.startFailed()
            return
        }
        // T-235：人要说话，AI 的试变声让开。
        if (active) com.rvc.app.mcp.McpLink.yieldTrial()
        // 复审 #6：离线转换持有会话租约期间（含引擎退出收尾），实时变声不启动。
        if (active && PreviewSession.exclusiveHolder() == PreviewSession.OFFLINE_HOLDER) {
            _notice.value = PreviewSession.exclusiveNote() ?: "正在转换文件，请等它完成，或先取消"
            WhaleCommandCoordinator.startFailed()
            return
        }
          RvcDiagnostics.record("ViewModel.setHalActive active=$active")
        // 不等变声真的跑起来：一点开始，样音就停。
        if (active) SamplePlayer.stop()
        // 【v0.3.6 边界修复】用户主动停止变声时，必须清掉"因后台挂起"的标记。
        // T-101：新的一次启动 / 停止都清掉上一次的启动失败状态。
        _engineStartError.value = null
        _strain.value = null
        if (!active) {
            suspendedByBackground = false
            suspendedLocalPreview = false
            // 【第一波 1b】停机即结束启动期，Hero 状态行不残留启动进度。
            startNoticeGate.end()
            _engineStartStatus.value = null
        }
        val voiceIsRunning = AppAudioPreview.isRunning()
        if (active && voiceStartJob?.isActive == true) return
        val pendingStart = if (!active) voiceStartJob?.takeIf { it.isActive } else null
        val pendingInjection = if (!active) oneTapInjectionJob?.takeIf { it.isActive } else null
        if (!active) {
            voiceStartJob?.cancel()
            voiceStartJob = null
            oneTapInjectionJob?.cancel()
            oneTapInjectionJob = null
            injectWatchdog?.cancel()
            injectWatchdog = null
            injectReqSeq.invalidateAll()
        }
        val injectionBusy = _injectRunning.value || _injectOpening.value || VirtualMicEngine.isRunning()
        if (!forceStop && active == voiceIsRunning && (active || !injectionBusy) &&
            pendingStart == null && pendingInjection == null && voiceStopJob?.isActive != true) {
            _halActive.value = active
            // 本来就是这个状态：状态流不会再发一次，灵动岛上的「正在启动 / 正在停止」要在这里收回来。
            WhaleCommandCoordinator.syncRuntime(active, _injectRunning.value)
            return
        }
        if (!active && voiceStopJob?.isActive == true) return
        val timeline = com.rvc.app.nativeengine.StartTimeline(warmedUp = warmUp.describe())
        val pendingStop = if (active) voiceStopJob?.takeIf { it.isActive } else null
        val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            if (active) {
                pendingStop?.join()
                // 试衣间占着麦克风和一台引擎，先请它让出来；AI 的试变声也等它放干净。
                fitting.vacate()
                withContext(Dispatchers.IO) { com.rvc.app.mcp.McpLink.awaitTrialGone() }
                SamplePlayer.quiet()
            } else {
                pendingStart?.join()
            }
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) return@launch
            if (!active) {
                // 【第 10 轮收口】在停机分支入口捕获世代；所有破坏性 teardown 与快照写入都由
                // lifecycleLock 串行化：若新启动先推进世代，整体不执行；若本停机先获锁，新启动只能等清理做完。
                val stopGen = StatusSnapshot.currentGeneration()
                val injectWasOn = _injectRunning.value || _injectOpening.value || VirtualMicEngine.isRunning()
                val noticeMsg = if (injectWasOn) {
                    "变声已停止，其他 App 用回原来的麦克风"
                } else {
                    "变声已停止"
                }
                // T-231：声音先停，再等正在打开的通道收住，最后才关通道，先后见 [VoiceStop]。
                val teardownRan = VoiceStop.run(
                    generation = stopGen,
                    io = Dispatchers.IO,
                    sound = {
                        stopArbiter()
                        AppAudioPreview.stop()
                    },
                    silent = { _halActive.value = false },
                    settle = { pendingInjection?.join() },
                    rest = listOf<() -> Unit>(
                        { VirtualMicEngine.release(getApplication()) },
                        { RvcAudioService.stop(getApplication()) },
                        {
                            StatusSnapshot.writeStoppedIf(
                                core.filesDir,
                                noticeMsg,
                                expectedGeneration = stopGen,
                            ) { !AppAudioPreview.isRunning() }
                        },
                    ),
                )
                // 过期停机整体跳过时，绝不让旧协程清新会话 UI 状态。
                if (teardownRan) {
                    _halActive.value = false
                    _channel.update { it.closed() }
                    _injectRunning.value = false
                    _injectOpening.value = false
                    _notice.value = noticeMsg
                }
                return@launch
            }
            val roleId = _currentRoleId.value
            val roleInfo = _roles.value.firstOrNull { it.modelId == roleId }
            if (roleId == null || roleInfo == null) {
                _halActive.value = false
                _notice.value = PICK_VOICE
                return@launch
            }
            if (!RoleManager.isStreamQdqRole(roleInfo.dir)) {
                _halActive.value = false
                _notice.value = OLD_VOICE
                return@launch
            }
            val roleDir = RoleManager.currentRoleDir(core.filesDir, core.prefs)
            if (roleDir == null) {
                _halActive.value = false
                _notice.value = "这个音色的文件不见了，请重新导入"
                return@launch
            }
            val tier = com.rvc.app.nativeengine.NativeEngineConfig.Tier.fromPref(core.prefs.getString("tier", "standard"))
            val roleCheck = withContext(Dispatchers.IO) {
                runCatching {
                    val opened = timeline.step("角色校验") { com.rvc.app.nativeengine.StreamQdqRole.open(File(roleDir)) }
                    // T-133：导入时只按当时的档位转了一张图；缺当前档位要用的那张，就从已有的补出来，只需一次。
                    if (com.rvc.app.pthimport.TierGraph.has(opened, tier)) opened
                    else try {
                        _engineStartStatus.value = com.rvc.app.pthimport.TierGraph.PROGRESS
                        timeline.step("档位模型") { com.rvc.app.pthimport.TierGraph.ensure(getApplication(), opened, tier) }
                    } finally {
                        // 补到一半就停下时也要收回这句进度。
                        _engineStartStatus.value = null
                    }
                }
            }
            val refused = roleCheck.exceptionOrNull() as? com.rvc.app.pthimport.TierGraph.Refused
            if (refused != null) {
                reportStartFailure(refused.message)
                return@launch
            }
            if (roleCheck.isFailure) {
                _halActive.value = false
                _notice.value = "变声没能开启：${roleCheck.exceptionOrNull()?.let { PlainWords.why(it) } ?: PlainWords.UNKNOWN}"
                return@launch
            }
            // T-101：档位与生成器不匹配（如只有标准档却选了省电档）在启动前就能判定：直接拦下并显式报错，
            // 不再进引擎后只在日志里抛 NativeEngineException、界面静默回到待命。
            val tierReason = roleCheck.getOrNull()?.let { role ->
                runCatching { EngineStartFailure.tierPreflight(role.generatorFrames(role.generatorFor(tier)), tier) }.getOrNull()
            }
            if (tierReason != null) {
                reportStartFailure(tierReason)
                return@launch
            }
            // Issue #195：必备基础模型没装就别进引擎启动，直接给出可操作的指引（不闪退、不留半启动状态）。
            val missingBase = withContext(Dispatchers.IO) { MissingModels.missing(readBaseModelStatus()) }
            if (missingBase.isNotEmpty()) {
                _halActive.value = false
                debugLog(com.rvc.app.nativeengine.NativeModelStore.missingBaseModelMessage(missingBase.joinToString("、") { "${it.title} 模型" }))
                refreshBaseModelStatus().join()
                _importResult.value = null
                _missingModelPrompt.value = true
                return@launch
            }
            val p = params()
            withContext(Dispatchers.IO) { StatusSnapshot.advanceGeneration() }
            if (!RvcAudioService.start(getApplication())) {
                _halActive.value = false
                _notice.value = "无法在后台使用麦克风，变声没有开启"
                return@launch
            }
            // 【第一波 1b】启动期分流：进度只写首页 Hero 的状态行，不再连弹约 6 条全局提示；
            // 警告 / 失败与启动期结束后的运行期事件照常弹（EngineStartNoticeGate）。
            startNoticeGate.begin(android.os.SystemClock.elapsedRealtime())
            _engineStartStatus.value = EngineStartNoticeGate.STARTING_TEXT
            _channel.value = VirtualMicEngine.liveRoute().let { if (it == null) ChannelTrack() else ChannelTrack().opened(it) }
            _micTrouble.value = null
            AppAudioPreview.start(
                context = getApplication(),
                core = core,
                params = p,
                roleDir = roleDir,
                timeline = timeline,
                strain = strainListener,
                onStatus = { msg ->
                    debugLog(msg)
                    _engineDetail.value = msg
                    MicTrouble.of(msg)?.let { _micTrouble.value = it }
                    val now = android.os.SystemClock.elapsedRealtime()
                    // T-101：引擎启动异常（「试听失败：…」）走统一失败出口，Hero 常驻「启动失败」与原因。
                    val startFailure = EngineStartFailure.reasonOf(msg)
                    if (startFailure != null) {
                        reportStartFailure(startFailure, starting = startNoticeGate.isStarting(now))
                        return@start
                    }
                    // 引擎说的是给开发者看的话：翻成人话再上屏，对用户没用的那几句只留在日志里。
                    val plain = PlainWords.status(msg)
                    when (startNoticeGate.route(msg, now)) {
                        EngineStartNoticeGate.Route.INLINE -> if (plain != null) _engineStartStatus.value = plain
                        EngineStartNoticeGate.Route.TOAST -> if (plain != null) _notice.value = plain
                    }
                    if (!startNoticeGate.isStarting(now)) _engineStartStatus.value = null
                    _halActive.value = AppAudioPreview.isRunning()
                    refreshNativePerf()
                },
            )
            // T-133：取参数到这里的几毫秒里又动过滑杆的话也补上（引擎还没就绪，会先记住、就绪后送达）。
            onVoiceParamsChanged()
            kotlinx.coroutines.delay(200)
            val alive = AppAudioPreview.isRunning()
            _halActive.value = alive
            refreshNativePerf()
            // 启动成功不再弹「已启动」：按钮变为「停止变声」+ LIVE、Hero 状态行已经说明；只有失败才弹。
            if (!alive) {
                // T-101：已有明确原因就沿用，不被之后的「已停止」类状态覆盖。
                val reason = _engineStartError.value?.let(EngineStartFailure::reasonFromNotice) ?: _engineDetail.value
                reportStartFailure(reason)
            }
            if (alive) {
                startArbiter()
                oneTapInjectionJob?.cancel()
                oneTapInjectionJob = viewModelScope.launch {
                    try {
                        startOneTapInjectionIfNeeded()
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (t: Throwable) {
                        // 自动注入是可选路径：任何探测/后端异常都不能中断已启动的本机变声，但要让人知道对方听不到。
                        debugLog("[一键变声] 自动注入异常，本机试听继续：${t.message ?: t.javaClass.simpleName}")
                        if (VirtualMicEngine.liveRoute() == null) _channel.update { it.failed(PlainWords.why(t)) }
                    }
                    _channel.update { it.settle() }
                }
            }
        }
        if (active) {
            voiceStartJob = job
        } else {
            voiceStopJob = job
        }
        job.invokeOnCompletion { cause ->
            if (active) {
                if (voiceStartJob === job) voiceStartJob = null
                // 没选角色、缺基础模型这类提前返回只在应用里提示：从灵动岛点的启动也要有个交代，不能一直「正在启动」。
                if (cause == null && _engineStartError.value == null && !AppAudioPreview.isRunning()) WhaleCommandCoordinator.startFailed()
            } else {
                if (voiceStopJob === job) voiceStopJob = null
                // 启动到一半就停下时运行状态从没变过，状态流同样不会再发；已经又点了启动就不插手。
                if (voiceStartJob?.isActive != true && !AppAudioPreview.isRunning()) WhaleCommandCoordinator.syncRuntime(engineRunning = false, injectRunning = false)
            }
        }
        job.start()
    }

    private var oneTapInjectionJob: kotlinx.coroutines.Job? = null

    /** 本机音频启动后才尝试注入；注入失败仍保留本机耳返，原因记进 [_channel]，首页、灵动岛和通知栏都会说。 */
    private suspend fun startOneTapInjectionIfNeeded() {
        val app = getApplication<Application>()
        val mode = _injectMode.value
        if (mode == InjectMode.NORMAL || !AppAudioPreview.isRunning() || _injectOpening.value || _injectRunning.value) return

        val shizukuReady = mode == InjectMode.SHIZUKU &&
            WhaleShizukuLauncher.shizukuPermitted(app) && WhaleShizukuLauncher.gateBlockedReason(app) == null
        val rootAvailable = if (mode == InjectMode.ROOT || (mode == InjectMode.SHIZUKU && !shizukuReady)) {
            withContext(Dispatchers.IO) { DeviceGuard.rootType() !in setOf("none", "检测失败", "检测中") }
        } else false
        if (!AppAudioPreview.isRunning() || !kotlinx.coroutines.currentCoroutineContext().isActive ||
            _injectMode.value != mode || _injectOpening.value || _injectRunning.value) return

        when (OneTapVoiceInjectionPolicy.decide(mode, shizukuReady, rootAvailable)) {
            OneTapVoiceInjectionPolicy.Action.NONE -> Unit
            OneTapVoiceInjectionPolicy.Action.LOCAL_ONLY -> {
                val why = channelBackendGone(mode)
                val worked = core.prefs.getBoolean(CHANNEL_WORKED, false)
                _channel.update { it.notReady(why, worked) }
                debugLog("[一键变声] 没有可用的通道，只有本机试听：$why")
            }
            OneTapVoiceInjectionPolicy.Action.START_SHIZUKU,
            OneTapVoiceInjectionPolicy.Action.START_ROOT -> {
                val error = setInjectRunning(true)
                if (error != null) debugLog("[一键变声] 注入未启动，继续本机试听：$error")
            }
            OneTapVoiceInjectionPolicy.Action.SWITCH_TO_ROOT -> {
                _notice.value = "Shizuku 未就绪，正在改用 Root，试听不会中断"
                if (switchToRootForOneTap(app) && AppAudioPreview.isRunning()) {
                    val error = setInjectRunning(true)
                    if (error != null) debugLog("[一键变声] Root 注入未启动，继续本机试听：$error")
                } else if (AppAudioPreview.isRunning()) {
                    _channel.update { it.failed("Shizuku 没在运行，改用 Root 也没成") }
                }
            }
        }
    }

    /** Shizuku / Root 用不了时怎么说。 */
    private fun channelBackendGone(mode: InjectMode): String = when {
        mode == InjectMode.ROOT -> "没拿到 Root 权限，请在 KernelSU / Magisk 里允许鲸变"
        else -> WhaleShizukuLauncher.gateBlockedReason(getApplication())?.let(PlainWords::reason)
            ?: if (WhaleShizukuLauncher.shizukuRunning()) "Shizuku 里还没允许鲸变使用" else "Shizuku 没在运行，手机重启后要再启动一次"
    }

    private suspend fun switchToRootForOneTap(app: Application): Boolean {
        if (_injectMode.value != InjectMode.SHIZUKU || _injectOpening.value || _injectRunning.value ||
            VirtualMicEngine.isRunning() || !AppAudioPreview.isRunning()) return false
        injectWatchdog?.cancel()
        injectWatchdog = null
        injectReqSeq.invalidateAll()
        _injectOpening.value = true
        return try {
            withContext(Dispatchers.IO) {
                VirtualMicEngine.release(app)
                WhaleShizukuLauncher.resetBackend(app)
            }
            if (!AppAudioPreview.isRunning() || _injectMode.value != InjectMode.SHIZUKU) return false
            VirtualMicEngine.currentMode = InjectMode.ROOT
            _injectMode.value = InjectMode.ROOT
            core.prefs.edit().putString("vm_inject_mode", InjectMode.ROOT.name).apply()
            _injectRunning.value = false
            true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            _notice.value = "改用 Root 失败，试听不受影响：${PlainWords.why(t)}"
            false
        } finally {
            _injectOpening.value = false
        }
    }

    /** 手动选择本机 SoC(设置页弹窗)。null = 恢复自动检测。 */
    fun setSocOverride(soc: String?) {
        if (soc == null) {
            core.prefs.edit().remove("soc_override").apply()
        } else {
            core.prefs.edit().putString("soc_override", soc).apply()
        }
        RoleManager.setManualSoc(soc)
        _soc.value = RoleManager.effectiveSoc().ifEmpty { null }
    }

    // App 内模式不包含 HAL/Magisk 安装、root 或重启功能。

    // ============================================================
    // Debug-only public FLEURS benchmark: lifecycle -> single -> three.
    // It is intentionally separate from audio settings and production UI.
    // ============================================================
    private val _benchmarkStatus = MutableStateFlow("未运行（先执行最小生命周期验证）")
    val benchmarkStatus: StateFlow<String> = _benchmarkStatus.asStateFlow()
    private val _benchmarkBusy = MutableStateFlow(false)
    val benchmarkBusy: StateFlow<Boolean> = _benchmarkBusy.asStateFlow()

    init {
        recoverInterruptedBenchmarkIfAny()
    }

    private fun recoverInterruptedBenchmarkIfAny() {
        val active = File(core.filesDir, "benchmark_inapp_active.json")
        if (!active.isFile) return
        runCatching {
            val prior = BenchmarkActiveFile.read(active) ?: return@runCatching
            val taskDir = File(prior.getString("result_dir"))
            val record = JSONObject(prior.toString()).apply {
                put("state", "INTERRUPTED")
                put("wall_ms", System.currentTimeMillis())
                put("thread", Thread.currentThread().name)
                put("error", "App process restarted before FINISHED/FAILED")
            }
            taskDir.mkdirs()
            File(taskDir, "task_state.jsonl").appendText(record.toString() + "\n")
            File(core.filesDir, "benchmark_inapp_latest.json").writeText(record.toString() + "\n")
            active.delete()
            _benchmarkStatus.value = "INTERRUPTED\n任务=${prior.optString("task_id")}\nApp 在完成前被终止"
        }
    }

    /** Round15-cont5: gate policy for the Debug benchmark. Debug-only; the
     *  production engine is not touched. "adaptive" drives an existing Debug
     *  option; "adaptive_x5" / "g6" are recorded as UNSUPPORTED_IN_APP
     *  because they have no engine switch (never simulated). */
    private val _benchmarkGatePolicy = MutableStateFlow("current")
    val benchmarkGatePolicy: StateFlow<String> = _benchmarkGatePolicy.asStateFlow()

    fun setBenchmarkGatePolicy(policy: String) {
        if (!BuildConfig.DEBUG) return
        if (_benchmarkBusy.value) { _benchmarkStatus.value = "基准运行中，不能切换门策略"; return }
        if (policy !in listOf("current", "adaptive", "adaptive_g6", "g6", "adaptive_x5")) return
        _benchmarkGatePolicy.value = policy
    }

    fun runBenchmarkMinimal() = runBenchmarkTask("minimal", emptyList())
    fun runBenchmarkSingle() = runBenchmarkTask("single", listOf("fleurs_cmn_hans_cn_10112798408996336578"))
    fun runBenchmarkThree() = runBenchmarkTask("three", listOf(
        "fleurs_cmn_hans_cn_10112798408996336578",
        "fleurs_en_us_10235738076911595987",
        "fleurs_ja_jp_10112379500600537933",
    ))
    fun runBenchmarkDevelopment() = runBenchmarkTask("development", emptyList())

    private fun runBenchmarkTask(kind: String, ids: List<String>) {
        val gatePolicy = _benchmarkGatePolicy.value
        if (_benchmarkBusy.value) return
        if (AppAudioPreview.isRunning()) {
            _benchmarkStatus.value = "请先停止变声：基准与实时预览共用 onnx_role 全局状态"
            return
        }
        _benchmarkBusy.value = true
        viewModelScope.launch {
            val taskId = UUID.randomUUID().toString()
            val taskDir = File("/sdcard/RVC_UI_Audit/public_benchmark_v1/baseline_run/inapp_debug", taskId)
            val startedWall = System.currentTimeMillis()
            fun state(name: String, error: String? = null, detail: String? = null) {
                val record = JSONObject().apply {
                    put("task_id", taskId); put("kind", kind); put("state", name)
                    put("gate_policy", gatePolicy)
                    put("wall_ms", System.currentTimeMillis()); put("thread", Thread.currentThread().name)
                    put("result_dir", taskDir.absolutePath); put("error", error ?: JSONObject.NULL)
                    put("detail", detail ?: JSONObject.NULL)
                }
                runCatching {
                    taskDir.mkdirs()
                    File(taskDir, "task_state.jsonl").appendText(record.toString() + "\n")
                    File(core.filesDir, "benchmark_inapp_latest.json").writeText(record.toString() + "\n")
                    if (name == "START" || name == "RUNNING") {
                        File(core.filesDir, "benchmark_inapp_active.json").writeText(record.toString() + "\n")
                    } else if (name == "FINISHED" || name == "FAILED") {
                        File(core.filesDir, "benchmark_inapp_active.json").delete()
                    }
                }
                _benchmarkStatus.value = "$name\n任务=$taskId\n结果=$taskDir" +
                    (detail?.let { "\n$it" } ?: "") + (error?.let { "\n$error" } ?: "")
                debugLog("基准[$kind] $name task=$taskId")
            }
            try {
                state("START")
                state("RUNNING")
                val raw = if (kind == "minimal") {
                    JSONObject().put("ok", true).put("mode", "lifecycle_only").toString()
                } else {
                    """{"ok":false,"error":"UNSUPPORTED: benchmark requires the retired Python/Chaquopy runtime"}"""
                }
                val parsed = JSONObject(raw)
                if (!parsed.optBoolean("ok", true) && kind != "minimal") {
                    error(parsed.optString("error", "benchmark runner returned failure"))
                }
                val statuses = parsed.optJSONArray("statuses")
                val allOk = kind == "minimal" || (statuses != null &&
                    (0 until statuses.length()).all { statuses.optString(it) == "OK" })
                if (!allOk) error("样本未全部通过: ${statuses ?: "missing statuses"}")
                state("FINISHED", detail = "耗时=${System.currentTimeMillis() - startedWall}ms\n$raw")
            } catch (t: Throwable) {
                state("FAILED", error = t.stackTraceToString())
            } finally {
                _benchmarkBusy.value = false
            }
        }
    }

    // ---------------- 调试页(P2.5) ----------------

    private val _logLines = MutableStateFlow<List<String>>(emptyList())
    val logLines: StateFlow<List<String>> = _logLines.asStateFlow()

    /** 调试日志:追加一行(带时间戳),cap 200 行。线程安全(StateFlow.update)。 */
    /**
     * 调试日志：内存 + 文件双写。
     *
     * 文件版是给诊断用的 —— App 内部状态（引擎是否活着、每块耗时、
     * 注入计数）只存在于进程内存，logcat 里看不到。
     * 写到 filesDir/rvc_debug.log，外部用 root 直接读，
     * 不用再靠用户截图。
     */
    fun debugLog(msg: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        _logLines.update { (it + "[$ts] $msg").takeLast(200) }
        try {
            val f = java.io.File(getApplication<Application>().filesDir, "rvc_debug.log")
            if (f.length() > 256 * 1024) f.delete()   // 超 256KB 清空重来
            f.appendText("[$ts] $msg\n")
        } catch (_: Throwable) {
        }
    }

    /** 清空调试日志。 */
    fun clearLog() {
        _logLines.value = emptyList()
    }

    // 调试参数(会话级,与旧 UI 默认一致;不持久化)
    private val _debugProfile = MutableStateFlow(false)
    val debugProfile: StateFlow<Boolean> = _debugProfile.asStateFlow()

    // 【v224 / A1】HTP 共享件部署状态（调试页显示）
    private val _htpStatus = MutableStateFlow("未检查（点「检查」看 5 个 ctx 是否就位）")
    val htpStatus: StateFlow<String> = _htpStatus.asStateFlow()

    /** 只读：5 个共享件是否齐全且大小正确（秒级）。 */
    fun htpQuickCheck() {
        viewModelScope.launch {
            val (ok, msg) = withContext(Dispatchers.IO) {
                HtpDeploy.quickCheck(getApplication())
            }
            _htpStatus.value = (if (ok) "✅ " else "⚠ ") + msg +
                "\n目标目录: " + HtpDeploy.targetDir(getApplication()).absolutePath
            debugLog("HTP 检查: ${if (ok) "齐全" else msg}")
        }
    }

    /** 部署：从 /sdcard/models/胡桃 增量复制到 filesDir/models/，逐文件 sha256。 */
    fun htpDeploy() {
        viewModelScope.launch {
            _htpStatus.value = "部署中…（617 MiB，首次约 15~30 s）"
            val r = withContext(Dispatchers.IO) {
                HtpDeploy.deploy(getApplication(), verifySha = true) { i, n, name ->
                    if (name.isNotEmpty()) {
                        _htpStatus.value = "部署中 $i/$n：$name"
                    }
                }
            }
            _htpStatus.value = (if (r.ok) "✅ 部署完成\n" else "⚠ 部署未全部成功\n") + r.message
            debugLog("HTP 部署: ok=${r.ok} 复制 ${r.copied.size} 跳过 ${r.skipped.size} 失败 ${r.bad.size}")
        }
    }

    /** 全量 sha256 校验（慢，8~15 s）。 */
    fun htpVerify() {
        viewModelScope.launch {
            _htpStatus.value = "校验中（sha256，约 8~15 s）…"
            val (ok, msg) = withContext(Dispatchers.IO) {
                HtpDeploy.fullVerify(getApplication())
            }
            _htpStatus.value = (if (ok) "✅ " else "⚠ ") + msg
            debugLog("HTP 校验: ${if (ok) "全部匹配" else msg}")
        }
    }

    // ============================================================
    // 【v224.2 / 一键自检】一个按钮跑完全部，产出一个可直接发送的 zip
    // ============================================================

    private val _onePassStatus = MutableStateFlow("未运行")
    val onePassStatus: StateFlow<String> = _onePassStatus.asStateFlow()

    private val _onePassBusy = MutableStateFlow(false)
    val onePassBusy: StateFlow<Boolean> = _onePassBusy.asStateFlow()

    // ---------- 【v232】采集源 A/B 探测 ----------
    private val _probeStatus = MutableStateFlow("未运行")
    val probeStatus: StateFlow<String> = _probeStatus.asStateFlow()

    private val _probeBusy = MutableStateFlow(false)
    val probeBusy: StateFlow<Boolean> = _probeBusy.asStateFlow()

    /**
     * 【v233】采集源 × 编码格式 矩阵探测：分离 source 与 encoding 两个变量。
     *
     * 背景：v232 用 PCM16 测 6 个 source 全部正常（VOICE_RECOGNITION 甚至全静音），
     * 但引擎用 PCM_FLOAT 采集同一 source 得到的是响亮稳态噪声。
     * 所以要验证的不是 source，而是 encoding。
     */
    fun runCaptureFormatProbe() {
        if (_probeBusy.value) return
        if (AppAudioPreview.isRunning()) {
            _probeStatus.value = "请先停止变声：AudioRecord 独占，两个同时开会互相静音"
            return
        }
        _probeBusy.value = true
        viewModelScope.launch {
            try {
                val outDir = File("/sdcard/RVC_UI_Audit").apply { mkdirs() }
                _probeStatus.value = "录制中… 3 个 source × 2 种编码 × 3 s，请持续说话"
                val rs = withContext(Dispatchers.IO) {
                    CaptureFormatProbe.runAll(File(outDir, "format_probe"), 3.0)
                }
                val txt = CaptureFormatProbe.format(rs)
                withContext(Dispatchers.IO) {
                    runCatching { File(outDir, "audio_format_probe.txt").writeText(txt) }
                }
                _probeStatus.value = txt
                debugLog("编码矩阵探测完成")
            } catch (t: Throwable) {
                _probeStatus.value = "探测失败: $t"
                debugLog("编码矩阵探测失败: $t")
            } finally {
                _probeBusy.value = false
            }
        }
    }

    /**
     * 依次用 6 种 AudioSource 各录 3 秒，当场算出"有没有基音/音节包络"，
     * 直接判定哪个源能拿到真实人声。结果写 /sdcard/RVC_UI_Audit/audio_source_probe.txt。
     *
     * 必须在引擎停止时跑（AudioRecord 独占，两个同时开会互相静音）。
     */
    fun runCaptureSourceProbe() {
        if (_probeBusy.value) return
        if (AppAudioPreview.isRunning()) {
            _probeStatus.value = "请先停止变声：AudioRecord 独占，两个同时开会互相静音"
            return
        }
        _probeBusy.value = true
        viewModelScope.launch {
            try {
                val app = getApplication<Application>()
                val outDir = File("/sdcard/RVC_UI_Audit").apply { mkdirs() }
                _probeStatus.value = "录制中… 6 个 source × 3 s，请持续说话（从 1 数到 20 循环）"
                val rs = withContext(Dispatchers.IO) {
                    CaptureSourceProbe.runAll(File(outDir, "source_probe"), 3.0)
                }
                val txt = CaptureSourceProbe.format(rs)
                withContext(Dispatchers.IO) {
                    runCatching {
                        File(outDir, "audio_source_probe.txt").writeText(txt)
                    }
                }
                // 自动采纳第一个可用源，省得用户再手动切
                val win = rs.firstOrNull { it.ok }
                if (win != null) {
                    core.setCaptureAudioSource(win.source)
                }
                _probeStatus.value = txt
                debugLog("采集源探测完成: 可用=${win?.name ?: "无"}")
            } catch (t: Throwable) {
                _probeStatus.value = "探测失败: $t"
                debugLog("采集源探测失败: $t")
            } finally {
                _probeBusy.value = false
            }
        }
    }

    /**
     * 一键自检：把此前需要用户分别点 6 个按钮的事，串成一条流水线。
     *
     * 为什么要有它：用户要"懒"，而此前一轮要收集的数据分散在
     * 「检查 / 部署 / 离线跑 N 块 / 音频路径 / 设备检测 / 导出诊断」六个入口，
     * 任何一个没点就少一块证据，我还得再来一轮问。这里一次跑完并打包。
     *
     * ## 步骤（顺序有依赖，不能乱）
     *   1. 共享件检查 → 缺就自动部署（离线跑必须有 ctx）
     *   2. 离线跑 60 块（不占麦克风、不碰注入、不需要前台）
     *   3. 设备/SoC/权限快照
     *   4. 引擎实时状态（若引擎正在跑，顺手取 engineInfo）
     *   5. 音频路径探针（若引擎正在跑才有缓冲帧数）
     *   6. 诊断三件套（exit_info / last_crash / lifecycle_timeline）
     *   7. 内存/进程/已装模型/调试日志
     *   8. 打包 zip → /sdcard/RVC_UI_Audit/rvc_onepass_<ts>.zip，并拉起分享
     *
     * ## 纪律
     *   · 全程只读 + 只写诊断文件，**不改任何推理数值**；
     *   · 不启动 AudioRecord/AudioTrack（第 5 步只读已有句柄）；
     *   · 不把 App 拉到前台（本来就是用户点的按钮，不存在跳转问题）；
     *   · 每一步失败都记录并继续下一步 —— 不因一项失败就整轮空手。
     */
    fun runOnePass() {
        if (_onePassBusy.value) return
        viewModelScope.launch {
            _onePassBusy.value = true
            val steps = ArrayList<Pair<String, String>>()   // (名字, 内容)
            val t0 = System.currentTimeMillis()
            fun progress(s: String) { _onePassStatus.value = s }

            try {
                // ---- 1. 共享件 ----
                progress("① / 7 检查共享件…")
                val app = getApplication<Application>()
                var (sharedOk, sharedMsg) = withContext(Dispatchers.IO) {
                    HtpDeploy.quickCheck(app)
                }
                if (!sharedOk) {
                    progress("① / 7 缺件，自动部署（617 MiB，首次约 15~30 s）…")
                    val r = withContext(Dispatchers.IO) {
                        HtpDeploy.deploy(app, verifySha = false) { i, n, name ->
                            if (name.isNotEmpty()) {
                                _onePassStatus.value = "① / 7 部署 $i/$n：$name"
                            }
                        }
                    }
                    sharedMsg = r.message
                    sharedOk = r.ok
                }
                steps += "01_shared_files.txt" to buildString {
                    append("ok=").append(sharedOk).append('\n')
                    append("target=").append(HtpDeploy.targetDir(app).absolutePath).append('\n')
                    append(sharedMsg)
                    append("\n\n=== sha256 规格 ===\n")
                    HtpDeploy.SPECS.forEach {
                        append("%-32s %12d  %s  sdk=%s\n".format(it.name, it.bytes, it.sha256, it.sdk))
                    }
                }
                _htpStatus.value = (if (sharedOk) "✅ " else "⚠ ") + sharedMsg.lines().firstOrNull()

                // ---- 2. 离线跑 60 块（核心：确认 App 内真走 HTP + 分级耗时）----
                // 与正式推理共用同一份 Python 全局状态 → 引擎在跑时必须跳过，
                // 否则 reset() 会拆掉正在用的 _ROLE（对方听到静音）。
                val offlineJson = if (AppAudioPreview.isRunning()) {
                    progress("② / 7 跳过离线跑：变声正在运行（先停止再跑才能测准）")
                    """{"ok":false,"error":"engine running - skipped (stop voice change first)"}"""
                } else {
                    progress("② / 7 离线跑 60 块（不用说话，约 20~90 s）…")
                    runCatching {
                        offlineRunInternal(60) { s -> _onePassStatus.value = "② / 7 $s" }
                    }.getOrElse {
                        """{"ok":false,"error":"${it.toString().replace("\"", "'")}"}"""
                    }
                }
                steps += "02_offline_run.json" to offlineJson
                steps += "02_offline_summary.txt" to summarizeOffline(offlineJson)

                // ---- 3. 设备 / SoC / 权限 ----
                progress("③ / 7 设备与权限快照…")
                steps += "03_device.txt" to withContext(Dispatchers.IO) { deviceSnapshot() }

                // ---- 4. 引擎实时状态 ----
                progress("④ / 7 引擎状态…")
                steps += "04_engine.txt" to withContext(Dispatchers.IO) { engineSnapshot() }

                // ---- 【v232】采集源 A/B 探测 ----
                // 【为什么放进自检】前几轮我一直在分析"导出的 wav 里是什么"，
                // 却从没验证过"这个 App 的采集源本身能不能拿到人声"。
                // 真机已确认：同一分钟里系统录音机(src=MIC)拿到真实人声，
                // 本 App(src=VOICE_RECOGNITION)拿到稳态噪声。这里一次性把
                // 6 个 source 全测一遍，把结论钉死在证据里，不再靠推。
                if (AppAudioPreview.isRunning()) {
                    steps += "04b_source_probe.txt" to
                        "跳过：变声正在运行（AudioRecord 独占，探测会互相静音）\n"
                } else {
                    progress("④b / 7 采集源 A/B 探测（6 个 source × 3 s，请说话）…")
                    steps += "04b_source_probe.txt" to runCatching {
                        val rs = withContext(Dispatchers.IO) {
                            CaptureSourceProbe.runAll(
                                File("/sdcard/RVC_UI_Audit/source_probe"), 3.0,
                            )
                        }
                        CaptureSourceProbe.format(rs)
                    }.getOrElse { "探测失败: $it\n" }
                }

                // ---- 5. 音频路径 ----
                progress("⑤ / 7 音频路径…")
                steps += "05_audio_path.txt" to withContext(Dispatchers.IO) {
                    runCatching {
                        val h = AppAudioPreview.probeAudioPath()
                        buildString {
                            append("running=").append(AppAudioPreview.isRunning()).append('\n')
                            append("in  rate=").append(h.inRate)
                                .append(" bufFrames=").append(h.inBufFrames)
                                .append(" (%.1f ms)".format(h.inBufFrames * 1000.0 / h.inRate))
                                .append(" src=").append(h.inSource)
                                .append(" enc=").append(h.inEncoding).append('\n')
                            append("out rate=").append(h.outRate)
                                .append(" bufFrames=").append(h.outBufFrames)
                                .append(" (%.1f ms)".format(h.outBufFrames * 1000.0 / h.outRate))
                                .append(" underrun=").append(h.underrunCount).append('\n')
                            append("out ts: ").append(h.outTsText).append('\n')
                            append("in  ts: ").append(h.inTsText).append('\n')
                            append("\n注意：引擎未运行时 bufFrames=0 是正常的，不是失败。\n")
                        }
                    }.getOrElse { "probe failed: $it" }
                }

                // ---- 6. 诊断三件套 ----
                progress("⑥ / 7 诊断文件…")
                steps += "06_diagnostics.txt" to withContext(Dispatchers.IO) {
                    runCatching {
                        RvcDiagnostics.flushTimeline("onepass")
                        buildString {
                            listOf("exit_info.txt", "last_crash.txt", "lifecycle_timeline.txt")
                                .forEach { name ->
                                    append("\n===== ").append(name).append(" =====\n")
                                    val f = File(core.filesDir, name)
                                    append(if (f.isFile) f.readText().take(200_000) else "(不存在)")
                                    append('\n')
                                }
                        }
                    }.getOrElse { "diagnostics failed: $it" }
                }

                // ---- 7. 环境快照 ----
                progress("⑦ / 7 环境快照…")
                steps += "07_env.txt" to withContext(Dispatchers.IO) { envSnapshot() }
                // 【v227】把音质取证的原始文件也打进 zip（不是摘要，是逐块原始行），
                // 这样我能在本地直接做分布/相关性分析，不被摘要的二阶统计限制。
                steps += "08_audio_quality.txt" to withContext(Dispatchers.IO) {
                    audioQualitySummary()
                }
                steps += "08_block_diag.jsonl" to withContext(Dispatchers.IO) {
                    runCatching {
                        val f = listOf(
                            File("/sdcard/RVC_UI_Audit/block_diag.jsonl"),
                            File(core.filesDir, "block_diag.jsonl"),
                        ).firstOrNull { it.isFile }
                        if (f == null) "(不存在 —— 本版之前没跑过变声，或未开 Debug)\n"
                        else f.readText().takeLast(1_500_000)
                    }.getOrElse { "读取失败: $it" }
                }
                // 【v229.1 修】模型实际收到的输入波形。
                //
                // 【这是什么 bug】v229 把写出路径改成了每会话独立的
                // `in_raw_<epoch_ms>.wav`，但这里仍然只找旧的固定名
                // `rvc_in_dump.wav` —— 结果三份 zip（A/B/C）里的
                // 09_in_wave.wav MD5 完全相同（be7bedce...），
                // 装的是同一个旧文件，等于完全没导出本次录音。
                // 现在按修改时间取最新的 in_raw_*.wav。
                steps += "09_in_wave.txt" to withContext(Dispatchers.IO) {
                    runCatching {
                        val f = latestRawCapture()
                        if (f == null) "没有任何原始采集文件（in_raw_*.wav）\n"
                        else buildString {
                            append("file=").append(f.absolutePath).append('\n')
                            append("mtime=").append(java.util.Date(f.lastModified())).append('\n')
                            append("bytes=").append(f.length()).append('\n')
                            append("时长≈").append("%.2f".format(
                                (f.length() - 44) / 2.0 / 16000.0)).append(" s @16k mono PCM16\n")
                            append("（原始 wav 已单独放进 zip：09_in_wave.wav）\n")
                        }
                    }.getOrElse { "读取失败: $it" }
                }

                // ---- 打包 ----
                progress("打包 zip…")
                val ts = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                    .format(java.util.Date())
                val name = "rvc_onepass_$ts.zip"
                val sdcardZip = File("/sdcard/RVC_UI_Audit").apply { mkdirs() }
                    .let { File(it, name) }
                val cacheZip = File(app.cacheDir, "diagnostics").apply { mkdirs() }
                    .let { File(it, name) }
                // 先写一个总结，方便一眼看
                val head = buildString {
                    append("RVC 一键自检报告\n")
                    append("生成时间: ").append(java.util.Date().toString()).append('\n')
                    append("耗时: ").append((System.currentTimeMillis() - t0) / 1000).append(" s\n")
                    append("APK: ").append(app.packageName).append(' ')
                        .append(runCatching {
                            app.packageManager.getPackageInfo(app.packageName, 0).versionName
                        }.getOrNull() ?: "?").append('\n')
                    append("versionCode/hash: ").append(BuildConfig.GIT_BUILD_METADATA).append('\n')
                    append("\n=== 离线跑 60 块（摘要）===\n")
                    append(summarizeOffline(offlineJson)).append('\n')
                    append("\n=== 共享件 ===\n").append(sharedMsg).append('\n')
                    append("\n文件清单:\n")
                    steps.forEach { (n, c) -> append("  %-28s %8d B\n".format(n, c.toByteArray().size)) }
                }
                steps.add(0, "00_SUMMARY.txt" to head)

                withContext(Dispatchers.IO) {
                    // 【v229.1 修】同样改成取最新的 in_raw_*.wav。
                    val wavSrc = latestRawCapture()
                    listOf(sdcardZip, cacheZip).forEach { dst ->
                        runCatching {
                            java.util.zip.ZipOutputStream(dst.outputStream()).use { zos ->
                                steps.forEach { (n, c) ->
                                    zos.putNextEntry(java.util.zip.ZipEntry(n))
                                    zos.write(c.toByteArray())
                                    zos.closeEntry()
                                }
                                if (wavSrc != null) {
                                    zos.putNextEntry(java.util.zip.ZipEntry("09_in_wave.wav"))
                                    wavSrc.inputStream().use { it.copyTo(zos) }
                                    zos.closeEntry()
                                }
                            }
                        }
                    }
                }

                _onePassStatus.value = buildString {
                    append("✅ 完成（").append((System.currentTimeMillis() - t0) / 1000).append(" s）\n")
                    append(summarizeOffline(offlineJson)).append('\n')
                    append("\n📄 ").append(sdcardZip.absolutePath)
                }
                debugLog("一键自检完成: ${sdcardZip.absolutePath}")

                // 拉起系统分享（用户可直接发给别人）
                withContext(Dispatchers.Main) {
                    runCatching { RvcDiagnostics.shareZip(app, cacheZip) }
                }
            } catch (t: Throwable) {
                _onePassStatus.value = "⚠ 中断: $t\n（已完成的步骤不会回滚，见 /sdcard/RVC_UI_Audit）"
                debugLog("一键自检失败: $t")
            } finally {
                _onePassBusy.value = false
            }
        }
    }

    /** 设备 / SoC / 权限 / 内存 快照（纯只读）。 */
    private fun deviceSnapshot(): String = buildString {
        // 【v224.3 修】`getprop` 是 bionic 原生程序，会被 Chaquopy 注入的
        // LD_LIBRARY_PATH 污染 → cannot locate symbol → **静默返回空串**。
        // RoleManager.detectSoc() 早就修过这个坑（cleanEnv），但我这里重写了
        // 一个没清环境的版本，结果上一份报告里 ro.product.model / ro.soc.model
        // 等 7 个字段全是空的 —— 证据链上直接缺了"这是哪台机器"。
        // 这里同样清环境；取不到再退 SystemProperties 反射。
        fun prop(k: String): String {
            val viaExec = runCatching {
                val pb = ProcessBuilder("getprop", k)
                pb.environment().remove("LD_LIBRARY_PATH")
                pb.environment().remove("LD_PRELOAD")
                pb.environment().remove("LD_DEBUG")
                val p = pb.start()
                val s = p.inputStream.bufferedReader().readText().trim()
                p.waitFor()
                s
            }.getOrDefault("")
            if (viaExec.isNotEmpty()) return viaExec
            return runCatching {
                val cls = Class.forName("android.os.SystemProperties")
                val m = cls.getMethod("get", String::class.java)
                (m.invoke(null, k) as? String)?.trim() ?: ""
            }.getOrDefault("")
        }
        append("=== 设备 ===\n")
        listOf("ro.product.model", "ro.product.manufacturer", "ro.build.version.release",
               "ro.build.version.sdk", "ro.soc.model", "ro.board.platform",
               "ro.build.version.security_patch", "ro.build.version.incremental",
               "ro.product.cpu.abi").forEach {
            append("%-34s = %s\n".format(it, prop(it).ifBlank { "(取不到)" }))
        }
        append("\n=== 运行时 ===\n")
        append("effectiveSoc = ").append(RoleManager.effectiveSoc()).append('\n')
        append("nativeLibDir = ").append(core.nativeLibDir()).append('\n')
        append("filesDir     = ").append(core.filesDir.absolutePath).append('\n')
        append("modelDir     = ").append(core.onnxModelDir()?.absolutePath ?: "(未找到)").append('\n')
        append("storageProblem = ").append(core.storageAccessProblem() ?: "none").append('\n')
        append("rootType     = ").append(_rootType.value).append('\n')
        append("\n=== 内存 ===\n")
        runCatching {
            val rt = Runtime.getRuntime()
            append("java heap max=%d MB total=%d MB free=%d MB\n".format(
                rt.maxMemory() / 1048576, rt.totalMemory() / 1048576, rt.freeMemory() / 1048576))
        }
        runCatching {
            File("/proc/meminfo").readLines().take(4).forEach { append(it).append('\n') }
        }
        append("\n=== 已装模型 ===\n")
        runCatching {
            roles.value.forEach { r ->
                val miss = ModelIntegrity.missing(r.dir)
                append("%-22s %s%s\n".format(
                    r.modelId, r.dir.absolutePath,
                    if (miss.isEmpty()) "  [完整]" else "  [缺 ${miss.joinToString(",")}]"))
            }
            if (roles.value.isEmpty()) append("(roles 为空)\n")
            val ext = File("/sdcard/models")
            append("\n/sdcard/models 子目录: ")
            append(ext.listFiles()?.filter { it.isDirectory }?.joinToString { it.name } ?: "(不可读)")
            append('\n')
        }
    }

    /** 引擎自报状态（引擎没跑就写"未运行"，不猜）。 */
    private fun engineSnapshot(): String = buildString {
        append("engineRunning = ").append(AppAudioPreview.isRunning()).append('\n')
        append("halActive     = ").append(_halActive.value).append('\n')
        append("injectRunning = ").append(VirtualMicEngine.isRunning()).append('\n')
        append("injectError   = ").append(VirtualMicEngine.lastError ?: "null").append('\n')
        append("engineProduced= ").append(AppAudioPreview.engineProduced).append('\n')
        append("injectWritten = ").append(AppAudioPreview.injectWritten).append('\n')
        append("engineStats   = ").append(_engineStats.value).append('\n')
        append("injectStats   = ").append(_injectStats.value).append('\n')
        append("captureSource = ").append(_captureSourceName.value).append('\n')
        append("\n=== nativeEnginePerf ===\n")
        append(AppAudioPreview.nativePerf() ?: "原生引擎未运行；Python engineInfo 已下线")
        append('\n')
        append("\n=== rvc_status.json ===\n")
        // 【v224.3 修】这个文件只有「变声运行中」才被每秒刷新。引擎没跑时
        // 它留在磁盘上的是**上次运行时的旧内容** —— 上一份报告就因此出现
        // 自相矛盾：同页 halActive=false 而这里 halActive=true。
        // 这里必须标出「这条是什么时候写的、还说不上当前状态」。
        runCatching {
            val f = File(core.filesDir, "rvc_status.json")
            if (!f.isFile) { append("(不存在)\n"); return@runCatching }
            val ageMs = System.currentTimeMillis() - f.lastModified()
            append("(文件 mtime=").append(
                java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date(f.lastModified())))
                .append("，距今 ").append(ageMs / 1000).append(" s)\n")
            if (!AppAudioPreview.isRunning()) {
                append("⚠ 引擎当前未运行：以下是**上次运行**留下的旧快照，")
                append("不代表现在；当前真实状态见本文件开头几行。\n")
            }
            append(f.readText())
        }
        append('\n')
        append("\n=== block_timings.jsonl 尾部 ===\n")
        runCatching {
            val f = File("/sdcard/RVC_UI_Audit/block_timings.jsonl")
            if (f.isFile) append(f.readLines().takeLast(5).joinToString("\n"))
            else append("(不存在 —— 需要先启动变声跑 2 分钟)")
        }
        append('\n')
    }

    /**
     * 【v227 / 音质取证】把 block_diag.jsonl 汇总成"到底有没有在说你说话"。
     *
     * 这是本轮最重要的新增：此前所有报告都在测「多快」（RTF、p50、丢帧），
     * 一次都没测过「对不对」。用户说"输入不是零，但变声说的不是我说的话"，
     * 我却拿不出任何一条反证 —— 因为中间量只在第 2~5 块写，早被日志冲掉了。
     *
     * 判据：
     *   · in_rms      本块输入电平。若长期 < SILENCE_RMS 而 out_rms 不低 → 模型在编
     *   · out_act     输出/输入能量比。正常变声 0.5~2.0；>5 说明凭空造声
     *   · f0_voiced   有声帧数。说话块应 >0 且 f0_med 落在 80~400Hz
     *   · ph_nan/out_nan  必须为 0
     */
    private fun audioQualitySummary(): String = buildString {
        // 优先读 /sdcard 那份（自检能直接打包），读不到再读私有目录
        val f = listOf(
            File("/sdcard/RVC_UI_Audit/block_diag.jsonl"),
            File(core.filesDir, "block_diag.jsonl"),
        ).firstOrNull { it.isFile }
        if (f == null) {
            append("(block_diag.jsonl 不存在 —— 需要先启动变声说话，或本版之前跑的)\n")
            return@buildString
        }
        val recs = runCatching {
            f.readLines().mapNotNull { ln ->
                runCatching { JSONObject(ln) }.getOrNull()
            }
        }.getOrDefault(emptyList())
        if (recs.isEmpty()) {
            append("(没有可解析的行)\n")
            return@buildString
        }
        fun col(name: String): List<Double> =
            recs.mapNotNull { it.optDouble(name, Double.NaN).takeIf { v -> !v.isNaN() } }

        fun stat(name: String): String {
            val v = col(name).sorted()
            if (v.isEmpty()) return "%s = (无)".format(name)
            fun q(p: Double) = v[(v.size * p).toInt().coerceIn(0, v.size - 1)]
            return "%-10s n=%3d  p10=%8.4f  p50=%8.4f  p90=%8.4f  max=%8.4f".format(
                name, v.size, q(0.10), q(0.50), q(0.90), v.last())
        }

        append("块数 = ").append(recs.size).append('\n')
        append(stat("in_rms")).append('\n')
        // 【v232】输入"是不是人声"的四项判据（标定值见 onnx_role.block 的注释）
        append(stat("in_flat50")).append("   ← 谱平坦度：语音<0.60（系统录音机实测0.448），噪声0.727\n")
        append(stat("in_kurt")).append("   ← 峰度：语音>5（录音机23.3），高斯噪声≈3\n")
        append(stat("in_silence")).append("   ← 20ms 静音帧占比：说话必有词间停顿（录音机45.7%）\n")
        append(stat("in_mean")).append('\n')
        append(stat("dc_ratio")).append('\n')
        append(stat("ac_rms")).append('\n')
        append(stat("out_rms")).append('\n')
        append(stat("out_act")).append('\n')
        append(stat("f0_med")).append('\n')
        append(stat("ph_rms")).append('\n')

        val silent = recs.count { it.optInt("silent", 0) == 1 }
        val nanBad = recs.count {
            it.optInt("ph_nan", 0) > 0 || it.optInt("out_nan", 0) > 0
        }
        val voicedZero = recs.count { it.optInt("f0_voiced", 0) == 0 }
        val actHigh = recs.count { it.optDouble("out_act", 0.0) > 5.0 }
        // 【v228】DC 判据：dc_ratio 中位数 > 0.7 说明信号能量主要在直流上
        val dcP50 = col("dc_ratio").sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
        val acP50 = col("ac_rms").sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
        val inP50r = col("in_rms").sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
        val inCv = run {
            val v = col("in_rms")
            if (v.size < 2) 0.0 else {
                val m = v.average()
                if (m <= 0) 0.0 else kotlin.math.sqrt(v.sumOf { (it - m) * (it - m) } / v.size) / m
            }
        }
        // f0 理论下限：RMVPE 的 cents 从 1997.379 起，f0 = 10*2^(cents/1200) = 31.7Hz。
        // 实测中位数低于这个值，只能是平滑把 0 和非 0 平均出来的假音高。
        val f0P50 = col("f0_med").sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
        val f0BelowFloor = recs.count {
            val v = it.optDouble("f0_med", 0.0)
            v > 0 && v < 31.7
        }

        append("\n判定:\n")
        append("  静音块（in_rms<SILENCE_RMS）= ").append(silent)
            .append(" / ").append(recs.size).append('\n')
        append("  含 NaN 的块 = ").append(nanBad).append('\n')
        append("  f0 无有声帧的块 = ").append(voicedZero)
            .append("（说话时应远小于总数）\n")
        append("  f0 中位数低于 RMVPE 理论下限 31.7Hz 的块 = ").append(f0BelowFloor).append('\n')
        append("  out_act>5 的块 = ").append(actHigh)
            .append("（>0 说明模型在输入无声时凭空造声）\n")
        append("  dc_ratio 中位数 = ").append("%.3f".format(dcP50))
            .append("（>0.7 = 信号能量主要在直流上）\n")
        append("  in_rms 变异系数 = ").append("%.3f".format(inCv))
            .append("（真实说话应 >0.5）\n")

        // 一句话结论
        val inP50 = inP50r
        val actP50 = col("out_act").sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
        // 【v232】先把"输入本身是不是人声"判掉，再谈下游。
        // 这是前几轮一直缺的一步：我反复检查 f0/out_act，却从没验证
        // "进模型的那段信号到底有没有人的语音结构"。
        val flatP50 = col("in_flat50").sorted().let { if (it.isEmpty()) -1.0 else it[it.size / 2] }
        val kurtP50 = col("in_kurt").sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
        val silP50 = col("in_silence").sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
        var voicePass = 0
        if (flatP50 in 0.01..0.60) voicePass++
        if (kurtP50 > 5.0) voicePass++
        if (silP50 > 0.03) voicePass++
        val looksVoice = voicePass >= 2
        append(String.format(
            "【输入是否人声】平坦度p50=%.3f（语音<0.60）  峰度p50=%.2f（语音>5）  " +
                "静音率p50=%.1f%%（说话必有停顿）  → %s\n",
            flatP50, kurtP50, silP50 * 100,
            if (looksVoice) "像语音（$voicePass/3）" else "不像语音（$voicePass/3）＝稳态噪声",
        ))
        append("\n结论: ")
        append(
            when {
                nanBad > 0 -> "存在 NaN，推理数值链路有错"
                // 新增：输入不是人声，这是根因层
                !looksVoice && flatP50 > 0 ->
                    "进模型的是稳态噪声，不是人声（平坦度 %.2f 接近白噪声、峰度 %.1f 接近高斯、" +
                        "静音帧仅 %.1f%%）。根因在**采集链路**，不在模型：同一分钟里系统录音机" +
                        "（src=MIC）能录到你说的话，本 App（src=VOICE_RECOGNITION）拿到的全是噪声。" +
                        "已加 04b_source_probe.txt 做 6 个 AudioSource 的 A/B，结论以它为准。"
                        .format(flatP50, kurtP50, silP50 * 100)
                dcP50 > 0.7 -> "信号被直流分量主导（dc_ratio=%.2f，ac_rms 仅 %.4f）".format(dcP50, acP50) +
                    " → 进入模型的不是语音，音高/内容必然全错"
                inP50 < 0.005 && actP50 > 5 -> "输入近乎无声但输出很大 → 模型在凭空造声（自激/采集异常）"
                inP50 < 0.005 -> "输入长期近乎无声 → 采集链路没拿到真实麦克风"
                inCv < 0.15 && inP50 > 0.05 -> "in_rms 几乎不随说话变化（变异 %.2f）".format(inCv) +
                    " → 输入不是自然语音，检查直流/削波/常量信号"
                f0P50 in 0.01..31.6 -> "f0 中位数 %.1fHz 低于 RMVPE 理论下限 31.7Hz".format(f0P50) +
                    " → 音高提取失效，输出必然是乱音"
                voicedZero > recs.size / 2 -> "多数块 f0 完全无有声帧 → 音高提取失效，输出必然是乱音"
                actP50 > 5 -> "输出能量远高于输入 → 模型在放大/编造内容"
                else -> "输入/输出能量正常，需进一步比对内容特征（下一步做 A/B 语谱）"
            }
        )
        append('\n')
    }

    /** 环境快照：日志尾部、注入打点、权限。 */
    private fun envSnapshot(): String = buildString {
        // 【v227】音质取证放最前面：这是"变声对不对"的唯一证据来源，
        // 不能像 rvc_py.log 那样被 300 行滚动日志挤到看不见。
        append("=== 音质取证 block_diag（每块统计量）===\n")
        append(audioQualitySummary())
        append("\n\n=== rvc_py.log 尾部 300 行 ===\n")
        runCatching {
            val f = File(core.filesDir, "rvc_py.log")
            append(if (f.isFile) f.readLines().takeLast(300).joinToString("\n") else "(不存在)")
        }
        append("\n\n=== rvc_debug.log 尾部 150 行 ===\n")
        runCatching {
            val f = File(core.filesDir, "rvc_debug.log")
            append(if (f.isFile) f.readLines().takeLast(150).joinToString("\n") else "(不存在)")
        }
        append("\n\n=== inject_write.jsonl 尾部 ===\n")
        runCatching {
            val f = File("/sdcard/RVC_UI_Audit/inject_write.jsonl")
            append(if (f.isFile) f.readLines().takeLast(20).joinToString("\n") else "(不存在 —— 未开注入)")
        }
        append("\n\n=== /sdcard/RVC_UI_Audit 文件清单 ===\n")
        runCatching {
            File("/sdcard/RVC_UI_Audit").listFiles()?.sortedBy { it.name }?.forEach {
                append("%-40s %10d B  %s\n".format(it.name, it.length(),
                    java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
                        .format(java.util.Date(it.lastModified()))))
            }
        }
        append('\n')
    }


    // ============================================================
    // 【v224 / Q5+R1】离线跑 N 块
    // ============================================================

    private val _offlineResult = MutableStateFlow("未运行")
    val offlineResult: StateFlow<String> = _offlineResult.asStateFlow()

    // ============ 【v229 / E1】同输入 A/B：HTP vs CPU ============
    //
    // 【为什么必须做这个实验】
    // v228 的真机数据显示 f0_voiced 中位只有 4/64，而导出 wav 用 YIN
    // 测出的是清晰的 60-133Hz 男声。有两种互斥的可能：
    //   (a) HTP 路径（rmvpe ctx）算错了 —— 音高在 HTP 上就丢了
    //   (b) 输入本身有问题 —— 音高在进 RMVPE 之前就没了
    // 之前所有诊断都无法区分这两者，因为它们都只测了一条路径。
    //
    // 现在：同一份 wav、同一段代码、只切 use_qnn 一个开关，各跑一遍。
    // 比较每块的 f0 有效帧数与音高中位数。
    //   若 CPU >= 30/64 而 HTP ~4/64  → (a) HTP 路径问题
    //   若两者都低                    → (b) 输入问题
    private val _f0AbResult = MutableStateFlow("")
    val f0AbResult: StateFlow<String> = _f0AbResult.asStateFlow()

    /** 【v237/R1】原始 rmvpe 张量对拍结果；只在 Debug 页展示。 */
    private val _f0RawDumpResult = MutableStateFlow("")
    val f0RawDumpResult: StateFlow<String> = _f0RawDumpResult.asStateFlow()
    private val _cvRawDumpResult = MutableStateFlow("")
    val cvRawDumpResult: StateFlow<String> = _cvRawDumpResult.asStateFlow()

    fun runF0RawTensorDump() {
        _f0RawDumpResult.value = "暂不可用：旧 Python/Chaquopy F0 张量导出已随原生引擎迁移下线。未生成或保存任何对拍结果。"
    }

    /** Python-only ContentVec HTP/CPU tensor dump is retired in M3. */
    fun runContentVecRawTensorDump() {
        _cvRawDumpResult.value = "暂不可用：旧 Python/Chaquopy ContentVec 张量导出已下线。未生成或保存任何对拍结果。"
    }

    private fun summarizeF0RawDump(raw: String): String = runCatching {
        val o = JSONObject(raw)
        if (!o.optBoolean("ok", false)) return@runCatching "失败: ${o.optString("error", "未知")}" 
        val rows = o.optJSONArray("blocks")
        buildString {
            append("已写 /sdcard/RVC_UI_Audit/f0ab/\n")
            append("HTP可用=").append(o.optBoolean("htp_available", false))
                .append("  CPU=").append(File(o.optString("cpu_model", "—")).name).append('\n')
            for (i in 0 until (rows?.length() ?: 0)) {
                val r = rows?.optJSONObject(i) ?: continue
                append("blk").append(r.optInt("blk"))
                    .append(" rms=").append(r.optDouble("in_rms", 0.0))
                    .append(" mel=").append(r.optJSONArray("mel_shape"))
                    .append(" HTP=").append(r.optInt("htp_n_elems", 0))
                    .append(" CPU=").append(r.optJSONArray("cpu_shape"))
                    .append('\n')
            }
            append("随后从 zip 导出 f0ab/ 目录；不要只截图本页。")
        }
    }.getOrElse { "对拍结果解析失败: $it\n${raw.take(600)}" }

    /** 耳返：想不想听、从哪里出声、现在听不听得见，全在 [Earback] 里。 */
    internal val earback: StateFlow<EarbackState> = Earback.state
    val earbackEnabled: StateFlow<Boolean> = Earback.state.map { it.on }.stateIn(viewModelScope, SharingStarted.Eagerly, Earback.state.value.on)
    val mutePlayback: StateFlow<Boolean> = Earback.state.map { !it.on }.stateIn(viewModelScope, SharingStarted.Eagerly, !Earback.state.value.on)

    /** 正在外放还要开耳返：先弹一句提醒，等用户定。 */
    private val _earbackAsk = MutableStateFlow(false)
    val earbackAsk: StateFlow<Boolean> = _earbackAsk.asStateFlow()

    /** 调试页的外放开关：开发者自己知道在做什么，不提醒。 */
    fun setMutePlayback(on: Boolean) {
        Earback.set(EarbackPolicy.earbackEnabled(on), confirmed = true)
        debugLog("[E4-3] 耳返监听 = ${Earback.state.value.describe()}（引擎照常推理与注入）")
    }

    fun setEarbackEnabled(enabled: Boolean) {
        _earbackAsk.value = !Earback.set(enabled)
    }

    /** 提醒看过了。[force] = 没戴耳机也要听。 */
    fun answerEarbackAsk(force: Boolean) {
        _earbackAsk.value = false
        if (force) Earback.set(enabled = true, confirmed = true)
    }

    private val _earbackVolume = MutableStateFlow(
        EarbackVolume.clamp(core.prefs.getInt(EarbackVolume.PREFERENCE_KEY, EarbackVolume.DEFAULT_PERCENT))
    )
    val earbackVolume: StateFlow<Int> = _earbackVolume.asStateFlow()

    /** 拖动时当场生效，不用重开变声；对方听到的大小不变。 */
    fun setEarbackVolume(percent: Int) {
        val next = EarbackVolume.clamp(percent)
        if (next == _earbackVolume.value) return
        _earbackVolume.value = next
        AppAudioPreview.earbackGain = EarbackVolume.gain(next)
        core.prefs.edit().putInt(EarbackVolume.PREFERENCE_KEY, next).apply()
    }

    /** 用内置样本跑 A/B。 */
    fun runF0Ab(nBlocks: Int = 40) {
        viewModelScope.launch { runF0AbInner(null, nBlocks) }
    }

    /**
     * 用**上一次实时会话落盘的原始采集**跑 A/B。
     *
     * 这一点很关键：内置样本是干净录音，可能测不出真实链路上的问题。
     * 能证明"到底是不是 HTP 算错"的，必须是真机上真正被麦克风采到的那段音频。
     */
    fun runF0AbOnRawCapture(nBlocks: Int = 40) {
        viewModelScope.launch { runF0AbInner(findRawCapture(), nBlocks) }
    }

    /** 找最近一份原始采集（优先 32-bit float raw，其次 wav）。 */
    private fun findRawCapture(): File? = latestRawCapture()

    /**
     * 【v229.1】取最新的原始采集 wav。
     *
     * 为什么单独抽出来：v229 把写出名改成了每会话独立的 `in_raw_<ts>.wav`，
     * 但一键自检仍在找旧的 `rvc_in_dump.wav` → 三份 zip 的 09_in_wave.wav
     * MD5 完全一样，等于没导出。这里统一走"按 mtime 取最新"，
     * 两处调用（打包 / A/B）共用同一逻辑，避免再次分叉。
     */
    internal fun latestRawCapture(): File? = runCatching {
        // 【v231 关键修复：必须只认「实时麦克风采集」，不能取最新文件】
        //
        // 真机事故（2026-11-16 20:37）：一键自检的第 ② 步是「离线跑 60 块」，
        // 而 offline_run 内部同样调 create()+push()，因此它也走 block()，
        // 也写 in_raw_<ts>.wav。它比实时会话晚 11 秒启动，于是「取 mtime 最新」
        // 取到的是**离线样本(test/4_输入原声.wav)的 dump**，而不是用户的麦克风。
        //
        // 后果极严重：我连续几轮把这份"往生堂素材"当成"用户的输入"分析，
        // 得出 in_rms 恒定、pk/rms=3.0、f0 判不出等结论 —— 用户当场指出
        // 「这个音频好像还是往生堂的」。那份文件里根本没有他数的 1~20。
        //
        // 现在按来源区分：离线会话由 onnx_role 在 tag 上带 `off_` 前缀，
        // 一律排除；只剩实时会话的文件才是有效取证。
        val dirs = listOf(core.filesDir, File("/sdcard/RVC_UI_Audit"))
        val cands = ArrayList<File>()
        dirs.forEach { d ->
            d.listFiles()?.forEach { f ->
                val n = f.name
                if (!f.isFile || f.length() <= 44) return@forEach
                val isCapture = (n.startsWith("in_raw_") && n.endsWith(".wav")) ||
                    n == "rvc_in_dump.wav"
                if (!isCapture) return@forEach
                if (n.contains("_off_")) return@forEach      // 离线样本的 dump，排除
                cands.add(f)
            }
        }
        cands.maxByOrNull { it.lastModified() }
    }.getOrNull()

    private suspend fun runF0AbInner(wavOverride: File?, nBlocks: Int) {
        _f0AbResult.value = "暂不可用：旧 Python/Chaquopy 离线 F0 A/B 已下线，未运行推理或生成报告。"
    }

    /** 把两次 offline_run 的 JSON 压成一张对拍表。 */
    private fun compareAb(htpJson: String, cpuJson: String): String = runCatching {
        val h = JSONObject(htpJson)
        val c = JSONObject(cpuJson)
        val sb = StringBuilder()
        if (!h.optBoolean("ok", false)) sb.append("HTP 失败: ").append(h.optString("error", "?"))
        if (!c.optBoolean("ok", false)) sb.append("CPU 失败: ").append(c.optString("error", "?"))
        if (!h.optBoolean("ok", false) || !c.optBoolean("ok", false)) return@runCatching sb.toString()

        // 从 f0_curves 里取每块的 n（平滑后有效帧）/ npre（平滑前有效帧）
        fun curves(o: JSONObject): List<JSONObject> {
            val a = o.optJSONArray("f0_curves") ?: return emptyList()
            return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
        }
        val hc = curves(h)
        val cc = curves(c)
        if (hc.isEmpty() || cc.isEmpty()) {
            sb.append("没有 f0_curves（旧版本 APK？）\n")
        } else {
            sb.append("HTP mode=").append(h.optString("mode", "?")).append('\n')
            sb.append("CPU mode=").append(c.optString("mode", "?")).append('\n')
            sb.append("样本源=").append(File(h.optString("wav", "")).name)
                .append("  ").append(h.optDouble("wav_sec", 0.0)).append("s\n\n")
            sb.append("blk  HTP n/npre/med     CPU n/npre/med\n")
            val n = minOf(hc.size, cc.size, 40)
            var hSum = 0; var cSum = 0; var hRaw = 0; var cRaw = 0
            for (i in 0 until n) {
                val a = hc[i]; val b = cc[i]
                hSum += a.optInt("n", 0); cSum += b.optInt("n", 0)
                hRaw += a.optInt("npre", 0); cRaw += b.optInt("npre", 0)
                sb.append("%3d   %2d/%2d/%-7.1f   %2d/%2d/%-7.1f\n".format(
                    i + 1,
                    a.optInt("n", 0), a.optInt("npre", 0), a.optDouble("med", 0.0),
                    b.optInt("n", 0), b.optInt("npre", 0), b.optDouble("med", 0.0)))
            }
            val hAvg = hSum.toDouble() / n
            val cAvg = cSum.toDouble() / n
            val hRawAvg = hRaw.toDouble() / n
            val cRawAvg = cRaw.toDouble() / n
            sb.append("\n平均有效帧/64  HTP=%.1f  CPU=%.1f".format(hAvg, cAvg))
            sb.append("   （平滑前 HTP=%.1f CPU=%.1f）\n".format(hRawAvg, cRawAvg))
            sb.append("\n判定: ")
            sb.append(
                when {
                    cAvg >= 30 && hAvg < 10 ->
                        "CPU 正常而 HTP 失效 → **HTP 路径问题**（rmvpe ctx 输出/布局/精度）"
                    cAvg < 10 && hAvg < 10 ->
                        "两条路径都失效 → **输入本身没音高**（回查采集/削波，不是 HTP）"
                    cAvg >= 30 && hAvg >= 30 ->
                        "两条路径都正常 → 实时链路上的 f0 丢失另有原因（AGC/静音门/喂块）"
                    else -> "介于之间（HTP=%.1f CPU=%.1f），需要逐块看 med 曲线".format(hAvg, cAvg)
                }
            )
            sb.append('\n')
        }
        sb.append("\nHTP 每块合计 p50=").append(h.optJSONObject("stats")?.optJSONObject("total")?.optDouble("p50", -1.0)).append(" ms")
        sb.append("  CPU p50=").append(c.optJSONObject("stats")?.optJSONObject("total")?.optDouble("p50", -1.0)).append(" ms")
        sb.append("\n已写: /sdcard/RVC_UI_Audit/f0_ab.txt 与 f0_ab.json")
        sb.toString()
    }.getOrElse { "解析失败: $it" }

    /**
     * 离线跑 N 块：固定 wav → 不经过麦克风/注入 → 逐级耗时。
     *
     * 为什么这个按钮很重要：它是**唯一**能在以下约束下确认 App 内真走 HTP 的手段：
     *   · 不占麦克风（不需要用户说话）
     *   · 不需要 App 在前台（可在调试页点完就切走）
     *   · 不依赖注入通道（不需要 root helper）
     * 而且它走的是与正式启动**完全相同**的链路（`create()` + `push()`），
     * 所以耗时里含 Python/Chaquopy 与前后处理开销 —— 这正是 B2 想拆的那部分。
     *
     * 音频来源优先级：
     *   1. `/sdcard/源码/RVC音质修复/test/4_输入原声.wav`（14.09 s，44.1k 双声道人声）
     *   2. `filesDir/offline_sample.wav`（用户第一次点按钮时从 assets 或 test/ 拷入）
     *   3. 都没有 → 生成一段合成人声近似（1 kHz 调制 + 噪声），仍能跑通链路
     */
    fun runOfflineBlocks(nBlocks: Int = 60) {
        // 【安全门】离线跑会 create()/reset() 同一份 Python 全局状态。
        // 如果变声正在跑，那会拆掉正在用的 _ROLE（对方听到静音/崩溃）。
        // 这不是"保守"，是必须：onnx_role 的推理状态是模块级全局，没有第二份。
        if (AppAudioPreview.isRunning()) {
            _offlineResult.value = "请先停止变声再跑离线测试\n" +
                "（离线跑与正式推理共用同一份 Python 全局状态，无法并行）"
            return
        }
        viewModelScope.launch {
            _offlineResult.value = "准备中…（N=$nBlocks，约 20~90 s）"
            val json = withContext(Dispatchers.IO) {
                offlineRunInternal(nBlocks) { s -> _offlineResult.value = s }
            }
            // 落盘到 /sdcard/RVC_UI_Audit/offline_run.json
            val out = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File("/sdcard/RVC_UI_Audit").apply { mkdirs() }
                    val f = File(dir, "offline_run.json")
                    f.writeText(json)
                    f
                }.getOrNull()
            }
            _offlineResult.value = summarizeOffline(json) +
                (out?.let { "\n已写: ${it.absolutePath}" } ?: "\n（写盘失败，见 rvc_py.log）")
            debugLog("离线跑 N 块完成: ${if (out != null) out.absolutePath else "写盘失败"}")
        }
    }

    /** 【v239】逐阶段声音取证：复用最近真实麦克风录音，绝不占用前台音频或注入。 */
    fun runStageProbe() {
        if (AppAudioPreview.isRunning()) {
            _offlineResult.value = "请先停止变声再跑逐阶段取证\n（它会重建同一份 Python 全局引擎）"
            return
        }
        viewModelScope.launch {
            _offlineResult.value = "准备真实录音…"
            val wav = withContext(Dispatchers.IO) { latestRawCapture() }
            if (wav == null) {
                _offlineResult.value = "找不到实时麦克风原始录音（in_raw_*.wav）\n请先正常说话一次，再停止变声。"
                return@launch
            }
            _offlineResult.value = "逐阶段取证中… 样本=${wav.name}\n不会启动麦克风、播放或注入"
            val json = withContext(Dispatchers.IO) {
                """{"ok":false,"error":"UNSUPPORTED: Python/Chaquopy stage probe was retired in M3"}"""
            }
            val out = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File("/sdcard/RVC_UI_Audit/stage_probe").apply { mkdirs() }
                    File(dir, "offline_stage_probe.json").apply { writeText(json) }
                }.getOrNull()
            }
            _offlineResult.value = summarizeOffline(json) +
                "\n逐阶段 WAV：/sdcard/RVC_UI_Audit/stage_probe/" +
                (out?.let { "\n结果：${it.absolutePath}" } ?: "\n结果写盘失败，见 rvc_py.log")
        }
    }

    /** 【v240】单变量 gamma 对照：同一真实录音连续双跑，除 gamma 外完全不变。 */
    fun runGammaAbProbe() {
        if (AppAudioPreview.isRunning()) {
            _offlineResult.value = "请先停止变声再跑 gamma 对照\n（诊断会独占 Python 推理状态）"
            return
        }
        viewModelScope.launch {
            _offlineResult.value = "准备真实录音…"
            val wav = withContext(Dispatchers.IO) { latestRawCapture() }
            if (wav == null) {
                _offlineResult.value = "找不到实时麦克风原始录音（in_raw_*.wav）"
                return@launch
            }
            _offlineResult.value = "gamma 开/关单变量双跑中…\n不会启动麦克风、播放或注入"
            val json = withContext(Dispatchers.IO) {
                """{"ok":false,"error":"UNSUPPORTED: Python/Chaquopy gamma probe was retired in M3"}"""
            }
            val out = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File("/sdcard/RVC_UI_Audit/gamma_ab").apply { mkdirs() }
                    File(dir, "gamma_ab_ui.json").apply { writeText(json) }
                }.getOrNull()
            }
            _offlineResult.value = if (runCatching { JSONObject(json).optBoolean("ok") }.getOrDefault(false)) {
                "gamma 开/关双跑完成\n目录：/sdcard/RVC_UI_Audit/gamma_ab/" +
                    (out?.let { "\n结果：${it.absolutePath}" } ?: "")
            } else {
                "gamma 双跑失败：$json"
            }
        }
    }

    /** 【v241】定位 generator 原始毛刺：导出已有真实录音的窗口输入/输出张量。 */
    fun runGenContractProbe() {
        if (AppAudioPreview.isRunning()) {
            _offlineResult.value = "请先停止变声再跑 generator 契约取证\n（诊断会独占 Python 推理状态）"
            return
        }
        viewModelScope.launch {
            _offlineResult.value = "准备真实录音…"
            val wav = withContext(Dispatchers.IO) { latestRawCapture() }
            if (wav == null) {
                _offlineResult.value = "找不到实时麦克风原始录音（in_raw_*.wav）"
                return@launch
            }
            _offlineResult.value = "导出 generator 真正输入/输出中…\n不会启动麦克风、播放或注入"
            val json = withContext(Dispatchers.IO) {
                """{"ok":false,"error":"UNSUPPORTED: Python/Chaquopy generator probe was retired in M3"}"""
            }
            val out = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File("/sdcard/RVC_UI_Audit/gen_contract").apply { mkdirs() }
                    File(dir, "gen_contract_ui.json").apply { writeText(json) }
                }.getOrNull()
            }
            _offlineResult.value = if (runCatching { JSONObject(json).optBoolean("ok") }.getOrDefault(false)) {
                "generator 契约取证完成\n目录：/sdcard/RVC_UI_Audit/gen_contract/" +
                    (out?.let { "\n结果：${it.absolutePath}" } ?: "")
            } else {
                "generator 契约取证失败：$json"
            }
        }
    }

    /**
     * 离线跑 N 块的**内部实现**（可被一键自检复用，不自己开协程）。
     *
     * 必须在 Dispatchers.IO 调用。返回 offline_run 的 JSON 原文（失败也是合法 JSON）。
     */
    private suspend fun offlineRunInternal(
        nBlocks: Int,
        progress: (String) -> Unit = {},
    ): String {
        progress("准备样本…")
        val wav = withContext(Dispatchers.IO) { ensureOfflineSample() }
        if (wav == null) {
            return """{"ok":false,"error":"找不到或无法生成离线样本"}"""
        }
        progress("运行中… 样本=${wav.name} N=$nBlocks")
        return withContext(Dispatchers.IO) {
            """{"ok":false,"error":"UNSUPPORTED: Python/Chaquopy offline inference was retired in M3"}"""
        }
    }

    /** 把 offline_run 的 JSON 压成几行给人看；解析失败就原样返回。 */
    private fun summarizeOffline(json: String): String = runCatching {
        val o = JSONObject(json)
        if (!o.optBoolean("ok", false)) {
            return@runCatching "失败: " + o.optString("error", "未知")
        }
        val sb = StringBuilder()
        sb.append("mode=").append(o.optString("mode", "?"))
        sb.append("  feat=").append(o.optString("feat", "?"))
        sb.append("  ctx=").append(o.optString("ctx_ok", "?"))
        sb.append("  ctx_src=").append(o.optString("ctx_src", "?")).append('\n')
        sb.append("样本=").append(File(o.optString("wav", "")).name)
        sb.append("  ").append(o.optDouble("wav_sec", 0.0)).append("s")
        // 四个数分别是什么，必须写清：
        //   请求 = 用户要的块数；可喂 = 样本够支撑多少块；
        //   实喂 = 实际喂了几块；推理 = 真正走完完整推理的块（静音块不记）。
        sb.append("  请求=").append(o.optInt("n_blocks_requested", 0))
        sb.append(" 可喂=").append(o.optInt("n_blocks_feedable", 0))
        sb.append(" 实喂=").append(o.optInt("n_blocks_target", o.optInt("n_blocks_fed", 0)))
        sb.append(" 推理=").append(o.optInt("n_blocks_inferred", 0)).append('\n')
        val chunk = o.optInt("feed_chunk_48k", 0)
        if (chunk > 0) {
            sb.append("喂入粒度=").append(chunk).append("@48k（与实时路径一致的 20ms）\n")
        }
        val dropNote = o.optString("dropped_note", "")
        sb.append("丢帧=").append(o.optInt("dropped", 0))
        if (dropNote.isNotBlank()) sb.append("（").append(dropNote).append("）")
        sb.append('\n')
        val st = o.optJSONObject("stats")
        fun row(name: String): String {
            val s = st?.optJSONObject(name) ?: return "$name=—"
            return "%s %.0f/%.0f/%.0f" .format(
                name, s.optDouble("p50", 0.0), s.optDouble("p95", 0.0), s.optDouble("max", 0.0))
        }
        sb.append("p50/p95/max ms:\n  ")
        sb.append(listOf("total", "hub", "f0", "gen", "sgen", "fromhar", "other")
            .joinToString("\n  ") { row(it) })
        // 分段自洽：other 若为明显负值，说明有段重复计时（历史 bug 已修）
        val otherP50 = st?.optJSONObject("other")?.optDouble("p50", 0.0) ?: 0.0
        if (otherP50 < -5.0) {
            sb.append("\n⚠ 分段计时不自洽（other=").append("%.0f".format(otherP50))
                .append("ms < 0）：有段被重复计入，本轮数字仅供参考")
        }
        // 真实吞吐预算是 HOP（每 0.54s 来一块），不是 BLOCK（0.64s）。
        sb.append("\nRTF(p50)=").append(o.optDouble("rtf_p50", 0.0))
            .append("（分母=步进，真实吞吐口径）")
        sb.append("  步进预算=").append(o.optDouble("budget_hop_ms", o.optDouble("hop_ms", 0.0))).append("ms")
        sb.append("  余量=").append("%.0f".format(o.optDouble("margin_ms", 0.0))).append("ms")
        sb.toString()
    }.getOrElse { json.take(1200) }

    /**
     * 保证有一个可读的离线样本。优先用设备上已有的真实人声；
     * 都没有就合成一段（仍是 16k 单声道 wav，链路完全能跑）。
     *
     * 为什么不一上来就用 assets：14 s 双声道 44.1k 的 wav 有 2.4 MB，
     * 塞进 APK 会让包体再涨 2.4 MB，而设备上已有多份同源素材。
     */
    private fun ensureOfflineSample(): File? {
        val dst = File(getApplication<Application>().filesDir, "offline_sample.wav")
        if (dst.isFile && dst.length() > 100_000) return dst
        // ① 设备上已有的真实人声（实测存在：2,486,316 B / 14.09 s / 44.1k 双声道）
        val cands = listOf(
            File("/sdcard/源码/RVC音质修复/4_输入原声.wav"),
            File("/sdcard/源码/RVC音质修复/test/4_输入原声.wav"),
            File("/sdcard/源码/模型/测试/4_输入原声.wav"),
        )
        for (c in cands) {
            if (c.isFile && c.length() > 100_000) {
                runCatching {
                    c.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
                    return dst
                }
            }
        }
        // ② 合成：浊音（基频滑动 120→180 Hz + 谐波）+ 周期性静音，接近说话
        return runCatching {
            val sr = 16000
            val n = sr * 10
            val pcm = ShortArray(n)
            var phase = 0.0
            for (i in 0 until n) {
                val t = i / sr.toDouble()
                val f0 = 120.0 + 60.0 * kotlin.math.sin(2 * Math.PI * 0.35 * t)
                phase += 2 * Math.PI * f0 / sr
                val env = if ((t.mod(2.4)) < 1.5) 1.0 else 0.05
                var v = 0.0
                for (h in 1..6) v += kotlin.math.sin(phase * h) / h
                v = v / 2.4 * env * 0.35
                pcm[i] = (v.coerceIn(-1.0, 1.0) * 32000).toInt().toShort()
            }
            val bos = java.io.ByteArrayOutputStream()
            android.media.AudioRecord::class.java  // 仅确保类可用，不实例化
            writeWav16(bos, pcm, sr)
            dst.writeBytes(bos.toByteArray())
            dst
        }.getOrNull()
    }

    /** 最小 PCM16 单声道 WAV 写入（44 字节头）。 */
    private fun writeWav16(out: java.io.ByteArrayOutputStream, pcm: ShortArray, sr: Int) {
        fun le32(v: Int) = byteArrayOf(
            (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
            ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte())
        fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
        val dataBytes = pcm.size * 2
        out.write("RIFF".toByteArray()); out.write(le32(36 + dataBytes))
        out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); out.write(le32(16))
        out.write(le16(1)); out.write(le16(1))
        out.write(le32(sr)); out.write(le32(sr * 2))
        out.write(le16(2)); out.write(le16(16))
        out.write("data".toByteArray()); out.write(le32(dataBytes))
        for (s in pcm) { out.write(s.toInt() and 0xFF); out.write((s.toInt() shr 8) and 0xFF) }
    }


    // PR-D2a / P2-13：各项默认值统一来自 VoiceParamDefaults（UI、预设、引擎同一口径）。
    private val _debugKey = MutableStateFlow(VoiceParamText.format(com.rvc.app.nativeengine.VoiceParamDefaults.PITCH, 0))
    val debugKey: StateFlow<String> = _debugKey.asStateFlow()
    // rmsMix = 1 为直通（默认不改变既有听感），拖动即实时生效。
    private val _debugRms = MutableStateFlow(VoiceParamText.format(com.rvc.app.nativeengine.VoiceParamDefaults.RMS_MIX))
    val debugRms: StateFlow<String> = _debugRms.asStateFlow()
    // 0.3 是此前引擎一直写死使用的检索率，统一后保持既有听感。
    private val _debugIdx = MutableStateFlow(VoiceParamText.format(com.rvc.app.nativeengine.VoiceParamDefaults.INDEX_RATE))
    val debugIdx: StateFlow<String> = _debugIdx.asStateFlow()
    private val _debugProt = MutableStateFlow(VoiceParamText.format(com.rvc.app.nativeengine.VoiceParamDefaults.PROTECT))
    val debugProt: StateFlow<String> = _debugProt.asStateFlow()
    // T-133：共振峰偏移（声道粗细，半音），0 = 不处理。
    private val _debugFormant = MutableStateFlow(VoiceParamText.formant(com.rvc.app.nativeengine.VoiceParamDefaults.FORMANT))
    val debugFormant: StateFlow<String> = _debugFormant.asStateFlow()
    /** T-217：共振峰就是最终的量，见 [com.rvc.app.nativeengine.LiveVoiceParams.formantExact]。 */
    private var formantExact = false
    private val _vitality = MutableStateFlow(0)
    private val _debugF0 = MutableStateFlow("fcpe")
    val debugF0: StateFlow<String> = _debugF0.asStateFlow()
    private val _debugBrightness = MutableStateFlow(0)
    val debugBrightness: StateFlow<Int> = _debugBrightness.asStateFlow()

    // ---------------- 效果机架（WhaleVC 自研 C++17 DSP）----------------
    private val rackSaves = kotlinx.coroutines.sync.Mutex()

    /** T-205：现在用着哪一份、每个音色各记着哪一份，都在这里；界面直接改它。 */
    internal val rack = com.rvc.app.rack.RackDesk(core.prefs, RoleManager.currentRoleId(core.prefs), ::saveRackNotes)

    val rackEnabled: StateFlow<Boolean> = rack.view.map { it.rack.masterEnabled }
        .stateIn(viewModelScope, SharingStarted.Eagerly, rack.view.value.rack.masterEnabled)

    /** T-198：「自然清亮（去闷）」开没开，跟着机架的实时参数走。 */
    val clearVoice: StateFlow<Boolean> = rack.view.map { com.rvc.app.rack.RackDesk.clearOn(it.settled) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.rvc.app.rack.RackDesk.clearOn(rack.view.value.settled))

    private var rackSent: Pair<String?, EchidnaRack.Params>? = null

    init {
        // 拖着的时候一秒最多交三十来份，最后停在哪，一定交到哪。
        viewModelScope.launch {
            rack.view.collect {
                if (sendRack()) kotlinx.coroutines.delay(RACK_SEND_MS)
            }
        }
        viewModelScope.launch {
            rack.view.map { it.undo?.id }.distinctUntilChanged().collectLatest { id ->
                if (id != null) {
                    kotlinx.coroutines.delay(RACK_UNDO_MS)
                    rack.expire(id)
                }
            }
        }
    }

    /** 先后按点的次序写；关了界面也写完。 */
    private fun saveRackNotes(notes: Map<String, com.rvc.app.rack.RackNote>, done: (Boolean) -> Unit) {
        val upTo = ledger.revision
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            withContext(kotlinx.coroutines.NonCancellable) {
                rackSaves.withLock {
                    val ok = withContext(Dispatchers.IO) { ledger.before { rackMemory.save(notes) } }
                    if (ok) ledger.landed(upTo)
                    done(ok)
                }
            }
        }
    }

    /** T-217：每个音色身上套着哪一整套，怎么撤。 */
    private val ledger = com.rvc.app.audio.TuningLedger(core.prefs)

    /** 变声中点了「试听原语调」。只改正在出声的，不记；换音色、动活力、停下变声都算听完了。 */
    private val _vitalityPlain = MutableStateFlow(false)
    private val _vitalityLook = MutableStateFlow(com.rvc.app.audio.VitalityLook())
    /** T-236：AI 连接给现在这个音色另外调的细处。界面上只看得到、去得掉，见 [dropVoicePro]。 */
    private var voicePro = com.rvc.app.audio.VoicePro.NONE
    internal val vitalityLook: StateFlow<com.rvc.app.audio.VitalityLook> = _vitalityLook.asStateFlow()

    /** 「免夹嗓 · 语调活力」的三档，和配方，都通过它换整套。 */
    private val tuningBody = object : com.rvc.app.audio.VitalityDesk.Body {
        override val voice get() = _currentRoleId.value?.let { rackVoice(it) }
        override fun now() = currentTuning()
        override val own get() = rack.own?.let { com.rvc.app.audio.OwnRack(it.before) }
        override val lasting get() = rack.view.value.let { it.remember && it.known }
        override fun save(rack: com.rvc.app.audio.RackMove) = persistParams(rack)

        override fun wear(t: com.rvc.app.audio.Tuning, rack: com.rvc.app.audio.RackMove) {
            _vitalityPlain.value = false
            show(t)
            // 只放在内存里的机架不写进手机，也就不欠账。
            persistParams(if (lasting) rack else com.rvc.app.audio.RackMove.Keep)
            onVoiceParamsChanged()
            moveRack(rack)
        }
    }
    private val vitality = com.rvc.app.audio.VitalityDesk(ledger, tuningBody)

    /** T-219：「分享调音 / 粘贴配方」。和上面三档共用一本账、同一条换整套的路。 */
    internal val recipes = com.rvc.app.audio.RecipeDesk(ledger, tuningBody, object : com.rvc.app.audio.RecipeDesk.Phone {
        override val reach get() = recipeReach()

        override var picked: Boolean
            get() = _currentRoleId.value?.let { this@RvcViewModel.picked(it) } == true
            set(on) {
                val id = _currentRoleId.value ?: return
                if (on) return markPicked(id)
                core.prefs.edit().remove(com.rvc.app.audio.TuningLedger.key(id, "picked")).apply()
                _pitchPicks.update { it + 1 }
            }
    })

    init {
        viewModelScope.launch {
            recipes.look.map { it.undo?.id }.distinctUntilChanged().collectLatest { id ->
                if (id != null) {
                    kotlinx.coroutines.delay(RACK_UNDO_MS)
                    recipes.expire(id)
                }
            }
        }
    }

    /** 现在这个音色用得上哪几样。 */
    internal fun recipeReach(id: String? = _currentRoleId.value): com.rvc.app.audio.RecipeReach = _roles.value.firstOrNull { it.modelId == id }.let { role ->
        com.rvc.app.audio.RecipeReach(
            pitched = role?.pitched != false, indexed = role?.indexed != false, profiled = _voiceProfile.value != null,
            autoFormant = autoFormant,
        )
    }

    private fun moveRack(move: com.rvc.app.audio.RackMove) = when (move) {
        com.rvc.app.audio.RackMove.Keep -> Unit
        com.rvc.app.audio.RackMove.Follow -> rack.follow()
        is com.rvc.app.audio.RackMove.Wear -> rack.wear(move.rack, move.before)
    }

    init {
        viewModelScope.launch {
            _halActive.collect { on -> if (!on && _vitalityPlain.value) hearPlainPitch(false) }
        }
    }

    internal fun pickVitality(preset: com.rvc.app.audio.VitalityPreset?) = if (preset == null) vitality.close() else vitality.pick(preset)
    internal fun dragVitality(strength: Int) = vitality.drag(strength)
    internal fun settleVitality() = vitality.settle()

    /** 「为此音色记住」。打开时，身上那一整套连同共振峰、活力一起记。 */
    internal fun rememberRack(on: Boolean) {
        if (on) vitality.keep()
        rack.setRemember(on)
    }

    internal fun hearPlainPitch(on: Boolean) {
        _vitalityPlain.value = on && AppAudioPreview.isRunning()
        onVoiceParamsChanged()
        tellVitality()
    }

    private fun tellVitality() {
        val strength = _vitality.value
        val id = _currentRoleId.value
        val pro = voicePro
        val verdict = com.rvc.app.audio.VitalityPlan.check(strength, params().pitchShift, _voiceProfile.value?.f0P50, zone.config, pro.prosody)
        _vitalityLook.value = com.rvc.app.audio.VitalityLook(
            strength, vitality.preset(id, strength), if (strength == 0) com.rvc.app.audio.VitalityPlan.Verdict.OFF else verdict,
            pitched(id), _vitalityPlain.value, pro, if (pro.prosody.shapes) verdict else com.rvc.app.audio.VitalityPlan.Verdict.OFF,
        )
    }

    private fun turnTo(id: String?) {
        _currentRoleId.value = id
        openRack()
    }

    private fun rackVoice(id: String): com.rvc.app.rack.RackVoice {
        val role = _roles.value.firstOrNull { it.modelId == id }
        return com.rvc.app.rack.RackVoice(id, role?.weights, _roleMeta.value[id]?.tags.orEmpty())
    }

    /** 选着的音色换了，或者它的标签换了：机架跟着它走。 */
    private fun openRack() {
        rack.open(_currentRoleId.value?.let(::rackVoice))
        sendRack()
    }

    /** 正在变声就交过去；没在变声什么都不做，下次开始时会重新读。false = 和上次交的一样。 */
    private fun sendRack(): Boolean {
        val now = rack.view.value
        val next = now.voice to now.rack
        if (next == rackSent) return false
        rackSent = next
        com.rvc.app.rack.LiveRack.publish(now.rack, _roles.value.firstOrNull { it.modelId == now.voice }?.dir?.name)
        return true
    }

    /** 请它换过去，结果它本来就在出声：不会再有「第一个音」，机架现在就换。 */
    private fun rackStays(dir: File) {
        if (AppAudioPreview.nativeHotSwapState()?.value == com.rvc.app.nativeengine.NativeHotSwapState.Applied(dir.name)) {
            com.rvc.app.rack.LiveRack.land(dir.name)
        }
    }

    /** 上次变声时手机跟不上，后级退回了旧位置。 */
    fun rackFellBack(): Boolean = core.prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_RACK_OVERLOADED, false)

    fun retryRackOnPlayback() = core.prefs.edit().remove(com.rvc.app.audio.AcousticTuning.KEY_RACK_OVERLOADED).apply()

    /**
     * 【声学 B3】一次套用一个机架预设（含混响与去齿音）。
     * 只改机架参数；场景预设的推荐音色参数由 [applyScenePreset] 在用户点选时一并写入（[applyVoiceHint]）。
     */
    fun applyRackPreset(preset: EchidnaRackPresets.Preset) {
        rack.edit { EchidnaRackPresets.safeParams(preset).copy(masterEnabled = preset.id != EchidnaRackPresets.Id.BYPASS) }
    }

    /** 【声学 B3】用户点选场景预设时：写入当前音色的检索 / 保护 / 包络；移调由 [applyGuideScene] 按个人声纹计算。 */
    fun applyVoiceHint(hint: EchidnaRackPresets.VoiceHint) {
        setDebugIdx(String.format(java.util.Locale.US, "%.2f", hint.indexRate))
        setDebugProt(String.format(java.util.Locale.US, "%.2f", hint.protect))
        setDebugRms(String.format(java.util.Locale.US, "%.2f", hint.rmsMix))
    }

    /** 录声纹与实时变声用同一路麦克风，量出来的电平才对得上。 */
    internal fun captureSource(): Int = core.captureAudioSource()

    /**
     * T-135：3 秒调参建议。[quiet] 是没人说话时的房间，[talk] 是念的那一段（都是 48 kHz）。
     * 先过一遍实时变声正在用的降噪，量到的才是噪声门真正听见的；要跑模型，在后台线程上调用。
     */
    internal fun tuningAdvice(quiet: FloatArray, talk: FloatArray, userHz: Float, targetHz: Float): com.rvc.app.audio.TuningAdvisor.Advice {
        val level = core.denoiseLevel()
        val model = if (level == DenoiseLevel.AI) com.rvc.app.nativeengine.NativeModelStore().resolveGtcrn(core.filesDir) else null
        val heard = TakeDenoiser.clean(level, model, quiet + talk)
        val role = _currentRoleId.value
        return com.rvc.app.audio.TuningAdvisor.advise(
            com.rvc.app.audio.TuningAdvisor.listen(heard, quiet.size),
            userHz, targetHz, modelKind(role), pitched(role), tailsCut = core.tailGateEnabled(), aiDenoise = model != null,
        )
    }

    /** 现在这套调法。套用别的之前先记下来，好撤回。 */
    internal fun currentTuning(): com.rvc.app.audio.Tuning =
        params().let {
            com.rvc.app.audio.Tuning(
                it.pitchShift.roundToInt(), it.indexRate, it.protect, it.rmsMix, it.formantShift, rack.view.value.settled,
                formantExact = it.formantExact, vitality = it.vitality, pro = voicePro,
            )
        }

    /** T-236：AI 另外调的细处都去掉，这个音色其余的不动。 */
    internal fun dropVoicePro() = tune(currentTuning().copy(pro = com.rvc.app.audio.VoicePro.NONE), pitchPicked = false)

    /** 整套换上：音色参数与机架各只发布一次，正在变声也不用停。 */
    internal fun applyTuning(t: com.rvc.app.audio.Tuning) {
        _vitalityPlain.value = false
        show(t)
        persistParams()
        onVoiceParamsChanged()
        rack.edit { t.rack }
    }

    /** T-234：只换人声那几项，机架不动。[pitchPicked] = 音调是点了名要的，往后算亲手定的。 */
    internal fun tune(t: com.rvc.app.audio.Tuning, pitchPicked: Boolean) {
        _vitalityPlain.value = false
        show(t)
        if (pitchPicked) _currentRoleId.value?.let(::markPicked)
        persistParams()
        onVoiceParamsChanged()
    }

    /** 换掉各项的值，还没存也没交给引擎。没变的一项不重写，免得把更细的旧值抹成两位小数。 */
    private fun show(t: com.rvc.app.audio.Tuning) {
        val now = params()
        fun MutableStateFlow<String>.turn(from: Float, to: Float) {
            if (from != to) value = VoiceParamText.format(to)
        }
        t.pitch?.let { if (it != now.pitchShift.roundToInt()) _debugKey.value = it.toString() }
        _debugIdx.turn(now.indexRate, t.index)
        _debugProt.turn(now.protect, t.protect)
        _debugRms.turn(now.rmsMix, t.rms)
        _debugFormant.turn(now.formantShift, t.formant)
        formantExact = t.formantExact
        t.vitality?.let { _vitality.value = it }
        voicePro = t.pro
    }

    /** 【声学 B4】最近一次 3 秒校准结果（三步引导用；只在内存里，不保存录音）。 */
    private val _lastCalibration = MutableStateFlow<VoiceAutoCalibrator.Result?>(null)
    val lastCalibration: StateFlow<VoiceAutoCalibrator.Result?> = _lastCalibration.asStateFlow()

    /** 本次校准时的当前模型（审查 E02：换模型后不沿用旧模型算出的半音数）。 */
    @Volatile private var lastCalibrationRoleId: String? = null

    fun recordCalibration(result: VoiceAutoCalibrator.Result) {
        lastCalibrationRoleId = _currentRoleId.value
        _lastCalibration.value = result
    }

    /** 【声学 C1】个人声纹档案：只存统计量（一行数字），不存录音；可随时删除。 */
    private val _voiceProfile = MutableStateFlow(
        com.rvc.app.audio.VoiceProfile.decode(core.prefs.getString(com.rvc.app.audio.VoiceProfile.PREF_KEY, null)),
    )
    val voiceProfile: StateFlow<com.rvc.app.audio.VoiceProfile?> = _voiceProfile.asStateFlow()

    fun saveVoiceProfile(profile: com.rvc.app.audio.VoiceProfile) {
        core.prefs.edit().putString(com.rvc.app.audio.VoiceProfile.PREF_KEY, profile.encode()).apply()
        _voiceProfile.value = profile
        updateRangeSession()
    }

    fun clearVoiceProfile() {
        core.prefs.edit().remove(com.rvc.app.audio.VoiceProfile.PREF_KEY).apply()
        _voiceProfile.value = null
        _lastCalibration.value = null
        updateRangeSession()
    }

    /** 当前角色的参考音高（角色档案或目录提示），没有时为 null。 */
    fun currentRoleRefF0(): Float? = roleRefF0(_currentRoleId.value)

    private fun currentRoleDir(): File? = _currentRoleId.value?.let { mid -> _roles.value.firstOrNull { it.modelId == mid }?.dir }

    /** 只认给现在这个模型定的；换过模型的旧数不算。 */
    private fun roleRefF0(mid: String?): Float? = reference(mid).usable(weightsOf(mid))

    private fun reference(mid: String?): RoleReferenceStore.Reference =
        _roles.value.firstOrNull { it.modelId == mid }?.let { RoleReferenceStore.read(it.dir) } ?: RoleReferenceStore.Reference()

    private fun weightsOf(mid: String?): Set<String> = _roles.value.firstOrNull { it.modelId == mid }?.weights.orEmpty()

    /** 【声学 C2】当前模型的声学名片类别（按模型库标签）。 */
    private fun modelKind(mid: String?, tagsOverride: Set<String>? = null): com.rvc.app.audio.ModelVoiceCard.Kind =
        com.rvc.app.audio.ModelVoiceCard.kindOf(RoleTags.normalizeAll(tagsOverride ?: _roleMeta.value[mid]?.tags.orEmpty()))

    /**
     * 【声学 C2】刷新音域软映射配置：用不用、差什么，全由 [com.rvc.app.audio.ComfortZone.of] 决定。
     * T-116 P2-A1：快照标明所属角色，运行中改标签 / 参考音高 / 重建声纹只更新该角色；切模型时随新生成器一起生效。
     */
    private fun updateRangeSession(tagsOverride: Set<String>? = null) {
        val mid = _currentRoleId.value
        val profile = _voiceProfile.value
        val known = reference(mid)
        val weights = weightsOf(mid)
        val ref = known.usable(weights)
        zone = comfortZone(mid, known, tagsOverride)
        // T-107 A1：同一角色的参考音高 / 声纹变了，运行中的 D1 驱动按新快照原子替换（快照没变不动）。
        val range = com.rvc.app.audio.PitchRangeSession.publish(
            currentRoleDir(), zone.config, ref, profile?.encode(), profile?.f0P50, known.digest.takeIf { known.fits(weights) },
        )
        _fit.value = VoiceFit(
            mid, known, weights, zone, range,
            com.rvc.app.audio.PitchAdvice.of(profile?.f0P50, ref).takeIf { pitched(mid) }, pitched(mid),
        )
        tellVitality()
        recipes.turned()
        if (range != null && AppAudioPreview.isRunning()) AppAudioPreview.updateNativeRoleRange(range)
    }

    /** 当前音色的音域映射，[updateRangeSession] 算好留着；重算要读角色目录。 */
    private var zone = com.rvc.app.audio.ComfortZone(com.rvc.app.audio.ComfortZone.Gate.OPTIONAL)

    /** 「我的声音」看的：参考音高是多少、音域用没用上、建议移多少。都是当前这个音色的。 */
    internal class VoiceFit(
        val voice: String?,
        val reference: RoleReferenceStore.Reference,
        val weights: Set<String>,
        val zone: com.rvc.app.audio.ComfortZone,
        /** 最近发给引擎的那一份；引擎用上没有，看回执。 */
        val sent: com.rvc.app.audio.RoleRange?,
        val advice: com.rvc.app.audio.PitchAdvice?,
        val pitched: Boolean,
    )

    private val _fit = MutableStateFlow(VoiceFit(null, RoleReferenceStore.Reference(), emptySet(), zone, null, null, true))
    internal val fit: StateFlow<VoiceFit> = _fit.asStateFlow()

    /** 「按角色音域使用 / 不限制」，每个音色各记各的。 */
    internal fun followZone(on: Boolean) {
        val id = _currentRoleId.value ?: return
        val choice = if (on) com.rvc.app.audio.ZoneChoice.FOLLOW else com.rvc.app.audio.ZoneChoice.FREE
        core.prefs.edit().putString(com.rvc.app.audio.TuningLedger.key(id, com.rvc.app.audio.ZoneChoice.KEY), choice.id).apply()
        updateRangeSession()
    }

    /** 开发者选项里拨了「音域映射总开关」。 */
    internal fun zoneSwitched() = updateRangeSession()

    /** 某个音色的音域映射；实时变声和试衣间都从这里取，听到的才一样。 */
    private fun comfortZone(mid: String?, known: RoleReferenceStore.Reference, tagsOverride: Set<String>? = null): com.rvc.app.audio.ComfortZone =
        com.rvc.app.audio.ComfortZone.of(
            on = core.prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_RANGE_MAP, true),
            choice = com.rvc.app.audio.ZoneChoice.byId(mid?.let { core.prefs.getString(com.rvc.app.audio.TuningLedger.key(it, com.rvc.app.audio.ZoneChoice.KEY), null) }),
            pitched(mid), modelKind(mid, tagsOverride), _voiceProfile.value, known, weightsOf(mid),
        )

    /** T-219：排队测参考音高。只在没有别的正事时动手，不出声；测什么、算不算数见 [com.rvc.app.audio.ReferenceProbe]。 */
    private val references = com.rvc.app.audio.ReferenceDesk(viewModelScope, Dispatchers.IO, object : com.rvc.app.audio.ReferenceLab {
        private val device = com.rvc.app.nativeengine.ReferenceProbeDevice(getApplication())
        override fun free() = mayWarmUp() && !VoicePlazaController.installing() && device.cool()

        // 和后台预热、删音色排同一把锁：测的时候目录不会被人动。
        override fun measure(job: com.rvc.app.audio.ReferenceJob, sweep: com.rvc.app.audio.ReferenceSweep, wanted: () -> Boolean) =
            warmUp.excluding { device.measure(job, sweep, wanted) }

        override fun revision(job: com.rvc.app.audio.ReferenceJob) = RoleReferenceStore.read(job.dir).revision

        override fun save(job: com.rvc.app.audio.ReferenceJob, verdict: com.rvc.app.audio.ReferenceProbe.Verdict, seen: Long) = warmUp.excluding {
            job.dir.isDirectory && RoleReferenceStore.saveProbe(
                job.dir, verdict.toProbe(job.digest), adopt = core.prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_REFERENCE_AUTO, false), seen,
            ) { RoleManager.modelDigests(job.dir).toSet() }
        }
    }) { id -> if (id == _currentRoleId.value) updateRangeSession() }
    internal val referenceProgress = references.progress

    private fun referenceJob(role: RoleInfo): com.rvc.app.audio.ReferenceJob? =
        RoleManager.mainDigest(role.dir)?.takeIf { role.pitched }?.let { com.rvc.app.audio.ReferenceJob(role.modelId, role.dir, it) }

    /** 还没有能用的参考音高、也没测过的，排上。要读音色目录，不在主线程上叫。 */
    private suspend fun measureMissing(voices: List<RoleInfo>) {
        val jobs = voices.mapNotNull { role -> referenceJob(role)?.takeIf { RoleReferenceStore.read(role.dir).wantsProbe(it.digest, role.weights) } }
        withContext(Dispatchers.Main) { for (job in jobs) references.want(job, byUser = false) }
    }

    /** 打开机架时，当前音色真缺参考音高就补测一次。 */
    internal fun measureCurrentIfMissing() {
        val role = _roles.value.firstOrNull { it.modelId == _currentRoleId.value } ?: return
        viewModelScope.launch(Dispatchers.IO) { measureMissing(listOf(role)) }
    }

    /** 用户点的「测一下」「重测」「接着测」。 */
    internal fun measureReference() {
        if (refusePitchless()) return
        val job = _roles.value.firstOrNull { it.modelId == _currentRoleId.value }?.let(::referenceJob)
            ?: run { _notice.value = "这个音色的档案读不出来，重新导入后再测"; return }
        references.want(job, byUser = true)
    }

    /** 用户看过了，就用手机测出来的那个。 */
    internal fun useMeasuredReference() {
        val role = _roles.value.firstOrNull { it.modelId == _currentRoleId.value } ?: return
        changeReference(role) { check(RoleReferenceStore.confirmProbe(role.dir, role.weights)) { "没有能用的结果" } }
    }

    private val referenceSaves = kotlinx.coroutines.sync.Mutex()

    /** 参考音高在后台写，写完让界面和引擎一起换上。按点的次序一个一个写，最后点的算数。 */
    private fun changeReference(role: RoleInfo, change: () -> Unit) {
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val done = referenceSaves.withLock {
                withContext(Dispatchers.IO) { runCatching(change).onFailure { RvcDiagnostics.record("reference write failed: ${it.javaClass.simpleName}") } }
            }
            if (done.isFailure) _notice.value = "参考音高没存上，请再试一次"
            if (role.modelId == _currentRoleId.value) updateRangeSession()
        }
    }

    /** 导入的参考音存好了。 */
    internal fun referenceImported() = updateRangeSession()

    /** 试衣间要穿哪个音色：模型目录，加上选中它时会用的那份音域。 */
    private fun outfitOf(voice: String): com.rvc.app.fitting.Outfit? {
        val dir = _roles.value.firstOrNull { it.modelId == voice }?.dir ?: return null
        val known = reference(voice)
        val range = com.rvc.app.audio.RoleRange(
            com.rvc.app.audio.PitchRangeSession.keyOf(dir), comfortZone(voice, known).config, known.usable(weightsOf(voice)),
            _voiceProfile.value?.encode(), speakerHz = _voiceProfile.value?.f0P50,
        )
        return com.rvc.app.fitting.Outfit(dir, range, rack.rackOf(rackVoice(voice)))
    }

    /** 试衣间的音色架。起步的那一套和 [restoreParams] 选中音色时同一个次序。 */
    private inner class FittingRoomShelf : com.rvc.app.fitting.FittingShelf {
        override fun startingLook(voice: String, sampleHz: Float?): com.rvc.app.fitting.Look {
            fun saved(name: String) = paramPrefKey(voice, name)?.let { core.prefs.getString(it, null) }
            val kind = modelKind(voice)
            val card = com.rvc.app.audio.ModelVoiceCard.defaults(kind)
            val preset = PresetStore.resolve(getApplication(), voice, _roles.value.firstOrNull { it.modelId == voice }?.name)
            val protect = if (preset.source == "user" || kind == com.rvc.app.audio.ModelVoiceCard.Kind.GENERIC) preset.prot else card.protect
            val kept = ledger.load(voice, rackVoice(voice).weights)
            val pitch = com.rvc.app.fitting.FittingPolicy.startingPitch(
                saved("key")?.let(VoiceParamText::parseKey), picked(voice), preset, matchingPitch(voice, null), matchingPitch(voice, sampleHz),
            )
            return com.rvc.app.fitting.Look.of(
                voice, pitch,
                formant = kept.formant,
                index = VoiceParamText.parse(saved(VoiceParamText.INDEX_RATE_KEY), card.indexRate),
                protect = VoiceParamText.parse(saved("prot"), protect),
                rms = VoiceParamText.parse(saved(VoiceParamText.RMS_MIX_KEY), card.rmsMix),
                vitality = kept.vitality, formantExact = kept.exact,
            )
        }

        /** 有声纹就按声纹算，它听你说过更多话；没有才用样本的音高。没有音高的模型移调不起作用，不给。 */
        override fun matchingPitch(voice: String, sampleHz: Float?): Int? {
            val ref = roleRefF0(voice)?.takeIf { pitched(voice) }
            return com.rvc.app.audio.ModelVoiceCard.autoPitch(_voiceProfile.value, ref) ?: com.rvc.app.audio.ModelVoiceCard.pitchTo(sampleHz, ref)
        }
    }

    /** 试衣间里挑中了：换成这个音色，这一套调法也记成它自己的。 */
    internal fun adopt(look: com.rvc.app.fitting.Look) {
        val live = AppAudioPreview.isRunning()
        if (_currentRoleId.value != look.voice) setCurrentRole(look.voice)
        // 没换成的话，原因 setCurrentRole 已经说了。
        if (_currentRoleId.value != look.voice) return
        // 试衣间里听到的没有 AI 另外调的那几处，穿走的也没有。
        voicePro = com.rvc.app.audio.VoicePro.NONE
        _debugKey.value = look.pitch.toString()
        markPicked(look.voice)
        _debugFormant.value = VoiceParamText.formant(look.formant)
        _debugIdx.value = VoiceParamText.format(look.index)
        _debugProt.value = VoiceParamText.format(look.protect)
        _debugRms.value = VoiceParamText.format(look.rms)
        persistParams()
        onVoiceParamsChanged()
        // 变声中换音色，一开口就听到了；换不成时 setCurrentRole 有话要说，别盖掉它。
        if (live) return
        val name = _roles.value.firstOrNull { it.modelId == look.voice }?.name.orEmpty()
        _notice.value = "已切换到「${voiceDisplayName(name)}」，音调和参数也记住了"
    }

    /**
     * 声纹标定卡的目标音域胶囊（萝莉 / 女声 / 少年 / 磁性男）。旧版只改了面板里的标定目标，不写引擎移调；
     * 模型又没有参考音时，名片一直提示「导入参考音后可自动移调」，用户以为点了就生效。
     * 现在：有个人声纹就立刻按「你的音高中位 → 目标」写入移调（98Hz → 210Hz = +13）；当前模型没有真实参考音时，
     * 把目标记成「目标音域估算」参考（不覆盖目录给的或用户提取的参考音），名片、切模型自动移调与音域映射随之生效。
     */
    fun applyTargetRange(targetHz: Float) {
        if (!targetHz.isFinite() || targetHz !in 70f..500f || refusePitchless()) return
        val mid = _currentRoleId.value
        val profile = _voiceProfile.value
        val pitch = com.rvc.app.audio.ModelVoiceCard.autoPitch(profile, targetHz)
        if (profile != null && pitch != null) {
            setDebugKey(pitch.toString())
            val signed = if (pitch > 0) "+$pitch" else "$pitch"
            // 跨性别大移调：检索 / 保护 / 包络一并落到甜点（全音域模型保留它更强的保护）。
            if (kotlin.math.abs(pitch) >= com.rvc.app.audio.ModelVoiceCard.CROSS_GENDER_SHIFT) {
                val cross = com.rvc.app.audio.ModelVoiceCard.CROSS_GENDER
                val prot = if (modelKind(mid) == com.rvc.app.audio.ModelVoiceCard.Kind.FULL_RANGE) {
                    com.rvc.app.audio.ModelVoiceCard.defaults(com.rvc.app.audio.ModelVoiceCard.Kind.FULL_RANGE).protect
                } else cross.protect
                setDebugIdx(VoiceParamText.format(cross.indexRate))
                setDebugProt(VoiceParamText.format(prot))
                setDebugRms(VoiceParamText.format(cross.rmsMix))
            }
            _notice.value = "已移调 $signed 半音，对准 ${"%.0f".format(targetHz)} Hz"
        } else {
            _notice.value = "先到「机架 → 我的声音」录一次音高，才能按它移调"
        }
        // 已经有更可信的参考音高就只移调，不动它；盖不盖得过由 [RoleReferenceStore] 说了算。
        _roles.value.firstOrNull { it.modelId == mid }?.let { role ->
            changeReference(role) {
                RoleReferenceStore.saveHint(
                    role.dir, targetHz, RoleReferenceStore.Source.TARGET, RoleReferenceProfiler.TARGET_ESTIMATE_LABEL, RoleManager.modelDigests(role.dir),
                )
            }
        }
    }

    private fun pitched(mid: String?): Boolean = _roles.value.firstOrNull { it.modelId == mid }?.pitched != false

    /** T-133：当前模型没有音高时，只为移调的一键操作不假装生效，说明原因。 */
    private fun refusePitchless(): Boolean {
        if (pitched(_currentRoleId.value)) return false
        _notice.value = "这个音色不能移调，语调由它自己决定"
        return true
    }

    /** T-219：「采用建议」：音调和共振峰一起换成 [com.rvc.app.audio.PitchAdvice] 说的，别的不动。 */
    fun applyProfileFitToCurrentModel() {
        if (refusePitchless()) return
        val id = _currentRoleId.value ?: return
        if (_voiceProfile.value == null) { _notice.value = "先录一次我的音高"; return }
        val advice = _fit.value.advice ?: run { _notice.value = "这个音色还没有参考音高，先测一下或导入参考音"; return }
        if (!advice.reachable) { _notice.value = advice.note; return }
        _vitalityPlain.value = false
        show(advice.on(currentTuning()))
        markPicked(id)
        persistParams()
        onVoiceParamsChanged()
        _notice.value = "已用上建议：音调 ${BusHomeCopy.signed(advice.pitch)} 半音，共振峰 ${BusHomeCopy.signedHundredths(advice.formant)}"
    }

    /** 开发者选项里的「共振峰自动补偿」。 */
    internal val autoFormant: Boolean get() = core.prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_FORMANT_SHIFT, false)

    /** 点「采用建议」会把活力档自己的共振峰换掉。 */
    internal fun adviceTakesOver(): Boolean {
        val id = _currentRoleId.value ?: return false
        val worn = ledger.worn(id) ?: return false
        return com.rvc.app.audio.TuningWorn.close(worn.worn.formant, params().formantShift) && worn.worn.formantExact == formantExact
    }

    /** 机架页「场景预设」卡：点一下一步到位（纯机架预设只写机架；场景预设连同声纹移调一起写）。 */
    fun applyScenePreset(preset: EchidnaRackPresets.Preset) {
        // 从「全部」里点它和拨开关是一回事：同样先记下原来的样子。
        if (preset.id == EchidnaRackPresets.Id.CLEAR) return rack.clear(true)
        when (RackGuidePolicy.applyFor(preset)) {
            RackGuidePolicy.Apply.RACK_ONLY -> applyRackPreset(preset)
            RackGuidePolicy.Apply.RACK_AND_VOICE -> applyGuideScene(preset)
        }
    }

    /**
     * 【声学 B4】场景预设的「一步套用」：场景机架参数 + 推荐检索 / 保护 / 包络 + 移调（校准值夹进场景范围）。
     * 用户点预设才执行；返回实际生效的移调。「不移调」场景保留用户当前移调。
     */
    fun applyGuideScene(scene: EchidnaRackPresets.Preset): Int? {
        val hint = scene.voice ?: return null
        if (RackGuidePolicy.keepsPitch(hint)) {
            applyRackPreset(scene)
            applyVoiceHint(hint)
            _notice.value = RackGuidePolicy.explainKeptPitch(scene)
            return _debugKey.value.toIntOrNull() ?: 0
        }
        if (!pitched(_currentRoleId.value)) {
            applyRackPreset(scene)
            applyVoiceHint(hint)
            _notice.value = RackGuidePolicy.explainPitchless(scene)
            return null
        }
        val calibration = _lastCalibration.value?.takeIf { it.voicedFrames > 0 }
        // 【声学 C1】本次没录但有保存的声纹档案：用档案音高中位对准当前角色的参考音高。
        val profile = _voiceProfile.value
        val roleF0 = currentRoleRefF0()
        val calibratedPitch = RackGuidePolicy.calibratedPitch(
            planPitch = calibration?.plans?.firstOrNull()?.pitchShift,
            calibrationMedianHz = calibration?.medianF0,
            calibratedForCurrentRole = calibration != null && lastCalibrationRoleId == _currentRoleId.value,
            profileMedianHz = profile?.f0P50,
            roleRefHz = roleF0,
        )
        val pitch = RackGuidePolicy.pitchFor(hint, calibratedPitch)
        applyRackPreset(scene)
        applyVoiceHint(hint)
        setDebugKey(pitch.toString())
        _notice.value = RackGuidePolicy.explain(scene, pitch, calibratedPitch)
        return pitch
    }

    /** 遥测用：机架里已打开的模块（链路顺序）。只在非实时线程调用。 */
    private fun rackTelemetryModules(): List<String> = rack.view.value.rack.let {
        com.rvc.app.nativeengine.RackTelemetryLabel.modules(it.highpassOn || it.captureHz > 0f, it.gateOn, it.eqOn, it.compOn, it.reverbOn)
    }

    // 实测延迟(prefs 持久化,杀后台不丢)
    private val _latencyMs = MutableStateFlow<String?>(null)
    val latencyMs: StateFlow<String?> = _latencyMs.asStateFlow()

    fun setDebugProfile(v: Boolean) { _debugProfile.value = v }

    // 【C4 / 路由保护】注入防断流底噪（-60 dBFS 粉噪，持久化到 prefs，默认关）
    private val _injectComfort = MutableStateFlow(false)
    val injectComfort: StateFlow<Boolean> = _injectComfort.asStateFlow()
    /** 恢复即时生效的声学实验开关。播放端限幅、三次插值、C++ 热路径已经定下来，用各自的默认值（T-231）。 */
    private fun restoreAcousticTuning() {
        // T-134：辅音与呼吸用真声是实验，默认关。
        com.rvc.app.nativeengine.UvbBlend.enabled =
            core.prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_UVB, false)
    }

    private fun restoreInjectComfort() {
        val on = core.prefs.getBoolean("inject_comfort", false)
        _injectComfort.value = on
        VirtualMicEngine.comfortNoiseEnabled = on
    }
    fun setInjectComfort(v: Boolean) {
        if (_injectMode.value == InjectMode.SHIZUKU) return
        _injectComfort.value = v
        VirtualMicEngine.comfortNoiseEnabled = v
        core.prefs.edit().putBoolean("inject_comfort", v).apply()
    }

    // ---------- v0.2.8 模型预设 UI 用的读写助手 ----------
    /** 让 UI 能主动显示一条提示（不触发参数变更）。 */
    fun showNotice(msg: String) { _notice.value = msg }

    /** 当前参数值（UI 写预设时读，避免直接暴露 StateFlow）。 */
    fun paramsKey(): Int = params().pitchShift.roundToInt()
    fun paramsRms(): Float = params().rmsMix
    fun paramsIdx(): Float = params().indexRate
    fun paramsProt(): Float = params().protect

    /** 手上调的是整半音：AI 加的零头不留在后面。 */
    fun setDebugKey(v: String) { _debugKey.value = v; voicePro = voicePro.copy(cents = 0); _currentRoleId.value?.let(::markPicked); persistParams(); onVoiceParamsChanged() }

    /** 这个音色的音调是不是亲手定过的。 */
    private fun picked(voice: String): Boolean = paramPrefKey(voice, "picked")?.let { core.prefs.getBoolean(it, false) } == true

    private fun markPicked(voice: String) {
        paramPrefKey(voice, "picked")?.let { core.prefs.edit().putBoolean(it, true).apply() }
        _pitchPicks.update { it + 1 }
    }

    /** 亲手定过几次音调。首页拿它知道该不该收起那句提醒，见 [pitchPicked]。 */
    private val _pitchPicks = MutableStateFlow(0)
    val pitchPicks: StateFlow<Int> = _pitchPicks.asStateFlow()
    fun pitchPicked(voice: String): Boolean = picked(voice)

    /** 这个音色是男声还是女声。要读参考音的记录，不在主线程上叫。 */
    internal fun voiceKind(role: RoleInfo): QuickPitch.Voice =
        QuickPitch.voice(_roleMeta.value[role.modelId]?.tags.orEmpty(), role.name, roleRefF0(role.modelId))

    fun setDebugRms(v: String) { _debugRms.value = v; persistParams(); onVoiceParamsChanged() }
    fun setDebugIdx(v: String) { _debugIdx.value = v; persistParams(); onVoiceParamsChanged() }
    fun setDebugProt(v: String) { _debugProt.value = v; persistParams(); onVoiceParamsChanged() }
    fun setDebugFormant(v: String) { _debugFormant.value = v; persistParams(); onVoiceParamsChanged() }

    /** 各项恢复统一默认值（模型库“恢复默认”按钮）。 */
    fun resetVoiceParams() {
        // T-217：先把活力档撤掉，机架也跟着回去，再把各项归到默认。
        vitality.close()
        formantExact = false
        voicePro = com.rvc.app.audio.VoicePro.NONE
        _debugKey.value = VoiceParamText.format(com.rvc.app.nativeengine.VoiceParamDefaults.PITCH, 0)
        _debugRms.value = VoiceParamText.format(com.rvc.app.nativeengine.VoiceParamDefaults.RMS_MIX)
        _debugIdx.value = VoiceParamText.format(com.rvc.app.nativeengine.VoiceParamDefaults.INDEX_RATE)
        _debugProt.value = VoiceParamText.format(com.rvc.app.nativeengine.VoiceParamDefaults.PROTECT)
        _debugFormant.value = VoiceParamText.formant(com.rvc.app.nativeengine.VoiceParamDefaults.FORMANT)
        persistParams()
        onVoiceParamsChanged()
    }
    fun setDebugF0(v: String) { _debugF0.value = v; onParamsChanged() }
    fun setDebugBrightness(v: Int) { _debugBrightness.value = v; onParamsChanged() }

    // ============================================================
    // 【v223.3 / P4】参数按模型持久化
    //
    // 之前 key/rms/idx/prot 只活在 StateFlow 里，进程一重启就回默认，
    // 用户每调一次都要重调（真机反馈过）。这里按当前模型 id 分键存：
    //   rvc_par_<modelId>_key / _rmsmix / _idxrate / _prot / _formant（P2-13 起 rms/idx 改用新键）
    // 只读写 prefs，不改任何推理路径；模型切换时先存旧的、再载新的。
    // ============================================================
    private fun paramPrefKey(modelId: String?, name: String): String? {
        val mid = modelId ?: return null
        return "rvc_par_${mid}_$name"
    }

    /** 把当前各项写回当前模型的 prefs。[rack] = 机架接着要换成什么，和参数记在同一次提交里。 */
    private fun persistParams(rack: com.rvc.app.audio.RackMove = com.rvc.app.audio.RackMove.Keep) {
        tellVitality()
        val mid = _currentRoleId.value ?: return
        val e = core.prefs.edit()
        // T-219：关着「为此音色记住」用上的配方，整套只用到关掉应用，手机里原来那几项不动。
        if (ledger.trial(mid) == null) {
            paramPrefKey(mid, "key")?.let { e.putString(it, _debugKey.value) }
            // rms/idx 此前从未真正进入引擎，旧键里的值不能代表用户听到过的效果；
            // P2-13 起改存新键，避免升级后静默改变既有听感。
            paramPrefKey(mid, VoiceParamText.RMS_MIX_KEY)?.let { e.putString(it, _debugRms.value) }
            paramPrefKey(mid, VoiceParamText.INDEX_RATE_KEY)?.let { e.putString(it, _debugIdx.value) }
            paramPrefKey(mid, "prot")?.let { e.putString(it, _debugProt.value) }
        }
        // 共振峰、它的补偿方式、活力和「套着哪一套」归账本存。
        ledger.save(e, mid, currentTuning(), rack)
        e.apply()
    }

    /** T-235：[id] 现在是哪一整套。没在用的照选中它时会有的样子算，次序和 [restoreParams] 一样；只读，不换过去。 */
    internal fun tuningOf(id: String): com.rvc.app.audio.Tuning {
        if (id == _currentRoleId.value) return currentTuning()
        fun saved(name: String) = paramPrefKey(id, name)?.let { core.prefs.getString(it, null) }
        val trial = ledger.trial(id)
        val kept = ledger.load(id, rackVoice(id).weights)
        val kind = modelKind(id)
        val card = com.rvc.app.audio.ModelVoiceCard.defaults(kind)
        val pitch = trial?.pitch ?: saved("key")?.let(VoiceParamText::parseKey)
        val protect = trial?.protect ?: saved("prot")?.let { VoiceParamText.parse(it, card.protect) }
        // 两样都没手动定过，才照预设、个人声纹和名片来。
        val preset = if (pitch == null && protect == null) PresetStore.resolve(getApplication(), id, _roles.value.firstOrNull { it.modelId == id }?.name) else null
        val byVoice = if (preset == null || preset.source == "user" || !pitched(id)) null else com.rvc.app.audio.ModelVoiceCard.autoPitch(_voiceProfile.value, roleRefF0(id))
        return com.rvc.app.audio.Tuning(
            pitch ?: byVoice ?: preset?.key ?: 0,
            trial?.index ?: VoiceParamText.parse(saved(VoiceParamText.INDEX_RATE_KEY), card.indexRate),
            protect ?: preset?.takeIf { it.source == "user" || kind == com.rvc.app.audio.ModelVoiceCard.Kind.GENERIC }?.prot ?: card.protect,
            trial?.rms ?: VoiceParamText.parse(saved(VoiceParamText.RMS_MIX_KEY), card.rmsMix),
            kept.formant, rack.rackOf(rackVoice(id), due = if (rackVoice(id).weights == null) null else ledger.due(id)), formantExact = kept.exact, vitality = kept.vitality,
            pro = kept.pro,
        )
    }

    /** T-235：[id] 现在是 [now]，关掉免夹嗓以后该是什么样。只算，不关。 */
    internal fun bareOf(id: String, now: com.rvc.app.audio.Tuning): com.rvc.app.audio.Tuning =
        (ledger.worn(id)?.without(now, null)?.tuning ?: now).calm()

    /**
     * T-235：把 [id] 整套换成 [t]，它此刻用不用着都行；每一项都算亲手定的。返回没换成的原因。
     * 和配方走同一本账：参数和「机架该换成什么」一次写进偏好，写到一半被杀下次会补齐。
     */
    internal fun wearOn(id: String, t: com.rvc.app.audio.Tuning): String? {
        if (_roles.value.none { it.modelId == id }) return "没有这个音色"
        if (id == _currentRoleId.value) return wearHere(id, t)
        val voice = rackVoice(id)
        if (voice.weights.isNullOrEmpty()) return "这个音色的清单里没有模型摘要，只能在用着它的时候调"
        val lasting = rack.lasting(id)
        ledger.adopt(id, t, lasting)
        val e = core.prefs.edit()
        if (lasting) {
            paramPrefKey(id, "key")?.let { e.putString(it, (t.pitch ?: 0).toString()) }
            paramPrefKey(id, VoiceParamText.RMS_MIX_KEY)?.let { e.putString(it, VoiceParamText.format(t.rms)) }
            paramPrefKey(id, VoiceParamText.INDEX_RATE_KEY)?.let { e.putString(it, VoiceParamText.format(t.index)) }
            paramPrefKey(id, "prot")?.let { e.putString(it, VoiceParamText.format(t.protect)) }
        }
        ledger.save(e, id, t, if (lasting) com.rvc.app.audio.RackMove.Wear(t.rack) else com.rvc.app.audio.RackMove.Keep)
        e.apply()
        markPicked(id)
        rack.leave(voice, t.rack)
        micBack(t)
        return null
    }

    private fun wearHere(id: String, t: com.rvc.app.audio.Tuning): String? {
        ledger.adopt(id, t, tuningBody.lasting)
        markPicked(id)
        tuningBody.wear(t, com.rvc.app.audio.RackMove.Wear(t.rack))
        micBack(t)
        return null
    }

    /** 整套换机架不动麦克风那一头（所有音色共用）；要回到 [t] 那时的样子，这一头也得回去。 */
    private fun micBack(t: com.rvc.app.audio.Tuning) {
        if (rack.rack.withMicOf(t.rack) != rack.rack) rack.edit { it.withMicOf(t.rack) }
    }

    /** T-235：拿 [id] 用 [t] 转一段声音要的全部东西；之后界面上怎么动都不影响它。 */
    internal fun orderOf(id: String, t: com.rvc.app.audio.Tuning, denoise: DenoiseLevel?): com.rvc.app.mcp.PhoneOrder? {
        val role = _roles.value.firstOrNull { it.modelId == id } ?: return null
        val outfit = outfitOf(id) ?: return null
        return com.rvc.app.mcp.PhoneOrder(
            voiceDisplayName(role.name), outfit.dir,
            com.rvc.app.nativeengine.LiveVoiceParams.clamped(
                pitchShift = t.tone, indexRate = t.index, rmsMix = t.rms, protect = t.protect, formantShift = t.formant,
                vitality = t.vitality ?: 0, formantExact = t.formantExact, prosody = t.pro.prosody, pitchBy = t.pro.pitchBy,
            ),
            t.rack, outfit.range, denoise ?: core.denoiseLevel(),
        )
    }

    /**
     * 从指定模型的 prefs 载入各项；首次选中（无手动记录）时按
     * PresetStore.resolve(user > auto > filename > builtin) 载入预设，
     * 自动识别如 `胡桃_p+12`、`御姐_-4st` 等文件名变调标签。
     */
    private fun restoreParams(mid: String?) {
        if (mid == null) return
        val p = core.prefs
        val trial = ledger.trial(mid)
        val savedKey = trial?.pitch?.toString() ?: paramPrefKey(mid, "key")?.let { p.getString(it, null) }
        val savedRms = trial?.rms?.let(VoiceParamText::format) ?: paramPrefKey(mid, VoiceParamText.RMS_MIX_KEY)?.let { p.getString(it, null) }
        val savedIdx = trial?.index?.let(VoiceParamText::format) ?: paramPrefKey(mid, VoiceParamText.INDEX_RATE_KEY)?.let { p.getString(it, null) }
        val savedProt = trial?.protect?.let(VoiceParamText::format) ?: paramPrefKey(mid, "prot")?.let { p.getString(it, null) }
        // 共振峰只认手动记录：预设与名片都不替用户改声道粗细。
        // T-217：和活力、补偿方式一起从账本里拿；没有记录就是 0，不沿用上一个音色的。
        val kept = ledger.load(mid, rackVoice(mid).weights)
        _debugFormant.value = VoiceParamText.formant(kept.formant)
        formantExact = kept.exact
        _vitality.value = kept.vitality
        voicePro = kept.pro
        _vitalityPlain.value = false
        if (rackVoice(mid).weights != null) ledger.unfinished(mid)?.let(::moveRack)
        // 检索率与包络只认新键；没有新键时用模型声学名片的默认值（通用模型与此前一致：0.30 / 1.00）。
        // 【声学 C2】角色模型高还原、全音域模型高自然替身，见 ModelVoiceCard；只填没有手动记录的项。
        val kind = modelKind(mid)
        val card = com.rvc.app.audio.ModelVoiceCard.defaults(kind)
        _debugRms.value = savedRms ?: VoiceParamText.format(card.rmsMix)
        _debugIdx.value = savedIdx ?: VoiceParamText.format(card.indexRate)
        if (savedKey != null || savedProt != null) {
            savedKey?.let { _debugKey.value = it }
            savedProt?.let { _debugProt.value = it }
            updateRangeSession()
            return
        }
        val displayName = _roles.value.firstOrNull { it.modelId == mid }?.name
        val preset = PresetStore.resolve(getApplication(), mid, displayName)
        // 【声学 C2】自动移调：用户手动预设 > 个人声纹对准模型参考音高 > 其他预设 / 文件名提示。
        // T-133：没有音高的模型不能移调，不报「已自动移调」。
        val pitched = pitched(mid)
        val auto = if (preset.source == "user") null else com.rvc.app.audio.ModelVoiceCard.autoPitch(_voiceProfile.value, roleRefF0(mid)).takeIf { pitched }
        _debugKey.value = (auto ?: preset.key).toString()
        _debugProt.value = VoiceParamText.format(
            if (preset.source == "user" || kind == com.rvc.app.audio.ModelVoiceCard.Kind.GENERIC) preset.prot else card.protect,
        )
        if (auto != null) {
            val sign = if (auto >= 0) "+" else ""
            _notice.value = "已按你的声音自动移调 ${sign}${auto} 半音"
        } else if (preset.source == "filename" && pitched) {
            val sign = if (preset.key >= 0) "+" else ""
            _notice.value = "已按音色名里写的移调 ${sign}${preset.key} 半音"
        }
        updateRangeSession()
    }

    /**
     * 变调 / 音量包络 / 检索率 / 辅音保护 / 共振峰：运行中直接把新快照交给原生引擎，下一块生效，
     * 不再停止试听（PR-D2a / P2-13）。
     */
    private fun onVoiceParamsChanged() {
        if (!AppAudioPreview.isRunning()) return
        val p = params()
        AppAudioPreview.updateLiveParams(currentRoleDir(), if (_vitalityPlain.value) p.copy(vitality = 0, prosody = com.rvc.app.audio.Prosody.PLAIN) else p)
    }

    // 音高算法 / 亮度仍需重建管线：运行中自动停止，提示重新开启。
    private fun onParamsChanged() {
        if (!AppAudioPreview.isRunning()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { AppAudioPreview.stop() }
            _halActive.value = false
            _notice.value = "参数已修改，请重新开启变声"
        }
    }

    override fun onCleared() {
        offlineCancelFlag.set(true)
        fitting.close()
        RvcAudioService.stopEverythingAsync(getApplication())
        super.onCleared()
    }

    /** 调试页打开时:恢复上次**真正的端到端**延迟（M2 回环测量的结果）。
     *
     * 【v223.3 / M3】只读 `latency_e2e_ms`。旧的 `latency_measured_ms` 存的
     * 是"每块处理耗时"，不是端到端，若继续读会在"端到端延迟"标题下
     * 显示一个偏小的数（真机实测 964 ms 会被当成总延迟，实际远大于此）。
     * 因此这里不再回退到旧键；没有端到端测量就显示 "—"。 */
    fun refreshLatency() {
        _latencyMs.value = core.prefs.getString("latency_e2e_ms", null)
    }

    // F0 提取器加载去重(fcpe/rmvpe/gf_ref)
    private val f0Loading = mutableMapOf<String, Boolean>()
    private val f0Loaded = mutableMapOf<String, Boolean>()

    fun ensureF0(m: String) {
        debugLog("UNSUPPORTED: F0 preloader '$m' belonged to Python/Chaquopy; native engine loads its selected F0 path at start")
    }

    /** 解析调试参数面板(非法输入回默认值)。 */
    private fun params(): com.rvc.app.nativeengine.LiveVoiceParams = com.rvc.app.nativeengine.LiveVoiceParams.clamped(
        pitchShift = VoiceParamText.parseKey(_debugKey.value) + voicePro.cents / 100f,
        indexRate = VoiceParamText.parse(_debugIdx.value, com.rvc.app.nativeengine.VoiceParamDefaults.INDEX_RATE),
        rmsMix = VoiceParamText.parse(_debugRms.value, com.rvc.app.nativeengine.VoiceParamDefaults.RMS_MIX),
        protect = VoiceParamText.parse(_debugProt.value, com.rvc.app.nativeengine.VoiceParamDefaults.PROTECT),
        formantShift = VoiceParamText.parse(_debugFormant.value, com.rvc.app.nativeengine.VoiceParamDefaults.FORMANT),
        vitality = _vitality.value,
        formantExact = formantExact,
        prosody = voicePro.prosody,
        pitchBy = voicePro.pitchBy,
    )

    private fun runPy(tag: String, resTag: String, block: () -> String) {
        debugLog("$resTag: UNSUPPORTED — $tag used the retired Python/Chaquopy runtime")
    }

    /** 设备兼容性检测(调试页版,结果进日志流)。 */
    fun runDeviceCheckDebug() {
        debugLog("① 设备兼容性检测…")
        viewModelScope.launch {
            val guard = withContext(Dispatchers.IO) { DeviceGuard.evaluate() }
            debugLog("检测结果: tier=${guard.tier} root=${guard.rootType} " +
                "kernel_official=${guard.checks[1].pass} audio_primary=${guard.checks[2].pass} sdk=${guard.checks[3].detail}")
            debugLog("内核: ${guard.kernelVersion.take(120)}")
        }
    }

    /** QNN/HTP 探针:在 App 进程内验证 ORT 1.22 的 QNN EP 能否真正接管 HTP。 */
    fun runQnnProbe() {
        debugLog("QNN 探针: 加载 libQnnHtp.so + 编译 hutao.onnx…")
        viewModelScope.launch {
            try {
                val r = withContext(Dispatchers.IO) {
                    OrtQnnProbe.probe(
                        File(android.os.Environment.getExternalStorageDirectory(), "models/胡桃"),
                        core.nativeLibDir(),
                    )
                }
                debugLog("QNN ok=${r.ok} ${r.message}")
                if (r.htpLoaded.isNotEmpty()) debugLog("已加载: ${r.htpLoaded.joinToString()}")
                if (r.runsMs.isNotEmpty()) {
                    val avg = r.runsMs.average().toLong()
                    debugLog("HTP 推理均值 ${avg}ms / 0.64s 音频（CPU 基线约 1068ms）")
                }
            } catch (e: Throwable) {
                debugLog("QNN 探针异常: $e")
            }
        }
    }

    /** 3 模型全检。 */
    fun runAllModels() = runPy("3 模型全检", "RESULT_ALL") { "UNSUPPORTED: Python/Chaquopy was removed in M3" }

    /** 全链路自检。 */
    fun runFullChain() = runPy("全链路", "RESULT_FULL") { "UNSUPPORTED: Python/Chaquopy was removed in M3" }

    /** ② 拆分测速(z_producer + dec_short 滑窗)。 */
    fun runRoute2() = runPy("② 拆分测速", "RESULT_ROUTE2") { "UNSUPPORTED: Python/Chaquopy was removed in M3" }

    /** iSTFT dec 块级流式自测。 */
    fun runRoute2Istft() = runPy("iSTFT 拆分测速", "RESULT_ROUTE2_ISTFT") { "UNSUPPORTED: Python/Chaquopy was removed in M3" }

    /** M2 内存链路验证(process_audio vs PC 参考)。 */
    fun runLiveIo() = runPy("内存链路验证", "RESULT_LIVE") { "UNSUPPORTED: Python/Chaquopy was removed in M3" }

    fun runSim() {
        debugLog("UNSUPPORTED: M2 Python simulation path was retired; run the native engine with a stream-qdq role instead")
    }

    /** Legacy Python live-record/process/play diagnostic is unavailable after M3. */
    fun runLive() {
        debugLog("UNSUPPORTED: M2 Python live diagnostic was retired; use the native 48kHz preview path")
    }

    /** T-142：上次量的结果留着，换手机、换系统版本之前都差不多。 */
    fun loadLatencyReading() {
        if (_latencyMeter.value.reading != null) return
        val saved = LoopReading.restore(core.prefs.getString(LoopReading.KEY, null)) ?: return
        _latencyMeter.update { it.copy(reading = it.reading ?: saved) }
    }

    /** T-142：外放半秒提示音、用麦克风听回来，量手机本身的延迟。约三秒，期间开不了变声。 */
    fun measureLatency() {
        if (_latencyMeter.value.measuring) return
        _latencyMeter.update { it.copy(measuring = true, refusal = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { LoopbackDevice.measure(getApplication(), core) }
            when (result) {
                is LoopResult.Measured -> {
                    core.prefs.edit().putString(LoopReading.KEY, result.reading.save()).apply()
                    _latencyMeter.update { it.copy(measuring = false, reading = result.reading) }
                }
                is LoopResult.Refused -> _latencyMeter.update { it.copy(measuring = false, refusal = result.detail ?: result.why.words) }
            }
        }
    }

    private val _g0 = MutableStateFlow(com.rvc.app.nativeengine.G0Ui())
    internal val g0: StateFlow<com.rvc.app.nativeengine.G0Ui> = _g0.asStateFlow()

    /** T-187：上次的测速结果留着，重开应用也看得到。 */
    fun loadG0() {
        if (_g0.value.running || _g0.value.lines.isNotEmpty()) return
        viewModelScope.launch {
            val lines = withContext(Dispatchers.IO) { com.rvc.app.nativeengine.G0Result.headline(com.rvc.app.nativeengine.G0Bench.saved(core.filesDir)) }
            _g0.update { if (it.lines.isEmpty()) it.copy(lines = lines) else it }
        }
    }

    /** T-187：拿当前音色测一次声码器。期间开不了变声，不改任何设置。 */
    fun runG0() {
        if (_g0.value.running) return
        val dir = currentRoleDir()
        if (dir == null) { _g0.update { it.copy(refusal = "先选一个音色") }; return }
        _g0.update { it.copy(running = true, step = "正在准备…", refusal = null) }
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                com.rvc.app.nativeengine.G0Bench.run(getApplication(), dir) { step -> _g0.update { it.copy(step = step) } }
            }
            _g0.update {
                when (outcome) {
                    is com.rvc.app.nativeengine.G0Outcome.Done -> it.copy(running = false, lines = com.rvc.app.nativeengine.G0Result.headline(outcome.report))
                    is com.rvc.app.nativeengine.G0Outcome.Refused -> it.copy(running = false, refusal = outcome.why)
                }
            }
        }
    }

    /** Native perf snapshot replaces the old synthetic-input Python timing test. */
    fun runLatencyTest() {
        refreshNativePerf()
        _notice.value = AppAudioPreview.nativePerf() ?: "变声没有在运行，暂时没有性能数据"
    }

    /**
     * 【v224 / C2】音频路径分段测量（不需要端到端脉冲）。
     *
     * 只读系统回报的三个量，不注入任何信号、不改音频链路：
     *   · AudioTrack.getBufferSizeInFrames()  输出缓冲帧数 → 当前缓冲深度
     *   · AudioTrack.getUnderrunCount()       欠载次数 → 实时性是否够（B2 的"丢帧"侧证）
     *   · AudioRecord.getBufferSizeInFrames() 采集缓冲帧数
     *   · AudioTrack.getTimestamp()/AudioRecord.getTimestamp() 帧位置 ↔ nanoTime
     *     的映射 → 可反推 HAL 侧已消费到哪一帧。
     *
     * 这是 C1 脉冲回环的**前置**：先确认系统回报的时间戳可用（framePosition 递增、
     * nanoTime 单调），否则 C1 的 Δt 无从解释。
     */
    fun runAudioPathProbe() {
        debugLog("音频路径分段测量（只读系统回报）…")
        viewModelScope.launch {
            val sb = StringBuilder()
            try {
                val h = withContext(Dispatchers.IO) { AppAudioPreview.probeAudioPath() }
                sb.append("采集: rate=").append(h.inRate)
                    .append(" bufFrames=").append(h.inBufFrames)
                    .append(" (").append("%.1f".format(h.inBufFrames * 1000.0 / h.inRate)).append(" ms)")
                    .append(" src=").append(h.inSource).append('\n')
                sb.append("输出: rate=").append(h.outRate)
                    .append(" bufFrames=").append(h.outBufFrames)
                    .append(" (").append("%.1f".format(h.outBufFrames * 1000.0 / h.outRate)).append(" ms)")
                    .append(" underrun=").append(h.underrunCount).append('\n')
                sb.append("输出时间戳: ").append(h.outTsText).append('\n')
                sb.append("采集时间戳: ").append(h.inTsText).append('\n')
                sb.append("-> 仅缓冲部分合计 ").append(
                    "%.1f".format(h.inBufFrames * 1000.0 / h.inRate +
                                  h.outBufFrames * 1000.0 / h.outRate)).append(" ms（不含推理与系统音频路径）")
            } catch (e: Throwable) {
                sb.append("测量失败: ").append(e.toString())
            }
            _audioPath.value = sb.toString()
            debugLog(sb.toString())
        }
    }

    private val _audioPath = MutableStateFlow("未测量（点「音频路径」）")
    val audioPath: StateFlow<String> = _audioPath.asStateFlow()

    // ============================================================
    // 虚拟声卡 / 注入通道
    // ============================================================

    /**
     * 「空选择」时的兼容兜底集合；新配置默认覆盖六类录音源（含 MIC）。
     * 非空的已保存集合仍按用户手动选择读取，不因默认集合变化而覆盖。
     */
    private val FALLBACK_TARGETS: List<VirtualMicEngine.Target> =
        VirtualMicEngine.DEFAULT_TARGETS

    private val _captureSourceName = MutableStateFlow(
        core.prefs.getString("vm_capture_name", "原始麦克风（默认路由）") ?: "原始麦克风（默认路由）"
    )
    val captureSourceName: StateFlow<String> = _captureSourceName.asStateFlow()

    private val _captureDeviceId = MutableStateFlow(core.prefs.getInt("vm_capture_id", -1))
    val captureDeviceId: StateFlow<Int> = _captureDeviceId.asStateFlow()

    private val _injectTargets = MutableStateFlow(
        // 新配置默认覆盖全部 6 类录音源（含 MIC）。
        // 已保存的集合优先使用，保留用户在声卡页手动勾选的偏好。
        (core.prefs.getStringSet("vm_inject_targets", null)
            ?: VirtualMicEngine.DEFAULT_TARGETS.map { it.name }.toSet())
            .mapNotNull { n -> VirtualMicEngine.Target.entries.firstOrNull { it.name == n } }
            .toSet()
    )
    val injectTargets: StateFlow<Set<VirtualMicEngine.Target>> = _injectTargets.asStateFlow()

    private val _injectSourceName = MutableStateFlow(injectTargets.value.joinToString(" + ") {
        it.label.substringBefore("（")
    }.ifBlank { "未选择" })
    val injectSourceName: StateFlow<String> = _injectSourceName.asStateFlow()

    private val _injectRunning = MutableStateFlow(VirtualMicEngine.isRunning())
    val injectRunning: StateFlow<Boolean> = _injectRunning.asStateFlow()

    private val _injectMode = MutableStateFlow(
        runCatching { InjectMode.valueOf(core.prefs.getString("vm_inject_mode", "SHIZUKU") ?: "SHIZUKU") }.getOrDefault(InjectMode.SHIZUKU)
    )
    val injectMode: StateFlow<InjectMode> = _injectMode.asStateFlow()
    fun setInjectMode(mode: InjectMode) {
        if (mode == InjectMode.PRIV_APP || mode == InjectMode.SHM) return
        if (_injectOpening.value) return
        val app = getApplication<Application>()
        if (mode == InjectMode.SHIZUKU && !WhaleShizukuLauncher.shizukuPermitted(app)) {
            WhaleShizukuLauncher.requestShizukuPermission(app) { granted ->
                if (granted) setInjectMode(InjectMode.SHIZUKU) else _notice.value = NEED_SHIZUKU
            }
            return
        }
        val blocked = if (mode == InjectMode.SHIZUKU) WhaleShizukuLauncher.gateBlockedReason(app) else null
        if (blocked != null) { _notice.value = PlainWords.reason(blocked); return }
        injectWatchdog?.cancel()
        injectWatchdog = null
        injectReqSeq.invalidateAll()
        _injectOpening.value = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    VirtualMicEngine.release(app)
                    WhaleShizukuLauncher.resetBackend(app)
                }
                VirtualMicEngine.currentMode = mode
                _injectMode.value = mode
                core.prefs.edit().putString("vm_inject_mode", mode.name).apply()
                _injectRunning.value = false
                _channel.value = ChannelTrack(settled = true)
            } catch (t: Throwable) {
                _notice.value = "切换失败：${PlainWords.why(t)}"
            } finally {
                _injectOpening.value = false
            }
        }
    }

    private val _rootType = MutableStateFlow("检测中")
    val rootType: StateFlow<String> = _rootType.asStateFlow()

    /** 刷新设备守卫（root / 内核 / HAL）。 */
    fun refreshGuard() {
        viewModelScope.launch {
            try {
                val g = withContext(Dispatchers.IO) { DeviceGuard.evaluate() }
                _guard.value = g
                _rootType.value = g.rootType
            } catch (e: Throwable) {
                _rootType.value = "检测失败"
            }
        }
    }

    /** 探测虚拟声卡能力与设备列表。 */
    /**
     * 探测虚拟声卡能力与设备列表。
     *
     * 【v0.3.4 流畅度】这个函数内部会通过 su 执行 `dumpsys audio`（起 root 进程、
     * 解析输出），实测在主线程上能卡 100~500ms —— 表现为"点进声卡页/总线页先顿一下"。
     * 现在改为挂起函数，强制调用方在协程里调用，IO 段走 Dispatchers.IO。
     * 签名从同步改成 suspend 是有意的：让编译器帮我们保证没有漏掉的主线程调用。
     */
    suspend fun probeVirtualMic(): VirtualMic.Snapshot {
        val ctx = getApplication<Application>()
        return try {
            withContext(Dispatchers.IO) { VirtualMic.probe(ctx, _rootType.value) }
        } catch (e: Throwable) {
            VirtualMic.Snapshot(
                emptyList(), emptyList(),
                VirtualMic.PolicyState(false, false, "探测异常: ${e.message}"),
                false, _rootType.value, "探测失败",
            )
        }
    }

    /** 设置注入目标。 */
    fun setInjectTargets(targets: Set<VirtualMicEngine.Target>) {
        _injectTargets.value = targets
        core.prefs.edit()
            .putStringSet("vm_inject_targets", targets.map { it.name }.toSet())
            .apply()
        _injectSourceName.value = targets.joinToString(" + ") {
            it.label.substringBefore("（")
        }.ifBlank { "未选择" }
        // 正在运行则热重建（异步，不阻塞 UI）
        if (_injectRunning.value) {
            _injectOpening.value = true
            openInjectAsync()
        }
    }

    /** 注入通道正在建立中（UI 用这个显示"连接中…"并禁用开关）。 */
    private val _injectOpening = MutableStateFlow(false)
    val injectOpening: StateFlow<Boolean> = _injectOpening.asStateFlow()

    /**
     * 打开/关闭注入通道。**非阻塞**：立即返回提示语，实际建立过程在后台线程，
     * 完成后再更新 injectRunning / notice。v15 的 ANR 就是这里同步 sleep 造成的。
     */
    suspend fun setInjectRunning(on: Boolean): String? {
        val said = changeInjection(on)
        when {
            !on -> _channel.update { it.closed() }
            // 没开成又不是正在开：记下原因，不能只剩本机试听却不吭声。
            said != null && !_injectOpening.value && !_injectRunning.value -> _channel.update { it.failed(said) }
        }
        return said
    }

    private suspend fun changeInjection(on: Boolean): String? {
        if (!on) {
            injectWatchdog?.cancel()
            injectWatchdog = null
            // 【P1-C】作废所有在途的建立请求：否则它们晚一步回调时
            // 会把刚关掉的通道重新标成 running=true（UI 与真实状态脱节，
            // 正是"点关闭却还显示已开启"这类问题的来源）。
            injectReqSeq.invalidateAll()
            arbiterOwnsInjection = false
            withContext(Dispatchers.IO) { VirtualMicEngine.release(getApplication()) }
            _injectRunning.value = false
            _injectOpening.value = false
            return "通道已关闭，其他 App 用回原来的麦克风"
        }
        if (_injectRunning.value || VirtualMicEngine.isRunning()) return null
        // 【v0.3.6 关键修复：注入必须有音源，否则目标 App 听到的是静音】
        //
        // 注入通道是**替换语义**（AudioPolicy 把目标 App 的录音源换成我们的
        // AudioTrack），不是叠加。所以：
        //   注入开 + 变声关  →  目标 App 只能读我们写进去的东西 = 什么都没写 = 纯静音
        // 用户反馈"其他软件根本发不出语音"，一半就是这个组合造成的。
        //
        // 上一版还谎称"目标应用可读到变声后的声音"，误导性极强。现在直接拦。
        // 【v0.3.8 体验重做：用户不该被要求背操作顺序】
        //
        // 上一版这里直接 return 一句"请先开启变声"。用户看到的是：
        //   开了注入 → 提示失败 → 不知道要先去另一页开变声 → 放弃
        // 而"先开变声"完全是我们内部实现细节（注入是替换语义，没音源=静音）。
        //
        // 现在：自动帮他开变声，开成功后继续建立注入通道。
        // 只有变声确实起不来（缺模型等）才报错，并且说清楚缺什么。
        if (_injectMode.value == InjectMode.NORMAL) return LISTEN_ONLY
        if (_injectMode.value == InjectMode.SHIZUKU) {
            WhaleShizukuLauncher.gateBlockedReason(getApplication())?.let { return PlainWords.reason(it) }
        }
        if (_injectMode.value == InjectMode.SHIZUKU && !WhaleShizukuLauncher.shizukuPermitted(getApplication())) {
            return NEED_SHIZUKU
        }
        if (!AppAudioPreview.isRunning()) {
            _notice.value = "正在先开启变声…"
            setHalActive(true)
            // 给引擎一点时间越过初始化（模型加载是异步的）
            var waited = 0
            while (waited < 6000 && !AppAudioPreview.isRunning()) {
                kotlinx.coroutines.delay(200)
                waited += 200
            }
            if (!AppAudioPreview.isRunning()) {
                val why = _engineStartError.value?.let(EngineStartFailure::reasonFromNotice) ?: PlainWords.reason(_engineDetail.value)
                return "变声没有开启，通道也没能打开：$why"
            }
        }
        if (_injectRunning.value || VirtualMicEngine.isRunning()) return null
        if (_injectOpening.value) return "通道正在打开，请稍等"
        // 【v0.3.6】注入开启后不可能处于"后台挂起"状态 —— 清掉标记，
        // 避免回前台时 resumeFromBackground 又走一遍启动流程（重复创建引擎）。
        suspendedByBackground = false
        if (_injectMode.value == InjectMode.NORMAL) return LISTEN_ONLY
        if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
            throw kotlinx.coroutines.CancellationException("Injection start cancelled")
        }
        _injectOpening.value = true
        // 【第一波 1b】「正在建立注入通道…」由页头通道胶囊与首页 Hero 状态行显示，不再额外弹全局提示。
        openInjectAsync()
        return null
    }

    private fun noteChannel(ok: Boolean, err: String?) {
        // 刚登记成功就断了也有可能：拿不到活着的通道，就不能算接通。
        val route = if (ok) VirtualMicEngine.liveRoute() else null
        _channel.update { if (route != null) it.opened(route) else it.failed(err ?: VirtualMicEngine.lastError) }
        if (ok && !core.prefs.getBoolean(CHANNEL_WORKED, false)) core.prefs.edit().putBoolean(CHANNEL_WORKED, true).apply()
    }

    /** 「先接通」：不等其他应用录音，现在就把通道打开。 */
    fun connectChannel() {
        viewModelScope.launch { setInjectRunning(true)?.let { _notice.value = it } }
    }

    /** 「重连 Shizuku」「重新接通」：还差哪一步就带去做哪一步，不差了就当场重接。 */
    fun reconnectChannel() {
        if (_injectOpening.value) return
        viewModelScope.launch {
            val app = getApplication<Application>()
            val mode = _injectMode.value
            val usable = when (mode) {
                InjectMode.SHIZUKU -> withContext(Dispatchers.IO) { otherAppsFacts() }.let { it.allowed && it.blocked == null }
                InjectMode.ROOT -> true
                else -> false
            }
            if (!usable) { openOtherAppsGuide(); return@launch }
            if (_injectOpening.value || _injectRunning.value || _injectMode.value != mode) return@launch
            injectReqSeq.invalidateAll()
            _injectOpening.value = true
            try {
                withContext(Dispatchers.IO) {
                    VirtualMicEngine.release(app)
                    WhaleShizukuLauncher.resetBackend(app)
                }
            } finally {
                _injectOpening.value = false
            }
            setInjectRunning(true)?.let { _notice.value = it }
        }
    }

    /** 「重载模型」「重新开启变声」：整条停下再开，麦克风、模型和通道都是新的。 */
    fun restartVoice() {
        if (!AppPermissions.microphone(getApplication())) {
            _notice.value = "需要麦克风权限才能启动变声，请前往系统设置开启"
            return
        }
        if (_halActive.value || AppAudioPreview.isRunning()) setHalActive(false)
        setHalActive(true)
    }

    /** 后台建立 helper。回调里更新状态。
     *
     * 【v0.4.10a / P1-C】请求令牌保护：
     *   openInjectAsync 可能被连续调用（用户连点、切换 target 热重建、看门狗重启）。
     *   旧实现在回调里无条件下写 _injectRunning / _injectOpening / _notice，
     *   于是被取代的旧请求若晚一步回调，会把新请求的"正在建立"覆盖成失败提示
     *   —— 用户看到"创建失败"，实际新请求正在正常进行。
     *   现在用单调递增的 injectReqSeq 标记"我是第几个请求"，
     *   回调时只有仍是最新请求才允许改 UI。
     */
    private fun openInjectAsync() {
        val ctx = getApplication<Application>()
        val targets = _injectTargets.value.ifEmpty { FALLBACK_TARGETS.toSet() }
        val req = injectReqSeq.next()
        // 用户（手动 / 一键变声 / 改目标热重建）建立的注入归用户所有：仲裁器只观察，不重建、不关闭。
        arbiterOwnsInjection = false
        val completion: (Boolean, String?, Boolean) -> Unit = completion@{ ok, err, cancelled ->
            // 被更新请求取代：只允许"复位建立中"，绝不覆盖新请求的提示语与运行态。
            val latest = injectReqSeq.isLatest(req)
            if (cancelled) {
                if (latest) {
                    _injectOpening.value = false
                    _injectRunning.value = false
                    _notice.value = "正在重新打开通道…"
                }
                return@completion
            }
            if (!latest) {
                // 迟到的旧请求结果：连 _injectOpening 都不能动，
                // 那可能是新请求刚置真的。只记诊断。
                return@completion
            }
            noteChannel(ok, err)
            _injectRunning.value = ok
            _injectOpening.value = false
            _notice.value = if (ok) "通道已打开，等应用录音；灯变绿才是真的在送声" else "通道打开失败：${PlainWords.reason(err)}"
            if (ok) startInjectWatchdog()
        }
        when (_injectMode.value) {
            InjectMode.SHIZUKU -> VirtualMicEngine.startShizuku(ctx, targets.toList(), onState = completion)
            InjectMode.ROOT -> VirtualMicEngine.startHelper(ctx, targets.toList(), completion)
            else -> completion(false, LISTEN_ONLY, false)
        }
    }

    /**
     * 注入请求序号闸门：每发起一次建立请求自增，用于丢弃旧请求的迟到回调。
     * 用 [RequestSeq]（生产类，有独立单测）而不是就地写个 AtomicInteger ——
     * 后者无法在 JVM 上单独验证「关闭通道必须作废在途请求」这条语义。
     */
    private val injectReqSeq = RequestSeq()

    private var injectWatchdog: kotlinx.coroutines.Job? = null

    /**
     * 【v0.4.1 新增】注入通道存活看门狗。
     *
     * 为什么必须有 —— 真机证据（21:26）：
     *   dumpsys audio → policy 条数 = 2（基线，即**没有任何注入策略**）
     *   rvc_status.json → injectRunning: true
     *   界面 → 「已注册，目标应用会收到变声后的声音」
     * 三处互相矛盾。真相是 helper 早就退出（stop 文件 / 被系统杀），
     * 但 _injectRunning 这个 StateFlow 只在"用户操作"时更新，之后永远不醒。
     * 用户于是对着一个假状态折腾 —— 这就是"哪哪不对"的直接来源。
     *
     * 断开的那一刻由 [VirtualMicEngine.lostGen] 直接通知（见 [onRouteLost]），这里是兜底，同时核对声音有没有真的写进去：
     *   ① 每半秒只读内存：写不进去、或者通道已经不在，绿灯当场撤掉
     *   ② 每两秒在 IO 线程问一次注入进程是不是还在送声：它活着却停了，这边写多少都进不了对方
     */
    private fun startInjectWatchdog() {
        injectWatchdog?.cancel()
        injectWatchdog = viewModelScope.launch {
            var gone = 0
            var looks = 0
            var asking: kotlinx.coroutines.Job? = null
            while (true) {
                kotlinx.coroutines.delay(ROUTE_LOOK_MS)
                if (!_injectRunning.value) break
                // 换录音源时会先拆再建，这期间没有通道是正常的。
                if (_injectOpening.value) { gone = 0; continue }
                val route = VirtualMicEngine.liveRoute()
                if (route == null) {
                    _channel.update { track -> track.route?.let { track.delivered(it.gen, Delivery.STALE) } ?: track }
                    // 主动停下时也会有一小会儿是这样，满三秒还没人收拾才算断了。
                    if (++gone * ROUTE_LOOK_MS < ROUTE_GONE_MS) continue
                    dropRoute(VirtualMicEngine.lastError ?: "helper 已退出")
                    break
                }
                gone = 0
                val delivery = VirtualMicEngine.delivery()
                _channel.update { it.delivered(route.gen, delivery) }
                if (++looks % ASK_EVERY == 0 && asking?.isActive != true &&
                    VirtualMicEngine.currentMode == InjectMode.SHIZUKU
                ) {
                    asking = launch(Dispatchers.IO) {
                        val stopped = WhaleShizukuLauncher.injectorStopped() ?: return@launch
                        // 问的这会儿可能已经换了一代或正在重开，按代次收，不会误伤新的。
                        if (!_injectOpening.value) VirtualMicEngine.releaseGenerationForFuse(getApplication(), route.gen, stopped)
                    }
                }
            }
        }
    }

    /** 注入进程开始拒收，或者又收下了：不等下一次核对。 */
    private fun noteDelivery() {
        val route = VirtualMicEngine.liveRoute() ?: return
        val delivery = VirtualMicEngine.delivery()
        _channel.update { it.delivered(route.gen, delivery) }
    }

    /** 第 [gen] 代自己断了：绿灯当场撤掉，说清原因。已经换了一代就不理。 */
    private fun onRouteLost(gen: Int) {
        if (_channel.value.route?.gen != gen || VirtualMicEngine.runningGeneration() == gen) return
        val why = VirtualMicEngine.lastError ?: "helper 已退出"
        dropRoute(why)
    }

    private fun dropRoute(why: String) {
        _channel.update { it.failed(why) }
        _injectRunning.value = false
        _notice.value = "通道已断开：${PlainWords.reason(why)}；请重新打开"
        debugLog("[watchdog] 注入通道断开：$why")
    }

    /** 连通性自检。 */
    // ============ 【v0.4.12a / P1-E】按需注入 ============
    //
    // 用户诉求：「注入不要一直挂着，需要的时候才占」。
    // 依据：root 侧 `dumpsys audio` 的 RecordActivityMonitor 能精确看到
    //   "谁在录音、什么时候停、是否被静音"，格式见 InjectArbiter.parse()。
    // 决策逻辑全部在 InjectArbiter（纯 Kotlin，有独立用例），这里只做执行。

    /** 按需注入总开关（用户可见）。默认开 —— 它是更安全的一侧。 */
    private val _injectAuto = MutableStateFlow(true)
    val injectAuto: StateFlow<Boolean> = _injectAuto.asStateFlow()

    /** 从 prefs 恢复按需注入设置（在 init 里调用一次）。 */
    private fun restoreInjectAuto() {
        _injectAuto.value = core.prefs.getBoolean("inject_auto", true)
    }

    private var arbiterJob: kotlinx.coroutines.Job? = null
    private var lastActiveMs = 0L

    /** 用户切换「按需注入」。关掉时退回常驻模式（保持原有行为）。 */
    fun setInjectAuto(on: Boolean) {
        _injectAuto.value = on
        core.prefs.edit().putBoolean("inject_auto", on).apply()
        if (on) startArbiter() else stopArbiter()
        debugLog("[arbiter] setInjectAuto=$on")
    }

    /**
     * 启动仲裁循环。
     *
     * 为什么用协程循环而不是新的线程：必须能被 cancel —— 用户关掉按需注入时要立刻停，
     * 否则它会在后台一直跑 su（每次 su 都可能触发 KernelSU 授权判定）。
     *
     * 【性能 P8】事件驱动：系统录音状态一变就唤醒读一次录音活动，平时只做 10 秒一次的低频兜底，
     * 冷却到期补读一次以按时关闭；节拍全部由 InjectArbiterPacer 决定。录音回调注册不上就每秒读一次。
     * 灭屏不停检：调度不看亮灭屏 / 前后台，灭屏通话、锁屏发语音照常接管。
     */
    private fun startArbiter() {
        if (!_injectAuto.value) return
        arbiterJob?.cancel()
        arbiterJob = viewModelScope.launch {
            val wakeups = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
            var watcher: RecordingActivityWatcher? = null
            var pacer = InjectArbiterPacer.start(android.os.SystemClock.elapsedRealtime())
            try {
                while (true) {
                    if (!_injectAuto.value) break
                    if (watcher == null) {
                        watcher = RecordingActivityWatcher.register(getApplication<Application>()) { wakeups.trySend(Unit) }
                        debugLog("[arbiter] 事件驱动：录音回调${if (watcher != null) "已注册" else "注册失败，回退每秒轮询"}")
                    }
                    pacer = pacer.copy(eventDriven = watcher != null)
                    arbiterEventDriven = watcher != null
                    val wait = InjectArbiterPacer.waitMs(pacer, android.os.SystemClock.elapsedRealtime())
                    if (wait > 0L) {
                        val woke = kotlinx.coroutines.withTimeoutOrNull(wait) { wakeups.receive() } != null
                        if (woke) pacer = InjectArbiterPacer.onEvent(pacer, android.os.SystemClock.elapsedRealtime())
                        continue
                    }
                    // 变声没在跑时无需仲裁（没有音源，注入了也只是静音）：不读，开跑后的第一拍立刻补读。
                    if (!AppAudioPreview.isRunning()) {
                        pacer = InjectArbiterPacer.afterIdle(pacer, android.os.SystemClock.elapsedRealtime())
                        continue
                    }
                    val closeIn = runCatching { tickArbiter() }.getOrNull()
                    pacer = InjectArbiterPacer.afterRead(pacer, android.os.SystemClock.elapsedRealtime(), closeIn)
                }
            } finally {
                watcher?.close()
                arbiterEventDriven = false
            }
        }
    }

    private fun stopArbiter() {
        arbiterJob?.cancel()
        arbiterJob = null
        _channel.update { it.unseen() }
    }

    /** 【性能 P8】仲裁循环当前是否事件驱动（tickArbiter 据此决定冷却起算点）。 */
    @Volatile private var arbiterEventDriven = false
    /** 【性能 P8】上一次成功读到的录音活动里是否有注入目标。 */
    @Volatile private var arbiterSawTargets = false
    /** T-130：连发语音时缓一缓再接管；[takeoverHeld] = 正缓着，提示只弹一次。 */
    private val takeoverHold = InjectTakeoverHold()
    /** T-142：上次在录的应用停录后，通道再留多久（[AppCaptureTable]）。 */
    @Volatile private var arbiterKeepMs = InjectArbiter.DEFAULT_GRACE_MS
    private val micSightings = MicSightings()
    @Volatile private var takeoverHeld = false

    private fun phoneInCallMode(): Boolean {
        val am = getApplication<Application>().getSystemService(android.media.AudioManager::class.java)
        return CallMode.isCall(runCatching { am?.mode }.getOrNull() ?: android.media.AudioManager.MODE_NORMAL)
    }

    /**
     * 读一次录音活动 → 决策 → 执行。
     * 返回 null = 读不到（调度器稍后重试）；[InjectArbiterPacer.NO_CLOSE_DUE] = 不用提前再读；
     * ≥0 = 过多久该再读一次（冷却到期该关闭，或正缓着接管）。
     */
    private suspend fun tickArbiter(): Long? = withContext(Dispatchers.IO) {
        val selfUid = getApplication<Application>().applicationInfo.uid
        val activityLines = readRecordActivity()
        // 读的这一会儿按需接管可能已经关了，迟到的结果不能再写回去。
        ensureActive()
        if (activityLines == null) {
            // Permission/command failure is not an empty activity snapshot. Preserve any user-open
            // route and skip this poll rather than interpreting denied access as no targets.
            val unavailable = InjectRecordReadPolicy.actionForUnavailable(VirtualMicEngine.isRunning())
            if (unavailable is InjectArbiter.Action.Keep) debugLog("[arbiter] ${unavailable.reason} -> Keep")
            val why = channelBackendGone(_injectMode.value)
            _channel.update { it.unread(why) }
            return@withContext null
        }
        // 判灯逐路看录音；要不要接管、缓多久，一个应用只算一次。
        val recording = InjectArbiter.targets(InjectArbiter.recordings(activityLines), selfUid)
        val active = recording.associateBy { it.uid }
        val targets = active.values.toList()
        lastActiveMs = InjectArbiterPacer.lastActiveAfterRead(
            eventDriven = arbiterEventDriven,
            hadTargets = arbiterSawTargets,
            hasTargets = targets.isNotEmpty(),
            lastActiveMs = lastActiveMs,
            nowMs = System.currentTimeMillis(),
        )
        arbiterSawTargets = targets.isNotEmpty()
        val uptimeMs = android.os.SystemClock.elapsedRealtime()
        takeoverHold.observe(targets, uptimeMs)
        if (targets.isNotEmpty()) arbiterKeepMs = AppCaptureTable.keepMs(targets.map { it.pkg })
        micSightings.observe(targets, inCall = targets.isNotEmpty() && phoneInCallMode(), uptimeMs)

        val open = VirtualMicEngine.isRunning()
        val action = InjectArbiter.decide(
            active = active,
            selfUid = selfUid,
            enabled = _injectAuto.value,
            open = open,
            openPresets = openPresets,
            openUids = arbiterTargetUids.toSet(),
            nowMs = System.currentTimeMillis(),
            lastActiveMs = lastActiveMs,
            graceMs = arbiterKeepMs,
            userOwned = open && !arbiterOwnsInjection,
            routedByUid = VirtualMicEngine.currentMode == InjectMode.SHIZUKU,
        )
        if (action is InjectArbiter.Action.Open) {
            // T-130：目标刚录完又在通话模式里开录（典型是 QQ 连发语音），现在拆 / 建注入会打断它的录音，先缓一缓。
            val holdMs = takeoverHold.remainingMs(action.targetUids, phoneInCallMode(), uptimeMs)
            if (holdMs > 0L) {
                _channel.update { track -> track.read(recording, held = recording.filter { track.route?.covers(it) != true }.map { it.uid }.toSet()) }
                if (!takeoverHeld) {
                    takeoverHeld = true
                    _notice.value = InjectTakeoverHold.NOTICE
                    debugLog("[arbiter] ${action.reason}，但目标刚停过录音且在通话模式 → 最多再等 ${holdMs}ms 接管")
                }
                return@withContext minOf(holdMs, InjectTakeoverHold.RECHECK_MS)
            }
        }
        takeoverHeld = false
        _channel.update { it.read(recording) }
        when (action) {
            is InjectArbiter.Action.Open -> {
                micSightings.onTakeover(targets)
                if (open) {
                    // 目标换了音频源：先撤再建（策略槽位只有一个，必须让位）
                    debugLog("[arbiter] ${action.reason} → 重建注入 presets=${action.presets}")
                    withContext(Dispatchers.Main) { setInjectRunning(false) }
                    kotlinx.coroutines.delay(120)
                } else {
                    debugLog("[arbiter] ${action.reason} → 开启注入 presets=${action.presets}")
                }
                withContext(Dispatchers.Main) {
                    // 只对目标真正用到的 preset 建 mix，不再无脑 6 条
                    applyArbiterPresets(action.presets)
                    arbiterTargetUids = action.targetUids.toIntArray()
                    setInjectRunningSilently(true)
                }
            }
            is InjectArbiter.Action.Close -> {
                debugLog("[arbiter] ${action.reason} → 关闭注入")
                withContext(Dispatchers.Main) {
                    arbiterTargetUids = intArrayOf()
                    arbiterTargetPresets = intArrayOf()
                    setInjectRunningSilently(false)
                }
            }
            is InjectArbiter.Action.Keep -> Unit
        }
        // 【性能 P8】仲裁器开着注入、目标已停：告诉调度器冷却何时到期，到点补读一次以便按时关闭。
        if (targets.isEmpty() && VirtualMicEngine.isRunning() && arbiterOwnsInjection) {
            (lastActiveMs + arbiterKeepMs - System.currentTimeMillis()).coerceAtLeast(0L)
        } else {
            InjectArbiterPacer.NO_CLOSE_DUE
        }
    }

    /** 开着变声时，对方听不听得见。全应用只算这一次，见 [MicCheck]。 */
    internal val micCheck: StateFlow<MicCheck.Verdict?> = combine(
        combine(_halActive, _engineStartStatus, _injectOpening, _injectMode) { on, starting, opening, mode ->
            MicFacts(on, starting != null || opening, mode, onDemand = false, channel = ChannelTrack())
        },
        _injectAuto, _channel, _micTrouble, _strain,
    ) { facts, onDemand, channel, mic, strain ->
        MicCheck.judge(facts.copy(onDemand = onDemand, channel = channel, mic = mic, strain = strain))
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 仲裁器最近一次建立注入时用的 preset 集合（用于判断"要不要重建"）。 */
    @Volatile private var openPresets: Set<Int> = emptySet()
    /** Only real UIDs observed in RecordActivityMonitor; empty means preset matching. */
    @Volatile private var arbiterTargetUids: IntArray = intArrayOf()
    @Volatile private var arbiterTargetPresets: IntArray = intArrayOf()

    /**
     * 当前注入是否由仲裁器（按目标 UID）建立。只有仲裁器自己开的注入才允许被它重建 / 关闭；
     * 用户手动、一键变声或改目标热重建开的注入一律视为用户所有（默认 false = 保守不拆）。
     * 任何关闭都先复位为 false，只有仲裁器建立成功的回调才会置 true。
     */
    @Volatile private var arbiterOwnsInjection = false

    // ============ 【v0.4.13a / P0-04】初始化必须放在类尾 ============
    //
    // 为什么不能放在类头（真机闪退根因，v0.4.12a 打开即崩）：
    //   Kotlin 的 init 块按**声明顺序**执行 —— 它只会看到"已经初始化过"的属性。
    //   v0.4.12a 把 init 放在第 68 行，而它调用的 restoreInjectAuto() 里写着
    //       _injectAuto.value = ...
    //   而 `_injectAuto` 声明在**第 1202 行** —— init 执行时它还是 null，
    //   于是 `.value =` 触发 NullPointerException → 进程启动即闪退。
    //
    //   这类错误编译器不报（属性是非空类型，但运行时字段尚未赋值），
    //   只有真机启动才暴露。gate 现在有专门的不变量拦它。
    //
    // 放在类尾之后，所有属性（含 _injectAuto / injectReqSeq / openPresets…）
    // 都已初始化完毕，怎么调用都不会踩到 null。
    init {
        // 人多半在微信或游戏里，看不到首页：灵动岛和通知栏跟着说同一句。
        viewModelScope.launch {
            micCheck.collect { verdict ->
                WhaleCommandCoordinator.reportReach(verdict)
                RvcAudioService.showReach(getApplication(), verdict)
            }
        }
        viewModelScope.launch { VirtualMicEngine.lostGen.collect { onRouteLost(it) } }
        viewModelScope.launch { VirtualMicEngine.deliveryTurns.collect { noteDelivery() } }
        restoreInjectAuto()
        restoreInjectComfort()
        restoreAcousticTuning()
        refreshRoles()
        refreshRetainedSharedSummary()
        viewModelScope.launch { keepWarm() }
        viewModelScope.launch { VoicePlazaController.state.map { it.installed.firstOrNull() }.distinctUntilChanged().collect { it?.let { done -> starterInstalled(done) } } }
    }

    /**
     * 仲裁器的 preset 只记在它自己的状态里。绝不能写 `_injectTargets`：那是用户在声卡页勾选的
     * 6 类录音源（UI 芯片 + 手动开注入的覆盖范围），被覆盖后会出现「6 个注入目标只剩 1 个」，
     * 用户再点任一芯片还会把缩水后的集合持久化。
     */
    private fun applyArbiterPresets(presets: Set<Int>) {
        openPresets = presets
        arbiterTargetPresets = presets.toIntArray()
    }

    /** 仲裁器内部开关注入：不弹提示语（用户没点，不该被通知刷屏）。 */
    private fun setInjectRunningSilently(on: Boolean) {
        viewModelScope.launch {
            runCatching {
                if (on && arbiterTargetUids.isNotEmpty()) {
                    startArbiterTargetUidInjection()
                } else {
                    setInjectRunning(on)
                }
            }
        }
    }

    /** Start an auto-arbitrated Shizuku route by the actual recorded target UIDs. */
    private suspend fun startArbiterTargetUidInjection() {
        val ctx = getApplication<Application>()
        if (!AppAudioPreview.isRunning()) {
            _notice.value = "正在开启变声…"
            setHalActive(true)
            var waited = 0
            while (waited < 6000 && !AppAudioPreview.isRunning()) {
                kotlinx.coroutines.delay(200)
                waited += 200
            }
            if (!AppAudioPreview.isRunning()) {
                _injectOpening.value = false
                _notice.value = "变声未能开启，没有接管麦克风"
                return
            }
        }
        if (_injectOpening.value) return
        // 迟到的仲裁 Open 绝不拆用户（手动 / 一键变声）开的注入：拆注入会连带杀掉 shell 并发麦。
        if ((_injectRunning.value || VirtualMicEngine.isRunning()) && !arbiterOwnsInjection) return
        _injectOpening.value = true
        val request = injectReqSeq.next()
        if (_injectRunning.value || VirtualMicEngine.isRunning()) {
            withContext(Dispatchers.IO) { VirtualMicEngine.release(ctx) }
            _injectRunning.value = false
        }
        if (!injectReqSeq.isLatest(request) || !_injectAuto.value || !AppAudioPreview.isRunning()) {
            if (injectReqSeq.isLatest(request)) _injectOpening.value = false
            return
        }
        val uids = arbiterTargetUids.copyOf()
        // 仲裁器自己的 preset → 录音源（既不读也不改用户在声卡页勾选的注入目标）。
        val arbiterPresets = arbiterTargetPresets.toSet()
        val targets = VirtualMicEngine.Target.entries.filter { it.preset in arbiterPresets }
        val completion: (Boolean, String?, Boolean) -> Unit = completion@{ ok, err, cancelled ->
            if (!injectReqSeq.isLatest(request)) return@completion
            arbiterOwnsInjection = ok
            if (ok || !cancelled) noteChannel(ok, err)
            _injectRunning.value = ok
            _injectOpening.value = false
            // 接上了不用说：这时用户多半在别的 App 里，灵动岛和通道状态已经看得到。
            if (!cancelled && !ok) _notice.value = "没能接管麦克风：${PlainWords.reason(err)}"
            if (ok) startInjectWatchdog()
        }
        when (_injectMode.value) {
            InjectMode.SHIZUKU -> VirtualMicEngine.startShizuku(ctx, targets, uids = uids, onState = completion)
            InjectMode.ROOT -> VirtualMicEngine.startHelper(
                ctx, targets, completion,
                presetsOverride = arbiterTargetPresets.takeIf { it.isNotEmpty() },
            )
            InjectMode.NORMAL -> {
                _injectOpening.value = false
                _notice.value = LISTEN_ONLY
            }
            InjectMode.PRIV_APP, InjectMode.SHM -> {
                _injectOpening.value = false
                _notice.value = LISTEN_ONLY
            }
        }
    }

    /**
     * 读 `dumpsys audio` 里的录音活动段。
     *
     * 只截录音记录那一段：dumpsys audio 输出很长（>1000 行），全量读会拖慢轮询。
     *   这一段就是权威的录音事件流，实测包含 start/update/stop、
     *   uid、包名、音频源、是否被静音。截哪一段、标题各代怎么写，见 [InjectRecordCommandPolicy]。
     *
     * 【v0.4.13a / P0-05 修复】必须走 DeviceGuard.suExec，不能裸 `su -c`：
     *   Chaquopy 把 App 的 libc++_shared.so 注入 LD_LIBRARY_PATH，
     *   子进程继承后 `dumpsys` 是 bionic 原生程序 → 直接
     *     CANNOT LINK EXECUTABLE "dumpsys": cannot locate symbol ...
     *   stdout 为空 → 这里返回空列表 → 仲裁器永远看不到任何录音目标 →
     *   **按需注入在最需要的场景下静默失效**（策略永远不注册）。
     *   这正是 P0-02 修好的那个坑，P1-E 新写的这条路径又踩了一次。
     *   DeviceGuard.suExec 内部统一加 `unset LD_LIBRARY_PATH LD_PRELOAD LD_DEBUG`。
     */
    private fun readRecordActivity(): List<String>? {
        val read = if (_injectMode.value == InjectMode.SHIZUKU) {
            val command = InjectRecordCommandPolicy.COMMAND_TELLING_STATUS
            InjectRecordCommandPolicy.parse(runCatching { WhaleShizukuLauncher.shellCmd(command) }.getOrNull() ?: return null)
        } else {
            val (rc, text) = runCatching { DeviceGuard.suExec(InjectRecordCommandPolicy.COMMAND, maxOutputBytes = 1 shl 20) }.getOrNull() ?: return null
            InjectRecordCommandPolicy.parse(rc, text)
        }
        return when (read) {
            is InjectRecordReadPolicy.Result.Success -> read.lines
            InjectRecordReadPolicy.Result.Unavailable -> return null
        }
    }

    /** 注入实时吞吐（每秒刷新）。 */
    private val _injectStats = MutableStateFlow("—")
    val injectStats: StateFlow<String> = _injectStats.asStateFlow()
    /** RVC 引擎输出吞吐（不含注入）。为 0 说明模型根本没出声音。 */
    private val _engineStats = MutableStateFlow("—")
    val engineStats: StateFlow<String> = _engineStats.asStateFlow()

    /** 【v0.4.23a】原型总线双波形的真实 RMS（0..1，不再由 Canvas 伪造）。 */
    private val _inputLevel = MutableStateFlow(0f)
    val inputLevel: StateFlow<Float> = _inputLevel.asStateFlow()
    /**
     * 【v227】输入原始 RMS（不经过任何显示阈值）。
     *
     * 为什么要单独留一个：界面上的「静音」是 `levelToDb()` 的结果，
     * 低到 −60 dB 以下一律这么写。用户说"输入一直没声音"时，无法区分
     * 「麦克风真没信号」和「有信号但低于显示下限」。
     * 这个字段只进诊断文件，用来把这两种情况分开。
     */
    private val _inputLevelRaw = MutableStateFlow(0f)
    val inputLevelRaw: StateFlow<Float> = _inputLevelRaw.asStateFlow()
    private val _outputLevel = MutableStateFlow(0f)
    val outputLevel: StateFlow<Float> = _outputLevel.asStateFlow()

    /** 最近一次真实 RVC 推理块耗时，供总线/设置两页使用。 */
    private val _inferenceBlockMs = MutableStateFlow(0L)
    val inferenceBlockMs: StateFlow<Long> = _inferenceBlockMs.asStateFlow()
    private val _lagP50Ms = MutableStateFlow(0L)
    val lagP50Ms: StateFlow<Long> = _lagP50Ms.asStateFlow()
    private val _activeBlockBudgetMs = MutableStateFlow(300)
    val activeBlockBudgetMs: StateFlow<Int> = _activeBlockBudgetMs.asStateFlow()
    /** T-142：用声音量出来的延迟，和变声本身要多久。 */
    private val _latencyMeter = MutableStateFlow(LatencyMeterUi())
    internal val latencyMeter: StateFlow<LatencyMeterUi> = _latencyMeter.asStateFlow()
    private val _activeOutRingMs = MutableStateFlow(0)
    val activeOutRingMs: StateFlow<Int> = _activeOutRingMs.asStateFlow()

    /** 每块耗时明细（hub/f0/gen），用于确认 gen 是否走 HTP。 */
    private val _engineDetail = MutableStateFlow("—")
    val engineDetail: StateFlow<String> = _engineDetail.asStateFlow()

    // 【v224 / R2】执行路径三字段。全部从 engineInfo 解析，不新增业务状态。
    // 目的是让 UI 能一眼判断"真在跑 HTP 还是回退到 CPU"，并且失败时能说出
    // 缺什么/错什么码，而不是只显示一个模糊的"运行中"。
    private val _engineMode = MutableStateFlow<String?>(null)
    val engineMode: StateFlow<String?> = _engineMode.asStateFlow()
    /** v237/R3：从 engineInfo 解析；CPU 是默认安全回退，不是"未启用 HTP"。 */
    private val _f0Backend = MutableStateFlow<String?>(null)
    val f0Backend: StateFlow<String?> = _f0Backend.asStateFlow()
    private val _f0BackendReason = MutableStateFlow<String?>(null)
    val f0BackendReason: StateFlow<String?> = _f0BackendReason.asStateFlow()
    private val _engineCtxOk = MutableStateFlow<String?>(null)
    val engineCtxOk: StateFlow<String?> = _engineCtxOk.asStateFlow()
    private val _engineFailReason = MutableStateFlow<String?>(null)
    val engineFailReason: StateFlow<String?> = _engineFailReason.asStateFlow()

    /**
     * 【v223.3 / P1】参数真实生效状态。
     *
     * indexLoaded=false：`periphery/` 六件分片缺失 → `rvc_index.mix()` 静默返回
     *   原特征，"音色强度"滑块调了等于没调。
     * protEffective=false：`protect` 在 ONNX 角色路径里根本没有被使用，
     *   滑块纯安慰剂。
     *
     * 只做状态呈现：从这里读 engineInfo 的两个字段，UI 据此把滑块置灰并写原因。
     * 不改任何业务逻辑、不改 selfTestInject 之类返回值。
     */
    private val _indexLoaded = MutableStateFlow<Boolean?>(null)
    val indexLoaded: StateFlow<Boolean?> = _indexLoaded.asStateFlow()
    private val _protEffective = MutableStateFlow<Boolean?>(null)
    val protEffective: StateFlow<Boolean?> = _protEffective.asStateFlow()

    private var statsJob: kotlinx.coroutines.Job? = null

    /** 【性能 P2】界面是否可见（Activity onStart / onStop 写入）：决定轮询节奏与是否发布只给界面看的状态。 */
    @Volatile private var uiVisible = true

    fun setUiVisible(visible: Boolean) {
        uiVisible = visible
    }

    /** 开启吞吐统计（总线页可见时调用）。 */
    fun startInjectStats() {
        if (statsJob?.isActive == true) return
        statsJob = viewModelScope.launch {
            var lastInj = 0L
            var lastEng = 0L
            var lastT = System.currentTimeMillis()
            while (true) {
                // 【性能 P2】界面可见时每秒一次；切后台降为 5 秒一次（变声常挂在后台用）。
                kotlinx.coroutines.delay(StatusPollPolicy.intervalMs(uiVisible))
                val visible = StatusPollPolicy.publishesUiOnlyState(uiVisible)
                val t = System.currentTimeMillis()
                val dt = (t - lastT).coerceAtLeast(1)
                val levels = AppAudioPreview.liveLevels()
                if (_micTrouble.value != null && MicTrouble.heard(levels.first)) _micTrouble.value = null
                // 输入电平：这是**麦克风真实 RMS**（AppAudioPreview 每 20ms 更新一次
                // inputLevel）。诊断已证实它不为 0：真机实测 p50=0.053 / p90=0.231。
                //
                // levelToDb() 低到 −60 dB 以下只写「静音」，看不出是真没信号还是声音太小，
                // 所以这里把**原始 RMS** 一并记录，让诊断分得清。
                if (visible) {
                    _inputLevelRaw.value = levels.first
                    _inputLevel.value = levels.first
                    _outputLevel.value = levels.second
                    val latency = AppAudioPreview.nativeLatencyValues()
                    _inferenceBlockMs.value = latency.first
                    _lagP50Ms.value = latency.second
                    _activeBlockBudgetMs.value = AppAudioPreview.activeTierBlockMs()
                    _activeOutRingMs.value = AppAudioPreview.activeOutRingMs()
                    // 停下之后留着最近一次的数：量手机延迟必须先停下变声。
                    val voiceMs = AppAudioPreview.voiceDelayMs()
                    if (voiceMs > 0) _latencyMeter.update { if (it.voiceMs == voiceMs) it else it.copy(voiceMs = voiceMs) }
                }
                com.rvc.app.nativeengine.AudioTimelineTelemetry.shared.updateSessionRuntimeFlags(
                    earbackEnabled = Earback.state.value.on,
                    injectMode = _injectMode.value.name,
                    injectRunning = _injectRunning.value,
                    rackMasterEnabled = rackEnabled.value,
                    rackModules = rackTelemetryModules(),
                )
                // 【第一波 1b】启动期超时（没等到管线就绪标记）时清掉 Hero 状态行，绝不残留旧进度。
                if (_engineStartStatus.value != null &&
                    !startNoticeGate.isStarting(android.os.SystemClock.elapsedRealtime())
                ) {
                    _engineStartStatus.value = null
                }

                if (!AppAudioPreview.isRunning()) {
                    if (_halActive.value) {
                        _halActive.value = false
                        stopArbiter()
                        // 【审计返工 B1】停机迁移兜底：引擎在轮询间隙被外部停掉
                        // （RvcStopReceiver / 系统杀服务）时，这里也要把磁盘快照
                        // 刷成终态；只放在迁移分支内，避免待命时每秒刷盘。
                        val stopGen = StatusSnapshot.currentGeneration()
                        withContext(Dispatchers.IO) {
                            runCatching {
                                StatusSnapshot.writeStoppedIf(
                                    core.filesDir,
                                    _notice.value,
                                    expectedGeneration = stopGen,
                                ) { !AppAudioPreview.isRunning() }
                            }
                        }
                    }
                    if (_injectRunning.value && !VirtualMicEngine.isRunning()) {
                        _injectRunning.value = false
                        _injectOpening.value = false
                    }
                    _injectStats.value = "引擎未运行"
                    _engineStats.value = "未运行"
                    // T-218：停了就不再说「正在用」，接着说下次会用哪个。
                    _f0Backend.value = null
                    _f0BackendReason.value = null
                    lastInj = AppAudioPreview.injectWritten
                    lastEng = AppAudioPreview.engineProduced
                    lastT = t
                    continue
                }

                val engNow = AppAudioPreview.engineProduced
                val engRate = (engNow - lastEng) * 1000L / dt
                _engineStats.value = when {
                    engNow == 0L -> "等待首块…"
                    engRate == 0L -> "停顿 · 累计 ${engNow / 40000}s"
                    else -> "${"%.1f".format(engRate / 1000.0)}k/s · ${engNow / 40000}s"
                }

                if (!VirtualMicEngine.isRunning()) {
                    _injectStats.value = "通道未开启"
                } else {
                    val injNow = AppAudioPreview.injectWritten
                    val injRate = (injNow - lastInj) * 1000L / dt
                    _injectStats.value = when {
                        injNow == 0L -> "等待音频…"
                        injRate == 0L -> "停顿 · ${injNow / 48000}s"
                        else -> "${"%.1f".format(injRate / 1000.0)}k/s · ${injNow / 48000}s"
                    }
                }

                // Engine status is the native perf telemetry (no legacy Python diagnostics).
                var rawInfo = "—"
                val info = AppAudioPreview.nativePerf()
                if (!info.isNullOrEmpty()) {
                    rawInfo = info
                    if (visible) {
                        _engineDetail.value = rawInfo
                        _indexLoaded.value = null
                        _protEffective.value = null
                        _engineMode.value = rawInfo.substringAfter("backend:", "ORT").substringBefore(';')
                        _f0Backend.value = AppAudioPreview.pitchInUse()
                        _f0BackendReason.value = null
                        _engineCtxOk.value = null
                        _engineFailReason.value = BusStatusProjection.npuTrouble(rawInfo)
                    }
                } else if (!AppAudioPreview.isRunning()) {
                    _engineDetail.value = "—"
                    _indexLoaded.value = null
                    _protEffective.value = null
                    _engineMode.value = null
                    _f0Backend.value = null
                    _f0BackendReason.value = null
                    _engineCtxOk.value = null
                    _engineFailReason.value = null
                }

                // 【审计返工 B1】引擎已停就不构造/不写运行态快照（终态由停机路径负责）。
                if (!AppAudioPreview.isRunning()) {
                    lastInj = AppAudioPreview.injectWritten
                    lastEng = AppAudioPreview.engineProduced
                    lastT = t
                    continue
                }

                // 把完整运行状态刷到文件，供外部（root shell / MCP）直接读取。
                // 这是诊断的核心：UI 上的几行字放不下也说不清，文件里全都有。
                // 【v0.3.4 流畅度】文件写入同样不能在主线程 —— 每秒一次 writeText，
                // 遇到 /data 慢 IO 时会直接卡掉一帧。
                // 【性能 P2】拼 JSON 与读线程指标挪出主线程：主线程只负责上面的状态迁移与可见界面的发布。
                val engineRateText = _engineStats.value
                val injectRateText = _injectStats.value
                // 【审计返工 B1】运行态写入改走带状态复核的统一单写入器：
                // 与停机终态共用同一把锁，迟到的运行态写入不会覆写停机终态；
                // 且原子替换消灭了 writeText 的半截文件风险。
                withContext(Dispatchers.IO) {
                    val threading = AppAudioPreview.threadingMetricsSnapshot()
                    val statusJson = """
{
  "ts": ${System.currentTimeMillis()},
  "engineRunning": ${AppAudioPreview.isRunning()},
  "halActive": ${_halActive.value},
  "injectRunning": ${VirtualMicEngine.isRunning()},
  "injectError": ${VirtualMicEngine.lastError?.let { "\"${it.replace("\"", "'")}\"" } ?: "null"},
  "engineProduced": ${AppAudioPreview.engineProduced},
  "injectWritten": ${AppAudioPreview.injectWritten},
  "engineRate": "${engineRateText.replace("\"", "'")}",
  "injectRate": "${injectRateText.replace("\"", "'")}",
  "engineInfo": "${rawInfo.replace("\"", "'").replace("\n", " ")}",
  "mode": "${modeField(rawInfo)}",
  "feat": "${featField(rawInfo)}",
  "ctxOk": ${ctxOkField(rawInfo)},
  "ctxSrc": "${ctxSrcField(rawInfo)}",
  "injectTargets": ${_injectTargets.value.map { "\"${it.name}\"" }},
  "captureSource": "${_captureSourceName.value}",
  "rootType": "${_rootType.value}",
  "threading_mode": "${threading.threadingMode}",
  "input_overruns": ${threading.inputOverruns},
  "input_dropped_slots": ${threading.inputDroppedSlots},
  "output_overruns": ${threading.outputOverruns},
  "output_underruns": ${threading.outputUnderruns},
  "in_ring_ms": ${threading.inRingMs},
  "out_ring_ms": ${threading.outRingMs},
  "in_ring_peak_ms": ${threading.inRingPeakMs},
  "out_ring_peak_ms": ${threading.outRingPeakMs},
  "local_short_writes": ${threading.localShortWrites},
  "local_dropped_samples": ${threading.localDroppedSamples},
  "local_write_error": ${threading.localWriteError},
  "local_output_suspended": ${threading.localOutputSuspended},
  "notice": "${(_notice.value ?: "").replace("\"", "'").replace("\n", " ")}"
}
"""
                    runCatching {
                        StatusSnapshot.writeRunningIf(
                            getApplication<Application>().filesDir,
                            statusJson,
                        ) { AppAudioPreview.isRunning() }
                    }
                }

                // 【v223.3 / M1】逐块耗时落盘（仅 Debug）。只读诊断，不影响推理。
                // 写到 /sdcard/RVC_UI_Audit/block_timings.jsonl，一行一次快照，
                // 用户跑 2 分钟后可直接算 p50/p95 与劣化曲线。
                if (com.rvc.app.BuildConfig.DEBUG) {
                    val tj: String? = null // Native block timings are surfaced through perf(); no Python JSON feed remains.
                    if (tj != null && tj != "[]") {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val dir = java.io.File("/sdcard/RVC_UI_Audit")
                                dir.mkdirs()
                                java.io.File(dir, "block_timings.jsonl")
                                    .appendText("{\"ts\":$t,\"blk\":$tj}\n")
                            }
                        }
                    }
                    // 【v227】把音质取证的 block_diag.jsonl 同步到 /sdcard。
                    // Python 写在 filesDir（App 私有，用户拿不到），
                    // 这里每次统计轮询顺手拷一份，自检就能直接打包上传。
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val src = java.io.File(core.filesDir, "block_diag.jsonl")
                            if (src.isFile && src.length() > 0) {
                                val dir = java.io.File("/sdcard/RVC_UI_Audit").apply { mkdirs() }
                                src.copyTo(java.io.File(dir, "block_diag.jsonl"), overwrite = true)
                            }
                        }
                    }
                }

                lastInj = AppAudioPreview.injectWritten
                lastEng = engNow
                lastT = t
            }
        }
    }

    fun stopInjectStats() {
        statsJob?.cancel()
        statsJob = null
    }

    /**
     * 逐类自检：对每个已启用的 preset 分别写入测试音并读回。
     *
     * 关键：不是只测第一个。之前只测 MIC/VR 就报"通过"，
     * 而录音机走的是别的 AudioSource，于是出现"微信能听到、录音听不到"。
     */
    /**
     * 【v0.4.1 重写：修 ANR】连通性自检。
     *
     * 真机事故：v0.4.0a 点「开始自检」直接闪退。ANR 记录：
     *   Process: com.rvc.app v38 (0.4.0a)  Foreground: Yes
     *   53% cpu / 49% user / faults: 204306 minor 88 major
     * 原因：旧实现是同步 for 循环，每个 preset 起一次 `su -c app_process`，
     *      6 个 preset 串起来 12 秒以上，而调用点就在 onClick 里 = 主线程。
     *
     * 现在：suspend + Dispatchers.IO + 一次进程内测完所有 preset（~2.5s），
     *      主线程完全不参与。UI 侧改为 scope.launch 调用。
     *
     * 返回值直接就是可显示的多行文本，UI 不需要再加工。
     */
    suspend fun selfTestInject(): SelfTestReport {
        val targets = _injectTargets.value.toList()
        if (!VirtualMicEngine.isRunning()) return SelfTestReport(0, targets.size, "请先打开通道", 0)
        if (targets.isEmpty()) return SelfTestReport(0, 0, "还没选要接管哪些录音", 0)

        val app = getApplication<Application>()
        if (VirtualMicEngine.currentMode == InjectMode.SHIZUKU) {
            val rawStatus = withContext(Dispatchers.IO) {
                com.rvc.app.inject.WhaleShizukuLauncher.queryInjectorStatus()
            }
            val report = ShizukuSelfTestPolicy.evaluate(
                rawStatus = rawStatus,
                engineRunning = VirtualMicEngine.isRunning(),
                coveredTargets = targets.size,
            )
            if (!report.isFullPass) RvcDiagnostics.record("通道自检：$rawStatus，接管 ${targets.size} 类")
            withContext(Dispatchers.IO) {
                runCatching { java.io.File(app.filesDir, "rvc_selftest.txt").writeText("$rawStatus\n${report.summary}") }
            }
            return report
        }
        val testTargets = targets.map { SelfTestTarget(it.preset, it.label) }
        val toneSamples = java.util.concurrent.atomic.AtomicLong(0L)
        val result = withContext(Dispatchers.IO) {
            kotlinx.coroutines.coroutineScope {
                val toneJob = launch(Dispatchers.IO) {
                    while (kotlinx.coroutines.currentCoroutineContext().isActive && VirtualMicEngine.isRunning()) {
                        val sent = runCatching { VirtualMicEngine.feedTestTone(ms = SelfTestTonePlan.TONE_MS) }.getOrDefault(0)
                        if (sent > 0) toneSamples.addAndGet(sent.toLong())
                        kotlinx.coroutines.delay(SelfTestTonePlan.PAUSE_MS)
                    }
                }
                try {
                    VirtualMicEngine.selfTestAll(app, targets.map { it.preset })
                } finally {
                    toneJob.cancelAndJoin()
                }
            }
        }
        val stage = when {
            toneSamples.get() <= 0L -> 0
            result.isEmpty() -> 1
            else -> 2
        }
        val prefix = if (toneSamples.get() > 0L) "" else "测试音没能送出，关掉上面的主开关再打开试试"
        val report = SelfTestReport.fromResults(testTargets, result, stage, prefix)
        val measured = testTargets.joinToString { "${it.label}=${result[it.preset]}" }
        if (!report.isFullPass) RvcDiagnostics.record("通道自检：测试音 ${toneSamples.get()} 个样本，$measured")
        val saved = "$measured\n${report.summary}"
        withContext(Dispatchers.IO) {
            runCatching { java.io.File(app.filesDir, "rvc_selftest.txt").writeText(saved) }
        }
        return report
    }

    // ---- 【v224 / A3】从 engineInfo 里抽取机器可读字段 ----
    // 目的：让 rvc_status.json 能直接被 grep（`"mode": "HTP(...)"`），
    // 不必让用户去解那一长串中文。UI 上的中文说明保留不动。
    private fun modeField(info: String): String = EngineInfoFields.modeField(info)

    private fun featField(info: String): String {
        val i = info.indexOf("feat=")
        if (i < 0) return "?"
        val rest = info.substring(i + 5)
        val end = rest.indexOf(' ')
        return (if (end > 0) rest.substring(0, end) else rest).trim()
    }

    /** `f0_backend=CPU（HTP rmvpe 对拍未通过，自动降级）` → 后端与原因。 */
    private fun f0BackendField(info: String): Pair<String?, String?> {
        val i = info.indexOf("f0_backend=")
        if (i < 0) return null to null
        val rest = info.substring(i + "f0_backend=".length)
        val backend = rest.substringBefore('（').substringBefore(' ').trim().takeIf { it.isNotEmpty() }
        val reason = Regex("（([^）]+)）").find(rest)?.groupValues?.getOrNull(1)
        return backend to reason
    }

    /** 特征上下文档位：1.28s(20480) / 0.64s(10240)。解析不到给 "?"。 */
    private fun ctxSrcField(info: String): String {
        val i = info.indexOf("ctx_src=")
        if (i < 0) return "?"
        val rest = info.substring(i + 8)
        val end = rest.indexOf(' ')
        return (if (end > 0) rest.substring(0, end) else rest).trim()
    }

    /** 返回 "ok/total" 的 JSON 数字对形式，例如 4/4 → `"4/4"`。解析不到给 null。 */
    private fun ctxOkField(info: String): String {
        val i = info.indexOf("ctx_ok=")
        if (i < 0) return "null"
        val rest = info.substring(i + 7).trim()
        val m = Regex("^(\\d+)/(\\d+)").find(rest) ?: return "null"
        return "\"${m.groupValues[1]}/${m.groupValues[2]}\""
    }


}
