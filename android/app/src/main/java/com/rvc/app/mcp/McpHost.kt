/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import android.content.SharedPreferences
import com.rvc.app.nativeengine.WarmShelf
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 设置页看到的样子。配对码本身不在里面，只有打了星的。 */
internal data class McpLook(
    val on: Boolean = false,
    val reach: McpReach = McpReach.LOCAL,
    val port: Int = McpPort.DEFAULT,
    val scopes: Set<McpScope> = McpScope.FIRST,
    /** 没开成的原因。 */
    val trouble: String? = null,
    val masked: String? = null,
    /** false = 配对码没存进手机，关掉应用就要换新的。 */
    val kept: Boolean = true,
)

/**
 * 「AI 连接」的开和关、给什么权限、配对码（不碰界面，偏好和钥匙库都从外面给）。除了 [shut] 都会等锁、读写文件，别在主线程上叫。
 * 开着没有从不记下来：关掉应用再打开，它是关着的。
 */
internal class McpHost(private val prefs: SharedPreferences, private val vault: McpVault, val desk: McpDesk, val log: McpLog = McpLog(), private val random: SecureRandom = SecureRandom()) {
    private val state = MutableStateFlow(
        McpLook(
            reach = McpReach.of(prefs.getString(KEY_REACH, null)), port = McpPort.usable(prefs.getInt(KEY_PORT, McpPort.DEFAULT)),
            scopes = prefs.getString(KEY_SCOPES, null)?.let { McpScope.of(it.split(',')) } ?: McpScope.FIRST,
        ),
    )
    val look: StateFlow<McpLook> = state.asStateFlow()

    /** 开着的那扇门给出去的权限。 */
    @Volatile private var pass: McpPass? = null
    private var server: McpServer? = null
    private var key: McpKey? = null

    /** 打开。开着就什么也不做。false = 没开成，原因在 [McpLook.trouble]。 */
    @Synchronized
    fun open(): Boolean {
        if (server != null) return true
        val now = state.value
        val lock = key()
        val mine = McpPass(now.scopes) { stamp() }
        val pace = McpPace(BURST, PER_SECOND) { System.nanoTime() / 1_000_000 }
        val next = McpServer(now.reach, lock, McpProtocol(desk, mine::grant, pace, log, mine::cut), McpFiles(desk, mine::grant, pace, log), log)
        pass = mine
        return try {
            next.open(now.port)
            server = next
            // 上次没来得及清的模型包，一个就有几百兆。
            desk.room.inbox.tidy()
            log.reopened()
            state.value = state.value.copy(on = true, trouble = null)
            true
        } catch (_: IOException) {
            shut()
            state.value = state.value.copy(on = false, trouble = "${now.port} 这个端口被别的应用占着，换一个再开")
            false
        }
    }

    /** 关门：正在说的断开，排着队还没做的作废。 */
    @Synchronized
    fun close() {
        shut()
        server?.close()
        server = null
        desk.room.inbox.clear()
        state.value = state.value.copy(on = false)
    }

    /** 当场什么都不再答应，正在跑的试变声也停；门随后再关。不等锁，主线程也能叫。 */
    fun shut() {
        pass?.shut()
        desk.room.bench.drop()
        desk.room.ops.drop("AI 连接断开了")
        WarmShelf.trial.drop()
    }

    @Synchronized
    fun reach(next: McpReach) {
        if (next == state.value.reach) return
        prefs.edit().putString(KEY_REACH, next.key).apply()
        state.value = state.value.copy(reach = next)
        again()
    }

    /** 返回不能用的原因；null = 换好了。 */
    @Synchronized
    fun port(next: Int?): String? {
        McpPort.trouble(next)?.let { return it }
        if (next != null && next != state.value.port) {
            prefs.edit().putInt(KEY_PORT, next).apply()
            state.value = state.value.copy(port = next, trouble = null)
            again()
        }
        return null
    }

    /** 改权限马上算数；之前排着队的一并作废，免得收回了还做一件。 */
    @Synchronized
    fun allow(scope: McpScope, on: Boolean) {
        val next = McpScope.entries.filterTo(LinkedHashSet()) { if (it.title == scope.title) on else it in state.value.scopes }
        prefs.edit().putString(KEY_SCOPES, next.joinToString(",") { it.key }).apply()
        state.value = state.value.copy(scopes = next)
        pass?.allow(next)
        desk.room.bench.drop()
        desk.room.ops.drop("用户在手机上改了权限")
    }

    /** 换一个新的配对码，旧的当场作废。 */
    @Synchronized
    fun renew() {
        adopt(McpKey.fresh(random))
        again()
    }

    /** 给人看、给人复制的时候才叫。没有就生成一个。 */
    @Synchronized
    fun key(): McpKey = key ?: vault.load()?.also { key = it; state.value = state.value.copy(masked = it.masked, kept = true) } ?: adopt(McpKey.fresh(random))

    private fun adopt(next: McpKey): McpKey {
        key = next
        state.value = state.value.copy(masked = next.masked, kept = vault.save(next))
        return next
    }

    /** 开着的话照新的样子重开一次。 */
    private fun again() {
        if (server == null) return
        close()
        open()
    }

    private fun stamp(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(6).also(random::nextBytes))

    private companion object {
        const val KEY_REACH = "mcp_reach"
        const val KEY_PORT = "mcp_port"
        const val KEY_SCOPES = "mcp_scopes"
        const val BURST = 20
        const val PER_SECOND = 10
    }
}

/** 换到另一条线程上做一件事，等它做完（纯 JVM）。等不到就作废，作废了的以后轮到也不做。 */
internal class McpTurn(private val waitMs: Long = 3_000, private val workMs: Long = 8_000, private val post: (Runnable) -> Boolean) {
    fun <T> take(work: () -> T): T {
        val step = AtomicInteger(WAITING)
        val done = CountDownLatch(1)
        var result: Result<T>? = null
        val queued = post(
            Runnable {
                if (step.compareAndSet(WAITING, WORKING)) {
                    result = runCatching(work)
                    done.countDown()
                }
            },
        )
        if (!queued) throw McpNo(McpNo.AWAY, "鲸变正在退出，没有做")
        if (!done.await(waitMs, TimeUnit.MILLISECONDS)) {
            if (step.compareAndSet(WAITING, DROPPED)) throw McpNo(McpNo.BUSY, "手机正忙，没有做，过一会儿再试")
            if (!done.await(workMs, TimeUnit.MILLISECONDS)) throw McpNo(McpNo.BUSY, "手机正忙，做了但还没做完，先用 wv_status 看一眼再说")
        }
        return checkNotNull(result).getOrThrow()
    }

    private companion object {
        const val WAITING = 0
        const val WORKING = 1
        const val DROPPED = 2
    }
}

/** 贴给 AI 客户端的那一段配置。写法是各家客户端都认的那一种。 */
internal object McpCard {
    fun config(host: String, port: Int, key: McpKey): String =
        """
        {
          "mcpServers": {
            "whalevc": {
              "type": "http",
              "url": "http://$host:$port${McpServer.PATH}",
              "headers": {
                "Authorization": "Bearer ${key.secret}"
              }
            }
          }
        }
        """.trimIndent()
}
