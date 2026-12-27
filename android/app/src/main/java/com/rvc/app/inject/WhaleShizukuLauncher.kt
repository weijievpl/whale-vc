package com.rvc.app.inject


import com.rvc.app.AppPrefs
import com.rvc.app.PrefStore
/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件裁剪移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/inject/MicInjector.kt，1,649 行），
 * 裁剪范围：只保留 Shizuku/自启拉起、记忆门、TX_ARM/TX_LIVE_PUSH/TX_GUARD、死亡诊断与停止；
 * 删除传音、进程内供音、priv-app、语音包/试听/测速/声纹、目标管理与引擎调参全套。
 * Shizuku API（dev.rikka.shizuku）为 Apache-2.0；本文件其余部分遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.util.Log
import com.rvc.app.BuildConfig
import rikka.shizuku.Shizuku

/**
 * Shizuku 免 Root 注入的 App 侧门面（单例 object）。
 *
 * 职责边界：
 *  - 只负责「把注入服务进程拉起来、把 binder 交给 BinderInjectSink、把 PCM 推过去、停掉它」；
 *  - 不碰音频采集、不碰推理、不碰 UI；模式切换与记忆门弹窗由 VirtualMicEngine / RvcViewModel 侧调用本类的结果来驱动。
 *  - 所有公开函数都可以在主线程调用（耗时操作内部起后台线程）；回调一律回主线程（Handler(Looper.getMainLooper())）。
 *
 * 线程模型：binder 读写只发生在调用线程（writeRvcOutput 所在 "rvc-app-preview" 线程）与本类的
 * 后台线程（拉起/诊断/停止）之间；[binder] 字段用 @Volatile + 同步块保护，[livePush] 内部不加锁
 *（Binder.transact 本身是线程安全的；代际守卫由 BinderInjectSink 侧做）。
 */
object WhaleShizukuLauncher : BinderPushPort {
    private const val TAG = "WhaleShizuku"

    /** 交给 WhaleShellMain 做死亡监听：App 进程没了，shell 侧自己退出。 */
    val appToken = android.os.Binder()

    @Volatile private var binder: IBinder? = null
    private val binderLock = Any()
    private val binderIdentityGate = BinderIdentityGate<IBinder>()
    @Volatile private var selfLaunched = false
    @Volatile private var rootAsShell = true
    @Volatile private var bindAttempt = 0
    @Volatile private var injPid = -1
    @Volatile private var connWallMs = 0L
    @Volatile private var connElapsed = 0L
    @Volatile private var deadNoted = false
    @Volatile private var expectExitUntil = 0L
    @Volatile private var expectWhy = ""
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private data class PendingBind(val onReady: () -> Unit, val onFail: (String) -> Unit)
    private val pendingAfterBind = ArrayList<PendingBind>()
    private var staleCleared = false
    private fun failPending(reason: String) {
        val pending = synchronized(pendingAfterBind) { pendingAfterBind.toList().also { pendingAfterBind.clear() } }
        main.post { pending.forEach { runCatching { it.onFail(reason) } } }
    }

    // ------------------------------------------------------------ 授权与记忆门

    /** 变声是否走 Shizuku 注入（已授权且用户没选普通模式）。 */
    fun shizukuGranted(ctx: Context): Boolean = !isForceNormal(ctx) && shizukuPermitted(ctx)

