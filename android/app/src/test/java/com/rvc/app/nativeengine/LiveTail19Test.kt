package com.rvc.app.nativeengine

import com.rvc.app.LibraryTaskPolicy
import com.rvc.app.pthimport.GeneratorAsset
import com.rvc.app.pthimport.ModelCheck
import com.rvc.app.pthimport.Precision
import com.rvc.app.pthimport.Tail19Kit
import com.rvc.app.pthimport.VoiceVariants
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * T-116 PR 2：「实时末级 19 层 FP32（实验）」——附图查找、开关规则、准入、失速回落与报告头文案。
 */
class LiveTail19Test {
    private val ORT = NativeEngineConfig.BackendPreference.ORT
    private val QNN = NativeEngineConfig.BackendPreference.QNN
    private val kit = listOf(File("src/main/assets/pthkit.zip"), File("android/app/src/main/assets/pthkit.zip")).first { it.isFile }
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private fun role(filesDir: File, id: String, sr: Int, version: Int): File {
        val dir = File(filesDir, "roles/$id").apply { mkdirs() }
        val name = "${id}_stream_qdq.onnx"
        val graph = File(dir, name).apply { writeBytes(id.toByteArray()) }
        val files = JSONArray().put(JSONObject().put("name", name).put("sha256", StreamQdqRole.sha256Hex(graph)))
        File(dir, "manifest.json").writeText(
            JSONObject().put("model_id", id).put("runtime", "stream-qdq").put("sr", sr).put("rvc_version", version)
                .put("generator", name).put("files", files).toString(),
        )
        return dir
    }

    private fun publish(filesDir: File, roleDir: File): GeneratorAsset {
        val role = StreamQdqRole.open(roleDir)
        val root = VoiceVariants.root(filesDir)
        val graph = File(VoiceVariants.newStaging(root), VoiceVariants.GRAPH_NAME).apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val key = requireNotNull(Tail19Kit.keyFor(Tail19Kit.baseOf(role.version, role.sr), 35) { kit.inputStream() })
        return VoiceVariants.publish(
            root,
            GeneratorAsset(graph, StreamQdqRole.sha256Hex(graph), requireNotNull(role.generatorSha256(role.generators().single())), key, role.embHint, 48_000, false),
        )
    }

