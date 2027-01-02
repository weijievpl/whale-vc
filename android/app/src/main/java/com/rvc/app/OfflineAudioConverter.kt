package com.rvc.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import com.rvc.app.nativeengine.NativeEngineConfig
import com.rvc.app.nativeengine.NativeModelStore
import com.rvc.app.nativeengine.NativeRvcEngine
import com.rvc.app.nativeengine.WarmShelf
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 离线音频 / 视频音轨整段变声（原生 ORT 引擎，免 Root）。
 *
 * 流程：MediaExtractor + MediaCodec 流式解码 → 下混单声道 → 三次插值重采样到 48k → 独立降噪 → 独立尾音收口 → 独立前级机架 →
 * 攒成档位 hop 送进**独立的** [NativeRvcEngine] 实例（与实时会话同一套模型、音高 / 检索 / 保护 / 包络参数、
 * 声学开关与拼接方式；生成器输出率按 P0 规则判定）→ 引擎合成线程上过独立后级机架 → 按 [OfflineRenderPlan]
 * 去掉固定延迟、与原文件逐点对齐 → 边算边写 48k 单声道 16 位 WAV。
 *
 * 边界：
 *  - 全程流式、边收边写：开头丢固定延迟后来一块写一块，内存只占几个块，不随文件时长增长；
 *    时长上限 [OfflineRenderPlan.MAX_SECONDS]，超出截断并标注；
 *  - 不碰实时会话的任何共享资源：引擎、降噪、机架句柄都是本次转换自有的，合成后端固定 ORT（不占 NPU 上下文）；
 *    与实时变声共用原子会话租约（[PreviewSession.acquireExclusiveLease]），两者互斥；
 *  - 先写 `.part` 临时文件，末块返回后重查取消再原子改名发布；取消 / 失败时删除临时文件、旧结果保留；
 *  - 后级机架句柄与租约在引擎工作线程全部退出后由回调释放一次，杜绝泄漏与双重释放。
 */
object OfflineAudioConverter {
    private const val TAG = "WhaleOffline"
    private const val OUT_DIR = "converted"
    private const val PRE_RACK_MAX_FRAMES = 4096
    private const val DEQUEUE_TIMEOUT_US = 10_000L

    data class Progress(
        val stage: String,
        val fraction: Float,
        val detail: String = "",
    )

    data class Result(
        val outputFile: File,
        val sourceUri: Uri,
        val sourceName: String,
        val roleName: String,
        val inputDurationSec: Double,
        val outputDurationSec: Double,
        val elapsedMs: Long,
        val truncated: Boolean,
        /** 推理失败、已补静音的块数（正常为 0）。 */
        val failedBlocks: Int = 0,
        /** T-107 F3：实际生效的生成器精度（默认基础 QDQ）。 */
        val precisionUsed: com.rvc.app.pthimport.Precision = com.rvc.app.pthimport.Precision.QDQ,
        /** T-107 F3：高精度附图失败、已退回基础 QDQ 重跑时的原因（未回退为 null）。 */
        val fallbackReason: String? = null,
        /** T-236：用的是上一次留下的模型，没有重新加载。 */
        val reused: Boolean = false,
        /** T-238：这一次要用哪一档降噪。 */
        val denoiseAsked: DenoiseLevel = DenoiseLevel.OFF,
        /** T-238：实际用的是哪一档；没有模型、跑不起来时会比要的低。 */
        val denoiseUsed: DenoiseLevel = DenoiseLevel.OFF,
    ) {
        val rtf: Double
            get() = if (inputDurationSec > 0.05) (elapsedMs / 1000.0) / inputDurationSec else 0.0
    }

    /** 声音这一路正被别的事占着，没有开始。 */
    class Busy(message: String) : IllegalStateException(message)

    /** 用户取消（不是错误：界面回到待选文件状态，不弹红色报错）。 */
    class Cancelled : RuntimeException("已取消转换，未生成文件")

    fun outputDir(context: Context): File = File(context.cacheDir, OUT_DIR)

