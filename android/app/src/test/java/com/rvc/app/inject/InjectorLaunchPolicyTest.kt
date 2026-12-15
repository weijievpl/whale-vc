package com.rvc.app.inject

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Root-Shizuku（uid 0）注入进程必须 su 2000 降权自启，且绝不回退 uid 0 用户服务。 */
class InjectorLaunchPolicyTest {
    private val p = InjectorLaunchPolicy

    @Test fun rootServerAlwaysSelfLaunchesEvenWithoutSelfOkOrCompat() {
        assertEquals(InjectorLaunchPolicy.Route.SELF_LAUNCH, p.initialRoute(serverUid = 0, compatSelf = false, selfOk = false))
        assertEquals(InjectorLaunchPolicy.Route.SELF_LAUNCH, p.initialRoute(serverUid = 0, compatSelf = true, selfOk = true))
    }

    @Test fun adbShellServerKeepsOriginalUserServiceRoute() {
        assertEquals(InjectorLaunchPolicy.Route.USER_SERVICE, p.initialRoute(serverUid = 2000, compatSelf = false, selfOk = false))
        assertEquals(InjectorLaunchPolicy.Route.SELF_LAUNCH, p.initialRoute(serverUid = 2000, compatSelf = true, selfOk = false))
        assertEquals(InjectorLaunchPolicy.Route.SELF_LAUNCH, p.initialRoute(serverUid = 2000, compatSelf = false, selfOk = true))
        // 拿不到 Shizuku uid（-1）时不臆测为 Root，按原路由
        assertEquals(InjectorLaunchPolicy.Route.USER_SERVICE, p.initialRoute(serverUid = -1, compatSelf = false, selfOk = false))
    }

    @Test fun onlyRootServerForbidsFallbackToUserService() {
        assertFalse(p.mayFallbackToUserService(0))
        assertTrue(p.mayFallbackToUserService(2000))
        assertTrue(p.mayFallbackToUserService(-1))
    }

    @Test fun selfLaunchTimeoutGivesRootTheLongestWindow() {
        assertEquals(30, p.selfLaunchTimeoutSec(0, compatSelf = false))
        assertEquals(30, p.selfLaunchTimeoutSec(0, compatSelf = true))
        assertEquals(25, p.selfLaunchTimeoutSec(2000, compatSelf = true))
        assertEquals(8, p.selfLaunchTimeoutSec(2000, compatSelf = false))
    }

    @Test fun rootFailureReasonCarriesShellMainTailOrMarksEmpty() {
        val withTail = p.rootSelfLaunchFailure(30, "  su: not found \n")
        assertTrue(withTail.contains("su 2000"))
        assertTrue(withTail.contains("uid=0"))
        assertTrue(withTail.endsWith("su: not found"))
        assertTrue(p.rootSelfLaunchFailure(30, "").endsWith("（空）"))
    }
}