    @Test fun aRoleIsReadyOnlyWithItsOwnIntactVariantForThisTier() {
        val filesDir = Files.createTempDirectory("t116-status-").toFile()
        try {
            val std = NativeEngineConfig.Tier.STANDARD
            fun status(dir: File?, tier: NativeEngineConfig.Tier = std) = LiveTail19.status(filesDir, dir, tier) { kit.inputStream() }
            val mira = role(filesDir, "mira", 40_000, 2)
            val nova = role(filesDir, "nova", 40_000, 2)
            assertEquals(Tail19Status.NoRole, status(null))
            assertEquals(Tail19Status.Missing, status(mira))
            val asset = publish(filesDir, mira)
            assertEquals(Tail19Status.Ready, status(mira))
            assertEquals("高级档同用 L35 图", Tail19Status.Ready, status(mira, NativeEngineConfig.Tier.ADVANCED))
            assertEquals("省电档需要 L55，L35 附图不顶用", Tail19Status.Missing, status(mira, NativeEngineConfig.Tier.POWER_SAVE))
            assertEquals("别的角色不沾光", Tail19Status.Missing, status(nova))
            val opened = StreamQdqRole.open(mira)
            val wrongRate = LiveTail19.find(filesDir, opened, opened.generatorFor(std), std.len, true, outputHz = 40_000) { kit.inputStream() }
            assertNull("引擎实测输出率不符就不用", wrongRate.asset)
            asset.graph.writeBytes(byteArrayOf(9, 9, 9))
            assertEquals("附图被改过：退回没有附图", Tail19Status.Missing, status(mira))
            val five = status(role(filesDir, "five", 48_000, 1))
            assertTrue("五级模板明说不支持", five is Tail19Status.Unsupported && five.reason.contains("五级"))
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test fun theSwitchOnlyTurnsOnWhenItWouldReallyWork() {
        assertEquals("默认关：基础 QDQ", Precision.QDQ, LivePrecisionPolicy.requested(false, ORT))
        assertEquals(Precision.LIVE_TAIL19, LivePrecisionPolicy.requested(true, ORT))
        assertEquals("开了 NPU 就不叠加", Precision.QDQ, LivePrecisionPolicy.requested(true, QNN))
        assertNull(LivePrecisionPolicy.refuseEnable(npuOn = false, status = Tail19Status.Ready))
        assertNotNull(LivePrecisionPolicy.refuseEnable(npuOn = true, status = Tail19Status.Ready))
        for (s in listOf(Tail19Status.Checking, Tail19Status.NoRole, Tail19Status.Missing, Tail19Status.Unsupported("五级"))) {
            assertNotNull("$s 时打不开", LivePrecisionPolicy.refuseEnable(npuOn = false, status = s))
        }
        assertTrue(LivePrecisionPolicy.subtitle(true, npuOn = true, status = Tail19Status.Ready).contains("不生效"))
        assertTrue(LivePrecisionPolicy.subtitle(true, npuOn = false, status = Tail19Status.Missing).contains("使用标准精度"))
        assertTrue(LivePrecisionPolicy.subtitle(true, npuOn = false, status = Tail19Status.Ready).contains("下次开启变声生效"))
        assertFalse("没开就不说可用", LivePrecisionPolicy.subtitle(false, npuOn = false, status = Tail19Status.Ready).contains("生效"))
        val statuses = listOf(Tail19Status.Checking, Tail19Status.NoRole, Tail19Status.Unsupported("48k 是五级模板，不支持末级 FP32"), Tail19Status.Missing, Tail19Status.Ready)
        for (s in statuses) for (npu in listOf(true, false)) for (on in listOf(true, false)) {
            val words = listOfNotNull(LivePrecisionPolicy.subtitle(on, npu, s), LivePrecisionPolicy.refuseEnable(npu, s))
            for (line in words) assertTrue("$s 说人话：$line", com.rvc.app.PlainWords.isPlain(line) && "QDQ" !in line && "附图" !in line)
        }
    }

    @Test fun reportHeaderNamesWhatIsReallyRunning() {
        assertEquals("QDQ", LivePrecisionPolicy.describe(Precision.QDQ, Precision.QDQ, null))
        assertEquals("离线口径不变", "OFFLINE_MIX16", LivePrecisionPolicy.describe(Precision.OFFLINE_MIX16, Precision.QDQ, null))
        assertTrue(LivePrecisionPolicy.describe(Precision.LIVE_TAIL19, Precision.LIVE_TAIL19, "旧原因").let { it.startsWith("LIVE_TAIL19") && !it.contains("旧原因") })
        val back = LivePrecisionPolicy.describe(Precision.LIVE_TAIL19, Precision.QDQ, "单次推理 420 ms，超过块长 300 ms")
        assertTrue(back, back.startsWith("QDQ") && back.contains("未生效") && back.contains("420 ms"))
    }

    @Test fun admissionNeedsTheSamePhaseInterfaceAValidProbeAndRealTimeSpeed() {
        val ok = ModelCheck.DryRun(null, 16_800)
        assertNull(LiveTail19.rejectReason(ok, runMs = 300, blockMs = 300, phaseLocked = true, basePhaseLocked = true))
        assertNull("两边都没有相位输入也算一致", LiveTail19.rejectReason(ok, 120, 300, phaseLocked = false, basePhaseLocked = false))
        assertTrue(LiveTail19.rejectReason(ok, 120, 300, phaseLocked = false, basePhaseLocked = true)!!.contains("相位"))
        assertTrue(LiveTail19.rejectReason(ok, 301, 300, phaseLocked = true, basePhaseLocked = true)!!.contains("301 ms"))
        assertEquals("全零", LiveTail19.rejectReason(ModelCheck.DryRun("全零", 16_800), Long.MAX_VALUE, 300, phaseLocked = true, basePhaseLocked = true))
    }

    @Test fun theVariantCanNeverReplaceTheResidentBaseGraph() {
        val dir = File("role")
        assertEquals(Precision.LIVE_TAIL19, NativeEngineConfig(dir, precision = Precision.LIVE_TAIL19).precision)
        val key = requireNotNull(Tail19Kit.keyFor("v2_40k", 35) { kit.inputStream() })
        val asset = GeneratorAsset(File("graph.onnx"), "a".repeat(64), "b".repeat(64), key, 768, 48_000, false)
        try {
            NativeEngineConfig(dir, precision = Precision.LIVE_TAIL19, variant = asset)
            fail("末级 FP32 只能作候选")
        } catch (_: IllegalArgumentException) {
        }
    }

    // ---- 双会话：失速、出错、过期都退回基础 QDQ ----

    private inner class Bench {
        val h = 100L
        val clock = AtomicLong(1_000L)
        val closes = AtomicInteger()
        val statuses = CopyOnWriteArrayList<String>()
        @Volatile var inUse = Precision.LIVE_TAIL19
        val sup = RouteSupervisor<String>(h, 3_600_000L, onCpuInUse = { inUse = Precision.QDQ }, onStatus = { statuses += it }, nowMs = { clock.get() })
        lateinit var route: RouteGeneration<String>
        val synth = RouteSynth()

        init {
            assertTrue(sup.install(sup.newTicket(), { true }, adopt = { CandidateLease("tail19") { closes.incrementAndGet() } }, kind = CandidateKind.TAIL19) { route = it })
        }

        fun block(seq: Long, onError: (Throwable) -> Unit = {}, candidate: () -> FloatArray = { floatArrayOf(0.9f) }): Float? {
            val y = synth.produce(route, seq, { clock.get() }, { _: String -> candidate() }, onError) { floatArrayOf(0.1f) } ?: return null
            synth.delivered(route, complete = synth.claim(seq))
            return y[0]
        }

        fun awaitClosed() {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (closes.get() == 0 && System.nanoTime() < deadline) Thread.sleep(2)
            assertEquals("候选关一次、额度归还一次", 1, closes.get())
        }

        fun assertHonest() {
            assertTrue(statuses.toString(), statuses.any { it.contains("末级 FP32") } && statuses.any { it.contains("已改用标准 QDQ") })
            assertFalse("不把末级 FP32 说成 NPU", statuses.any { it.contains("NPU") || it.contains("CPU") })
        }
    }

    @Test fun aStallingCandidateFallsBackToTheBaseGraphAndSaysSo() {
        val b = Bench()
        try {
            assertEquals("候选跟得上：用候选", 0.9f, b.block(1))
            repeat(3) { b.route.slots.write(it + 1L, b.route.epoch, b.h + 1f, 0f, 0f, 1, 0L, voiced = true, hardError = false) }
            b.sup.tick()
            assertEquals("一次巡检就收回许可", DeliveryPermit.CPU_ONLY, b.route.permit)
            assertEquals("还没有基础图块出声：标签不提前改", Precision.LIVE_TAIL19, b.inUse)
            assertEquals(0.1f, b.block(2))
            b.sup.tick()
            assertEquals(Precision.QDQ, b.inUse)
            b.awaitClosed()
            b.assertHonest()
            assertEquals("本次会话不自动升回", 0.1f, b.block(3))
        } finally {
            b.sup.stop()
        }
    }

    @Test fun aFailingCandidateIsReplacedInTheSameBlockAndNeverRetried() {
        val b = Bench()
        try {
            val errors = AtomicInteger()
            assertEquals("当块就用基础图补算", 0.1f, b.block(1, { errors.incrementAndGet() }) { error("推理失败") })
            assertEquals(1, errors.get())
            b.sup.tick()
            assertEquals(Precision.QDQ, b.inUse)
            b.awaitClosed()
            assertEquals(0.1f, b.block(2, { errors.incrementAndGet() }) { error("不该再跑") })
            assertEquals(1, errors.get())
        } finally {
            b.sup.stop()
        }
    }

    @Test fun anOverdueResultIsDroppedAndNamedCorrectly() {
        val b = Bench()
        try {
            try {
                b.block(1) {
                    b.clock.addAndGet(2 * b.h + 1)
                    b.sup.tick() // 看门狗：同一次推理超过 2 个块长
                    floatArrayOf(0.9f)
                }
                fail("过期结果不得采用")
            } catch (e: NativeEngineException) {
                assertTrue(e.message!!, e.message!!.startsWith("末级 FP32 结果用了"))
            }
            assertEquals(RouteController.Reason.RUN_TIMEOUT, b.route.lastReason)
            assertEquals(0.1f, b.block(2))
        } finally {
            b.sup.stop()
        }
    }

    // ---- 接线 ----

    @Test fun engineAndPreviewWireTheCandidateWithoutTouchingTheBase() {
        val engine = src("nativeengine/NativeRvcEngine.kt")
        val open = engine.substringAfter("private fun openTail19(").substringBefore("private fun prepareTail19(")
        assertTrue("同一条所有权流程、同一份额度", open.contains("CandidateFlow.run(") && open.contains("budget = generatorBudget,"))
        assertTrue("同一道安装边界", open.contains("routes.install(ticket, accept, adopt = {") && open.contains("kind = CandidateKind.TAIL19"))
        assertEquals("标签只在候选装好时改成末级 FP32", 1, engine.split("precisionInUse = com.rvc.app.pthimport.Precision.LIVE_TAIL19").size - 1)
        val start = engine.substringAfter("private fun startEngine() {")
        assertTrue("基础图先归位，候选在开始出声前准入",
            start.indexOf("activeGenerator = initialGenerator") in 0 until start.indexOf("if (tail19Requested) openTail19(initialGenerator") &&
                start.indexOf("if (tail19Requested) openTail19(initialGenerator") < start.indexOf("running = true"))
        val later = engine.substringAfter("private fun probeCandidateLater(").substringBefore("\n    }\n")
        assertTrue("热切后在后台给新角色准入", later.contains("openTail19(session, ticket, accept = { running && activeGenerator === session })"))
        assertTrue("报告头写实际精度", engine.contains("LivePrecisionPolicy.describe(config.precision, precisionInUse, tail19Note)"))
        val preview = src("AppAudioPreview.kt")
        assertTrue("默认关", preview.contains("core.prefs.getBoolean(com.rvc.app.nativeengine.LivePrecisionPolicy.KEY, false), backend,"))
        assertFalse("离线工坊不受影响", src("OfflineAudioConverter.kt").contains("LIVE_TAIL19"))
    }

    @Test fun theEntryIsPerRoleDeveloperOnlyAndNeverADeadButton() {
        val menu = src("GlassModelLibrary.kt").substringAfter("internal fun RoleCardMenuDialog(")
        val entry = menu.substringAfter("when (tail19) {").substringBefore("else -> Unit")
        assertTrue("能生成才给按钮", entry.substringBefore("Tail19Status.Ready ->").contains("onBuildTail19()"))
        assertFalse("五级模板只给说明，不给按钮", entry.substringAfter("Tail19Status.Unsupported ->").contains("WhaleButton("))
        val screen = src("GlassRealModelScreen.kt")
        assertTrue(screen.contains("if (developerUnlocked && !role.modelId.startsWith(\"disk:\")) vm.tail19StatusOf(role.modelId) else null"))
        assertTrue(screen.contains("if (uri != null && id != null) vm.buildTail19(id, uri)"))
        val settings = src("GlassSettingsScreen.kt")
        assertTrue("开关只在开发者选项里", settings.substringAfter("// ===== 7. 开发者选项").contains("LiveTail19Switch(vm)"))
        assertEquals(1, settings.split("LiveTail19Switch(vm)").size - 1)
        val vm = src("RvcViewModel.kt")
        val build = vm.substringAfter("fun buildTail19(").substringBefore("\n    }\n")
        assertTrue("与导入 / 下载互斥、可取消", build.contains("if (_downloading.value)") && build.contains("isCancelled = { job?.isActive == false }"))
        assertFalse("不改角色包", build.contains("registerImportedRole"))
        assertTrue("打不开时给原因", vm.substringAfter("fun setLiveTail19(").substringBefore("\n    }\n").contains("LivePrecisionPolicy.refuseEnable("))
    }

    @Test fun theTaskBarNamesTheVariantJobInsteadOfAnImport() {
        fun task(building: Boolean) = LibraryTaskPolicy.current(
            builtin = null, builtinName = null, builtinCancellable = false, builtinCancelling = false,
            communityImporting = false, communityStage = "", communityPercent = 0,
            localImporting = true, localStage = null, localPercent = 40, localCancellable = true, localBuildingVariant = building,
        )
        assertEquals("正在生成末级 FP32 附图", task(true)?.title)
        assertEquals("正在导入本地模型", task(false)?.title)
        assertTrue(task(true)?.cancellable == true)
    }
}