    /**
     * T-107 F3：当前角色在该档位下已验收的离线混合 FP16 附图；APK 未带配方、角色没有附图、或任何一项
     * 对不上都返回 null（工坊不显示高精度开关）。在 IO 线程调用。
     */
    fun offlineVariantFor(context: Context, roleDir: File, tier: NativeEngineConfig.Tier): com.rvc.app.pthimport.GeneratorAsset? {
        val recipes = context.assets.open("pthkit.zip").use { com.rvc.app.nativeengine.GeneratorSelection.availableRecipes(it) }
            .filter { it.precision == com.rvc.app.pthimport.Precision.OFFLINE_MIX16 }
        if (recipes.isEmpty()) return null
        val role = com.rvc.app.nativeengine.StreamQdqRole.open(roleDir)
        val base = role.generatorFor(tier)
        val sha = role.generatorSha256(base) ?: return null
        val rate = role.recordedOutputRate(base) ?: return null
        val frames = role.generatorFrames(base)
        val root = com.rvc.app.pthimport.VoiceVariants.root(context.filesDir)
        return recipes.filter { it.frames == frames }.firstNotNullOfOrNull { key ->
            com.rvc.app.pthimport.VoiceVariants.resolve(root, sha, key, role.embHint, rate, hasPh0 = false)
        }
    }

    fun convert(
        context: Context,
        core: RvcCore,
        sourceUri: Uri,
        roleDir: File,
        roleName: String,
        voice: com.rvc.app.nativeengine.LiveVoiceParams,
        /** 点下转换那一刻的机架。中途换了音色、动了滑杆，这个文件从头到尾还是它。 */
        rack: EchidnaRack.Params,
        cancelFlag: AtomicBoolean,
        onProgress: (Progress) -> Unit,
        /** T-107 F3：已验收的离线混合 FP16 附图；null = 只用基础 QDQ（默认）。 */
        variant: com.rvc.app.pthimport.GeneratorAsset? = null,
        /** T-235：结果放哪个目录；做成以后，那里别的 WAV 会清掉。 */
        outDir: File = outputDir(context),
        /** T-235：音域快照。默认取界面上选着的那个音色的；用别的音色时由调用方算好。 */
        roleRange: com.rvc.app.audio.RoleRange? = com.rvc.app.audio.PitchRangeSession.forRole(roleDir),
        /** T-235：占着租约时，别处的提示里怎么称呼它。 */
        holder: String = PreviewSession.OFFLINE_HOLDER,
        /** T-236：连着转几次时，模型从这上面拿、做完放回去；不给就每次现开现关。 */
        warm: WarmShelf? = null,
        /** T-238：变声之前先用哪一档降噪；null = 和实时变声现在选的一样。 */
        denoise: DenoiseLevel? = null,
    ): Result {
        val startedAt = SystemClock.elapsedRealtime()
        // 复审 #6：与实时变声共用原子会话租约（覆盖启动 → 运行 → 引擎工作线程退出）；实时在册时拿不到，
        // 持有期间实时启动一律被拒绝。租约只在最后一轮引擎工作线程真实退出后归还（T-110：等得再久也不提前放，见 [LeaseRelease]）。
        val lease = PreviewSession.acquireExclusiveLease(holder)
            ?: throw Busy(
                if (AppAudioPreview.isRunning() || PreviewSession.exclusiveHolder() == null) {
                    "请先停止变声，再转换文件"
                } else {
                    PreviewSession.exclusiveNote() ?: "${PreviewSession.exclusiveHolder()}还没结束，请稍后再转换"
                },
            )
        val leaseRelease = LeaseRelease(lease)
        var lastExit: java.util.concurrent.CountDownLatch? = null
        try {
            // T-235：等租约的工夫里已经叫停了的，不再去加载引擎。
            if (cancelFlag.get()) throw Cancelled()
            val level = denoise ?: core.denoiseLevel()
            val aiModel = if (level == DenoiseLevel.AI) runCatching { NativeModelStore().resolveGtcrn(context.filesDir) }.getOrNull() else null
            // T-107 F3：附图一轮失败（首块前 / 途中 / 补静音）→ 等上一轮工作线程真实退出 → 同参数 QDQ 从第 0 点重跑，最多一次。
            val outcome = OfflinePrecisionPolicy.runWithFallback(
                initial = if (variant != null) com.rvc.app.pthimport.Precision.OFFLINE_MIX16 else com.rvc.app.pthimport.Precision.QDQ,
                replayable = sourceUri.scheme == "content" || sourceUri.scheme == "file",
                cancelled = { it is Cancelled },
                awaitPreviousExit = { lastExit?.await(OfflineRenderPlan.BLOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS) ?: true },
                onFallback = { reason ->
                    PlainWords.keepOriginal(reason)
                    onProgress(Progress("高精度没用上，改用标准精度重新转换…", 0.02f, roleName))
                },
            ) { precision ->
                val exited = java.util.concurrent.CountDownLatch(1)
                lastExit = exited
                runAttempt(
                    context, core, sourceUri, roleDir, roleName, voice, rack, cancelFlag, onProgress,
                    startedAt, precision, variant.takeIf { precision != com.rvc.app.pthimport.Precision.QDQ }, exited, outDir, roleRange, warm, level, aiModel,
                )
            }
            return outcome.value.copy(precisionUsed = outcome.precision, fallbackReason = outcome.fallbackReason)
        } finally {
            // 租约只在最后一轮引擎工作线程退出后归还（未建引擎的一轮已立即计数）。
            val exit = lastExit
            if (exit == null) leaseRelease.release() else leaseRelease.releaseWhenExited(exit)
        }
    }

