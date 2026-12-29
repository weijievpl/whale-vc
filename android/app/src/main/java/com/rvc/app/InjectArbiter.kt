package com.rvc.app

/**
 * 【v0.4.12a / P1-E】按需注入仲裁器。
 *
 * ===== 为什么需要它（真机实测，2026-11-10）=====
 * 旧行为是「用户一开注入 → 立刻注册 6 条 AudioMix 并常驻」。
 * 但注入只在**目标 App 真的在录音**时才有意义，其余时间它只是挂在系统里，
 * 既占住唯一的 LOOP_BACK 策略槽位，也把「本机正在被接管」这个状态常态化。
 *
 * 实测数据（`dumpsys audio` 的 RecordActivityMonitor，root 可读）：
 *   11-10 08:23:17 rec update riid:2713367 uid:10318 src:MIC not silenced pack:com.tencent.mm
 *   11-10 08:24:27 rec update riid:2713391 uid:10327 src:MIC not silenced pack:com.sohu.inputmethod.sogou
 *   11-10 08:22:26 rec start  riid:2713239 uid:10344 src:VOICE_RECOGNITION not silenced pack:com.rvc.app
 * Android 17 换了这一段的标题，每一行的写法没变（见 [InjectRecordCommandPolicy]）。
 * 每行都带 uid / 包名 / 音频源 / 是否被静音，且 start/update/stop 齐全 ——
 * 这就是「谁在录、什么时候停」的权威依据。
 *
 * 对照 MicBoost 的做法（`/storage/emulated/0/Download/实时变声_逆向源码/`）：
 *   `observeRecordings()` 扫录音活动 → 只对目标建 1 条 mix →
 *   `dropPolicyForPassthrough()` 目标一走立刻注销。
 * 本类就是把这条策略做成可测的纯 Kotlin 决策逻辑。
 *
 * ===== 设计约束 =====
 *   · 纯函数、无 Android 依赖 —— 能在 JVM 上真跑，而不是"看代码觉得对"。
 *   · 决策只看"谁在录 + 是否还开着 + 冷却时间"，不产生副作用；
 *     真正开关注入由 ViewModel 执行。这样决策可以被 40+ 条用例钉死。
 *   · 自身与输入法永不作为注入目标：
 *     目标是自己 = 自锁（把自己的采集也接管，等于自己把自己静音）；
 *     目标是输入法 = 无意义（输入法的录音不走通话/语音链路）。
 */
object InjectArbiter {

    /** 一次录音活动记录（来自 RecordActivityMonitor 的一行）。 */
    data class Rec(
        val uid: Int,
        val pkg: String,
        val src: String,
        val silenced: Boolean,
        /** 系统给这一次录音的编号，用来分清同一个 App 的前后两条录音。 */
        val recorder: String = "",
    )

    /** 解析后的单条事件。 */
    data class Event(val kind: Kind, val rec: Rec) {
        enum class Kind { START, UPDATE, STOP }
    }

    /**
     * 仲裁结果。三种动作必须分开，不能合并成"开/关"二分：
     *   · [Open]  目标出现 → 需要（重新）建立注入
     *   · [Keep]  状态不变 → 什么都不做（避免每轮都重建策略）
     *   · [Close] 目标消失且超过冷却 → 注销策略，把系统还给别人
     */
    sealed class Action {
        data class Open(
            val presets: Set<Int>,
            val reason: String,
            val targetUids: Set<Int> = emptySet(),
        ) : Action()
        data class Keep(val reason: String) : Action()
        data class Close(val reason: String) : Action()
    }

    /** AudioRecord 音频源名 → CAPTURE_PRESET 值（AudioAttributes 常量）。 */
    private val SRC_TO_PRESET = mapOf(
        "DEFAULT" to 0,
        "MIC" to 1,
        "VOICE_RECOGNITION" to 6,
        "VOICE_COMMUNICATION" to 7,
        "UNPROCESSED" to 9,
        "CAMCORDER" to 5,
        "VOICE_PERFORMANCE" to 10,
        // REMOTE_SUBMIX 在录音活动里出现时同样需要覆盖
        "REMOTE_SUBMIX" to 8,
    )

    /** src 名 → preset；-1 明确代表无法识别，不能伪装成 DEFAULT(0)。 */
    fun presetOf(src: String): Int = SRC_TO_PRESET[src.trim().uppercase()] ?: -1

