#!/usr/bin/env python3
"""CI 护栏：断言 JVM 单测「真跑了、没失败、没被跳过、没被偷偷删」。

背景：云端审计没有 Android SDK，跑不了 Gradle；技术大脑也不宜为每一单花额度
复跑。于是「测试全绿」长期只有主体单方面声明 —— 这个脚本把它变成**机器可核**
的事实，在 GitHub 官方 runner 上每次 PR 自动跑。

设计原则：**fail-closed（默认失败）**。任何「读不懂 / 对不上 / 少东西」的情况
一律 `exit 1`，绝不放行。

五道断言（任一不过 → 退出码 1）：

1. JUnit XML 必须能被 `xml.etree.ElementTree` **严格解析**（截断/畸形 → 失败）；
2. 根元素只能是 `<testsuite>` 或 `<testsuites>`，且每个 `<testsuite>` 的
   `tests` / `failures` / `errors` / `skipped` 必须是非负整数，
   并与它下面**实际的 `<testcase>` 子节点统计完全一致**
   （防止属性写 0 但子节点里藏着 `<failure>`）；
3. 若根是 `<testsuites>` 且带汇总属性，必须等于所有子 `<testsuite>` 之和；
4. 全局 `failures == 0`、`errors == 0`、**`skipped == 0`**
   （`skipped > 0` 等于留了 `@Ignore` / `Assume` 静默跳过绕过的口子，直接判失败）；
5. 全局用例总数 **等于** 测试源码里 `@Test` 注解的数量，且 **>= `MIN_TESTS`**
   （棘轮下限，只许上调）。

用法（仓库根目录）：
    python3 tools/ci-assert-tests.py
    python3 tools/ci-assert-tests.py --results-glob '...' --tests-dir '...' --min-tests 3

加测试后请**上调** `MIN_TESTS`；不要为了过 CI 而调低它。
"""
import argparse
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

