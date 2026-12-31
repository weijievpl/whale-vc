/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 模型库（PR-D2b）的纯 JVM 状态层：角色元数据、分类筛选、几何常量与 ▶ 按钮决策。
 * 这里不依赖 Android / Compose，全部可以在 JVM 单测里直接验证。
 */

/** 角色元数据：分类标签 + 最近一次真实切换到该角色的时间 + 是不是从社区来的。 */
data class RoleMeta(
    val tags: Set<String> = emptySet(),
    val lastUsedAtMs: Long? = null,
    /** 从社区广场导入的；以前导入的没有记，当作本地导入。 */
    val community: Boolean = false,
)

/** 分类标签：三类规范标签 + 别名归一。 */
object RoleTags {
    const val MALE = "男声"
    const val FEMALE = "女声"
    const val CHARACTER = "角色"
    /** 【第四波 8b】全音域：男女声线都能稳定覆盖的模型（官方目录 tags 可直接写「全音域」）。 */
    const val FULL_RANGE = "全音域"

    /** 菜单「编辑分类标签」里可切换的标签，顺序即显示顺序。 */
    val EDITABLE: List<String> = listOf(MALE, FEMALE, CHARACTER, FULL_RANGE)

    const val MAX_TAGS = 8
    const val MAX_TAG_LENGTH = 12

    private val aliases: Map<String, String> = buildMap {
        listOf("男声", "男", "male", "man", "boy", "男性").forEach { put(it, MALE) }
        listOf("女声", "女", "female", "woman", "girl", "女性").forEach { put(it, FEMALE) }
        listOf("角色", "角色模型", "character", "role", "anime", "动漫", "二次元", "游戏", "game", "vtuber").forEach { put(it, CHARACTER) }
        listOf("全音域", "全音域模型", "全音", "full range", "full-range", "fullrange", "wide range").forEach { put(it, FULL_RANGE) }
    }

    /** 归一单个标签；空白返回 null，未知标签保留原文（截断到上限长度）。 */
    fun normalize(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return aliases[trimmed.lowercase()] ?: trimmed.take(MAX_TAG_LENGTH)
    }

    /** 归一一组标签：去重、保序、最多 [MAX_TAGS] 个。 */
    fun normalizeAll(raw: Iterable<String>): Set<String> {
        val out = LinkedHashSet<String>()
        for (tag in raw) {
            val normalized = normalize(tag) ?: continue
            out += normalized
            if (out.size >= MAX_TAGS) break
        }
        return out
    }
}

/** 模型库顶部的分类筛选胶囊。 */
enum class LibraryFilter(val label: String) {
    ALL("全部"),
    MALE(RoleTags.MALE),
    FEMALE(RoleTags.FEMALE),
    CHARACTER(RoleTags.CHARACTER),
    FULL_RANGE(RoleTags.FULL_RANGE),
    RECENT("最近使用"),
}

object ModelLibraryFilter {
    /** 搜索归一：忽略大小写、首尾空白，下划线按空格处理（与卡片显示名一致）。 */
    fun matchesQuery(name: String, query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        val n = name.lowercase()
        return n.contains(q) || n.replace('_', ' ').contains(q)
    }

    /**
     * 按筛选项 + 搜索词过滤。
     * - 全部：保持原有顺序；
     * - 男声 / 女声 / 角色 / 全音域：只看规范化后的标签，没有标签的模型（如刚导入的本地模型）只出现在「全部」；
     * - 最近使用：只显示真正切换过的模型，按切换时间倒序（同时间保持原顺序）。
     */
    fun <T> apply(
        items: List<T>,
        filter: LibraryFilter,
        query: String,
        name: (T) -> String,
        tags: (T) -> Set<String>,
        lastUsedAtMs: (T) -> Long?,
    ): List<T> {
        val searched = items.filter { matchesQuery(name(it), query) }
        return when (filter) {
            LibraryFilter.ALL -> searched
            LibraryFilter.MALE -> searched.filter { RoleTags.MALE in RoleTags.normalizeAll(tags(it)) }
            LibraryFilter.FEMALE -> searched.filter { RoleTags.FEMALE in RoleTags.normalizeAll(tags(it)) }
            LibraryFilter.CHARACTER -> searched.filter { RoleTags.CHARACTER in RoleTags.normalizeAll(tags(it)) }
            LibraryFilter.FULL_RANGE -> searched.filter { RoleTags.FULL_RANGE in RoleTags.normalizeAll(tags(it)) }
            LibraryFilter.RECENT -> searched
                .filter { (lastUsedAtMs(it) ?: 0L) > 0L }
                .sortedByDescending { lastUsedAtMs(it) ?: 0L }
        }
    }
}

