/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * 应用闲着时在后台一步一步往下做的准备工作。每一步之前先问一次还要不要继续：用户一点开始就让路，
 * 做完的部分照样有用。任何一步失败都只意味着这一步没省下时间，开始变声时会照常再做。
 */
internal class WarmStart(private val clock: () -> Long = System::nanoTime) {
    /** [work] 返回要写进报告的补充说明，没有就返回 null。 */
    class Step(val label: String, val work: () -> String?)

    @Volatile private var progress = "还没做"

    fun describe(): String = progress

    /** 返回做完的步数。 */
    fun run(steps: List<Step>, stillWanted: () -> Boolean): Int {
        val done = ArrayList<String>()
        for (step in steps) {
            if (!stillWanted()) {
                // 一步都没做就不改上一次的结论。
                if (done.isNotEmpty()) progress = (done + "做到「${step.label}」之前让路").joinToString("、")
                return done.size
            }
            if (done.isEmpty()) progress = "刚开始"
            val begin = clock()
            val note = try {
                step.work()
            } catch (t: Throwable) {
                "没做成（${t.message ?: t.javaClass.simpleName}）"
            }
            done += "${step.label} ${(clock() - begin) / 1_000_000L}ms" + note?.let { "（$it）" }.orEmpty()
            progress = done.joinToString("、")
        }
        return done.size
    }

    companion object {
        private const val CHUNK = 1 shl 20

        /**
         * 把文件读一遍，让系统把它们留在文件缓存里，随后的内存映射加载就不用等闪存。不占应用自己的内存；
         * 系统内存紧张时会自行回收。返回读到的字节数。
         */
        fun readThrough(files: List<File>, stillWanted: () -> Boolean): Long {
            val chunk = ByteBuffer.allocateDirect(CHUNK)
            var total = 0L
            for (file in files) {
                if (!file.isFile) continue
                FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
                    while (stillWanted()) {
                        chunk.clear()
                        val read = channel.read(chunk)
                        if (read < 0) break
                        total += read
                    }
                }
            }
            return total
        }
    }
}
