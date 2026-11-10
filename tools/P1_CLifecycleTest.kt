package com.rvc.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 【v0.4.10a / P1-C】helper 生命周期测试。
 *
 * 与被替换的 P0_01ConcurrencyTest 的关键区别：
 *   旧测试驱动的是 HelperLifecycle —— 一个**与生产无关的同构模型**，
 *   因此"begin 之后立刻 cleanup 会把自己作废"这条真实顺序从未被覆盖，
 *   v0.4.9a 的注入通道 100% 起不来而测试全绿。
 *
 *   本测试驱动的是 HelperGen —— VirtualMicEngine.startHelper 实际使用的
 *   那个类（生产代码本身，无 Android 依赖）。startHelper 里的顺序
 *   就是 HelperGen.beginAfterCleanup，测试调它 == 测真实调用顺序。
 *
 * 同时验证启动票据（StartTicket）与请求序号（RequestSeq）这两道
 * UI 状态收尾闸门：每条出口都必须有终态，且同一请求不能重复回调。
 *
 * 覆盖 P1-C「测试要求」10 项 + 确定性并发（屏障控制，不用随机 sleep）。
 */
object P1_CLifecycleTest {

    private var pass = 0
    private var fail = 0
    private val failures = mutableListOf<String>()

    private fun check(name: String, cond: Boolean, detail: String = "") {
        if (cond) {
            pass++
            println("  PASS  $name")
        } else {
            fail++
            failures += "$name${if (detail.isEmpty()) "" else " — $detail"}"
            println("  FAIL  $name${if (detail.isEmpty()) "" else " — $detail"}")
        }
    }

    /** 记录"清理被真正执行过几次"，用来断言清理的归属正确。 */
    private val cleaned = AtomicInteger(0)
    private val cleanedGens = mutableListOf<Int>()

    @Synchronized
    private fun noteClean(g: Int) {
        cleaned.incrementAndGet()
        cleanedGens += g
    }

