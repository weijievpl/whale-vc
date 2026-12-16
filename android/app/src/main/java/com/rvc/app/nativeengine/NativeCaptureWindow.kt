package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 core/src/main/java/micmask/core/CaptureWindow.java，38 行），
 * 改动清单：输入由 short[]（/32768f 归一化）改为 FloatArray（WhaleVC 侧已是 float 链路，
 *  AppAudioPreview 的 InputSpscRing 交来的就是 float PCM，不再二次归一化）；
 * 其余环形缓冲结构（next 写指针回绕、snapshot 拼出时间顺序窗口）照搬。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

/** Recorder-thread history. Each snapshot belongs to one asynchronous inference job. */
internal class NativeCaptureWindow(capacity: Int) {
    init { require(capacity > 0) { "empty capture window" } }
    private val history = FloatArray(capacity)
    private var next = 0

    fun clear() {
        history.fill(0f)
        next = 0
    }

    /** 追加一 hop 的 float PCM（@48k，长度任意；超过容量时回绕覆盖最旧数据）。 */
    fun append(pcm: FloatArray) {
        var offset = 0
        var count = pcm.size
        while (count > 0) {
            val n = minOf(count, history.size - next)
            pcm.copyInto(history, next, offset, offset + n)
            offset += n
            count -= n
            next += n
            if (next == history.size) next = 0
        }
    }

    /** 按时间顺序拼出整窗（长度 == capacity；冷启动时前部为零填充，见 §0.3）。 */
    fun snapshot(): FloatArray = snapshotInto(FloatArray(history.size))

    /** 【性能 P3】拼进调用方给的缓冲（长度须 == capacity）并返回同一缓冲；稳态零分配。 */
    fun snapshotInto(dst: FloatArray): FloatArray {
        require(dst.size == history.size) { "窗口缓冲长度 ${dst.size} != ${history.size}" }
        val tail = history.size - next
        history.copyInto(dst, 0, next, history.size)
        history.copyInto(dst, tail, 0, next)
        return dst
    }
}

/**
 * 【性能 P3】特征线程独占的窗口缓冲环（纯 JVM，可单测）。
 *
 * 每块的整窗快照只在特征线程（单线程 FIFO）里用完即弃，不交给合成线程。受理时在途块数 < [maxInFlight]，
 * 仍在特征队列里的块是受理序号连续的一段、最多 maxInFlight - 1 块，所以按受理序号轮用 maxInFlight + 1 块缓冲
 * 永远不会写到还在被读的那一块。旧版每块新建 48,960 个 float（约 196 KB），300ms 一块。
 * 只能由唯一的受理线程调用 [next]。
 */
internal class FeatureWindowPool(maxInFlight: Int, windowSize: Int) {
    init { require(maxInFlight >= 1 && windowSize > 0) }
    private val buffers = Array(maxInFlight + 1) { FloatArray(windowSize) }
    private var cursor = 0

    val size: Int get() = buffers.size

    fun next(): FloatArray {
        val buffer = buffers[cursor]
        cursor = (cursor + 1) % buffers.size
        return buffer
    }
}
