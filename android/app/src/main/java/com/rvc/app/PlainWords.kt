/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 引擎、下载器、安装器的原话 → 一看就懂的一句话（纯 JVM，可单测；T-138）。
 *
 * 原话照旧进日志，判断逻辑也照旧认原话；只有要上屏的这一份从这里过。
 * 换掉的原话交给 [keepOriginal] 记进诊断报告，[SEE_REPORT] 才不是空话。
 */
internal object PlainWords {
    /** 换掉的原话交给谁记：应用启动时接到诊断事件里，单测里什么都不做。 */
    @Volatile var keepOriginal: (String) -> Unit = {}

    const val SEE_REPORT = "出了点问题，原因记在诊断报告里（设置 → 诊断）"
    const val UNKNOWN = "没有说明原因，可以再试一次"

    /** 普通用户看不懂的词。界面文案的守卫测试也认这一份，不另立清单。 */
    val JARGON = Regex(
        listOf(
            // 任务编号、调试键值、路径、异常类名
            """(?<![A-Za-z0-9])(?:T|PR|V|N|E)-\d{1,3}(?!\d)""", """PR-[A-Z](?![A-Za-z])""", """（[A-Z]\d{1,2}）""",
            """0x[0-9a-fA-F]+""", """[0-9a-f]{16,}""", """[A-Za-z]+(?:Exception|Error)(?![a-z])""",
            """(?<![A-Za-z])(?:uid|pid|rc|gen|phase|err|token|grant|sr|version|f0)\s*=""", """/(?:data|sdcard|storage|proc)/""",
            // 库、格式、系统接口
            """SHA-?256""", "manifest", "model_id", """update\.json""", "(?i:stream-qdq|onnx)", "QDQ", "(?i:FP(?:16|32))",
            """(?<![A-Za-z])(?:ORT|QNN|HTP|SAF|RTF|AEC|AGC|JSON|MIME|PCM|URL|DSP)(?![A-Za-z])""", "ModelScope",
            "SoC", "HTTP(?!S)", "(?i:binder)", "helper", "dumpsys", "app_process", "UserService", "AudioRecord", "AudioTrack", "AudioPolicy", "AudioMix",
            "Oboe", "VMIC", "MediaCodec", "HuBERT", "RMVPE", "FCPE", "AstraF0", "GTCRN", "RNNoise", "DPDFNet", "Silero", "SOLA",
            // 工程说法
            "注入", "事务", "暂存", "代际", "句柄", "握手", "落盘", "符号链接", "清单", "生成器", "特征维", "特征头", "共享件", "端上", "直导", "热切",
            "回落", "回退", "熔断", "看门狗", "滞后", "块长", "块预算", "步进", "单块", "丢块", "补静音", "干跑", "量化", "遥测", "旁路", "直通",
            "自激", "零输出", "全零", "路由", "录音源", "采集源", "重建", "预热", "验签", "校验", "收敛", "线程", "会话", "管线", "末级", "附图",
            "静默", "降级", "仲裁", "推理", "张量", "前瞻", "重定向", "镜像", "元数据", "归档", "(?:长度|大小|体积|形状|元素数)不符",
        ).joinToString("|"),
    )

    private val CHINESE = Regex("[\\u4e00-\\u9fff]")

    /** 有中文、又没有上面那些词，就可以原样给用户看。 */
    fun isPlain(text: String): Boolean = CHINESE.containsMatchIn(text) && !JARGON.containsMatchIn(text)

    /** 启动前就能判定的「缺档位」和引擎里报的同一件事，说法只有这一句。 */
    fun noTier(tier: String): String = "这个音色没有${tier}的版本，请切换到标准档，或用 .pth 重新导入"

    /** 失败原因。已经是人话的原样放行。 */
    fun reason(raw: String?): String {
        val said = raw?.trim().orEmpty()
        if (said.isEmpty()) return UNKNOWN
        if (isPlain(said)) return said.lineSequence().first { it.isNotBlank() }.trim()
        keepOriginal(said)
        NO_TIER.find(said)?.let { return noTier(it.groupValues[1]) }
        return REASONS.firstOrNull { it.first.containsMatchIn(said) }?.second ?: SEE_REPORT
    }

    /** 异常的原因：消息是人话就用消息，否则连类名一起认。 */
    fun why(error: Throwable): String {
        val said = error.message?.trim().orEmpty()
        return reason(if (isPlain(said)) said else "${error.javaClass.simpleName} $said")
    }

