package com.rvc.app.inject

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/inject/ShellMain.kt），
 * 改动：包名参数改为必填（无默认值，防 design flavor 错交 prod）；加载的服务类改为
 * WhaleInjectorService；authority 改为 "$pkg.shellbinder"；其余逻辑未改。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Looper

/**
 * 不经 Shizuku UserService，自己用 app_process 以 shell 身份起注入服务进程。
 * 1.15~1.18 日志（MicMask）：vivo 上 App 重启后 Shizuku 建了服务记录却不拉起进程，只能重启 Shizuku。
 * 这里由 Shizuku.newProcess 跑：
 *   app_process -Djava.class.path=<apk> /system/bin --nice-name=<pkg>:injector com.rvc.app.inject.WhaleShellMain <pkg>
 * 起来后把 binder 通过 App 的 WhaleShellBinderProvider 交回去；App 进程死了这边也退出。
 *
 * 包名参数必填：启动方必须传 BuildConfig.APPLICATION_ID，不得省略、不得写死。
 */
object WhaleShellMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val pkg = args.getOrNull(0)
        if (pkg.isNullOrBlank()) {
            println("WhaleShellMain 用法：WhaleShellMain <pkg>（包名必填，无默认值）")
            System.out.flush()
            android.os.Process.killProcess(android.os.Process.myPid())
            return
        }
        println("WhaleShellMain start uid=${android.os.Process.myUid()} pid=${android.os.Process.myPid()} pkg=$pkg")
        // 崩溃 / App 死亡都先让服务注销注入、还原，再 SIGKILL（不用 System.exit：atexit / 静态析构可能卡在 ORT 线程池里，进程半死、注入还在）
        Thread.setDefaultUncaughtExceptionHandler { _, e -> println("WhaleShellMain 崩溃: $e"); e.printStackTrace(); System.out.flush(); exitVia(svcRef, "注入进程崩溃：$e") }
        Runtime.getRuntime().addShutdownHook(Thread { println("WhaleShellMain 退出"); System.out.flush() })
        Looper.prepareMainLooper()
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getMethod("systemMain").invoke(null)
        val sys = at.getMethod("getSystemContext").invoke(thread) as Context
        println("WhaleShellMain systemMain ok")
        val ctx = sys.createPackageContext(pkg, Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY)
        println("WhaleShellMain ctx ok")
        // 用包上下文的 ClassLoader 加载服务：它带 App 的原生库路径，系统类路径没有
        val svc = ctx.classLoader.loadClass("com.rvc.app.inject.WhaleInjectorService")
            .getConstructor(Context::class.java).newInstance(ctx) as IBinder
        svcRef = svc
        println("WhaleShellMain loader=${ctx.classLoader}")
        println("WhaleShellMain service ok，交 binder")
        val reply = sendBinder("$pkg.shellbinder", svc)
        val token = reply?.getBinder("token")
        if (token == null) {
            println("WhaleShellMain: App 没收下 binder，退出"); System.out.flush()
            exitVia(svc, "App 没收下 binder")
            return // killProcess 正常不会返回；万一返回也绝不带着空令牌继续往下走
        }
        token.linkToDeath({ println("WhaleShellMain: App 进程没了，退出"); System.out.flush(); exitVia(svc, "App 进程没了（WhaleShellMain 令牌 binder 死亡）") }, 0)
        println("WhaleShellMain ready")
        Looper.loop()
    }

    @Volatile private var svcRef: IBinder? = null

    /** 服务由包 ClassLoader 加载，和这里不是同一个类：反射调 guardExit（注销注入、还原、SIGKILL）；不行就直接 SIGKILL */
    private fun exitVia(svc: IBinder?, why: String) {
        if (svc != null) runCatching { svc.javaClass.getMethod("guardExit", String::class.java).invoke(svc, why) }
            .onFailure { println("WhaleShellMain guardExit 失败: $it") }
        System.out.flush()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    /** 以 shell 身份直接调 App 的 ContentProvider.call（IActivityManager.getContentProviderExternal） */
    private fun sendBinder(authority: String, b: IBinder): Bundle? {
        val sm = Class.forName("android.os.ServiceManager")
        val amBinder = sm.getMethod("getService", String::class.java).invoke(null, "activity") as IBinder
        val am = Class.forName("android.app.IActivityManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, amBinder)
            ?: throw IllegalStateException("拿不到 IActivityManager")
        val token = Binder()
        val get = am.javaClass.methods.first { it.name == "getContentProviderExternal" }
        val holder = when (get.parameterTypes.size) {
            4 -> get.invoke(am, authority, 0, token, "whalevc")
            else -> get.invoke(am, authority, 0, token)
        } ?: throw IllegalStateException("拿不到 provider $authority")
        val provider = holder.javaClass.getField("provider").get(holder)
            ?: throw IllegalStateException("provider $authority 为空")
        val extras = Bundle().apply { putBinder("binder", b) }
        try {
            // 只用带 authority 的那个重载（参数最多的）；4 参数的默认方法会把 authority 填成 "unknown"
            val call = provider.javaClass.methods.filter { it.name == "call" && it.parameterTypes.lastOrNull() == Bundle::class.java }
                .maxByOrNull { it.parameterTypes.size }
                ?: throw IllegalStateException("provider 上找不到以 Bundle 结尾的 call 重载")
            println("WhaleShellMain 调用 " + call.parameterTypes.joinToString { it.simpleName })
            val pt = call.parameterTypes
            val a = arrayOfNulls<Any>(pt.size)
            // 末尾固定为 (…, method, arg, extras)；前面按类型填 AttributionSource / 包名 / authority
            a[pt.size - 1] = extras; a[pt.size - 2] = null; a[pt.size - 3] = "binder"
            var strings = 0
            for (i in 0 until pt.size - 3) {
                val t = pt[i]
                a[i] = when {
                    t.name == "android.content.AttributionSource" ->
                        android.content.AttributionSource.Builder(android.os.Process.myUid()).setPackageName("com.android.shell").build()
                    t == String::class.java -> (if (strings++ == 0 && pt.size - 3 >= 2 && pt[0] == String::class.java && pt[1] == String::class.java) "com.android.shell" else authority)
                    else -> null
                }
            }
            return call.invoke(provider, *a) as Bundle?
        } finally {
            runCatching { am.javaClass.methods.first { it.name == "removeContentProviderExternalAsUser" }.invoke(am, authority, token, 0) }
                .recoverCatching { am.javaClass.methods.first { it.name == "removeContentProviderExternal" }.invoke(am, authority, token) }
        }
    }
}
