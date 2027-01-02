/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.nativeengine.DeviceTierAutoTuner.Fit
import com.rvc.app.nativeengine.F0Core.ASTRA
import com.rvc.app.nativeengine.F0Core.FCPE
import com.rvc.app.nativeengine.F0Core.RMVPE
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-187 / T-218：用哪个音高模型只在这里算一次；点了名的优先，手机里有一个能用的就能开始，「自动」照旧。 */
class F0ChoiceTest {
    private val few = listOf(1, 2)
    private val many = listOf(3, 4, 6, 8)
    private val unknown = listOf(0)

    /** 手机里有哪几个，八种：- R F RF A RA FA RFA。 */
    private val shelves = listOf(
        emptySet(), setOf(RMVPE), setOf(FCPE), setOf(RMVPE, FCPE), setOf(ASTRA), setOf(RMVPE, ASTRA), setOf(FCPE, ASTRA), setOf(RMVPE, FCPE, ASTRA),
    )

    /** 照着规格写的答案：每格是真正会用的那个，`-` = 没有能用的。4 种选法 × 8 种文件 × 3 种核数 = 96 格。 */
    @Test fun allNinetySixCombinationsFollowTheTable() {
        val table = listOf(
            Triple(null, few, "- R F F - R F F"),
            Triple(null, many, "- R F R - R F R"),
            Triple(null, unknown, "- R F R - R F R"),
            Triple(ASTRA, few, "- R F F A A A A"),
            Triple(ASTRA, many, "- R F F A A A A"),
            Triple(ASTRA, unknown, "- R F F A A A A"),
            Triple(FCPE, few, "- R F F A R F F"),
            Triple(FCPE, many, "- R F F A R F F"),
            Triple(FCPE, unknown, "- R F F A R F F"),
            Triple(RMVPE, few, "- R F R A R F R"),
            Triple(RMVPE, many, "- R F R A R F R"),
            Triple(RMVPE, unknown, "- R F R A R F R"),
        )
        var seen = 0
        for ((asked, cores, answers) in table) for ((shelf, answer) in shelves.zip(answers.split(" "))) {
            seen++
            for (n in cores) assertEquals("点名 $asked，$n 个大核，有 $shelf", answer, letter(F0Choice.plan(asked, n, shelf).effective))
        }
        assertEquals(96, seen)
    }

    /** 开发者开关打开以后，只有「自动」变，点了名的一律不变；没装 AstraF0 的人也还是原来那个。 */
    @Test fun theSwitchOnlyChangesAutomatic() {
        val open = listOf(few to "- R F F A A A A", many to "- R F R A A A A", unknown to "- R F R A A A A")
        for ((cores, answers) in open) for (n in cores) for ((shelf, answer) in shelves.zip(answers.split(" "))) {
            assertEquals("$n 个大核，有 $shelf", answer, letter(F0Choice.plan(null, n, shelf, astraFirst = true).effective))
        }
        for (asked in F0Core.entries) for (n in 0..8) for (shelf in shelves) {
            assertEquals(F0Choice.plan(asked, n, shelf), F0Choice.plan(asked, n, shelf, astraFirst = true))
        }
    }

    /** T-236：音色自己点的压过设置里点的；跟着设置的和从前一样。 */
    @Test fun aVoiceCanAskForItsOwn() {
        for (global in listOf(null, RMVPE, FCPE, ASTRA)) {
            val prefs = com.rvc.app.rack.MemoryPrefs()
            global?.let { prefs.edit().putString(F0Choice.KEY, it.key).apply() }
            for (shelf in shelves) {
                assertEquals("跟着设置", F0Choice.plan(prefs, shelf), F0Choice.plan(prefs, shelf, PitchBy.INHERIT))
                assertEquals("自动：不管设置里点了谁", F0Choice.plan(null, F0Choice.bigCores, shelf), F0Choice.plan(prefs, shelf, PitchBy.AUTO))
                for (by in listOf(PitchBy.RMVPE, PitchBy.FCPE, PitchBy.ASTRAF0)) {
                    val plan = F0Choice.plan(prefs, shelf, by)
                    assertEquals(by.core, plan.requested)
                    assertEquals("手机里有就用它，没有就往下找", if (by.core in shelf) by.core else F0Choice.plan(by.core, 0, shelf).effective, plan.effective)
                }
            }
        }
        assertEquals(listOf("inherit", "auto", "rmvpe", "fcpe", "astraf0"), PitchBy.entries.map { it.key })
        for (by in PitchBy.entries) assertEquals(by, PitchBy.named(by.key))
        assertNull(PitchBy.named("crepe"))
    }