    /**
     * 解析一行 `dumpsys audio` 的录音事件。
     *
     * 实际格式（本机实测）：
     *   `11-10 08:23:17:086 rec update riid:2713367 uid:10318 session:2713601 src:MIC not silenced pack:com.tencent.mm`
     *   `11-10 08:23:19:285 rec stop   riid:2713367 uid:10318 ...`
     * 字段顺序不保证，所以按 key 前缀提取，而不是按下标切分。
     * 没停就直接释放（例如录着音的 App 被杀掉）时系统记的是 `rec release`，同样算结束。
     *
     * @return 解析成功返回事件；无关行返回 null（不抛异常 —— 系统日志格式会随版本微调）
     */
    fun parse(line: String): Event? {
        if (!line.contains(" rec ")) return null
        val kind = when {
            line.contains(" rec start ") -> Event.Kind.START
            line.contains(" rec update ") -> Event.Kind.UPDATE
            line.contains(" rec stop ") || line.contains(" rec release ") -> Event.Kind.STOP
            else -> return null
        }
        var uid = -1
        var pkg = ""
        var src = ""
        var silenced = false
        var riid = ""
        var session = ""
        val tokens = line.trim().split(Regex("\\s+"))
        for (i in tokens.indices) {
            val tok = tokens[i]
            when {
                tok.startsWith("uid:") -> uid = tok.removePrefix("uid:").toIntOrNull() ?: -1
                tok.startsWith("src:") -> src = tok.removePrefix("src:")
                tok.startsWith("pack:") -> pkg = tok.removePrefix("pack:")
                tok.startsWith("riid:") -> riid = tok
                tok.startsWith("session:") -> session = tok
                // 真机格式是 "not silenced" / "silenced" 两种。
                // 不能只判 tok == "silenced" —— "not silenced" 里的第二个 token
                // 也叫 "silenced"，会把它误判成被静音（本条由用例 1e 抓到）。
                tok == "silenced" && (i == 0 || tokens[i - 1] != "not") -> silenced = true
            }
        }
        // 没有 uid 或没有 src 的行不是我们关心的录音活动（例如别的日志混进来）
        if (uid < 0 || src.isEmpty()) return null
        // 走原生接口的录音 riid 一律是 -1，改用会话号区分。
        return Event(kind, Rec(uid, pkg, src, silenced, recorder = if (riid == "riid:-1") session else riid))
    }

    /**
     * 按顺序重放事件，得到「此刻仍在录音的 uid → 最后一条记录」。
     *
     * 为什么不直接数 "rec start"：
     *   同一个 uid 可能反复 start/update/stop（搜狗输入法实测 5 秒一轮），
     *   只有把整段日志按序重放才能知道**最终**谁还在录。
     *
     * 按「哪一次录音」记，不按 App 记：连发语音时常常是新的一条先开、上一条后停，
     * 按 App 记会把还在录的当成已经停了，注入随后就在它录到一半时被拆掉。
     */
    fun replay(lines: List<String>): Map<Int, Rec> = recordings(lines).associateBy { it.uid }

    /**
     * 此刻每一路还开着的录音，最近有动静的在最后。同一个应用可能同时开着几路、录音源还不一样：
     * 判断对方听到什么要逐路看，只有决定要不要接管时才按应用合并（[replay]）。
     */
    fun recordings(lines: List<String>): List<Rec> {
        val live = LinkedHashMap<String, Rec>()
        for (raw in lines) {
            val ev = parse(raw) ?: continue
            val key = "${ev.rec.uid} ${ev.rec.recorder}"
            live.remove(key)
            if (ev.kind != Event.Kind.STOP) live[key] = ev.rec
        }
        return live.values.toList()
    }

    /** 绝不应作为变声注入目标的系统保留音频源（如小爱同学常驻 HOTWORD 唤醒词）。 */
    private val IGNORED_SOURCES = setOf(
        "HOTWORD",
        "AUDIO_SOURCE_HOTWORD",
        "ECHO_REFERENCE",
        "VOICE_DOWNLINK",
        "VOICE_UPLINK",
        "FM_TUNER",
    )

    /** 这些包名不算注入目标（输入法 / 系统语音唤醒 / 本 App 自己之外的噪声源）。 */
    private fun isIgnorable(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        val p = pkg.lowercase()
        return p.contains("inputmethod") || p.endsWith(".ime") ||
            p.contains("keyboard") || p.contains("wetype") ||
            p.endsWith(".input") || p.startsWith("input_") ||
            p.contains("voicetrigger") || p.contains("soundtrigger") ||
            p.contains("voiceinteraction") || p.contains("hotword") ||
            p == "com.google.android.googlequicksearchbox"
    }

    /** Android 应用 uid 起点（`Process.FIRST_APPLICATION_UID`）。 */
    const val FIRST_APPLICATION_UID = 10_000

    /** 每个用户的 uid 区间宽度（`UserHandle.PER_USER_RANGE`），用于取 appId 判断分身 / 多用户。 */
    private const val PER_USER_RANGE = 100_000

    /** 鲸变 shell 并发麦（`ShellAudioRecord.REC_UID` = 2000）在录音活动里登记的包名。 */
    const val SHELL_PACKAGE = "com.android.shell"

    /**
     * 只有普通应用 uid（appId ≥ 10000，含分身 / 多用户）才可能成为注入目标。
     * 注入服务 `arm()` 对 uid < 10000 一律拒绝（「目标里有系统应用」），把它们算进目标只会触发注定失败的重建。
     */
    fun isAppUid(uid: Int): Boolean = uid > 0 && uid % PER_USER_RANGE >= FIRST_APPLICATION_UID

