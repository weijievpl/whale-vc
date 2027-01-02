package com.rvc.app.nativeengine

import com.rvc.app.audio.PitchRangeMapper
import com.rvc.app.audio.Prosody
import com.rvc.app.audio.PitchRangeSession
import com.rvc.app.audio.RoleRange
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-116 P2-A1：参数、C2 音域、D1 驱动与角色修订同属一份生效快照。
 * 卡住新角色的加载，期间改声纹、拖滑块、改选别的角色，每一块读到的取值都必须属于同一个角色。
 */
class RoleVoiceBoardTest {
    private fun params(pitch: Float) = LiveVoiceParams.clamped(pitch, 0.3f, 1f, 0.33f)
    private fun range(role: String, center: Float, rev: Long, profile: String? = "p1") =
        RoleRange(role, PitchRangeMapper.Config(100f, 130f, 180f, center), center, profile, rev)
    private fun board() = RoleVoiceBoard { c, k -> AdaptiveFrameDriver.forRole(NativeRvcEngine.T, c, k, AdaptiveFrameDriver.Counters()) }

    /** 引擎里的生成器会话：一个指针带着自己的快照格。 */
    private class Generator(val role: String, val voice: RoleVoiceCell)

    @Test fun theOldRoleNeverSeesTheNewRolesVoiceWhileItLoads() {
        val board = board()
        val a = board.start("A", params(10f), range("A", 210f, 1), null)
        val before = a.value
        val b = board.request("B", params(-3f), range("B", 120f, 2))
        assertSame("新角色还在加载：旧角色的快照一个字段都没动", before, a.value)
        board.updateRange(range("B", 140f, 3))
        board.updateParams("B", params(-5f))
        assertSame("加载期间改新角色的声纹 / 滑块，旧角色仍不受影响", before, a.value)
        board.activate(b)
        assertEquals(-5f, b.value.params.pitchShift, 0f)
        assertEquals("落地时用加载期间更新过的音域", 140f, b.value.range?.roleCenterHz ?: 0f, 0f)
        assertEquals(140f, b.value.driver?.roleCenterHz ?: 0f, 0f)
        assertEquals("报告看的是当前生效角色", 140f, board.activeRange?.roleCenterHz ?: 0f, 0f)
        assertSame("旧角色在途的块照旧用自己的", before, a.value)
    }

    /** T-133：共振峰和其他参数一样跟着角色走。 */
    @Test fun theFormantShiftChangesHandsWithTheRole() {
        fun voice(formant: Float) = LiveVoiceParams.clamped(0f, 0.3f, 1f, 0.33f, formant)
        val board = board()
        board.start("A", voice(1.5f), range("A", 210f, 1), null)
        val b = board.request("B", voice(-1f), range("B", 120f, 2))
        assertEquals("新角色还在加载，旧角色的声道粗细不变", 1.5f, board.activeParams?.formantShift ?: 0f, 0f)
        board.updateParams("B", voice(-0.5f))
        board.activate(b)
        assertEquals("落地时以用户最后一次拖动为准", -0.5f, board.activeParams?.formantShift ?: 0f, 0f)
    }

    /** T-217：活力按这个角色自己的移调、音域和说话人算，任何一样变了都重算；别的角色的一样也不用。 */
    @Test fun theVitalityPlanBelongsToItsRole() {
        fun voice(shift: Float, vitality: Int) = LiveVoiceParams.clamped(shift, 0.3f, 1f, 0.33f, vitality = vitality)
        fun near(role: String, center: Float, rev: Long, speaker: Float? = 103f) =
            RoleRange(role, PitchRangeMapper.Config(85f, 103f, 125f, center), center, "p$speaker", rev, speaker)
        val board = board()
        val a = board.start("A", voice(12f, 80), near("A", 206f, 1), null)
        val first = a.value.vitality
        assertEquals(1.45f, first?.gain ?: 0f, 1e-6f)
        val b = board.request("B", voice(0f, 50), near("B", 103f, 2))
        assertSame("新角色还在加载", first, a.value.vitality)
        assertEquals(1.25f to 0f, b.value.vitality?.let { it.gain to it.shift })
        board.activate(b)
        board.updateParams("B", voice(0f, 0))
        assertNull("关了", b.value.vitality)
        board.updateParams("B", voice(9f, 50))
        assertNull("移调没对准就不放大，移调一点不改", b.value.vitality)
        assertEquals(9f, b.value.params.pitchShift, 0f)
        board.updateParams("B", voice(1f, 50))
        assertEquals(1f, b.value.vitality?.shift ?: 0f, 0f)
        board.updateRange(near("B", 103f, 3, speaker = null))
        assertNull("声纹删掉了", b.value.vitality)
        board.updateRange(near("B", 103f, 4, speaker = 110f))
        assertEquals(110f, b.value.speakerHz ?: 0f, 0f)
        assertTrue("重新标定又有了", b.value.vitality != null)
        val free = RoleVoiceBoard({ false }) { _, _ -> null }.start("C", voice(9f, 50), near("C", 103f, 1), null)
        assertTrue("音域映射关着就不看角色的音域", free.value.vitality != null)
    }

