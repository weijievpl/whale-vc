package com.rvc.app.inject

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件裁剪移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/inject/InjectorService.kt，4,906 行），
 * 裁剪范围见报告 §1.4.2（删除清单）。保留的核心：onTransact（含 Binder.clearCallingIdentity
 * 与心跳）、hasRoutingPermission、arm、buildAndRegister、newInjectTrack（src + manual 双路）、
 * writeOutLive（卡住→重建→cyclePolicy）、guardStart/guardExit、纯 PUSH liveLoop 与 ShortRing。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Binder
import android.os.Build
import android.os.Parcel
import android.os.Process
import android.util.Log
import java.io.File
import java.util.concurrent.FutureTask

/**
 * 运行在 **Shizuku 拉起的 shell(uid 2000) 进程**里的麦克风注入与并发采集服务（WhaleVC）。
 *
 * 原理（与 MicMask / GameMicLab / MeKit 逆向结论一致）：
 *  1. AudioMixingRule: setTargetMixRole(MIX_ROLE_INJECTOR) + addMixRule（自动档按录音源 / 手动档 RULE_MATCH_UID）
 *  2. AudioMix: ROUTE_FLAG_LOOP_BACK + 48k/PCM16/立体声
 *  3. AudioManager.registerAudioPolicy(policy)   —— 需要 MODIFY_AUDIO_ROUTING，shell 自带
 *  4. AudioPolicy.createAudioTrackSource(mix)    —— 往这个 AudioTrack 写的 PCM 就是目标 App 录到的声音
 *     （Android 17 上 src 路抛错时改走 manual 手建 AudioTrack，见 newInjectTrack）
 *  5. Shell 并发物理麦采集（PR-B2，移植自 MicMask ShellAudioRecord）：在 uid 2000 shell 进程内以
 *     privacySensitive=false 采集真麦，通过 TX_MIC_START/TX_MIC_PULL/TX_MIC_STOP 传给 App 推理，
 *     避免微信/游戏等前台 App 开麦时 Android 10-17 并发隐私策略将普通 App 采集静音成直线，
 *     同时不让系统录音机误判“麦克风被占用”。
 * 全部 @SystemApi 调用都用反射：这些不在公开 android.jar 里。
 */
class WhaleInjectorService : Binder {

    private val ctx: Context?

    constructor() : super() { ctx = null; guardStart(null) }
    constructor(context: Context) : super() { ctx = context; guardStart(context.packageName) }

    companion object {
        const val TAG = "WhaleInjector"
        const val TX_PING = 1
        const val TX_ARM = 3
        const val TX_DISARM = 5
        const val TX_STATUS = 6
        /** 单向推送：App 把处理后的 48 kHz mono s16le PCM 推给 shell。 */
        const val TX_LIVE_PUSH = 11
        /** 取 shell 侧日志：sinceSeq(long) → nextSeq(long), lines(String[])。 */
        const val TX_LOG_DUMP = 12
        /** 启动 shell 并发真麦采集（uid 2000, privacySensitive=false）：source(int), sampleRate(int) → err(String)。 */
        const val TX_MIC_START = 13
        /** 拉取 shell 真麦 PCM（48 kHz mono s16le）：maxSamples(int) → running(int), bytes(ByteArray)。 */
        const val TX_MIC_PULL = 14
        /** 停止 shell 真麦采集。 */
        const val TX_MIC_STOP = 15
        /**
         * 注入进程看门狗：op(int)
         *  1 = HELLO：appPid(int) + appToken(StrongBinder) → 回 [GUARD_MAGIC] pid(int)；
         *  2 = EXIT：why(String) → 回 [GUARD_MAGIC] pid(int)，随后注销注入、还原并结束本进程；
         *  3 = PID → 回 [GUARD_MAGIC] pid(int)；
         *  4 = 清除换源记录：M1 不支持，回 [GUARD_MAGIC] pid(int) + "不支持"。
         */
        const val TX_GUARD = 29
        /** Shizuku IUserService.destroy 的事务码。 */
        const val TX_DESTROY = 16777115
        const val GUARD_MAGIC = 0x47524431
        /** AudioAttributes.USAGE_VIRTUAL_SOURCE（隐藏常量）。 */
        const val USAGE_VIRTUAL_SOURCE = 15
        const val SR = 48000
        const val FRAME_BYTES = 4 // 立体声 16bit
        /** 每次写 10 ms。 */
        const val CHUNK_BYTES = SR / 100 * FRAME_BYTES
        /** shell 侧真麦采集块大小（20 ms @ 48 kHz = 960 样本，与 AppAudioPreview.INPUT_BLOCK 对齐）。 */
        const val MIC_CHUNK_SAMPLES = 960
        /** 单次 TX_MIC_PULL 允许拉取的最大样本数（100 ms @ 48 kHz）。 */
        const val MIC_MAX_PULL_SAMPLES = 4800
        /** 实时变声写注入轨道单次最多等这么久。 */
        const val WRITE_WAIT_MS = 400L
        /** 已判定卡住后每次写只等这么久，主循环继续按 10 ms 节拍跑。 */
        const val STALL_WAIT_MS = 5L
        /** 卡住恢复滞回：连续写满这么久才算恢复（重建后新轨道先把缓冲写满会被误当「恢复」）。 */
        const val STALL_RECOVER_NS = 3_000_000_000L
        /** 注入中连续这么久没有任何来自 App 的事务 → 开始判断（App 进程仍在 / 令牌未断时只记日志不撤）。 */
        const val GUARD_BEAT_ARMED_MS = 20_000L
        /** 注入中 App 进程还在但这么久没有事务、且 10 min 内没有目标录音 → 视为 App 卡死，撤注入。 */
        const val GUARD_BEAT_STUCK_MS = 30 * 60_000L
        const val GUARD_STUCK_NOREC_MS = 10 * 60_000L
        /** 空闲时这么久没有 App 事务、App 进程又不在 → 视为孤儿进程，退出。 */
        const val GUARD_BEAT_IDLE_MS = 180_000L
    }

    // ------------------------------------------------------------ 状态

    @Volatile private var policy: Any? = null
    @Volatile private var mixObj: Any? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var running = false
    @Volatile private var targetUids = IntArray(0)
    /** 本次 arm 传入的 preset 列表（cyclePolicy 复用；默认写死列表只在 arm 未传 presets 时用）。 */
    @Volatile private var armPresets = intArrayOf(0, 1, 5, 6, 7, 9, 10)
    @Volatile private var baseRecCount = 0
    @Volatile private var scopeAll = false
    /** 自动范围但系统不支持排除规则：为防回录，shell 并发麦将 fail-closed 拒绝启动。 */
    @Volatile private var autoNoExclude = false
    @Volatile private var callerUid = -1
    @Volatile private var phase = "IDLE" // IDLE / WAITING / LIVE
    @Volatile private var lastError = ""
    @Volatile private var lastTrackErr = ""
    @Volatile private var trackWay: String? = null
    @Volatile private var armGen = 0
    @Volatile private var cycling = false
    @Volatile private var nbWrite = true
    /** App 推过来的待注入 PCM（48 kHz mono s16）。满了丢最旧的（ShortRing 语义）。 */
    private val outRing = ShortRing(SR * 2) // 2 s 缓冲
    @Volatile private var liveDropSamples = 0L

    // Shell 侧真麦并发采集状态（代际门 + 单一释放所有者 + 预分配拉取缓冲 + 无障碍并发豁免）
    private val micGate = ShellMicLifecycleGate()
    private val micLock = Any()
    private val micRingLock = Any()
    private val micSignal = Object()
    private val micRing = ShortRing(SR * 2) // 2 s mono 48k 缓冲
    private val micPullLock = Any()
    private val micPullShorts = ShortArray(MIC_CHUNK_SAMPLES)
    private val micPullBytes = ByteArray(MIC_CHUNK_SAMPLES * 2)
    @Volatile private var micRecord: AudioRecord? = null
    @Volatile private var micThread: Thread? = null
    @Volatile private var a11yOn = false
    @Volatile private var a11yKeepThread: Thread? = null
    @Volatile private var a11yLastKey = ""

    // 写出卡住状态（writeOutLive 用）
    @Volatile private var stallT0 = 0L
    @Volatile private var stallDropBytes = 0L
    @Volatile private var stallActs = 0
    @Volatile private var stallActT = 0L
    @Volatile private var stallSnapLogged = false
    @Volatile private var stallOkSince = 0L
    @Volatile private var outBusySinceNs = 0L
    @Volatile private var outHint = ""
    @Volatile private var idleT0 = 0L
    @Volatile private var idleDropBytes = 0L
    /** 目标此刻是否在录音（liveLoop 每 100 ms 轮询 recCount() 缓存，writeOutLive 读它）。 */
    @Volatile private var tgtRecNow = 0
    /** 后台重建注入轨道进行中：这期间注入写出直接丢（不结束变声）。 */
    @Volatile private var trackRebuilding = false
    /** 每次后台重建 +1；超时放弃后迟到建成的轨道按代数作废。 */
    @Volatile private var trackGen = 0
    @Volatile private var nextCycleId = 0L
    @Volatile private var activeCycleId = 0L
    @Volatile private var activeRebuildId = 0L
    /** 最近一次建轨道失败 / 超时的时刻（0 = 没有）。 */
    @Volatile private var trackFailNs = 0L
    private val TRACK_REBUILD_WAIT_MS = 1500L

