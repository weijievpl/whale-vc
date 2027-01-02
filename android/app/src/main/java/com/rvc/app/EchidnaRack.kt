package com.rvc.app

import com.rvc.app.nativeengine.RmsEnvelopeMix
import com.rvc.app.rack.Band
import com.rvc.app.rack.ProRack
import com.rvc.app.rack.RackCodec

/**
 * Native, allocation-free DSP rack.
 *
 * 【声学 B1】拆成前后两级：
 * - 前级（采集线程，送进 RVC 之前）：只留高通 + 噪声门，清理麦克风底噪；
 * - 后级（合成线程 emit 内、交给输出环之前）：EQ / 压缩 / 混响 / 限幅作用在**变声后**的声音上。
 * 以前全部在前级：EQ 改不到变声后的音色，混响尾巴和提亮的齿音还会被 HuBERT 转成金属杂音。
 * 同一套参数（预设与滑块）原样沿用，只是各模块换了位置，旧预设无需迁移数据。
 */
object EchidnaRack {
    /** 前级高通上限：低于最低的男声基频（低沉男声约 65–80Hz 起），只滤空调 / 手持隆隆声。 */
    const val PRE_HIGHPASS_MAX_HZ = 60f
    @Volatile
    private var loaded = false

    init {
        loaded = try {
            System.loadLibrary("whale_dsp")
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * PR-D3C：原生机架句柄放进 RCU 槽。采集线程的 [process] / [configure] 无锁借用句柄；
     * [ensureEngine] / [release]（会话启停线程）只串行化彼此，换下的旧句柄在最后一个借用者归还后才 nativeDestroy，
     * 采集线程不再与建 / 拆引擎争同一把 `@Synchronized` 锁，也不会用到已销毁的句柄。
     */
    private val engine = QuiescentSlot<Long> { h -> nativeDestroy(h) }
    private val lifecycleLock = Any()
    /** 【声学 B1】后级句柄：只由合成线程借用（处理 + 应用挂起的配置）。 */
    private val postEngine = QuiescentSlot<Long> { h -> nativeDestroy(h) }
    private val postPending = java.util.concurrent.atomic.AtomicReference<String?>(null)

    /** 后级一次处理整块合成输出：最大档位（省电 500ms）为 24,000 个采样。 */
    const val POST_MAX_FRAMES = 24_000
    /** T-205：五段均衡原来写死的频率和宽窄；没有单独记过的机架都按它。 */
    val EQ_HZ = listOf(120f, 400f, 1000f, 3000f, 8000f)
    val EQ_Q = List(5) { 0.9f }
    /** 压缩原来写死的快慢（毫秒）。 */
    const val COMP_ATTACK_MS = 5f
    const val COMP_RELEASE_MS = 100f
    /** 【声学 B2】去齿音分频点与最大压低量（与 whale_dsp_rack.hpp 的默认值一致）。 */
    /** 去齿音分频点：女声齿音主能量在 6–8kHz；6.5kHz 起压，5.5–6.5kHz 的清亮感不再被一起压掉（触发时也不发闷）。 */
    const val DEESSER_HZ = 6500f
    const val DEESSER_MAX_CUT_DB = 10f

    /** 机架分不分前后级。一律分（T-231 起不再给开关）；只有单测会关掉它，对照以前全放在变声前的配置。 */
    @Volatile var splitStages: Boolean = true

    /** 送给前级（采集线程）的配置：拆分时只含高通 + 门，否则为旧的全量配置。 */
    fun captureJson(p: Params): String = if (splitStages) p.toPreJson() else p.unsplit().toJson()

    val available: Boolean get() = loaded

    fun load(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("whale_dsp")
            loaded = true
            true
        } catch (_: Throwable) {
            false
        }
    }

    // 与 whale_dsp_jni.cpp 一一对应，改一边必须同步改另一边。样本数组由原生侧零拷贝借用。
    private external fun nativeCreate(
        sampleRate: Int, channels: Int, quality: Int, maxFrames: Int, json: String,
    ): Long

    /** [input] 与 [output] 可以是同一个数组（原地处理）；[peaks] 非空时带回处理前 / 后的最大绝对值。 */
    private external fun nativeProcess(handle: Long, input: FloatArray, output: FloatArray, frames: Int, peaks: FloatArray?): Int

    /** T-130：音量包络匹配 + 机架，原地、一次跨 JNI。返回非 0 = [buffer] 一个样本都没有改过。 */
    private external fun nativeFinish(
        handle: Long, buffer: FloatArray, frames: Int, inputEnvelope: FloatArray, rate: Float, window: Int,
    ): Int

    private external fun nativeConfigure(handle: Long, json: String): Boolean

    private external fun nativeDestroy(handle: Long)

    private external fun nativeVersion(): Int

    /** Create/recreate the singleton rack. Audio blocks should stay at or below 960 frames. */
    fun ensureEngine(sampleRate: Int = 48000, channels: Int = 1, json: String): Boolean {
        if (!load()) return false
        return synchronized(lifecycleLock) {
            // 先换下旧句柄（若仍被旧采集线程借用，则待其归还后销毁），再建新引擎。
            engine.clear()
            val newHandle = nativeCreate(sampleRate, channels, 0, 4096, json)
            if (newHandle == 0L) return@synchronized false
            engine.install(newHandle)
            true
        }
    }

    /** Called only by the capture thread between process blocks; lock-free borrow of the current handle. */
    fun configure(json: String): Boolean =
        engine.use { h -> runCatching { nativeConfigure(h, json) }.getOrDefault(false) } ?: false

    /**
     * Process one interleaved audio block (capture thread only). Input/output must contain frames * channels samples.
     * [peaks]（长度 2）带回处理前 / 后的最大绝对值，调用方做增益体检时不必再把整块扫两遍。
     */
    fun process(input: FloatArray, output: FloatArray, frames: Int, peaks: FloatArray? = null): Boolean =
        engine.use { h -> nativeProcess(h, input, output, frames, peaks) == 0 } ?: false

    fun release() {
        synchronized(lifecycleLock) {
            engine.clear()
            postEngine.clear()
            postPending.set(null)
        }
    }

    /** 【声学 B1】建后级（会话启动线程）；拆分关闭时不建。 */
    fun ensurePostEngine(sampleRate: Int, json: String): Boolean {
        if (!splitStages || !load()) return false
        return synchronized(lifecycleLock) {
            postEngine.clear()
            postPending.set(null)
            val handle = nativeCreate(sampleRate, 1, 0, POST_MAX_FRAMES, json)
            if (handle == 0L) return@synchronized false
            postEngine.install(handle)
            true
        }
    }

    /** T-205：后级改在播放线程上跑时，合成线程这边一个句柄都不留：一段声音只加工一次。 */
    fun clearPostEngine() = synchronized(lifecycleLock) {
        postEngine.clear()
        postPending.set(null)
    }

    /** 配置线程：挂起一份后级配置，合成线程下一块处理前应用（不与处理并发改系数）。 */
    fun requestPostConfiguration(json: String) {
        postPending.set(json)
    }

    /** 合成线程在处理一块之前调用：把配置线程挂起的那份配置用上。 */
    private fun applyPendingPost(handle: Long) {
        val json = postPending.getAndSet(null) ?: return
        runCatching { nativeConfigure(handle, json) }
    }

    /** 合成线程唯一调用者：先应用挂起的配置，再原地处理整块变声输出。没有后级时原样返回 false。 */
    fun processPost(buffer: FloatArray, frames: Int): Boolean {
        if (!splitStages || frames <= 0 || frames > POST_MAX_FRAMES) return false
        return postEngine.use { h ->
            applyPendingPost(h)
            nativeProcess(h, buffer, buffer, frames, null) == 0
        } ?: false
    }

    /**
     * T-130：[RmsEnvelopeMix.applyWith] 与 [processPost] 合成一次跨 JNI（合成线程唯一调用者）。
     * 没有后级或参数不支持时返回 false，[buffer] 没有动过，调用方分两步照旧处理。
     */
    fun finishPost(buffer: FloatArray, frames: Int, inputEnvelope: FloatArray, rate: Float): Boolean {
        if (!splitStages || frames <= 0 || frames > POST_MAX_FRAMES) return false
        return postEngine.use { h ->
            applyPendingPost(h)
            nativeFinish(h, buffer, frames, inputEnvelope, rate, RmsEnvelopeMix.FRAME) == 0
        } ?: false
    }

    fun version(): Int = if (load()) nativeVersion() else 0

    /**
     * 离线文件变声专用的独立机架实例：自有原生句柄，不经过实时单例的 RCU 槽，与实时会话互不影响。
     * 只由一个线程使用（前级在离线转换线程，后级在离线引擎的合成线程）；用完必须 [close]。
     */
    class Detached internal constructor(handle: Long, val maxFrames: Int) : java.io.Closeable {
        private val handleRef = java.util.concurrent.atomic.AtomicLong(handle)

        /** 原地处理 [frames] 个采样；超过 [maxFrames] 或已关闭时原样返回 false。 */
        fun processInPlace(buffer: FloatArray, frames: Int): Boolean {
            val h = handleRef.get()
            if (h == 0L || frames <= 0 || frames > maxFrames || frames > buffer.size) return false
            return EchidnaRack.nativeProcess(h, buffer, buffer, frames, null) == 0
        }

        /** T-130：同 [EchidnaRack.finishPost]，用本实例自己的句柄。false = [buffer] 没有动过。 */
        fun finishInPlace(buffer: FloatArray, frames: Int, inputEnvelope: FloatArray, rate: Float): Boolean {
            val h = handleRef.get()
            if (h == 0L || frames <= 0 || frames > maxFrames || frames > buffer.size) return false
            return EchidnaRack.nativeFinish(h, buffer, frames, inputEnvelope, rate, RmsEnvelopeMix.FRAME) == 0
        }

        /** 复审 #6：原子取走句柄，多次 / 多线程调用也只销毁一次。 */
        override fun close() {
            val h = handleRef.getAndSet(0L)
            if (h != 0L) EchidnaRack.nativeDestroy(h)
        }
    }

    /** 建一个离线用的独立单声道机架；库不可用或创建失败返回 null（调用方按直通处理）。 */
    fun createDetached(sampleRate: Int, json: String, maxFrames: Int): Detached? {
        if (!load()) return null
        val h = runCatching { nativeCreate(sampleRate, 1, 0, maxFrames, json) }.getOrDefault(0L)
        return if (h == 0L) null else Detached(h, maxFrames)
    }

    /** T-205：参数格式的版本。1 = 均衡频率、压缩快慢还写死的时候，没有这个字段。 */
    const val SCHEMA = 2

    /** Rack controls serialized as the stable native DSP configuration schema. */
    data class Params(
        val masterEnabled: Boolean = true,
        val gateOn: Boolean = false,
        val gateThresholdDb: Float = -50f,
        val gateReleaseMs: Float = 120f,
        val eqOn: Boolean = false,
        // 5 EQ-band gains in dB: bass, low-mid, mid, upper-mid, treble.
        val eqGains: List<Float> = listOf(0f, 0f, 0f, 0f, 0f),
        val compOn: Boolean = false,
        val compThresholdDb: Float = -24f,
        val compRatio: Float = 3f,
        val compMakeupDb: Float = 3f,
        val highpassOn: Boolean = true,
        val highpassHz: Float = 80f,
        val reverbOn: Boolean = false,
        val reverbWetPercent: Float = 12f,
        /** 【声学 B2】去齿音：5.5kHz 以上的齿音带超过门限时按 4:1 压低，最多 10dB；未触发时完全透明。 */
        val deesserOn: Boolean = false,
        val deesserThresholdDb: Float = -30f,
        /** T-205：以下几项原来写死在 C++ 里，默认值就是原来的数。 */
        val eqHz: List<Float> = EQ_HZ,
        val eqQ: List<Float> = EQ_Q,
        val deesserHz: Float = DEESSER_HZ,
        val deesserMaxCutDb: Float = DEESSER_MAX_CUT_DB,
        val compAttackMs: Float = COMP_ATTACK_MS,
        val compReleaseMs: Float = COMP_RELEASE_MS,
        /** 麦克风那一头的高通单独记（0 = 关）；null = 按旧规矩，从 [highpassHz] 里分一份。 */
        val captureHighpassHz: Float? = null,
        /** T-236：机架页上没有的那几样；null = 没有，和以前一样。 */
        val pro: ProRack? = null,
    ) {
        /** 换掉了那五段的均衡；null = 用的就是 [eqHz]、[eqGains]、[eqQ] 那五段。 */
        val proBands: List<Band>? get() = pro?.bands?.takeIf { it.isNotEmpty() }

        /** 麦克风那一头真正用的高通，0 = 关。 */
        val captureHz: Float
            get() = captureHighpassHz ?: if (highpassOn) minOf(highpassHz, PRE_HIGHPASS_MAX_HZ) else 0f

        /** 变声后那一头真正用的高通，0 = 关。 */
        val postHz: Float
            get() = if (highpassOn && (captureHighpassHz != null || highpassHz > PRE_HIGHPASS_MAX_HZ)) highpassHz else 0f

        /** 两头的高通各记各的，听起来不变。改哪一头都不会带动另一头。 */
        internal fun split(): Params =
            copy(captureHighpassHz = captureHz, highpassOn = postHz > 0f, highpassHz = if (postHz > 0f) postHz else highpassHz)

        /** 不分前后级时只有一个高通：取高的那个。旧参数算出来就是它自己。 */
        internal fun unsplit(): Params {
            val one = maxOf(captureHz, postHz)
            return copy(highpassOn = one > 0f, highpassHz = if (one > 0f) one else highpassHz, captureHighpassHz = null)
        }

        /**
         * 【声学 B1】前级：只保留高通与噪声门。
         * 真机事故：「男变女 · 通透」（当时叫「清亮」）把高通设在 110Hz，前级就在麦克风输入上切掉了男低音（80–118Hz）的基频，
         * 音高识别只剩谐波可抓、容易错八度，变声发机械。前级高通最多到 [EchidnaRack.PRE_HIGHPASS_MAX_HZ]（只滤隆隆声），
         * 预设里更高的高通挪到后级，作用在变声后的声音上（女声 / 童声的基频远高于它，听感意图不变）。
         */
        fun toPreJson(sampleRate: Int = 48000): String =
            copy(
                eqOn = false, compOn = false, reverbOn = false, deesserOn = false, pro = null,
                highpassOn = captureHz > 0f, highpassHz = if (captureHz > 0f) captureHz else minOf(highpassHz, EchidnaRack.PRE_HIGHPASS_MAX_HZ),
            ).toJson(sampleRate)

        /** 【声学 B1】后级：EQ / 压缩 / 混响（+ 高于前级上限的那部分高通），作用在变声后的声音上。 */
        fun toPostJson(sampleRate: Int = 48000): String =
            copy(gateOn = false, highpassOn = postHz > 0f).toJson(sampleRate)

        fun toJson(sampleRate: Int = 48000): String {
            val eqBands = EQ_HZ.indices.map { index ->
                "{\"freq_hz\":${eqHz.getOrElse(index) { EQ_HZ[it] }},\"gain_db\":${eqGains.getOrElse(index) { 0f }},\"q\":${eqQ.getOrElse(index) { EQ_Q[it] }}}"
            }
            return buildString {
                append('{')
                append("\"schema\":$SCHEMA,")
                append("\"master_enabled\":$masterEnabled,")
                append("\"gate\":{\"enabled\":$gateOn,\"threshold_db\":$gateThresholdDb,\"release_ms\":$gateReleaseMs},")
                append("\"eq\":{\"enabled\":$eqOn,\"bands\":[${eqBands.joinToString(",")}]},")
                append("\"highpass\":{\"enabled\":$highpassOn,\"frequency_hz\":$highpassHz},")
                append("\"highpass_hz\":$highpassHz,")
                append("\"compressor\":{\"enabled\":$compOn,\"threshold_db\":$compThresholdDb,\"ratio\":$compRatio,\"attack_ms\":$compAttackMs,\"release_ms\":$compReleaseMs,\"makeup_gain_db\":$compMakeupDb},")
                append("\"reverb\":{\"enabled\":$reverbOn,\"wet_percent\":$reverbWetPercent},")
                append("\"reverb_wet\":${reverbWetPercent / 100f},")
                append("\"deesser\":{\"enabled\":$deesserOn,\"threshold_db\":$deesserThresholdDb,\"frequency_hz\":$deesserHz,\"max_cut_db\":$deesserMaxCutDb},")
                captureHighpassHz?.let { append("\"capture_highpass_hz\":$it,") }
                pro?.let { append("\"pro\":${it.toJson()},") }
                append("\"sample_rate\":$sampleRate")
                append('}')
            }
        }
    }

    /** 门限释放时间的默认值与原生收敛区间（与 whale_dsp_rack.hpp 的 clampFinite(5, 2000, 120) 同口径）。 */
    const val GATE_RELEASE_DEFAULT_MS = 120f
    const val GATE_RELEASE_MIN_MS = 5f
    const val GATE_RELEASE_MAX_MS = 2000f
    const val PREF_GATE_RELEASE = "rack_gate_rel"
    private const val PREF_PRO = "rack_pro"

    /**
     * T-107 R1（Astra 规格 P2）：`rack_gate_rel` 的唯一解码口径。缺键 / 读不出 / 非有限值用 120 ms，
     * 有限值收敛到原生 5–2000 ms。冷启动前级（RvcCore）、热下发（RvcViewModel）与离线转换共用，
     * 预设写入的 200 / 220 / 300 ms 不会在冷启动或离线时悄悄回到 120 ms。
     */
    fun decodeGateReleaseMs(raw: Float?): Float = when {
        raw == null || !raw.isFinite() -> GATE_RELEASE_DEFAULT_MS
        else -> raw.coerceIn(GATE_RELEASE_MIN_MS, GATE_RELEASE_MAX_MS)
    }

    fun readGateReleaseMs(prefs: android.content.SharedPreferences): Float = decodeGateReleaseMs(
        if (!prefs.contains(PREF_GATE_RELEASE)) null
        else runCatching { prefs.getFloat(PREF_GATE_RELEASE, GATE_RELEASE_DEFAULT_MS) }.getOrNull(),
    )

    /** 整台机架写进偏好；读回来见 [fromPreferences]。T-205 新增的几项以前没存过，读出来就是原来写死的数，旧机架一个数都不变。 */
    internal fun write(edit: android.content.SharedPreferences.Editor, p: Params) {
        edit.putBoolean("rack_enabled", p.masterEnabled)
        edit.putBoolean("rack_gate_on", p.gateOn).putFloat("rack_gate_th", p.gateThresholdDb).putFloat(PREF_GATE_RELEASE, p.gateReleaseMs)
        edit.putBoolean("rack_eq_on", p.eqOn)
        p.eqGains.forEachIndexed { i, gain -> edit.putFloat("rack_eq$i", gain) }
        edit.putBoolean("rack_comp_on", p.compOn).putFloat("rack_comp_th", p.compThresholdDb)
        edit.putFloat("rack_comp_ratio", p.compRatio).putFloat("rack_comp_makeup", p.compMakeupDb)
        edit.putBoolean("rack_hpf_on", p.highpassOn).putFloat("rack_hpf_hz", p.highpassHz)
        edit.putBoolean("rack_reverb_on", p.reverbOn).putFloat("rack_reverb_wet", p.reverbWetPercent)
        edit.putBoolean("rack_deess_on", p.deesserOn).putFloat("rack_deess_th", p.deesserThresholdDb)
        p.eqHz.forEachIndexed { i, hz -> edit.putFloat("rack_eq_hz$i", hz) }
        p.eqQ.forEachIndexed { i, q -> edit.putFloat("rack_eq_q$i", q) }
        edit.putFloat("rack_deess_hz", p.deesserHz).putFloat("rack_deess_cut", p.deesserMaxCutDb)
        edit.putFloat("rack_comp_att", p.compAttackMs).putFloat("rack_comp_rel", p.compReleaseMs)
        if (p.captureHighpassHz == null) edit.remove("rack_cap_hz") else edit.putFloat("rack_cap_hz", p.captureHighpassHz)
        if (p.pro == null) edit.remove(PREF_PRO) else edit.putString(PREF_PRO, p.pro.toJson())
    }

    fun fromPreferences(prefs: android.content.SharedPreferences): Params = Params(
            masterEnabled = prefs.getBoolean("rack_enabled", false),
            gateOn = prefs.getBoolean("rack_gate_on", false),
            gateThresholdDb = prefs.getFloat("rack_gate_th", -50f),
            gateReleaseMs = readGateReleaseMs(prefs),
            eqOn = prefs.getBoolean("rack_eq_on", false),
            eqGains = (0..4).map { prefs.getFloat("rack_eq$it", 0f) },
            compOn = prefs.getBoolean("rack_comp_on", false),
            compThresholdDb = prefs.getFloat("rack_comp_th", -24f),
            compRatio = prefs.getFloat("rack_comp_ratio", 3f),
            compMakeupDb = prefs.getFloat("rack_comp_makeup", 3f),
            highpassOn = prefs.getBoolean("rack_hpf_on", true),
            highpassHz = prefs.getFloat("rack_hpf_hz", 80f),
            reverbOn = prefs.getBoolean("rack_reverb_on", false),
            reverbWetPercent = prefs.getFloat("rack_reverb_wet", 12f),
            deesserOn = prefs.getBoolean("rack_deess_on", false),
            deesserThresholdDb = prefs.getFloat("rack_deess_th", -30f),
            eqHz = EQ_HZ.indices.map { prefs.getFloat("rack_eq_hz$it", EQ_HZ[it]) },
            eqQ = EQ_Q.indices.map { prefs.getFloat("rack_eq_q$it", EQ_Q[it]) },
            deesserHz = prefs.getFloat("rack_deess_hz", DEESSER_HZ),
            deesserMaxCutDb = prefs.getFloat("rack_deess_cut", DEESSER_MAX_CUT_DB),
            compAttackMs = prefs.getFloat("rack_comp_att", COMP_ATTACK_MS),
            compReleaseMs = prefs.getFloat("rack_comp_rel", COMP_RELEASE_MS),
            captureHighpassHz = if (prefs.contains("rack_cap_hz")) prefs.getFloat("rack_cap_hz", 0f) else null,
            pro = RackCodec.decodePro(prefs.getString(PREF_PRO, null)),
        )
}
