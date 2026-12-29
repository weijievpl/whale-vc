package com.rvc.app

import com.rvc.app.pthimport.PthImportErrors
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 批量导入 .pth / .zip 的排队状态与文案（纯 JVM，不 import android.*）。
 *
 * - 顺序处理，同一时刻只转换一个；单次最多 [MAX_ITEMS] 个，多出来的直接记为跳过；
 * - 单个失败只记原因，不影响后续；取消后当前项记为已取消（或做完注册后停止），其余未开始的记为已取消；
 * - 任务条文案「第 x/y 个 · 文件名 · 阶段」，总进度 = (已完成个数 × 100 + 当前项进度) / 总数。
 */
class BatchImportPlan(val items: List<Item>) {
    data class Item(val key: String, val name: String)
    enum class Kind { PTH, ZIP, SKIP }
    enum class Outcome { PENDING, OK, FAILED, SKIPPED, CANCELLED }

    private val outcomes = Array(items.size) { if (it < MAX_ITEMS) Outcome.PENDING else Outcome.SKIPPED }
    private val reasons = Array<String?>(items.size) { if (it < MAX_ITEMS) null else "超出单次 $MAX_ITEMS 个上限" }

    /** 新装成了哪个音色；只补了文件的、装的是公共文件的没有。 */
    private val made = arrayOfNulls<String>(items.size)
    private val patched = BooleanArray(items.size)
    private val kept = BooleanArray(items.size)

    /** 这一行是个压缩包的话，里面那一份。 */
    private val inside = arrayOfNulls<BatchImportPlan>(items.size)

    val size: Int get() = items.size

    fun outcome(index: Int): Outcome = outcomes[index]
    fun isPending(index: Int): Boolean = outcomes[index] == Outcome.PENDING

    /** 失败、跳过的原因，或者成功时要提醒的话。 */
    fun reason(index: Int): String? = reasons[index]

    fun overallPercent(index: Int, itemPercent: Int): Int {
        if (items.isEmpty()) return 0
        return ((index.coerceIn(0, items.size) * 100 + itemPercent.coerceIn(0, 100)) / items.size).coerceIn(0, 100)
    }

    fun stageText(index: Int, name: String, stage: String): String =
        "第 ${index + 1}/${items.size} 个 · ${shortName(name)} · $stage"

    /**
     * 挨个装还没有结果的：单个失败只记下原因、继续下一个；手机里已经有的跳过；取消后停在手头这个。
     * [install] 返回要提醒用户的话，[show] 收总进度。
     */
    internal fun runEach(cancel: AtomicBoolean, show: (String, Int) -> Unit, install: (Int, Item, (String, Int) -> Unit) -> String?) {
        for ((i, item) in items.withIndex()) {
            if (cancel.get()) break
            if (!isPending(i)) continue
            try {
                val note = install(i, item) { text, pct ->
                    show(if (size == 1) text else stageText(i, item.name, text), overallPercent(i, pct))
                }
                ok(i, note)
            } catch (c: CancellationException) {
                if (!cancel.get()) throw c
                cancelFrom(i)
            } catch (already: VoiceKept) {
                keep(i, already.message.orEmpty())
            } catch (e: Throwable) {
                fail(i, PlainWords.why(e))
            }
        }
        if (cancel.get()) cancelRemaining()
    }

    /** 一整个压缩包在外层清单 [outer] 里只占第 [index] 行：有没装上的算失败，全都跳过才算跳过，其余算成功并带上要说的话。 */
    internal fun foldInto(outer: BatchImportPlan, index: Int) {
        outer.inside[index] = this
        val said = if (size == 1) reasons[0] else remarks().joinToString("，").ifEmpty { null }
        val done = count(Outcome.OK)
        when {
            done + count(Outcome.SKIPPED) < size ->
                outer.fail(index, if (size == 1) said ?: "没能装上" else "里面 $size 个装上了 $done 个，$said")
            done == 0 -> outer.skip(index, said.orEmpty())
            else -> outer.ok(index, said)
        }
    }