/**
 * 角色元数据落盘：`filesDir/model_library/role_meta.json`。
 * 先写同目录临时文件再原子改名；文件缺失或损坏时回退为空表，绝不抛给 UI。
 */
class RoleMetaStore(private val file: File) {

    @Synchronized
    fun load(): Map<String, RoleMeta> {
        if (!file.isFile) return emptyMap()
        return runCatching { decode(file.readText()) }.getOrDefault(emptyMap())
    }

    @Synchronized
    fun markUsed(roleId: String, nowMs: Long): Map<String, RoleMeta> = mutate(roleId) {
        it.copy(lastUsedAtMs = nowMs.coerceAtLeast(1L))
    }

    @Synchronized
    fun setTags(roleId: String, tags: Iterable<String>): Map<String, RoleMeta> = mutate(roleId) {
        it.copy(tags = RoleTags.normalizeAll(tags))
    }

    @Synchronized
    fun markCommunity(roleIds: Collection<String>): Map<String, RoleMeta> {
        var out = load()
        for (id in roleIds) out = mutate(id) { it.copy(community = true) }
        return out
    }

    /** 只在该角色还没有任何标签时写入（内置目录下载完成后用目录标签做初值，不覆盖用户编辑）。 */
    @Synchronized
    fun seedTagsIfEmpty(roleId: String, tags: Iterable<String>): Map<String, RoleMeta> {
        val current = load()
        val normalized = RoleTags.normalizeAll(tags)
        if (normalized.isEmpty() || current[roleId]?.tags?.isNotEmpty() == true) return current
        return mutate(roleId) { it.copy(tags = normalized) }
    }

    @Synchronized
    fun remove(roleId: String): Map<String, RoleMeta> {
        val current = load()
        if (roleId !in current) return current
        val next = current - roleId
        write(next)
        return next
    }

    private fun mutate(roleId: String, change: (RoleMeta) -> RoleMeta): Map<String, RoleMeta> {
        require(roleId.isNotBlank()) { "roleId 不能为空" }
        val current = load()
        val updated = change(current[roleId] ?: RoleMeta())
        val next = if (updated == RoleMeta()) current - roleId else current + (roleId to updated)
        write(next)
        return next
    }