    /** 一轮完整转换：自有引擎、自有机架、临时文件；无论成败都停引擎、删半成品，工作线程退出时计数 [exited]。 */
    private fun runAttempt(
        context: Context,
        core: RvcCore,
        sourceUri: Uri,
        roleDir: File,
        roleName: String,
        voice: com.rvc.app.nativeengine.LiveVoiceParams,
        rack: EchidnaRack.Params,
        cancelFlag: AtomicBoolean,
        onProgress: (Progress) -> Unit,
        startedAt: Long,
        precision: com.rvc.app.pthimport.Precision,
        variant: com.rvc.app.pthimport.GeneratorAsset?,
        exited: java.util.concurrent.CountDownLatch,
        outDir: File,
        roleRange: com.rvc.app.audio.RoleRange?,
        warm: WarmShelf?,
        denoise: DenoiseLevel,
        aiModel: File?,
    ): Result {
        val mixed = precision != com.rvc.app.pthimport.Precision.QDQ
        var engine: NativeRvcEngine? = null
        var denoiser: StreamDenoiser? = null
        var preRack: EchidnaRack.Detached? = null
        var postRack: EchidnaRack.Detached? = null
        var postRackHandedOff = false
        var writer: WavPcm16Writer? = null
        var partFile: File? = null
        try {
            val dir = outDir.apply { mkdirs() }
            if (dir.usableSpace < OfflineRenderPlan.MIN_FREE_BYTES) {
                throw OfflinePrecisionPolicy.AttemptFailed(OfflinePrecisionPolicy.FailureKind.NO_SPACE, "手机存储空间不够，至少需要 64 MB")
            }
            val prefs = core.prefs
            val tier = NativeEngineConfig.Tier.fromPref(prefs.getString("tier", "standard"))
            val splice = when (prefs.getString("splice_mode", "AUTO")) {
                "SOLA" -> NativeEngineConfig.SpliceMode.SOLA
                "FIXED_FADE" -> NativeEngineConfig.SpliceMode.FIXED_FADE
                else -> NativeEngineConfig.SpliceMode.AUTO
            }
            val config = NativeEngineConfig(
                roleDir = roleDir,
                tier = tier,
                modelStore = NativeModelStore(),
                backend = NativeEngineConfig.BackendPreference.ORT,
                splice = splice,
                // T-107 F3：离线用途；混合 FP16 附图只在这里传入，绝不写进全局偏好（实时永远读不到）。
                purpose = com.rvc.app.nativeengine.GeneratorPurpose.OFFLINE,
                precision = precision,
                variant = variant,
                // T-116 P2-A1：音域映射在开始时冻结，转换途中界面换角色不影响这次转换。
                roleRange = roleRange,
            ).with(voice).withPitch(com.rvc.app.nativeengine.F0Choice.route(prefs, context.filesDir))
            val sourceName = displayName(context, sourceUri)
            val stamp = System.currentTimeMillis()
            val outFile = File(dir, "whale_$stamp.wav")
            // 复审 #6：先写临时文件，末块返回、重查取消后才原子改名发布（单一提交点）。
            val tmp = File(dir, "whale_$stamp.wav.part")
            partFile = tmp

            // 机架：与实时会话同一份参数，同样分前后级，但用本次转换自有的原生句柄。
            preRack = EchidnaRack.createDetached(OfflineRenderPlan.OUTPUT_RATE, rack.toPreJson(), PRE_RACK_MAX_FRAMES)
            val post = EchidnaRack.createDetached(OfflineRenderPlan.OUTPUT_RATE, rack.toPostJson(), EchidnaRack.POST_MAX_FRAMES)
            postRack = post

            // 复审 #5：输出队列显式有界；名额在转换线程取走输出块后才归还，「在途 + 待写」恒 ≤ MAX_IN_FLIGHT - 1。
            val outputs = ArrayBlockingQueue<FloatArray>(NativeRvcEngine.MAX_IN_FLIGHT)
            val permits = Semaphore(NativeRvcEngine.MAX_IN_FLIGHT - 1)
            val failedBlocks = AtomicInteger(0)
            // T-218：音高模型一个都不能用了。后面只会是静音，停下来说明原因，旧的结果留着。
            val pitchLost = java.util.concurrent.atomic.AtomicReference<Throwable>()
            fun checkPitch() {
                pitchLost.get()?.let { throw it }
            }
            var submitted = 0L
            var received = 0L

            onProgress(Progress("正在加载音色…", 0.02f, roleName))
            val e = NativeRvcEngine(
                config = config,
                filesDir = context.filesDir,
                onOutput = { pcm ->
                    // 离线引擎自有的合成线程：复制后交给转换线程写盘（不在合成线程做文件 IO）。
                    // 名额保证队列不会满；转换已结束后迟到的块直接丢弃，绝不阻塞合成线程。
                    if (outputs.offer(pcm.copyOf())) pcm.size else 0
                },
                onStatus = { msg -> if (msg.contains("本块已补静音")) failedBlocks.incrementAndGet() },
                appContext = context.applicationContext,
                detachedPostRack = post,
                // 复审 #6：后级机架与会话租约的释放权交给引擎工作线程退出回调，只释放一次。
                onWorkersExited = {
                    runCatching { post?.close() }
                    exited.countDown()
                },
                onPitchLost = { pitchLost.set(it) },
                // 高精度附图只用一次，不留。
                warm = warm.takeIf { !mixed },
            )
            engine = e
            postRackHandedOff = true
            try {
                e.start()
            } catch (t: Exception) {
                if (mixed) throw OfflinePrecisionPolicy.AttemptFailed(OfflinePrecisionPolicy.FailureKind.ENGINE_START, t.message ?: "高精度图未能启动", t)
                throw t
            }
            checkAbort(cancelFlag)
            val reused = e.startedWarm

            val hop = tier.blockSamples
            val latency = OfflineRenderPlan.latencySamples(
                NativeRvcEngine.WIN48, NativeRvcEngine.T, NativeRvcEngine.XF_FR + tier.ahead, tier.block, NativeRvcEngine.UPP,
            )
            val w = WavPcm16Writer(tmp)
            writer = w
            // 复审 #5：开头丢固定延迟，之后来一块写一块；EOF 才告知原长、裁掉补零尾块。
            val aligner = OfflineRenderPlan.StreamingAligner(latency)
            var expectedInput = -1L
            var lastReport = 0L

            fun report(stage: String) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastReport < 150L) return
                lastReport = now
                val done = received * hop
                val frac = OfflineRenderPlan.progress(done, if (expectedInput > 0) expectedInput + latency else -1L)
                val sec = done / OfflineRenderPlan.OUTPUT_RATE.toDouble()
                onProgress(Progress(stage, frac, "已处理 ${"%.1f".format(sec)}s · $roleName"))
            }

