/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.hotkey


import com.rvc.app.AppPrefs
import com.rvc.app.PrefStore
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import com.rvc.app.BuildConfig
import com.rvc.app.inject.WhaleShizukuLauncher
import com.rvc.app.island.IslandCommand
import com.rvc.app.island.IslandOverlayService
import com.rvc.app.island.IslandStateBus
import com.rvc.app.island.IslandTriggerPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicLong

/** Shizuku UserService transport. It uses bindUserService/IUserService Binder only, never newProcess. */
object ShizukuVolumeKeyTransport {
    private const val TAG = "WhaleVolumeKey"
    private val main = Handler(Looper.getMainLooper())
    private val ids = AtomicLong()
    @Volatile private var service: IBinder? = null
    @Volatile private var boundContext: Context? = null
    @Volatile private var connection: ServiceConnection? = null
    @Volatile private var active = false
    private val machine = VolumeKeyStateMachine()
    private val machineLock = Any()
    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != VolumeKeyUserService.TX_EVENT || !active) return false
            val keyCode = data.readInt()
            val value = data.readInt()
            val eventUptime = data.readLong()
            val channel = VolumeKeyTransportArbiter.Channel.SHIZUKU
            if (!VolumeKeyTransportController.arbiter.accepts(channel, VolumeKeyTransportArbiter.KeyEvent(keyCode, value))) return true
            val key = when (keyCode) {
                VolumeKeyTransportArbiter.KEY_VOLUME_DOWN -> VolumeKeyStateMachine.Key.VOLUME_DOWN
                VolumeKeyTransportArbiter.KEY_VOLUME_UP -> VolumeKeyStateMachine.Key.VOLUME_UP
                else -> return true
            }
            val action = if (value == VolumeKeyUserService.VALUE_PRESS) VolumeKeyStateMachine.Action.DOWN else VolumeKeyStateMachine.Action.UP
            val command = synchronized(machineLock) {
                machine.setExpandKey(VolumeKeyTransportController.currentExpandKey())
                val wasDown = machine.isDown()
                val result = machine.onEvent(key, action, eventUptime)
                if (machine.shouldScheduleLongPress(wasDown, key, action, result)) {
                    main.removeCallbacks(longPress)
                    main.postDelayed(longPress, 500L)
                } else if (key == VolumeKeyStateMachine.Key.VOLUME_DOWN && action == VolumeKeyStateMachine.Action.UP && wasDown) {
                    main.removeCallbacks(longPress)
                }
                result.command
            }
            command?.let(::dispatch)
            return true
        }
    }
    private val longPress = Runnable {
        if (VolumeKeyTransportController.arbiter.activeChannel() == VolumeKeyTransportArbiter.Channel.SHIZUKU) {
            val command = synchronized(machineLock) { machine.onLongPress(android.os.SystemClock.uptimeMillis()).command }
            command?.let(::dispatch)
        }
    }
    private fun dispatch(command: VolumeKeyStateMachine.Command) {
        IslandStateBus.command(when (command) {
            VolumeKeyStateMachine.Command.ToggleExpand -> IslandCommand.TriggerToggle(com.rvc.app.island.IslandTriggerSource.VOLUME_KEY)
            VolumeKeyStateMachine.Command.ToggleBypass -> IslandCommand.ToggleBypass
        })
    }

    fun start(context: Context, callbackResult: (Boolean, String) -> Unit) {
        stop()
        val ctx = context.applicationContext
        if (!runCatching { WhaleShizukuLauncher.shizukuPermitted(ctx) }.getOrDefault(false)) {
            callbackResult(false, "Shizuku 未运行或尚未授予鲸变权限")
            return
        }
        val id = ids.incrementAndGet()
        val once = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finish(ok: Boolean, message: String) {
            if (ids.get() != id || !once.compareAndSet(false, true)) return
            if (!ok) stop() else active = true
            callbackResult(ok, message)
        }
        val args = Shizuku.UserServiceArgs(ComponentName(ctx, VolumeKeyUserService::class.java))
            .daemon(false).processNameSuffix("volume-key").debuggable(BuildConfig.DEBUG).version(BuildConfig.VERSION_CODE)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (ids.get() != id) {
                    runCatching { Shizuku.unbindUserService(args, this, true) }
                    return
                }
                if (binder == null) { finish(false, "Shizuku 服务已过期"); return }
                service = binder
                boundContext = ctx
                connection = this
                val probeTask = Runnable {
                    val result = runCatching {
                        val request = Parcel.obtain(); val response = Parcel.obtain()
                        try {
                            request.writeStrongBinder(callback)
                            check(binder.transact(VolumeKeyUserService.TX_START, request, response, 0)) { "UserService 未接收探测请求" }
                            response.readException()
                            Triple(response.readInt() != 0, response.readInt() != 0, response.readInt())
                        } finally { request.recycle(); response.recycle() }
                    }.getOrNull()
                    if (result == null || result.third <= 0) {
                        // Android 14-17 SELinux blocks shell uid=2000 from reading /dev/input/event*.
                        // Automatically grant SET_VOLUME_KEY_LONG_PRESS_LISTENER via the bound shell
                        // UserService and activate the dual-engine MediaSession long-press +
                        // VOLUME_CHANGED_ACTION double-tap rollback bridge (zero Accessibility).
                        val granted = runCatching {
                            val req = Parcel.obtain(); val resp = Parcel.obtain()
                            try {
                                req.writeString(ctx.packageName)
                                check(binder.transact(VolumeKeyUserService.TX_GRANT_LONG_PRESS, req, resp, 0))
                                resp.readException()
                                resp.readInt() != 0
                            } finally { req.recycle(); resp.recycle() }
                        }.getOrDefault(false)
                        val bridge = VolumeKeySystemLongPressBridge.start(
                            context = ctx,
                            expandKeyProvider = { VolumeKeyTransportController.currentExpandKey() },
                            onCommand = { cmd ->
                                if (active && VolumeKeyTransportController.arbiter.activeChannel() == VolumeKeyTransportArbiter.Channel.SHIZUKU) {
                                    dispatch(cmd)
                                }
                            },
                        )
                        if (bridge.anyActive) {
                            val detail = when {
                                bridge.longPressRegistered && bridge.doubleTapRegistered ->
                                    "Shizuku 已激活 · 系统长按监听 + 双击自动回滚就绪"
                                bridge.longPressRegistered ->
                                    "Shizuku 已激活 · 系统长按监听就绪（grant=$granted）"
                                else ->
                                    "Shizuku 已激活 · 音量双击自动回滚就绪"
                            }
                            finish(true, detail)
                        } else {
                            finish(false, "Shizuku 音量键通道不可用（已静默降级）")
                        }
                    } else {
                        val (inputGroup, shellDomain, count) = result
                        finish(true, "Shizuku 已接管 · V-01 input=${if (inputGroup) "yes" else "no"} · V-02 shell=${if (shellDomain) "yes" else "no"} · V-03 nodes=$count")
                    }
                }
                Thread(probeTask, "whale-shizuku-volume-probe").apply { isDaemon = true; start() }
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                active = false
                VolumeKeySystemLongPressBridge.stop()
                synchronized(machineLock) { machine.reset() }
                if (VolumeKeyTransportController.arbiter.state() == VolumeKeyTransportArbiter.State.ACTIVE_SHIZUKU) {
                    VolumeKeyTransportController.onShizukuLost(ctx)
                }
            }
        }
        connection = conn
        boundContext = ctx
        main.postDelayed({ if (!once.get()) finish(false, "Shizuku UserService 探测超过 2 秒（已静默降级）") }, VolumeKeyTransportArbiter.SHIZUKU_PROBE_TIMEOUT_MS)
        val bindTask = Runnable {
            val bindError = runCatching { Shizuku.bindUserService(args, conn) }.exceptionOrNull()
            if (ids.get() != id) {
                runCatching { Shizuku.unbindUserService(args, conn, true) }
            } else if (bindError != null) {
                finish(false, "Shizuku bind 失败（已静默降级）")
            }
        }
        Thread(bindTask, "whale-shizuku-volume-bind").apply { isDaemon = true; start() }
    }

    fun stop() {
        ids.incrementAndGet()
        active = false
        VolumeKeySystemLongPressBridge.stop()
        main.removeCallbacks(longPress)
        synchronized(machineLock) { machine.reset() }
        val ctx = boundContext
        val conn = connection
        val binder = service
        service = null; connection = null; boundContext = null
        if (binder != null) runCatching {
            val request = Parcel.obtain(); val response = Parcel.obtain()
            try { binder.transact(VolumeKeyUserService.TX_STOP, request, response, 0); response.readException() }
            finally { request.recycle(); response.recycle() }
        }
        if (ctx != null && conn != null) runCatching {
            val args = Shizuku.UserServiceArgs(ComponentName(ctx, VolumeKeyUserService::class.java))
                .daemon(false).processNameSuffix("volume-key").debuggable(BuildConfig.DEBUG).version(BuildConfig.VERSION_CODE)
            Shizuku.unbindUserService(args, conn, true)
        }
    }
}