    private fun write(map: Map<String, RoleMeta>) {
        val parent = file.absoluteFile.parentFile ?: error("role_meta 没有父目录")
        if (!parent.isDirectory && !parent.mkdirs()) error("无法创建目录 $parent")
        val tmp = File(parent, "${file.name}.tmp")
        tmp.writeText(encode(map))
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val FILE_NAME = "role_meta.json"
        const val SCHEMA_VERSION = 1

        private val shared = java.util.concurrent.ConcurrentHashMap<String, RoleMetaStore>()

        /** 同一文件只有一个实例：内置下载（应用级协程）与 ViewModel 写同一份元数据时串行，不丢更新。 */
        fun forFilesDir(filesDir: File): RoleMetaStore {
            val file = File(File(filesDir, "model_library"), FILE_NAME)
            return shared.getOrPut(file.absolutePath) { RoleMetaStore(file) }
        }

        internal fun encode(map: Map<String, RoleMeta>): String {
            val roles = JSONObject()
            map.toSortedMap().forEach { (id, meta) ->
                val obj = JSONObject()
                obj.put("tags", JSONArray(meta.tags.toList()))
                meta.lastUsedAtMs?.let { obj.put("lastUsedAtMs", it) }
                if (meta.community) obj.put("community", true)
                roles.put(id, obj)
            }
            return JSONObject().put("version", SCHEMA_VERSION).put("roles", roles).toString()
        }

        internal fun decode(text: String): Map<String, RoleMeta> {
            val root = JSONObject(text)
            val roles = root.optJSONObject("roles") ?: return emptyMap()
            val out = LinkedHashMap<String, RoleMeta>()
            val keys = roles.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                if (id.isBlank()) continue
                val obj = roles.optJSONObject(id) ?: continue
                val rawTags = obj.optJSONArray("tags")
                val tags = buildList {
                    if (rawTags != null) for (i in 0 until rawTags.length()) {
                        val v = rawTags.opt(i)
                        if (v is String) add(v)
                    }
                }
                val lastUsed = obj.optLong("lastUsedAtMs", 0L).takeIf { it > 0L }
                val meta = RoleMeta(RoleTags.normalizeAll(tags), lastUsed, obj.optBoolean("community", false))
                if (meta != RoleMeta()) out[id] = meta
            }
            return out
        }
    }
}

/**
 * 【T-111】音色的上屏名字：目录名里的下划线换成空格。全站只有这一处转换，
 * 总线、音色库、参数弹层与变声工坊显示的是同一个名字；存盘与比对仍用原名。
 */
internal fun voiceDisplayName(name: String): String = name.replace('_', ' ').trim().ifEmpty { name }

/** 模型库几何常量（dp 数值）。UI 侧统一由此换算，单测锁定底部留白不被迷你条遮挡。 */
object ModelLibraryGeometry {
    /** 手机上一行一张；平板、展开的折叠屏够宽才并排两张。 */
    const val WIDE_SCREEN_DP = 720
    fun columns(screenWidthDp: Int): Int = if (screenWidthDp >= WIDE_SCREEN_DP) 2 else 1
    const val GRID_SPACING_DP = com.rvc.app.ui.design.WhaleTokens.Spacing.md
    const val PAGE_SIDE_PADDING_DP = com.rvc.app.ui.design.WhaleTokens.Spacing.lg
    // 【第四波 8b】并入圆角 4 级：卡片 20、图片 12。
    const val CARD_CORNER_DP = com.rvc.app.ui.design.WhaleTokens.Radius.large
    const val COVER_CORNER_DP = com.rvc.app.ui.design.WhaleTokens.Radius.medium
    /** 音色卡：名字、标签、声纹线三行；导入卡和它一样高。 */
    const val VOICE_CARD_MIN_HEIGHT_DP = 80f
    const val VOICE_LINE_HEIGHT_DP = 18f

    /**
     * 无悬浮底栏时的基础阅读留白。【镂空悬浮底栏】实际页面由 Shell 传入
     * [FloatingBarGeometry.contentBottomDp]（胶囊占高 + 手势条 + 安全余量）作为基础留白。
     */
    const val PAGE_BASE_BOTTOM_DP = 28f
    const val MINI_BAR_HEIGHT_DP = 56f
    const val MINI_BAR_GAP_DP = 10f

    /** 卡片上的播放键：视觉圆 + 不小于 48dp 的触控区。 */
    const val TOUCH_TARGET_DP = 48f
    const val PLAY_BUTTON_VISUAL_DP = 36f

    /** 【第二波 5a】搜索框右侧筛选胶囊与其浮层（浮层顶边在胶囊下方 8dp）。 */
    const val FILTER_BUTTON_HEIGHT_DP = 44f
    const val FILTER_POPUP_OFFSET_DP = FILTER_BUTTON_HEIGHT_DP + 8f
    const val FILTER_POPUP_MAX_WIDTH_DP = 340f