# 棘轮下限：2026-12-06 演进 #57(164) → 热修(171) → 返工(176) → 世代(179) → 第10轮生命周期串行化(182)
# → 2026-12-07 PR #60 正式签名 + Updater 放行 app-release.apk(185) → PR #63 SPSC/offset热修(199) → PR #64 M1 Shizuku + 第19轮返工(269) → PR #67 M2 PTH/index 导入返工(315) → PR #68 M3 原生引擎(+39=354) → v1 feat9 收口(+2=356) → 第21轮 MiniZip/Faiss P1 对抗测试(+7=363) → 第22C 基础模型 UI 闭环(+4=367) → 真机体验最终收口 4 项策略回归(+4=371)。只许上调。
# 2026-12-13 PR-B/B2.6 单调绝对注入节拍/开麦裁旧/后台静音输出环裁旧留新(+4=997)；只许上调。
# 2026-12-14 PR-B2.7 hop-aware muted backlog trim regression (+1=998); only increase.
# PR-C GitHub/ModelScope source policy + model-hub UI regression guards (+32=1030); only increase.
# PR-C current ModelScope PUT API envelope and official LFS CDN allowlist (+1=1031); only increase.
# PR-C live RVC repository file/SHA metadata fixture (+1=1032); only increase.
# PR-C raised 5,000-file bound and 3,000-file fixture (+1=1033); only increase.
# PR-C.3 bottom-bar RenderNode/page keep-alive/theme-cache/polling source guards (+4=1037); only increase.
# PR-C.4 touch-slop, ModelScope sibling selection and UI source regressions (+8=1045); only increase.
# PR-C.5 catalog cover/default-preset dual-track guards (+2=1047); only increase.
# PR-C.5 role art/resources/accessibility source guard (+1=1048); only increase.
# PR-C.6 Shizuku health self-test policy + theme pill/liquid-glass/reveal guards (+7=1055); only increase.
# PR-C.7 floating island safe touch top lift + non-root touch-only enforcement (+4=1059); only increase.
# Shizuku non-root volume-key dual-engine (system long-press grant + double-tap rollback) (+9=1068); only increase.
# Accent swatch ARGB fix + Dynamic Island bottom-clipping & obsidian console guard (+1=1069); only increase.
# PR-D1 EngineMode/coordinator projection policy tests (+12=1081); only increase.
# PR-D1 command ownership/lifecycle source guards (+4=1085); only increase.
# PR-D1 FGS API fallback, bypass priority and explicit StopEngine regressions (+2=1087); only increase.
# PR-D2a zero-a11y/theme/island/ModelScope/PthConvert/live-params/soundboard guards (+76=1163); only increase.
# PR-D2b model library: filter/RoleMeta/geometry/preview policy/no-fake-button/UI guards (+51=1214); only increase.
# Island expand window recreate + Service safe-top fallback + main-thread overlay guard (+4=1218); only increase.
# Bottom bar tint follows pill position: highlightFraction policy + guard (+5=1223); only increase.
# PR-D3A Injector generation source guard + policy + 1000-event interleaving regression (+4=1227); only increase.
# PR-D3A red-team fix: late cycle exits untouched, token-guarded teardown/terminal writes, per-generation push thread, genLock (+11=1238); only increase.
# PR-D3B preview owner CAS (global rack/DPDF owner, publishIfOwner) + input route recovery policy & source guards (+18=1256); only increase.
# PR-D3C realtime isolation: RCU slot/reset/trace/resampler, ShizukuPushWriter, VAD/ambient reset & source guards (+27=1283); only increase.
# PR-D3D RNNoise v0.2 official source build: vendoring/CMake/single-layer scaling/JNI zero-alloc/symbol guards (+7=1290); only increase.
# Stage2-1 AppPrefs single entry (pinned legacy file names) + non-null assertion ratchet guards (+5=1295); only increase.
# Stage2-2 builtin cover HTTPS loader: URL/cache/decode/sniff/LRU policy + wiring guards (+9=1304); only increase.
# Stage2-3 (page 1/3) bus home visual unify: library-derived geometry, palette tokens, semantics & capability guards (+7=1311); only increase.
# Stage2-3 (page 2/3) rack visual unify: shared geometry, slider math & semantics, palette tokens, capability guards (+7=1318); only increase.
# Stage2-3 (page 3/3) settings visual unify: shared geometry, roles/48dp/readout labels, palette tokens, setting wiring guards (+6=1324); only increase.
# PR1 Douyin inject zero-mic: arbiter excludes own shell mic / system uids & never tears down user-owned injection (+8), per-generation input-dead fuse (+6), source guards (+6) (=1344); only increase.
# PR2 island anti-flicker in small window (physical display, config gate, 2px layout gate) & frost light static fog + translucent cards (+16=1360); only increase.
# Root-Shizuku (uid=0) shell-mic attribution fallback & AudioMixingRule exclusion guards (+2=1362); only increase.
# Root-Shizuku su 2000 launch route (no uid0 user-service fallback), uid0 shell-mic fail-closed, injector black box in telemetry §6 (+15=1377); only increase.
# PR B frost fog baked once into a 96px-short-side bitmap, isolated graphicsLayer, per-frame single texture sample (+5=1382); only increase.
# Wave1-Q telemetry rack label: engine-ready vs rack_enabled master vs effective modules, VM off-RT sync guards (+6=1388); only increase.
# Wave1-1a top notice capsule: tone/duration policy, island-clearing geometry, layer-only motion & shell guards (+7=1395); only increase.
# Wave1-1b engine start progress inline: lock-free start gate, hero progress/fault projection, VM routing & bus guards (+8=1403); only increase.
# Wave1-2 unified page header + honest channel pill on all four pages, startup-calm pill, bus tab dot & title guards (+5=1408); only increase.
# Wave1-3 live 20Hz scope & meters: zero-alloc level ring, draw-phase-only tick, zero-offscreen feather, lifecycle-gated sampler (+8=1416); only increase.
# Wave2-4a settings regroup by usage (appearance→floating→engine→device→diagnostics→about→developer), carded groups, no internal code names (+4=1420); only increase.
# Wave2-4b hollow experiment card removed, latency collapsed into one diagnostics row, developer options unlocked by version taps, visible-only telemetry polling (+6=1426); only increase.
# Wave2-5a voice library shared query across tabs, first-entry community auto search, filter folded into search row popup (+5=1431); only increase.
# Wave2-5b download primary action, per-card 5% progress ring, cancellable bottom task bar, cancel-aware plaza download (+6=1437); only increase.
# Wave3-R rack two segments (voice | media), vinyl angle read in graphicsLayer only, lifecycle-gated seconds text (+4=1441); only increase.
# Wave3-6a island smooth expand/collapse: new-window-first handoff, capsule-pivot reveal, deferred collapse swap, #107/#121 guards kept (+7=1448); only increase.
# Wave3-6b island capsule split around the physical punch hole, natural ellipsis, 3-bar <=20Hz draw-phase meter gated by run/screen/fade (+5=1453); only increase.
# Wave3-6c island console hierarchy: big round engine button, amber bypass switch, >=48dp collapse target, TalkBack switch/tab semantics (+3=1456); only increase.
# Wave4-7a WhaleDialog/WhaleSheet skeleton, 48/44/36 button tiers with >=48dp touch, voice-library dialogs migrated (+4=1460); only increase.
# Wave4-7b settings/community/offline dialogs migrated to WhaleDialog, secondary-left/danger-red order, ad-hoc dialog allow-list (+3=1463); only increase.
# Wave4-8a 7-level type / 4-level radius tokens, .5sp half-step only-shrink ratchet, WhaleGlyphs vectors, bus home migrated + earback GlassSwitch (+4=1467); only increase.
# Wave4-8b voice library on type/radius tokens + WhaleGlyphs, 角色模型/全音域 tags, GlassModelScreenLegacy chain deleted (+4=1471); only increase.
# Wave4-8c rack/audio panel/settings on type/radius tokens + vector chevrons, GlassBottomTabs/AuroraBackground/fade* dead code deleted (+3=1474); only increase.
# Floating bottom bar pass-through: pages run to screen bottom, BottomScrim removed, unified end padding / float clearance, opaque capsule + shadow (+4=1478); only increase.
# De-AI V1 vmic channel as scrollable WhaleSheet, plain-language status head + single main switch, short mode segments, inapplicable rows not rendered (+4=1482); only increase.
# De-AI V2 vmic channel details folded behind a disclosure row, plain-language values, ops rows only after developer unlock (+4=1486); only increase.
# De-AI V3 vmic self-test as a native one-row check with plain-language result, failing step only on failure (+3=1489); only increase.
# De-AI I1 island capsule asymmetric columns, softWrap=false name, gap-center anchored to punch hole, anchor key v6 (+4=1493); only increase.
# De-AI G1 WhaleGroup/WhaleRow grouped list, hierarchy tokens + neutral tonal fill, UserFacingLabels map, single-container nesting guard (+4=1497); only increase.
# De-AI G2 settings on single group surfaces, wells removed, filler subtitles dropped, volume-key debug codes / none translated (+4=1501); only increase.
# De-AI G3 rack + audio panel on single surfaces, wells and pink icon badges removed, engine names and tech captions in plain language (+3=1504); only increase.
# De-AI G4 bus home single primary focus, params as one text line, LIVE / 48 kHz pills removed, throughput and execution path developer-only (+4=1508); only increase.
# De-AI G5 every clickable declares role / action label, clickable cards end with an arrow, entrance cascade only in the cold-start window (+4=1512); only increase.
# Perf P1 frame telemetry: deadline-based jank, unknownDelay/input/animation/gpu stages, slow-frame page/action context (+5=1517); only increase.
# Perf P2 status poll: 1s visible / 5s background, UI-only flows gated, snapshot JSON built and written on IO (+3=1520); only increase.
# Perf P3 inference zero-alloc on the feature thread: pooled capture windows, double-buffered decimator, cached HuBERT wrapper, f0 scratch (+4=1524); only increase.
# Perf P4 cold start: startup SharedPreferences warmed from Application.onCreate, ViewModel creation cost recorded, build config untouched (+3=1527); only increase.
# Perf P5 inference worker nice -19 -> -4, ORT session creation at -4 so intra-op workers stop inheriting -16, developer A/B switch + report header (+4=1531); only increase.
# Perf P6 HuBERT || F0 parallel on same-cluster idle cores with safe join (exception / interrupt paths), f0 thread in shutdown, developer A/B switch (+6=1537); only increase.
# Perf P7 optional synthesis off the prime cluster ([6,7] -> [4,5] on sm8750, default off) + report header prints P5/P6/P7 with effective nice and pinning (+4=1541); only increase.
# Device acceptance: island back to symmetric columns (outline center == punch hole, anchor v7) + frame-callback dedup by vsync (+6=1547); only increase.
# Perf P8 event-driven inject arbiter (recording callback wake-up + 10s fallback + on-time cooling read + developer A/B switch), injection chain untouched (+9=1556); only increase.
# Acoustic A1 playback knee limiter replaces always-on tanh (bit-exact below -3 dBFS, peaks <= -1 dBFS, stats + developer A/B) (+5=1561); only increase.
# Acoustic A2 F0Refiner (octave fold with majority vote, gap fill, blip removal, spike smoothing, symmetric median, cross-block carry) + configurable FCPE threshold (+8=1569); only increase.
# Acoustic A3 AUTO splice by real phase lock, SOLA2 search +-8.5ms (60 Hz), correlation-adaptive crossfade removes the ~3 dB dip, one-time AUTO migration (+6=1575); only increase.
# Acoustic A4 rmsMix input envelope aligned to the emitted window frames (step error <= 1 frame on every tier, legacy was 7 frames late) (+3=1578); only increase.
# Acoustic A5 per-frame index rate (low-energy x0.3, zero-rate frames skip search) + per-frame protect weights, calibrator protect direction / rounding / child-voice fold fixes (+6=1584); only increase.
# Acoustic B1 rack split: pre stage HPF + gate on capture, post stage EQ / compressor / reverb on the synthesis thread after RVC (silence blocks too), mailbox config (+5=1589); only increase.
# Acoustic B2 split-band de-esser in whale_dsp_rack.hpp (post stage, before the compressor) + JSON / prefs / rack UI wiring, no CMake change (+3=1592); only increase.
# Acoustic B3 scene presets v2 (M2F / F2M / clean / anchor / elder / child) with explicit-tap voice hints, one-shot applyRackPreset, reverb + de-esser in matching (+5=1597); only increase.
# Acoustic B4 rack three-step guide (record 3 s -> pick scene -> one-tap apply, calibrated pitch clamped into the scene range) (+4=1601); only increase.
# Acoustic C1 personal voice profile (5 s quick + 25 s four-style fine calibration, stats-only one-line storage, delete) + guide fallback to the saved profile (+6=1607); only increase.
# Acoustic C2 model voice card (role high-fidelity vs full-range natural defaults), auto pitch from the voice profile on first use, log-domain range soft mapping (+6=1613); only increase.
# Acoustic C3 output-side cepstral formant shift (1024/256 sqrt-Hann STFT, global hop grid, lookahead-completed frames, energy-normalized, default off) (+6=1619); only increase.
# Acoustic D1 per-frame AdaptiveVocalTracker driver (RMVPE/FCPE peak confidence, soft knee / index scale / protect vectors, default off) + full-range protect 0.25 (+6=1625); only increase.
# Acoustic D2 prosody guard: slow sentence-final glides never smoothed, whisper runs full protection + zero index, irregular vocal fry < 70 Hz unvoiced (+4=1629); only increase.
# Acoustic D3 plosive / consonant transient guard (energy jump + HF ratio, 30 ms protection) + full A-D switch line and per-minute correction counts in telemetry (+4=1633); only increase.
# Voiceprint calibration: separate 'my voiceprint' from 'model reference audio' + read-along teleprompter with per-segment countdown (+4=1637); only increase.
# Voice library: builtin install link (catalogId <-> role id), legacy same-name backfill, refresh entry, equal-height cards, island-safe top area (+5=1642); only increase.
# Voice quality P0: pre-stage high-pass capped at 60 Hz, target-range capsules apply pitch + estimated reference, sub-harmonic onsets not dropped as fry (+3=1645); only increase.
# Voice quality P0 follow-up: SOLA span regression lock, FCPE default 0.006, cross-gender sweet spot, de-esser 6.5 kHz (+3=1648); only increase.
# HyperOS-style calibration recorder sheet (Canvas waveform, tnum clock, slim rack card, 2x2 targets) (+4=1652); only increase.
# Builtin voice preview before download (previewAudioUrl, public-HTTPS 1 MiB cache, MediaPlayer exclusive with realtime) (+5=1657); only increase.
# Rack scene-preset card (one-tap rack + voiceprint pitch, single guide bar) and builtin covers in My Models / mini bar / bus hero (+4=1661); only increase.
# Zero-fake-feature: hide the offline audio-file conversion entry + workshop dialog until native offline conversion is ported (+4=1665); only increase.
# Audit B01/E02: hot-swap publishes the new role's live params at the swap point (user edits win), calibration pitch recomputed for the current role (+9=1674); only increase.
# Audit B02/B03: shell-mic empty pulls fall back at 25 instead of fatal stop at 20; RNNoise buffering never delivers raw + denoised twice (+4=1678); only increase.
# Audit C01/C02/C10/C11: photo background import no longer always fails, preset gate release reaches the DSP, module count and deesser-threshold badge are truthful (+4=1682); only increase.
# Audit C04/C06/C07/F05: real tier step in the latency panel, community import explains a missing .pth, retired Python debug actions removed, dead storage permission dropped (+4=1686); only increase.
# Audit D01: legacy tools/release.sh retired (its --dry-run overwrote root update.json); releases only via release.yml (+1=1687); only increase.
# Audit F01: overlay permission is optional (island only); denying it no longer blocks the main page (+2=1689); only increase.
# Audit E01: de-esser applies its cut through a first-order split so no frequency is ever lifted (+3=1692); only increase.
# Audit E05 + S1-S3: output resampler 4-point cubic (linear kept as dev A/B, shared timeline), public-HTTPS/443 URL policy (CGNAT, multicast, numeric hosts), update APK verified as temp file before atomic rename (+14=1706); only increase.
# P0 output sample rate: pthkit tails are 48k; generator output rate split from training sr (no 58.3 ms truncation, no -3.16/-7.02 st slowdown), legacy roles inferred from graph L + output dim, tier fallback checked, one-time recalibration notice (+9=1715); only increase.
# PR 2 native offline conversion: own ORT engine + detached rack handles, streamed decode/48k resample, sample-exact latency alignment, streaming PCM16 WAV, entry re-opened (+12=1727); only increase.
# PR 3 custom cover (photo picker, center square <=512px WebP <=300KB, restore default keeps pack art) + queued batch .pth/.zip import (x/y progress, per-item failure, cancel at safe points) (+11=1738); only increase.
# PR 4 custom catalog sources: official-only default, public-HTTPS .json with per-hop redirect checks, official-first merge (no impersonation, no name-linking), disclaimer, same card/download flow (+9=1747); only increase.
# B05 local AudioTrack short-write resume (return-driven offset, <=3 attempts with gate, drop/err counters, sticky suspend to silent clock, single inject) (+9=1756); only increase.
# B06 shell-mic Binder pull moved off rvc-capture (one reader thread per session, 3x960 SPSC ring with generation tags, first-packet handoff, 25 real remote empties, reply timeout revoke, no-wait stop) (+8=1764); only increase.
# B07 buffer ownership: hop passed without copy, SOLA output/tail/prior reused (pointwise-identical vs allocating), silence + cross-thread envelope ring, capture/playback no per-block arrays (+8=1772); only increase.
# Astra audit fixes #1-#4: shell-mic handoff only after the slot is written, per-generation reader state + whole-generation empty fallback, start/stop/local reopen on a control thread with cross-session thread budget, lock-free single-writer playback/capture telemetry, Oboe fault cleanup off rvc-playback (+17=1789); only increase.
# Astra audit fixes #5-#9 + issue #195: streaming offline WAV (latency skip + EOF trim, bounded queue), offline/realtime shared atomic lease, temp-file atomic commit after cancel recheck, writer closes on flush failure, post-rack released by worker-exit callback, cover decode memory budget, atomic catalog view with request generations, same-name role registration outcomes, plain-language import errors + real base-model settings entry (+17=1806); only increase.
# T-101 power-save tier without its generator: preflight before engine start, unified explicit start-failure exit (global notice + persistent hero state until next start / tier change) (+4=1810); only increase.
# T-106 start-failure polish: wave legend short label without gluing to output, hero shows the reason once, one-line bus banner, README 11/11 preview sync (+5=1815); only increase.
# T-107 R1 rack gate release: one decoder for cold start / hot apply / offline (missing->120 ms, NaN->120, native 5-2000 clamp), presets 200/220/300 survive restart, upgrade goldens for voiceprint v1 / custom sources / legacy role without output_sr (+7=1822); only increase.
# T-107 F1 variant contract: content-keyed import cache (BuildKey: pth/index digests + role + sorted recipes), single-pass staging digest, final-role binding after renamed registration, private voice_variants store (atomic publish, strict meta, recover, reference prune) (+9=1831); only increase.
# T-107 F2 offline precision kit: strict recipe parser (H/F rows, one destination per R, all 12 shipped plans pass), round-to-nearest-even binary16 writer, streaming initializer writer byte-equal to initMsg, H/F mixed build without calibration, digest-checked recipe kit, voiced/exact-length variant dry-run checks (+8=1839); only increase.
# T-107 F3 offline precision use: purpose/precision admission (mix16 = OFFLINE+ORT only), descriptor-checked generator selection with base fallback, strict precision_recipes.json (current APK ships none -> no toggle), mixed attempt failures rerun once with QDQ only after workers exit (+6=1845); only increase.
# T-107 A1 role atomic apply: D1 center policy (reference -> C2 -> 180 Hz), driver prebuilt per target role and published with the generator, per-block driver from the leased session, same-role reference/profile change swaps driver only when the snapshot changes, long-silence tracker reset (+5=1850); only increase.
# T-107 A2 envelope gain decided in one place: zero-alloc applyWith bit-identical to legacy mix, per-frame one-way bounded D1 rate (A4 aligned only), dB-domain smoothed gain experiment (default off, 30/180 ms, 0.5 dB per 10 ms, -6..+3 dB, block-size invariant), in-flight rate slots (+7=1857); only increase.
# T-107 A3 formant voicing blend: per-frame voiced targets (raw+refined F0, energy, whisper, plosive, calibrated RMVPE/FCPE confidence hysteresis), dry+w*(wet-dry) with 25 ms rise / lookahead 20 ms fall / early plosive zero, SOLA-shift aligned mask, bit-exact dry blocks, block-size invariance (+6=1863); only increase.
# T-107 C1 route controller and generator budget: 3-of-5 slow / lag growth / wait+underrun / hard error triggers, 2H request and 4H stuck watchdog, epoch-bound confirmations, stop wins, each seq delivered at most once, budget peak <= 2 without underflow, session accounting + route summary in telemetry (+7=1870); only increase.
# T-107 F4 tail-19 FP32 recipe derived on device from shipped QDQ skeletons: 8 four-stage templates give 17 in / 19 out, 19 W + 18 B to F, R/W/B/A/F 353/133/133/241/87, 36 Q + 73 DQ removed with zero dangling inputs; 4 five-stage templates rejected; reproducible bytes; budget/route fallback scenario (+5=1875); only increase.
# T-108 N1 QNN cache and load: full-identity key K (any field change misses, missing identity skips reuse), ep.context_* via SessionOptions, fresh options per attempt with path-direct load, single-flight per K, atomic EPContext publish + digest-verified lookup, tiered failure cooldown (24 h / 5 min..1 h / session-only / not recorded), LRU quota with active keys kept, legacy cleanup, phase-lock reuse bound to source digest (+8=1883); only increase.
# T-108 N2 placement evidence: ORT profile parsing (Node *_kernel_time within model_run, dedup by provider+node_index) into CPU_ONLY / MIXED / QNN_ONLY_OBSERVED / UNKNOWN, NPU label only with evidence, CPU_ONLY records zero-partition cooldown, placement persisted per key (UNKNOWN never), route summary in telemetry (+4=1887); only increase.
# T-108 N2b dual-session route bundle: candidate lease counted apart from the base QDQ (acquire/release on synth, revoke/retire on control, closes once after runs exit), lock-free measurement slots + run heartbeat, <=20 ms control loop driving the C1 fallback (slow / hard error / 2H request / 4H stuck / CPU-confirmed retire), swap retires A's candidate first and probes B's later within budget (+7=1894); only increase.
# T-111 PR 1 layout rhythm: tnum on every live number, no monospace / half steps on pages, spacing scale ratchet, one card edge + hairline, floating-bar opacity + scroll clearance, workshop body scrolls between fixed title and button, long-name ellipsis, soundboard fits 360dp, one parameter vocabulary, latency readouts, shared 48dp buttons, honest onboarding buttons (+15=1909); only increase.
# T-111 PR 2 material consistency: six appearances parsed from applyTheme, tone inks >= 4.5:1 on card / page fog / neutral / own wash / well for default and arbitrary accents, greys, main button label, segment thumb vs track, badge glyph, white cover buttons, soft-fill ceiling; one segmented control, one status tag, one card surface, skin-following cover corners, two-line mini bar, page-tone grouped sheets, unknown permission never shown as granted (+22=1931); only increase.
# T-110 PR 1 session ownership: quota reserved before every generator build (independent open/close counters with apply, probe and close latched), CLOSING vs CLOSED, option/session close-once on injected QNN failures, offline lease held until workers really exit (+19=1950); only increase.
# T-110 PR 2 route generations: per-epoch slots/heartbeat/confirmation (A->B->C), stop and swap latched between check and install, 2H/4H/stop/late/hard-error/ring-full delivery with a fake clock, watchdog independent of slow work, negative placement cleared with its failure (+15=1965); only increase.
# T-116 PR 1 acoustic P2-A1..A4: one effective voice snapshot per generator (params / C2 / D1 / revision, loading, A->B->C, concurrent blocks), smoothed gain restarts after bypass / silence / role change, plosive masks without an index, role crossfade after the post stages (+12=1977); only increase.
# T-116 PR 2 live tail-19 FP32: recipe identity from shipped templates, original-weight check on both ONNX layouts, build / dry-run / cancel leave nothing behind, role scan keeps work in progress, per-role readiness, switch rules, admission, stall / failure / overdue fall back to base QDQ with honest labels, base graph never replaced (+17=1994); only increase.
# T-117 rolling 10 s replay: real length, wrap-around order, clip kept across stop / next session, nothing recorded while replaying, silence rolls out, clear, concurrent reader never sees mixed laps, trimming, kept clip, self-expiring mic hold, yielding, WAV export (+17=2011); only increase.
# T-119 PR 1 hybrid bus home: 11 transparent WebP artworks and stable default covers, bounded decode cache, hero glow vs text, long names step down, three live dials (steps, dedupe, semantics), exact-match standard-tier recovery that never opens the mic, no banner over the channel pill, hero / failure-card contrast in 6 skins, earback + replay in one card (+11=2022); only increase.
# T-119 PR 2 five-seat bar + workshop page: seats gated by the feature flag and never addressed by ordinal, solid bar with a short edge fade that spares floating bars, audit shots named after pages and really scrolled to the bottom, workshop playback stops on leave without cancelling the job, honest reel progress, 2x2 scenes + the rest = all nine presets, real radio semantics (+10=2032); only increase.
# T-119 PR 3 settings seascape cards + library polish: fixed light / dark vs follow-system, cached static scene, six named accents readable in six appearances, honest accent status, removing a photo keeps the picked accent, photo controls only when effective, three materials kept, real first step in an empty library, mini bar with live pitch (+9=2041); only increase.
# T-120 PR 1 clean floating bar: nothing painted around the capsule (the milky edge band and its guard are gone), one see-through fill for three materials with labels >= 4.5:1 and icons >= 3:1 over the worst content behind it, bus card only when the bar has no workshop seat and then it really opens the page (-1 +3 = 2043); only increase.
# T-120 PR 2: 19 new tests (one accent slider app-wide, 2x2 sound pads with per-pad mode and local audition, single denoise card, honest backing-track states, one-button system player until access is granted, full effect chain, slider groove contrast; 2043 + 19 = 2062); only increase.
# T-120 PR 3 floating island 2.0: hidden inside the app by default and back outside (late stop, recreation, small window), every presence sequence with turn-arounds, dragged panel clamped to the safe area and always flying home to the punch hole, one progress for shape / fade / position run on real springs, reduced motion only fades, hand-off / touch / settings wiring, failed starts reach the island, dark-shell ink >= 4.5:1; obsolete two-size window tests replaced (-13 +53; 2062 + 40 = 2102); only increase.
# T-121 PR 1 material tiers: device ceiling from real hardware facts, power saver / solid skin / reduced motion only ever lower it, truthful settings caption, one shadow entry point, edge light and press glow in the top tier only, flat tier without shadow / fog / glow, modifiers equal by value across recompositions, cached drawings that never allocate per frame, page tone differs from card tone in every skin, no blur or offscreen layer anywhere (+26 = 2128); only increase.
# T-121 PR 2: per-frame drawing reuses brushes and paths, fades are read in the draw or layer phase, plus a real composition counter (+11 = 2139); only increase.
# T-121 PR 3: rack, slider and settings hot paths (slider thumb on a real frame clock, rack recomposition counts, curve maths, leaf readouts) (+13 = 2152); only increase.
# T-121 PR 4: library covers come from a byte-bounded in-memory cache, off-thread checks, downloads recompose only the dock and their own card (+11 = 2163); only increase.
# T-121 PR 5: the exported frame report keeps frame times per page, so every page can be measured on a device (+4 = 2167); only increase.
# 2026-12-23 T-122 PR 1: C++17 hot path kernels checked sample by sample against Kotlin on the CI host, plus sanitizer self-test and guards (+14 = 2181); only increase.
# T-122 PR 2 wires the C++ hot path into the live chain: load gate, self-check and transparent Kotlin fallback (+13 = 2194); only increase.
# T-122 PR 3 adds the developer C++ / Kotlin comparison switch and a two-decimal emit row in the telemetry report (+2 = 2196); only increase.
# 2026-12-23 T-129 PR 1: island 3.0, free 2D dragging with a cannot-lose-it guard rail, compact glass HUD, prewarmed panel and faster springs (+14 = 2210); only increase.
# 2026-12-23 T-129 PR 2: the island trigger mode becomes the only driver of volume keys, one-time migration, dead-channel fallback, settings rhythm (+7 = 2217); only increase.
# T-129 PR3: continuous accent hue bar - brightness window, round trip, old preset names, notch haptics, preview only while dragging (+13 = 2230); only increase.
# T-129 PR 4 look fade and shared touch feel: LookFaderTest (+7) and PressReboundTest (+7) = 2244; only increase.
# T-130 PR A: rack staged processing vs frozen per-sample reference under sanitizers, one-crossing finish parity, peaks, refusals, zero allocation, bridge and wiring guards (+8 = 2252); only increase.
# T-130 PR A: a starved telemetry reader falls back to the last whole snapshot instead of a torn one (+1 = 2253); only increase.
# T-130 PR 2: inference threads stay off little cores (inherited affinity for ORT workers, repair after cpuset switches, truthful core report) (+9 = 2262); only increase.
# T-130 PR 3 fast start: FastStartTest: remembered package digests, sessions opened together, warm-up steps, start timeline (+17 = 2279); only increase.
# T-130 PR 4: AI denoiser band split without the noise leak, ambience aligned to each denoiser's delay (+18 = 2297); only increase.
# T-130 PR 5: tail gate, three denoise levels, their control, the second download source (+28 = 2325); only increase.
# T-130 PR 6: earback volume (4), quick settings tile (5), missing base model dialog (5) (+14 = 2339); only increase.
# T-130 PR 7: Applio .pth traits and speaker table (6), one-pass conversion incl. a full-size run in a 48 MB heap (3) (+9 = 2348); only increase.
# T-130 PR 8: tell apart each recording of an app, hold takeover during rapid voice messages, retake a mic held by Bluetooth (+19 = 2367); only increase.
# T-133 PR 1: pitchless and MRF HiFi-GAN models share the shipped templates, structure decides the rate, exact refusals (+10 = 2377); only increase.
# T-133 PR 2: model ID card - what it says, what it leaves out, manifest round trip, idle parameters (+9 = 2386); only increase.
# T-133 fix: a ZIP picked or shared on the phone is no longer deleted by the cleanup that runs before installing it (+2 = 2388); only increase.
# T-133 PR 3: ZIP import - nested archives, GBK names, model/index pairing, ASCII index file, index checked before use (+25 = 2413); only increase.
# T-133 PR 4: per-voice formant slider with a pitch-following envelope (+11 = 2424); only increase.
# T-133: sliders moved while the engine is still loading are kept and delivered once it is ready; the voice parameter sheet scrolls (+6 = 2430); only increase.
# T-133: the phase-lock start phase is taken at the first decoded frame, so tiers that discard decoded frames join without a phase step (+5 = 2435); only increase.
# T-133: a voice gets the generator graph its new latency tier needs from the graph it already has: same recipe for both frame counts, byte-identical to a fresh conversion, MRF voices, failures that leave the installed voice untouched, identity checks and call order (+6 = 2441); only increase.
# T-133 long-context quality tier: seams decoded with context on both sides, HuBERT hears half a second more, load fuse, chip offer and honest cost text (+10 = 2451); only increase.
# T-134 PR 1: UVB blend kernel in libwhale_dsp.so - voiced bit-exact, consonant attack, metallic ring, comb filter, level match, noise gate, clipping, bad samples, switch, block sizes, cost, zero allocation, sanitizers (+15 = 2466); only increase.
# T-134 (2): the blend runs in the engine behind a default-off switch, wiring, switching and failure tests (+8 = 2474); only increase.
# T-134 (3): SOLA keeps the previous block playing when it moves backwards; pitch-synchronous search measured against it and not adopted (+3 = 2477); only increase.
# T-135: early process notes archived under docs/archive, repository layout guards (+3 = 2480); only increase.
# T-135 3-second tuning advice: gate threshold checked against the shipped C++ gate, flavours, take denoiser alignment (+14 = 2494); only increase.
# T-135 PR C fitting-room core: take trimming, aligned rendering on a reused engine, one-job-at-a-time room, exclusive lease wiring (+25 = 2519); only increase.
# T-135 fitting-room sheet: copy, live strip, drag rules, entries and mic release (+8 = 2527); only increase.
# T-135 fitting room follow-up: every pitch the app can pick is reachable on the slider, late touches in the background stay silent (+2 = 2529); only increase.
# T-138 plain words: engine, download and import messages are translated before they reach the screen, with wording guards (+12 = 2541); only increase.
# T-138 bus, rack and channel drawer: say each status once, plain self-test results, home dial keeps pitches beyond +-12 (+4 = 2545); only increase.
# Settings on a diet (T-138): finished resources fold into one row, NPU buttons need an NPU, raw readouts and internal codes stay with developers (+5 = 2550); only increase.
# T-138 PR 4: library, workshop, dialogs and first-run page in plain words with one name per thing (+4 = 2554); only increase.
# T-140 #13 room tone gate: steady noise is learned and skipped, onsets are inferred, telemetry and engine guards (+12 = 2566); only increase.
# T-140 #6 octave errors are judged by listening to the voice: folds, real leaps, noise, creak, cost, wiring (+11 = 2577); only increase.
# T-141 #17 voice index: read-only mapping, C++ retrieval equal bit for bit, damaged files, release, cost, wiring (+11 = 2588); only increase.
# T-141 #7 8-bit voice index: size, recall, outliers, C++ equal bit for bit, damaged files, import fallback, cost, wiring (+8 = 2596); only increase.
# T-141 PR 3: Oboe exclusive output with a shared way back and an adaptive jitter cushion (+7 = 2603); only increase.
# T-142 (#9): easing the load before the phone throttles, the switch waits for a gap in the speech (+22 = 2625); only increase.
# T-142 #20: loopback latency meter - kernel, clocks, refusals, page and wiring (+9 = 2634); only increase.
# T-142 #16: app capture table - full app x brand matrix, defaults, evidence rule, match simulation, sightings, one place for timings (+6 = 2640); only increase.
# v0.9.7 PR 1: what each voice preview really is - official clips by file, catalog field, unknown sources (+2 = 2642); only increase.
# v0.9.7 PR 2: base models from several addresses - order, fallback, speed gate, resume (+7 = 2649); only increase.
# 底栏五席收成三席：页面来路与返回 5、关掉的工坊哪儿都打不开与入口进度 2、体检结果只说影响使用的问题 1；旧入口卡与连点解锁的测试随功能移除
# v0.9.7 PR 4：听自己的变声合成一条路，首次打开不再要四项权限
# v0.9.7 PR 5：对方听不听得见只有一个结论（就绪 / 仅试听 / 断了），接通失败不再悄悄只剩试听
# v0.9.7：魔搭搜索四档排序、翻页、粘贴链接直达；.zip 音色包能选；GPT-SoVITS、加密、训练存档说清楚用不了
# v0.9.7：内置音色只留一女一男两个试机音色（随安装包带着）；全部音色换成同一种声纹卡片，不再配封面
# T-144 真机反馈：魔搭子目录同名文件不再闪退、下得下来；三个标签各记各的搜索词；键盘弹出时浮条收起
# T-146：导入的角色包和已有音色同一个 ID 时不再换掉原来的；合集里其余的照装，结果逐个说清楚
# T-146 P1-1：绿灯只在当前代通道盖住正在录音的应用、且刚写进去过声音时才亮；候接、缓接管、读不到、断代、写不进去逐条验，各处的灯同一种颜色
# T-148：同一应用逐路判灯、演出录音说不准不亮绿、拒收当场撤绿；注册撞上旧格式或缺件的同 ID 音色一律另存（真写盘）
# T-150 PR 1：音色页收成两个标签、试机音色抽屉、社区卡片（作者头像 / 简介 / 小标签）与常用词合并搜索
# T-150 PR 2：两家社区一起搜、HuggingFace 地址与解析、镜像切换、索引防误选，新增 26 条
# T-150 PR 3：启动后查更新的时机、只认更高的 versionCode、跳过与稍后、下载安装接续、更新摘要，以及分页帧统计的长帧分位
# T-152 PR 1：试机抽屉行键、两个入口共用一份更新下载、索引配对与搜索收尾的回归
# T-152 PR 2：社区广场的中英对照、收藏与留存、秒开和悄悄换新、导入不了的藏起来、头像按大小解码
# T-152 PR 3：真折射底栏的启用条件、弯折范围、字和图标的清楚程度、水滴拉长与帧率无关
# T-154：收藏文件 2 MiB 的边界、坏文件和超限文件找回、没存成退回原样、搜索缓存上限与去重、离开后不再弹出链接找到的仓库
# T-156 PR1：底栏收窄、水滴按住时鼓出胶囊：鼓起后不越界、不把图标和字拉到边上、弹过头时磨法不乱、三席仍好点（+4）
# T-156 第二单：角色中文名、仓库音色合成、文件列表缓存、仓库抽屉状态机与前三名角标的真实逻辑；撤掉随 LatestRequestGate 一起删除的四条和一条源码字符串断言
# T-158 第 1 个 PR：拼音文件借文件夹上的中文名、只标写明的 v1/v2、列表不全时放心配的和不敢配的索引、手动挑索引的先后、索引三种选择（没碰过 / 不用 / 自己挑的）换新列表后各自怎么办，2928 项
# T-158 第 2 个 PR：切页时两页的字不叠在一起（头一次打开、卡帧、连着点、减弱动效）、空闲时挨个备好页面、设置页分步搭、档位和必备资源写什么，2946 项
# T-163 第 1 个 PR：搜索词认口语和角色外号、一千多个角色的中文名谁要看出处谁不用、粘在名字后面的版本号、分类文件夹不当名字、没列全的文件夹只认同名索引、压缩包里作者自带的封面（归谁、越界路径、超大和造假的图、不换掉用户的图）
# T-163 PR 2 (2968 -> 2984)：液态玻璃轻磨砂在雾面与各种照片上的对比度、照片柔化算法与淡化下限、仓库徽章与声纹环
# T-163 PR 3（音频开关离开主线程 AudioLane / LocalOutputSync / ClipPlayer / FreshRead 11 项、切页连点不空屏 3 项）
# 2998 -> 3024：T-171 PR 1，索引配对与出处的对抗用例、声卡音量单写与录音停放先后、对方出错与运行环境、编号沉底与连写拆词、外文声明与口语词
# T-171 PR2：大仓库按文件夹看全、往后放底模与折叠同一作者、断点续传
# T-171 PR 3：第三家社区 VoiceModels（读网页表格、链接归一、问话节奏、跨站去重、点开就是那一个文件）
# T-173：折叠在框内展开不散不重、外部网盘默认藏起、无头像的细渐变环、强调色流过去与按帧节流、圆钮等新数值、水滴的拉长与回弹
# T-175：小写开头的驼峰名、指明别的版本的链接不当成 main、就一对时也看第几代和缺口、失效的登记让位给还在的原件
# T-177：版本名里带斜杠的链接（main%2Farchive）不当成 main 里的文件夹，四种页面、两层编码、先后到达和重启都分得开
# T-187 PR 1：大小核按核心型号分，六颗真实芯片的 sysfs 加 cpuinfo 走真实读取路径，推理线程不落小核，旗舰规划不变
# T-187 PR 2：算不完时逐级退让、变声中途换引擎的交接、双大核默认 FCPE、真模型试跑的判定、暂停时的提示
# T-187 PR 3：校准会话关掉内存池前后，范围和成品逐字节一样；开关关不掉也照样导入
# T-187 PR 4：声码器测速桩，真实模板切出来的一级与 C++ 内核对答案、两种算法过 ASan 与模拟半精度、报告与过线判定
# T-189 PR 1：整个声码器的 C++ 内核，六种真实模板照 ONNX 定义对答案、分块接着解、断开就从头、坏文件不打开、过 ASan 和线程检查
# T-189 PR 2：导入时做两档共用的半精度权重、装不下就记原因、旧音色重新导入只多一个文件、前半张图切得干净
# T-189 PR 3：实时引擎接上快速声码器，分块和整段对得上、七种断开之后逐位等于全新的、准入与回退、报告说明走哪条路
# T-192：特征按 ORT 真实给法（普通内存）喂也解得出、NPU 没用起来不挡快速声码器、没开 NPU 不说回退
# T-196 PR 1：暂停和换引擎时只送静音、记录坏了的音色不被盖掉、只补快速声码器、断口不拼、被拒的暂停能再来、不认识的核不当大核
# T-196 PR 2：外放先关耳返、插拔和强开、半音快捷胶囊、诊断报告擦隐私和真连接上传
# T-196 PR 3：300 个新名字逐个认得出、真人不帮着搜、全音域 / 唱歌 / 虚拟歌姬分开搜分开排、From 和 250Epoth 清洗
# T-197 PR 1：页面和胶囊同一个位置、一次触摸归谁、松手落到哪一席、换席只报停稳的那一次、图标矢量不出安全圆（换下旧的胶囊拖动策略单测）
# T-197 PR 2：分四段下载的记账 / 续传 / 退回整份、样音页解析、样音只进内存、试听的先后和抢占（换下旧的单路续传单测）
# T-197 PR 3：选中的文件能不能导入、大仓库本地筛选、按场景排先后、导入成功卡片只出一次、换音色真换成才算、点搜索词不联网
# T-198 PR 1：进程被系统冻住再放开不算引擎哑了 / 远端没回话 / 麦克风全零、静音轨开关成对和退让、省电提示什么时候说
# T-198 PR 1：播放器先收了场、样音还没收完，说播放器的原因，不说成网络不好
# T-198 PR 2：降噪只报真正在用的那一个、去闷预设真的过一遍机架、开关把用户自己的机架放回去、40k 音色分频段对答案
# T-198 PR 3：导入卡「查看详情」写的都是读到的、缺什么有原因、没有可写的就不出现、来源是真的文件和仓库
# T-200 PR 1：Android 12–16 和 17 的录音记录都读得出、读不到不当成没人录音、两代走到同一个接管决定和同一句话
# T-200 PR 2：拖胶囊时页面一动不动、松手只换一次、胶囊从不跳、在页面上横滑仍是一比一、慢了一帧不往前蹿
# T-205 PR 1：六套人声预设的数、播放线程后级真的过一遍 JNI、对比和盲听、暂停换引擎零尾巴、存取新旧两代参数、-1 dBFS 兜底
# T-205 PR 2：每个音色记着自己的机架（切换、重启、同名换模型、删了重装）、画布的坐标和手势、频响对公式、空气感三档真过后级、对比和盲听的作废与揭晓、换音色不早不晚
# T-206 PR 1：50 句口语拆条件（不要、少一点、改口、或者）、拼音首字母错字联想、打字全程不联网、搜索历史、真人隔离、每家一句的搜索计划和扩大
# T-206 PR 2：离线精标（带的那份条条找得到、没有真人、坏的整份不要、大小上限）、签名更新（换钥匙、重放、增量、写到一半）、和三家搜到的并成一张、头一次打开不上网、查来源
# T-209：22 个原创声线（平常的话搜得到、点来源找得到那一个文件、原来的 1,179 条一条不少）
# T-210：点底栏、松开胶囊时页面滑过去，胶囊不倒跳，路过的页先搭好、不报到达，半路反悔和半路按住都不跳
# T-215 PR 1：写进播放环之前和之后的水位分开记、被拒的一段不冒充、声卡那头还剩多少（位置绕回、读数对不上）、Oboe 四步和停在哪、拍间隔的分母和最多连着几拍
# T-215 PR 2：拿真的播放环跑停顿里裁积压（一个字不少、不裁伴奏、长停顿后第一句不断、偶尔晚到多留、变热补回来、两次出事就停）、有线收小声卡缓冲和放回去
# T-216 PR 1：真实通道数下半精度声码器的精度、向量运算次数和内存读写次数（不比分组相加之前多）
# T-216 PR 2：特征固定槽（不串块、不漏旧内容、真线程交接、少分配八成）、近邻缓存（逐位相同、换索引就作废、不划算自己停）、边用边选摆法（交替比、断音当场换回、变差退回、冷热分开记）
# T-217：语调活力（曲线与软膝、四档滑窗里开关一百次不跳半音以上、关着逐位等于旧路、零分配）、音高原话只对齐一次、三档整套换和撤（重启、换模型、两个文件之间被杀、关着「记住」）
# T-218：AstraF0 的频谱和解码对 numpy 独立算的数、播出的每一帧就是模型那一刻说的（四档 × 四种走法）、整段录音切着算不错位、零分配；三个音高模型 96 种组合的路由、坏了往下换不回头、装前过检的每种失败都不碰旧文件
# T-219：配方码三条互通向量、第 1 版字典冻结、一万组随机往返、错一个字全不认；配方整套换和撤（换音色、改过设置、关着「记住」、被杀）；参考音高谁盖得过谁、坏文件不踩、并发不丢；只会跟着走的模型量不出数；「已生效」凭引擎回执
# T-220：防串麦——频谱对 numpy 独立算的数、每块声音对回录音时刻（真线程并发不出错）、判断的双阈值和到期、旁路堆满 / 断序 / 变慢 / 过热 / 模型坏、音量不咔哒且伴奏逐样本不变、录声纹混人和太吵、真 AES-GCM 改一个字节就打不开、删除和连点二十次不留东西
# T-224 之一：机架「我的声音」——缺参考音高时才把「测一下」摆出来、按钮为什么灰、选回来的文件不写错音色、三段名字在两倍字号下不截字：3952
# T-224 之二：人声检测和环境音重启后还在（存坏的数、模型只装一次、开始变声时正好在拨开关）、场景按真会动什么分段且名字不撞、降噪「更多」收着时那一行、开发者选项四组各开各的：3963
# T-225：全站尺寸收一档——开关两端留白相等、上下叠着的控件互不抢热区、行高平时紧凑大字号跟着长、三套皮肤圆角同心；设置里挑一样的两行，每种方式都还在、窄屏并排放得下、字大了另起一行：3969
# T-226：两种频谱的 C++ 版——和 Kotlin、NumPy、照定义硬算的三方对答案，NEON 与便携两支逐位相同，库不在 / 自检不过 / 中途抛错 / 关掉以后都由 Kotlin 接手，两条线程同时算、别的线程来关也不出错，开几块放几块：3980
# T-227：流式耳朵——经真的 JNI 和一份假的推理库：样本不漏不重、五十行和原来逐行对齐、停顿 / 环境音 / 换音色 / 断序后和冷启动逐位一样、坏模型说得出原因、NaN 和太慢都换回原来的、正算着时被关掉也不出错；没发布的模型只能导入；试算就超时的不拿去变声，只对照时只给一半的时间；断序和算坏以后接着原来的行往下用，开始前按真正要算的那些量用时：3999
# T-228：流式耳朵上架——下载只认官方那一份（断网、大小不对、内容不对都不动手机里的），自己练的过了五条约定和试算就能装，字节数和官方一样也不误伤，别的模型照旧严格；正式版的 28 进 28 出原样走一遍真的 JNI；算不了时说得出原因；自己导入的看得出来、能换成官方的；换了一份（同样大小也算）重新量用时；断在哪个地址接着下：4009
# T-229：连点 7 次版本号才有开发者选项——最后四下倒数、停久了从头数、已经开着就不再倒数、摆出来不等于展开、藏起来时原始读数一起收；普通设置里的新耳朵只有开和关，开着却用不上的档位照实说：4015
# T-231 之一：Root 通道的脚本真的用 sh 跑（类路径照本机写、怪字符原样到、缺的才补；一千个进程不逐个起命令、真进程真 /proc 里只关该关的；先撤启动许可再请它退、退不掉才强杀），停止变声先停声音再等通道：4027
# T-231 之二：定下来的开关不再给人拨，旧版里关过也不算数，还能拨的照旧听用户的；逐样本计算的对照开关没了，它那一项跟着删：4028
# T-234：本地 AI 连接——真的开端口从外面连进来（没配对码 401、网页来的 403、太大 413、太多 503），新旧两代握手和错误码照官方写法，九个工具在假手机上真的做一遍（一处看不懂整个不做、超出范围收进来并说明、没给的权限看不到也做不了），收回权限 / 断开 / 换配对码以后排着队的不再做，配对码不明文落盘也不进记录；急停拦得住排着队的「开始变声」、关了的门不会再开、收一半不收的到点挂断、关了门同一个端口马上开得回来：4106
# T-235 之一：试音录音的沙箱和声学指标——真的 WAV 字节进沙箱（编号只收字母数字、越界和符号链接进不来、没收完的不留半个文件、结果只留最近几份到点清掉、录音不动），正弦和噪声算出来的音高 / 响度 / 削顶 / 四个频段对得上，AI 每次动手之前的样子记得住、退得回，用户自己改的不被一起退掉：4143
# T-235 之二：假手机上走完试变声和取消（人一开始变声它就让开，急停、断开、收回权限也停），传录音和取结果真的从端口走，档案导出再导回一样、有一处写错整份不用、回滚回到那一步之前且不盖掉后来亲手改的，带不出钥匙和声纹，两边同时改谁也不盖掉谁，没退成的退路还在，收回权限那一刻还没给的就不给了：4189
# T-236 之一：十段均衡、谐波激励、压缩软拐弯——出货的 C++ 实时和离线两台各量一遍：曲线画的就是听到的（搁架、窄峰、抬过头让多少），激励的泛音随力度变强、安静进去还是安静、全拧到头也不破，软拐弯收得早多少；页面上五个点摆得下的才算五段，存取一个数不差、坏的整份不要，换预设 / 空气感 / 拖点都回到五段，配方码写不下就说写不下；AI 工具整套换、只改一段、往后加一段、缺一段整个不做，原样交回来不变，试变声和回滚也带着它；Q 大的搁架按真正最响的地方让余量，顶着邻居拖的点还是五段，读屏听得到换上的每一段：4211
# T-236 之二：音调微调、按音色的音高算法、韵律四根杆——0.05 一格走完整个量程拆开再合上不差，都在默认时和以前逐位相同；起伏倍数、往目标收拢的落点照算式对得上，句尾只在真的收尾时抬（四个档位的滑窗、字间的凹、忽然收住的字都试过）且不跳、不分配；换音高算法只听「点的」换没换，自动换下来的不会被换回去；每个音色各记各的、写坏整份不要、换一档从头来、配方写不下就说写不下；AI 工具各动各的、超出收回来并说明，试变声和档案导出导入回滚一样不丢；换了音色再坏一个就照新音色点的次序往下找，机架里只开了配方写不下的那几样、导回来总开关也会开：4242
# T-236 之三：试变声的模型接着用——同一个音色第二次不重新加载，换音色先关旧的再开新的，满一分钟没人用就关，没做成的、被取消的不留，生成器额度跟着还，用应用里真的会话租约试：开始变声、转换文件、自检一来就放掉；一头不停地叫放掉、一头连着试，拿到手的总是开着的、每个恰好关一次。一次试几段：逐段和单独变的一样、平均和次序无关、太多或没有这段一段都不跑、变到一半让给用户或取消前面的也不留、引擎还在收尾就等它；整件事没成，前面留下的、晚到的模型都不留：4258
# T-237 之一：改音色的名字和头像——名字查得出斜杠、看不见的字、断掉的半个字，一个表情算一个字；改了名编号、目录、调音、配方都不动，默认音调是照老名字定下来的先钉住，声音不会跟着变；头像只收真的 PNG / JPEG / WebP，先写旁边再换上，写到一半坏了旧的还在，页面的封面版本跟着加一；工具和上传地址各走一遍：太大、不是图片、没有这个音色、没给权限、传到一半收回权限；钉住的音调只归一个音色，没钉住就不改名：4275
# T-237 之二：搜音色、装音色——导入任务从排队到装好、没装上、取消的每一步，停的理由先说的算，正好装好了就不说成取消，线程开不起来也把位子让出来；收模型包不信名字、不信扩展名，开头四个字节不对当场停，半路断了、收回权限都不留下半个文件，正在装的那个不清；网上那头是假的、认文件配索引拦训练存档是真的：网址和内网地址一次都不发出去，路径要和刚列出来的一字不差，没同意许可一步不走，装着的时候第二个导入、试变声、开始变声都说忙，核对到一半用户开口了就不装；断开时还在传的、正在装的包都不留，列不全的仓库再看一眼那个文件夹，晚到的取消动不了新的那个，喊停和登记谁先到算谁的：4318
# T-238：离线变声先降噪——一段段送进去，一个样本不多不少、都在原来的时刻（真的 AI 降噪外壳也量到最后一个样本），没有模型、库加载不了、半路报错或算出坏数或不出声都换低一档接着算，后面叫停不算降噪坏了，用完只关一次；试变声不写就跟手机选的那一档，写了照写的，用了低一档会说：4328
# T-239 之一：音色融合核心——份额归一和界限、哪些音色调得到一起；拿真的图模板配随机权重量：自己和自己调一个字节不变、两份之间落在中间、激活范围装得下每一份、偏置跟着重算；快速声码器半精度加权、索引按份额抽样；没调成、取消、重名、名字带路径都不留东西：+29
# T-239 之二：AI 调音色——写错的参数一个都到不了手机，没给权限不动，进度、取消、让位、忙的时候说得出是谁；轮盘上的点换成比例、滑杆反推焦点、每个至少留 1%；选音色、起名字、调不到一起的原因、头像渐变；调出来的卡片不说成导入；只有一份索引时也当场用一次：+25
DEFAULT_MIN_TESTS = 4382
DEFAULT_RESULTS_GLOB = "android/app/build/test-results/testProdDebugUnitTest/TEST-*.xml"
DEFAULT_TESTS_DIR = "android/app/src/test"