    /** T-236：变声中换算法，只听「点的」换没换。 */
    @Test fun theEngineFollowsTheVoiceNotTheNoise() {
        val all = setOf(RMVPE, FCPE, ASTRA)
        fun route(shelf: Set<F0Core>) = { by: PitchBy -> F0Choice.plan(by.core, 6, shelf) }
        val steer = PitchSteer(PitchBy.INHERIT, F0Choice.plan(null, 6, all))
        assertEquals("别的参数动来动去不算", listOf(false, false), listOf(steer.asks(PitchBy.INHERIT), steer.asks(null)))
        assertTrue(steer.asks(PitchBy.FCPE))
        val ladder = PitchLadder(F0Choice.order(null, 6))
        assertEquals(FCPE, steer.next(route(all), ladder, RMVPE))
        assertEquals("报告和换引擎时照新的计划说", FCPE, steer.plan?.requested)
        assertEquals("同一个点两次只换一次", false, steer.asks(PitchBy.FCPE))
        assertNull("已经在用了", steer.next(route(all), ladder, FCPE))

        // 跟不上时自动从 RMVPE 换到了 FCPE：只要没有新点的，就不去换回来。
        val eased = PitchSteer(PitchBy.RMVPE, F0Choice.plan(RMVPE, 6, all))
        assertEquals(false, eased.asks(PitchBy.RMVPE))

        // 连着换了两个音色，后台才轮到：照最后那个的来。
        steer.asks(PitchBy.ASTRAF0)
        steer.asks(PitchBy.RMVPE)
        assertEquals(RMVPE, steer.next(route(all), ladder, FCPE))
        steer.asks(PitchBy.ASTRAF0)
        assertEquals("这次已经打不开的跳过", RMVPE, steer.next(route(all), PitchLadder(listOf(RMVPE)).apply { broke(ASTRA); broke(FCPE) }, FCPE))
        assertNull("一个都没有就接着用现在的", steer.next(route(emptySet()), ladder, FCPE))
    }

    /** 换了音色以后再坏一个：照新音色点的次序往下找，不照开始变声时的；不用换模型的那一次也算。 */
    @Test fun afterASwitchTheFallbackFollowsTheNewVoice() {
        val all = setOf(RMVPE, FCPE, ASTRA)
        val route = { by: PitchBy -> F0Choice.plan(by.core, 6, all) }
        val ladder = PitchLadder(F0Choice.chain(RMVPE, F0Choice.plan(RMVPE, 6, all)))
        fun next(): F0Core = ladder.open(find = { File(it.name) }, none = { IllegalStateException(it) }) { core, _ -> core }.value
        val steer = PitchSteer(PitchBy.RMVPE, F0Choice.plan(RMVPE, 6, all))
        steer.asks(PitchBy.ASTRAF0)
        assertEquals(ASTRA, steer.next(route, ladder, RMVPE))
        ladder.broke(ASTRA)
        assertEquals("点名 AstraF0 的，坏了先换 FCPE，不是开始时的 RMVPE", FCPE, next())
        steer.asks(PitchBy.FCPE)
        assertNull("正用着 FCPE，不用换模型", steer.next(route, ladder, FCPE))
        assertEquals(listOf(FCPE, RMVPE, ASTRA), ladder.order)
        ladder.broke(FCPE)
        assertEquals("坏过的一直不碰", RMVPE, next())
    }

    private fun letter(core: F0Core?) = core?.name?.take(1) ?: "-"

    @Test fun nothingOnThePhoneAsksForTheFirstChoice() {
        fun needed(asked: F0Core?, cores: Int, astra: Boolean = false) = F0Choice.plan(asked, cores, emptySet(), astra).needed
        assertEquals("两个大核：只要 15 MB 的那个", FCPE, needed(null, 2))
        assertEquals(RMVPE, needed(null, 6))
        assertEquals("核数没读出来时不猜", RMVPE, needed(null, 0))
        assertEquals("开关打开了才要新的", ASTRA, needed(null, 6, astra = true))
        for (core in F0Core.entries) assertEquals(core, needed(core, 6))
        assertEquals("有一个能用的就不再叫人下载", RMVPE, F0Choice.plan(ASTRA, 6, setOf(RMVPE)).needed)
    }