    // 看门狗状态
    @Volatile private var lastBeatMs = android.os.SystemClock.elapsedRealtime()
    @Volatile private var guardAppPid = -1
    @Volatile private var guardAppUid = -1
    @Volatile private var guardToken: android.os.IBinder? = null
    private val guardExiting = java.util.concurrent.atomic.AtomicBoolean(false)

    private val shellCtx: Context? by lazy { ctx?.let { ShellContext(it) } }
    private val am: AudioManager? by lazy {
        val c = shellCtx ?: return@lazy null
        // 用 shell 包名的 Context 构造 AudioManager，避免带着 com.whalevc.app 的包名去和 uid 2000 对不上
        runCatching {
            AudioManager::class.java.getConstructor(Context::class.java).newInstance(c)
        }.getOrElse { c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    }

    // ------------------------------------------------------------ Binder

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        val callingUidNow = Binder.getCallingUid()
        // 看门狗心跳：App 的任何事务都算；Shizuku 自己（uid 2000/0）的事务不算
        if (if (guardAppUid >= 0) callingUidNow == guardAppUid else callingUidNow >= Process.FIRST_APPLICATION_UID) lastBeatMs = android.os.SystemClock.elapsedRealtime()
        // ⚠️ 必须清掉调用方身份：否则 AudioPolicy 内部 checkCallingOrSelfPermission 查的是
        // App 的 uid（没有 MODIFY_AUDIO_ROUTING），createAudioTrackSource 会直接返回 null。
        val ident = Binder.clearCallingIdentity()
        try { return transactInner(callingUidNow, code, data, reply, flags) } finally { Binder.restoreCallingIdentity(ident) }
    }