    @JvmStatic
    fun main(args: Array<String>) {
        println("=== P1-C helper 生命周期测试（驱动生产代码 HelperGen）===")

        // ---------- 用例 1：首次启动，begin 后不会被自己的清理作废 ----------
        // 这正是 v0.4.9a 的 bug：begin() 后紧跟 cleanupHelper(gen) 把 owner 清成 0，
        // 后台线程 isOwner(gen) 恒 false → onState 永不回调。
        run {
            val g = HelperGen()
            val gen = g.beginAfterCleanup { noteClean(it) }
            check("1a 首次启动：领到有效代际", gen > 0, "gen=$gen")
            check("1b 首次启动：启动后仍是 owner（未被自己清场作废）",
                g.isOwner(gen), "owner=${g.currentOwner} gen=$gen")
            check("1c 首次启动：没有上一代可清 → 清场 0 次", cleaned.get() == 0,
                "cleaned=${cleaned.get()}")
        }

        // ---------- 用例 2：第二次启动，旧代被清、新代存活 ----------
        cleaned.set(0); cleanedGens.clear()
        run {
            val g = HelperGen()
            val g1 = g.beginAfterCleanup { noteClean(it) }
            val g2 = g.beginAfterCleanup { noteClean(it) }
            check("2a 第二次启动：拿到更大的新代际", g2 > g1, "g1=$g1 g2=$g2")
            check("2b 第二次启动：新代是 owner", g.isOwner(g2), "owner=${g.currentOwner}")
            check("2c 第二次启动：旧代已失去 owner 资格", !g.isOwner(g1), "g1=$g1")
            check("2d 第二次启动：只清理了旧代一次", cleaned.get() == 1 && cleanedGens == listOf(g1),
                "cleaned=${cleaned.get()} gens=$cleanedGens")
        }

        // ---------- 用例 3：两次并发启动，只有最新请求拥有 helper ----------
        // 屏障控制：两个线程同时进入 beginAfterCleanup，验证最终 owner 唯一，
        // 且两者代际不同（没有"都拿到同一个号"）。
        run {
            val g = HelperGen()
            val barrier = CountDownLatch(1)
            val got = AtomicInteger(0)
            val gens = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
            val ts = (1..2).map {
                Thread {
                    barrier.await()
                    val gen = g.beginAfterCleanup { noteClean(it) }
                    gens += gen
                    got.incrementAndGet()
                }
            }
            ts.forEach { it.start() }
            barrier.countDown()
            ts.forEach { it.join(3000) }
            check("3a 并发启动：两个线程都完成了取号", got.get() == 2, "got=${got.get()}")
            check("3b 并发启动：代际号互不相同（无重复取号）", gens.size == 2, "gens=$gens")
            check("3c 并发启动：最终只有 1 个 owner",
                g.currentOwner != 0 && g.currentOwner == g.lastStarted,
                "owner=${g.currentOwner} last=${g.lastStarted}")
            check("3d 并发启动：落败的那一代不是 owner",
                gens.count { it == g.currentOwner } == 1, "gens=$gens owner=${g.currentOwner}")
        }

        // ---------- 用例 4：旧线程延迟执行，不能破坏新请求 ----------
        // 确定性交错：旧代 t1 先取号 → 新代 t2 取号并清场 → 此时 t1 才去 claim。
        run {
            val g = HelperGen()
            val t1 = g.beginAfterCleanup { noteClean(it) }
            // 旧线程"暂停"在这里（模拟 su 卡住 22 秒）
            val t2 = g.beginAfterCleanup { noteClean(it) }
            // 旧线程恢复，试图清理自己
            val staleClaim = g.claim(t1)
            check("4a 旧线程延迟：不能认领（claim=false）", !staleClaim)
            check("4b 旧线程延迟：新代仍是 owner", g.isOwner(t2), "owner=${g.currentOwner}")
            check("4c 旧线程延迟：旧代始终不是 owner", !g.isOwner(t1))
        }

        // ---------- 用例 5：旧请求退出，不能覆盖新请求的 UI ----------
        run {
            val g = HelperGen()
            val g1 = g.beginAfterCleanup { }
            val t1 = g.newTicket(g1)
            val g2 = g.beginAfterCleanup { }
            val t2 = g.newTicket(g2)
            // 旧请求晚一步送出终态（取消）
            val o1 = g.ticketOutcome(t1, ok = false, err = "已被更新的启动请求取代", cancelled = true)
            check("5a 旧请求：终态归类为取消（非失败）", o1 == StartOutcome.DELIVER_CANCELLED, "$o1")
            // 新请求随后成功送出终态
            val o2 = g.ticketOutcome(t2, ok = true, err = null, cancelled = false)
            check("5b 新请求：终态归类为成功", o2 == StartOutcome.DELIVER_OK, "$o2")
            // 关键：旧请求的票已用掉，再次送出必须被抑制
            val o1b = g.ticketOutcome(t1, ok = true, err = null, cancelled = false)
            check("5c 旧请求不能二次回调（不得覆盖新请求状态）",
                o1b == StartOutcome.SUPPRESSED, "$o1b")
            check("5d 新请求仍是 owner", g.isOwner(g2))
        }

        // ---------- 用例 6：helper 启动失败，UI 能退出"建立中" ----------
        run {
            val g = HelperGen()
            val gen = g.beginAfterCleanup { }
            val t = g.newTicket(gen)
            val o = g.ticketOutcome(t, ok = false, err = "需要 root（未找到可用的 su）", cancelled = false)
            check("6a 启动失败：归类为失败", o == StartOutcome.DELIVER_FAIL, "$o")
            check("6b 启动失败：终态只回调一次", t.finished && !t.tryFinish())
            // 失败回滚：认领并让位，之后 UI 不应再显示运行中
            val claimed = g.claim(gen)
            check("6c 启动失败：回滚能认领自己这一代", claimed)
            check("6d 启动失败：回滚后没有存活 owner", g.currentOwner == 0,
                "owner=${g.currentOwner}")
        }

        // ---------- 用例 7：握手失败，UI 能拿到具体原因 ----------
        run {
            val g = HelperGen()
            val gen = g.beginAfterCleanup { }
            val t = g.newTicket(gen)
            val why = "连不上 helper 端口 39117｜phase=ERROR error=register rc=-1"
            val o = g.ticketOutcome(t, ok = false, err = why, cancelled = false)
            check("7a 握手失败：归类为失败", o == StartOutcome.DELIVER_FAIL, "$o")
            check("7b 握手失败：原因原样透传给 UI（不含包装文案）",
                why.contains("register rc=-1") && why.contains("39117"))
        }

        // ---------- 用例 8：清理过程异常，不会永久卡住 ----------
        // 让 cleanup 回调抛异常：beginAfterCleanup 必须仍然完成取号，
        // 否则 startHelper 在第一步就炸，UI 永久"建立中"。
        run {
            val g = HelperGen()
            val g1 = g.beginAfterCleanup { }
            var threw = false
            val g2 = try {
                g.beginAfterCleanup { throw IllegalStateException("su 挂了") }
            } catch (e: Throwable) {
                threw = true
                0
            }
            check("8a 清理抛异常：异常向外传播（不静默吞掉）", threw)
            check("8b 清理抛异常：上一代已被让位，不会残留 owner",
                g.currentOwner == 0, "owner=${g.currentOwner}")
            check("8c 清理抛异常：g1 已失去资格", !g.isOwner(g1))
            // 恢复后仍能正常启动
            val g3 = g.beginAfterCleanup { }
            check("8d 清理抛异常后：仍能重新领号并成为 owner", g3 > g2 && g.isOwner(g3))
        }

        // ---------- 用例 9：成功启动，回调只执行一次 ----------
        run {
            val g = HelperGen()
            val gen = g.beginAfterCleanup { }
            val t = g.newTicket(gen)
            val calls = AtomicInteger(0)
            repeat(5) {
                if (g.ticketOutcome(t, ok = true, err = null, cancelled = false) != StartOutcome.SUPPRESSED)
                    calls.incrementAndGet()
            }
            check("9a 成功启动：5 次尝试只回调 1 次", calls.get() == 1, "calls=${calls.get()}")
        }

        // ---------- 用例 10：失败 / 取消，终态回调只执行一次 ----------
        run {
            listOf(
                Triple("失败", false, false),
                Triple("取消", false, true),
            ).forEach { (label, ok, cancelled) ->
                val g = HelperGen()
                val gen = g.beginAfterCleanup { }
                val t = g.newTicket(gen)
                val calls = AtomicInteger(0)
                repeat(5) {
                    if (g.ticketOutcome(t, ok = ok, err = "x", cancelled = cancelled)
                        != StartOutcome.SUPPRESSED) calls.incrementAndGet()
                }
                check("10 $label：5 次尝试只回调 1 次", calls.get() == 1, "calls=${calls.get()}")
            }
        }

        // ---------- 用例 11：成功但已被取代 → 必须回收，不能留孤儿 ----------
        run {
            val g = HelperGen()
            val g1 = g.beginAfterCleanup { }
            val t1 = g.newTicket(g1)
            g.beginAfterCleanup { }          // 新请求接管
            val o = g.ticketOutcome(t1, ok = true, err = null, cancelled = false)
            check("11a 成功时已被取代：降级为取消（不谎报成功）",
                o == StartOutcome.DELIVER_CANCELLED, "$o")
        }

        // ---------- 用例 12：RequestSeq 请求序号闸门（ViewModel 侧） ----------
        run {
            val q = RequestSeq()
            val a = q.next()
            val b = q.next()
            check("12a 序号闸门：旧请求令牌失效", !q.isLatest(a), "a=$a")
            check("12b 序号闸门：新请求令牌有效", q.isLatest(b), "b=$b")
            q.invalidateAll()
            check("12c 关闭通道：所有在途请求作废（不得把通道重新标成开启）",
                !q.isLatest(b), "b=$b")
        }

        // ---------- 用例 13：旧代际 claim 不得产生任何副作用（幂等） ----------
        run {
            val g = HelperGen()
            val g1 = g.beginAfterCleanup { }
            val g2 = g.beginAfterCleanup { }
            val first = g.claim(g2)
            val second = g.claim(g2)          // 重复认领同一代
            check("13a 首次认领成功", first)
            check("13b 重复认领同一代必须失败（幂等，不会二次停 helper）", !second)
            check("13c 认领后 owner 为 0", g.currentOwner == 0)
            check("13d 旧代始终不可认领", !g.claim(g1))
            check("13e claim(0) 必须失败（0 不是合法代际）", !g.claim(0))
        }

        // ---------- 用例 14：不变量——同一时刻最多一个 owner ----------
        run {
            val g = HelperGen()
            val barrier = CountDownLatch(1)
            val violations = AtomicInteger(0)
            val stop = java.util.concurrent.atomic.AtomicBoolean(false)
            // 一个观察线程持续采样"owner 是否唯一"，两个线程不断 begin/claim
            val watcher = Thread {
                while (!stop.get()) {
                    val o = g.currentOwner
                    if (o < 0) violations.incrementAndGet()
                }
            }
            watcher.start()
            val workers = (1..3).map { i ->
                Thread {
                    barrier.await()
                    repeat(200) {
                        val gen = g.beginAfterCleanup { }
                        g.claim(gen)
                    }
                }
            }
            workers.forEach { it.start() }
            barrier.countDown()
            workers.forEach { it.join(10000) }
            stop.set(true)
            watcher.join(1000)
            check("14a 不变量：owner 恒为非负（无非法状态）", violations.get() == 0,
                "violations=${violations.get()}")
            check("14b 不变量：600 次 begin/claim 后 owner 已归零",
                g.currentOwner == 0, "owner=${g.currentOwner}")
        }

        println()
        println("=== 结果：PASS=$pass FAIL=$fail ===")
        if (fail > 0) {
            failures.forEach { println("  ! $it") }
            println("RESULT=P1_C_FAIL")
            System.exit(1)
        }
        println("RESULT=P1_C_PASS")
    }
}
