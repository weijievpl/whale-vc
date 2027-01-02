package com.rvc.app

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 每个模型自带的调试预设（v0.2.8）。
 *
 * 设计目标（用户需求原话）：
 *   「每个模型都有一个内置的，就是已经设置好的调试吧」
 *   「让更多人适配那个模型而不是手动调」
 *
 * 三条原则：
 *   1. **开箱即用** —— 选中模型就能出效果，不需要用户碰任何滑块。
 *   2. **按模型独立** —— 每个模型的预设单独存（胡桃的换到别的声音上必然不对）。
 *   3. **可被自动适配覆盖** —— 用户提供 3 分钟人声后，[VoiceProfiler] 会算出
 *      针对"这个说话人"的参数，写入 profile 层，优先于 builtin 层。
 *
 * 三层来源，优先级从高到低：
 *   user   —— 用户手动调过（最高，尊重手动）
 *   auto   —— 3 分钟人声自动适配结果
 *   builtin —— 内置默认（最低，兜底）
 */
data class ModelPreset(
    /** 变调半音数。0 = 不变调；男→女常用 +12，女→男 -12。 */
    val key: Int,
    /** 音量包络混合比 0~1。越小越用模型自己的音量（更"模型音"），越大越贴输入。 */
    val rms: Float,
    /** 音色索引强度 0~1。越大越像参考音色，过大在稀疏索引上会过冲。 */
    val idx: Float,
    /** 保护/降噪强度 0~1。 */
    val prot: Float,
    /** f0 提取方式。 */
    val f0Method: String = "rmvpe",
    /** 来源层：builtin / auto / user。 */
    val source: String = "builtin",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key); put("rms", rms.toDouble()); put("idx", idx.toDouble())
        put("prot", prot.toDouble()); put("f0", f0Method); put("src", source)
    }

    companion object {
        fun fromJson(o: JSONObject): ModelPreset = ModelPreset(
            key = o.optInt("key", 0),
            rms = o.optDouble("rms", 0.25).toFloat(),
            idx = o.optDouble("idx", 0.20).toFloat(),
            prot = o.optDouble("prot", 0.4).toFloat(),
            f0Method = o.optString("f0", "rmvpe"),
            source = o.optString("src", "builtin"),
        )

        /**
         * 内置默认（PR-D2a / P2-13 统一口径，见 nativeengine.VoiceParamDefaults）：
         *   idx=0.30  —— 原生引擎此前一直实际使用的检索率（旧 Python 扫描的 0.20 已不适用）
         *   rms=1.00  —— 直通，保留模型包络，不改变既有听感；拖动滑块才启用包络混合
         *   prot=0.33 —— RVC 官方口径，0.5 为关闭
         */
        val DEFAULT = ModelPreset(
            key = com.rvc.app.nativeengine.VoiceParamDefaults.PITCH.toInt(),
            rms = com.rvc.app.nativeengine.VoiceParamDefaults.RMS_MIX,
            idx = com.rvc.app.nativeengine.VoiceParamDefaults.INDEX_RATE,
            prot = com.rvc.app.nativeengine.VoiceParamDefaults.PROTECT,
            f0Method = "rmvpe",
            source = "builtin",
        )

        private val PITCH_TAG_REGEX = Regex(
            "(?:^|[_\\-\\s(（\\[])(?:p|pitch)([+-]?\\d{1,2})(?=$|[_\\-\\s)）\\].,])",
            RegexOption.IGNORE_CASE,
        )
        private val ST_TAG_REGEX = Regex(
            "(?:^|[_\\-\\s(（\\[])([+-]\\d{1,2})st(?=$|[_\\-\\s)）\\].,])",
            RegexOption.IGNORE_CASE,
        )

        /**
         * 借鉴 rvc-ui-：从模型名/目录名识别半音提示（如 `胡桃_p+12`、`御姐_p-4`、`萝莉_+12st`）。
         * 严格边界匹配，避免把 `v2 / 40k / fp16 / 10240` 等误判为变调值；仅接受 -24..+24。
         */
        fun parsePitchHint(nameOrId: String?): Int? {
            if (nameOrId.isNullOrBlank()) return null
            val cleaned = nameOrId.removePrefix("disk:")
            val raw = PITCH_TAG_REGEX.find(cleaned)?.groupValues?.getOrNull(1)
                ?: ST_TAG_REGEX.find(cleaned)?.groupValues?.getOrNull(1)
                ?: return null
            val semitones = raw.toIntOrNull() ?: return null
            return semitones.takeIf { it in -24..24 }
        }
    }
}

/**
 * 模型预设存储。
 *
 * 文件布局（filesDir/presets/）：
 *   <modelId>.json          该模型的最终预设（三层合并后的结果，读时直接取）
 *   <modelId>.auto.json     3 分钟人声自动适配产出的参数
 *   <modelId>.user.json     用户手动调过的参数
 *   <modelId>.<编号摘要>.pinned.json  改名以前照老名字定下来的音调，见 [PresetStore.keepPitch]
 *
 * 合并规则见 [resolve]。
 */
object PresetStore {
    private const val TAG = "PresetStore"
    private const val DIR = "presets"