ALLOWED_ROOTS = ("testsuite", "testsuites")
SUITE_COUNTERS = ("tests", "failures", "errors", "skipped")


class GuardFailure(Exception):
    """任何 fail-closed 判定都抛它，由 main() 统一转成 exit 1。"""


def fail(message: str):
    raise GuardFailure(message)


def int_attr(node: ET.Element, name: str, required: bool) -> int:
    raw = node.get(name)
    if raw is None:
        if required:
            fail(f"<{node.tag}> 缺少必需属性 {name}（无法证明用例数）")
        return 0
    text = raw.strip()
    if not re.fullmatch(r"\d+", text):
        fail(f"<{node.tag}> 属性 {name}={raw!r} 不是非负整数")
    return int(text)


def parse_suite(path: str, suite: ET.Element) -> dict:
    name = suite.get("name") or "?"
    declared = {key: int_attr(suite, key, key == "tests") for key in SUITE_COUNTERS}
    cases = suite.findall("testcase")
    if len(cases) != declared["tests"]:
        fail(
            f"{path} <testsuite {name}> 声明 tests={declared['tests']}，"
            f"实际 <testcase> 有 {len(cases)} 个（属性与实际不符）"
        )
    actual = {
        "failures": sum(1 for c in cases if c.find("failure") is not None),
        "errors": sum(1 for c in cases if c.find("error") is not None),
        "skipped": sum(1 for c in cases if c.find("skipped") is not None),
    }
    for key, value in actual.items():
        if value != declared[key]:
            fail(
                f"{path} <testsuite {name}> 声明 {key}={declared[key]}，"
                f"实际含 <{key[:-1] if key != 'errors' else 'error'}> 子元素的用例有 {value} 个"
            )
    return declared


