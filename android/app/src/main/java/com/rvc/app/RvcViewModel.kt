package com.rvc.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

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

    init {
        // 不依赖 UI 先打开：正式启动 AppAudioPreview 前就把持久化的安全默认值同步。
        AppAudioPreview.onnxF0Backend = core.prefs.getString("f0_backend", "cpu") ?: "cpu"
        // 【OPT-A】块长偏好同步到运行时（默认 0.64 原版）
        AppAudioPreview.onnxBlockSec = core.prefs.getString("block_sec", "0.64") ?: "0.64"
        AppAudioPreview.onnxExperimentalRelativeGate = BuildConfig.DEBUG && core.prefs.getBoolean("exp_r13_adaptive_gate", false)
        AppAudioPreview.onnxExperimentalIndex = BuildConfig.DEBUG && core.prefs.getBoolean("exp_r13_index", false)
    }

    // ---------------- 1:1 UI 外观状态 ----------------
    // Round13 Debug-only experimental controls. They are persisted only so an
    // explicit user opt-in survives activity recreation; production defaults remain false.
    private val _experimentalAdaptiveGate = MutableStateFlow(
        BuildConfig.DEBUG && core.prefs.getBoolean("exp_r13_adaptive_gate", false)
    )
    val experimentalAdaptiveGate: StateFlow<Boolean> = _experimentalAdaptiveGate.asStateFlow()
    private val _experimentalIndex = MutableStateFlow(
        BuildConfig.DEBUG && core.prefs.getBoolean("exp_r13_index", false)
    )
    val experimentalIndex: StateFlow<Boolean> = _experimentalIndex.asStateFlow()

    fun setExperimentalAdaptiveGate(on: Boolean) {
        if (!BuildConfig.DEBUG) return
        if (AppAudioPreview.isRunning()) { _notice.value = "请先停止变声，再切换门限实验"; return }
        _experimentalAdaptiveGate.value = on
        AppAudioPreview.onnxExperimentalRelativeGate = on
        core.prefs.edit().putBoolean("exp_r13_adaptive_gate", on).apply()
        _notice.value = if (on) "实验门限：自适应（下次启动生效）" else "门限：当前正式阈值（下次启动生效）"
    }

    fun setExperimentalIndex(on: Boolean) {
        if (!BuildConfig.DEBUG) return
        if (AppAudioPreview.isRunning()) { _notice.value = "请先停止变声，再切换索引实验"; return }
        viewModelScope.launch(Dispatchers.IO) {
            val dst = File(core.filesDir, "rvc_experiments/index_round13/periphery")
            val src = File("/sdcard/RVC_UI_Audit/round13/index_verified/periphery")
            val ok = if (!on) true else stageExperimentalIndex(src, dst)
            withContext(Dispatchers.Main) {
                if (!ok) { _notice.value = "索引实验未开启：缺少或无法复制独立分片"; return@withContext }
                _experimentalIndex.value = on
                AppAudioPreview.onnxExperimentalIndex = on
                core.prefs.edit().putBoolean("exp_r13_index", on).apply()
                _notice.value = if (on) "索引：开（实验，下次启动生效）" else "索引：关（下次启动生效）"
            }
        }
    }

    private fun stageExperimentalIndex(src: File, dst: File): Boolean {
        val required = listOf("nq_idx.bin", "nq_cent768.bin", "nq_members.bin", "nq_offsets.bin", "nq_cent2.bin", "nq_idx2.bin")
        if (!required.all { File(src, it).isFile }) return false
        dst.mkdirs()
        return try {
            for (name in required) {
                val from = File(src, name); val to = File(dst, name)
                if (!to.isFile || to.length() != from.length()) from.inputStream().use { input -> to.outputStream().use { input.copyTo(it) } }
            }
            required.all { File(dst, it).isFile && File(dst, it).length() == File(src, it).length() }
        } catch (_: Throwable) { false }
    }

    // 不能只在 Settings Composable 里 remember + 写 prefs：那样其它页面不会
    // 立即重组。统一由 ViewModel 的 StateFlow 作为单一真相，prefs 只负责持久化。
    private val _glassSkin = MutableStateFlow(
        core.prefs.getString("glass_skin", "frost") ?: "frost"
    )
    val glassSkin: StateFlow<String> = _glassSkin.asStateFlow()

    private val _glassThemeMode = MutableStateFlow(
        core.prefs.getString("glass_theme_mode", "dark") ?: "dark"
    )
    val glassThemeMode: StateFlow<String> = _glassThemeMode.asStateFlow()

    private val _glassReduceMotion = MutableStateFlow(
        core.prefs.getBoolean("glass_reduce_motion", false)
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
        core.prefs.edit().putBoolean("glass_reduce_motion", value).apply()
    }

    // ---------------- 角色(① 转化脚本角色:本地已导入) ----------------

    private val _roles = MutableStateFlow<List<RoleInfo>>(emptyList())
    val roles: StateFlow<List<RoleInfo>> = _roles.asStateFlow()

    private val _avatarRevision = MutableStateFlow(0L)
    val avatarRevision: StateFlow<Long> = _avatarRevision.asStateFlow()

    private val _currentRoleId = MutableStateFlow<String?>(null)
    val currentRoleId: StateFlow<String?> = _currentRoleId.asStateFlow()

    /** SAF 导入后的回调结果(成功/失败消息,UI 弹 toast/日志)。 */
    private val _importResult = MutableStateFlow<String?>(null)
    val importResult: StateFlow<String?> = _importResult.asStateFlow()

    // ---------------- 自己的角色库(② 对接 catalog.roles) ----------------

    private val _catalogRoles = MutableStateFlow<List<Catalog.RoleEntry>>(emptyList())
    val catalogRoles: StateFlow<List<Catalog.RoleEntry>> = _catalogRoles.asStateFlow()

    private val _catalogLoading = MutableStateFlow(false)
    val catalogLoading: StateFlow<Boolean> = _catalogLoading.asStateFlow()

    private val _catalogError = MutableStateFlow<String?>(null)
    val catalogError: StateFlow<String?> = _catalogError.asStateFlow()

    /** 引擎选择：ONNX 角色（推荐，无需角色包）/ 旧角色包链路。 */
    private val _engineOnnx = MutableStateFlow(
        core.prefs.getBoolean("engine_onnx", true)
    )
    val engineOnnx: StateFlow<Boolean> = _engineOnnx.asStateFlow()

    /** R3：默认 CPU，只有 R1 运行时对拍通过后才允许改 HTP。 */
    private val _f0BackendSetting = MutableStateFlow(
        core.prefs.getString("f0_backend", "cpu")?.lowercase() ?: "cpu"
    )
    val f0BackendSetting: StateFlow<String> = _f0BackendSetting.asStateFlow()

    /** 【OPT-A】块长设置：0.64=原版全块 / 0.32=半块流式。 */
    private val _blockSecSetting = MutableStateFlow(
        core.prefs.getString("block_sec", "0.64") ?: "0.64"
    )
    val blockSecSetting: StateFlow<String> = _blockSecSetting.asStateFlow()

    // ---- 【OPT-B】流式块长/前瞻（生产 RVCStream 路径） ----
    val streamBSetting: Int get() = core.prefs.getInt("stream_b", 37)
    val streamFutureSetting: Int get() = core.prefs.getInt("stream_future", 12)

    fun setStreamB(v: Int) {
        if (AppAudioPreview.isRunning()) {
            _notice.value = "请先停止变声，再切换流式块长"; return
        }
        val v2 = if (v < 20) 37 else v   // 37→30→25→20 循环，20 以下回 37
        core.prefs.edit().putInt("stream_b", v2).apply()
        _notice.value = "流式块长 B=$v2 帧（下次启动生效；延迟≈(B+前瞻)×10ms）"
    }

    fun setStreamFuture(v: Int) {
        if (AppAudioPreview.isRunning()) {
            _notice.value = "请先停止变声，再切换前瞻"; return
        }
        val v2 = if (v < 4) 12 else v   // 12→8→6→4 循环
        core.prefs.edit().putInt("stream_future", v2).apply()
        _notice.value = "流式前瞻 FUTURE=$v2 帧（下次启动生效）"
    }

    /** 实测流引擎稳态 T_proc（需引擎已启动；向流内喂 4 块合成音频）。 */
    fun measureStreamLatency() {
        if (!AppAudioPreview.isRunning()) {
            _notice.value = "请先启动变声，再测量"; return
        }
        _notice.value = "测量中…"
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            val ms = runCatching { core.pyStreamMeasureLatency() }
                .getOrElse { -1.0 }
            _notice.value = if (ms < 0) "测量失败（流未就绪）"
                            else "流引擎 T_proc=%.0f ms（B=%d 前瞻=%d）".format(ms, streamBSetting, streamFutureSetting)
        }
    }

    fun setBlockSec(value: String) {
        if (value !in setOf("0.64", "0.32")) return
        if (AppAudioPreview.isRunning()) {
            _notice.value = "请先停止变声，再切换块长"
            return
        }
        _blockSecSetting.value = value
        AppAudioPreview.onnxBlockSec = value
        core.prefs.edit().putString("block_sec", value).apply()
        _notice.value = if (value == "0.32") "块长：0.32s（半块流式，延迟更低）"
                        else "块长：0.64s（原版全块）"
    }

    fun setF0Backend(value: String) {
        if (value !in setOf("cpu", "htp")) return
        if (AppAudioPreview.isRunning()) {
            _notice.value = "请先停止变声，再切换 F0 后端"
            return
        }
        // HTP 还没有通过原始张量对拍，UI 即使点了也不允许切入正式路径。
        if (value == "htp") {
            _notice.value = "HTP RMVPE 对拍未通过：已保持 CPU，避免错误音高"
            return
        }
        _f0BackendSetting.value = value
        AppAudioPreview.onnxF0Backend = value
        core.prefs.edit().putString("f0_backend", value).apply()
        _notice.value = "F0 后端：CPU（HTP RMVPE 对拍未通过，已安全回退）"
    }

    fun setEngineOnnx(on: Boolean) {
        if (AppAudioPreview.isRunning()) {
            _notice.value = "请先关闭试听再切换引擎"
            return
        }
        _engineOnnx.value = on
        AppAudioPreview.useOnnxRole = on
        core.prefs.edit().putBoolean("engine_onnx", on).apply()
        _notice.value = if (on) "已切换：ONNX 角色引擎" else "已切换：角色包引擎"
    }

    // ---------------- 动作 ----------------

    /**
     * 重扫本地已导入角色 + 当前选中。
     *
     * 【v0.3.3 流畅度修复】scanRoles 现在会扫 /sdcard/models 与 /sdcard/源码/模型 两个目录
     * （为了发现磁盘上已有的模型），这是**磁盘 IO**。之前它在主线程跑，
     * 每次切到模型页都要走一遍目录树 —— 外部存储慢的时候会明显掉帧。
     * 改成后台线程扫，结果回主线程写 StateFlow。
     */
    fun refreshRoles() {
        viewModelScope.launch(Dispatchers.IO) {
            val list: List<RoleInfo> = runCatching<List<RoleInfo>> {
                RoleManager.scanRoles(core.filesDir)
            }.getOrElse { emptyList() }
            val saved = RoleManager.currentRoleId(core.prefs)
            val pick = when {
                saved != null && list.any { it.modelId == saved } -> saved
                list.isNotEmpty() -> list.first().modelId.also {
                    RoleManager.setCurrentRole(core.prefs, it)
                }
                else -> null
            }
            withContext(Dispatchers.Main) {
                _roles.value = list
                _currentRoleId.value = pick
                // 【v223.3 / P4】启动/刷新时载入当前模型的已保存参数。
                restoreParams(pick)
            }
        }
    }

    /** 切换当前角色。若桥接运行中:自动停止并提示需重新开启变声(旧 UI 同逻辑)。 */
    fun setCurrentRole(id: String) {
        // 【v223.3 / P4】换模型前先把旧模型的四项参数存好，再载入新模型的值。
        // 顺序不能反：persistParams() 读的是 _currentRoleId。
        persistParams()
        RoleManager.setCurrentRole(core.prefs, id)
        _currentRoleId.value = id
        restoreParams(id)
        if (AppAudioPreview.isRunning()) {
            val newKey = paramsKey().toFloat()
            val newRms = paramsRms()
            val newIdx = paramsIdx()
            AppAudioPreview.onnxPitch = newKey
            AppAudioPreview.onnxRmsMix = newRms
            AppAudioPreview.onnxIndexRate = newIdx
            // 【OPT-I 热切换】运行中不停止：后台 prepare 新角色 → swap_role 原子换入，
            // push 不断流（离线验证通过）。失败回退旧的"停止重启"路径。
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                val ok = runCatching {
                    PreviewSession.withOwnerPy {
                        core.pyOnnxPrepareRole(
                            pitch = newKey,
                            rmsMix = newRms,
                            indexRate = newIdx,
                        )
                        core.pyOnnxSwapRole()
                    }
                }.getOrElse { false }
                if (ok == true) {
                    _notice.value = "角色已热切换（无中断）"
                } else {
                    AppAudioPreview.stop()
                    _halActive.value = false
                    _notice.value = "热切换失败，试听已停止，请重新开启"
                }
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
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { RoleManager.deleteRole(core.filesDir, core.prefs, modelId) }.getOrDefault(false)
            }
            refreshRoles()
            if (ok) {
                if (AppAudioPreview.isRunning()) {
                    AppAudioPreview.stop()
                    _halActive.value = false
                    _notice.value = "角色已删除，试听已停止"
                } else {
                    _notice.value = "角色已删除"
                }
            } else {
                _notice.value = "删除失败"
            }
        }
    }

    /**
     * 重命名角色（异步）。结果切回主线程刷新角色并回调 [onResult]（UI 用它决定是否关窗）。
     *
     * 【A3】`renameRole` 现在持 `recoveryLock` 并做原子写回，绝不能在主线程同步跑。
     */
    fun renameRole(modelId: String, newName: String, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { RoleManager.renameRole(core.filesDir, modelId, newName) }.getOrDefault(false)
            }
            if (ok) refreshRoles()
            _notice.value = if (ok) "已重命名为 ${newName.trim()}" else "重命名失败"
            onResult(ok)
        }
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
                    "已清理 $removed 份残留备份，释放约 $freedMb MB"
                } else {
                    "没有可清理的残留备份"
                }
            }
        }
    }

    /** 模型页相机入口：SAF 图片落为角色目录 avatar.*，再通知轮播刷新缩略图。 */
    fun importRoleAvatar(modelId: String, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                RoleManager.importAvatar(getApplication(), uri, core.filesDir, modelId)
            }.onSuccess { name ->
                withContext(Dispatchers.Main) {
                    _avatarRevision.value++
                    _notice.value = "头像已更新：$name"
                }
            }.onFailure { error ->
                withContext(Dispatchers.Main) {
                    _notice.value = "头像导入失败：${error.message ?: "未知错误"}"
                }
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

    /** SAF 导入角色包(content:// uri)。成功/失败经 importResult 回调。 */
    fun importRole(uri: Uri) {
        viewModelScope.launch {
            _importResult.value = null
            val msg = try {
                val id = withContext(Dispatchers.IO) {
                    RoleManager.importUri(getApplication(), uri, core.filesDir)
                }
                refreshRoles()
                refreshSharedStatus()
                if (id == "shared") "共享件导入成功" else "角色导入成功: $id"
            } catch (e: Throwable) {
                "角色导入失败: ${e.message ?: e}"
            }
            _importResult.value = msg
        }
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
        viewModelScope.launch {
            _notice.value = "正在校验并导入模型压缩包…"
            val msg = withContext(Dispatchers.IO) {
                runCatching {
                    val app = getApplication<Application>()
                    val id = RoleManager.importUri(app, uri, core.filesDir)
                    if (id == "shared") "共享件导入完成 ✔" else "模型导入完成：$id"
                }.getOrElse {
                    // 【0.5.1 热修】导入失败不能只有 UI 提示（Glass 壳此前连提示都丢了），
                    // 必须同时留一条可查诊断，真机排障才有据可依。
                    // 【顺手建议】URI 可能超长（content:// 带查询串），只留
                    // scheme+host+lastPathSegment 并限长 120，避免污染诊断日志。
                    val safeUri = runCatching {
                        "${uri.scheme}://${uri.host ?: "?"}/${uri.lastPathSegment ?: ""}".take(120)
                    }.getOrDefault(uri.toString().take(120))
                    val detail = "${it.javaClass.simpleName}: ${it.message ?: ""}".take(200)
                    android.util.Log.w("RvcViewModel", "importExternalZip failed uri=$safeUri -> $detail")
                    RvcDiagnostics.record("外部 ZIP 导入失败 uri=$safeUri -> $detail")
                    "导入失败：${it.message ?: it.javaClass.simpleName}"
                }
            }
            refreshRoles()
            refreshSharedStatus()
            _notice.value = msg
        }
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

    fun startOfflineConvert(uri: Uri) {
        if (_offlineConvert.value.running) return
        if (AppAudioPreview.isRunning()) {
            _offlineConvert.value = _offlineConvert.value.copy(
                error = "实时变声正在运行，请先在「总线」页停止实时变声后再转换文件",
            )
            return
        }
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        offlineCancelFlag = cancel
        val roleName = _roles.value.firstOrNull { it.modelId == _currentRoleId.value }?.name ?: "当前模型"
        val pitch = paramsKey().toFloat()
        val rmsMix = paramsRms()
        val indexRate = paramsIdx()
        val f0Backend = _f0BackendSetting.value
        val blockSec = _blockSecSetting.value

        _offlineConvert.value = OfflineConvertUiState(
            running = true,
            stage = "准备转换…",
            progress = 0.01f,
            detail = roleName,
            result = _offlineConvert.value.result,
            error = null,
        )

        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    OfflineAudioConverter.convert(
                        context = getApplication(),
                        core = core,
                        sourceUri = uri,
                        roleName = roleName,
                        pitch = pitch,
                        rmsMix = rmsMix,
                        indexRate = indexRate,
                        f0Backend = f0Backend,
                        blockSec = blockSec,
                        cancelFlag = cancel,
                        onProgress = { p ->
                            _offlineConvert.value = _offlineConvert.value.copy(
                                running = true,
                                stage = p.stage,
                                progress = p.fraction,
                                detail = p.detail,
                            )
                        },
                    )
                }
            }
            outcome.onSuccess { res ->
                _offlineConvert.value = OfflineConvertUiState(
                    running = false,
                    stage = "转换完成",
                    progress = 1f,
                    detail = "${"%.1f".format(res.outputDurationSec)}s · RTF ${"%.2f".format(res.rtf)}x",
                    result = res,
                    error = null,
                )
            }.onFailure { err ->
                _offlineConvert.value = _offlineConvert.value.copy(
                    running = false,
                    stage = "",
                    progress = 0f,
                    detail = "",
                    error = err.message ?: err.javaClass.simpleName,
                )
            }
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

    /** 拉取 catalog.roles(自己的角色库)。 */
    fun refreshCatalogRoles() {
        if (_catalogLoading.value) return
        _catalogLoading.value = true
        _catalogError.value = null
        viewModelScope.launch {
            val (roles, err) = withContext(Dispatchers.IO) {
                try {
                    val c = Catalog.fetch()
                    if (c == null) emptyList<Catalog.RoleEntry>() to "在线目录不可达"
                    else c.roles to null
                } catch (e: Throwable) {
                    emptyList<Catalog.RoleEntry>() to (e.message ?: "拉取失败")
                }
            }
            _catalogRoles.value = roles
            _catalogError.value = err
            _catalogLoading.value = false
        }
    }

    /** 清除 importResult(UI 消费后调用,防止重复 toast)。 */
    fun consumeImportResult() {
        _importResult.value = null
    }

    // ---------------- 在线库(共享件 + 在线角色) ----------------

    /** 共享件状态:已就绪/缺失 + 已装版本。 */
    data class SharedStatus(val ready: Boolean, val version: Int)

    private val _sharedStatus = MutableStateFlow(SharedStatus(false, 0))
    val sharedStatus: StateFlow<SharedStatus> = _sharedStatus.asStateFlow()

    private val _downloadState = MutableStateFlow<String?>(null)   // 状态文案
    private val _downloadProgress = MutableStateFlow(0)            // 0..100
    private val _downloading = MutableStateFlow(false)
    val downloadState: StateFlow<String?> = _downloadState.asStateFlow()
    val downloadProgress: StateFlow<Int> = _downloadProgress.asStateFlow()
    val downloading: StateFlow<Boolean> = _downloading.asStateFlow()

    /** SAF 导入 shared.zip 后的结果消息。 */
    private val _sharedImportResult = MutableStateFlow<String?>(null)
    val sharedImportResult: StateFlow<String?> = _sharedImportResult.asStateFlow()

    /** 在线授权角色(compatibleRoles:catalog 里 permission=authorized 且匹配本机 SoC)。 */
    private val _onlineRoles = MutableStateFlow<List<Pair<Catalog.RoleEntry, Catalog.RoleFile>>>(emptyList())
    val onlineRoles: StateFlow<List<Pair<Catalog.RoleEntry, Catalog.RoleFile>>> = _onlineRoles.asStateFlow()

    fun refreshSharedStatus() {
        _sharedStatus.value = SharedStatus(
            ready = RoleManager.isSharedReady(core.filesDir),
            version = RoleManager.installedSharedVersion(core.filesDir),
        )
    }

    /** 从 catalog 下载共享件(自动选源,带进度)。 */
    fun downloadSharedFromCatalog() {
        if (_downloading.value) return
        _downloading.value = true
        _downloadProgress.value = 0
        _downloadState.value = "拉取目录并确认 SoC…"
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val catalog = Catalog.fetch()
                        ?: return@withContext "在线目录不可达 → 请用 SAF 导入 shared.zip"
                    val soc = RoleManager.effectiveSoc()
                    if (soc.isEmpty()) return@withContext "未识别到 SoC → 请用 SAF 导入 shared.zip"
                    val shared = Catalog.compatibleShared(catalog, soc)
                        ?: return@withContext "软件暂不支持 $soc(目录里没有对应共享件)"
                    if (shared.sha256.isBlank() || !shared.sha256.matches(Regex("[0-9a-fA-F]{64}")) || shared.size <= 0L) {
                        return@withContext "目录中的共享件校验信息无效"
                    }
                    if (shared.version < RoleManager.MIN_MODEL_VERSION) {
                        return@withContext "该共享件版本过低(v${shared.version} < v${RoleManager.MIN_MODEL_VERSION}),请升级 App"
                    }
                    if (RoleManager.isSharedReady(core.filesDir) &&
                        RoleManager.installedSharedVersion(core.filesDir) >= shared.version
                    ) {
                        return@withContext "共享件已是最新(v${shared.version}),无需下载"
                    }
                    val sources = shared.mirrors.mapNotNull { (name, url) ->
                        SharedDownloader.validateHttpsSource(name, url)
                    }
                    if (sources.isEmpty()) return@withContext "目录没有可信的 HTTPS 共享件源 → 请用 SAF 导入"
                    val src = SharedDownloader.probeAndPick(sources)
                        ?: return@withContext "共享件源不可达 → 请用 SAF 导入"
                    val dest = File(core.filesDir, "shared.zip")
                    val ok = SharedDownloader.download(src, dest, shared.size, shared.sha256) { done, total ->
                        val pct = if (total != null && total > 0) ((done * 100) / total).toInt() else 0
                        _downloadProgress.value = pct
                        _downloadState.value = "下载 ${done / 1048576}MB / ${(total ?: 0) / 1048576}MB"
                    }
                    if (!ok) return@withContext "共享件下载或 SHA-256 校验失败 → 请用 SAF 导入"
                    try {
                        RoleManager.importZipFile(dest, core.filesDir)
                        dest.delete()
                        "共享件下载+解压完成 ✔"
                    } catch (e: Throwable) {
                        "共享件解压/校验失败: ${e.message ?: e}"
                    }
                } catch (e: Throwable) {
                    "下载失败: ${e.message ?: e}"
                }
            }
            _downloadState.value = result
            _downloading.value = false
            refreshSharedStatus()
        }
    }

    /** SAF 导入 shared.zip(content:// uri)。 */
    fun importShared(uri: Uri) {
        viewModelScope.launch {
            _sharedImportResult.value = null
            val msg = try {
                withContext(Dispatchers.IO) {
                    RoleManager.importUri(getApplication(), uri, core.filesDir)
                }
                refreshSharedStatus()
                "共享件导入成功"
            } catch (e: Throwable) {
                "共享件导入失败: ${e.message ?: e}"
            }
            _sharedImportResult.value = msg
        }
    }

    fun consumeSharedImportResult() {
        _sharedImportResult.value = null
    }

    /** 拉取在线授权角色(catalog.roles 中 permission=authorized 且匹配本机 SoC)。 */
    fun refreshOnlineRoles() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                try {
                    val c = Catalog.fetch()
                    if (c != null) {
                        _onlineRoles.value = Catalog.compatibleRoles(c, RoleManager.effectiveSoc())
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** 从 catalog 下载在线角色(自动选源)。 */
    fun downloadOnlineRole(role: Catalog.RoleEntry, file: Catalog.RoleFile) {
        if (_downloading.value) return
        _downloading.value = true
        _downloadProgress.value = 0
        _downloadState.value = "探测角色源…"
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val safeRoleId = runCatching { ArchivePathSafety.validateModelId(role.id) }.getOrNull()
                        ?: return@withContext "目录中的角色 ID 无效"
                    if (file.sha256.isBlank() || !file.sha256.matches(Regex("[0-9a-fA-F]{64}")) || file.size <= 0L) {
                        return@withContext "目录中的角色文件校验信息无效"
                    }
                    val sources = file.mirrors.mapNotNull { (name, url) ->
                        SharedDownloader.validateHttpsSource(name, url)
                    }
                    if (sources.isEmpty()) return@withContext "角色没有可信的 HTTPS 下载源"
                    val src = SharedDownloader.probeAndPick(sources) ?: return@withContext "角色源不可达"
                    val dest = File(core.filesDir, "role_${safeRoleId}.zip")
                    val ok = SharedDownloader.download(src, dest, file.size, file.sha256) { done, total ->
                        val pct = if (total != null && total > 0) ((done * 100) / total).toInt() else 0
                        _downloadProgress.value = pct
                        _downloadState.value = "下载 ${done / 1048576}MB / ${(total ?: 0) / 1048576}MB"
                    }
                    if (!ok) return@withContext "角色下载失败"
                    try {
                        val installedId = RoleManager.importZipFile(dest, core.filesDir, expectedModelId = safeRoleId)
                        require(installedId == safeRoleId) { "下载角色 ID 与音色包清单不一致" }
                        dest.delete()
                        refreshRoles()
                        "角色 ${role.name} 安装完成 ✔"
                    } catch (e: Throwable) {
                        "角色解压/校验失败: ${e.message ?: e}"
                    }
                } catch (e: Throwable) {
                    "下载失败: ${e.message ?: e}"
                }
            }
            _downloadState.value = result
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
    fun setSuspendedByBackground(suspend: Boolean) {
          RvcDiagnostics.record("ViewModel.setSuspendedByBackground suspend=$suspend")
        if (suspend == suspendedByBackground) return
        if (!suspend) return
        val injectOn = VirtualMicEngine.isRunning()
        val engineOn = AppAudioPreview.isRunning()
        if (!engineOn && !injectOn) {
            // 没在跑 → 本来就不占麦克风，任何额外动作都是多余
            suspendedByBackground = false
            return
        }
        suspendedByBackground = true
        // 【P1-D】保持前台服务常驻 —— 这是后台仍能录音的唯一保障。
        // 引擎与注入都不停：用户就是为了在别的 App 里说话才开的变声。
        runCatching { RvcAudioService.start(getApplication()) }
        _notice.value = "已切到后台：变声继续运行（前台服务常驻，麦克风权限保持）"
        debugLog("[lifecycle] onStop → 保持引擎+注入+前台服务（后台续跑）" +
            " engineOn=$engineOn injectOn=$injectOn")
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
            _notice.value = "后台状态已失效，已安全回落为停止"
            RvcDiagnostics.record("状态回落 Stopped: stale audio/native handle avoided")
        }
    }

    /** Activity.onStart 回调。 */
    fun resumeFromBackground() {
        if (!suspendedByBackground) return
        suspendedByBackground = false
        // 【P1-D】后台期间引擎是持续跑的，回前台不需要"恢复"，只需要把状态对齐。
        // 这里绝不能重新 start()：那会重建 Python 会话 / 重新 create 模型，
        // 造成"回到 App 就卡一下"的观感。
        if (AppAudioPreview.isRunning() || VirtualMicEngine.isRunning()) {
            _notice.value = "已回到前台：变声一直在运行"
        } else {
            _notice.value = "已回到前台。需要变声时请手动开启。"
        }
        debugLog("[lifecycle] onStart → 不重建引擎（后台未中断）")
    }

    /** App 内麦克风试听开关。只使用应用权限与私有文件，不要求 root/HAL。 */
    fun setHalActive(active: Boolean) {
          RvcDiagnostics.record("ViewModel.setHalActive active=$active")
        // 【v0.3.6 边界修复】用户主动停止变声时，必须清掉"因后台挂起"的标记。
        // 否则：切后台(挂起=true) → 用户主动停止 → 回前台 → resumeFromBackground()
        // 会把用户刚关掉的变声又偷偷打开。这是很典型的"App 自己做主"体验事故。
        if (!active) suspendedByBackground = false
        if (active == AppAudioPreview.isRunning()) {
            _halActive.value = active
            return
        }
        viewModelScope.launch {
            if (!active) {
                // 【第 10 轮收口】在停机分支入口捕获世代，预先算好 UI 文案；
                // 所有破坏性 teardown 与快照写入由 lifecycleLock 统一串行化。
                val stopGen = StatusSnapshot.currentGeneration()
                val injectWasOn = VirtualMicEngine.isRunning()
                val noticeMsg = if (injectWasOn) {
                    "变声已停止，注入通道同时关闭（否则对方会听到静音），麦克风已释放"
                } else {
                    "变声已停止，麦克风已释放"
                }
                val teardownRan = withContext(Dispatchers.IO) {
                    StatusSnapshot.runTeardownIfCurrent(stopGen) {
                        // 仲裁器、release、engine.stop、service.stop 与快照必须在同一个
                        // lifecycleLock 临界区内。若新启动先推进世代，此块整体不执行；
                        // 若本停机先获锁，新启动只能等全部清理副作用结束再继续。
                        stopArbiter()
                        if (injectWasOn) runCatching { VirtualMicEngine.release(getApplication()) }
                        runCatching { AppAudioPreview.stop() }
                        runCatching { RvcAudioService.stop(getApplication()) }
                        runCatching {
                            StatusSnapshot.writeStoppedIf(
                                core.filesDir,
                                noticeMsg,
                                expectedGeneration = stopGen,
                            ) { !AppAudioPreview.isRunning() }
                        }
                    }
                }
                // 过期停机整体跳过时，绝不让旧协程清新会话 UI 状态。
                if (teardownRan) {
                    _halActive.value = false
                    if (injectWasOn) {
                        _injectRunning.value = false
                        _injectOpening.value = false
                    }
                    _notice.value = noticeMsg
                }
                return@launch
            }
            val roleDir = RoleManager.currentRoleDir(core.filesDir, core.prefs)
            // ONNX 角色模式：不需要角色包/共享件，只要 /sdcard/models/胡桃 三个 onnx
            if (AppAudioPreview.useOnnxRole) {
                // 【v0.4.18a / S3 重装自愈】先查存储权限再报"缺模型"：
                // 权限被拒时所有目录候选都落空，报"缺模型"会误导用户去找模型。
                core.storageAccessProblem()?.let { problem ->
                    _halActive.value = false
                    _notice.value = problem
                    debugLog(problem)
                    return@launch
                }
                if (core.onnxModelDir() == null) {
                    _halActive.value = false
                    _notice.value = "缺 ONNX 模型：/sdcard/models/胡桃/{hubert768v2,rmvpe,hutao}.onnx"
                    return@launch
                }
                // 【第 10 轮收口】世代推进必须在 service.start 之前完成：生命周期锁会
                // 等旧 stopEverythingAsync 的 release/stopService 全部结束后才返回，
                // 因此旧停机绝不会在新会话拉起 service 后再把它停掉。
                withContext(Dispatchers.IO) { StatusSnapshot.advanceGeneration() }
                // 先拉前台服务，防止切到微信后进程被冻结
                runCatching { RvcAudioService.start(getApplication()) }
                val p = params()
                AppAudioPreview.onnxPitch = p.key.toFloat()
                AppAudioPreview.onnxIndexRate = p.idx
                AppAudioPreview.onnxRmsMix = p.rms
                AppAudioPreview.start(
                    context = getApplication(),
                    core = core,
                    key = p.key,
                    rms = p.rms,
                    indexRate = p.idx,
                    protect = p.prot,
                    roleDir = null,
                    // 关键：引擎可能启动后几秒内失败退出（模型缺失/QNN 初始化失败等）。
                    // 之前这里只写内存日志、且无条件把 halActive 设为 true，
                    // 导致 UI 显示"运行中"但实际引擎已死，用户完全看不到错误。
                    onStatus = { msg ->
                        debugLog(msg)
                        _notice.value = msg
                        _halActive.value = AppAudioPreview.isRunning()
                        _engineDetail.value = msg
                    },
                )
                // 等 200ms 让引擎越过初始化阶段，再读真实状态
                kotlinx.coroutines.delay(200)
                val alive = AppAudioPreview.isRunning()
                _halActive.value = alive
                _notice.value = if (alive) {
                    "ONNX 角色试听已启动"
                } else {
                    "引擎启动失败：${_engineDetail.value}"
                }
                // 【P1-E】引擎活了才开始仲裁（没音源时注入了也是静音）
                if (alive) startArbiter()
                return@launch
            }
            if (roleDir == null) {
                _halActive.value = false
                _notice.value = "请先在「模型包」导入并选择角色（或改用 ONNX 角色模式）"
                return@launch
            }
            if (!RoleManager.isSharedReady(core.filesDir)) {
                _halActive.value = false
                _notice.value = "请先在「模型包」导入本机 SoC 对应的共享件"
                return@launch
            }
            val p = params()
            // 【第 8 轮返工 + 第 9 轮收口】同上：角色包模式启动前推进世代号（IO 线程）。
            withContext(Dispatchers.IO) { StatusSnapshot.advanceGeneration() }
            AppAudioPreview.start(
                context = getApplication(),
                core = core,
                key = p.key,
                rms = p.rms,
                indexRate = p.idx,
                protect = p.prot,
                roleDir = roleDir,
                onStatus = { msg ->
                    _notice.value = msg
                    _halActive.value = AppAudioPreview.isRunning()
                },
            )
            _halActive.value = true
            // 【P1-E】引擎起来了 → 开始按需注入仲裁
            startArbiter()
        }
    }

    /** 手动选择本机 SoC(设置页弹窗)。null = 恢复自动检测。 */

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
                val raw = withContext(Dispatchers.IO) {
                    if (kind == "minimal") {
                        JSONObject().put("ok", true).put("mode", "lifecycle_only").toString()
                    } else if (kind == "development") {
                        val lease = PreviewSession.acquireDiagLease() ?: error("Python session busy")
                        try {
                            lease.py { core.pyBenchmarkDevelopmentRun(taskId, gatePolicy) }
                                ?: error("Diagnostic lease revoked before benchmark execution")
                        } finally {
                            lease.close()
                        }
                    } else {
                        val lease = PreviewSession.acquireDiagLease() ?: error("Python session busy")
                        try {
                            lease.py { core.pyBenchmarkRun(JSONArray(ids).toString(), taskId, gatePolicy) }
                                ?: error("Diagnostic lease revoked before benchmark execution")
                        } finally {
                            lease.close()
                        }
                    }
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
                                    val f = File("/sdcard/RVC_UI_Audit/$name")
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
        append("\n=== engineInfo ===\n")
        append(
            PreviewSession.withOwnerPy { runCatching { core.pyOnnxInfo() }.getOrElse { "err: $it" } }
                ?: "(无活跃 Python 会话 —— 引擎未启动，这是正常的)"
        )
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

    /**
     * R1-1/2：对五个有证据价值的 0.64s 块 dump HTP/CPU 原始张量。
     *
     * 块索引是最近真实采集 in_raw_1794867334251.f32 内按 0.64s 排列的段：
     * 0、1 = 正常男声；4、8、10 = App 曾报 952/1010/760Hz 或 CPU 判静音的
     * 对应时段。真正的选段及统计写入 Python 的 f0ab/manifest.json；这里
     * 不据听感挑选，不做"哪个结果更像"的分支。
     */
    fun runF0RawTensorDump() {
        if (AppAudioPreview.isRunning()) {
            _f0RawDumpResult.value = "请先停止变声再跑原始张量对拍\n（对拍会切换同一份 QNN graph）"
            return
        }
        viewModelScope.launch {
            val wav = withContext(Dispatchers.IO) { latestRawCapture() }
            if (wav == null) {
                _f0RawDumpResult.value = "找不到真实麦克风采集（in_raw_*.wav）"
                return@launch
            }
            _f0RawDumpResult.value = "样本=${wav.name}\n正在 App 进程 dump HTP/CPU 原始张量…"
            val raw = withContext(Dispatchers.IO) {
                core.pyOnnxF0AbDumpRaw(wav.absolutePath, intArrayOf(0, 1, 4, 8, 10))
            }
            _f0RawDumpResult.value = summarizeF0RawDump(raw)
            withContext(Dispatchers.IO) {
                runCatching {
                    val d = File("/sdcard/RVC_UI_Audit/f0ab").apply { mkdirs() }
                    File(d, "manifest_from_ui.json").writeText(raw)
                }
            }
        }
    }

    /** R5：ContentVec HTP/CPU 原始 embedding dump；不启动音频 I/O。 */
    fun runContentVecRawTensorDump() {
        if (AppAudioPreview.isRunning()) {
            _cvRawDumpResult.value = "请先停止变声再跑 ContentVec 对拍"
            return
        }
        viewModelScope.launch {
            val wav = withContext(Dispatchers.IO) { latestRawCapture() }
            if (wav == null) {
                _cvRawDumpResult.value = "找不到真实麦克风采集（in_raw_*.wav）"
                return@launch
            }
            _cvRawDumpResult.value = "样本=${wav.name}\n正在 dump ContentVec HTP/CPU embedding…"
            val raw = withContext(Dispatchers.IO) { core.pyOnnxContentVecAbDumpRaw(wav.absolutePath) }
            _cvRawDumpResult.value = raw.take(1800)
            withContext(Dispatchers.IO) {
                runCatching {
                    val d = File("/sdcard/RVC_UI_Audit/cvab").apply { mkdirs() }
                    File(d, "manifest_from_ui.json").writeText(raw)
                }
            }
        }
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
                val r = rows!!.optJSONObject(i) ?: continue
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

    // 【v229 / E4-3】输出静音自检开关（Debug 页控制）。
    private val _mutePlayback = MutableStateFlow(false)
    val mutePlayback: StateFlow<Boolean> = _mutePlayback.asStateFlow()

    fun setMutePlayback(on: Boolean) {
        _mutePlayback.value = on
        AppAudioPreview.muteLocalPlayback = on
        debugLog("[E4-3] 输出静音自检 = $on（引擎照常推理与注入，只是不外放）")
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
        if (AppAudioPreview.isRunning()) {
            _f0AbResult.value = "请先停止变声再跑 A/B\n（离线跑与正式推理共用同一份 Python 全局状态，无法并行）"
            return
        }
        _f0AbResult.value = "准备中…"
        val wav = withContext(Dispatchers.IO) { wavOverride ?: ensureOfflineSample() }
        if (wav == null) {
            _f0AbResult.value = "找不到可用样本（既没有原始采集，也生成不了内置样本）"
            return
        }
        _f0AbResult.value = "样本=${wav.name}\n正在跑 HTP…（约 20~60 s）"

        val htp = withContext(Dispatchers.IO) {
            runCatching { core.pyOnnxOfflineRun(wav.absolutePath, nBlocks, true) }
                .getOrElse { """{"ok":false,"error":"${it.toString().replace("\"", "'")}"}""" }
        }
        _f0AbResult.value = "样本=${wav.name}\nHTP 完成，正在跑 CPU…（约 30~90 s）"
        val cpu = withContext(Dispatchers.IO) {
            runCatching { core.pyOnnxOfflineRun(wav.absolutePath, nBlocks, false) }
                .getOrElse { """{"ok":false,"error":"${it.toString().replace("\"", "'")}"}""" }
        }
        val report = buildString {
            append("样本=").append(wav.name).append("  N=").append(nBlocks).append('\n')
            append(compareAb(htp, cpu))
        }
        _f0AbResult.value = report
        withContext(Dispatchers.IO) {
            runCatching {
                File("/sdcard/RVC_UI_Audit").mkdirs()
                File("/sdcard/RVC_UI_Audit/f0_ab.json").writeText(
                    "{\"sample\":\"${wav.name}\",\"htp\":$htp,\"cpu\":$cpu}")
                File("/sdcard/RVC_UI_Audit/f0_ab.txt").writeText(report)
            }
        }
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
                runCatching { core.pyOnnxStageProbe(wav.absolutePath, 60) }
                    .getOrElse { """{"ok":false,"error":"${it.toString().replace("\"", "'")}"}""" }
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
                runCatching { core.pyOnnxGammaAbProbe(wav.absolutePath, 60) }
                    .getOrElse { """{"ok":false,"error":"${it.toString().replace("\"", "'")}"}""" }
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
                runCatching { core.pyOnnxGenContractProbe(wav.absolutePath, 60) }
                    .getOrElse { """{"ok":false,"error":"${it.toString().replace("\"", "'")}"}""" }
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
            runCatching { core.pyOnnxOfflineRun(wav.absolutePath, nBlocks, true) }
                .getOrElse { """{"ok":false,"error":"${it.toString().replace("\"", "'")}"}""" }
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


    private val _debugKey = MutableStateFlow("0")
    val debugKey: StateFlow<String> = _debugKey.asStateFlow()
    // 实测 0.25 优于 P9 默认 0.75（动态 ContentVec 口径 0.8909 vs 0.8742）
    private val _debugRms = MutableStateFlow("0.25")
    val debugRms: StateFlow<String> = _debugRms.asStateFlow()
    // 实测最优 0.2（见 RvcCore.DEFAULT_INDEX_RATE）；P9 官方的 0.75 在
    // 4 万帧子集索引上过冲，反而掉保真度。
    private val _debugIdx = MutableStateFlow("0.2")
    val debugIdx: StateFlow<String> = _debugIdx.asStateFlow()
    private val _debugProt = MutableStateFlow("0.4")
    val debugProt: StateFlow<String> = _debugProt.asStateFlow()
    private val _debugF0 = MutableStateFlow("fcpe")
    val debugF0: StateFlow<String> = _debugF0.asStateFlow()
    private val _debugBrightness = MutableStateFlow(0)
    val debugBrightness: StateFlow<Int> = _debugBrightness.asStateFlow()

    // ---------------- 效果机架（Echidna DSP 移植）----------------
    // 参数即时写 prefs；引擎在下一次 AppAudioPreview.start 时用 JSON 重建。
    private val _rackEnabled = MutableStateFlow(core.prefs.getBoolean("rack_enabled", false))
    val rackEnabled: StateFlow<Boolean> = _rackEnabled.asStateFlow()
    private val _gateOn = MutableStateFlow(core.prefs.getBoolean("rack_gate_on", false))
    val gateOn: StateFlow<Boolean> = _gateOn.asStateFlow()
    private val _gateThresholdDb = MutableStateFlow(core.prefs.getFloat("rack_gate_th", -50f))
    val gateThresholdDb: StateFlow<Float> = _gateThresholdDb.asStateFlow()
    private val _eqOn = MutableStateFlow(core.prefs.getBoolean("rack_eq_on", false))
    val eqOn: StateFlow<Boolean> = _eqOn.asStateFlow()
    private val _eqGains = MutableStateFlow(
        listOf(
            core.prefs.getFloat("rack_eq0", 0f),
            core.prefs.getFloat("rack_eq1", 0f),
            core.prefs.getFloat("rack_eq2", 0f),
            core.prefs.getFloat("rack_eq3", 0f),
            core.prefs.getFloat("rack_eq4", 0f),
        )
    )
    val eqGains: StateFlow<List<Float>> = _eqGains.asStateFlow()
    private val _compOn = MutableStateFlow(core.prefs.getBoolean("rack_comp_on", false))
    val compOn: StateFlow<Boolean> = _compOn.asStateFlow()
    private val _compThresholdDb = MutableStateFlow(core.prefs.getFloat("rack_comp_th", -24f))
    val compThresholdDb: StateFlow<Float> = _compThresholdDb.asStateFlow()
    private val _compRatio = MutableStateFlow(core.prefs.getFloat("rack_comp_ratio", 3f))
    val compRatio: StateFlow<Float> = _compRatio.asStateFlow()
    private val _compMakeupDb = MutableStateFlow(core.prefs.getFloat("rack_comp_makeup", 3f))
    val compMakeupDb: StateFlow<Float> = _compMakeupDb.asStateFlow()
    private val _highpassOn = MutableStateFlow(core.prefs.getBoolean("rack_hpf_on", true))
    val highpassOn: StateFlow<Boolean> = _highpassOn.asStateFlow()
    private val _highpassHz = MutableStateFlow(core.prefs.getFloat("rack_hpf_hz", 80f))
    val highpassHz: StateFlow<Float> = _highpassHz.asStateFlow()

    fun setRackEnabled(v: Boolean) { _rackEnabled.value = v; core.prefs.edit().putBoolean("rack_enabled", v).apply() }
    fun setGateOn(v: Boolean) { _gateOn.value = v; core.prefs.edit().putBoolean("rack_gate_on", v).apply(); onParamsChanged() }
    fun setGateThresholdDb(v: Float) { _gateThresholdDb.value = v; core.prefs.edit().putFloat("rack_gate_th", v).apply() }
    fun setEqOn(v: Boolean) { _eqOn.value = v; core.prefs.edit().putBoolean("rack_eq_on", v).apply(); onParamsChanged() }
    fun setEqGain(i: Int, v: Float) {
        _eqGains.value = _eqGains.value.toMutableList().also { it[i] = v }
        core.prefs.edit().putFloat("rack_eq$i", v).apply()
    }
    fun setCompOn(v: Boolean) { _compOn.value = v; core.prefs.edit().putBoolean("rack_comp_on", v).apply(); onParamsChanged() }
    fun setCompThresholdDb(v: Float) { _compThresholdDb.value = v; core.prefs.edit().putFloat("rack_comp_th", v).apply() }
    fun setCompRatio(v: Float) { _compRatio.value = v; core.prefs.edit().putFloat("rack_comp_ratio", v).apply() }
    fun setCompMakeupDb(v: Float) { _compMakeupDb.value = v; core.prefs.edit().putFloat("rack_comp_makeup", v).apply() }
    fun setHighpassOn(v: Boolean) { _highpassOn.value = v; core.prefs.edit().putBoolean("rack_hpf_on", v).apply(); onParamsChanged() }
    fun setHighpassHz(v: Float) { _highpassHz.value = v; core.prefs.edit().putFloat("rack_hpf_hz", v).apply() }

    /** 当前机架参数 → echidna JSON 预设（供 AppAudioPreview 建引擎）。 */
    fun rackJson(): String? {
        if (!_rackEnabled.value) return null
        val p = EchidnaRack.Params(
            gateOn = _gateOn.value,
            gateThresholdDb = _gateThresholdDb.value,
            eqOn = _eqOn.value || _highpassOn.value,
            eqGains = _eqGains.value,
            compOn = _compOn.value,
            compThresholdDb = _compThresholdDb.value,
            compRatio = _compRatio.value,
            compMakeupDb = _compMakeupDb.value,
            highpassOn = _highpassOn.value,
            highpassHz = _highpassHz.value,
        )
        return p.toJson()
    }

    // 实测延迟(prefs 持久化,杀后台不丢)
    private val _latencyMs = MutableStateFlow<String?>(null)
    val latencyMs: StateFlow<String?> = _latencyMs.asStateFlow()

    fun setDebugProfile(v: Boolean) { _debugProfile.value = v }

    // 【C4 / 路由保护】注入防断流底噪（-60 dBFS 粉噪，持久化到 prefs，默认关）
    private val _injectComfort = MutableStateFlow(false)
    val injectComfort: StateFlow<Boolean> = _injectComfort.asStateFlow()
    private fun restoreInjectComfort() {
        val on = core.prefs.getBoolean("inject_comfort", false)
        _injectComfort.value = on
        VirtualMicEngine.comfortNoiseEnabled = on
    }
    fun setInjectComfort(v: Boolean) {
        _injectComfort.value = v
        VirtualMicEngine.comfortNoiseEnabled = v
        core.prefs.edit().putBoolean("inject_comfort", v).apply()
        _notice.value = if (v) {
            "已开启防静音断流底噪（-60 dBFS 粉噪，人耳不可闻）"
        } else {
            "已关闭注入防断流底噪"
        }
    }

    // ---------- v0.2.8 模型预设 UI 用的读写助手 ----------
    /** 让 UI 能主动显示一条提示（不触发参数变更）。 */
    fun showNotice(msg: String) { _notice.value = msg }

    /** 当前参数值（UI 写预设时读，避免直接暴露 StateFlow）。 */
    fun paramsKey(): Int = _debugKey.value.toIntOrNull() ?: 0
    fun paramsRms(): Float = _debugRms.value.toFloatOrNull() ?: 0.25f
    fun paramsIdx(): Float = _debugIdx.value.toFloatOrNull() ?: 0.20f
    fun paramsProt(): Float = _debugProt.value.toFloatOrNull() ?: 0.4f

    fun setDebugKey(v: String) { _debugKey.value = v; persistParams(); onParamsChanged() }
    fun setDebugRms(v: String) { _debugRms.value = v; persistParams(); onParamsChanged() }
    fun setDebugIdx(v: String) { _debugIdx.value = v; persistParams(); onParamsChanged() }
    fun setDebugProt(v: String) { _debugProt.value = v; persistParams(); onParamsChanged() }
    fun setDebugF0(v: String) { _debugF0.value = v; onParamsChanged() }
    fun setDebugBrightness(v: Int) { _debugBrightness.value = v; onParamsChanged() }

    // ============================================================
    // 【v223.3 / P4】参数按模型持久化
    //
    // 之前 key/rms/idx/prot 只活在 StateFlow 里，进程一重启就回默认，
    // 用户每调一次都要重调（真机反馈过）。这里按当前模型 id 分键存：
    //   rvc_par_<modelId>_key / _rms / _idx / _prot
    // 只读写 prefs，不改任何推理路径；模型切换时先存旧的、再载新的。
    // ============================================================
    private fun paramPrefKey(modelId: String?, name: String): String? {
        val mid = modelId ?: return null
        return "rvc_par_${mid}_$name"
    }

    /** 把当前四项写回当前模型的 prefs。 */
    private fun persistParams() {
        val mid = _currentRoleId.value ?: return
        val e = core.prefs.edit()
        paramPrefKey(mid, "key")?.let { e.putString(it, _debugKey.value) }
        paramPrefKey(mid, "rms")?.let { e.putString(it, _debugRms.value) }
        paramPrefKey(mid, "idx")?.let { e.putString(it, _debugIdx.value) }
        paramPrefKey(mid, "prot")?.let { e.putString(it, _debugProt.value) }
        e.apply()
    }

    /**
     * 从指定模型的 prefs 载入四项；首次选中（无手动记录）时按
     * PresetStore.resolve(user > auto > filename > builtin) 载入预设，
     * 自动识别如 `胡桃_p+12`、`御姐_-4st` 等文件名变调标签。
     */
    private fun restoreParams(mid: String?) {
        if (mid == null) return
        val p = core.prefs
        val savedKey = paramPrefKey(mid, "key")?.let { p.getString(it, null) }
        val savedRms = paramPrefKey(mid, "rms")?.let { p.getString(it, null) }
        val savedIdx = paramPrefKey(mid, "idx")?.let { p.getString(it, null) }
        val savedProt = paramPrefKey(mid, "prot")?.let { p.getString(it, null) }
        if (savedKey != null || savedRms != null || savedIdx != null || savedProt != null) {
            savedKey?.let { _debugKey.value = it }
            savedRms?.let { _debugRms.value = it }
            savedIdx?.let { _debugIdx.value = it }
            savedProt?.let { _debugProt.value = it }
            return
        }
        val displayName = _roles.value.firstOrNull { it.modelId == mid }?.name
        val preset = PresetStore.resolve(getApplication(), mid, displayName)
        _debugKey.value = preset.key.toString()
        _debugRms.value = "%.2f".format(preset.rms)
        _debugIdx.value = "%.2f".format(preset.idx)
        _debugProt.value = "%.2f".format(preset.prot)
        if (preset.source == "filename") {
            val sign = if (preset.key >= 0) "+" else ""
            _notice.value = "已从模型名自动识别变调 ${sign}${preset.key} 半音（手动调整后自动记住）"
        }
    }

    // 参数一变立刻触发:若桥接运行中自动停止(和切模型一样),
    // 提示需重新开启变声;改完由用户自己点开开关。
    private fun onParamsChanged() {
        if (!AppAudioPreview.isRunning()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { AppAudioPreview.stop() }
            _halActive.value = false
            _notice.value = "参数已修改，试听已停止，请重新开启"
        }
    }

    override fun onCleared() {
        AppAudioPreview.stop()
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
        if (f0Loaded[m] == true || f0Loading[m] == true) return
        f0Loading[m] = true
        debugLog("加载 F0 提取器 $m …")
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { core.pyInitF0(m) }
                f0Loaded[m] = true
                debugLog("F0 $m 已就绪")
            } catch (e: Throwable) {
                f0Loaded.remove(m)
                debugLog("F0 加载失败: $e")
            } finally {
                f0Loading[m] = false
            }
        }
    }

    /** 解析调试参数面板(非法输入回默认值)。 */
    private data class DebugParams(val key: Int, val rms: Float, val idx: Float, val prot: Float)

    private fun params(): DebugParams = DebugParams(
        key = _debugKey.value.toIntOrNull() ?: 0,
        rms = _debugRms.value.toFloatOrNull() ?: 0.75f,
        idx = _debugIdx.value.toFloatOrNull() ?: 0.5f,
        prot = _debugProt.value.toFloatOrNull() ?: 0.4f,
    )

    /** 通用后台跑 Python 自检:日志前缀 + 结果标签。 */
    private fun runPy(tag: String, resTag: String, block: () -> String) {
        debugLog("$tag (profile=${_debugProfile.value})…")
        viewModelScope.launch {
            try {
                debugLog("$resTag: " + withContext(Dispatchers.IO) { block() })
            } catch (e: Throwable) {
                debugLog("PY FAIL: $e")
            }
        }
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
    fun runAllModels() = runPy("3 模型全检", "RESULT_ALL") { core.pySelfTestAll(_debugProfile.value) }

    /** 全链路自检。 */
    fun runFullChain() = runPy("全链路", "RESULT_FULL") { core.pySelfTestFull(_debugProfile.value) }

    /** ② 拆分测速(z_producer + dec_short 滑窗)。 */
    fun runRoute2() = runPy("② 拆分测速", "RESULT_ROUTE2") { core.pySelfTestRoute2(_debugProfile.value) }

    /** iSTFT dec 块级流式自测。 */
    fun runRoute2Istft() {
        val f0m = _debugF0.value
        val br = _debugBrightness.value / 100f
        runPy("iSTFT 拆分测速 (f0=$f0m b=$br)", "RESULT_ROUTE2_ISTFT") {
            core.pySelfTestRoute2Istft(_debugProfile.value, f0m, br)
        }
    }

    /** M2 内存链路验证(process_audio vs PC 参考)。 */
    fun runLiveIo() = runPy("内存链路验证", "RESULT_LIVE") { core.pySelfTestLiveIo(_debugProfile.value) }

    /** 模拟实时:参考音频 → 实时链路 → AudioTrack 播放(40k)。 */
    fun runSim() {
        val p = params()
        val f0m = _debugF0.value
        debugLog("模拟实时:参考音频→实时链路→播放 key=%d rms=%.2f idx=%.2f prot=%.2f f0=%s"
            .format(p.key, p.rms, p.idx, p.prot, f0m))
        viewModelScope.launch {
            try {
                val outBytes = withContext(Dispatchers.IO) {
                    core.pyProcessStreamV2Ref(_debugProfile.value, p.key, p.rms, p.idx, p.prot, f0m)
                }
                val outF = FloatArray(outBytes.size / 4)
                java.nio.ByteBuffer.wrap(outBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .asFloatBuffer().get(outF)
                playFloatPcm(outF)
                debugLog("模拟播放 %d samples @40k (%.2fs)".format(outF.size, outF.size / 40000.0))
            } catch (e: Throwable) {
                debugLog("SIM FAIL: $e")
            }
        }
    }

    /** M2 实时:录音 2.24s(16k)→ 变声 → AudioTrack 播放(40k)。调用前需已授权麦克风。 */
    fun runLive() {
        val p = params()
        val f0m = _debugF0.value
        debugLog("实时:录音→变声→播放 key=%d rms=%.2f idx=%.2f prot=%.2f f0=%s"
            .format(p.key, p.rms, p.idx, p.prot, f0m))
        viewModelScope.launch {
            try {
                val outBytes = withContext(Dispatchers.IO) {
                    val sr = 16000
                    val n = 35840   // 2.24s
                    val minBuf = android.media.AudioRecord.getMinBufferSize(
                        sr, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_FLOAT)
                    val rec = android.media.AudioRecord(android.media.MediaRecorder.AudioSource.MIC, sr,
                        android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_FLOAT,
                        minBuf * 2)
                    if (rec.state != android.media.AudioRecord.STATE_INITIALIZED) {
                        return@withContext ByteArray(0)
                    }
                    rec.startRecording()
                    val buf = FloatArray(n)
                    var rd = 0
                    while (rd < n) {
                        val r = rec.read(buf, rd, n - rd, android.media.AudioRecord.READ_BLOCKING)
                        if (r > 0) rd += r else break
                    }
                    rec.stop(); rec.release()
                    debugLog("录音完成 $rd samples")
                    if (rd < n) return@withContext ByteArray(0)
                    val inBytes = ByteArray(n * 4)
                    java.nio.ByteBuffer.wrap(inBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .asFloatBuffer().put(buf)
                    core.pyProcessAudio(_debugProfile.value, inBytes, p.key, p.rms, p.idx, p.prot, f0m)
                }
                if (outBytes.isEmpty()) {
                    debugLog("LIVE FAIL: 录音不足或处理失败")
                    return@launch
                }
                val outF = FloatArray(outBytes.size / 4)
                java.nio.ByteBuffer.wrap(outBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .asFloatBuffer().get(outF)
                playFloatPcm(outF)
                debugLog("变声播放 %d samples @40k (%.2fs)".format(outF.size, outF.size / 40000.0))
            } catch (e: Throwable) {
                debugLog("LIVE FAIL: $e")
            }
        }
    }

    /** 播放 40k float PCM(AudioTrack MODE_STATIC)。 */
    private fun playFloatPcm(outF: FloatArray) {
        val tr = android.media.AudioTrack.Builder()
            .setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(android.media.AudioFormat.Builder()
                .setSampleRate(40000)
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(outF.size * 4)
            .setTransferMode(android.media.AudioTrack.MODE_STATIC)
            .build()
        tr.write(outF, 0, outF.size, android.media.AudioTrack.WRITE_BLOCKING)
        tr.play()
    }

    /** 每块处理耗时自测：合成音频推入测稳态 T_proc，结果持久化。
     *
     *  【v223.3 / M3】口径纠正：这个数**不是端到端延迟**，
     *  只是「每块推理要多久」。设置页标题已改成"端到端延迟"，
     *  因此这里结果不再写进 `latency_measured_ms`（那会被当成端到端显示）。
     *  想显示端到端，必须先有 M2 的脉冲回环测量。
     *  测延迟固定 idx=0(纯 NPU T_proc,不依赖索引资源)。 */
    fun runLatencyTest() {
        val p = params()
        debugLog("测每块处理耗时 (key=${p.key} rms=%.2f idx=0 prot=%.2f)…".format(p.rms, p.prot))
        viewModelScope.launch {
            try {
                val ms = withContext(Dispatchers.IO) {
                    core.pyStreamCreate(_debugProfile.value, p.key, p.rms, 0f, p.prot, 64, 12)
                    core.pyStreamMeasureLatency()
                }
                // 【v223.3 / M3】写独立键，不再冒充端到端延迟。
                core.prefs.edit().putString("block_proc_ms", "%.0f".format(ms)).apply()
                debugLog("实测每块处理耗时 = %.0f ms（不含模型前瞻与音频缓冲，不是端到端延迟）".format(ms))
            } catch (e: Throwable) {
                debugLog("测每块处理耗时失败: $e")
            }
        }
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
     * 「空选择」时的兜底集合。
     *
     * 【v0.4.14a / P1-F】不能退回"全开"—— 那会把 MIC 又带回来，
     * 用户明明取消勾选 MIC，一旦注入目标集合为空却被兜底成全开，
     * 等于静默地把最冲突的那一类源重新覆盖上。兜底只给默认开启的几类。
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
        // 【v0.4.14a / P1-F】默认只覆盖非 MIC 源，见 Target.defaultOn 的说明。
        //   MIC(1) 冲突面最大（微信语音/系统录音机都用它），默认不动。
        //   CAPTURE_PRESET 必须与目标 App 的 AudioSource 严格一致，
        //   少开一类就等于那一类应用读不到注入 —— 所以默认值的选择是
        //   「冲突面」与「覆盖面」之间的权衡，而不是"越多越好"。
        //   用户若需要覆盖 MIC，在声卡页手动勾选，会写进 prefs 持久化。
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

    /** 设置采集源。 */
    fun setCaptureSource(ep: VirtualMic.Endpoint) {
        _captureDeviceId.value = ep.id
        _captureSourceName.value = ep.name
        core.prefs.edit()
            .putInt("vm_capture_id", ep.id)
            .putString("vm_capture_name", ep.name)
            .apply()
        // 采集源变更需要重启音频链路才生效
        if (AppAudioPreview.isRunning()) {
            _notice.value = "采集源已切换，重启变声后生效"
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
        if (!on) {
            injectWatchdog?.cancel()
            injectWatchdog = null
            // 【P1-C】作废所有在途的建立请求：否则它们晚一步回调时
            // 会把刚关掉的通道重新标成 running=true（UI 与真实状态脱节，
            // 正是"点关闭却还显示已开启"这类问题的来源）。
            injectReqSeq.invalidateAll()
            VirtualMicEngine.release(getApplication())
            _injectRunning.value = false
            _injectOpening.value = false
            return "注入通道已关闭，目标应用恢复原始麦克风"
        }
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
        if (!AppAudioPreview.isRunning()) {
            _notice.value = "正在先启动变声（注入需要音源）…"
            setHalActive(true)
            // 给引擎一点时间越过初始化（模型加载是异步的）
            var waited = 0
            while (waited < 6000 && !AppAudioPreview.isRunning()) {
                kotlinx.coroutines.delay(200)
                waited += 200
            }
            if (!AppAudioPreview.isRunning()) {
                return "变声启动失败，注入通道无法建立。原因：${_engineDetail.value}\n" +
                    "请在「模型」页确认已选好模型。"
            }
        }
        if (_injectOpening.value) return "注入通道正在建立，请稍候"
        // 【v0.3.6】注入开启后不可能处于"后台挂起"状态 —— 清掉标记，
        // 避免回前台时 resumeFromBackground 又走一遍启动流程（重复创建引擎）。
        suspendedByBackground = false
        _injectOpening.value = true
        _notice.value = "正在建立注入通道…"
        openInjectAsync()
        return null
    }

    /** 关闭变声前必须先判断：注入还开着就会变成静音，必须一起关。 */
    fun canStopVoiceNow(): String? {
        if (VirtualMicEngine.isRunning()) {
            return "注入通道还开着。请先关闭注入通道，否则目标应用会听到静音。"
        }
        return null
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
        VirtualMicEngine.startHelper(ctx, targets.toList()) { ok, err, cancelled ->
            // 被更新请求取代：只允许"复位建立中"，绝不覆盖新请求的提示语与运行态。
            val latest = injectReqSeq.isLatest(req)
            if (cancelled) {
                if (latest) {
                    _injectOpening.value = false
                    _injectRunning.value = false
                    _notice.value = "注入通道建立被新的请求取代，正在重试…"
                }
                return@startHelper
            }
            if (!latest) {
                // 迟到的旧请求结果：连 _injectOpening 都不能动，
                // 那可能是新请求刚置真的。只记诊断。
                return@startHelper
            }
            _injectRunning.value = ok
            _injectOpening.value = false
            _notice.value = if (ok) "注入通道已开启，覆盖 ${targets.size} 类录音源"
                            else "注入通道创建失败：${err ?: "未知原因"}"
            if (ok) startInjectWatchdog()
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
     * 现在每 3 秒核对一次真实状态，一旦发现断开就立刻：
     *   ① 把 UI 状态改成"未启用（已断开）"
     *   ② 给出原因（lastError，由 write() 失败路径写入）
     */
    private fun startInjectWatchdog() {
        injectWatchdog?.cancel()
        injectWatchdog = viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(3000)
                if (!_injectRunning.value) break
                if (!VirtualMicEngine.isRunning()) {
                    _injectRunning.value = false
                    val why = VirtualMicEngine.lastError ?: "helper 已退出"
                    _notice.value = "注入通道已断开：$why\n请重新开启注入通道。"
                    debugLog("[watchdog] 注入通道断开：$why")
                    break
                }
            }
        }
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

    /** 当前正在录音的目标 App（给 UI 显示"正在为谁注入"）。 */
    private val _injectTargetsLive = MutableStateFlow<List<String>>(emptyList())
    val injectTargetsLive: StateFlow<List<String>> = _injectTargetsLive.asStateFlow()

    private var arbiterJob: kotlinx.coroutines.Job? = null
    private var lastActiveMs = 0L

    /** 用户切换「按需注入」。关掉时退回常驻模式（保持原有行为）。 */
    fun setInjectAuto(on: Boolean) {
        _injectAuto.value = on
        core.prefs.edit().putBoolean("inject_auto", on).apply()
        if (on) startArbiter() else stopArbiter()
        _notice.value = if (on) {
            "已开启按需注入：只在微信/通话等真正录音时接管，其余时间把麦克风还给系统"
        } else {
            "已关闭按需注入：注入通道常驻（更省事，但系统里会一直挂着路由策略）"
        }
        debugLog("[arbiter] setInjectAuto=$on")
    }

    /**
     * 启动仲裁轮询。
     *
     * 为什么用 while + delay 而不是新的线程：
     *   轮询本身极轻（1 秒一次 su + 解析几十行文本），
     *   但**必须**能被 cancel —— 用户关掉变声时要立刻停，
     *   否则它会在后台一直跑 su（每次 su 都可能触发 KernelSU 授权判定）。
     */
    private fun startArbiter() {
        if (!_injectAuto.value) return
        arbiterJob?.cancel()
        arbiterJob = viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(InjectArbiter.POLL_MS)
                if (!_injectAuto.value) break
                // 变声没在跑时无需仲裁（没有音源，注入了也只是静音）
                if (!AppAudioPreview.isRunning()) continue
                runCatching { tickArbiter() }
            }
        }
    }

    private fun stopArbiter() {
        arbiterJob?.cancel()
        arbiterJob = null
        _injectTargetsLive.value = emptyList()
    }

    /** 读一次录音活动 → 决策 → 执行。 */
    private suspend fun tickArbiter() = withContext(Dispatchers.IO) {
        val selfUid = getApplication<Application>().applicationInfo.uid
        val active = InjectArbiter.replay(readRecordActivity())
        val targets = InjectArbiter.targets(active, selfUid)
        if (targets.isNotEmpty()) lastActiveMs = System.currentTimeMillis()
        _injectTargetsLive.value = targets.map {
            it.pkg.ifEmpty { "uid=${it.uid}" } + "（${it.src}）"
        }

        val open = VirtualMicEngine.isRunning()
        val action = InjectArbiter.decide(
            active = active,
            selfUid = selfUid,
            enabled = _injectAuto.value,
            open = open,
            openPresets = openPresets,
            nowMs = System.currentTimeMillis(),
            lastActiveMs = lastActiveMs,
        )
        when (action) {
            is InjectArbiter.Action.Open -> {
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
                    setInjectRunningSilently(true)
                }
            }
            is InjectArbiter.Action.Close -> {
                debugLog("[arbiter] ${action.reason} → 关闭注入")
                withContext(Dispatchers.Main) { setInjectRunningSilently(false) }
            }
            is InjectArbiter.Action.Keep -> Unit
        }
    }

    /** 仲裁器最近一次建立注入时用的 preset 集合（用于判断"要不要重建"）。 */
    @Volatile private var openPresets: Set<Int> = emptySet()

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
        AppAudioPreview.useOnnxRole = _engineOnnx.value
        restoreInjectAuto()
        restoreInjectComfort()
        refreshRoles()
        refreshCatalogRoles()
        refreshRetainedSharedSummary()
    }

    private fun applyArbiterPresets(presets: Set<Int>) {
        openPresets = presets
        val targets = VirtualMicEngine.Target.entries.filter { it.preset in presets }.toSet()
        if (targets.isNotEmpty()) _injectTargets.value = targets
    }

    /** 仲裁器内部开关注入：不弹提示语（用户没点，不该被通知刷屏）。 */
    private fun setInjectRunningSilently(on: Boolean) {
        viewModelScope.launch {
            runCatching { setInjectRunning(on) }
        }
    }

    /**
     * 读 `dumpsys audio` 里的录音活动段。
     *
     * 为什么截取 `Events log: recording activity` 之后到 `AudioDeviceBroker` 之前：
     *   dumpsys audio 输出很长（>1000 行），全量读会拖慢轮询。
     *   这一段就是权威的录音事件流，实测包含 start/update/stop、
     *   uid、包名、音频源、是否被静音。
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
    private fun readRecordActivity(): List<String> {
        val out = runCatching {
            val (_, txt) = DeviceGuard.suExec(
                "timeout 3 dumpsys audio 2>/dev/null | " +
                    "sed -n \"/Events log: recording activity/,/AudioDeviceBroker/p\"",
                maxOutputBytes = 1 shl 20,
            )
            txt
        }.getOrDefault("")
        return out.lines().filter { it.contains(" rec ") }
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
     * 为什么要单独留一个：UI 上的 "−∞ dB" 是 `levelToDb()` 的结果，
     * 它对 v≤0.03 一律返回 −∞。用户说"输入一直是 0"时，无法区分
     * 「麦克风真没信号」和「有信号但低于显示阈值」。
     * 这个字段只进诊断文件，用来把这两种情况分开。
     */
    private val _inputLevelRaw = MutableStateFlow(0f)
    val inputLevelRaw: StateFlow<Float> = _inputLevelRaw.asStateFlow()
    private val _outputLevel = MutableStateFlow(0f)
    val outputLevel: StateFlow<Float> = _outputLevel.asStateFlow()

    /** 最近一次真实 RVC 推理块耗时，供总线/设置两页使用。 */
    private val _inferenceBlockMs = MutableStateFlow(0L)
    val inferenceBlockMs: StateFlow<Long> = _inferenceBlockMs.asStateFlow()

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

    /**
     * 【v236 / A5】音频边界错误计数（来自 engineInfo 的 audio_err=N）。
     *
     * 为什么单独露出来：这是"Kotlin 传给 Python 的东西 Python 解释不了"的
     * 计数，等于链路的硬故障指示灯。非 0 就说明输入可能又变成字节流了。
     * null = 引擎没在跑（无数据），0 = 跑过且没报错。
     */
    private val _audioErrCount = MutableStateFlow<Int?>(null)
    val audioErrCount: StateFlow<Int?> = _audioErrCount.asStateFlow()
    private val _audioErrLast = MutableStateFlow("")
    val audioErrLast: StateFlow<String> = _audioErrLast.asStateFlow()

    private var statsJob: kotlinx.coroutines.Job? = null

    /** 开启吞吐统计（总线页可见时调用）。 */
    fun startInjectStats() {
        if (statsJob?.isActive == true) return
        statsJob = viewModelScope.launch {
            var lastInj = 0L
            var lastEng = 0L
            var lastT = System.currentTimeMillis()
            while (true) {
                kotlinx.coroutines.delay(1000)
                val t = System.currentTimeMillis()
                val dt = (t - lastT).coerceAtLeast(1)
                val levels = AppAudioPreview.liveLevels()
                // 输入电平：这是**麦克风真实 RMS**（AppAudioPreview 每 20ms 更新一次
                // inputLevel）。诊断已证实它不为 0：真机实测 p50=0.053 / p90=0.231。
                //
                // 显示成 "−∞ dB" 的原因在 levelToDb()：阈值 v>0.03 才换算 dB，
                // 而 0.03 以下一律显示 −∞。用户说话时的 0.02~0.03 低音量段
                // 就会被显示成 −∞，视觉上等同于"输入一直是 0"。
                // 这里把**原始 RMS** 一并记录，让诊断能区分"真没信号"和"阈值太高"。
                _inputLevelRaw.value = levels.first
                _inputLevel.value = levels.first
                _outputLevel.value = levels.second
                _inferenceBlockMs.value = AppAudioPreview.lastBlockMs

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

                // 引擎每块耗时明细（gen 是否真的走 HTP，看这里）
                // 【v0.3.4 流畅度】pyOnnxInfo() 是跨语言调用（Kotlin → Chaquopy → Python），
                // 实测有 1~5ms 抖动。原来在默认 Main 上下文里每秒调一次，
                // 会让总线页每秒出现一次细微掉帧。搬到 IO。
                //
                // 【P1-A】不能再裸调 pyOnnxInfo()：
                //   它是读 Python 模块级全局（_ROLE / _BLOCK_FAILS…），
                //   与生产 worker 的 push 并发时可能读到半更新状态；
                //   更关键的是它绕过了 pyLock，破坏"同一时刻只有一个线程在 Python 里"。
                //   现在借**当前生产会话自己的 sid** 走 withPy 双重 owner 校验：
                //   · 有会话 → 在 pyLock 内读，与 push 严格串行
                //   · 无会话 → 直接跳过，保留上一次显示的 _engineDetail（不裸查全局）
                //   · 会话刚被取代 → withPy 返回 null，同样跳过
                //   绝不为了读诊断信息而碰/reset Python 状态。
                var rawInfo = "—"
                // 【P1-A】必须搬到 IO：withOwnerPy 会真实抢 pyLock，
                // 而 push 一次持有它长达 ~0.64s（一个推理块）。
                // 在当前（Main）上下文里等锁 = 每秒卡一次主线程。
                val info = withContext(Dispatchers.IO) {
                    PreviewSession.withOwnerPy { core.pyOnnxInfo() }
                }
                if (info != null && info.isNotEmpty()) {
                    rawInfo = info
                    _engineDetail.value = rawInfo.substringAfter("块数=", "—")
                    // 【v223.3 / P1】解析引擎自报的参数生效状态。
                    // 用 indexOf 而非 split，避免状态串里其他字段含同样字样时误判。
                    rawInfo.indexOf("index_loaded=1").let { _indexLoaded.value = it >= 0 }
                    rawInfo.indexOf("prot_effective=1").let { _protEffective.value = it >= 0 }
                    // 【v236 / A5】音频边界错误：直接取自 engineInfo，不做二次推导。
                    audioErrField(rawInfo).let { (n, last) ->
                        _audioErrCount.value = n
                        _audioErrLast.value = last
                    }
                    // 【v224 / R2】解析执行路径三字段。
                    // 失败原因优先级：ctx_ok 不全 → 缺哪个 ctx；否则看 mode 里是否 CPU。
                    _engineMode.value = modeField(rawInfo).takeIf { it != "?" }
                    val f0 = f0BackendField(rawInfo)
                    _f0Backend.value = f0.first
                    _f0BackendReason.value = f0.second
                    _engineCtxOk.value = ctxOkField(rawInfo).trim('"').takeIf { it != "null" }
                    _engineFailReason.value = run {
                        val cs = _engineCtxOk.value
                        if (cs != null) {
                            val p = cs.split('/')
                            val ok = p.getOrNull(0)?.toIntOrNull() ?: 0
                            val tot = p.getOrNull(1)?.toIntOrNull() ?: 0
                            if (tot > 0 && ok < tot) {
                                // 从 ctx_ok=3/4 [hubert:OK/764ms,fromhar:FAIL/528ms] 里
                                // 找出 FAIL 的那个名字
                                val m = Regex("\\[([^\\]]*FAIL[^\\]]*)\\]").find(rawInfo)
                                val names = m?.groupValues?.getOrNull(1)
                                    ?.split(',')?.filter { it.contains("FAIL") }
                                    ?.joinToString(", ") { it.substringBefore(':') }
                                if (!names.isNullOrBlank()) "缺 $names" else "有 ctx 未加载"
                            } else null
                        } else null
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
                    _audioErrCount.value = null
                    _audioErrLast.value = ""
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
                val statusJson = """
{
  "ts": ${System.currentTimeMillis()},
  "engineRunning": ${AppAudioPreview.isRunning()},
  "halActive": ${_halActive.value},
  "injectRunning": ${VirtualMicEngine.isRunning()},
  "injectError": ${VirtualMicEngine.lastError?.let { "\"${it.replace("\"", "'")}\"" } ?: "null"},
  "engineProduced": ${AppAudioPreview.engineProduced},
  "injectWritten": ${AppAudioPreview.injectWritten},
  "engineRate": "${_engineStats.value.replace("\"", "'")}",
  "injectRate": "${_injectStats.value.replace("\"", "'")}",
  "engineInfo": "${rawInfo.replace("\"", "'").replace("\n", " ")}",
  "mode": "${modeField(rawInfo)}",
  "feat": "${featField(rawInfo)}",
  "ctxOk": ${ctxOkField(rawInfo)},
  "ctxSrc": "${ctxSrcField(rawInfo)}",
  "injectTargets": ${_injectTargets.value.map { "\"${it.name}\"" }},
  "captureSource": "${_captureSourceName.value}",
  "rootType": "${_rootType.value}",
  "notice": "${(_notice.value ?: "").replace("\"", "'").replace("\n", " ")}"
}
"""
                // 【审计返工 B1】运行态写入改走带状态复核的统一单写入器：
                // 与停机终态共用同一把锁，迟到的运行态写入不会覆写停机终态；
                // 且原子替换消灭了 writeText 的半截文件风险。
                withContext(Dispatchers.IO) {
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
                    val tj = withContext(Dispatchers.IO) {
                        PreviewSession.withOwnerPy { core.pyOnnxBlockTimingsJson() }
                    }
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
    suspend fun selfTestInject(): String {
        if (!VirtualMicEngine.isRunning()) return "请先开启注入通道"
        val targets = _injectTargets.value.toList()
        if (targets.isEmpty()) return "没有启用任何注入目标"

        // 【v223.3 / I2】自检必须"引擎真的在产出"才有意义。
        // 之前 0/6 全红的真机数据里，同一时刻 engineProduced=0、injectWritten=0，
        // 目标端读到的只是噪声底（RMS 3~59，而门限是 300）——
        // 那不是"覆盖不了"，是根本没有信号可覆盖。没有信号的 0/6 会误导判断，
        // 所以这里直接拦下并说明要做什么。（返回值仍是纯文本，格式沿用原有约定。）
        val produced = AppAudioPreview.engineProduced
        val written = AppAudioPreview.injectWritten
        if (produced <= 0L || written <= 0L) {
            return "请先启动变声并说几句话，再点自检\n" +
                "（现在引擎输出 $produced 样本、注入写入 $written 样本，" +
                "没有信号时自检结果必然是 0）"
        }

        // 关键：整体放 IO 线程。subprocess + 2.5 秒阻塞绝不能碰主线程。
        val result = withContext(Dispatchers.IO) {
            VirtualMicEngine.selfTestAll(targets.map { it.preset })
        }

        if (result.isEmpty()) {
            val why = VirtualMicEngine.lastError ?: "探针未就绪"
            return "无法自检：$why\n（自检需要 root 才能以独立 uid 读回注入内容）"
        }

        val sb = StringBuilder()
        var passCount = 0
        for (t in targets) {
            val rms = result[t.preset] ?: continue
            val ok = rms > 300
            if (ok) passCount++
            val mark = when {
                rms == -1.0 -> "❌"
                rms == -2.0 -> "❌"
                ok -> "✅"
                rms > 100 -> "⚠️"
                else -> "❌"
            }
            sb.append("$mark ${t.label}：")
            when {
                rms == -1.0 -> sb.append("打不开录音端")
                rms == -2.0 -> sb.append("录音异常")
                else -> sb.append("RMS=${"%.0f".format(rms)}")
            }
            sb.append("\n")
        }
        sb.append("\n通过 $passCount/${targets.size} 类")
        if (passCount < targets.size) {
            sb.append("\n未通过的类别，对应应用会听到原始麦克风。")
            sb.append("\n（自检由 root 起独立进程读取，和微信/录音机同一视角）")
        }
        val out = sb.toString().trim()
        runCatching {
            val f = java.io.File(getApplication<Application>().filesDir,
                                "rvc_selftest.txt")
            withContext(Dispatchers.IO) { f.writeText(out) }
        }
        return out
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

    /**
     * 【v236 / A5】从 engineInfo 里取出音频错误计数与最近原因。
     *
     * 为什么必须显示到 UI 而不是只写日志：
     *   `[wire] 非 bytes（jarray('B')）` 这行在日志里存在了三周没人处理，
     *   因为日志会被每 20ms 一条的 `[gain]` 冲掉，而且措辞看起来像普通诊断。
     *   把它变成 engineInfo 里一个**始终存在**的字段，UI 才会被动展示，
     *   用户/我也才有机会在出问题的那一秒看到它。
     *
     * 返回 (次数, 最近原因)。解析不到返回 (0, "") —— 表示"引擎没报过错"，
     * 而不是"未知"，因为 info() 现在无条件带这个字段。
     */
    private fun audioErrField(info: String): Pair<Int, String> {
        val i = info.indexOf("audio_err=")
        if (i < 0) return 0 to ""
        val rest = info.substring(i + 10)
        val m = Regex("^(\\d+)").find(rest) ?: return 0 to ""
        val n = m.groupValues[1].toIntOrNull() ?: 0
        val rm = Regex("（最近: ([^）]*)）").find(rest)
        return n to (rm?.groupValues?.get(1) ?: "")
    }

}