    /**
     * 网格底部 contentPadding：在页面基础留白（Shell 给的悬浮底栏避让）之上，
     * 迷你条可见时再加迷你条高度 + 间距，保证最后一行能完整滚到迷你条上方。
     */
    fun gridBottomPaddingDp(miniBarVisible: Boolean, baseBottomDp: Float = PAGE_BASE_BOTTOM_DP): Float =
        baseBottomDp.coerceAtLeast(0f) + if (miniBarVisible) MINI_BAR_HEIGHT_DP + MINI_BAR_GAP_DP else 0f

    /**
     * 音色库顶部安全区：Shell 给的状态栏留白之外，再保证落在收起态灵动岛（贴挖孔 6dp + 40dp）之下留 8dp，
     * 与顶部提示胶囊同一套几何（[NoticeGeometry]）。顶部 Tab 不论常规态还是滚到顶都不再压到状态栏与灵动岛。
     */
    fun topClearanceDp(shellTopDp: Float): Float =
        maxOf(shellTopDp.coerceAtLeast(0f), NoticeGeometry.islandBottomDp() + NoticeGeometry.GAP_DP)

    /** 未安装内置卡片的副标题：下载总量（权重 + 索引）· 许可。 */
    fun builtinSizeLabel(pthBytes: Long, indexBytes: Long?, license: String): String =
        "${((pthBytes + (indexBytes ?: 0L)) / 1_048_576L).coerceAtLeast(1L)} MB · $license"
}

/**
 * 卡片播放键与迷你条按钮的真实语义：切换到该音色并启停实时试听。
 * 图标与动作都由 ViewModel 的真实运行态（halActive）与当前角色决定，不做假试听。
 */
object LibraryPreviewPolicy {
    enum class Icon { PLAY, STOP }
    enum class Action {
        /** 该音色正在试听 → 停止。 */
        STOP,
        /** 该音色已是当前音色但未运行 → 启动试听。 */
        START,
        /** 正在试听别的音色 → 热切换到该音色，保持运行。 */
        SWITCH,
        /** 未运行且不是当前音色 → 先切换，切换成功后启动试听。 */
        SWITCH_AND_START,
    }

    fun icon(roleId: String, currentRoleId: String?, running: Boolean): Icon =
        if (running && roleId == currentRoleId) Icon.STOP else Icon.PLAY

    fun decide(roleId: String, currentRoleId: String?, running: Boolean): Action = when {
        running && roleId == currentRoleId -> Action.STOP
        running -> Action.SWITCH
        roleId == currentRoleId -> Action.START
        else -> Action.SWITCH_AND_START
    }
}

/**
 * 【第二波 5a】音色库搜索（纯 JVM，可单测）。
 *
 * 两个标签各记各的搜索词：「我的音色」边打边筛，「社区广场」按它去搜。
 * 首次进入社区广场自动搜一次（不再一片空白）；之后只有搜索词变了才在切入时重搜，否则保留上次结果，
 * 不重复请求网络。
 */
object ModelSearchPolicy {
    const val MINE = 0
    const val COMMUNITY = 1

    /** 音色页就这两段，顺序和上面的编号一致。 */
    val TABS = listOf("我的音色", "社区广场")

    /** 两个标签各记各的搜索词：在社区搜过的词，不该把自己的音色筛成空的。 */
    data class Queries(private val byTab: Map<Int, String> = emptyMap()) {
        operator fun get(tab: Int): String = byTab[tab].orEmpty()
        fun with(tab: Int, text: String): Queries = Queries(byTab + (tab to text))
    }

    const val DEFAULT_COMMUNITY_QUERY = "RVC"

    fun communityQuery(typed: String): String = typed.trim().ifBlank { DEFAULT_COMMUNITY_QUERY }

    /** 框里的字和上次搜的不一样。只用来说一声「还没搜」，不替人去搜。 */
    fun unsent(lastSearched: String?, typed: String): Boolean = typed.isNotBlank() && communityQuery(typed) != lastSearched

