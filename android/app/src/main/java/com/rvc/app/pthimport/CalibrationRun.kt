/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

/**
 * T-187：导入 .pth 时校准用的那一次会话怎么省内存。
 *
 * 校准要把每一层的输出都交回来（二百多个张量），ORT 默认的内存池把用过的都攥在手里，还按最大的样子预先排好，
 * 峰值就高。这里只跑几遍、跑完就关，不值得攒，两样都关掉。它们只管内存从哪来、留多久，不参与计算，校准结果不变。
 *
 * 只给校准用。实时变声、文件变声的会话一直在跑，靠内存池才不会每段都去要内存，不许改成这样。
 */
internal object CalibrationMemory {
    fun applyTo(options: OrtSession.SessionOptions): String = lean(options::setCPUArenaAllocator, options::setMemoryPatternOptimization)

    /** 关掉两个开关，返回真的关掉了什么。省不成内存不是导入失败的理由：哪个关不掉就照默认来。 */
    fun lean(arena: (Boolean) -> Unit, pattern: (Boolean) -> Unit): String =
        listOf("内存池" to arena, "内存规划" to pattern)
            .mapNotNull { (name, switch) -> name.takeIf { runCatching { switch(false) }.isSuccess } }
            .joinToString("、").ifEmpty { "都没关成" }

    /** 从 `/proc/self/status` 里取这个进程到现在最多占过多少内存（MB）；读不出来返回 null。 */
    fun peakMb(status: String): Long? = status.lineSequence().firstOrNull { it.startsWith("VmHWM:") }
        ?.filter(Char::isDigit)?.toLongOrNull()?.let { it / 1024 }
}

/** 每一层输出的最小值和最大值，一遍一遍累上去。只在 [take] 里读一次，不留着那块内存：会话关了它就没了。 */
internal class RangeCollector {
    private val low = HashMap<String, Float>()
    private val high = HashMap<String, Float>()
    private val scratch = FloatArray(8192)

    fun take(name: String, values: FloatBuffer) {
        val (lo, hi) = PthImport.minMax(values, scratch)
        low[name] = minOf(low[name] ?: lo, lo)
        high[name] = maxOf(high[name] ?: hi, hi)
    }

    fun ranges(): PthImport.Ranges = PthImport.Ranges(low, high)
}