    /** 引擎运行时报的状态。返回 null 表示这句对用户没用，不必打断他。 */
    fun status(raw: String): String? {
        val said = raw.trim()
        FAILED.find(said)?.let { hit ->
            val head = if (hit.groupValues[1] == "试听启动失败") EngineStartFailure.NOTICE_PREFIX else EngineStartFailure.RUNTIME_PREFIX
            return head + reason(hit.groupValues[2])
        }
        STATUSES.firstOrNull { it.first.containsMatchIn(said) }?.let { (_, words) ->
            if (words != null) keepOriginal(said)
            return words
        }
        if (isPlain(said)) return said
        val tone = NoticePolicy.classify(said)
        return if (tone == NoticeTone.ERROR || tone == NoticeTone.WARN) reason(said) else null
    }

    private fun rule(pattern: String) = Regex(pattern, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    private val NO_TIER = rule("该音色缺少(.+?)所需的生成器")
    private val FAILED = rule("^(试听启动失败|采集失败|播放失败)：(.*)$")

    private val THEIRS = rule("HTTP ?[45]\\d\\d|JSON|没有递归文件列表")

    /** 这句说的是对方服务器答得不对，而不是手机没连上网。地址上没有东西（404）另有说法，不算。 */
    fun theirFault(raw: String): Boolean = "404" !in raw && THEIRS.containsMatchIn(raw)

    /** 从上往下认，先认到的算数：具体的在前，笼统的在后。 */
    internal val REASONS: List<Pair<Regex, String>> = listOf(
        // 开启变声、换音色
        rule("请先选择一个") to "请先在「音色」页选一个音色",
        rule("旧角色的模型还没释放完") to "上一个音色还没退出，请稍后再换",
        rule("收敛|还没释放完|调用未返回|还没有完全停下") to "上一次变声还没完全停下，请稍等几秒再开启；一直这样就重启应用",
        rule("4 倍块长") to "手机一时忙不过来，请先停止变声，再换音色",
        rule("不兼容") to "这两个音色的规格不同，不能边变边换，请先停止变声",
        rule("音高模型都用不了") to "识别音高的文件都用不了，请到「设置 → 引擎与资源」重新下载",
        rule("在这部手机上算不了") to "这个文件在这部手机上用不了，没有装上",
        rule("缺少.*(hubert|rmvpe|fcpe|astraf0)|基础模型") to "缺少必备资源，请到「设置 → 引擎与资源」一键下载",
        rule("连着蓝牙时麦克风") to "麦克风可能被蓝牙设备占着，请断开蓝牙，或关掉它的通话音频再试",
        rule("麦克风.*全零") to "麦克风一直没有声音，可能正被别的应用占用",
        rule("零输出") to "变声一直没有出声",
        rule("连续重建采集失败") to "麦克风断开后没能接上，请检查耳机或麦克风",
        rule("AudioRecord|录音端") to "麦克风没能打开，可能正被别的应用占用",
        rule("AudioTrack|Oboe") to "声音输出没能打开，请稍等几秒再试",
        // 手机本身
        rule("存储空间|空间不足|ENOSPC|No space left") to "手机存储空间不够，请清理后再试",
        rule("OutOfMemory|内存不足|Failed to allocate") to "手机内存不够，请关掉几个应用再试",
        rule("Permission denied|EACCES|SecurityException") to "没有权限读取这个文件，请重新选一次",
        // 通道
        rule("系统不允许 Shizuku|音频路由权限|MODIFY_AUDIO_ROUTING") to "这台手机不允许 Shizuku 接管麦克风，请改用 Root，或只用外放",
        rule("不是官方版|第三方.*(Shizuku|兼容)") to "现在装的 Shizuku 不是官方版，请换成官方版再授权",
        rule("Shizuku (未运行|未授权)|尚未授权|需要 Shizuku 授权") to "请先打开 Shizuku，并允许鲸变使用",
        rule("无法读取 helper 状态") to "通道没能打开，请在 KernelSU / Magisk 里允许鲸变；还不行就重启一次手机",
        rule("需要 root|可用的 su") to "没拿到 Root 权限，请在 KernelSU / Magisk 里允许鲸变",
        rule("LOOP_BACK|未释放的路由") to "系统还占着上一次的通道，重启一次手机就好",
        rule("取代|取消|作废|Interrupted|Cancellation") to "已取消",
        rule("Shizuku|binder|注入服务|注入进程|bindUserService") to "和 Shizuku 的连接断了，请确认它还在运行，再试一次",
        rule("helper|VMIC|端口|注入") to "通道没能打开，请再试一次；还不行就重启手机",
        // 音色文件
        rule("更新源|更新包|update\\.json|APK") to "更新信息有问题，请稍后再试，或打开发布页手动下载",
        rule("张量|pickle|元素数不符|形状不符|结构和模板") to "这个 .pth 不完整或格式不对，请换一个试试",
        rule("共享件|暂存|事务|备份|符号链接|落盘") to "文件没能写进手机，请重启应用后再试一次",
        rule("(zip|压缩|展开).*(超过|过大|限制)") to "压缩包太大了，请先解开再导入",
        rule("zip|归档|架构不匹配|解压") to "这个压缩包不是鲸变能用的音色包",
        rule("音色包") to "这个音色包不完整或被改过，请重新获取",
        rule("角色|manifest|model_id|生成器|清单") to "这个音色的文件不完整或被改过，请删掉后重新导入",
        // 下载
        rule("404") to "这个地址上没有文件，可能已经下架",
        rule("HTTP ?429") to "对方说问得太勤，过一会儿再试",
        rule("HTTP ?5\\d\\d") to "对方平台暂时出了问题，不是你的网络，过一会儿再试",
        rule("HTTP ?4\\d\\d") to "对方平台没有给，可能要先登录，也可能已经下架",
        rule("UnknownHost|Unable to resolve|timed? ?out|Timeout|ConnectException|Failed to connect|SSL|重定向|HTTP|镜像|Connection|end of stream|unreachable|URL") to
            "连不上下载地址，请检查网络后再试",
        rule("ModelScope|JSON") to "对方暂时没有给出内容，请稍后再试",
        rule("SHA-?256|校验|不符|声明大小") to "文件不完整或已损坏，请重新获取",
        // 普通文件
        rule("FileNotFound|ENOENT|No such file") to "找不到这个文件，可能已经被移走",
        rule("解码|MediaCodec|MIME|音轨|PCM") to "这个音频文件打不开，请换一个试试",
        // 引擎里面
        rule("QNN|HTP|NPU") to "NPU 这次没用上，可以先关掉 NPU 加速",
        rule("ORT|onnx|推理|会话|线程|输出|张量|引擎|合成|特征") to "变声模型没能运行，请重新开启变声；一直这样就重新导入这个音色",
    )

    /** 第二项是 null 的只写日志：要么启动时一闪而过，要么说的是没有变化。 */
    internal val STATUSES: List<Pair<Regex, String?>> = listOf(
        rule("正在加载原生") to "正在加载音色…",
        rule("管线已启动|原生引擎已启动|角色试听已启动|机架就绪|原生角色就绪|原生引擎已停止|已保持当前角色|输出走耳机|降噪已启用$") to null,
        rule("机架引擎创建失败") to "音效机架没能打开，这次先不用它",
        rule("降噪创建失败") to "降噪没能打开，这次先不用它",
        rule("输出走外放") to "正在用外放，已打开回声消除",
        rule("输入设备已变化") to "麦克风已切换，变声继续",
        rule("自激") to "外放的声音又被录了进去，已自动调低音量",
        rule("连着蓝牙时麦克风连续") to "麦克风可能被蓝牙设备占着，通道已关闭；请断开蓝牙，或关掉它的通话音频再试",
        rule("麦克风.*全零") to "麦克风 5 秒没有声音，可能正被占用；通道已关闭，其他 App 用回原来的麦克风",
        rule("零输出") to "变声断了 5 秒，通道已关闭，其他 App 用回原来的麦克风；请重新开启变声",
        rule("Oboe 输出异常") to "低延迟输出异常，已换回普通输出",
        rule("Oboe 输出实验") to "低延迟输出已启用",
        rule("高音质档先少听") to "手机有点吃力，已自动减轻高音质档的负担",
        // 实验开关与 NPU：引擎分「正在改用」和「已改用」两句报，换成了才能说已改用
        rule("^已改用.*QDQ") to "已改用标准精度，变声继续",
        rule("末级 FP32 已启用") to "高精度实验已启用",
        rule("末级 FP32.*推理超过") to "高精度实验没跟上，正在改用标准精度；一直没有声音就重启应用",
        rule("末级 FP32.*正在改用") to "高精度实验没跟上，正在改用标准精度",
        rule("末级 FP32") to "高精度实验这次没用上，继续用标准精度",
        rule("推理超过") to "NPU 没跟上，正在改用 CPU；一直没有声音就重启应用",
        rule("正在改用 ?CPU") to "NPU 没跟上，正在改用 CPU",
        rule("NPU (未证实|不可用|建会话失败)|会话额度不足") to "NPU 这次没用上，已改用 CPU",
        rule("检索索引已跳过") to "这个音色的索引没读出来，音色度暂时不起作用",
        rule("角色热切换失败") to "换音色失败，变声已停止，请重新开启",
        rule("正在后台加载角色") to "正在换音色，声音不会断",
        rule("^本次使用 .*未安装") to "选的音高算法还没下载，这次先用另一种；下载在设置的开发者选项里",
        rule("^本次使用 ") to "原来的音高算法这次没用上，已换成另一种，变声继续",
        rule("本块已补静音") to "有一小段声音处理失败，已跳过",
    )
}
