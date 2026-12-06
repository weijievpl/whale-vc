package com.rvc.app

import java.io.File
import org.json.JSONObject

/**
 * 【0.5.1 热修】`rvc_status.json` 的「停机终态」快照写入。
 *
 * 真机验收暴露的缺陷：这个文件**只在变声运行中的每秒轮询里**被刷新。通过通知栏
 * `RvcStopReceiver`（或正常停止）停机后，界面已经回到「待命」、`RvcAudioService`
 * 也已退出，但磁盘上的 `rvc_status.json` 仍留着停机前最后一次写的
 * `"engineRunning": true, "halActive": true` —— 外部诊断与自动化验收会据此误判
 * 引擎仍在运行。
 *
 * 这里提供一个**纯 JVM 可测**的轻量写入器：
 * - 字段名与运行态快照完全一致，只是取值改为停机终态；
 * - 同目录临时文件 + `fd.sync()` → `ATOMIC_MOVE`，保证任何时刻读到的都是完整 JSON
 *   （不会出现半截文件），`finally` 清理残留 `.tmp`；
 * - 不碰任何音频/推理代码，不做 IO 之外的副作用。
 */
object StatusSnapshot {

    const val FILE_NAME = "rvc_status.json"

    /** 停机终态里 `engineRate` 的取值（与运行态同一字段名）。 */
    const val STOPPED_ENGINE_RATE = "未运行"
    const val STOPPED_INJECT_RATE = "通道未开启"

    /**
     * 【审计返工 B1】所有 `rvc_status.json` 写入的**串行锁**。
     *
     * 运行态轮询（每秒）与停机终态（两处出口）是多写者。没有这把锁时，
     * 停机已写出 `engineRunning=false` 的终态后，迟到的运行态写入仍可能把
     * `engineRunning=true` 覆写回去——正是第 7 轮审计指出的竞态。
     */
    private val writeLock = Any()

    /**
     * 串行化「停机清理副作用」与「新会话启动世代推进」的外层锁。
     *
     * 全局锁序严格为 **lifecycleLock → writeLock**；`writeStoppedIf()` /
     * `writeRunningIf()` 只获取 `writeLock`，永不反向获取 `lifecycleLock`，无死锁环。
     */
    private val lifecycleLock = Any()

    /**
     * 【第 8 轮返工】单调递增的引擎会话世代号。
     *
     * 每次启动新引擎会话时 [advanceGeneration] 递增一次；所有**启动前捕获**的旧
     * 停机收尾（旧 `expectedGeneration`）在新世代里自动作废——这是「异步停机与
     * 快速重启交错」竞态的对称收口：`writeRunningIf` 防旧运行态覆写终态，
     * `writeStoppedIf` 防旧停机覆写新运行态。
     */
    private val sessionGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    /** 读取当前引擎会话世代号（停机流程发起前捕获）。 */
    fun currentGeneration(): Long = sessionGeneration.get()

    /**
     * 启动新引擎会话时递增世代号，使所有尚未收尾的旧停机快照自动作废。
     *
     * 【第 9 轮收口】必须与 [writeRunningIf] / [writeStoppedIf] 共享 [writeLock]：
     * 保证任何正在临界区内提交停机快照的旧线程必须先完成落盘并释放锁，
     * 新世代才能推进并启动引擎；反之若新世代先拿到锁推进世代，旧停机随后
     * 进入临界区会因 `expectedGeneration != sessionGeneration` 直接作废。
     * [writeLock] 为严格叶子锁（内部不获取其他锁），不存在死锁风险。
     */
    fun advanceGeneration(): Long = synchronized(lifecycleLock) {
        synchronized(writeLock) {
            sessionGeneration.incrementAndGet()
        }
    }

    /**
     * 仅当当前世代仍等于 [expectedGeneration] 时，在 [lifecycleLock] 保护下执行完整停机清理。
     *
     * teardown lambda 可以调用 `writeStoppedIf()`（锁序 lifecycleLock → writeLock）。
     * 两种时序均安全：停机先拿锁 → 完整 teardown 完成并释放锁，新启动才能推进世代；
     * 新启动先拿锁 → 世代推进后释放锁，迟到旧停机见世代过期即跳过所有破坏性副作用。
     */
    fun runTeardownIfCurrent(expectedGeneration: Long, teardown: () -> Unit): Boolean =
        synchronized(lifecycleLock) {
            if (sessionGeneration.get() != expectedGeneration) return@synchronized false
            teardown()
            true
        }

