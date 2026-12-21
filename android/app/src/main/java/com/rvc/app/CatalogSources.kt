package com.rvc.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * 内置音色库的「自定义模型仓库」订阅源（纯 JVM：只用 org.json 与 [PublicHttpsUrlPolicy]，不 import android.*）。
 *
 * - 默认只有官方 `weijievpl/whale-vc-models`，**不预置任何第三方源**；官方源始终启用、不可删除；
 * - 用户自行添加的源：必须是公网 HTTPS（443 端口，拒内网 / 本机 / 数字别名，与 #196 同一道边界），
 *   路径以 `.json` 结尾；最多 [MAX_CUSTOM] 个，可单独停用 / 删除；
 * - 自定义源的条目与官方条目走完全相同的解析、封面、试听、SHA-256 校验与下载安装流程；
 *   合并时官方优先，id 冲突的自定义条目被丢弃（防止冒名覆盖官方音色）；
 * - 页面在启用了任何自定义源时常驻 [DISCLAIMER]。
 */
object CatalogSources {
    const val PREF_KEY = "custom_catalog_sources_v1"
    const val MAX_CUSTOM = 8
    const val DISCLAIMER = "自定义仓库内容由源维护者负责，请确保仅使用已获授权的音色模型"

    data class Source(val url: String, val enabled: Boolean = true) {
        val label: String get() = labelOf(url)
    }

    data class Change(val sources: List<Source>, val error: String?)

    /** 规范化并校验用户输入的目录地址；不合规返回 null。会去掉 #片段，保留查询串（如 `?v=2`）。 */
    fun normalize(raw: String?): String? {
        val uri = PublicHttpsUrlPolicy.parse(raw) ?: return null
        val path = uri.rawPath.orEmpty()
        if (!path.lowercase().endsWith(".json")) return null
        val host = uri.host.lowercase().trimEnd('.')
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return "https://$host$path$query"
    }

    /** 卡片 / 列表上显示的来源名：主机名 + 末两级路径。 */
    fun labelOf(url: String): String {
        val uri = PublicHttpsUrlPolicy.parse(url) ?: return url.take(40)
        val segments = uri.rawPath.orEmpty().split('/').filter { it.isNotBlank() }
        val tail = segments.takeLast(2).joinToString("/")
        return (uri.host.lowercase() + if (tail.isNotEmpty()) "/$tail" else "").take(60)
    }

    fun add(current: List<Source>, raw: String, officialUrl: String): Change {
        val url = normalize(raw) ?: return Change(current, "地址无效：需公网 HTTPS（443 端口）且以 .json 结尾的目录地址")
        if (url == normalize(officialUrl) || url == normalize(ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL)) {
            return Change(current, "官方源已默认启用，无需重复添加")
        }
        if (current.any { it.url == url }) return Change(current, "该源已在列表中")
        if (current.size >= MAX_CUSTOM) return Change(current, "最多添加 $MAX_CUSTOM 个自定义源")
        return Change(current + Source(url, enabled = true), null)
    }

    fun setEnabled(current: List<Source>, url: String, enabled: Boolean): List<Source> =
        current.map { if (it.url == url) it.copy(enabled = enabled) else it }

    fun remove(current: List<Source>, url: String): List<Source> = current.filterNot { it.url == url }

    fun encode(sources: List<Source>): String = JSONArray().apply {
        sources.forEach { put(JSONObject().put("url", it.url).put("enabled", it.enabled)) }
    }.toString()

    /** 读取已保存的源：损坏的存储读成空列表，不合规 / 重复的条目丢弃，超过上限的截断。 */
    fun decode(text: String?): List<Source> {
        if (text.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Source>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = normalize(obj.optString("url")) ?: continue
            if (url == normalize(ModelHubNetwork.DEFAULT_GITHUB_CATALOG_URL) || out.any { it.url == url }) continue
            out += Source(url, obj.optBoolean("enabled", true))
            if (out.size >= MAX_CUSTOM) break
        }
        return out
    }