/**
 * 音量键接管的总控：先试 Root，再试 Shizuku，没有第三条路；默认不监听任何按键。
 * T-129：这里没有自己的开关，接不接管只看「灵动岛触发模式」——「仅手点」放手，其余两种接管。
 */
object VolumeKeyTransportController {
    private const val PREF_LEGACY_SWITCH = "enabled"
    private const val PREF_EXPAND_KEY = "expand_key"
    val arbiter = VolumeKeyTransportArbiter()
    private val mutableStatus = MutableStateFlow("已关闭 · 默认不监听任何按键")
    val status: StateFlow<String> = mutableStatus.asStateFlow()
    private val mutableReachable = MutableStateFlow(true)
    /** 音量键这条路走得通吗：两条通道都试过、都不行才是 false；重连途中沿用上一次的结论，不来回跳。 */
    val reachable: StateFlow<Boolean> = mutableReachable.asStateFlow()
    @Volatile private var cachedExpandKey: VolumeKeyStateMachine.Key = VolumeKeyStateMachine.Key.VOLUME_UP

    fun currentExpandKey(): VolumeKeyStateMachine.Key = cachedExpandKey
    fun expandKeyLabel(): String = cachedExpandKey.label

    fun expandKey(context: Context): VolumeKeyStateMachine.Key {
        val raw = AppPrefs.of(context, PrefStore.VOLUME_KEY_ARBITER).getString(PREF_EXPAND_KEY, null)
        return VolumeKeyStateMachine.Key.fromStorage(raw).also { cachedExpandKey = it }
    }