    /** [note]：成功了，但有一点要告诉用户（比如附带的索引没用上）。 */
    fun ok(index: Int, note: String? = null) = settle(index, Outcome.OK, note)
    fun fail(index: Int, reason: String) = settle(index, Outcome.FAILED, reason)
    fun skip(index: Int, reason: String) = settle(index, Outcome.SKIPPED, reason)

    /** 手机里已经有了，原来的没动。 */
    fun keep(index: Int, reason: String) {
        kept[index] = true
        skip(index, reason)
    }

    /** 这一行新装成了 [id]。 */
    fun made(index: Int, id: String) {
        made[index] = id
    }

    /** 这一行只给已有的音色补了文件。 */
    fun patched(index: Int) {
        patched[index] = true
    }

    /** 一个个数清楚，压缩包里的也拆开数。 */
    internal fun tally(): ImportTally = items.indices.fold(ImportTally()) { sum, i -> sum + (inside[i]?.tally() ?: row(i)) }

    private fun row(i: Int): ImportTally {
        val missed = listOf(ImportTally.Miss(shortName(items[i].name), reasons[i].orEmpty()))
        return when (outcomes[i]) {
            Outcome.OK -> made[i]?.let { ImportTally(made = listOf(ImportTally.Made(it, reasons[i], items[i].name))) } ?: ImportTally(patched = if (patched[i]) 1 else 0)
            Outcome.SKIPPED -> if (kept[i]) ImportTally(kept = 1) else ImportTally(skipped = 1, misses = missed)
            Outcome.FAILED -> if (reasons[i] == PthImportErrors.ERR_VOICE_EXISTS) ImportTally(kept = 1) else ImportTally(failed = 1, misses = missed)
            Outcome.CANCELLED, Outcome.PENDING -> ImportTally(cancelled = 1)
        }
    }

    fun cancelFrom(index: Int) = settle(index, Outcome.CANCELLED, null)

    fun cancelRemaining() {
        for (i in outcomes.indices) if (outcomes[i] == Outcome.PENDING) outcomes[i] = Outcome.CANCELLED
    }

    fun count(outcome: Outcome): Int = outcomes.count { it == outcome }

    /** 结束提示：成功数在前；失败 / 跳过 / 要提醒的逐个列出文件名与原因（最多 3 个，其余计数）。 */
    fun summary(): String = (listOf("批量导入结束：成功 ${count(Outcome.OK)}/${items.size} 个") + remarks()).joinToString("\n")

    /** 除了成功数还要说的话；全都顺利时为空。 */
    fun remarks(): List<String> = buildList {
        fun list(label: String, idx: List<Int>) {
            if (idx.isEmpty()) return
            val shown = idx.take(3).joinToString("；") { i ->
                shortName(items[i].name) + (reasons[i]?.let { "（${it.take(60)}）" } ?: "")
            }
            add("$label ${idx.size} 个：$shown" + if (idx.size > 3) " 等" else "")
        }
        list("失败", outcomes.indices.filter { outcomes[it] == Outcome.FAILED })
        list("跳过", outcomes.indices.filter { outcomes[it] == Outcome.SKIPPED })
        val cancelled = count(Outcome.CANCELLED)
        if (cancelled > 0) add("已取消 $cancelled 个")
        list("提醒", outcomes.indices.filter { outcomes[it] == Outcome.OK && reasons[it] != null })
    }

    private fun settle(index: Int, outcome: Outcome, reason: String?) {
        if (outcomes[index] != Outcome.PENDING) return
        outcomes[index] = outcome
        reasons[index] = reason
    }

    companion object {
        const val MAX_ITEMS = 50

        fun kindOf(name: String): Kind {
            val n = name.trim().lowercase()
            return when {
                n.endsWith(".pth") -> Kind.PTH
                n.endsWith(".zip") -> Kind.ZIP
                else -> Kind.SKIP
            }
        }

        private fun shortName(name: String): String = if (name.length <= 32) name else name.take(29) + "…"
    }
}