    /** T-236：韵律和音高算法也跟着角色走；只抬句尾的不用声纹。 */
    @Test fun theProsodyAndThePitchModelChangeHandsToo() {
        fun voice(p: Prosody, by: PitchBy) = LiveVoiceParams.clamped(12f, 0.3f, 1f, 0.33f, prosody = p, pitchBy = by)
        fun near(role: String, rev: Long, speaker: Float?) = RoleRange(role, PitchRangeMapper.Config(85f, 103f, 125f, 206f), 206f, "p$speaker", rev, speaker)
        val board = board()
        val a = board.start("A", voice(Prosody(rangeScale = 1.5f), PitchBy.FCPE), near("A", 1, 103f), null)
        assertEquals(1.5f to true, a.value.vitality?.gain to a.value.lively)
        val b = board.request("B", voice(Prosody(tailLift = 1f), PitchBy.ASTRAF0), near("B", 2, null))
        assertEquals("还在加载，出声的还是 A 点的那个", PitchBy.FCPE, board.activeParams?.pitchBy)
        board.activate(b)
        assertEquals(PitchBy.ASTRAF0, board.activeParams?.pitchBy)
        assertNull(b.value.vitality)
        assertTrue("不知道说话人多高，句尾照样抬", b.value.lively)
        board.updateParams("B", voice(Prosody(targetHz = 220f), PitchBy.INHERIT))
        assertFalse("只写了目标、没往那边收：什么都不用过", b.value.lively)
    }

    @Test fun switchingToAThirdRoleDropsTheSecondOne() {
        val board = board()
        val a = board.start("A", params(1f), range("A", 210f, 1), null)
        val b = board.request("B", params(2f), range("B", 120f, 2))
        val bBefore = b.value
        val c = board.request("C", params(3f), range("C", 300f, 3))
        assertFalse("B 已被取代：它迟到的滑块不写给任何人", board.updateParams("B", params(9f)))
        assertFalse("B 迟到的声纹也不写", board.updateRange(range("B", 90f, 4)))
        assertSame(bBefore, b.value)
        assertTrue(board.updateParams("C", params(4f)))
        board.activate(c)
        assertEquals(4f, c.value.params.pitchShift, 0f)
        assertEquals(1f, a.value.params.pitchShift, 0f)
        assertFalse("A 已退下，迟到的更新忽略", board.updateParams("A", params(8f)))
        assertTrue("没指明角色时写给当前角色", board.updateParams(null, params(6f)))
        assertEquals(6f, c.value.params.pitchShift, 0f)
    }

    @Test fun returningToTheActiveRoleRestoresItsOwnVoice() {
        val board = board()
        val a = board.start("A", params(1f), range("A", 210f, 1), null)
        val driver = a.value.driver
        val b = board.request("B", params(2f), range("B", 120f, 2))
        assertTrue(board.returnToActive("A", params(7f), range("A", 210f, 3)))
        assertEquals(7f, a.value.params.pitchShift, 0f)
        assertSame("中心与声纹没变：不清追踪器历史", driver, a.value.driver)
        assertFalse("B 已放弃", board.updateParams("B", params(5f)))
        // 恰好先落地成 B：选回 A 不能把 A 的取值写进 B。
        board.activate(b)
        assertFalse(board.returnToActive("A", params(7f), range("A", 210f, 4)))
        assertEquals(2f, b.value.params.pitchShift, 0f)
        assertEquals(120f, b.value.range?.roleCenterHz ?: 0f, 0f)
    }

