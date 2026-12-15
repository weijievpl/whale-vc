/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.inject

/**
 * 注入进程拉起路由（纯 JVM，可单测）。
 *
 * 铁证（a1fe6ef 真机遥测第 6 节 `注入进程启动：pid=8726 uid=0`）：Shizuku 以 Root 模式启动时，
 * `Shizuku.bindUserService` 拉起的用户服务进程继承 Shizuku 服务端 uid=0；而 `selfLaunch` 里
 * `su 2000` 降权只在 `self_ok=true`（全仓从未写入 true）或 Shizuku 4 s 内没拉起进程时才会走到，
 * 等于 Root-Shizuku 下注入进程永远以 uid=0 运行。
 *
 * 进程内 `setuid(2000)` 也救不了：GKI 内核的 binder 在 open 时缓存 cred（`proc->cred`），
 * 之后 `sender_euid` 一直取打开时的 euid=0，所以必须在 `app_process` 启动**之前**降权。
 *
 * 规则：
 *  - Shizuku 服务端 uid=0 → 一律 `su 2000` 自启（[Route.SELF_LAUNCH]），且超时后**禁止**回退到
 *    uid=0 的用户服务（回退等于把 uid=0 注入进程又请回来）；
 *  - 其他（ADB 启动的 uid=2000 等）→ 维持原路由：兼容版 / 上次自启成功走自启，否则走用户服务。
 */
internal object InjectorLaunchPolicy {
    const val ROOT_UID = 0

    enum class Route { USER_SERVICE, SELF_LAUNCH }

    fun isRootServer(serverUid: Int): Boolean = serverUid == ROOT_UID

    fun initialRoute(serverUid: Int, compatSelf: Boolean, selfOk: Boolean): Route = when {
        isRootServer(serverUid) -> Route.SELF_LAUNCH
        compatSelf || selfOk -> Route.SELF_LAUNCH
        else -> Route.USER_SERVICE
    }

    /** 自启超时后能否回退 Shizuku 用户服务：Root-Shizuku 绝不（用户服务 = uid 0）。 */
    fun mayFallbackToUserService(serverUid: Int): Boolean = !isRootServer(serverUid)

    /**
     * 自启等待交回 binder 的秒数：兼容版 25 s；Root 降权自启没有退路，给足首次 dex 校验时间 30 s；
     * 普通快速自启 8 s 后回退用户服务。
     */
    fun selfLaunchTimeoutSec(serverUid: Int, compatSelf: Boolean): Int = when {
        isRootServer(serverUid) -> 30
        compatSelf -> 25
        else -> 8
    }

    /** Root 降权自启失败时给用户与遥测的说明（含 shellmain.log 尾部，空则注明）。 */
    fun rootSelfLaunchFailure(waitedSec: Long, shellMainTail: String): String =
        "Root 模式 Shizuku：su 2000 降权自启 ${waitedSec}s 未交回 binder，已阻止回退到 uid=0 用户服务" +
            "（uid=0 注入进程开麦会让微信报「语音被其他应用占用」）。" +
            "shellmain.log：" + shellMainTail.trim().ifEmpty { "（空）" }
}