    @Test fun theReasonIsSaidOnlyWhenSomethingElseIsUsed() {
        val missing = F0Choice.plan(ASTRA, 6, setOf(FCPE))
        assertEquals("本次使用 FCPE · AstraF0 未安装", missing.reason)
        assertEquals("点名要的没用上要说一声", missing.reason, missing.notice)
        assertEquals("", F0Choice.plan(ASTRA, 6, setOf(ASTRA)).reason)
        assertNull(F0Choice.plan(ASTRA, 6, setOf(ASTRA)).notice)
        val auto = F0Choice.plan(null, 6, setOf(FCPE))
        assertEquals("本次使用 FCPE · RMVPE 未安装", auto.reason)
        assertNull("没点过名的不打扰", auto.notice)
        assertEquals("本次使用 FCPE · AstraF0 打不开", F0Choice.plan(ASTRA, 6, setOf(ASTRA, FCPE), failed = setOf(ASTRA)).reason)
        assertEquals("RMVPE 未安装", F0Choice.plan(null, 6, emptySet()).reason)
    }

    @Test fun oldPreferencesAreReadAsBefore() {
        assertEquals(RMVPE, F0Core.named("rmvpe"))
        assertEquals(FCPE, F0Core.named("FCPE"))
        assertEquals(ASTRA, F0Core.named("astraf0"))
        for (odd in listOf(null, "", "crepe", F0Choice.AUTO)) assertNull("认不出来的旧值当没选过", F0Core.named(odd))
        assertEquals("编号进了配置和试跑记录，不能动", listOf("RMVPE", "FCPE", "ASTRA"), (0..2).map { F0Core.of(it).name })
    }

    // ===== 中途坏掉 =====

    private val shelf = mapOf(RMVPE to File("rmvpe.onnx"), FCPE to File("fcpe.onnx"), ASTRA to File("astraf0.onnx"))

    private class Gone(cause: Throwable?) : IllegalStateException(cause?.message ?: "没有文件", cause)

    @Test fun aModelThatWillNotOpenIsSkippedForTheRestOfTheSession() {
        val ladder = PitchLadder(listOf(ASTRA, FCPE, RMVPE))
        val tried = ArrayList<F0Core>()
        fun open(bad: Set<F0Core>, have: Set<F0Core> = shelf.keys) = ladder.open(
            find = { core -> shelf[core].takeIf { core in have } }, none = { Gone(it) },
        ) { core, file ->
            tried += core
            assertSame(shelf[core], file)
            if (core in bad) throw IllegalStateException("${core.label} 坏了")
            core
        }
        val first = open(bad = setOf(ASTRA))
        assertEquals(FCPE to ASTRA, first.value to first.skipped)
        assertEquals(listOf(ASTRA, FCPE), tried)
        // 用着用着 FCPE 也算不出来了：不回头试 AstraF0。
        ladder.broke(FCPE)
        tried.clear()
        assertEquals(RMVPE, open(bad = emptySet()).value)
        assertEquals(listOf(RMVPE), tried)
        ladder.broke(RMVPE, IllegalStateException("RMVPE 算不出来"))
        tried.clear()
        assertEquals("装着、只是坏了：不能说成没有文件", "RMVPE 算不出来", assertThrows(Gone::class.java) { open(bad = emptySet()) }.message)
        assertTrue("都坏了就停下来，不死循环", tried.isEmpty())
        assertEquals("重新开始变声：从头再试", ASTRA, PitchLadder(ladder.order).open(find = shelf::get, none = { Gone(it) }) { core, _ -> core }.value)
    }

    @Test fun theLastReasonIsKeptWhenNothingOpens() {
        val ladder = PitchLadder(listOf(FCPE, RMVPE, ASTRA))
        val broken = assertThrows(Gone::class.java) {
            ladder.open<F0Core>(find = { core -> shelf[core].takeIf { core != ASTRA } }, none = { Gone(it) }) { core, _ -> throw IllegalStateException("${core.label} 坏了") }
        }
        assertEquals("RMVPE 坏了", broken.message)
        assertEquals("没有文件的不算坏", setOf(FCPE, RMVPE), ladder.broken)
        assertEquals("一个文件都没有", "没有文件", assertThrows(Gone::class.java) {
            PitchLadder(listOf(RMVPE)).open<F0Core>(find = { null }, none = { Gone(it) }) { core, _ -> core }
        }.message)
    }

