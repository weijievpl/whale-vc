package com.rvc.app

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * 虚拟声卡：采集源 / 注入源 / 路由策略 的真实探测层。
 *
 * 设计原则（不吹牛）：
 *  - 所有数据都来自本机真实 API，不做假状态。
 *  - AudioManager.getDevices() 不需要 root，普通应用即可枚举。
 *  - AudioPolicy（LOOP_BACK|RENDER）+ createAudioTrackSource 需要 root，
 *    这里只做「能力探测 + 状态读取」，真正的注入由 [VirtualMicEngine] 负责。
 */
object VirtualMic {

    /** 采集源类型。 */
    enum class Role { CAPTURE, INJECT }

    /**
     * 一路音频端点。
     *
     * @param id     系统 deviceId，-1 表示逻辑端点（尚未创建）
     * @param name   展示名
     * @param kind   "builtin"=内置麦克风 / "usb"=USB / "bt"=蓝牙 / "remote_submix"=虚拟 / "logical"=逻辑
     * @param usable 当前是否可选
     */
    data class Endpoint(
        val id: Int,
        val name: String,
        val kind: String,
        val usable: Boolean,
        val detail: String,
    )

    /** AudioPolicy 注入通道状态。 */
    data class PolicyState(
        val supported: Boolean,      // 系统是否有对应 API
        val registered: Boolean,     // 当前是否已注册
        val detail: String,
    )

    /** 一键探测结果。 */
    data class Snapshot(
        val captureSources: List<Endpoint>,
        val injectTargets: List<Endpoint>,
        val policy: PolicyState,
        val rootOk: Boolean,
        val rootType: String,
        val summary: String,
    )

    /** 枚举输入设备（真实调用）。 */
    fun enumerateInputs(ctx: Context): List<Endpoint> {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return emptyList()
        val devs = try {
            am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        } catch (e: Throwable) {
            return emptyList()
        }
        return devs.map { d ->
            val (kind, label) = kindOf(d.type)
            Endpoint(
                id = d.id,
                name = label,
                kind = kind,
                usable = d.isSource,
                detail = buildString {
                    append("type=${d.type}")
                    val sr = d.sampleRates
                    if (sr.isNotEmpty()) append(" · ${sr.max()} Hz")
                    val ch = d.channelCounts
                    if (ch.isNotEmpty()) append(" · ${ch.max()} ch")
                },
            )
        }.sortedBy { it.id }
    }

    private fun kindOf(type: Int): Pair<String, String> = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "builtin" to "内置麦克风"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired" to "有线耳麦"
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET ->
            "usb" to "USB 音频设备"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt" to "蓝牙 SCO"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "bt" to "蓝牙 LE 耳麦"
        AudioDeviceInfo.TYPE_TELEPHONY -> "phone" to "通话线路"
        AudioDeviceInfo.TYPE_FM_TUNER -> "fm" to "FM 调谐器"
        AudioDeviceInfo.TYPE_TV_TUNER -> "tv" to "TV 调谐器"
        AudioDeviceInfo.TYPE_HDMI -> "hdmi" to "HDMI"
        25 -> "remote_submix" to "远程混音（虚拟）"   // TYPE_REMOTE_SUBMIX
        else -> "other" to "设备类型 $type"
    }

    /**
     * 读取 AudioPolicy 注册情况。
     *
     * 第一优先：进程内真实状态（VirtualMicEngine.registered）。
     * 这是唯一可靠的来源 —— 注册成功与否由 install() 的返回值决定，
     * 不依赖外部命令。
     *
     * 其次才尝试 `dumpsys audio`（需要 root 且 App 内 su 可用，
     * 实测部分机型 App 内调 su 会被拦，所以它只是补充信息）。
     */
    fun readPolicyState(ctx: Context, rootType: String): PolicyState {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return PolicyState(false, false, "系统版本不支持 AudioPolicy")
        }
        // ① 进程内状态 —— 权威
        val inProc = VirtualMicEngine.isRunning()
        val trackCount = VirtualMicEngine.trackCount()
        val err = VirtualMicEngine.lastError

        // ② dumpsys 补充（失败不影响结论）
        var sysNote = ""
        runCatching {
            val (rc, out) = DeviceGuard.suExec(
                "dumpsys audio 2>/dev/null | grep -c 'registerAudioPolicy' || echo 0"
            )
            if (rc == 0 && out.isNotBlank()) {
                val n = out.trim().lines().firstOrNull()?.trim()?.toIntOrNull() ?: 0
                if (n > 0) sysNote = " · 系统日志 $n 条注册记录"
            }
        }

        return PolicyState(
            supported = true,
            registered = inProc,
            detail = when {
                // 【P1-D】-1 = helper 还没报告轨数。绝不能写成 "0 条"：
                // 用户看到 0 会以为注入根本没建立，而 AudioPolicy 其实已经注册成功。
                inProc && trackCount < 0 -> "已注册（注入轨数待 helper 回报）$sysNote"
                inProc -> "已注册 $trackCount 条注入轨$sysNote"
                err != null -> "注册失败：$err"
                else -> "未开启（请在上方开关启用）"
            },
        )
    }

    /** 采集源候选（含一个"逻辑默认"）。 */
    fun captureCandidates(ctx: Context): List<Endpoint> {
        val real = enumerateInputs(ctx).filter { it.usable }
        val logical = Endpoint(
            id = -1,
            name = "原始麦克风（默认路由）",
            kind = "logical",
            usable = true,
            detail = "由系统自动选择，VOICE_RECOGNITION 通路",
        )
        return listOf(logical) + real
    }

    /** 注入源候选：目标应用会把它当成"麦克风"来读。 */
    fun injectCandidates(ctx: Context): List<Endpoint> {
        val submix = enumerateInputs(ctx).filter { it.kind == "remote_submix" }
        val list = mutableListOf(
            Endpoint(
                id = -2,
                name = "标准麦克风（虚拟注入）",
                kind = "logical",
                usable = true,
                detail = "注册 AudioPolicy 后创建，目标 App 无需改设置",
            ),
        )
        list += submix
        return list
    }

    /** 汇总探测。 */
    fun probe(ctx: Context, rootType: String): Snapshot {
        val caps = captureCandidates(ctx)
        val inj = injectCandidates(ctx)
        val pol = readPolicyState(ctx, rootType)
        val rootOk = rootType != "none"
        val summary = buildString {
            append("采集 ${caps.size} 路 · 注入 ${inj.size} 路")
            append(" · 路由策略 ")
            append(if (pol.registered) "已注册" else "未注册")
            append(" · ")
            append(if (rootOk) "root $rootType" else "未授权 root")
        }
        return Snapshot(caps, inj, pol, rootOk, rootType, summary)
    }
}
