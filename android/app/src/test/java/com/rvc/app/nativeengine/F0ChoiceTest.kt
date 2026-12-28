/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.nativeengine.DeviceTierAutoTuner.Fit
import com.rvc.app.nativeengine.NativeBaseModels.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** T-187：双大核手机默认用 FCPE；用户选过的一律照用户的；手机里只有 RMVPE 时不逼人再下一个。 */
class F0ChoiceTest {
    @Test fun onlyPhonesWithOneOrTwoBigCoresDefaultToFcpe() {
        val got = (0..8).associateWith { F0Choice.default(it) }
        assertEquals(setOf(1, 2), got.filterValues { it == F0Choice.FCPE }.keys)
        assertEquals("核数没读出来时不猜", F0Choice.RMVPE, got[0])
    }

    @Test fun whatTheUserPickedAlwaysWins() {
        for (cores in 0..8) {
            assertEquals(F0Choice.RMVPE, F0Choice.preferred("rmvpe", cores))
            assertEquals(F0Choice.FCPE, F0Choice.preferred("FCPE", cores))
            for (ready in listOf(true, false)) {
                assertEquals("点名要 RMVPE，手机里有 FCPE 也不偷换", 0, F0Choice.engineKind("rmvpe", cores, rmvpeReady = ready, fcpeReady = true))
                assertEquals("点名要 FCPE，缺不缺文件由引擎去说", 1, F0Choice.engineKind("fcpe", cores, rmvpeReady = true, fcpeReady = ready))
            }
        }
        for (odd in listOf(null, "", "crepe")) assertNull("认不出来的旧值当没选过", F0Choice.chosen(odd))
    }

    /** 没选过的双大核手机：四种文件情况各走一遍。 */
    @Test fun aTwoCorePhoneUsesWhatItAlreadyHas() {
        fun on(rmvpe: Boolean, fcpe: Boolean) =
            F0Choice.needed(F0Choice.FCPE, rmvpe, fcpe) to F0Choice.engineKind(null, 2, rmvpe, fcpe)
        assertEquals("新装：只要 15 MB 的那个", Kind.FCPE to 1, on(rmvpe = false, fcpe = false))
        assertEquals("老用户手里只有 RMVPE：照用，不再叫人下载", Kind.RMVPE to 0, on(rmvpe = true, fcpe = false))
        assertEquals(Kind.FCPE to 1, on(rmvpe = false, fcpe = true))
        assertEquals("两个都有：用省力的", Kind.FCPE to 1, on(rmvpe = true, fcpe = true))
    }

    @Test fun otherPhonesStayOnRmvpe() {
        for (fcpe in listOf(true, false)) for (rmvpe in listOf(true, false)) {
            assertEquals(Kind.RMVPE, F0Choice.needed(F0Choice.RMVPE, rmvpe, fcpe))
            assertEquals(0, F0Choice.engineKind(null, 4, rmvpe, fcpe))
        }
    }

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