    /** 跟不上时：只考虑手机里有、更小、没坏的；真换不换要看在这部手机上量出来的，不看编号。 */
    @Test fun reliefNeedsASmallerFileAndAMeasuredGain() {
        val sizes = mapOf(RMVPE to 98_579_742L, FCPE to 14_787_314L, ASTRA to 4_388_234L)
        val ladder = PitchLadder(listOf(RMVPE, FCPE, ASTRA))
        assertEquals(listOf(FCPE, ASTRA), ladder.lighter(RMVPE, sizes::get))
        assertEquals(listOf(ASTRA), ladder.lighter(FCPE, sizes::get))
        assertEquals(emptyList<F0Core>(), ladder.lighter(ASTRA, sizes::get))
        assertEquals("没装的不算", listOf(ASTRA), ladder.lighter(RMVPE) { sizes[it].takeIf { _ -> it != FCPE } })
        assertEquals("「自动」的名单里没有 AstraF0，吃紧时也不碰", listOf(FCPE), PitchLadder(F0Choice.order(null, 6)).lighter(RMVPE, sizes::get))
        ladder.broke(FCPE)
        assertEquals(listOf(ASTRA), ladder.lighter(RMVPE, sizes::get))
        assertTrue(PitchLadder.worthIt(costUs = 8_000f, nowUs = 10_000f))
        for ((cost, now) in listOf(8_001f to 10_000f, 20_000f to 10_000f, Float.MAX_VALUE to 10_000f, 1f to 0f)) {
            assertEquals("$cost / $now", false, PitchLadder.worthIt(cost, now))
        }
    }

    /** 换省电档要重开一台引擎：接着用现在这个，坏了的不带过去。 */
    @Test fun aNewEngineCarriesOnWithTheOneInUse() {
        val plan = F0Choice.plan(ASTRA, 6, setOf(ASTRA, FCPE, RMVPE))
        assertEquals(listOf(FCPE, RMVPE), plan.carriedOn(FCPE, setOf(ASTRA)).order)
        assertEquals(listOf(RMVPE, ASTRA, FCPE), plan.carriedOn(RMVPE, emptySet()).order)
        val next = NativeEngineConfig(File("role")).withPitch(plan.carriedOn(FCPE, setOf(ASTRA)))
        assertEquals(FCPE.id, next.f0Kind)
        assertEquals(listOf(FCPE, RMVPE), F0Choice.chain(F0Core.of(next.f0Kind), next.f0Plan))
        assertEquals("全坏了也不给空名单", listOf(FCPE), plan.carriedOn(FCPE, F0Core.entries.toSet()).order)
        assertEquals("旧调用只给编号", listOf(FCPE, RMVPE, ASTRA), F0Choice.chain(FCPE, null))
        assertThrows(IllegalArgumentException::class.java) { NativeEngineConfig(File("role"), f0Kind = 3) }
    }

    /** 声音通了以后说的那句，说的是真正在用的；计划算完以后又往下换过也不会说错。 */
    @Test fun theNoticeNamesTheModelReallyInUse() {
        val all = setOf(ASTRA, FCPE, RMVPE)
        val asked = F0Choice.plan(ASTRA, 6, all)
        assertNull("用上了就不吭声", asked.noticeFor(ASTRA))
        assertNull("引擎还没起来", asked.noticeFor(null))
        assertEquals("装着却没用上", "本次使用 FCPE · AstraF0 用不了", asked.noticeFor(FCPE))
        val missing = F0Choice.plan(ASTRA, 6, setOf(FCPE, RMVPE))
        assertEquals("本次使用 FCPE · AstraF0 未安装", missing.noticeFor(FCPE))
        assertEquals("FCPE 启动时也不行，换到了 RMVPE", "本次使用 RMVPE · AstraF0 未安装", missing.noticeFor(RMVPE))
        for (core in F0Core.entries) assertNull("自动的不打扰", F0Choice.plan(null, 6, all, astraFirst = true).noticeFor(core))
    }

    // ===== 试跑 =====

    /** 试跑出来的用时占一段多少，才算吃紧、算不完。 */
    @Test fun aTrialRunIsJudgedByItsShareOfOneBlock() {
        assertEquals(listOf(Fit.SMOOTH, Fit.SMOOTH, Fit.TIGHT, Fit.TIGHT, Fit.OVER, Fit.OVER),
            listOf(1L, 239L, 240L, 299L, 300L, 5_000L).map { DeviceTierAutoTuner.fit(it, 300) })
        assertEquals("同样的用时，一段长一点就装得下", Fit.SMOOTH, DeviceTierAutoTuner.fit(390L, 500))
    }

    @Test fun aRememberedTrialOnlyCountsForTheSameSetup() {
        val setup = "23049RAD8C/0/256/40000/35/2+2"
        val saved = DeviceTierAutoTuner.rememberFit(setup, 412L)
        assertEquals(412L, DeviceTierAutoTuner.recallFit(saved, setup))
        for (other in listOf("23049RAD8C/1/256/40000/35/2+2", "", "$setup|")) assertNull("换过东西就重新量：$other", DeviceTierAutoTuner.recallFit(saved, other))
        for (broken in listOf(null, "", "|$setup", "abc|$setup", "0|$setup", "-3|$setup")) assertNull("坏掉的记录不当真：$broken", DeviceTierAutoTuner.recallFit(broken, setup))
    }
}