    data class Merged(
        val entries: List<UniversalVoiceCatalog.UniversalVoiceEntry>,
        /** 自定义源条目 id → 来源名（官方条目不在表内）。 */
        val origins: Map<String, String>,
        /** 因与官方或更早的源 id 冲突而丢弃的自定义条目数。 */
        val droppedDuplicates: Int,
        /** 自定义源条目 id → 源地址（停用 / 删除源时按地址剔除）。 */
        val originUrls: Map<String, String> = emptyMap(),
    )

    /** 官方在前、自定义按订阅顺序；同 id 先到先得。 */
    fun merge(
        official: List<UniversalVoiceCatalog.UniversalVoiceEntry>,
        customs: List<Pair<Source, List<UniversalVoiceCatalog.UniversalVoiceEntry>>>,
    ): Merged {
        val seen = HashSet<String>()
        val entries = ArrayList<UniversalVoiceCatalog.UniversalVoiceEntry>()
        val origins = LinkedHashMap<String, String>()
        val urls = LinkedHashMap<String, String>()
        for (e in official) if (seen.add(e.id)) entries += e
        var dropped = 0
        for ((source, list) in customs) {
            for (e in list) {
                if (seen.add(e.id)) {
                    entries += e
                    origins[e.id] = source.label
                    urls[e.id] = source.url
                } else {
                    dropped++
                }
            }
        }
        return Merged(entries, origins, dropped, urls)
    }

    /**
     * 复审 #8：目录页的可见状态——条目、来源映射、最近一次**成功**拉到的官方列表、请求代际——
     * 作为一个不可变值一起发布，不会出现「列表是旧的、来源计数是新的」的半更新。
     */
    data class View(
        val entries: List<UniversalVoiceCatalog.UniversalVoiceEntry> = emptyList(),
        /** 自定义源条目 id → 来源名。 */
        val origins: Map<String, String> = emptyMap(),
        /** 自定义源条目 id → 源地址。 */
        val originUrls: Map<String, String> = emptyMap(),
        /** 最近一次成功的官方列表（官方拉取失败时沿用它，绝不把自定义条目混进来）。 */
        val lastOfficial: List<UniversalVoiceCatalog.UniversalVoiceEntry> = emptyList(),
        /** 最新一次刷新请求的代际；只有这一代的结果能被应用。 */
        val requestGen: Long = 0L,
        val droppedDuplicates: Int = 0,
    ) {
        val officialCount: Int get() = entries.size - origins.size
    }

    /** 发起一次刷新：代际 +1，之前所有在途请求的结果作废。 */
    fun beginRefresh(view: View): View = view.copy(requestGen = view.requestGen + 1)

    /**
     * 应用第 [gen] 代刷新结果；不是最新一代返回 null（旧请求不得覆盖新设置）。
     * [currentSources] 是**应用时**的订阅设置：拉取期间被停用 / 删除的源，其条目不会被带回来。
     */
    fun applyRefresh(
        view: View,
        gen: Long,
        official: List<UniversalVoiceCatalog.UniversalVoiceEntry>,
        customs: List<Pair<Source, List<UniversalVoiceCatalog.UniversalVoiceEntry>>>,
        currentSources: List<Source>,
    ): View? {
        if (gen != view.requestGen) return null
        val lastOfficial = official.ifEmpty { view.lastOfficial }
        val enabled = currentSources.filter { it.enabled }.map { it.url }.toSet()
        val merged = merge(lastOfficial, customs.filter { (source, _) -> source.url in enabled })
        return View(merged.entries, merged.origins, merged.originUrls, lastOfficial, gen, merged.droppedDuplicates)
    }

    /** 订阅设置变化：停用 / 删除的源，其条目立刻从可见列表剔除（不等下一次网络刷新）。 */
    fun withSources(view: View, sources: List<Source>): View {
        val enabled = sources.filter { it.enabled }.map { it.url }.toSet()
        val gone = view.originUrls.filterValues { it !in enabled }.keys
        if (gone.isEmpty()) return view
        return view.copy(
            entries = view.entries.filter { it.id !in gone },
            origins = view.origins - gone,
            originUrls = view.originUrls - gone,
        )
    }
}