            fun take(block: FloatArray) {
                received++
                permits.release()
                writeAligned(aligner, w, block)
            }

            fun drain() {
                while (true) take(outputs.poll() ?: break)
            }

            fun feed(block: FloatArray) {
                val deadline = SystemClock.elapsedRealtime() + OfflineRenderPlan.BLOCK_TIMEOUT_MS
                while (!permits.tryAcquire(100, TimeUnit.MILLISECONDS)) {
                    drain()
                    checkAbort(cancelFlag)
                    checkPitch()
                    if (SystemClock.elapsedRealtime() > deadline) throw OfflinePrecisionPolicy.AttemptFailed(OfflinePrecisionPolicy.FailureKind.TIMEOUT, "手机太忙，转换超时了，请关掉几个应用再试")
                }
                val droppedBefore = e.dropped
                e.submitHop(block, System.nanoTime())
                if (e.dropped != droppedBefore) {
                    permits.release()
                    throw IllegalStateException("没能转换完，请再试一次")
                }
                submitted++
                drain()
                checkPitch()
                report("变声中")
            }

            val assembler = OfflineRenderPlan.HopAssembler(hop) { feed(it) }
            // T-238：收麦那一头的次序，降噪 → 尾音收口 → 前级机架，和实时变声一样；三样都是这一轮自己的。
            val tail = com.rvc.app.audio.TailGate().apply { enabled = core.tailGateEnabled() }
            val front = StreamDenoiser(denoise, { LateDenoiser.open(it, aiModel) }) { buf, n ->
                tail.process(buf, n)
                preRack?.processInPlace(buf, n)
                assembler.push(buf, n)
            }
            denoiser = front
            val decoded = decodeTo48k(
                context, sourceUri, cancelFlag,
                onDuration = { us ->
                    if (us > 0) expectedInput = minOf(us * OfflineRenderPlan.OUTPUT_RATE / 1_000_000L, OfflineRenderPlan.MAX_INPUT_SAMPLES.toLong())
                },
                sink = front::push,
            )
            if (decoded.samples == 0L) throw OfflinePrecisionPolicy.AttemptFailed(OfflinePrecisionPolicy.FailureKind.DECODE, "没能从这个文件里读到声音，请换一个试试")
            front.finish()
            expectedInput = decoded.samples
            aligner.finishInput(decoded.samples)
            assembler.finish(OfflineRenderPlan.hopsFor(decoded.samples, hop, latency))

