package com.rvc.app

/**
 * 【v0.4.12a / P1-E】按需注入仲裁器测试。
 *
 * 驱动的是生产类 InjectArbiter（VirtualMicEngine/ViewModel 实际调用的那份），
 * 不是同构模型。所有输入都取自真机 `dumpsys audio` 的**原始行样本**
 * （见 SAMPLE_* 常量），因此解析格式与真机一致 —— 而不是我编一个格式自己测自己。
 *
 * 覆盖用户诉求的三条底线：
 *   1. 目标在录 → 才接管
 *   2. 目标停了 → 过冷却期就还回去
 *   3. 自己 / 输入法 → 永不接管（接管自己 = 自锁静音）
 */
object P1_E_ArbiterTest {

    private var pass = 0
    private var fail = 0
    private val failures = mutableListOf<String>()

    private fun check(name: String, cond: Boolean, detail: String = "") {
        if (cond) {
            pass++; println("  PASS  $name")
        } else {
            fail++; failures += "$name${if (detail.isEmpty()) "" else " — $detail"}"
            println("  FAIL  $name${if (detail.isEmpty()) "" else " — $detail"}")
        }
    }

    // ---- 真机原始行（2026-11-10 08:22~08:24，逐字复制，未改写）----
    private const val SAMPLE_SELF_START =
        "11-10 08:22:26:871 rec start riid:2713239 uid:10344 session:2713457 src:VOICE_RECOGNITION not silenced pack:com.rvc.app"
    private const val SAMPLE_SELF_SILENCED =
        "11-10 08:22:54:519 rec update riid:2713239 uid:10344 session:2713457 src:VOICE_RECOGNITION silenced pack:com.rvc.app"
    private const val SAMPLE_WECHAT =
        "11-10 08:23:17:086 rec update riid:2713367 uid:10318 session:2713601 src:MIC not silenced pack:com.tencent.mm"
    private const val SAMPLE_WECHAT_STOP =
        "11-10 08:23:19:285 rec stop riid:2713367 uid:10318 session:2713601 src:MIC not silenced pack:com.tencent.mm"
    private const val SAMPLE_IME =
        "11-10 08:24:27:264 rec update riid:2713391 uid:10327 session:2713625 src:MIC not silenced pack:com.sohu.inputmethod.sogou"
    private const val SAMPLE_HOTWORD =
        "11-10 08:31:18:637 rec update riid:2713447 uid:10186 session:2705809 src:HOTWORD not silenced pack:com.miui.voicetrigger"

    private const val SELF_UID = 10344