    /** Shizuku 本身是否已授权（不看用户选的模式）。 */
    fun shizukuPermitted(ctx: Context): Boolean = runCatching {
        shizukuRunning() && !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun shizukuRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /** 用户是否强制选了普通模式（prefs "force_normal"，默认 false）。 */
    fun isForceNormal(ctx: Context): Boolean =
        AppPrefs.of(ctx, PrefStore.LIVE_INJECT).getBoolean("force_normal", false)

    fun setForceNormal(ctx: Context, v: Boolean) {
        AppPrefs.of(ctx, PrefStore.LIVE_INJECT).edit().putBoolean("force_normal", v).apply()
    }

    /** 记忆门 Store：主配置 prefs 的一个字符串。 */
    private fun store(ctx: Context, key: String): ShellRouteGate.Store {
        val sp = AppPrefs.of(ctx, PrefStore.LIVE_INJECT)
        return object : ShellRouteGate.Store {
            override fun get(): String? = sp.getString(key, null)
            override fun set(v: String?) { sp.edit().putString(key, v).apply() }
        }
    }

    private fun shellRouteKey(ctx: Context): String = ShellRouteGate.key(
        Build.FINGERPRINT.orEmpty(), ShellRouteGate.mode(false, false, false), BuildConfig.VERSION_CODE
    )

    private fun shizukuCompatKey(ctx: Context): String = ShizukuCompatGate.key(
        Build.FINGERPRINT.orEmpty(), ShizukuCompatGate.mode(false, false),
        BuildConfig.VERSION_CODE, shizukuManagerStamp(ctx)
    )

    private fun shizukuManagerStamp(ctx: Context): String = runCatching {
        val pi = ctx.packageManager.getPackageInfo(ShizukuCompatGate.OFFICIAL_PKG, 0)
        "${if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()}@${pi.lastUpdateTime}"
    }.getOrDefault("none")

    /**
     * 启动前记忆门检查（调用方在点开始时先调；返回非 null 即直接弹说明，不再启动）：
     *  - ShellRouteGate BLOCKED → “这台手机的系统不允许 Shizuku / adb 注入麦克风”；
     *  - ShizukuCompatGate BLOCKED → “当前 Shizuku 不是官方版”。
     * 返回 null = 两门都放行。
     */
    fun gateBlockedReason(ctx: Context): String? {
        if (ShellRouteGate.check(store(ctx, ShellRouteGate.PREF), shellRouteKey(ctx)) == ShellRouteGate.Check.BLOCKED)
            return "这台手机的系统不允许 Shizuku / adb 注入麦克风（shell 没有音频路由权限）。可改用 Root 模式，或在普通模式下外放试听。"
        if (ShizukuCompatGate.check(store(ctx, ShizukuCompatGate.PREF), shizukuCompatKey(ctx)) == ShizukuCompatGate.Check.BLOCKED)
            return "当前 Shizuku 不是官方版（第三方兼容版会把注入进程带崩）。请卸载兼容版，安装 RikkaApps 官方 Shizuku 后重新授权。"
        return null
    }

    /** 重新授权 Shizuku 后清除兼容版记录（换装官方版 → 下次重新检测）。 */
    fun clearShizukuCompat(ctx: Context) { ShizukuCompatGate.clear(store(ctx, ShizukuCompatGate.PREF)) }

    /** 设置页「重置注入记忆」：两门记录一起清。 */
    fun clearGates(ctx: Context) {
        ShellRouteGate.clear(store(ctx, ShellRouteGate.PREF))
        ShizukuCompatGate.clear(store(ctx, ShizukuCompatGate.PREF))
    }

    fun requestShizukuPermission(ctx: Context, onResult: (Boolean) -> Unit) {
        if (shizukuPermitted(ctx)) { onResult(true); return }
        if (!shizukuRunning()) { onResult(false); return }
        val l = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                if (requestCode != REQ_CODE) return
                Shizuku.removeRequestPermissionResultListener(this)
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    runCatching { if (store(ctx, ShizukuCompatGate.PREF).get() != null) { clearShizukuCompat(ctx); Log.i(TAG, "Shizuku 重新授权：清除「第三方 Shizuku 兼容版」的记录，下次重新检测") } }
                }
                onResult(grantResult == PackageManager.PERMISSION_GRANTED)
            }
        }
        Shizuku.addRequestPermissionResultListener(l)
        Shizuku.requestPermission(REQ_CODE)
    }

    private const val REQ_CODE = 1001

    // ------------------------------------------------------------ 拉起

    private fun args(ctx: Context) = Shizuku.UserServiceArgs(
        ComponentName(ctx.packageName, WhaleInjectorService::class.java.name)
    ).daemon(false) // 1.10 用 daemon 后升级会卡在连接，改回
        .processNameSuffix("injector")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    /**
     * 拉起注入服务并在连上后执行 [then]。调用方（VirtualMicEngine 侧）只关心“连上与否”，
     * 连接中的排队由 [pendingAfterBind] 处理：并发调用只排队一次。
     */
    fun ensureBound(ctx: Context, onReady: () -> Unit, onFail: (String) -> Unit) {
        if (binder?.pingBinder() == true) { main.post(onReady); return }
        if (!shizukuPermitted(ctx)) { Log.w(TAG, "Shizuku 未授权"); main.post { onFail("Shizuku 未运行或尚未授权") }; return }
        if (ShizukuCompatGate.check(store(ctx, ShizukuCompatGate.PREF), shizukuCompatKey(ctx)) == ShizukuCompatGate.Check.BLOCKED) {
            Log.w(TAG, "第三方 Shizuku 兼容版已 BLOCKED，不再启动注入进程")
            main.post { onFail("当前 Shizuku 不是官方版，注入启动已阻止") }
            return
        }
        val first = synchronized(pendingAfterBind) { pendingAfterBind.add(PendingBind(onReady, onFail)); pendingAfterBind.size == 1 }
        if (!first) return // 已在连接中，排队
        bindAttempt = 0; selfLaunched = false
        if (!staleCleared) {
            staleCleared = true
            Thread {
                runCatching { Shizuku.unbindUserService(args(ctx), conn, true) }
                killStaleInjector(ctx)
                main.post { startConnect(ctx) }
            }.start()
        } else main.post { startConnect(ctx) }
    }

    /** Shizuku 服务端 uid（0 = Root 模式启动，2000 = ADB / 无线调试启动；拿不到 = -1）。 */
    private fun shizukuServerUid(): Int = runCatching { Shizuku.getUid() }.getOrDefault(-1)

    /**
     * 拉起路由见 [InjectorLaunchPolicy]：Root-Shizuku（uid 0）一律 su 2000 降权自启、超时不回退 uid 0 用户服务；
     * 其他情况：上次自启成功过 / 兼容版 → 直接自启，不行再回退 Shizuku 用户服务。
     */
    private fun startConnect(ctx: Context) {
        val compat = ShizukuCompatGate.check(store(ctx, ShizukuCompatGate.PREF), shizukuCompatKey(ctx)) == ShizukuCompatGate.Check.SELF
        val sp = AppPrefs.of(ctx, PrefStore.LIVE_INJECT)
        val serverUid = shizukuServerUid()
        val route = InjectorLaunchPolicy.initialRoute(serverUid, compat, sp.getBoolean("self_ok", false))
        InjectorBlackBox.shared.noteLaunch("Shizuku 服务端 uid=$serverUid → 路由 $route" +
            if (InjectorLaunchPolicy.isRootServer(serverUid)) "（Root 模式：su 2000 降权自启，禁止回退 uid=0 用户服务）" else "")
        if (route == InjectorLaunchPolicy.Route.USER_SERVICE) { doBind(ctx); return }
        val attempt = ++bindAttempt
        selfLaunched = true
        Log.i(TAG, when {
            InjectorLaunchPolicy.isRootServer(serverUid) -> "Root 模式 Shizuku：su 2000 降权自启注入进程（不走 uid 0 用户服务）"
            compat -> "第三方 Shizuku 兼容版：改用自启注入进程（不走它的用户服务）"
            else -> "快速启动：直接自启注入进程（上次自启成功）"
        })
        Thread { selfLaunch(ctx) }.start()
        val t0 = android.os.SystemClock.elapsedRealtime()
        val limit = InjectorLaunchPolicy.selfLaunchTimeoutSec(serverUid, compat)
        fun check() {
            if (binder?.pingBinder() == true || bindAttempt != attempt) return
            val waited = (android.os.SystemClock.elapsedRealtime() - t0) / 1000
            // 兼容版 / Root 降权：自启是唯一的路，多等一会（首次自启可能要校验 dex）；普通快速自启 8 s 不行就回退 Shizuku 用户服务
            if (waited >= limit) {
                sp.edit().putBoolean("self_ok", false).apply()
                selfLaunched = false
                if (compat && ShizukuCompatGate.onSelfFailed(store(ctx, ShizukuCompatGate.PREF), shizukuCompatKey(ctx))) {
                    Log.w(TAG, "第三方 Shizuku 兼容版：自启 ${waited}s 没交回 binder，记住，之后在这个模式下点开始直接弹说明、不再启动注入")
                    failPending("第三方 Shizuku 兼容版自启失败，已停止连接尝试")
                    return
                }
                if (!InjectorLaunchPolicy.mayFallbackToUserService(serverUid)) {
                    Thread({
                        val tail = shell("tail -n 20 ${WhaleInjectorGuard.dirFor(ctx.packageName)}/shellmain.log 2>&1")
                        val why = InjectorLaunchPolicy.rootSelfLaunchFailure(waited, tail)
                        Log.w(TAG, why)
                        InjectorBlackBox.shared.noteDeath(why)
                        failPending(why)
                    }, "injector-root-launch-fail").apply { isDaemon = true; start() }
                    return
                }
                Log.w(TAG, "快速自启 ${waited}s 没交回 binder，回退 Shizuku 用户服务")
                InjectorBlackBox.shared.event("快速自启 ${waited}s 没交回 binder，回退 Shizuku 用户服务")
                doBind(ctx)
            } else main.postDelayed({ check() }, 1000)
        }
        main.postDelayed({ check() }, 1000)
    }

    /** 不走 Shizuku UserService，用 newProcess 起 app_process 跑 WhaleShellMain。 */
    private fun selfLaunch(ctx: Context) {
        val apk = ctx.applicationInfo.sourceDir
        val pkg = ctx.packageName
        val dir = WhaleInjectorGuard.dirFor(pkg)
        val logF = "$dir/shellmain.log"
        val run = "CLASSPATH='$apk' exec app_process -Djava.class.path='$apk' /system/bin --nice-name=$pkg:injector com.rvc.app.inject.WhaleShellMain $pkg"
        // root 启动的 Shizuku：注入进程用 su 2000 降成真正的 shell 身份。
        // uid 0 的录音会让目标应用（TT 语音 realme/小米 实测）一直被系统静音；adb 启动（uid 2000）的机器正常。
        // M1 注意：WhaleVC shell 侧不录音，uid 0 是否同样致目标静音尚未验证（调研 4 U-20 的 ROOT 版）；
        // 这里照搬 MicMask 的降权做法：只要 shell 侧 id 是 0，就降为 2000，不赌。
        val root = rootAsShell && shell("id -u") == "0"
        val cmd = if (root)
            "mkdir -p $dir; chown -R 2000:2000 $dir; " +
            "printf '%s\\n' \"$run\" > $dir/start.sh; chown 2000:2000 $dir/start.sh; " +
            "setsid nohup su 2000 -c 'sh $dir/start.sh' >$logF 2>&1 </dev/null &"
        else "mkdir -p $dir; " +
            "setsid nohup sh -c \"$run\" >$logF 2>&1 </dev/null &"
        sweepInjectors(ctx, "启动新注入进程前")
        Log.i(TAG, "改用自启注入进程（绕过 Shizuku 用户服务）${if (root) "，root → su 2000 降为 shell" else ""}")
        val out = shell(cmd).ifEmpty { "已发出" }
        Log.i(TAG, "自启结果：$out")
        InjectorBlackBox.shared.event("自启注入进程${if (root) "（root → su 2000 降为 shell）" else ""}：$out")
    }

    /** 绑定看门狗：8 s 没连上就强制移除旧服务进程（含旧版遗留的常驻进程）再绑一次。 */
    private fun doBind(ctx: Context) {
        val attempt = ++bindAttempt
        Log.i(TAG, "绑定注入服务 第${attempt}次 version=${BuildConfig.VERSION_CODE}")
        val bindResult = runCatching { Shizuku.bindUserService(args(ctx), conn) }
        if (bindResult.isFailure) {
            Log.e(TAG, "bindUserService 失败", bindResult.exceptionOrNull())
            failPending("Shizuku 用户服务绑定失败：${bindResult.exceptionOrNull()?.message ?: "未知错误"}")
            return
        }
        // 新装/升级后第一次起 shell 进程要编译校验整个 APK 的 dex，可能远超 5 s。
        // 只要进程在就一直等（最多 40 s）；连进程都没有才重绑。
        val t0 = android.os.SystemClock.elapsedRealtime()
        fun check(n: Int) {
            if (binder?.pingBinder() == true || bindAttempt != attempt) return
            Thread {
                val ps = shell("ps -A -o PID,NAME,S | grep -F '${ctx.packageName}:injector' | grep -v grep").replace('\n', ';')
                val waited = (android.os.SystemClock.elapsedRealtime() - t0) / 1000
                main.post {
                    if (binder?.pingBinder() == true || bindAttempt != attempt) return@post
                    Log.i(TAG, "等待注入服务 ${waited}s 进程：${ps.ifEmpty { "无" }}")
                    when {
                        waited >= 30 || (ps.isEmpty() && waited >= 12 && selfLaunched) -> {
                            Log.w(TAG, "注入服务没连上（第${attempt}次，${waited}s）")
                            failPending("注入服务等待超时（${waited}s，进程=${ps.ifEmpty { "无" }}）")
                        }
                        ps.isEmpty() && waited >= 4 && !selfLaunched -> {
                            Log.w(TAG, "${waited}s 内 Shizuku 没拉起注入进程，改为自启")
                            selfLaunched = true
                            runCatching { Shizuku.unbindUserService(args(ctx), conn, true) }
                            Thread { selfLaunch(ctx) }.start()
                            main.postDelayed({ check(n + 1) }, 2500)
                        }
                        else -> main.postDelayed({ check(n + 1) }, 2500)
                    }
                }
            }.start()
        }
        main.postDelayed({ check(1) }, 2500)
    }

    private val conn: android.content.ServiceConnection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            synchronized(binderLock) { binder = service; binderIdentityGate.publish(service) }
            connWallMs = System.currentTimeMillis(); connElapsed = android.os.SystemClock.elapsedRealtime(); deadNoted = false
            if (service != null) {
                // 登记 App 主进程 pid 与令牌：App 被清理 / 强停时，注入进程自己注销注入、还原并退出
                runCatching {
                    call(WhaleInjectorService.TX_GUARD, { it.writeInt(1); it.writeInt(android.os.Process.myPid()); it.writeStrongBinder(appToken) }) { r ->
                        if (r.dataAvail() >= 8 && r.readInt() == WhaleInjectorService.GUARD_MAGIC) injPid = r.readInt()
                    }
                }
                Log.i(TAG, "注入服务已连接${if (injPid > 0) " pid=$injPid" else ""}")
                val who = runCatching { callOn(service, WhaleInjectorService.TX_PING, {}) { r -> r.readString().orEmpty() } }.getOrNull().orEmpty()
                InjectorBlackBox.shared.mirrorShell(listOf("—— 新注入进程已连接 ${who.ifEmpty { "pid=$injPid" }} ——"))
                InjectorBlackBox.shared.noteLaunch("注入服务已连接：${who.ifEmpty { "pid=$injPid（身份未知）" }}" +
                    if (who.startsWith("uid=0 ")) "（⚠ uid=0：shell 并发麦将拒绝启动）" else "")
                startLogSync(service)
            }
            val todo = synchronized(pendingAfterBind) { pendingAfterBind.toList().also { pendingAfterBind.clear() } }
            todo.forEach { runCatching { it.onReady() } }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            val old = currentBinderToken()
            synchronized(binderLock) {
                if (binder === old) { binder = null; binderIdentityGate.claim(old) }
            }
            noteDisconnect()
        }
    }

    /** WhaleShellMain 交回来的 binder，等同 onServiceConnected。 */
    fun onShellBinder(b: IBinder): Boolean {
        val accepted = synchronized(binderLock) {
            if (binder?.pingBinder() == true) false else { binder = b; binderIdentityGate.publish(b); true }
        }
        if (!accepted) { Log.w(TAG, "已有注入服务，拒收自启进程的 binder（它会自行退出）"); return false }
        Log.i(TAG, "自启注入进程已交回 binder")
        runCatching { b.linkToDeath({ main.post { if (currentBinderToken() === b) conn.onServiceDisconnected(null) } }, 0) }
        main.post { conn.onServiceConnected(null, b) }
        return true
    }

    /** 切换 Shizuku/ROOT 时调用：断开当前注入服务，下次按新模式重新拉起。 */
    fun resetBackend(ctx: Context) {
        val b = synchronized(binderLock) { binder.also { binder = null; binderIdentityGate.publish(null) } }
        staleCleared = false; selfLaunched = false; rootAsShell = true; bindAttempt++
        failPending("注入后端已切换，当前连接请求取消")
        if (b != null) { expectExit("切换运行模式"); Log.i(TAG, "切换运行模式：断开当前注入服务") }
        Thread { killStaleInjector(ctx) }.start()
    }

    // ------------------------------------------------------------ 事务封装

    /**
     * 通用 transact：[write] 写请求 parcel，[read] 读应答 parcel。抛 DeadObjectException 时记一次死亡现场
     *（每次连接只详细记一次），并返回 null。调用方按“失败”处理，不得把异常抛到音频线程。
     */
    fun <T> call(code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T? {
        val b = binder ?: return null
        return callOn(b, code, write, read)
    }

    private fun <T> callOn(b: IBinder, code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T? {
        val d = Parcel.obtain(); val r = Parcel.obtain()
        return try {
            write(d)
            b.transact(code, d, r, 0)
            r.readException()
            read(r)
        } catch (e: RemoteException) {
            if (!deadNoted) { deadNoted = true; Log.w(TAG, "调用 TX#$code 失败：${e.javaClass.simpleName}——注入进程已不在（pid=$injPid）") }
            null
        } catch (t: Throwable) {
            Log.w(TAG, "调用 TX#$code 失败：${t.javaClass.simpleName} ${t.message}")
            null
        } finally { d.recycle(); r.recycle() }
    }

    /** ARM：建 AudioPolicy + 注入轨。uids 为空 = 自动识别（按录音源接管）；否则按 uid 精确匹配。返回 null = 成功，否则为错误文案。 */
    fun arm(
        uids: IntArray,
        auto: Boolean,
        timeoutMs: Long = 60_000L,
        presets: IntArray = intArrayOf(0, 1, 5, 6, 7, 9, 10),
        expectedBinder: IBinder? = null,
    ): String? {
        // Target a binder captured by the session. Never let an old request ARM a successor binder.
        val token = expectedBinder ?: return "注入服务无应答（Binder token 缺失）"
        val err = synchronized(binderLock) {
            if (binder !== token || !token.isBinderAlive) return "注入服务代际已切换"
            callOn(token, WhaleInjectorService.TX_ARM, {
                it.writeInt(uids.size); uids.forEach { u -> it.writeInt(u) }
                it.writeInt(if (auto) 1 else 0); it.writeLong(timeoutMs); it.writeInt(1)
                it.writeInt(presets.size); presets.forEach { p -> it.writeInt(p) }
            }) { r -> r.readString() ?: "" }
        } ?: return "注入服务无应答（可能已断开）"
        if (err.isEmpty()) return null
        if (ShellRouteGate.isRoutingErr(err)) Log.w(TAG, "shell 没有 MODIFY_AUDIO_ROUTING 权限，记入记忆门：$err")
        return err
    }

    /** 记入 ShellRouteGate（调用方在 arm() 返回路由权限错误后调；本函数内部不判 err 内容，判了才调）。 */
    fun rememberShellNoRoute(ctx: Context) {
        ShellRouteGate.remember(store(ctx, ShellRouteGate.PREF), shellRouteKey(ctx))
    }

    /** Snapshot identity for one start generation; callers must pass it back to [stopIfSameBinder]. */
    fun currentBinderToken(): IBinder? = synchronized(binderLock) { binderIdentityGate.current() }

    /** Stop only the currently registered Binder if it is still the exact Binder captured by a caller. */
    fun stopIfSameBinder(ctx: Context, expected: IBinder?): Boolean {
        if (expected == null) return false
        val claimed = synchronized(binderLock) {
            if (binder !== expected || !binderIdentityGate.claim(expected)) false else { binder = null; true }
        }
        if (!claimed) return false
        expectExit("本代 Shizuku 会话停止")
        runCatching { callOn(expected, WhaleInjectorService.TX_GUARD, { it.writeInt(2); it.writeString("本代 Shizuku 会话停止") }) { } }
        // Do not sweep by package here: another generation may already be starting a Binder service.
        return true
    }

    /** 停止注入：显式用户操作允许关闭当前服务并清扫残留。 */
    fun stop(ctx: Context): String {
        val b = synchronized(binderLock) { binder.also { binder = null; binderIdentityGate.publish(null) } }
        if (b != null) {
            expectExit("用户停止注入")
            runCatching { callOn(b, WhaleInjectorService.TX_GUARD, { it.writeInt(2); it.writeString("用户停止注入") }) { } }
        }
        return sweepInjectors(ctx, "用户停止注入")
    }

    /** 供设置页用：以 shell 身份跑一条命令，返回输出。 */
    fun shellCmd(cmd: String): String = shell(cmd)

    /** 通过 Shizuku 以 shell 身份跑命令（newProcess 在 API 13 是私有的，反射调用）。 */
    fun shell(cmd: String): String = runCatching {
        val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
        m.isAccessible = true
        val p = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
        val out = p.inputStream.bufferedReader().readText() + p.errorStream.bufferedReader().readText()
        p.waitFor(); out.trim()
    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }

    /**
     * 外部模式：推送处理后的 PCM（48 kHz mono s16le）。调用方是 "rvc-app-preview" 线程；
     * 本函数只做一次 transact，不等待、不重试，失败静默丢弃（由 BinderInjectSink 换算成返回值）。
     */
    override fun livePush(pcm: ShortArray) { livePush(pcm, 0, pcm.size) }

    /**
     * PR-D3C：按区间推送并复用预分配字节缓冲（只在遇到更大的块时增长一次）。
     * 生产路径上唯一调用者是 ShizukuPushWriter 写线程；停机冲刷可能来自控制线程，故用一把专用锁串行化缓冲。
     * 这把锁绝不会出现在实时音频线程上。
     */
    override fun livePush(pcm: ShortArray, offset: Int, len: Int): Boolean {
        if (len <= 0) return true
        return synchronized(pushScratchLock) {
            val need = len * 2
            if (pushScratch.size < need) pushScratch = ByteArray(need)
            val bytes = pushScratch
            for (i in 0 until len) {
                val v = pcm[offset + i].toInt()
                bytes[2 * i] = v.toByte(); bytes[2 * i + 1] = (v shr 8).toByte()
            }
            // 对面不认这次调用时不抛异常，只是回一个空包：那也是没收下。
            runCatching { call(WhaleInjectorService.TX_LIVE_PUSH, { it.writeByteArray(bytes, 0, need) }) { it.dataSize() > 0 } }.getOrNull() == true
        }
    }

    private val pushScratchLock = Any()
    private var pushScratch = ByteArray(4096 * 2)

    /** 当前 binder 是否存活（BinderInjectSink 写线程用；pingBinder 是一次同步 IPC）。 */
    override fun isBound(): Boolean = binder?.pingBinder() == true

    /**
     * PR-D3C：实时线程可用的存活判断 —— 只读本地 Binder 代理状态（isBinderAlive 不发起 transact），
     * 采集线程每块都会查询，不能用 pingBinder 把同步 IPC 带进实时线程。
     */
    fun isBoundNoIpc(): Boolean = binder?.isBinderAlive == true

    data class ShellMicStartResult(
        val sessionToken: Long,
        val effectiveSource: Int,
        val a11yActive: Boolean,
        val error: String?,
    )

    /** 启动 shell(uid 2000) 侧非隐私敏感物理麦并发采集，返回代际令牌与实际录音源/无障碍并发状态。 */
    fun startShellMic(source: Int, sampleRate: Int = WhaleInjectorService.SR): ShellMicStartResult {
        val res = call(WhaleInjectorService.TX_MIC_START, {
            it.writeInt(source)
            it.writeInt(sampleRate)
        }) { r ->
            val token = r.readLong()
            val effSrc = r.readInt()
            val a11y = r.readInt() != 0
            val err = r.readString() ?: ""
            ShellMicStartResult(token, effSrc, a11y, err.takeIf { it.isNotEmpty() })
        } ?: return ShellMicStartResult(0L, -1, false, "注入服务无应答（可能已断开）").also(::noteShellMicResult)
        return (if (res.sessionToken > 0L && res.error == null) res
        else ShellMicStartResult(0L, res.effectiveSource, false, res.error ?: "shell-mic 未返回有效代际令牌"))
            .also(::noteShellMicResult)
    }

    /** startShellMic 结果进黑匣子（会话切换点调用一次，非逐块路径）。 */
    private fun noteShellMicResult(r: ShellMicStartResult) {
        InjectorBlackBox.shared.noteShellMic(
            "startShellMic → ${if (r.sessionToken > 0L) "成功 token=${r.sessionToken}" else "失败"} " +
                "src=${r.effectiveSource} a11y=${r.a11yActive} error=${r.error ?: "none"}"
        )
    }

    /**
     * 拉取 shell 侧并发真麦 PCM（48 kHz mono s16le）到 [dst]，复用调用方预分配的 [scratchBytes]：
     * - 满块与部分块统一按固定帧长（MIC_CHUNK_SAMPLES * 2）走 Parcel.readByteArray(scratchBytes)，
     *   仅解包前 count 个有效样本，消除 partial-read 路径的 ByteArray 分配；
     * - 若服务端回报 active=false，无条件丢弃本次帧并返回 -1（防止边界陈旧帧透出）。
     */
    fun pullShellMic(
        sessionToken: Long,
        dst: ShortArray,
        scratchBytes: ByteArray,
        maxSamples: Int = dst.size,
    ): Int {
        if (sessionToken <= 0L) return -1
        require(scratchBytes.size == WhaleInjectorService.MIC_CHUNK_SAMPLES * 2) {
            "scratchBytes must be ${WhaleInjectorService.MIC_CHUNK_SAMPLES * 2} bytes"
        }
        val want = maxSamples.coerceIn(1, minOf(dst.size, WhaleInjectorService.MIC_CHUNK_SAMPLES))
        val res = call(WhaleInjectorService.TX_MIC_PULL, {
            it.writeLong(sessionToken)
            it.writeInt(want)
        }) { r ->
            val active = r.readInt() != 0
            val count = r.readInt().coerceIn(0, want)
            if (!active) {
                -1
            } else if (count > 0) {
                r.readByteArray(scratchBytes)
                for (i in 0 until count) {
                    dst[i] = ((scratchBytes[2 * i].toInt() and 0xff) or (scratchBytes[2 * i + 1].toInt() shl 8)).toShort()
                }
                count
            } else {
                0
            }
        } ?: return -1
        return res
    }

    /** 仅停止匹配 [sessionToken] 的 shell 采集会话；陈旧 token 在服务端自动忽略，绝不误停新会话。 */
    fun stopShellMic(sessionToken: Long) {
        if (sessionToken <= 0L) return
        runCatching {
            call(WhaleInjectorService.TX_MIC_STOP, { it.writeLong(sessionToken) }) { r -> r.readInt() }
        }
    }

    /** 查询 shell 注入服务实时状态（仅用于设置页遥测导出，不抛异常）。 */
    fun queryInjectorStatus(): String {
        if (!isBound()) return "unbound"
        return runCatching {
            call(WhaleInjectorService.TX_STATUS, {}) { r ->
                val run = r.readInt() != 0
                val phase = r.readString().orEmpty()
                val err = r.readString().orEmpty()
                val ringMs = r.readInt()
                val way = r.readString().orEmpty()
                "running=$run phase=$phase trackWay=$way outRingMs=$ringMs err=${err.ifEmpty { "none" }}"
            } ?: "no-reply"
        }.getOrElse { "err:${it.javaClass.simpleName}" }
    }

    /** 注入进程还活着，但它自己已经停止送声了：返回原因。还在送，或者问不到，都返回 null。会做一次同步 IPC。 */
    fun injectorStopped(): String? = runCatching {
        call(WhaleInjectorService.TX_STATUS, {}) { r ->
            val sending = r.readInt() != 0
            r.readString()
            if (sending) "" else r.readString().orEmpty().ifEmpty { "helper 已退出" }
        }
    }.getOrNull()?.ifEmpty { null }

    @Volatile private var logSyncGen = 0

    /**
     * 连接期间每 2 s 增量镜像 shell 日志到 [InjectorBlackBox]（TX_LOG_DUMP since=seq）：
     * 注入进程一旦崩溃 / 被杀，遥测仍保有断连前的最后日志。只跑在独立后台守护线程，不碰实时线程。
     */
    private fun startLogSync(b: IBinder) {
        val gen = ++logSyncGen
        Thread({
            var since = 0L
            while (logSyncGen == gen && currentBinderToken() === b && b.isBinderAlive) {
                val got = callOn(b, WhaleInjectorService.TX_LOG_DUMP, { it.writeLong(since) }) { r ->
                    r.readLong() to (r.createStringArray()?.toList().orEmpty())
                }
                if (got != null) {
                    since = got.first
                    InjectorBlackBox.shared.mirrorShell(got.second)
                }
                try { Thread.sleep(InjectorBlackBox.SYNC_INTERVAL_MS) } catch (_: InterruptedException) { break }
            }
        }, "injector-log-sync").apply { isDaemon = true; start() }
    }

    /** 拉取 shell 注入服务最近 [maxLines] 行内存日志（TX_LOG_DUMP），用于诊断微信/Android 17 路由。 */
    fun dumpShellLogs(maxLines: Int = 80): List<String> {
        if (!isBound()) return emptyList()
        return runCatching {
            call(WhaleInjectorService.TX_LOG_DUMP, { it.writeLong(0L) }) { r ->
                r.readLong() // nextSeq
                val lines = r.createStringArray()?.toList().orEmpty()
                if (lines.size > maxLines) lines.takeLast(maxLines) else lines
            }.orEmpty()
        }.getOrDefault(emptyList())
    }

    // ------------------------------------------------------------ 清理与死亡诊断

    /** 当前注入进程的 pid（TX_GUARD 登记时由注入进程回报；-1 = 未知）。 */
    fun injectorPid(): Int = injPid

    private fun expectExit(why: String) { expectWhy = why; expectExitUntil = android.os.SystemClock.elapsedRealtime() + 5000 }

    /** App 启动时：上一个 App 进程留下的注入进程都是孤儿，清掉并导入清理记录。 */
    fun startupSweep(ctx: Context) {
        Thread {
            var n = 0
            while (n++ < 32 && !shizukuPermitted(ctx)) Thread.sleep(250)
            if (!shizukuPermitted(ctx)) { Log.i(TAG, "启动检查注入进程：没有 Shizuku 授权，跳过"); return@Thread }
            val go = java.util.concurrent.CountDownLatch(1)
            var run = false
            main.post {
                run = !staleCleared && binder == null && synchronized(pendingAfterBind) { pendingAfterBind.isEmpty() }
                if (run) staleCleared = true
                go.countDown()
            }
            go.await(2, java.util.concurrent.TimeUnit.SECONDS)
            if (run) sweepInjectors(ctx, "App 启动时检查残留") else Log.i(TAG, "启动检查注入进程：已在连接注入服务，交给连接流程清理")
        }.start()
    }

    /**
     * 清理注入进程：找出所有 <包名>:injector 进程，先写停止请求（DIR/stop.<pid>，
     * 注入进程看门狗 ≤0.5 s 内注销注入后自杀），2.5 s 还在就 kill -9。需要 Shizuku 授权。
     */
    fun sweepInjectors(ctx: Context?, why: String, keep: Int = -1): String = synchronized(this) {
        if (!shizukuPermitted(ctx ?: return "无 Context")) return "需要 Shizuku 授权才能结束注入进程"
        val pkg = ctx.packageName
        val dir = WhaleInjectorGuard.dirFor(pkg)
        val ps = shell("ps -A -o PID,USER,NAME | grep -F '$pkg:injector' | grep -v grep")
        if (ps.startsWith("ERR")) { Log.w(TAG, "清理注入进程[$why]：查进程失败 $ps"); return "查不到进程：$ps" }
        val rows = ps.lines().mapNotNull { l -> l.trim().split(Regex("\\s+")).takeIf { it.size >= 2 }?.let { a -> a[0].toIntOrNull()?.let { it to a[1] } } }
        val pids = rows.filter { it.first != keep }.map { it.first }
        if (pids.isEmpty()) {
            Log.i(TAG, "清理注入进程[$why]：没有其他注入进程")
            importGuardLog(ctx)
            return "没有残留的注入进程"
        }
        expectExit("清理注入进程[$why]")
        Log.w(TAG, "清理注入进程[$why]：发现 ${rows.filter { it.first != keep }.joinToString { "pid=${it.first}(${it.second})" }}；先发停止请求")
        shell("mkdir -p $dir; for p in ${pids.joinToString(" ")}; do echo app-sweep > $dir/stop.\$p; done")
        val t0 = android.os.SystemClock.elapsedRealtime()
        var left = pids
        while (left.isNotEmpty() && android.os.SystemClock.elapsedRealtime() - t0 < 2500) {
            Thread.sleep(250)
            val alive = shell("for p in ${left.joinToString(" ")}; do [ -d /proc/\$p ] && echo \$p; done").lines().mapNotNull { it.trim().toIntOrNull() }.toSet()
            left = left.filter { it in alive }
        }
        if (left.isNotEmpty()) {
            shell("kill -9 ${left.joinToString(" ")} 2>&1")
            Thread.sleep(200)
        }
        shell("rm -f ${pids.joinToString(" ") { "$dir/stop.$it" }}")
        importGuardLog(ctx)
        if (keep < 0 || injPid in pids) { injPid = -1 }
        return "已结束 ${pids.size} 个注入进程"
    }

    /** 导入注入进程落在文件里的清理记录（App 不在时它自清理退出的记录），导入后清空。 */
    fun importGuardLog(ctx: Context?) {
        if (ctx == null || !shizukuPermitted(ctx)) return
        val f = WhaleInjectorGuard.logFor(ctx.packageName)
        val t = shell("[ -s $f ] && cat $f && : > $f")
        if (t.isNotBlank() && !t.startsWith("ERR")) {
            val rows = t.lines().filter { it.isNotBlank() }.takeLast(100)
            rows.forEach { Log.i(TAG, "注入进程清理记录：$it") }
            rows.takeLast(10).forEach { InjectorBlackBox.shared.event("注入进程清理记录：$it") }
        }
    }

    /** 注入服务断开：记录现场；非 App 主动结束时，后台抓 shell 侧 logcat / stdio 判断它怎么没的。 */
    private fun noteDisconnect() {
        val now = android.os.SystemClock.elapsedRealtime()
        val pid = injPid
        val expected = now < expectExitUntil
        val since = if (connElapsed > 0) now - connElapsed else -1
        val detail = "注入服务断开详情：pid=$pid 连上后 ${since}ms" + (if (expected) " 预期内（$expectWhy）" else " 非 App 主动结束")
        Log.w(TAG, detail)
        logSyncGen++
        if (expected) InjectorBlackBox.shared.event(detail) else InjectorBlackBox.shared.noteDeath(detail)
        if (expected || connWallMs == 0L) return
        val since0 = connWallMs - 5000
        connWallMs = 0L
        Thread({ diagnoseDeath(pid, since0) }, "injector-death").apply { isDaemon = true; start() }
    }

    /**
     * 注入进程死亡诊断：等 1.2 s（给 crash_dump / tombstoned 写完、lmkd 出日志的时间），
     * 抓 shell 侧 logcat 与 /proc 状态；命中第三方兼容版特征时记入 ShizukuCompatGate
     *（SELF → 下次改用自启；自启也不行 → BLOCKED，见 startConnect 的 onSelfFailed 分支）。
     * 调用方须传 App Context（诊断后记门用）；pid ≤ 0 时只按关键词抓，不按 pid 过滤。
     */
    fun diagnoseDeath(pid: Int, sinceWallMs: Long, ctx: Context? = null) {
        runCatching {
            Thread.sleep(1200)
            val pkg = ctx?.packageName ?: BuildConfig.APPLICATION_ID
            val dir = WhaleInjectorGuard.dirFor(pkg)
            val proc = if (pid > 0) shell("if [ -d /proc/$pid ]; then echo 仍在; grep -E '^(Name|State|PPid|Uid)' /proc/$pid/status; else echo 已不在; fi").replace('\n', ' ') else "pid 未知（死在 TX_GUARD 之前）"
            val lc = shell(WhaleInjectorGuard.crashLogCmd(pkg, pid, sinceWallMs))
            val n = lc.lines().count { it.isNotBlank() && !it.startsWith("ERR") }
            Log.w(TAG, "注入进程死亡诊断：pid=$pid /proc：$proc\n--- shell 侧 logcat（$n 行）---\n" + lc.ifBlank { "（无匹配：没有 tombstone / lmkd / avc 记录，可能是被 kill -9 或日志缓冲已滚动）" })
            val stdio = shell("tail -n 20 $dir/shellmain.log 2>/dev/null")
            InjectorBlackBox.shared.noteDeath("死亡诊断：pid=$pid /proc：$proc；logcat 命中 $n 行")
            InjectorBlackBox.shared.mirrorShell(
                listOf("—— 死亡诊断 pid=$pid：shell 侧 logcat 尾部 ——") +
                    lc.lines().filter { it.isNotBlank() }.takeLast(InjectorBlackBox.TAIL_LINES) +
                    (if (stdio.isNotBlank() && !stdio.startsWith("ERR")) listOf("—— shellmain.log 尾部（stdout/stderr）——") + stdio.lines() else emptyList())
            )
            if (ctx != null && ShizukuCompatGate.isCompatDeath(lc)) {
                val c = ShizukuCompatGate.onCompatDeath(store(ctx, ShizukuCompatGate.PREF), shizukuCompatKey(ctx))
                Log.w(TAG, "第三方 Shizuku 兼容版特征命中，记入记忆门，阶段=$c（下次改用自启）")
            }
            importGuardLog(ctx)
        }.onFailure { Log.w(TAG, "注入进程死亡诊断失败：${it.message}") }
    }

    private fun killStaleInjector(ctx: Context) { sweepInjectors(ctx, "冷启动 / 切换模式") }
}