def parse_file(path: str) -> list:
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError as exc:
        fail(f"{path}: XML 解析失败（畸形/截断，可能是伪造或没写完）：{exc}")
    except OSError as exc:
        fail(f"{path}: 读取失败：{exc}")
    if root.tag not in ALLOWED_ROOTS:
        fail(f"{path}: 根元素 <{root.tag}> 不是 <testsuite>/<testsuites>")
    suites = list(root.iter("testsuite"))
    if not suites:
        fail(f"{path}: 没有任何 <testsuite> 节点")
    records = [parse_suite(path, suite) for suite in suites]
    if root.tag == "testsuites":
        for key in SUITE_COUNTERS:
            if root.get(key) is None:
                continue
            declared = int_attr(root, key, False)
            summed = sum(r[key] for r in records)
            if declared != summed:
                fail(f"{path}: <testsuites {key}={declared}> 与子 suite 之和 {summed} 不一致")
    return records


def count_source_at_tests(tests_dir: str) -> int:
    total = 0
    for path in glob.glob(os.path.join(tests_dir, "**", "*.kt"), recursive=True):
        try:
            with open(path, encoding="utf-8", errors="replace") as fh:
                total += len(re.findall(r"^\s*@Test\b", fh.read(), re.M))
        except OSError as exc:
            fail(f"{path}: 读取失败：{exc}")
    return total


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="断言 JVM 单测真实执行、零失败、零跳过、数量未缩水")
    parser.add_argument("--results-glob", default=DEFAULT_RESULTS_GLOB)
    parser.add_argument("--tests-dir", default=DEFAULT_TESTS_DIR)
    parser.add_argument("--min-tests", type=int, default=DEFAULT_MIN_TESTS)
    args = parser.parse_args(argv)

    try:
        paths = sorted(glob.glob(args.results_glob))
        if not paths:
            fail(f"没有找到测试结果：{args.results_glob}（单测可能根本没跑）")

        records = []
        for path in paths:
            records.extend(parse_file(path))

        total = sum(r["tests"] for r in records)
        failures = sum(r["failures"] for r in records)
        errors = sum(r["errors"] for r in records)
        skipped = sum(r["skipped"] for r in records)
        annotated = count_source_at_tests(args.tests_dir)

        print(f"JUnit XML : tests={total} failures={failures} errors={errors} skipped={skipped} （{len(paths)} 个文件）")
        print(f"源码 @Test: {annotated}")
        print(f"下限      : {args.min_tests}")

        problems = []
        if failures:
            problems.append(f"存在失败用例：failures={failures}")
        if errors:
            problems.append(f"存在错误用例：errors={errors}")
        if skipped:
            problems.append(f"存在被跳过的用例：skipped={skipped}（不允许静默跳过，等于留了 @Ignore 绕过口）")
        if total != annotated:
            problems.append(f"用例数与源码 @Test 注解不一致：XML={total} 源码={annotated}")
        if total < args.min_tests:
            problems.append(f"用例数低于棘轮下限：{total} < {args.min_tests}")
        if problems:
            for problem in problems:
                print(f"[FAIL] {problem}")
            return 1
    except GuardFailure as exc:
        print(f"[FAIL] {exc}")
        return 1

    print("\n[OK] 单测真实执行、零失败、零跳过、数量未缩水。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