    @JvmStatic
    fun main(args: Array<String>) {
        println("=== P1-E 按需注入仲裁测试（驱动生产代码 InjectArbiter）===")

        // ---------- 1. 解析真机原始行 ----------
        run {
            val e = InjectArbiter.parse(SAMPLE_WECHAT)
            check("1a 解析微信录音行", e != null && e.rec.uid == 10318, "${e?.rec}")
            check("1b 解析出包名", e?.rec?.pkg == "com.tencent.mm", "${e?.rec?.pkg}")
            check("1c 解析出音频源", e?.rec?.src == "MIC", "${e?.rec?.src}")
            check("1d KIND=UPDATE", e?.kind == InjectArbiter.Event.Kind.UPDATE)
            check("1e 未静音判定", e?.rec?.silenced == false)

            // 边界：真机格式是 "not silenced" / "silenced" 两种，
            // 而 "not silenced" 的第二个 token 也叫 silenced —— 纯 == 判断会误报。
            val notSil = InjectArbiter.parse(
                "11-10 08:23:17:086 rec update riid:1 uid:10318 session:1 src:MIC not silenced pack:com.tencent.mm"
            )
            check("1e2 'not silenced' 不算被静音", notSil?.rec?.silenced == false, "${notSil?.rec}")
            val yesSil = InjectArbiter.parse(
                "11-10 08:23:17:086 rec update riid:1 uid:10318 session:1 src:MIC silenced pack:com.tencent.mm"
            )
            check("1e3 'silenced' 单独出现仍算被静音", yesSil?.rec?.silenced == true, "${yesSil?.rec}")

            val s = InjectArbiter.parse(SAMPLE_SELF_SILENCED)
            check("1f 被静音的记录能识别", s?.rec?.silenced == true, "${s?.rec}")

            check("1g 无关行返回 null", InjectArbiter.parse("Allowed capture policies:") == null)
            check("1h 无 src 的行返回 null",
                InjectArbiter.parse("11-10 08:00:00:000 rec start riid:1 uid:5") == null)
        }

        // ---------- 2. 音频源 → preset 映射 ----------
        run {
            check("2a MIC→1", InjectArbiter.presetOf("MIC") == 1)
            check("2b VOICE_RECOGNITION→6", InjectArbiter.presetOf("VOICE_RECOGNITION") == 6)
            check("2c VOICE_COMMUNICATION→7", InjectArbiter.presetOf("VOICE_COMMUNICATION") == 7)
            check("2d UNPROCESSED→9", InjectArbiter.presetOf("UNPROCESSED") == 9)
            check("2e CAMCORDER→5", InjectArbiter.presetOf("CAMCORDER") == 5)
            check("2f VOICE_PERFORMANCE→10", InjectArbiter.presetOf("VOICE_PERFORMANCE") == 10)
            check("2g 未知源→0（不当目标）", InjectArbiter.presetOf("HOTWORD") == 0)
        }

        // ---------- 3. replay：谁还在录 ----------
        run {
            val live = InjectArbiter.replay(listOf(SAMPLE_WECHAT, SAMPLE_WECHAT_STOP))
            check("3a start 后 stop → 不在录音列表", live.isEmpty(), "$live")

            val live2 = InjectArbiter.replay(listOf(SAMPLE_WECHAT))
            check("3b 只有 start → 在录音列表", live2.containsKey(10318))

            // 搜狗输入法实测 5 秒一轮 start/stop，重放后必须归类正确
            val live3 = InjectArbiter.replay(
                listOf(
                    "11-10 08:24:27:264 rec update riid:1 uid:10327 session:1 src:MIC not silenced pack:com.sohu.inputmethod.sogou",
                    "11-10 08:24:31:209 rec stop riid:1 uid:10327 session:1 src:MIC not silenced pack:com.sohu.inputmethod.sogou",
                )
            )
            check("3c 输入法 start→stop 后清空", live3.isEmpty(), "$live3")
        }

        // ---------- 4. 目标过滤：自己 / 输入法 / 系统 ----------
        run {
            val all = InjectArbiter.replay(
                listOf(SAMPLE_SELF_START, SAMPLE_WECHAT, SAMPLE_IME, SAMPLE_HOTWORD)
            )
            val t = InjectArbiter.targets(all, SELF_UID)
            check("4a 自己永不作目标（否则自锁静音）", t.none { it.uid == SELF_UID }, "$t")
            check("4b 输入法被过滤", t.none { it.pkg.contains("inputmethod") }, "$t")
            check("4c 微信是目标", t.any { it.pkg == "com.tencent.mm" }, "$t")
            check("4d HOTWORD 源不当目标（presetOf=0）",
                InjectArbiter.decide(
                    active = all, selfUid = SELF_UID, enabled = true, open = false,
                    openPresets = emptySet(), nowMs = 1000, lastActiveMs = 0,
                ).let { it is InjectArbiter.Action.Open }, "应只因微信而 Open")
        }

        // ---------- 5. 决策：目标出现 → Open ----------
        run {
            val active = InjectArbiter.replay(listOf(SAMPLE_WECHAT))
            val a = InjectArbiter.decide(
                active, SELF_UID, enabled = true, open = false,
                openPresets = emptySet(), nowMs = 1000, lastActiveMs = 0,
            )
            check("5a 目标出现且未开 → Open", a is InjectArbiter.Action.Open, "$a")
            check("5b 只为目标用到的 preset 建档（MIC→{1}）",
                (a as? InjectArbiter.Action.Open)?.presets == setOf(1), "${(a as? InjectArbiter.Action.Open)?.presets}")
        }

        // ---------- 6. 决策：没有目标 → Keep（不该无脑关） ----------
        run {
            val a = InjectArbiter.decide(
                emptyMap(), SELF_UID, enabled = true, open = false,
                openPresets = emptySet(), nowMs = 1000, lastActiveMs = 0,
            )
            check("6a 没目标且未开 → Keep", a is InjectArbiter.Action.Keep, "$a")
        }

        // ---------- 7. 决策：目标停了 → 冷却后才 Close ----------
        run {
            val active = emptyMap<Int, InjectArbiter.Rec>()
            val cooling = InjectArbiter.decide(
                active, SELF_UID, enabled = true, open = true,
                openPresets = setOf(1), nowMs = 10_000, lastActiveMs = 9_000,
                graceMs = 3_000,
            )
            check("7a 目标刚停（冷却期内）→ Keep 不急着关", cooling is InjectArbiter.Action.Keep, "$cooling")

            val expired = InjectArbiter.decide(
                active, SELF_UID, enabled = true, open = true,
                openPresets = setOf(1), nowMs = 13_000, lastActiveMs = 9_000,
                graceMs = 3_000,
            )
            check("7b 冷却期过 → Close（把麦克风还回去）", expired is InjectArbiter.Action.Close, "$expired")
        }

        // ---------- 8. 目标换音频源 → 重建 ----------
        run {
            val active = InjectArbiter.replay(
                listOf(
                    "11-10 09:00:00:000 rec start riid:9 uid:10318 session:9 src:VOICE_COMMUNICATION not silenced pack:com.tencent.mm"
                )
            )
            val a = InjectArbiter.decide(
                active, SELF_UID, enabled = true, open = true,
                openPresets = setOf(1), nowMs = 1000, lastActiveMs = 0,
            )
            check("8a 音频源变了（1→7）→ 必须重建", a is InjectArbiter.Action.Open, "$a")
            check("8b 重建用的是新 preset", (a as? InjectArbiter.Action.Open)?.presets == setOf(7))

            val same = InjectArbiter.decide(
                active, SELF_UID, enabled = true, open = true,
                openPresets = setOf(7), nowMs = 1000, lastActiveMs = 0,
            )
            check("8c preset 没变 → Keep（不重复注册策略）", same is InjectArbiter.Action.Keep, "$same")
        }

        // ---------- 9. 关闭按需模式 → 必须 Close ----------
        run {
            val active = InjectArbiter.replay(listOf(SAMPLE_WECHAT))
            val a = InjectArbiter.decide(
                active, SELF_UID, enabled = false, open = true,
                openPresets = setOf(1), nowMs = 1000, lastActiveMs = 0,
            )
            check("9a 按需关闭且开着 → Close", a is InjectArbiter.Action.Close, "$a")

            val b = InjectArbiter.decide(
                active, SELF_UID, enabled = false, open = false,
                openPresets = emptySet(), nowMs = 1000, lastActiveMs = 0,
            )
            check("9b 按需关闭且没开 → Keep（不重复关）", b is InjectArbiter.Action.Keep, "$b")
        }

        // ---------- 10. 只有自己在录 → 绝不接管 ----------
        run {
            // 这是最关键的一条：如果把自己当目标，就会把自己的采集也接管，
            // 结果是「自己在录音却读到静音」—— 正是用户报的"喂喂喂它听不见"。
            val active = InjectArbiter.replay(listOf(SAMPLE_SELF_START))
            val a = InjectArbiter.decide(
                active, SELF_UID, enabled = true, open = false,
                openPresets = emptySet(), nowMs = 1000, lastActiveMs = 0,
            )
            check("10a 只有自己在录 → Keep（不自锁）", a is InjectArbiter.Action.Keep, "$a")
        }

        // ---------- 11. 未知音频源 → 兜底全覆盖 ----------
        run {
            val active = mapOf(
                20001 to InjectArbiter.Rec(20001, "com.example.unknown", "SOMETHING_NEW", false)
            )
            val a = InjectArbiter.decide(
                active, SELF_UID, enabled = true, open = false,
                openPresets = emptySet(), nowMs = 1000, lastActiveMs = 0,
            )
            check("11a 未知源仍要接管（宁可多盖不漏）", a is InjectArbiter.Action.Open, "$a")
            check("11b 未知源用全集兜底",
                (a as? InjectArbiter.Action.Open)?.presets == InjectArbiter.ALL_PRESETS)
        }

        // ---------- 12. 多目标并存 ----------
        run {
            val active = InjectArbiter.replay(
                listOf(
                    "11-10 09:00:00:000 rec start riid:9 uid:10318 session:9 src:MIC not silenced pack:com.tencent.mm",
                    "11-10 09:00:01:000 rec start riid:10 uid:20002 session:10 src:VOICE_RECOGNITION not silenced pack:com.example.game",
                )
            )
            val a = InjectArbiter.decide(
                active, SELF_UID, enabled = true, open = false,
                openPresets = emptySet(), nowMs = 1000, lastActiveMs = 0,
            )
            check("12a 两个目标 → 一条策略覆盖两个 preset",
                (a as? InjectArbiter.Action.Open)?.presets == setOf(1, 6),
                "${(a as? InjectArbiter.Action.Open)?.presets}")
        }

        // ---------- 13. 不变量：重启循环不会泄漏状态 ----------
        run {
            var open = false
            var presets = emptySet<Int>()
            var lastActive = 0L
            var now = 0L
            repeat(300) { i ->
                now += 1000
                val rec = if (i % 3 == 0) {
                    InjectArbiter.replay(listOf(SAMPLE_WECHAT))
                } else emptyMap()
                if (rec.isNotEmpty()) lastActive = now
                when (val a = InjectArbiter.decide(
                    rec, SELF_UID, true, open, presets, now, lastActive, graceMs = 2000,
                )) {
                    is InjectArbiter.Action.Open -> { open = true; presets = a.presets }
                    is InjectArbiter.Action.Close -> { open = false; presets = emptySet() }
                    is InjectArbiter.Action.Keep -> Unit
                }
            }
            check("13a 300 轮开关后状态自洽（不会既开又空）",
                !open || presets.isNotEmpty(), "open=$open presets=$presets")
        }

        println()
        println("=== 结果：PASS=$pass FAIL=$fail ===")
        if (fail > 0) {
            failures.forEach { println("  ! $it") }
            println("RESULT=P1_E_FAIL")
            System.exit(1)
        }
        println("RESULT=P1_E_PASS")
    }
}