    /**
     * 把 `rvc_status.json` 原子改写为「已停机」终态快照。
     *
     * @param filesDir App 私有目录（`context.filesDir`）
     * @param notice 可选：本次停机附带的一句说明，写进 `notice` 字段
     * @return 是否写入成功（失败只返回 false，不抛异常——停机路径绝不能被诊断写入拖垮）
     */
    /**
     * 【第 8 轮返工】带世代与状态双重核验的停机终态写入（与 [writeRunningIf] 完全对称）。
     *
     * 锁内双重核验，任一失败即放弃写入：
     * 1. `expectedGeneration != currentGeneration` → 停机发起后引擎已重启，旧收尾作废；
     * 2. `isStillStopped()` 为 false → 用户已重新启动（或引擎自恢复），不能写停机态。
     */
    fun writeStoppedIf(
        filesDir: File,
        notice: String? = null,
        expectedGeneration: Long? = null,
        isStillStopped: () -> Boolean,
    ): Boolean = runCatching {
        synchronized(writeLock) {
            if (expectedGeneration != null && sessionGeneration.get() != expectedGeneration) {
                return@synchronized false
            }
            if (!isStillStopped()) return@synchronized false
            writeAtomically(File(filesDir, FILE_NAME), stoppedJson(notice))
            true
        }
    }.getOrDefault(false)

    /** 兼容便捷入口（内部/测试用）；生产停机出口一律走 [writeStoppedIf]。 */
    fun writeStopped(filesDir: File, notice: String? = null): Boolean =
        writeStoppedIf(filesDir, notice, null) { true }

    /**
     * 【审计返工 B1】运行态快照的**带状态复核的原子写入**。
     *
     * 在锁内**二次复核** [isStillRunning]：若停机已发生（`AppAudioPreview.isRunning()`
     * 已被置 false），迟到的运行态写入直接放弃，绝不覆写停机终态。时序无论谁先：
     * - 停机先拿锁 → 运行态后到，复核失败 → 磁盘保持终态；
     * - 运行态先拿锁 → 原子写完释放 → 停机再拿锁用终态覆盖 → 磁盘最终仍是终态。
     */
    fun writeRunningIf(
        filesDir: File,
        jsonText: String,
        isStillRunning: () -> Boolean,
    ): Boolean = runCatching {
        synchronized(writeLock) {
            if (!isStillRunning()) return@synchronized false
            writeAtomically(File(filesDir, FILE_NAME), jsonText)
            true
        }
    }.getOrDefault(false)

    /** 生成停机终态 JSON 文本（纯函数，便于单测直接断言字段）。 */
    internal fun stoppedJson(notice: String?, now: Long = System.currentTimeMillis()): String {
        val json = JSONObject()
        json.put("ts", now)
        json.put("engineRunning", false)
        json.put("halActive", false)
        json.put("injectRunning", false)
        json.put("injectError", JSONObject.NULL)
        json.put("engineProduced", 0)
        json.put("injectWritten", 0)
        json.put("engineRate", STOPPED_ENGINE_RATE)
        json.put("injectRate", STOPPED_INJECT_RATE)
        json.put("engineInfo", "")
        json.put("mode", "")
        json.put("feat", "")
        json.put("ctxOk", JSONObject.NULL)
        json.put("ctxSrc", "")
        json.put("injectTargets", org.json.JSONArray())
        json.put("captureSource", "")
        json.put("rootType", "")
        json.put("notice", notice.orEmpty().replace("\"", "'").replace("\n", " "))
        return json.toString()
    }

    /** 同目录临时文件 + 原子替换；不支持原子移动时回退 renameTo，`finally` 清 `.tmp`。 */
    private fun writeAtomically(target: File, text: String) {
        val dir = target.parentFile ?: error("rvc_status.json 没有父目录")
        val temp = File(dir, ".rvc_status-${java.util.UUID.randomUUID()}.tmp")
        try {
            java.io.FileOutputStream(temp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            try {
                java.nio.file.Files.move(
                    temp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                require(temp.renameTo(target)) { "无法提交 rvc_status.json" }
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }
}