    @Test fun rangeUpdatesAreOrderedAndOnlyResetTheDriverWhenNeeded() {
        val board = board()
        val a = board.start("A", params(1f), range("A", 210f, 5), null)
        val first = a.value.driver
        assertTrue("只改标签（取消映射）", board.updateRange(RoleRange("A", null, 210f, "p1", 6)))
        assertNull(a.value.range)
        assertSame("中心与声纹没变：沿用原驱动", first, a.value.driver)
        assertFalse("更旧的修订不覆盖", board.updateRange(range("A", 90f, 4)))
        assertNull(a.value.range)
        assertTrue("重建声纹", board.updateRange(range("A", 210f, 7, profile = "p2")))
        assertNotSame("换新驱动，历史从头", first, a.value.driver)
        assertEquals("参数不受影响", 1f, a.value.params.pitchShift, 0f)
        assertFalse("别的角色的快照忽略", board.updateRange(range("Z", 100f, 8)))
    }

    @Test fun coldStartIgnoresAnotherRolesRangeAndPrefersTheReferenceOnDisk() {
        val board = board()
        val a = board.start("A", params(0f), range("B", 120f, 1), 230f)
        assertNull("界面已经选了别的角色：不拿它的音域", a.value.range)
        assertEquals(230f, a.value.driver?.roleCenterHz ?: 0f, 0f)
        val off = RoleVoiceBoard { _, _ -> null }.start("A", params(0f), range("A", 120f, 1), null)
        assertNull("D1 关闭时不建驱动", off.value.driver)
        assertEquals(120f, off.value.range?.roleCenterHz ?: 0f, 0f)
    }

    @Test fun publishedRangesAreTaggedWithTheirRole() {
        val a = File("roles/A"); val b = File("roles/B")
        val config = PitchRangeMapper.Config(100f, 130f, 180f, 210f)
        val first = PitchRangeSession.publish(a, config, 210f, "p1")
        assertSame(first, PitchRangeSession.forRole(File(a.path)))
        assertNull(PitchRangeSession.forRole(b))
        val second = PitchRangeSession.publish(b, null, null, null)
        assertNull("界面换到 B 之后，A 的引擎取不到 B 的快照", PitchRangeSession.forRole(a))
        assertTrue("修订号只增不减", (second?.rev ?: 0L) > (first?.rev ?: 0L))
        assertNull(PitchRangeSession.publish(null, null, null, null))
        assertNull(PitchRangeSession.forRole(b))
        assertTrue(PitchRangeSession.summary(true, null).contains("未生效") && PitchRangeSession.summary(true, config).contains("210Hz"))
    }

    @Test fun everyBlockReadsOneConsistentRoleUnderConcurrentSwitching() {
        val board = board()
        // 每个角色的移调、音域中心、驱动中心都由同一个编号推出，混用一眼可见。
        fun center(i: Int) = 100f + (i % 20) * 10f
        fun voiceOf(i: Int) = "R$i" to range("R$i", center(i), i.toLong())
        val active = AtomicReference(Generator("R1", board.start("R1", params(1f), voiceOf(1).second, null)))
        val stop = CountDownLatch(1)
        val started = CountDownLatch(1)
        val mismatch = AtomicReference<String?>(null)
        var blocks = 0L
        val feature = Thread {
            while (stop.count > 0) {
                val g = active.get()
                val v = g.voice.value
                val i = g.role.drop(1).toInt()
                val ok = v.params.pitchShift == (i % 20).toFloat() && v.range?.roleCenterHz == center(i) &&
                    v.driver?.roleCenterHz == center(i) && v.driver?.snapshotKey?.startsWith("R$i|") == true
                if (!ok) mismatch.compareAndSet(null, "块内角色 ${g.role} 读到 pitch=${v.params.pitchShift} C2=${v.range?.roleCenterHz} D1=${v.driver?.snapshotKey}")
                blocks++
                started.countDown()
            }
        }.apply { start() }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        for (i in 2..400) {
            val (role, r) = voiceOf(i)
            val cell = board.request(role, params(((i + 7) % 20).toFloat()), r)
            // 加载期间用户拖到最终值；被取代的上一个角色又来一条迟到的更新。
            board.updateParams(role, params((i % 20).toFloat()))
            board.updateParams("R${i - 2}", params(19f))
            active.set(Generator(role, cell))
            board.activate(cell)
            board.updateRange(range(role, center(i), i.toLong(), profile = "p$i"))
        }
        stop.countDown()
        feature.join(5_000)
        assertNull(mismatch.get(), mismatch.get())
        assertTrue(blocks > 0)
    }
}