    private fun transactInner(callingUidNow: Int, code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == TX_ARM || code == TX_LIVE_PUSH || code == TX_MIC_START || code == TX_MIC_PULL || code == TX_MIC_STOP) {
            val registeredUid = guardAppUid
            if (!LivePushParcelPolicy.allowedCaller(callingUidNow, registeredUid)) {
                slog('W', "拒绝越权事务 TX#$code uid=$callingUidNow registeredAppUid=$registeredUid")
                reply?.writeNoException()
                when (code) {
                    TX_ARM -> reply?.writeString("拒绝调用：调用 UID 与已登记 App 不匹配")
                    TX_MIC_START -> {
                        reply?.writeLong(0L)
                        reply?.writeInt(-1)
                        reply?.writeInt(0)
                        reply?.writeString("拒绝调用：调用 UID 与已登记 App 不匹配")
                    }
                    TX_MIC_PULL -> {
                        reply?.writeInt(0)
                        reply?.writeInt(0)
                    }
                    TX_MIC_STOP -> reply?.writeInt(0)
                }
                return true
            }
        }
        try {
            when (code) {
                TX_DESTROY -> { guardExit("Shizuku 销毁用户服务（TX_DESTROY）"); return true }
                TX_PING -> {
                    reply?.writeNoException()
                    reply?.writeString("uid=${Process.myUid()} pid=${Process.myPid()}")
                    return true
                }
                TX_ARM -> {
                    if (data.dataAvail() < 4) {
                        reply?.writeNoException()
                        reply?.writeString("版本不匹配：TX_ARM 缺少 M1 live 扩展字段")
                        return true
                    }
                    val n = data.readInt().coerceIn(0, 16)
                    if (data.dataAvail() < n * 4 + 12) {
                        reply?.writeNoException()
                        reply?.writeString("版本不匹配：TX_ARM 参数不完整")
                        return true
                    }
                    val uids = IntArray(n) { data.readInt() }
                    val auto = data.readInt() != 0
                    val tmo = data.readLong()
                    if (data.dataAvail() < 8) {
                        reply?.writeNoException()
                        reply?.writeString("版本不匹配：TX_ARM 缺少 preset 扩展字段")
                        return true
                    }
                    val live = data.readInt() != 0 // M1 扩展：上游无此字段，App 侧与 shell 侧必须同版配对
                    val pn = data.readInt()
                    if (pn !in 0..32 || data.dataAvail() < pn * 4) {
                        reply?.writeNoException()
                        reply?.writeString("版本不匹配：TX_ARM presetCount 非法或数据不完整")
                        return true
                    }
                    val presets = IntArray(pn) { data.readInt() } // M1 preset 参数化；限制 0..32 防止畸形 parcel 分配
                    val err = arm(uids, auto, tmo, live, presets)
                    reply?.writeNoException()
                    reply?.writeString(err)
                    return true
                }
                TX_DISARM -> { disarm("app"); reply?.writeNoException(); return true }
                TX_STATUS -> {
                    reply?.writeNoException()
                    reply?.writeInt(if (running) 1 else 0)
                    reply?.writeString(phase)
                    reply?.writeString(lastError)
                    reply?.writeInt(outRing.size() * 1000 / SR)
                    reply?.writeString(trackWay ?: "")
                    return true
                }
                TX_LIVE_PUSH -> {
                    // Inspect the encoded array length before createByteArray allocates its payload.
                    if (data.dataAvail() < 4) {
                        slog('W', "拒绝畸形 TX_LIVE_PUSH：缺少长度前缀")
                        reply?.writeNoException()
                        return true
                    }
                    val lengthPosition = data.dataPosition()
                    val length = data.readInt()
                    data.setDataPosition(lengthPosition)
                    if (!LivePushParcelPolicy.validPayload(length, data.dataAvail())) {
                        slog('W', "拒绝畸形 TX_LIVE_PUSH：length=$length avail=${data.dataAvail()}")
                        reply?.writeNoException()
                        return true
                    }
                    val bytes = ByteArray(length)
                    data.readByteArray(bytes)
                    val k = length / 2
                    val tmp = ShortArray(k) { i -> ((bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)).toShort() }
                    outRing.write(tmp, 0, k)
                    reply?.writeNoException()
                    return true
                }
                TX_LOG_DUMP -> {
                    val since = data.readLong()
                    val (next, lines) = logSince(since)
                    reply?.writeNoException()
                    reply?.writeLong(next)
                    reply?.writeStringArray(lines)
                    return true
                }
                TX_MIC_START -> {
                    if (data.dataAvail() < 8) {
                        reply?.writeNoException()
                        reply?.writeLong(0L)
                        reply?.writeInt(-1)
                        reply?.writeInt(0)
                        reply?.writeString("参数不完整：TX_MIC_START 需要 source 与 sampleRate")
                        return true
                    }
                    val source = data.readInt()
                    val sampleRate = data.readInt()
                    val outcome = startShellMic(source, sampleRate)
                    reply?.writeNoException()
                    reply?.writeLong(outcome.token)
                    reply?.writeInt(outcome.effectiveSource)
                    reply?.writeInt(if (outcome.a11yActive) 1 else 0)
                    reply?.writeString(outcome.error ?: "")
                    return true
                }
                TX_MIC_PULL -> {
                    if (data.dataAvail() < 12) {
                        reply?.writeNoException()
                        reply?.writeInt(0)
                        reply?.writeInt(0)
                        return true
                    }
                    val token = data.readLong()
                    val maxSamples = data.readInt()
                    reply?.writeNoException()
                    if (reply != null) pullShellMicIntoReply(token, maxSamples, reply)
                    return true
                }
                TX_MIC_STOP -> {
                    val token = if (data.dataAvail() >= 8) data.readLong() else 0L
                    stopShellMic(token, "app")
                    reply?.writeNoException()
                    reply?.writeInt(1)
                    return true
                }
                TX_GUARD -> {
                    val op = data.readInt()
                    reply?.writeNoException()
                    reply?.writeInt(GUARD_MAGIC)
                    reply?.writeInt(Process.myPid())
                    when (op) {
                        1 -> {
                            val pid = data.readInt()
                            val tok = runCatching { data.readStrongBinder() }.getOrNull()
                            guardAppUid = callingUidNow
                            callerUid = callingUidNow
                            val visible = WhaleInjectorGuard.appAlive(pid, ctx?.packageName ?: "")
                            if (!visible) slog('W', "看门狗：看不到 App 进程 /proc/$pid（权限或 hidepid），改为只靠令牌死亡与心跳判断")
                            guardAppPid = if (visible) pid else 0
                            lastBeatMs = android.os.SystemClock.elapsedRealtime()
                            if (tok != null && tok !== guardToken) {
                                guardToken = tok
                                runCatching { tok.linkToDeath({ guardExit("App 进程没了（App 令牌 binder 死亡，pid=$pid）") }, 0) }
                                    .onFailure { guardExit("App 进程没了（登记时令牌已失效，pid=$pid）") }
                            }
                        }
                        2 -> { val why = data.readString() ?: ""; Thread({ guardExit(why) }, "guard-exit").apply { isDaemon = true; start() } }
                        3 -> { /* 只回 pid，上面已写 */ }
                        4 -> { reply?.writeString("M1 不支持清除换源记录") }
                    }
                    return true
                }
            }
        } catch (t: Throwable) {
            slog('E', "transact $code 失败", t)
            return false
        }
        return super.onTransact(code, data, reply, flags)
    }

    // ------------------------------------------------------------ 核心

    private fun hasRoutingPermission(): Boolean {
        val c = ctx ?: return false
        return c.checkPermission(
            "android.permission.MODIFY_AUDIO_ROUTING", Process.myPid(), Process.myUid()
        ) == 0
    }

    @Synchronized
    private fun arm(uids: IntArray, auto: Boolean, tmo: Long, live: Boolean = true, presets: IntArray = intArrayOf(0, 1, 5, 6, 7, 9, 10)): String? {
        if (!live) return "M1 只支持实时推送（live），不支持离线放音"
        disarm("re-arm")
        // 系统应用（系统电话 com.android.phone uid 1001 等）不能被注入接管，给人话提示（App 侧已先过滤）
        if (uids.any { it < 10000 }) return "目标里有系统应用（uid ${uids.filter { it < 10000 }.joinToString()}，如系统电话），不能变声：只支持微信、QQ、游戏等网络语音"
        if (Build.VERSION.SDK_INT < 29) return "需要 Android 10 及以上"
        if (!hasRoutingPermission()) return "当前 ROM 的 shell 没有 MODIFY_AUDIO_ROUTING 权限"
        val c = shellCtx ?: return "服务没有拿到 Context（Shizuku 版本过低？）"
        val audioManager = am ?: return "AudioManager 不可用"

        armGen++; cycling = false
        buildAndRegister(uids, c, audioManager, presets)?.let { return it }

        targetUids = uids
        armPresets = presets // cyclePolicy 重新接管时复用同一份 preset 列表，不得回退到写死列表
        baseRecCount = recCount()
        timeoutMs = if (tmo > 0) tmo else 60_000L
        phase = "LIVE"
        lastError = ""
        running = true
        resetStallState()
        worker = Thread({ liveLoop() }, "whale-inject-pcm").apply { isDaemon = true; start() }
        slog('I', "ARMED uids=${uids.joinToString()} presets=[${presets.joinToString()}] baseRec=$baseRecCount auto=$auto outRing=${outRing.size()}")
        return null
    }

    @Volatile private var timeoutMs = 60_000L

    /** 建 AudioPolicy + mix 并注册、建注入轨道；成功返回 null。arm 和 cyclePolicy 共用。preset 由 App 侧传入并遵循用户选择（新配置默认含 MIC=1），不得在本函数内写死。 */
    private fun buildAndRegister(uids: IntArray, c: Context, audioManager: AudioManager, presets: IntArray, expectedToken: InjectorOpToken? = null): String? {
        try {
            if (expectedToken != null && (armGen != expectedToken.armGen || activeCycleId != expectedToken.opId || !running)) return "注入策略代际已失效"
            val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val ruleB = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
            val mixB = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
            val polB = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val I = Integer.TYPE

            val rb = ruleB.getConstructor().newInstance()
            // 新系统：setTargetMixRole(MIX_ROLE_INJECTOR)；老系统回退 setTargetMixType(MIX_TYPE_RECORDERS)
            val roleOk = runCatching {
                ruleB.getMethod("setTargetMixRole", I)
                    .invoke(rb, ruleCls.getField("MIX_ROLE_INJECTOR").getInt(null))
            }.isSuccess
            if (!roleOk) {
                ruleB.getMethod("setTargetMixType", I)
                    .invoke(rb, mixCls.getField("MIX_TYPE_RECORDERS").getInt(null))
            }
            val ruleUid = ruleCls.getField("RULE_MATCH_UID").getInt(null)
            scopeAll = uids.isEmpty()
            autoNoExclude = false
            val rule: Any
            if (!scopeAll) {
                for (u in uids) ruleB.getMethod("addMixRule", I, Any::class.java).invoke(rb, ruleUid, Integer.valueOf(u))
                rule = ruleB.getMethod("build").invoke(rb)
            } else {
                // 自动识别：按录音源接管。preset 列表由 App 侧传入（新配置默认含 MIC=1）；
                // 上游写死 intArrayOf(0, 1, 5, 6, 7, 9, 10)，M1 不得照搬。
                val rulePreset = ruleCls.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null)
                val aab = Class.forName("android.media.AudioAttributes\$Builder")
                for (p in presets) {
                    val b = aab.getConstructor().newInstance()
                    aab.getMethod("setCapturePreset", I).invoke(b, p)
                    val attr = aab.getMethod("build").invoke(b)
                    ruleB.getMethod("addMixRule", I, Any::class.java).invoke(rb, rulePreset, attr)
                }
                // 排除注册注入的 App 调用方与 shell 并发采集 UID，避免自身回录。
                val ex = runCatching {
                    for (u in WhaleInjectorExclusionPolicy.uids(callerUid))
                        ruleB.getMethod("excludeMixRule", I, Any::class.java).invoke(rb, ruleUid, Integer.valueOf(u))
                    for (u in WhaleInjectorExclusionPolicy.shellCaptureUids(ShellAudioRecord.REC_UID, callerUid))
                        ruleB.getMethod("excludeMixRule", I, Any::class.java).invoke(rb, ruleUid, Integer.valueOf(u))
                }
                val built = if (ex.isSuccess) runCatching { ruleB.getMethod("build").invoke(rb) }.getOrNull() else null
                if (built == null) autoNoExclude = true
                rule = built ?: buildPresetRuleNoExclude(ruleB, ruleCls, mixCls, presets)
                slog('I', "自动识别范围：排除规则=${if (autoNoExclude) "不支持" else "已排除 App caller uid=$callerUid + shell uid=${ShellAudioRecord.REC_UID}"}")
            }

            val fmt = AudioFormat.Builder()
                .setSampleRate(SR)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            val mb = mixB.getConstructor(ruleCls).newInstance(rule)
            mixB.getMethod("setRouteFlags", I).invoke(mb, mixCls.getField("ROUTE_FLAG_LOOP_BACK").getInt(null))
            mixB.getMethod("setFormat", AudioFormat::class.java).invoke(mb, fmt)
            val mix = mixB.getMethod("build").invoke(mb)

            val pb = polB.getConstructor(Context::class.java).newInstance(c)
            polB.getMethod("addMix", mixCls).invoke(pb, mix)
            val pol = polB.getMethod("build").invoke(pb)

            val rc = AudioManager::class.java.getMethod("registerAudioPolicy", polCls)
                .invoke(audioManager, pol) as Int
            if (rc != 0) return "registerAudioPolicy 返回 $rc"
            if (expectedToken != null && (armGen != expectedToken.armGen || activeCycleId != expectedToken.opId || !running)) {
                runCatching { AudioManager::class.java.getMethod("unregisterAudioPolicy", polCls).invoke(audioManager, pol) }
                return "注入策略代际已失效"
            }

            val t = newInjectTrack(pol, mix)
            if (t == null || t.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { t?.release() }
                runCatching { AudioManager::class.java.getMethod("unregisterAudioPolicy", polCls).invoke(audioManager, pol) }
                return lastTrackErr.ifEmpty { "注入通道没有初始化（state=${t?.state}）" }
            }
            t.play()
            val committed = synchronized(this) {
                val valid = expectedToken == null ||
                    (running && armGen == expectedToken.armGen && activeCycleId == expectedToken.opId)
                if (valid) {
                    policy = pol
                    mixObj = mix
                    track = t
                }
                valid
            }
            if (!committed) {
                runCatching { t.stop() }; runCatching { t.release() }
                runCatching { AudioManager::class.java.getMethod("unregisterAudioPolicy", polCls).invoke(audioManager, pol) }
                return "注入策略代际已失效"
            }
        } catch (t: Throwable) {
            if (expectedToken == null || (armGen == expectedToken.armGen && activeCycleId == expectedToken.opId && running)) {
                unregister()
            }
            lastError = describe(t)
            slog('E', "arm failed", t)
            return lastError
        }
        return null
    }

    /** 不带排除规则的录音源规则（系统不支持 excludeMixRule 时）。注意：这里去掉 preset 10（上游同款行为）。 */
    private fun buildPresetRuleNoExclude(ruleB: Class<*>, ruleCls: Class<*>, mixCls: Class<*>, presets: IntArray): Any {
        val I = Integer.TYPE
        val rb = ruleB.getConstructor().newInstance()
        val roleOk = runCatching { ruleB.getMethod("setTargetMixRole", I).invoke(rb, ruleCls.getField("MIX_ROLE_INJECTOR").getInt(null)) }.isSuccess
        if (!roleOk) ruleB.getMethod("setTargetMixType", I).invoke(rb, mixCls.getField("MIX_TYPE_RECORDERS").getInt(null))
        val rulePreset = ruleCls.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null)
        val aab = Class.forName("android.media.AudioAttributes\$Builder")
        for (p in presets.filter { it != 10 }) {
            val b = aab.getConstructor().newInstance()
            aab.getMethod("setCapturePreset", I).invoke(b, p)
            ruleB.getMethod("addMixRule", I, Any::class.java).invoke(rb, rulePreset, aab.getMethod("build").invoke(b))
        }
        return ruleB.getMethod("build").invoke(rb)
    }

    /**
     * 建注入轨道（双路，含 Android 17 manual 优先）：
     *  - src：AudioPolicy.createAudioTrackSource(mix)。它内部建 AudioTrack 时不带 Context，
     *    Android 17（一加 PMS110、Redmi 24117RK2CC 实测）在 shell 进程里会抛 Cannot create AudioTrack。
     *  - manual：照 createAudioTrackSource 的做法手建，但带上 Context（AudioTrack.Builder.setContext，API 34+）：
     *    公开 setUsage(USAGE_VIRTUAL_SOURCE) + addTag("addr=<mix registration>")，格式取 mix 的格式，
     *    缓冲 max(minBuf, 2×10ms)，先 LOW_LATENCY 后 NONE。
     *    反射 setSystemUsage(VIRTUAL_SOURCE) 在 Android 17 上报 Invalid system usage 15，所以用公开 setUsage。
     * Android 17+ 先 manual 后 src；34–36 先 src 后 manual；更老只有 src。上次成功的方式会被记住优先。
     */
    private fun newInjectTrack(pol: Any, mix: Any): AudioTrack? {
        lastTrackErr = ""
        val ways = ArrayList<String>()
        val manualOk = Build.VERSION.SDK_INT >= 34
        if (Build.VERSION.SDK_INT >= 37) { if (manualOk) ways += listOf("manual-LL", "manual-NO"); ways += "src" }
        else { ways += "src"; if (manualOk) ways += listOf("manual-LL", "manual-NO") }
        trackWay?.let { w -> if (ways.remove(w)) ways.add(0, w) }
        val errs = ArrayList<String>()
        for (w in ways) {
            val t = runCatching { if (w == "src") srcTrack(pol, mix) else manualTrack(mix, w == "manual-LL") }
                .onFailure { errs += "$w: ${describe(it)}" }.getOrNull()
            if (t != null && t.state == AudioTrack.STATE_INITIALIZED) {
                if (trackWay != w) slog('I', "注入轨道建立方式：$w" + if (errs.isEmpty()) "" else "（之前失败：${errs.joinToString("；")}）")
                trackWay = w
                return t
            }
            if (t != null) { errs += "$w: state=${t.state}"; runCatching { t.release() } }
        }
        lastTrackErr = errs.joinToString("；")
        slog('E', "注入轨道建立失败：$lastTrackErr")
        return null
    }

    /** getRegistration / setContext 走反射，保险起见放开隐藏 API（shell 进程一般本来就不限制）。 */
    private val hiddenApiOnce by lazy {
        runCatching {
            val vm = Class.forName("dalvik.system.VMRuntime")
            val rt = vm.getMethod("getRuntime").invoke(null)
            vm.getMethod("setHiddenApiExemptions", Array<String>::class.java).invoke(rt, arrayOf("L"))
        }
        Unit
    }

    private fun srcTrack(pol: Any, mix: Any): AudioTrack? {
        val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        return polCls.getMethod("createAudioTrackSource", mixCls).invoke(pol, mix) as AudioTrack?
    }

    private fun manualTrack(mix: Any, lowLatency: Boolean): AudioTrack {
        val c = shellCtx ?: throw IllegalStateException("没有 Context")
        hiddenApiOnce
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val reg = mixCls.getMethod("getRegistration").invoke(mix) as String?
        if (reg.isNullOrEmpty()) throw IllegalStateException("拿不到 mix registration")
        val mf = mixCls.getMethod("getFormat").invoke(mix) as AudioFormat
        val ch = if (mf.channelCount == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val tf = AudioFormat.Builder().setSampleRate(mf.sampleRate).setChannelMask(ch).setEncoding(mf.encoding).build()
        val ab = android.media.AudioAttributes.Builder().setUsage(USAGE_VIRTUAL_SOURCE)
        android.media.AudioAttributes.Builder::class.java.getMethod("addTag", String::class.java)
            .invoke(ab, if (reg.startsWith("addr=")) reg else "addr=$reg")
        val minBuf = AudioTrack.getMinBufferSize(tf.sampleRate, ch, tf.encoding)
        val bps = if (tf.encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        val buf = maxOf(minBuf, tf.sampleRate / 100 * (if (ch == AudioFormat.CHANNEL_OUT_MONO) 1 else 2) * bps * 2)
        val b = AudioTrack.Builder().setAudioAttributes(ab.build()).setAudioFormat(tf)
            .setBufferSizeInBytes(buf).setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(if (lowLatency) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY else AudioTrack.PERFORMANCE_MODE_NONE)
        AudioTrack.Builder::class.java.getMethod("setContext", Context::class.java).invoke(b, c)
        return b.build()
    }

    private fun resetStallState() {
        stallT0 = 0L; stallDropBytes = 0L; stallActs = 0; stallActT = 0L
        stallSnapLogged = false; stallOkSince = 0L; outHint = ""
        idleT0 = 0L; idleDropBytes = 0L; nbWrite = true
    }

    /**
     * 写注入轨道：WRITE_NON_BLOCKING，写不完就短暂轮询，单次最多等 [WRITE_WAIT_MS]；
     * 仍写不完 → 丢掉这 10 ms 剩下的部分，进入「卡住」状态（之后每次只等 [STALL_WAIT_MS]，主循环照常按 10 ms 节拍跑）；任何一次写完整即退出卡住状态。
     * 卡住超过 1 s → 记录音频模式 / 当前播放配置 / 前台应用，重建注入轨道；重建后仍卡住 → 重新注册注入策略（cyclePolicy）。
     * 之后每 5 s 再处理一次。写出恢复时记一行（须连续写满 3 s 才算恢复，防重建后缓冲写满的误报）。
     * 返回 false = 结束变声。非阻塞写不被支持（ERROR_BAD_VALUE / 不支持的模式）时本次变声退回阻塞写。
     */
    private fun writeOutLive(b: ByteArray, sizeBytes: Int): Boolean {
        require(sizeBytes in 0..b.size && sizeBytes % FRAME_BYTES == 0)
        if (sizeBytes == 0) return true
        if (cycling || trackRebuilding) { liveDropSamples += sizeBytes / FRAME_BYTES; return true }
        if (!nbWrite) {
            outBusySinceNs = System.nanoTime()
            try { return writeOut(b, sizeBytes, armGen) } finally { outBusySinceNs = 0L }
        }
        var t = track ?: return cycling
        val t0 = System.nanoTime()
        val stalled = stallT0 != 0L
        val idle = tgtRecNow == 0
        // 目标开麦了、之前在空闲丢弃：轨道里压着开麦前的旧声音 → 清掉再写（第一句不带旧尾巴）
        if (!idle && idleT0 != 0L) {
            runCatching { t.pause(); t.flush(); t.play() }
            slog('I', "目标开麦：结束空闲（注入通道 ${(t0 - idleT0) / 1_000_000}ms 没被取声，丢弃 ${idleDropBytes / FRAME_BYTES * 1000 / SR}ms，不算卡住），已清空注入轨道旧数据")
            idleT0 = 0L; idleDropBytes = 0L
        }
        val waitNs = (if (stalled || idle) STALL_WAIT_MS else WRITE_WAIT_MS) * 1_000_000L
        var off = 0
        outBusySinceNs = t0
        try {
            while (off < sizeBytes) {
                val w = try { t.write(b, off, sizeBytes - off, AudioTrack.WRITE_NON_BLOCKING) } catch (e: IllegalArgumentException) { AudioTrack.ERROR_BAD_VALUE }
                if (w < 0) {
                    if (cycling) return true
                    if (w == AudioTrack.ERROR_BAD_VALUE && off == 0) {
                        nbWrite = false
                        slog('W', "注入轨道不支持非阻塞写（$w），本次变声退回阻塞写")
                        return writeOut(b, sizeBytes, armGen)
                    }
                    slog('W', "AudioTrack.write=$w，尝试重建注入轨道")
                    if (!rebuildTrackTimed(TRACK_REBUILD_WAIT_MS)) { lastError = "AudioTrack.write=$w"; return false }
                    t = track ?: return false
                    continue
                }
                off += w
                if (off >= sizeBytes) break
                if (System.nanoTime() - t0 >= waitNs) break
                java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L)
            }
        } finally { outBusySinceNs = 0L }
        val now = System.nanoTime()
        if (off >= sizeBytes) {
            if (stallT0 != 0L) {
                if (stallOkSince == 0L) stallOkSince = now
                if (now - stallOkSince >= STALL_RECOVER_NS) {
                    slog('I', "注入写出恢复：卡了 ${(stallOkSince - stallT0) / 1_000_000}ms，丢弃 ${stallDropBytes / FRAME_BYTES * 1000 / SR}ms 音频，处理 $stallActs 次（已连续写满 3 s）")
                    stallT0 = 0L; stallDropBytes = 0L; stallActs = 0; stallActT = 0L; stallSnapLogged = false; outHint = ""; stallOkSince = 0L
                }
            }
            return true
        }
        liveDropSamples += (sizeBytes - off) / FRAME_BYTES
        if (idle) {
            // 目标没在录音 → 系统不取注入声是正常空闲：静默丢弃，不记卡住、不重建；之前的卡住段作废
            if (idleT0 == 0L) idleT0 = t0
            idleDropBytes += (sizeBytes - off).toLong()
            if (stallT0 != 0L) { stallT0 = 0L; stallDropBytes = 0L; stallActs = 0; stallActT = 0L; stallSnapLogged = false; stallOkSince = 0L; outHint = "" }
            return true
        }
        if (stallT0 == 0L) stallT0 = t0
        stallDropBytes += (sizeBytes - off).toLong()
        val dur = now - stallT0
        if (dur >= 1_000_000_000L) {
            if (!stallSnapLogged) {
                stallSnapLogged = true
                slog('W', "注入写出卡住 ${dur / 1_000_000}ms（注入轨道不再取声音，不是麦克风问题）：${audioSnapshot()}")
            }
            val gap = if (stallActs == 0) 0L else 5_000_000_000L // 同一卡住段内两次处理至少隔 5 s
            if (now - stallActT >= gap) {
                stallActT = now; stallActs++
                outHint = "注入通道不再取声音（可能被游戏或系统接管），正在重建"
                if (stallActs == 2) {
                    slog('W', "注入写出卡住 ${dur / 1_000_000}ms，重建注入轨道后仍卡 → 重新注册注入策略")
                    cyclePolicy("注入写出卡住，撤掉注入后重新接管")
                } else {
                    slog('W', "注入写出卡住 ${dur / 1_000_000}ms → 重建注入轨道（第 $stallActs 次，后台限时 ${TRACK_REBUILD_WAIT_MS}ms）")
                    outBusySinceNs = now
                    val ok = try { rebuildTrackTimed(TRACK_REBUILD_WAIT_MS) } finally { outBusySinceNs = 0L }
                    if (!ok) { slog('W', "注入轨道重建失败 / 超时 → 重新注册注入策略"); cyclePolicy("注入轨道重建失败，撤掉注入后重新接管") }
                }
            }
        }
        return true
    }

    /** 阻塞写回退（注入轨道不支持非阻塞写时用）。 */
    private fun writeOut(b: ByteArray, sizeBytes: Int, expectedArmGen: Int): Boolean {
        val t = track ?: return false
        var off = 0
        while (off < sizeBytes) {
            if (!running || expectedArmGen != armGen || cycling) return true
            val w = runCatching { t.write(b, off, sizeBytes - off, AudioTrack.WRITE_BLOCKING) }.getOrNull() ?: return false
            if (w <= 0) return false
            off += w
        }
        return true
    }

    /** 卡住时的现场：音频模式、当前播放配置（usage/uid/状态）、录音会话、注入方式。 */
    private fun audioSnapshot(): String = runCatching {
        val m = am ?: return@runCatching ""
        val mode = runCatching { m.mode }.getOrDefault(-99)
        val pc = android.media.AudioPlaybackConfiguration::class.java
        fun g(o: Any, n: String) = runCatching { pc.getMethod(n).invoke(o) }.getOrNull()
        val plays = runCatching {
            m.activePlaybackConfigurations.take(12).joinToString(prefix = "[", postfix = "]") { c ->
                val a = c.audioAttributes
                "uid=${g(c, "getClientUid")} usage=${a.usage} content=${a.contentType} 状态=${g(c, "getPlayerState")} 类型=${g(c, "getPlayerType")}"
            }
        }.getOrDefault("?")
        " mode=$mode 播放=$plays 录音=${recDetail()} 注入方式=${trackWay ?: "?"}"
    }.getOrDefault("")

    /** 后台重建注入轨道（限时）：new AudioTrack 阻塞约 9 s 才抛错时不等它，超时直接重新注册策略。 */
    private fun rebuildTrackTimed(waitMs: Long): Boolean {
        if (!running || trackRebuilding) return false
        val rebuildId = synchronized(this) {
            if (trackRebuilding) return@synchronized -1L
            trackRebuilding = true
            ++trackGen
            trackGen.toLong().also { activeRebuildId = it }
        }
        if (rebuildId < 0L) return false
        val token = InjectorOpToken(armGen, rebuildId)
        return try {
            val fut = FutureTask { rebuildTrack(token) }
            Thread(fut, "whale-rebuild-track").apply { isDaemon = true; start() }
            val ok = runCatching { fut.get(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!ok) trackFailNs = System.nanoTime()
            ok && InjectorGenerationPolicy.canCommit(InjectorOpToken(armGen, rebuildId), token, running)
        } finally {
            // The worker clears trackRebuilding only when it actually exits.
        }
    }

    /** 同步重建注入轨道：旧轨 stop/release，新轨 play。失败返回 false（调用方走 cyclePolicy）。 */
    private fun rebuildTrack(token: InjectorOpToken): Boolean = runCatching {
        val pol = policy ?: return false
        val mix = mixObj ?: return false
        val t = newInjectTrack(pol, mix) ?: return false
        if (t.state != AudioTrack.STATE_INITIALIZED) { runCatching { t.release() }; return false }
        t.play()
        val old = synchronized(this) {
            if (!isCurrentRebuildLocked(token)) {
                runCatching { t.stop() }; runCatching { t.release() }
                return@runCatching false
            }
            val previous = track
            track = t
            previous
        }
        runCatching { old?.stop() }; runCatching { old?.release() }
        slog('I', "注入轨道已重建（方式=${trackWay}）")
        true
    }.getOrDefault(false).also {
        synchronized(this) {
            if (activeRebuildId == token.opId) {
                activeRebuildId = 0L
                trackRebuilding = false
            }
        }
    }

    /** Must be checked while holding this monitor immediately before shared-track publication. */
    private fun isCurrentRebuildLocked(token: InjectorOpToken): Boolean =
        running && armGen == token.armGen && trackGen.toLong() == token.opId && activeRebuildId == token.opId

    /** 重新注册注入策略：撤掉注入让对方先开麦（最多等 3 s），再重新接管（最多重试 3 次，间隔 300 ms）。 */
    private fun cyclePolicy(why: String? = null) {
        val token = synchronized(this) {
            if (cycling || !running) return
            cycling = true
            // Retire any timed-out or still-running track rebuild before policy teardown.
            trackGen++
            trackRebuilding = false
            activeRebuildId = 0L
            val cycleId = ++nextCycleId
            activeCycleId = cycleId
            InjectorOpToken(armGen, cycleId)
        }
        val cycleId = token.opId
        Thread({
            try {
                slog('W', (why ?: "重新接管") + " ${recDetail()}，撤掉注入让对方先开麦，再重新接管")
                runCatching { track?.stop() }; runCatching { track?.release() }
                track = null
                unregister()
                val t0 = System.nanoTime()
                while (running && !appRecording() && System.nanoTime() - t0 < 3_000_000_000L) Thread.sleep(20)
                val seen = appRecording()
                Thread.sleep(50)
                if (!running || armGen != token.armGen || activeCycleId != token.opId) return@Thread
                val c = shellCtx; val m = am
                var err: String? = null
                for (i in 0 until 3) {
                    if (!running || armGen != token.armGen || activeCycleId != token.opId) return@Thread
                    err = if (c == null || m == null) "没有 Context" else buildAndRegister(targetUids, c, m, armPresets, token)
                    if (!running || armGen != token.armGen || activeCycleId != token.opId) {
                        unregister()
                        runCatching { track?.stop() }; runCatching { track?.release() }; track = null
                        return@Thread
                    }
                    if (err == null) break
                    slog('W', "重新接管第 ${i + 1} 次失败：$err")
                    unregister()
                    Thread.sleep(300)
                }
                if (err != null) { slog('E', "重新接管失败：$err"); lastError = err; running = false }
                else slog('I', "已重新接管（撤掉 ${(System.nanoTime() - t0) / 1_000_000}ms，${if (seen) "对方已开麦" else "仍没看到对方录音"}）${recDetail()}")
            } catch (t: Throwable) { slog('E', "重新接管出错", t) } finally { if (activeCycleId == cycleId) { activeCycleId = 0L; cycling = false } }
        }, "whale-recycle").apply { isDaemon = true; start() }
    }

    // ------------------------------------------------------------ 纯 PUSH 主循环

    /**
     * 纯 PUSH 主循环：每 10 ms 从 outRing 取 480 个 mono 样本 → 上混成立体声字节 → writeOutLive。
     * 环空时写 ±3 LSB 舒适白噪（约 -80 dBFS，听不见）垫底——**不能写纯 0：微信会把全零数据当成
     * 「麦克风被禁用/录音出错」直接中断**（MicMask InjectorService.kt:850-851 同款注释）。
     * 目标没在录音时 writeOutLive 内部静默丢弃（idle 分支），不记卡住、不重建。
     */
    private fun liveLoop() {
        // 1 s 循环用白噪（立体声，左右同值）
        val noise = ByteArray(SR * FRAME_BYTES)
        run {
            val rnd = java.util.Random()
            var i = 0
            while (i < noise.size) {
                val v = rnd.nextInt(7) - 3
                noise[i] = (v and 0xff).toByte(); noise[i + 1] = ((v shr 8) and 0xff).toByte()
                noise[i + 2] = noise[i]; noise[i + 3] = noise[i + 1]
                i += FRAME_BYTES
            }
        }
        var noisePos = 0
        val mono = ShortArray(SR / 100)
        var lastPollNs = 0L
        var prevTgtRec = 0
        var nextTickNs = System.nanoTime()
        val bytes = ByteArray(CHUNK_BYTES)
        try {
            while (running) {
                val loopT0 = System.nanoTime()
                if (loopT0 - nextTickNs > LiveInjectionBacklogPolicy.DRIFT_REANCHOR_NS) {
                    nextTickNs = loopT0
                }
                if (loopT0 - lastPollNs >= 100_000_000L) {
                    lastPollNs = loopT0
                    val nowRec = recCount()
                    tgtRecNow = nowRec
                    if (nowRec != prevTgtRec) {
                        slog('I', "目标录音变化：$prevTgtRec → $nowRec outRing=${outRing.size() * 1000 / SR}ms ${recDetail()}")
                        if (nowRec > 0 && prevTgtRec == 0) {
                            val trimmed = outRing.trimToLatest(LiveInjectionBacklogPolicy.TARGET_START_KEEP_SAMPLES)
                            runCatching { track?.let { it.pause(); it.flush(); it.play() } }
                            idleT0 = 0L
                            idleDropBytes = 0L
                            slog('I', "目标开始录音：裁掉 ${trimmed * 1000 / SR}ms 旧积压，保留最新 ${LiveInjectionBacklogPolicy.TARGET_START_KEEP_SAMPLES * 1000 / SR}ms")
                        }
                        prevTgtRec = nowRec
                    }
                }
                if (outRing.size() > LiveInjectionBacklogPolicy.MAX_BACKLOG_SAMPLES) {
                    outRing.trimToLatest(LiveInjectionBacklogPolicy.BACKLOG_KEEP_SAMPLES)
                }
                val k = outRing.read(mono, 0, mono.size)
                val byteCount: Int
                if (k > 0) {
                    byteCount = k * FRAME_BYTES
                    for (i in 0 until k) {
                        val v = mono[i].toInt()
                        bytes[4 * i] = (v and 0xff).toByte(); bytes[4 * i + 1] = ((v shr 8) and 0xff).toByte()
                        bytes[4 * i + 2] = bytes[4 * i]; bytes[4 * i + 3] = bytes[4 * i + 1]
                    }
                } else {
                    // 环空：取 10 ms 白噪（循环取用预生成的 1 s 缓冲）
                    byteCount = CHUNK_BYTES
                    for (i in 0 until byteCount) { bytes[i] = noise[noisePos]; if (++noisePos >= noise.size) noisePos = 0 }
                }
                if (!writeOutLive(bytes, byteCount)) { lastError = lastError.ifEmpty { "注入写出失败" }; break }
                nextTickNs = LiveInjectionBacklogPolicy.advanceDeadline(nextTickNs, System.nanoTime())
                var remainingNs = nextTickNs - System.nanoTime()
                while (running && remainingNs > 0L) {
                    java.util.concurrent.locks.LockSupport.parkNanos(remainingNs)
                    remainingNs = nextTickNs - System.nanoTime()
                }
            }
        } catch (t: Throwable) {
            slog('E', "liveLoop 异常", t)
            lastError = describe(t)
        } finally {
            if (running) disarm("liveLoop 结束")
        }
    }

    // ------------------------------------------------------------ Shell 并发物理麦采集（PR-B2.3）

    private data class ShellMicStartOutcome(
        val token: Long,
        val effectiveSource: Int,
        val a11yActive: Boolean,
        val error: String?,
    )

    /** 系统已启用的无障碍服务 uid（移植自 MicMask InjectorService.kt:1145-1151，GPL-3.0）。 */
    private fun sysA11yUids(): List<Int> = runCatching {
        val c = shellCtx ?: return emptyList()
        val v = android.provider.Settings.Secure.getString(c.contentResolver, "enabled_accessibility_services") ?: ""
        v.split(':').mapNotNull { it.substringBefore('/').takeIf { p -> p.isNotBlank() } }.distinct()
            .mapNotNull { p ->
                runCatching { c.packageManager.getPackageUid(p, 0) }.getOrNull()
                    ?: runCatching { c.packageManager.getApplicationInfo(p, 0).uid }.getOrNull()
            }
    }.getOrDefault(emptyList())

    /**
     * 调 AudioSystem.setA11yServicesUids（隐藏 API）将 uid 2000 加入/移出无障碍服务列表
     *（移植自 MicMask InjectorService.kt:1153-1169，GPL-3.0）。
     *
     * AOSP AudioPolicyService 仅对无障碍服务 + VOICE_RECOGNITION(6) 放行并发麦共享：
     * 前台微信按住说话时既不静音本服务，也不让系统录音机报“麦克风被占用”。
     */
    private fun a11yBoost(on: Boolean, quiet: Boolean = false): Boolean = runCatching {
        if (Build.VERSION.SDK_INT < 29) return false
        hiddenApiOnce
        val uids = ShellConcurrentCapturePolicy.buildA11yUidList(sysA11yUids(), on)
        val key = uids.joinToString(",")
        val m = Class.forName("android.media.AudioSystem")
            .getDeclaredMethod("setA11yServicesUids", IntArray::class.java)
        m.isAccessible = true
        val r = m.invoke(null, uids)
        val ok = (r as? Int ?: 0) == 0
        if (ok) a11yOn = on
        if (!quiet || key != a11yLastKey) {
            slog('I', "无障碍 uid ${if (on) "登记" else "还原"} [$key] → $r")
        }
        a11yLastKey = key
        ok
    }.getOrElse {
        if (!quiet) slog('W', "无障碍 uid 登记失败：${describe(it)}")
        false
    }

    private fun stopA11yKeepalive(restoreSystemList: Boolean) {
        val kt = a11yKeepThread
        a11yKeepThread = null
        if (kt != null && kt !== Thread.currentThread()) {
            runCatching { kt.interrupt() }
        }
        if (restoreSystemList && a11yOn) {
            a11yBoost(false)
        }
    }

    /**
     * 在 uid 2000 (com.android.shell) 进程内打开非隐私敏感并发物理麦（非 vivo 机型启用
     * `setA11yServicesUids + VOICE_RECOGNITION(6)`），避免前台微信/游戏开麦时
     * Android 10-17 并发隐私策略把采集静音成全零直线或触发系统录音机“麦克风被占用”。
     */
    private fun startShellMic(source: Int, sampleRate: Int): ShellMicStartOutcome {
        if (!running) return ShellMicStartOutcome(0L, -1, false, "注入通道未就绪，禁止启动 shell 并发麦")
        if (autoNoExclude) {
            return ShellMicStartOutcome(0L, -1, false, "当前系统不支持 UID 排除规则，为防止自激回录已禁用 shell 并发麦")
        }
        val uidNow = Process.myUid()
        if (!ShellMicLifecycleGate.isAllowedShellCaptureUid(uidNow, ShellAudioRecord.REC_UID)) {
            return ShellMicStartOutcome(0L, -1, false, "shell 采集仅允许在 uid=2000 进程运行（当前 uid=$uidNow, recUid=${ShellAudioRecord.REC_UID}）")
        }
        val myToken = micGate.beginStart()
        signalPreviousShellMicStop("restart#$myToken", restoreA11y = false)

        val wantA11y = ShellConcurrentCapturePolicy.shouldPreEnableA11y(
            sdkInt = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            autoNoExclude = autoNoExclude,
        )
        val a11yActive = if (wantA11y) a11yBoost(true) else false
        val effectiveSource = ShellConcurrentCapturePolicy.effectiveCaptureSource(source, a11yActive)

        val sr = if (sampleRate == SR) SR else SR
        val minBuf = AudioRecord.getMinBufferSize(
            sr,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(MIC_CHUNK_SAMPLES * 4)
        val bufBytes = maxOf(minBuf * 2, MIC_CHUNK_SAMPLES * 8 * 2)
        val res = ShellAudioRecord.create(
            source = effectiveSource,
            sampleRate = sr,
            bufBytes = bufBytes,
            ctx = shellCtx,
            forceNativeFallback = false,
            log = ::slog,
        )
        val rec = res.rec ?: run {
            if (a11yActive) a11yBoost(false)
            return ShellMicStartOutcome(0L, effectiveSource, false, res.error.ifEmpty { "shell AudioRecord 创建失败" })
        }
        // 指定机身真麦（MicMask InjectorService.kt:2734-2745 同款）：防止小米把 shell 采集路由到 remote submix。
        runCatching {
            val builtin = am?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                ?.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC }
            if (builtin != null) {
                val ok = rec.setPreferredDevice(builtin)
                slog('I', "shell-mic 指定真麦 ${builtin.type}/${builtin.productName} → $ok")
            }
        }
        val started = runCatching {
            rec.startRecording()
            rec.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrElse { t ->
            runCatching { rec.stop() }
            runCatching { rec.release() }
            if (a11yActive) a11yBoost(false)
            return ShellMicStartOutcome(0L, effectiveSource, false, "shell AudioRecord 启动失败：${describe(t)}")
        }
        if (!started) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
            if (a11yActive) a11yBoost(false)
            return ShellMicStartOutcome(0L, effectiveSource, false, "shell AudioRecord 未进入录音态（state=${rec.recordingState}）")
        }

        val published = synchronized(micLock) {
            if (!micGate.publishIfCurrent(myToken, serviceStillAlive = running && !guardExiting.get())) {
                false
            } else {
                synchronized(micRingLock) { micRing.clear() }
                micRecord = rec
                if (a11yActive) {
                    stopA11yKeepalive(restoreSystemList = false)
                    a11yKeepThread = Thread({
                        try {
                            while (micGate.isActive(myToken)) {
                                Thread.sleep(ShellConcurrentCapturePolicy.A11Y_KEEPALIVE_INTERVAL_MS)
                                if (!micGate.isActive(myToken)) break
                                a11yBoost(true, quiet = true)
                            }
                        } catch (_: InterruptedException) {
                        }
                    }, "whale-a11y-keep-$myToken").apply { isDaemon = true; start() }
                }
                micThread = Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    val readBuf = ShortArray(MIC_CHUNK_SAMPLES)
                    var errCount = 0
                    try {
                        while (micGate.isActive(myToken) && micRecord === rec) {
                            val n = try {
                                rec.read(readBuf, 0, readBuf.size, AudioRecord.READ_BLOCKING)
                            } catch (_: Throwable) {
                                -1
                            }
                            if (!micGate.isActive(myToken) || micRecord !== rec) break
                            if (n > 0) {
                                errCount = 0
                                val wrote = synchronized(micRingLock) {
                                    if (micGate.isActive(myToken)) {
                                        micRing.write(readBuf, 0, n)
                                        true
                                    } else {
                                        false
                                    }
                                }
                                if (!wrote) break
                                synchronized(micSignal) { micSignal.notifyAll() }
                            } else if (n < 0) {
                                if (++errCount >= 3) {
                                    slog('W', "shell-mic#$myToken 读取错误 n=$n，退出采集线程")
                                    break
                                }
                                try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                            } else {
                                try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                            }
                        }
                    } finally {
                        micGate.markReaderExited(myToken)
                        synchronized(micLock) {
                            if (micRecord === rec) {
                                micRecord = null
                                micThread = null
                            }
                        }
                        if (a11yActive && micGate.currentActiveToken() == 0L) {
                            stopA11yKeepalive(restoreSystemList = true)
                        }
                        // 唯一释放所有者：只有读线程退出时释放已启动的 AudioRecord，杜绝与 STOP 并发 release。
                        runCatching { rec.stop() }
                        runCatching { rec.release() }
                        synchronized(micSignal) { micSignal.notifyAll() }
                    }
                }, "whale-shell-mic-$myToken").apply { isDaemon = true; start() }
                true
            }
        }
        if (!published) {
            if (a11yActive && micGate.currentActiveToken() == 0L) stopA11yKeepalive(restoreSystemList = true)
            runCatching { rec.stop() }
            runCatching { rec.release() }
            return ShellMicStartOutcome(0L, effectiveSource, false, "shell-mic 启动已被取消（代际已更替）")
        }
        slog('I', "shell-mic#$myToken 启动成功：src=$effectiveSource(req=$source) a11y=$a11yActive sr=$sr path=${res.path} uid=${ShellAudioRecord.REC_UID}")
        return ShellMicStartOutcome(myToken, effectiveSource, a11yActive, null)
    }

    /** 通知前一代读线程停读并自行在 finally 释放，不阻塞 Binder 或持锁 join。 */
    private fun signalPreviousShellMicStop(why: String, restoreA11y: Boolean = true) {
        val oldRec: AudioRecord?
        val oldThread: Thread?
        synchronized(micLock) {
            oldRec = micRecord
            oldThread = micThread
            micRecord = null
            micThread = null
        }
        stopA11yKeepalive(restoreSystemList = restoreA11y)
        if (oldRec != null || oldThread != null) {
            slog('I', "shell-mic 通知停止 ($why)")
            runCatching { oldRec?.stop() }
            synchronized(micSignal) { micSignal.notifyAll() }
            if (oldThread != null && oldThread !== Thread.currentThread()) {
                runCatching { oldThread.interrupt() }
            }
        }
        synchronized(micRingLock) { micRing.clear() }
    }

    /**
     * 拉取 shell 真麦 PCM（48 kHz mono s16le）并直接写入 [reply]：
     * - 校验 [expectedToken]，陈旧会话立刻返回 active=0, count=0（不等待）；
     * - 最多阻塞等待 18 ms（严格小于 20 ms 采集周期）；
     * - 复用预分配 [micPullShorts]/[micPullBytes]，热路径零业务层数组分配。
     */
    private fun pullShellMicIntoReply(expectedToken: Long, maxSamples: Int, reply: Parcel) {
        if (!micGate.isActive(expectedToken)) {
            reply.writeInt(0)
            reply.writeInt(0)
            return
        }
        val want = maxSamples.coerceIn(1, MIC_CHUNK_SAMPLES)
        val deadlineNs = System.nanoTime() + 18_000_000L
        synchronized(micSignal) {
            while (micGate.isActive(expectedToken) && micRing.size() < want) {
                val remMs = (deadlineNs - System.nanoTime()) / 1_000_000L
                if (remMs <= 0L) break
                try {
                    micSignal.wait(remMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        if (!micGate.isActive(expectedToken)) {
            reply.writeInt(0)
            reply.writeInt(0)
            return
        }
        synchronized(micPullLock) {
            val got = synchronized(micRingLock) {
                if (micGate.isActive(expectedToken)) micRing.read(micPullShorts, 0, want) else -1
            }
            if (got < 0 || !micGate.isActive(expectedToken)) {
                reply.writeInt(0)
                reply.writeInt(0)
                return
            }
            reply.writeInt(1)
            reply.writeInt(got)
            if (got > 0) {
                for (i in 0 until got) {
                    val v = micPullShorts[i].toInt()
                    micPullBytes[2 * i] = v.toByte()
                    micPullBytes[2 * i + 1] = (v shr 8).toByte()
                }
                // 固定写入 MIC_CHUNK_SAMPLES * 2 帧长，客户端用预分配 scratchBytes 直接 readByteArray，
                // 满块与部分块均零 ByteArray 分配（客户端只解包前 got 个有效样本）。
                reply.writeByteArray(micPullBytes, 0, micPullBytes.size)
            }
        }
    }

    /**
     * 停止 shell 采集：
     * - expectedToken > 0：仅当 token 匹配当前活跃或创建中代际时才停止（旧会话延迟关闭绝不误停新会话）；
     * - expectedToken == 0：来自 disarm / watchdog 的强制停止，同时作废任何在途 START 并还原无障碍列表。
     * 不在调用线程 join 或 release，避免阻塞 Binder / disarm 及 double-release 竞态。
     */
    private fun stopShellMic(expectedToken: Long, why: String) {
        if (!micGate.requestStop(expectedToken)) return
        signalPreviousShellMicStop("$why token=$expectedToken", restoreA11y = true)
    }

    // ------------------------------------------------------------ 停止 / 注销 / 看门狗

    @Synchronized
    private fun disarm(why: String) {
        synchronized(this) {
            armGen++
            trackGen++
            activeCycleId = 0L
            activeRebuildId = 0L
            cycling = false
            trackRebuilding = false
        }
        stopShellMic(0L, "disarm: $why")
        if (!running && policy == null) return
        running = false
        slog('I', "DISARM ($why)")
        val w = worker
        worker = null
        if (w != null && w !== Thread.currentThread()) runCatching { w.join(500) }
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
        unregister()
        outRing.clear()
        resetStallState()
        phase = "IDLE"
    }

    private fun unregister() {
        val p = policy ?: return
        policy = null
        runCatching {
            val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
            AudioManager::class.java.getMethod("unregisterAudioPolicy", polCls).invoke(am, p)
        }.onFailure { slog('W', "unregisterAudioPolicy failed", it) }
    }

    /** 本进程的包名（guardStart 确定后记下，供 guardExit 的 record() 用；空 = 未确定）。 */
    @Volatile private var pkgName = ""

    /**
     * 从本进程名取包名：自启 / UserService 进程的 nice-name 均为 "<pkg>:injector"，
     * /proc/self/cmdline 即该名字，去掉 ":injector" 后缀即包名。无参构造（Shizuku UserService
     * 实例化，无 Context）时用它，不写死单包名（上游 guardStart(null) 用写死的默认包名，M1 双
     * Flavor 下不允许）。
     */
    private fun pkgFromProcessName(): String? = runCatching {
        File("/proc/self/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray()
            .toString(Charsets.UTF_8).substringBefore(':').takeIf { it.contains('.') }
    }.getOrNull()

    /**
     * shell 注入进程启动时（构造函数里）调用：单例（清掉更早的注入进程）、起看门狗线程。
     * 系统权限模式不适用（M1 没有 priv-app 宿主，服务只在 shell 进程里实例化）。
     * 包名来源：有 Context 时用 ctx.packageName；无参构造时用进程名反推；两者都没有时
     * 不启动单例与看门狗（服务仍可接受事务，但无单例保护——该分支只应在极端异常时出现，
     * 真机验收须确认两路拉起都不走该分支）。
     */
    private fun guardStart(pkg0: String?) {
        val pkg = pkg0 ?: pkgFromProcessName() ?: return
        pkgName = pkg
        slog('I', "注入进程启动：pid=${Process.myPid()} uid=${Process.myUid()} pkg=$pkg")
        if (!WhaleInjectorGuard.acquire(pkg) { lv, m -> slog(lv, m) }) {
            // 已有更新的注入进程：本进程还没注册任何注入，直接结束
            Process.killProcess(Process.myPid())
        }
        Thread({ guardLoop(pkg) }, "whale-injector-guard").apply { isDaemon = true; start() }
    }

    /**
     * 看门狗：每 500 ms 轮询停止请求、App 存活与心跳。
     * 策略（M1 简化版，不含 MicMask 的冻结检测）：
     *  - 收到停止请求 → guardExit；
     *  - App 进程不在（/proc 可见且进程名不对）→ guardExit；
     *  - 注入中、App 进程仍在或令牌未断 → 只记日志、注入继续（vivo/小米把切后台的 App 整个冻结时心跳会停，
     *    此时撤注入是错的；MicMask round10 P0 同款结论）；
     *  - 注入中、App 活着却 30 min 无事务且 10 min 无目标录音 → guardCleanup（App 可能卡死）；
     *  - 空闲 180 s 无事务 → guardExit（孤儿注入进程）。
     */
    private fun guardLoop(pkg: String) {
        var beatWarned = false
        var aliveLogged = false
        var lastTgtRecMs = android.os.SystemClock.elapsedRealtime()
        var lastRecPollMs = 0L
        while (!guardExiting.get()) {
            try { Thread.sleep(500) } catch (_: InterruptedException) { return }
            try {
                WhaleInjectorGuard.stopRequested(pkg)?.let { guardExit(it); return }
                val pid = guardAppPid
                if (pid < 0) continue // App 还没登记（旧 App / 刚连上）：只响应停止请求
                if (pid > 0 && !WhaleInjectorGuard.appAlive(pid, pkg)) { guardExit("App 进程已不在（pid=$pid，可能被一键清理 / 强行停止 / 崩溃）"); return }
                val now = android.os.SystemClock.elapsedRealtime()
                val idle = now - lastBeatMs
                val armed = running || policy != null
                if (idle < GUARD_BEAT_ARMED_MS) {
                    beatWarned = false; aliveLogged = false; lastTgtRecMs = now; continue
                }
                if (armed) {
                    val tok = guardToken
                    val tokAlive = tok?.isBinderAlive == true
                    val appStillThere = pid > 0 || tokAlive
                    if (appStillThere) {
                        if (!aliveLogged) {
                            aliveLogged = true
                            slog('I', "看门狗：注入中 App 已 ${idle / 1000}s 没有事务，但 App 进程仍在（" +
                                (if (pid > 0) "pid=$pid" else "/proc 不可见，令牌未断") + "），注入继续")
                        }
                        if (now - lastRecPollMs >= 5000) { lastRecPollMs = now; if (runCatching { recCount() }.getOrDefault(0) > 0) lastTgtRecMs = now }
                        if (pid > 0 && !beatWarned && idle >= GUARD_BEAT_STUCK_MS && now - lastTgtRecMs >= GUARD_STUCK_NOREC_MS) {
                            beatWarned = true
                            slog('W', "看门狗：注入中 App 已 ${idle / 1000}s 没有任何事务且 ${(now - lastTgtRecMs) / 1000}s 没有目标录音（App 可能卡死），撤掉注入、还原真麦")
                            WhaleInjectorGuard.record(pkg, "App ${idle / 1000}s 无事务且长时间无目标录音（pid=$pid），已撤掉注入")
                            guardCleanup("App 长时间无响应")
                        }
                        continue
                    }
                    if (!beatWarned) {
                        beatWarned = true
                        slog('W', "看门狗：注入中 App 已 ${idle / 1000}s 没有任何事务，看不到 App 进程且令牌已断，撤掉注入、还原真麦")
                        WhaleInjectorGuard.record(pkg, "心跳超时 ${idle / 1000}s（App 进程不可见、令牌已断），已撤掉注入")
                        guardCleanup("App 令牌已断")
                    }
                } else if (idle >= GUARD_BEAT_IDLE_MS) {
                    guardExit("空闲且 App ${idle / 1000}s 没有任何事务（孤儿注入进程）"); return
                }
            } catch (t: Throwable) { slog('W', "看门狗异常：${describe(t)}") }
        }
    }

    /** 注销注入；disarm 卡住（锁被占）时 1.5 s 后直接注销策略。 */
    private fun guardCleanup(why: String) {
        val t = Thread({ runCatching { disarm("guard: $why") } }, "guard-disarm").apply { isDaemon = true; start() }
        runCatching { t.join(1500) }
        if (t.isAlive) {
            slog('W', "看门狗：disarm 1.5 s 没完成（$why），直接注销注入策略")
            running = false
            stopShellMic(0L, "guard-timeout: $why")
            runCatching { track?.stop() }; runCatching { track?.release() }
            runCatching { unregister() }
        }
    }

    /**
     * 注入进程自清理并结束：注销 AudioPolicy、还原，然后 SIGKILL 自己（不走 System.exit 的 atexit / 静态析构，避免卡在 ORT 线程池里）。
     * App 可能已经不在，清理记录同时落文件（[WhaleInjectorGuard.logFor]），App 下次启动 / 连上时导入。
     */
    fun guardExit(why: String) {
        if (!guardExiting.compareAndSet(false, true)) return
        val armed = running || policy != null
        slog('W', "注入进程自清理并退出：pid=${Process.myPid()} 原因=$why 注入中=$armed")
        WhaleInjectorGuard.record(pkgName, "自清理并退出：$why；退出前注入中=$armed")
        guardCleanup(why)
        WhaleInjectorGuard.record(pkgName, "已注销注入并还原，结束进程")
        System.out.flush()
        Process.killProcess(Process.myPid())
    }

    // ------------------------------------------------------------ 目标录音探测（最小集）

    /** 其他应用的录音数（不算 shell 自己和 WhaleVC；系统隐藏 uid 时只能全算上）。 */
    private fun recCount(): Int = runCatching {
        val list = am?.activeRecordingConfigurations ?: return 0
        val getUid = android.media.AudioRecordingConfiguration::class.java.getMethod("getClientUid")
        list.count { val u = getUid.invoke(it) as Int
            if (u == Process.myUid() || u == ShellAudioRecord.REC_UID || (u == callerUid && u >= 0) || telephonyRec(it)) false
            else if (!scopeAll && u >= 0) u in targetUids else true }
    }.getOrDefault(0)

    /** 目标有没有在录音。优先按 uid 认；系统把 uid 藏起来（全是 -1）时退而求其次：ARM 之后录音会话数变多了，就当是目标开始录了。 */
    private fun isTargetRecording(): Boolean {
        val m = am ?: return false
        return runCatching {
            val list = m.activeRecordingConfigurations
            val getUid = android.media.AudioRecordingConfiguration::class.java.getMethod("getClientUid")
            val us = list.map { getUid.invoke(it) as Int }
            when {
                scopeAll && us.any { it >= 10000 && it != callerUid } -> true
                !scopeAll && us.any { it in targetUids } -> true
                else -> recCount() > baseRecCount
            }
        }.getOrDefault(false)
    }

    /** 当前有目标在录音（cyclePolicy 的“对方已开麦”判断用）。 */
    private fun appRecording(): Boolean = recCount() > 0

    /** 运营商通话录音（录音源 2/3/4 或设备 TYPE_TELEPHONY=18）走基带，AudioPolicy 注入接管不了，不算变声目标。 */
    private fun telephonyRec(r: Any): Boolean = runCatching {
        val c = android.media.AudioRecordingConfiguration::class.java
        val src = c.getMethod("getClientAudioSource").invoke(r) as? Int ?: -1
        if (src == 2 || src == 3 || src == 4) return true
        val dev = c.getMethod("getAudioDevice").invoke(r) as? android.media.AudioDeviceInfo
        dev?.type == 18
    }.getOrDefault(false)

    /** 当前所有录音会话：uid、包名、录音源、是否被系统静音（排查用）。 */
    private fun recDetail(): String = runCatching {
        val list = am?.activeRecordingConfigurations ?: return ""
        val c = android.media.AudioRecordingConfiguration::class.java
        fun g(o: Any, m: String) = runCatching { c.getMethod(m).invoke(o) }.getOrNull()
        val pm = shellCtx?.packageManager
        list.joinToString(prefix = "[", postfix = "]") { r ->
            val uid = g(r, "getClientUid") as? Int ?: -1
            val pkg = g(r, "getClientPackageName") ?: runCatching { pm?.getNameForUid(uid) }.getOrNull()
            "uid=$uid $pkg src=${g(r, "getClientAudioSource")} 静音=${g(r, "isClientSilenced")} 设备=${(g(r, "getAudioDevice") as? android.media.AudioDeviceInfo)?.type}"
        }
    }.getOrDefault("")

    // ------------------------------------------------------------ 日志

    private val logFmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
    private val logRing = ArrayDeque<Pair<Long, String>>()
    @Volatile private var logSeq = 0L

    private fun slog(level: Char, msg: String, t: Throwable? = null) {
        when (level) { 'E' -> Log.e(TAG, msg, t); 'W' -> Log.w(TAG, msg, t); else -> Log.i(TAG, msg) }
        val line = synchronized(logFmt) { logFmt.format(java.util.Date()) } + " $level [shell/${Thread.currentThread().name}] " + msg +
            (if (t != null) "\n" + Log.getStackTraceString(t) else "")
        synchronized(logRing) {
            logRing.addLast(++logSeq to line)
            while (logRing.size > 2000) logRing.removeFirst()
        }
    }

    private fun logSince(since: Long): Pair<Long, Array<String>> = synchronized(logRing) {
        val out = logRing.filter { it.first > since }.take(500)
        (out.lastOrNull()?.first ?: maxOf(since, logSeq - logRing.size)) to out.map { it.second }.toTypedArray()
    }

    private fun describe(t: Throwable): String {
        val c = generateSequence(t) { it.cause }.last()
        return "${c.javaClass.simpleName}: ${c.message ?: ""}"
    }

    /** 包名伪装成 com.android.shell，和 uid 2000 对得上（MicMask ShellContext，InjectorService.kt:4896-4905，同款做法） */
    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = "com.android.shell"
        override fun getOpPackageName(): String = "com.android.shell"
        override fun getAttributionSource(): AttributionSource {
            if (Build.VERSION.SDK_INT < 31) return super.getAttributionSource()
            return AttributionSource.Builder(2000).setPackageName("com.android.shell").build()
        }
        override fun getApplicationContext(): Context = this
    }
}