    /**
     * 当前输入法是不是要先拼、再选字的（中日韩）。英文键盘也会给正在打的单词画下划线，那不算没打完。
     * [language] 是输入法自己报的语言；很多中文输入法不报，当成要拼的。
     */
    fun spellsFirst(language: String?): Boolean = language.isNullOrBlank() || language.substringBefore('-').substringBefore('_').lowercase(java.util.Locale.ROOT) in setOf("zh", "ja", "ko", "yue", "und")

    fun hint(tab: Int): String = when (tab) {
        MINE -> "搜索我的音色"
        else -> "搜音色，或贴魔搭 / HF 链接"
    }
}

/**
 * 【第二波 5b】下载 / 导入进度的显示口径（纯 JVM，可单测）。
 *
 * 下载器按数据块回调进度，可能每秒上百次；界面只按 5% 档位刷新：同一档内的进度变化
 * 不产生新的显示值（配合 distinctUntilChanged），所以只有档位变化时才重绘那一张卡与任务条。
 */
object DownloadProgressPolicy {
    const val BUCKET = 5

    data class View(val voiceId: String, val percent: Int, val phase: String)

    fun bucket(percent: Int): Int = (percent.coerceIn(0, 100) / BUCKET) * BUCKET

    /** 与 VoicePlazaController 的进度分段一致：0–4 准备、5–71 下载、72–75 校验、76–96 量化、97+ 注册收尾。 */
    fun phase(percent: Int): String = when {
        percent >= 97 -> "正在装进音色库"
        percent >= 76 -> "正在转换"
        percent >= 72 -> "正在检查文件"
        percent >= 5 -> "下载中"
        else -> "正在准备"
    }

    fun view(voiceId: String?, rawPercent: Int?): View? =
        if (voiceId == null || rawPercent == null) null else View(voiceId, bucket(rawPercent), phase(rawPercent))
}

/**
 * 【第二波 5b】音色库底部任务条（纯 JVM，可单测）：导入 / 下载期间迷你条切换为任务条。
 * 同一时刻只显示一个任务，优先级：试机音色下载 > 社区导入 > 本地 .pth / ZIP 导入。
 * 只有真正能取消的任务才给「取消」（零假按钮）。
 */
object LibraryTaskPolicy {
    enum class Kind { BUILTIN_DOWNLOAD, COMMUNITY_IMPORT, LOCAL_IMPORT }

    data class Task(
        val kind: Kind,
        val title: String,
        val detail: String,
        val percent: Int,
        val cancellable: Boolean,
    )

    fun current(
        builtin: DownloadProgressPolicy.View?,
        builtinName: String?,
        builtinCancellable: Boolean,
        builtinCancelling: Boolean,
        communityImporting: Boolean,
        communityStage: String,
        communityPercent: Int,
        localImporting: Boolean,
        localStage: String?,
        localPercent: Int,
        localCancellable: Boolean,
        /** T-116：本地任务是在给已装音色生成附图，不是导入新音色。 */
        localBuildingVariant: Boolean = false,
    ): Task? = when {
        builtin != null -> Task(
            kind = Kind.BUILTIN_DOWNLOAD,
            title = "正在下载「${builtinName?.takeIf { it.isNotBlank() } ?: StarterVoices.TITLE}」",
            detail = if (builtinCancelling) "正在取消…" else "${builtin.phase} · ${builtin.percent}%",
            percent = builtin.percent,
            cancellable = builtinCancellable && !builtinCancelling,
        )
        communityImporting -> Task(
            kind = Kind.COMMUNITY_IMPORT,
            title = "正在导入社区音色",
            detail = communityStage.ifBlank { "正在准备…" },
            percent = DownloadProgressPolicy.bucket(communityPercent),
            cancellable = true,
        )
        localImporting -> Task(
            kind = Kind.LOCAL_IMPORT,
            title = if (localBuildingVariant) "正在生成高精度文件" else "正在导入音色",
            detail = localStage?.takeIf { it.isNotBlank() } ?: if (localBuildingVariant) "正在生成…" else "正在导入…",
            percent = DownloadProgressPolicy.bucket(localPercent),
            cancellable = localCancellable,
        )
        else -> null
    }
}
