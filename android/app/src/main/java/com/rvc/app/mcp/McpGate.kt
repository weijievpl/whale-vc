/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

private const val PROFILE = "看和改备注、各音色的调音，能导入导出；改之前留着退路"

/** 让对方能做什么。一项一项给，[key] 写进设置和接口说明，只能加，不能改。 */
internal enum class McpScope(val key: String, val title: String, val note: String, val atFirst: Boolean = true) {
    STATUS("status.read", "看状态", "版本、开关、参数和诊断报告"),
    CATALOG("catalog.read", "看音色列表", "装了哪些音色、有哪些预设"),
    VOICE("voice.write", "换音色、调参数", "音调、共振峰、音色度这些"),
    RACK("rack.write", "调机架", "预设、均衡、压缩、混响、噪声门"),
    RECIPE_READ("recipe.read", "看配方码", "导出现在这一套，预览别人的"),
    RECIPE_WRITE("recipe.write", "用上配方码", "整套换上，5 秒内能在机架页撤销"),

    /** 能打开麦克风，所以头一次打开服务时不给，要用户自己勾。 */
    ENGINE("engine.control", "开关变声和耳返", "能打开麦克风，要你自己勾上", atFirst = false),

    /** T-235：能把录音拿进来、把变声结果拿走，也要用户自己勾。 */
    OFFLINE("offline.convert", "离线试变声", "存几段试音录音，用你的音色变一遍，把结果拿走对比", atFirst = false),

    /** 读和写在手机上是同一个开关，名字一样就一起开、一起关。 */
    PROFILE_READ("profile.read", "个人档案读写", PROFILE, atFirst = false),
    PROFILE_WRITE("profile.write", "个人档案读写", PROFILE, atFirst = false),

    /** T-237：会用流量、占空间，还牵涉别人的许可，要用户自己勾。 */
    MODELS("model.install", "下载和导入音色", "在 HuggingFace 和魔搭上搜音色，下载或者从电脑传过来装上；也能拿装好的几个调出新的", atFirst = false),

    /** T-237：只能改样子，没有删掉音色的权限。 */
    ROLES("role.manage", "改音色的名字和头像", "只改样子，不动声音，也删不了音色", atFirst = false),
    ;

    companion object {
        val FIRST: Set<McpScope> = entries.filterTo(LinkedHashSet()) { it.atFirst }
        /** 手机上一行一个开关。 */
        val ROWS: List<McpScope> = entries.distinctBy { it.title }
        fun byKey(key: String): McpScope? = entries.firstOrNull { it.key == key }
        fun of(keys: Collection<String>): Set<McpScope> = entries.filterTo(LinkedHashSet()) { it.key in keys }
    }
}

/** 谁能连进来。 */
internal enum class McpReach(val key: String, val title: String) {
    LOCAL("local", "仅本机"), LAN("lan", "局域网");

    companion object {
        /** 读不懂就按最严的来。 */
        fun of(key: String?): McpReach = entries.firstOrNull { it.key == key } ?: LOCAL
    }
}

internal object McpPort {
    const val DEFAULT = 45_210
    val RANGE = 1_024..65_535

    /** 别的用途占着，永远不用。 */
    val RESERVED = setOf(45_157, 45_158)

    /** 这个端口为什么不能用；能用返回 null。 */
    fun trouble(port: Int?): String? = when {
        port == null || port !in RANGE -> "端口要在 ${RANGE.first} 到 ${RANGE.last} 之间"
        port in RESERVED -> "$port 留给别的用途了，换一个"
        else -> null
    }

    fun usable(port: Int): Int = if (trouble(port) == null) port else DEFAULT
}

/** 配对码。只在内存里是明文，写日志、拼字符串时只看得到星号。 */
internal class McpKey(val secret: String) {
    private val digest = sha(secret)

    /** 两边都先算成一样长的摘要再比，比对花的时间看不出对了几个字。 */
    fun opens(header: String?): Boolean {
        val said = header?.takeIf { it.regionMatches(0, SCHEME, 0, SCHEME.length, ignoreCase = true) }?.substring(SCHEME.length)?.trim()
        val same = MessageDigest.isEqual(digest, sha(said.orEmpty()))
        return same && !said.isNullOrEmpty()
    }