            // 等全部在途块交出。
            val deadline = SystemClock.elapsedRealtime() + OfflineRenderPlan.BLOCK_TIMEOUT_MS
            while (received < submitted) {
                checkAbort(cancelFlag)
                checkPitch()
                val block = outputs.poll(100, TimeUnit.MILLISECONDS)
                if (block != null) {
                    take(block)
                    report("变声中")
                } else if (SystemClock.elapsedRealtime() > deadline) {
                    throw OfflinePrecisionPolicy.AttemptFailed(OfflinePrecisionPolicy.FailureKind.TIMEOUT, "手机太忙，转换超时了，请关掉几个应用再试")
                }
            }
            // 最后一块也收到了：它要是因为音高没了才是静音，这里已经知道。
            checkPitch()
            onProgress(Progress("正在保存…", 0.99f, roleName))
            // 理论上逐点等长；万一少了（不应发生）补零，保证导出时长与原文件一致。
            val short = aligner.shortfall()
            if (short > 0) {
                val zeros = FloatArray(minOf(short, 48_000L).toInt())
                var left = short
                while (left > 0) {
                    val n = minOf(left, zeros.size.toLong()).toInt()
                    w.write(zeros, 0, n)
                    left -= n
                }
            }
            // T-107 F3：附图出现补静音块即判这一轮失败（删半成品、退 QDQ 重跑），绝不发布半段混精度。
            if (mixed && failedBlocks.get() > 0) {
                throw OfflinePrecisionPolicy.AttemptFailed(OfflinePrecisionPolicy.FailureKind.PADDED_SILENCE, "高精度图有 ${failedBlocks.get()} 块失败")
            }
            writer = null
            w.close()
            // 单一提交点：末块已写、文件已关，提交前再查一次取消 / 实时抢占，通过才原子发布。
            checkAbort(cancelFlag)
            publishAtomically(tmp, outFile)
            partFile = null
            val outSec = w.samplesWritten / OfflineRenderPlan.OUTPUT_RATE.toDouble()
            // 新结果就绪后才清理旧产物（取消 / 失败时旧结果仍可试听与导出）。
            dir.listFiles()?.filter { it.isFile && it != outFile && (it.name.endsWith(".wav") || it.name.endsWith(".part")) }
                ?.forEach { it.delete() }
            if (failedBlocks.get() == 0) e.leaveWarm()
            Log.i(TAG, "offline done src=$sourceName in=${decoded.samples} out=${w.samplesWritten} tier=$tier precision=$precision failed=${failedBlocks.get()} truncated=${decoded.truncated} reused=$reused denoise=$denoise/${front.used}")
            return Result(
                outputFile = outFile,
                sourceUri = sourceUri,
                sourceName = sourceName,
                roleName = roleName,
                inputDurationSec = decoded.samples / OfflineRenderPlan.OUTPUT_RATE.toDouble(),
                outputDurationSec = outSec,
                elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                truncated = decoded.truncated,
                failedBlocks = failedBlocks.get(),
                reused = reused,
                denoiseAsked = denoise,
                denoiseUsed = front.used,
            )
        } finally {
            runCatching { writer?.close() }
            partFile?.delete()
            denoiser?.close()
            runCatching { preRack?.close() }
            val e = engine
            if (e != null) {
                // 不再等在途块：直接停引擎，后级机架与租约在工作线程全部退出后由回调释放（只一次）。
                runCatching { e.stop(silent = true) }
            } else {
                // 引擎没建起来：机架从未交出，本线程自己释放；这一轮立即算作已退出。
                if (!postRackHandedOff) runCatching { postRack?.close() }
                exited.countDown()
            }
        }
    }

    /**
     * 租约归还的接线：唯一归还与「不提前放」的判定在纯 JVM 的 [OfflineLeaseRelease]，这里只给它一条等待线程和提示文案。
     * T-110 P1-6：某个推理调用迟迟不返回时只更新提示，互斥与机架句柄都保留到工作线程真实退出。
     */
    private class LeaseRelease(private val lease: PreviewSession.DiagLease) {
        private val owner = OfflineLeaseRelease(lease, onStillStopping = { waitedMs ->
            lease.note("文件转换还没完全停下，请稍等；一直这样就重启应用")
            Log.w(TAG, "离线引擎工作线程 ${waitedMs / 1000} 秒仍未退出，继续持有会话租约")
        })

        fun release() = owner.release()

        fun releaseWhenExited(exited: java.util.concurrent.CountDownLatch) {
            if (exited.count == 0L) {
                owner.release()
                return
            }
            lease.note("文件转换正在停止，请稍后再试")
            Thread({ owner.releaseWhenExited(exited) }, "whale-offline-lease").apply { isDaemon = true; start() }
        }
    }

    /** 原子发布：同目录改名（失败时退回复制 + 删除，仍保证目标文件要么完整要么不存在）。 */
    private fun publishAtomically(tmp: File, target: File) {
        runCatching {
            java.nio.file.Files.move(
                tmp.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        }.onSuccess { return }
        if (!tmp.renameTo(target)) throw IllegalStateException("没能保存结果文件，请检查存储空间")
    }

    private fun writeAligned(aligner: OfflineRenderPlan.StreamingAligner, writer: WavPcm16Writer, block: FloatArray) {
        val (from, len) = aligner.accept(block.size)
        if (len > 0) writer.write(block, from, len)
    }

    private fun checkAbort(cancelFlag: AtomicBoolean) {
        if (cancelFlag.get()) throw Cancelled()
        if (AppAudioPreview.isRunning()) throw IllegalStateException("变声已开启，文件转换停下了，两样不能同时进行")
    }

    private class Decoded(val samples: Long, val truncated: Boolean)

    /**
     * 流式解码首条音轨 → 单声道 → 48k（三次插值），逐段交给 [sink]：每段 ≤ 4096 点，与前级机架同上限；缓冲复用，sink 须在返回前用完，可以就地改。
     * 达到时长上限即停止解码并标记截断。
     */
    private fun decodeTo48k(
        context: Context,
        uri: Uri,
        cancelFlag: AtomicBoolean,
        onDuration: (Long) -> Unit,
        sink: (FloatArray, Int) -> Unit,
    ): Decoded {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("这个文件里没有声音")
            extractor.selectTrack(track)
            val inFmt = extractor.getTrackFormat(track)
            val mime = inFmt.getString(MediaFormat.KEY_MIME) ?: throw IllegalArgumentException("认不出这个音频的格式，请换一个试试")
            if (inFmt.containsKey(MediaFormat.KEY_DURATION)) onDuration(inFmt.getLong(MediaFormat.KEY_DURATION))
            var rate = if (inFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
            var channels = if (inFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1
            var floatPcm = false
            val dec = runCatching { MediaCodec.createDecoderByType(mime) }
                .getOrElse { throw IllegalArgumentException("这台手机打不开这种音频（$mime），请换一个试试") }
            codec = dec
            dec.configure(inFmt, null, null, 0)
            dec.start()

            val resampler = RvcResampler.Core()
            val info = MediaCodec.BufferInfo()
            var pcm16 = ShortArray(0)
            var pcmF = FloatArray(0)
            var mono = FloatArray(0)
            var out48 = FloatArray(0)
            val chunk = FloatArray(PRE_RACK_MAX_FRAMES)
            var total = 0L
            var truncated = false
            var inEos = false
            var outEos = false
            while (!outEos && !truncated) {
                checkAbort(cancelFlag)
                if (!inEos) {
                    val i = dec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (i >= 0) {
                        val buf = dec.getInputBuffer(i) ?: throw IllegalStateException("解码器输入缓冲不可用")
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            dec.queueInputBuffer(i, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inEos = true
                        } else {
                            dec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = dec.outputFormat
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    floatPcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    continue
                }
                if (o < 0) continue
                val buf = dec.getOutputBuffer(o)
                if (buf != null && info.size > 0) {
                    if (rate !in 8_000..192_000 || channels !in 1..8) throw IllegalArgumentException("没能打开这种音频（$rate Hz，$channels 声道），请换一个试试")
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val ordered = buf.order(ByteOrder.nativeOrder())
                    val frames: Int
                    if (floatPcm) {
                        val fb = ordered.asFloatBuffer()
                        val n = fb.remaining()
                        if (pcmF.size < n) pcmF = FloatArray(n)
                        fb.get(pcmF, 0, n)
                        if (mono.size < n / channels) mono = FloatArray(n / channels)
                        frames = OfflineRenderPlan.downmixFloat(pcmF, n, channels, mono)
                    } else {
                        val sb = ordered.asShortBuffer()
                        val n = sb.remaining()
                        if (pcm16.size < n) pcm16 = ShortArray(n)
                        sb.get(pcm16, 0, n)
                        if (mono.size < n / channels) mono = FloatArray(n / channels)
                        frames = OfflineRenderPlan.downmixPcm16(pcm16, n, channels, mono)
                    }
                    val need = resampler.maxOutputFor(frames, rate)
                    if (out48.size < need) out48 = FloatArray(need)
                    var m = resampler.processInto(mono, frames, rate, out48, cubic = true)
                    val room = OfflineRenderPlan.MAX_INPUT_SAMPLES - total
                    if (m > room) {
                        m = room.toInt()
                        truncated = true
                    }
                    var off = 0
                    while (off < m) {
                        val n = minOf(PRE_RACK_MAX_FRAMES, m - off)
                        System.arraycopy(out48, off, chunk, 0, n)
                        sink(chunk, n)
                        off += n
                    }
                    total += m
                }
                dec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
            }
            return Decoded(total, truncated)
        } finally {
            codec?.let { c ->
                runCatching { c.stop() }
                runCatching { c.release() }
            }
            runCatching { extractor.release() }
        }
    }

    private fun displayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: (uri.lastPathSegment ?: "音频文件")
}