    fun setExpandKey(context: Context, key: VolumeKeyStateMachine.Key) {
        cachedExpandKey = key
        AppPrefs.of(context, PrefStore.VOLUME_KEY_ARBITER).edit()
            .putString(PREF_EXPAND_KEY, key.storageValue)
            .apply()
    }

    /** 旧版「物理音量键盲操」开关留下的值：只在升级后第一次读触发模式时参考，此后不再读写。 */
    fun legacySwitchOn(context: Context): Boolean =
        AppPrefs.of(context, PrefStore.VOLUME_KEY_ARBITER).getBoolean(PREF_LEGACY_SWITCH, false)

    /** 现在该不该接管音量键：只问触发模式。 */
    private fun wanted(context: Context): Boolean =
        IslandTriggerPolicy.acceptsVolumeKey(IslandOverlayService.triggerMode(context))

    /** 换了触发模式、App 启动或回到前台时对一次：该接的接上（断了就重连），该放的放掉；已经接着的不重来。 */
    fun reconcile(context: Context) {
        val ctx = context.applicationContext
        val state = arbiter.state()
        if (!wanted(ctx)) {
            if (state != VolumeKeyTransportArbiter.State.IDLE) release(ctx)
        } else if (state == VolumeKeyTransportArbiter.State.IDLE || state == VolumeKeyTransportArbiter.State.FAILED) {
            connect(ctx)
        }
    }

    private fun release(ctx: Context) {
        // Invalidate the route first so in-flight callbacks are dropped before transports stop.
        arbiter.stop()
        ShizukuVolumeKeyTransport.stop()
        RootInputService.setEnabled(ctx, false)
        settle("已关闭 · 不监听音量键", reachable = true)
    }

    /** 一次尝试有了结果：先记下走不走得通，再换状态文字。 */
    private fun settle(message: String, reachable: Boolean) {
        mutableReachable.value = reachable
        mutableStatus.value = message
    }

    private fun connect(ctx: Context) {
        expandKey(ctx)
        // Tear down any prior winner first. During cleanup the arbiter is IDLE, so late callbacks
        // from the old transport cannot activate or forward events.
        arbiter.stop()
        ShizukuVolumeKeyTransport.stop()
        RootInputService.setEnabled(ctx, false)
        arbiter.begin()
        mutableStatus.value = "正在探测 Root 通道…"
        if (!RootInputService.setEnabled(ctx, true)) {
            arbiter.rootFailed()
            startShizuku(ctx)
        }
    }

    fun onRootState(context: Context, active: Boolean, message: String) {
        if (!wanted(context)) return
        if (active && message.startsWith("已监听")) {
            if (arbiter.state() == VolumeKeyTransportArbiter.State.PROBING_ROOT) {
                arbiter.rootReady()
                ShizukuVolumeKeyTransport.stop()
                settle("Root 通道已激活 · Shizuku 通道停用", reachable = true)
            }
        } else if (!active && arbiter.state() == VolumeKeyTransportArbiter.State.PROBING_ROOT) {
            arbiter.rootFailed()
            mutableStatus.value = "Root 不可用，正在探测 Shizuku…"
            startShizuku(context.applicationContext)
        }
    }

    private fun startShizuku(context: Context) {
        if (!wanted(context)) return
        if (arbiter.state() != VolumeKeyTransportArbiter.State.PROBING_SHIZUKU) {
            if (arbiter.state() == VolumeKeyTransportArbiter.State.PROBING_ROOT) arbiter.rootFailed()
            else return
        }
        mutableStatus.value = "正在探测 Shizuku UserService（最多 2 秒）…"
        ShizukuVolumeKeyTransport.start(context) { ok, message ->
            if (!wanted(context) || arbiter.state() != VolumeKeyTransportArbiter.State.PROBING_SHIZUKU) return@start
            if (ok && arbiter.shizukuReady()) {
                settle(message, reachable = true)
                IslandStateBus.notify("Shizuku 免 Root 已就绪")
            } else {
                arbiter.shizukuFailed()
                arbiter.fail()
                settle("$message · Root/Shizuku 均不可用", reachable = false)
            }
        }
    }

    fun onShizukuLost(context: Context) {
        if (!wanted(context) || arbiter.state() != VolumeKeyTransportArbiter.State.ACTIVE_SHIZUKU) return
        ShizukuVolumeKeyTransport.stop()
        arbiter.shizukuFailed()
        arbiter.fail()
        settle("Shizuku 连接中断 · Root/Shizuku 均不可用", reachable = false)
    }
}