    /** 给人看的样子：认得出换没换过，抄不走。 */
    val masked: String get() = PREFIX + "••••••••" + secret.takeLast(4)

    override fun toString(): String = "McpKey(***)"

    companion object {
        const val PREFIX = "wvk_"
        private const val SCHEME = "Bearer "
        private const val BYTES = 32
        private val SHAPE = Regex("wvk_[A-Za-z0-9_-]{43}")

        fun fresh(random: SecureRandom = SecureRandom()): McpKey =
            McpKey(PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(BYTES).also(random::nextBytes)))

        /** 存着的那份读回来是不是完好的。 */
        fun restore(text: String): McpKey? = if (SHAPE.matches(text)) McpKey(text) else null

        private fun sha(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    }
}

/** 从哪里来的才理（纯 JVM）。配对码之外的另一道，不替代它。 */
internal object McpDoor {
    /**
     * [peer] 是对方的地址，[through] 是从哪张网卡进来的。仅本机时只认自己；局域网时只认内网地址，
     * 而且不能是从手机流量那张网卡进来的：运营商给的也常是 10 开头，光看地址分不出来。
     */
    fun lets(reach: McpReach, peer: InetAddress, through: String?): Boolean = when {
        peer.isLoopbackAddress -> true
        reach == McpReach.LOCAL -> false
        through == null || CELLULAR.any { through.contains(it) } -> false
        peer is Inet4Address -> peer.isSiteLocalAddress || peer.isLinkLocalAddress
        peer is Inet6Address -> peer.isLinkLocalAddress || peer.isSiteLocalAddress || peer.address[0].toInt() and 0xFE == 0xFC
        else -> false
    }

    /** 手机在内网里的地址，写进给 AI 的配置。没连 Wi-Fi、也没开热点就是空的。要问系统，不在主线程上叫。 */
    fun addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { card -> card.isUp && !card.isLoopback && CELLULAR.none { card.name.contains(it) } }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }.filter { it is Inet4Address && it.isSiteLocalAddress }.mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    /** 手机流量的网卡名：高通、联发科、三星、老机型。 */
    private val CELLULAR = listOf("rmnet", "ccmni", "pdp", "wwan", "clat")

    /** 浏览器里的网页改不了 Host。只认数字地址和 localhost，别人的域名指到这台手机上也进不来。 */
    fun hostFine(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        if (host.startsWith("[")) {
            val end = host.indexOf(']')
            return end > 2 && host.substring(1, end).all { it in "0123456789abcdefABCDEF:.%" } && portFine(host.substring(end + 1))
        }
        val name = host.substringBefore(':')
        return portFine(host.substring(name.length)) && (name.equals("localhost", ignoreCase = true) || V4.matches(name))
    }

    private fun portFine(tail: String) = tail.isEmpty() || tail.length in 2..6 && tail[0] == ':' && tail.drop(1).all { it in '0'..'9' }

    /** 不是网页发的就没有 Origin。带着的话，只认自己这台电脑上打开的页面。 */
    fun originFine(origin: String?): Boolean {
        if (origin == null) return true
        val uri = runCatching { URI(origin) }.getOrNull() ?: return false
        if (uri.scheme != "http" && uri.scheme != "https") return false
        return uri.host?.lowercase() in setOf("localhost", "127.0.0.1", "[::1]")
    }

    private val V4 = Regex("(?:(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)")
}

/** 每秒能问多少次：攒着 [burst] 次，按 [perSecond] 往回补。 */
internal class McpPace(private val burst: Int, private val perSecond: Int, private val clock: () -> Long) {
    private var left = burst.toDouble()
    private var at = clock()

    @Synchronized
    fun take(): Boolean {
        val now = clock()
        left = minOf(burst.toDouble(), left + (now - at).coerceAtLeast(0) * perSecond / 1000.0)
        at = now
        if (left < 1) return false
        left -= 1
        return true
    }
}