    /**
     * 从活动列表里挑出真正的注入目标。
     *
     * PR-B2 之后鲸变自己会在注入进程里用 uid 2000（com.android.shell）开并发麦，它同样出现在
     * RecordActivityMonitor 里。它就是「自己」：当成目标会触发 拆注入 → 杀注入进程（连带 shell 并发麦）→
     * 用 uid 2000 重建（被 arm 拒绝）的死循环，采集同时被前台 App 静音成全零。
     */
    fun targets(active: Map<Int, Rec>, selfUid: Int): List<Rec> = targets(active.values, selfUid)

    fun targets(recordings: Collection<Rec>, selfUid: Int): List<Rec> =
        recordings.filter { r ->
            r.uid > 0 &&
                r.uid != selfUid &&
                isAppUid(r.uid) &&
                r.pkg != SHELL_PACKAGE &&
                r.src.trim().uppercase() !in IGNORED_SOURCES &&
                !isIgnorable(r.pkg)
        }

    /**
     * 核心决策。
     *
     * @param active       当前仍在录音的 uid → 记录（[replay] 的输出）
     * @param selfUid      本 App uid —— 永不作目标（否则会把自己的采集一起接管 = 自锁）
     * @param enabled      用户是否开启了「按需注入」
     * @param open         当前注入通道是否已经开着
     * @param openPresets  当前已注册的 preset 集合（用于判断"要不要重建"）
     * @param nowMs        当前时间
     * @param lastActiveMs 最近一次"有目标在录音"的时间戳
     * @param graceMs      目标停止后的冷却；短于它不急着关，避免微信^^发完一句就断
     * @param openUids     仲裁器上次按目标 UID 建立注入时用的 uid 集合
     * @param routedByUid  当前注入按 uid 接管（Shizuku）：目标 App 换了录音源照样覆盖得到，不用重建
     * @param userOwned    当前开着的注入是用户（手动 / 一键变声 / 改目标热重建）开的，而不是仲裁器开的。
     *                     仲裁器绝不拆用户的注入：拆注入 = 杀注入进程 = 连带杀掉 shell 并发麦，
     *                     前台 App 正在录音时本地采集会被系统静音成全零。
     */
    fun decide(
        active: Map<Int, Rec>,
        selfUid: Int,
        enabled: Boolean,
        open: Boolean,
        openPresets: Set<Int>,
        nowMs: Long,
        lastActiveMs: Long,
        graceMs: Long = DEFAULT_GRACE_MS,
        openUids: Set<Int> = emptySet(),
        userOwned: Boolean = false,
        routedByUid: Boolean = false,
    ): Action {
        if (open && userOwned) return Action.Keep("用户开启的注入通道由用户掌控：仲裁器不重建、不关闭")
        if (!enabled) {
            return if (open) Action.Close("按需注入已关闭") else Action.Keep("未启用")
        }
        val t = targets(active, selfUid)
        if (t.isEmpty()) {
            if (!open) return Action.Keep("没有目标在录音")
            return if (nowMs - lastActiveMs >= graceMs) {
                Action.Close("目标已停止录音超过 ${graceMs}ms")
            } else {
                Action.Keep("目标刚停，冷却中")
            }
        }
        // 目标存在：需要覆盖它们用到的 preset
        val mappedPresets = t.map { presetOf(it.src) }
        val presets = if (mappedPresets.any { it < 0 }) ALL_PRESETS else mappedPresets.toSet()
        if (!open) {
            return Action.Open(
                presets,
                "目标开始录音：${t.joinToString { it.pkg.ifEmpty { "uid=${it.uid}" } }}",
                t.map { it.uid }.toSet(),
            )
        }
        val targetUids = t.map { it.uid }.toSet()
        val sourcesCovered = routedByUid || openPresets.containsAll(presets)
        if (!sourcesCovered || !openUids.containsAll(targetUids)) {
            // 出现了当前规则覆盖不到的目标 / 音频源（例如从微信语音切到录音机）→ 规则必须重建。
            // 已覆盖的目标（含其中一个目标先停）不重建：每次重建都会杀注入进程里的 shell 并发麦，
            // 还会打断对方正在进行的录音（QQ 连发语音时就报「音频被禁止」）。
            // 重建时连同已经覆盖的录音源一起带上，同一个 App 来回换录音源只重建一次。
            return Action.Open(openPresets + presets, "目标/音频源变化 → 重建", targetUids)
        }
        return Action.Keep("目标仍在录音")
    }

    /** 兜底全集：src 未知时按"全都覆盖"，宁可多盖也不要漏。 */
    val ALL_PRESETS: Set<Int> = setOf(0, 1, 5, 6, 7, 8, 9, 10)

    /**
     * 目标停止后的冷却时间，与 [InjectTakeoverHold.WINDOW_MS] 同长：连发语音两条之间常隔好几秒，
     * 注入一直留着，下一条从第一个字起就是变声，也不用在它录音时临时接管。
     * 这是没有专门记录的应用用的；各应用留多久见 [AppCaptureTable]。
     */
    const val DEFAULT_GRACE_MS = MicTiming.KEEP_MS

    /** 轮询周期。1 秒足够跟上"微信点按住说话"这种秒级动作，又不至于吃 CPU。 */
    const val POLL_MS = 1000L
}