    private fun dir(ctx: Context): File = dir(ctx.filesDir)
    private fun dir(home: File): File {
        val d = File(home, DIR)
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun f(ctx: Context, modelId: String, kind: String) = f(ctx.filesDir, modelId, kind)
    private fun f(home: File, modelId: String, kind: String) =
        File(dir(home), "$modelId.$kind.json")

    private fun safeId(modelId: String): String =
        modelId.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifBlank { "default" }

    private fun read(home: File, modelId: String, kind: String): ModelPreset? {
        val file = f(home, safeId(modelId), kind)
        return PresetFiles.read(file) { Log.w(TAG, it) }
    }

    private fun write(ctx: Context, modelId: String, kind: String, p: ModelPreset) = write(ctx.filesDir, modelId, kind, p)
    private fun write(home: File, modelId: String, kind: String, p: ModelPreset) {
        runCatching {
            f(home, safeId(modelId), kind).writeText(p.toJson().toString(2))
        }.onFailure { Log.w(TAG, "写 $kind 失败: $it") }
    }

    /**
     * 解析当前生效预设：user > auto > builtin > filename > default。
     *
     * 注意：不做字段级合并 —— 一旦用户在 UI 上调过任何一个滑块，
     * 整份 user 预设生效。字段级合并会产生"key 来自 user、rms 来自 auto"
     * 这种用户无法理解、也无法复现的组合。
     */
    fun resolve(ctx: Context, modelId: String, displayName: String? = null): ModelPreset = resolve(ctx.filesDir, modelId, displayName)

    internal fun resolve(home: File, modelId: String, displayName: String?): ModelPreset {
        read(home, modelId, "user")?.let { return it }
        read(home, modelId, "auto")?.let { return it }
        read(home, modelId, "builtin")?.let { return it }
        PresetFiles.read(pinned(home, modelId)) { Log.w(TAG, it) }?.let { return it }
        val hintedPitch = ModelPreset.parsePitchHint(displayName)
            ?: ModelPreset.parsePitchHint(modelId)
        if (hintedPitch != null) {
            return ModelPreset.DEFAULT.copy(key = hintedPitch, source = "filename")
        }
        return ModelPreset.DEFAULT
    }

    /**
     * T-237：没调过的音色，音调可能是照名字里的 `_p+12` 来的。名字从 [old] 换成 [next] 会让它变的话，先把原来那一份记成这个音色自己的：
     * 改的是名字，不是声音。没记住返回 false，这时名字不能改。
     */
    internal fun keepPitch(home: File, modelId: String, old: String, next: String): Boolean {
        val now = resolve(home, modelId, old)
        if (resolve(home, modelId, next).key == now.key) return true
        val file = pinned(home, modelId)
        return runCatching { file.writeText(now.copy(source = "builtin").toJson().toString(2)) }.onFailure {
            Log.w(TAG, "记音调失败: $it")
            file.delete()
        }.isSuccess
    }

    /** 音色删掉了：以后装个同名的，照它自己的名字来。 */
    internal fun unpin(home: File, modelId: String) {
        pinned(home, modelId).delete()
    }

    /** [safeId] 会把中文都变成下划线，「甲」和「乙」成了同一个文件；这一份带上编号的摘要，不会串。 */
    private fun pinned(home: File, modelId: String): File {
        val mark = MessageDigest.getInstance("SHA-256").digest(modelId.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
        return f(home, "${safeId(modelId)}.$mark", "pinned")
    }

    /** 保存用户手动预设（会覆盖 auto 的优先级，但 auto 文件保留）。 */
    fun saveUser(ctx: Context, modelId: String, p: ModelPreset) {
        write(ctx, modelId, "user", p.copy(source = "user"))
    }

    /** 保存自动适配结果。 */
    fun saveAuto(ctx: Context, modelId: String, p: ModelPreset) {
        write(ctx, modelId, "auto", p.copy(source = "auto"))
    }

    fun saveBuiltin(ctx: Context, modelId: String, p: ModelPreset) {
        write(ctx, modelId, "builtin", p.copy(source = "builtin"))
    }

    /** 恢复默认：同时清掉 user 和 auto。 */
    fun resetToDefault(ctx: Context, modelId: String) {
        runCatching { f(ctx, safeId(modelId), "user").delete() }
        runCatching { f(ctx, safeId(modelId), "auto").delete() }
    }

    /** 是否有自动适配结果（UI 用来显示"已按你的声音调校"）。 */
    fun hasAuto(ctx: Context, modelId: String): Boolean =
        f(ctx, safeId(modelId), "auto").isFile

    /** 是否有用户手动调整。 */
    fun hasUser(ctx: Context, modelId: String): Boolean =
        f(ctx, safeId(modelId), "user").isFile

    /** 列出所有已存过预设的模型 id（UI 模型列表用）。 */
    fun listModelIds(ctx: Context): List<String> {
        val d = dir(ctx)
        return (d.listFiles() ?: emptyArray()).mapNotNull { file ->
            val n = file.name
            if (!n.endsWith(".json")) return@mapNotNull null
            n.removeSuffix(".json")
                .removeSuffix(".auto")
                .removeSuffix(".user")
                .replace(Regex("\\.[0-9a-f]{16}\\.pinned$"), "")
        }.distinct()
    }
}
