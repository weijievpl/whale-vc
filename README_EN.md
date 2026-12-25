# WhaleVC — Real-Time AI Voice Changer for Android

[![Release: v0.9.6](https://img.shields.io/badge/Release-v0.9.6-brightgreen.svg)](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.6)
[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)
[![Platform: Android 10+](https://img.shields.io/badge/Platform-Android%2010%2B-green.svg)](https://developer.android.com)
[![Tests: 1965 @Test](https://img.shields.io/badge/Tests-1965%20%40Test-green.svg)](tools/ci-assert-tests.py)
[![16KB ELF: 8/8](https://img.shields.io/badge/arm64%2016KB%20ELF-8%2F8%20PASS-purple.svg)](tools/check-16kb-elf.py)
[![APK: 15.7 MiB](https://img.shields.io/badge/APK-15.7%20MiB-blue.svg)](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.6)
[![中文 README](https://img.shields.io/badge/README-%E4%B8%AD%E6%96%87-blue.svg)](README.md)

**A local, real-time AI voice changer for Android, free and open source under GPL-3.0.**

WhaleVC converts your voice into any RVC voice model as you speak — entirely on the phone, with **no audio uploads and no account**. Through **rootless Shizuku** or **Root** virtual-microphone injection, the converted voice goes straight into apps such as WeChat, QQ, Douyin, games, voice chat, and live streaming. When neither injection path is available, it falls back to local monitoring.

> [!NOTE]
> The latest release is **[v0.9.6](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.6)** (`versionCode 259`). This README describes the `main` branch; see [CHANGELOG](CHANGELOG.md) (Chinese) for per-version changes.
> All on-device measurements come from a **Xiaomi 15 Pro (Snapdragon 8 Elite) on Android 17** and are not a cross-device guarantee.

---

## Quick Start

1. **Install**
   - Release: download the officially signed `app-release.apk` from [v0.9.6](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.6) (package `com.whalevc.app`, about 15.7 MiB; in-app OTA updates verify SHA-256).
   - Try `main`: open a successful [verify workflow run](https://github.com/weijievpl/whale-vc/actions/workflows/verify.yml) and download the `design-preview-apk` artifact (package `com.whalevc.design`; installs alongside the release build and is kept for 7 days).
2. **Grant permissions** following the first-run guide: microphone, notifications, and unrestricted background battery. Rootless injection also requires [Shizuku](https://github.com/RikkaApps/Shizuku).
3. **Install base models** in *Settings → Native engine*: download or import `HuBERT` and `RMVPE` locally. Network access happens only when you initiate it.
4. **Pick a voice** in *Models*: choose from **My voices | Built-in | ModelScope**. All 11 built-in voices have covers, and 11/11 can be previewed before download. You can also tap **+ Import voice** to load a `.zip` or a stock RVC `.pth` (optionally with `.index`); archives from the web can be picked as they are, no need to unpack them.
5. **Build a voiceprint (recommended)**: at the top of the *Rack* tab, tap the 5-second voiceprint prompt and read along. WhaleVC computes the pitch shift for you; afterwards one tap on a *Scene presets* card applies both the rack settings and the pitch shift.
6. **Start voice changing** from the *Bus* tab with one tap. WhaleVC tries Shizuku first, then Root; if neither works, local monitoring remains available. Monitor playback can be toggled independently from Home or the Dynamic Island, and Home has its own monitor volume that never changes what others hear.

---

## Status

| Capability | Status | Notes |
|---|:---:|---|
| 48 kHz local real-time RVC | ✅ | Fully on-device; zero cloud audio uploads, zero account |
| Shizuku → Root → local monitor fallback | ✅ | Rootless injection keeps WeChat's concurrent mic working (`sysA11yUids` / `a11yBoost`) |
| Root-backed Shizuku (`su 2000` privilege drop) | ✅ v0.9.5 | Injector captures the physical mic concurrently as shell; injection black box for diagnostics |
| Injection generation guards + event-driven arbitration | ✅ v0.9.5 | `genLock` / `armGen` stop stale operations; arbitration runs only when recording state changes |
| Acoustic de-robotization (A1–D3) | ✅ v0.9.5 | Knee limiter, F0 post-processing, phase-locked splicing, per-frame retrieval and protection, breath / transient preservation |
| Two-stage rack, de-esser, scene presets | ✅ v0.9.5 | EQ / compressor / reverb now act after conversion; 9 one-tap scene presets |
| Personal voiceprint and auto pitch on model switch | ✅ v0.9.5 | 5-second quick or 25-second fine calibration in an immersive recorder sheet |
| Licensed built-in voice library | ✅ v0.9.5 | 11 permissively licensed voices, all with covers; 11/11 can be previewed before download |
| Custom covers and batch import for My voices | 🧪 pending device check | Pick an image from the system gallery (center-cropped square, saved as WebP, resettable); several `.pth` / `.zip` files are queued and converted one by one, and `.index` files picked with them go to the `.pth` they are named after |
| Custom model-repository subscriptions | 🧪 pending device check | Only the official source by default; add your own public HTTPS `catalog.json` (same SHA-256-verified download flow); custom sources are their maintainers' responsibility |
| Multi-core parallel inference and 120 Hz UI | ✅ v0.9.5 | HuBERT and pitch run in parallel; no full-screen offscreen blur |
| Reproducible RNNoise v0.2 build | ✅ v0.9.5 | Official Xiph source compiled via CMake; prebuilt binary removed |
| Accessibility-free volume-key control | ✅ | Shizuku dual engine / Root; every `AccessibilityService` removed |
| Formant slider (vocal-tract size) | 🧪 pending device check | Per voice, −2.0 to +2.0 semitones, 0 by default (audio left untouched); independent of pitch, takes effect while you drag, and also applies to file conversion |
| High-quality tier (400 ms) | 🧪 pending device check | Offered only on Snapdragon 8 Elite, Dimensity 9400 and newer flagship chips. Each block is decoded with an extra 50 ms at both ends that is thrown away, and HuBERT hears an extra half second of the past, so the joins are cleaner. Costs about 0.3 s more delay than the standard tier (estimate) and more battery; if the phone cannot keep up, the extra half second is dropped |
| Fitting room | 🧪 pending device check | Opens from the Voices and Workshop tabs: record 3–8 seconds once, then tap a voice or move a slider and hear the same take again, with no need to speak each time; original and converted are one tap apart, and recently rendered takes play at once. Pick a result and its whole set of parameters is stored with that voice. The recording stays in memory and is gone when you close the sheet |
| 3-second tuning advice | 🧪 pending device check | First option in voice calibration: it listens to the room for a second and to you for 3 seconds, then suggests pitch shift, formant and noise gate in three flavours you can apply, or undo, in one tap. Formant and flavours are rules of thumb, not measurements |
| Offline audio-file conversion | 🧪 pending device check | Whole-file conversion on the native engine with the current voice, parameters and rack; original / converted A/B; 48 kHz WAV export; up to 5 minutes |

---

## Core Capabilities

### 1. On-device real-time RVC at 48 kHz

- **No cloud dependency for audio.** HuBERT/ContentVec features, RMVPE/FCPE pitch, FAISS `.index` retrieval, and the `stream-qdq` generator all run locally through ONNX Runtime 1.22.0 (CPU by default). The Qualcomm QNN NPU component is off by default and is downloaded from the official source only after you accept its license; the APK bundles no proprietary libraries.
- **Multi-core parallel inference.** HuBERT and pitch extraction run truly in parallel, the inference thread runs at a sane priority, and synthesis can optionally avoid the prime core. At baseline `c42c97f`, a Xiaomi 15 Pro measured per-block work at **p50 154 ms / p95 202 ms**, **2.1%** over budget, and zero AudioTrack hardware underruns.
- **Model import on device.** Stock RVC `.pth` files at 32 / 40 / 48 kHz, v1/v2, with or without pitch guidance and with an optional `.index`, are converted and registered locally for the latency tier in use; if you switch tiers later, the graph the other tier needs is derived on the phone in seconds, with no re-import. A `.zip` is searched through every folder and nested ZIP (Chinese file names included): all voices in it are installed, each with its own index. If an index is empty, belongs to the other RVC version, or cannot be matched to a voice, only the model is installed and the reason is shown. Single-speaker exports from Applio work too, including its MRF HiFi-GAN vocoder; models trained with another vocoder (RefineGAN, RingFormer, …) or another feature extractor are refused up front with the reason. After an import you get a check-up report (version, sample rate, pitch guidance, vocoder, speakers, index size), and sliders that have no effect on that voice are marked as not applicable.

### 2. Injection: rootless Shizuku / Root / local monitor

- **Automatic fallback.** Shizuku rootless injection (shell-identity `AudioPolicy` loopback) → Root injection → local monitor. New configurations cover all 6 recording sources by default, including plain MIC.
- **Root-backed Shizuku.** When Shizuku runs as uid 0, the injector relaunches itself through `su 2000` and captures the physical mic concurrently as shell. An injection black box records each step so failures show where they stopped.
- **WeChat-safe concurrent mic.** `sysA11yUids()` / `a11yBoost()` let apps such as WeChat still receive the injected audio while recording concurrently. Fixes include Douyin push-to-talk splitting and 5-second all-zero mic input.
- **Steady-state pacing.** Monotonic absolute pacing drops stale backlog when the mic opens; the output ring settles at about 50 ms. A measured run of 7,446 consecutive ticks had **zero underruns**.
- **Generation guards.** Injection cycles, track rebuilds, and push threads carry an `armGen` token; shared `AudioPolicy` / `AudioTrack` handles are taken or published only under `genLock`. Late stale operations reclaim only their own local objects.
- **Event-driven arbitration.** The injection target is re-evaluated only when the system's recording state changes, instead of polling every second.
- **Back-to-back voice messages stay intact.** On-demand injection tells apart each recording an app makes, stays on through a series of messages, and closes 10 seconds after the last one ends. If the target enters call mode right after recording, takeover waits a moment first.
- **Recovers a mic held by Bluetooth.** If a connected Bluetooth headset leaves the microphone silent outside a call, WhaleVC reopens the phone's own microphone; if that does not help, it says why and what to do.

### 3. Acoustics: de-robotization and personal voiceprint

- **De-robotization.** A playback knee limiter replaces the always-on tanh soft clip; F0 post-processing with configurable FCPE thresholds; phase-locked automatic splice selection; RMS envelope aligned with output blocks; per-frame retrieval and protection.
- **Keeps how you actually talk.** Slow falling intonation is not smoothed away, whispered breath keeps the original voice, vocal fry is treated as unvoiced, plosive / fricative transients are protected, and the input high-pass no longer cuts a bass voice's fundamental.
- **Two-stage rack** (in-house C++17 `libwhale_dsp.so`). The pre-stage keeps only high-pass + noise gate to clean the mic; the post-stage — 5-band EQ, compressor, split-band dynamic de-esser, 16-line FDN reverb (off by default), and a −1 dBFS soft limit — acts on the converted voice.
- **Scene presets.** No effects, male → female (bright), female → male (thicker), de-robot clean base, broadcast, elderly, child, gaming noise-robust, and late-night quiet. One tap applies the rack settings and the pitch shift derived from your voiceprint; presets that don't shift pitch (such as de-robot or broadcast) keep your current pitch.
- **Personal voiceprint.** An immersive recorder-style sheet with read-along prompts and segment countdowns: 5-second quick or 25-second four-part calibration. Switching models auto-transposes using each model's acoustic card, with soft log-domain range mapping.
- **Three denoise levels.** Off, Light (built-in RNNoise v0.2; official Xiph source, reproducible CMake build) or AI (default; GTCRN, 523 KB, fetched and hash-checked with the one-tap download, Light until then). Phrase endings are faded to true silence; optional Silero VAD; DPDFNet stays a Debug experiment.

### 4. Three-source voice library: My voices | Built-in | ModelScope

- **Two-column cover grid** with selection outline, checkmark, and “In use” state, plus an inline **+ Import voice** card; the `⋯` menu shows the check-up report, changes cover, renames, edits tags, or deletes.
- **Built-in voices.** The official [`weijievpl/whale-vc-models`](https://github.com/weijievpl/whale-vc-models) catalog (`catalog.json`, `schema = 2`) lists 11 voices under Apache-2.0 / CC-BY-4.0 / MIT, all with covers; 11/11 offer a pre-download preview (public HTTPS, 1 MiB cache, mutually exclusive with live voice changing).
- **Covers.** HTTPS loading with strict validation (public HTTPS only, manual redirects, 2 MiB limit, format sniffing) and memory + disk caching. Built-in covers also appear in *My voices*, the current-voice mini bar, and the Bus home. Local imports without a cover show a default illustration.
- **Filters and search.** All / Male / Female / Character / Recent, with one search term shared across the three tabs; downloads show a progress ring and a cancellable task bar.
- **ModelScope.** Uses ModelScope's public search API; downloaded `.pth` / `.index` files are converted on device into local voices, and conversion can be cancelled.
- **Voice parameters sheet.** Pitch, RMS envelope mix, retrieval rate (`indexRate`), and consonant protection apply live without stopping.

### 5. 120 Hz Liquid Glass UI and Obsidian Dynamic Island

- **No full-screen offscreen blur.** The Liquid Glass colorful matte is pre-baked into a 96 px bitmap, and the oscilloscope and meters are read only in the draw phase. On a Xiaomi 15 Pro at 120 Hz, frame time measured **p50 7.64 ms** (budget 8.33 ms), with a **2.8%** deadline miss rate in the latest run.
- **Three interface materials.** Engineering (`eng`), Liquid Glass (`frost`), and Matte (`clay`), each with light and dark variants; custom photo backgrounds drive the accent color. All color values live in `GlassPalette.kt`.
- **One interface language.** Unified page headers, grouped lists, dialog skeletons, and a top notice capsule; a true cut-out floating bottom bar with full-screen scroll-through; plain-language copy, with diagnostics only under developer options.
- **Obsidian Dynamic Island.** Anchored to the physical cutout, split collapsed capsule with live level meter, and smooth expand / collapse; four-slot soundboard persisted to disk; key controls carry TalkBack semantics.

### 6. Accessibility-free control, Quick Settings tile, command coordinator

- **No `AccessibilityService`.** None exists in the manifest or source, enforced by a CI source guard.
- **Physical volume-key control.** Shizuku rootless dual engine (system long-press grant + a UserService reading input events directly; after a double-press, the real volume is checked and rolled back on mismatch). The Root path is optional and off by default.
- **Quick Settings tile.** One tap in the notification shade stops or starts voice changing, and the tile follows the real state while the panel is open. Add it from *Settings* (Android 13+).
- **`WhaleCommandCoordinator`.** A process-wide command coordinator with `EngineMode` as the single source of truth, shared by Home, the Dynamic Island, the Quick Settings tile, and the notification.

### 7. Engineering and compliance guards

- **1,965 source `@Test`s**, with a CI ratchet (`DEFAULT_MIN_TESTS` in `tools/ci-assert-tests.py`) that only goes up and checks that executed JUnit tests equal the source `@Test` count.
- **16 KB ELF page alignment for all 8 arm64 `.so` files** (`tools/check-16kb-elf.py`), checked for both build variants and the release APK.
- Release APKs are signed in the cloud by `release.yml`: trusted-commit check → version consistency gate → unit tests → signing → `apksigner` / badging / 16 KB ELF self-check → publish, with build and publish isolated in separate jobs.
- CI secret scanning and guard-script self-tests; source guards forbid full-screen blur, bare color values outside `GlassPalette.kt`, accessibility services, and decorative buttons or fake previews that do nothing.

---

## Architecture

```mermaid
flowchart LR
    subgraph Capture["Capture and pre-stage (48 kHz)"]
        MIC["AudioRecord / Shell concurrent mic"]
        DN["RNNoise / GTCRN / DPDFNet<br/>pick one"]
        PRE["Pre-stage rack<br/>high-pass / noise gate"]
    end
    subgraph Engine["On-device streaming engine (Kotlin + ORT)"]
        CV["HuBERT / ContentVec"]
        F0["RMVPE / FCPE<br/>+ F0 post-processing"]
        IDX["FAISS .index per-frame retrieval"]
        GEN["stream-qdq generator<br/>phase-locked splicing"]
    end
    subgraph Post["Post-stage (after conversion)"]
        RACK["EQ / compressor / de-esser / reverb<br/>−1 dBFS soft limit"]
    end
    subgraph Output["Single-writer output"]
        AT["Local monitor / earback<br/>knee limiter"]
        INJ["Virtual-mic injection<br/>Shizuku (genLock) / Root"]
    end
    COORD["WhaleCommandCoordinator<br/>single EngineMode source"]
    MIC --> DN --> PRE --> CV
    PRE --> F0
    CV --> IDX --> GEN
    F0 --> GEN
    GEN --> RACK
    RACK --> AT
    RACK --> INJ
    COORD -. start/stop/state .-> Engine
    COORD -. start/stop/state .-> Output
```

- All inference and model conversion happen on the phone; audio is never uploaded.
- Real-time threads (capture / playback / injection push) do no file IO; the playback and injection-push threads reuse their buffers and never call Binder directly; shared handles are borrowed lock-free through `QuiescentSlot` (RCU-style slots).
- Known gaps, stated plainly: in shell-mic mode the capture thread pulls audio over Binder and may wait up to about 18 ms per call; the inference pipeline still allocates arrays per block.
- Output has a single writer per destination; injection push threads are bound to an `armGen` generation.

---

## Current Boundaries

- **Offline audio-file conversion was just ported to the native engine.** The *Audio file conversion* entry on the Bus tab is back (separate engine instance, mutually exclusive with live voice changing, up to 5 minutes); speed and sound quality still need on-device checks. Offline conversion skips the capture-side RNNoise / GTCRN denoisers.
- **Device coverage.** On-device validation was done mainly on a Xiaomi 15 Pro / Android 17. Other devices, ROMs, root setups, and cutout geometries have not been covered one by one; reports are welcome in Issues.
- **Off by default or experimental.** Automatic formant compensation (30% of the pitch shift, on top of each voice's own slider), real consonants and breaths (the high band of unvoiced consonants and breaths comes from your own voice; vowels stay untouched), Oboe AAudio low-latency output (falls back to AudioTrack), DPDFNet denoising, and the Root volume-key path. CpuPin / ADPF auto-tiering and QNN NPU tiers other than V75 still need device calibration.
- **Third-party app compatibility.** Apps may change their recording behavior between versions; injection compatibility depends on the actual app.
- **Performance numbers.** The inference timings above are the `c42c97f` baseline (before the acoustics work); frame timing and miss rate are the latest single-device measurements, not cross-device guarantees.
- **Model licensing is your responsibility.** WhaleVC does not bundle unauthorized voice models or training audio. Only import models you have the right to use; the built-in catalog accepts only permissively licensed entries.

---

## Repository Layout

```text
android/app/src/main/java/com/rvc/app/
  Glass*.kt / GlassPalette.kt   Compose Liquid Glass UI (Bus / Models / Rack / Settings) and design tokens
  AppAudioPreview.kt            Preview / live session: capture, inference, playback thread pipeline
  WhaleCommandCoordinator.kt    Process-wide command coordinator and EngineMode
  EchidnaRack*.kt / RackGuide.kt  Rack handles, scene presets, onboarding policy
  ModelLibraryState.kt          Library filters, RoleMeta persistence, preview decisions (pure JVM, testable)
  audio/                        Acoustics: limiter, voice profile, model acoustic card, range mapping, formant shift
  inject/                       Shizuku injection service (WhaleInjectorService), generation policy, Root helper
  nativeengine/                 On-device ORT engine, GTCRN / DPDFNet / Silero VAD
  island/  hotkey/              Obsidian Dynamic Island, volume-key control (Shizuku dual engine / Root)
  soundboard/  vinyl/           Soundboard, local vinyl backing track
  pthimport/  update/           On-device .pth → local voice conversion, in-app OTA
android/app/src/main/cpp/       Whale DSP rack, Oboe engine, CpuPin, RNNoise v0.2 source and JNI
android/app/src/main/jniLibs/   Prebuilt ONNX Runtime (arm64-v8a)
tools/                          CI guards: test ratchet, 16 KB ELF, secret scan, verify.sh
docs/                           Audit records, experiment reports, roadmap; early process notes in docs/archive/
model-builder/                  RVC model conversion / packaging helpers
```

---

## Build and Verify

| Dependency | Version |
|---|---|
| JDK | 17 |
| Android SDK | compileSdk 37 · minSdk 29 (Android 10) · targetSdk 35 |
| Kotlin | 2.4.20 |
| Gradle / AGP | 8.14.4 / 8.13.0 |
| ONNX Runtime | 1.22.0 |
| Shizuku API | 13.1.5 |
| Miuix | 0.9.3 |

```bash
# Full JVM unit tests + dual-variant build (same entry point as CI)
bash tools/verify.sh

# Build variants individually
cd android
./gradlew :app:assembleProdDebug     # com.whalevc.app
./gradlew :app:assembleDesignDebug   # com.whalevc.design (co-installable preview)
```

Pushing a PR to `main` triggers `.github/workflows/verify.yml`, which runs secret scanning, guard self-tests, all unit tests, dual-variant builds, and the 16 KB ELF check, then uploads the `design-preview-apk` artifact. Pushing a `v*.*.*` tag triggers `release.yml` for a cloud-signed release.

---

## License and Red Lines

- Application source is licensed under **GPL-3.0** (see [`LICENSE`](LICENSE)). Third-party components keep their own licenses; see [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) and [`NOTICE`](NOTICE).
- The project does not collect or distribute unauthorized training audio or voice models; voice models come from the user or from catalogs / communities with clearly stated licenses.
- It does not modify system partitions, the kernel, or Boot; it embeds no third-party account sign-in; it does not claim latency or performance figures that have not been measured.
- Do not use WhaleVC to impersonate others, commit fraud, or violate any law.

---

## Acknowledgements

- **Blue Big Fish (DeepSeek)** — early code, debugging, and verification work.
- [RVC-Project / Retrieval-based-Voice-Conversion-WebUI](https://github.com/RVC-Project/Retrieval-based-Voice-Conversion-WebUI) (MIT) — RVC inference and training architecture.
- [MicMask](https://github.com/Taocrypt/MicMask) (GPL-3.0) — source of the rootless Shizuku `TX_LIVE_PUSH` injection subset and the on-device `.pth` import chain; [Shizuku](https://github.com/RikkaApps/Shizuku) (Apache-2.0) provides the rootless shell identity; [mobile-rvc](https://github.com/nasuiyile/mobile-rvc) (MIT) inspired the import approach.
- [Xiph.Org RNNoise](https://github.com/xiph/rnnoise) (BSD-3-Clause) — v0.2 source compiled via CMake.
- Interaction references: [Sonic-Keyframe](https://github.com/uninitd/Sonic-Keyframe), [rvc-ui-](https://github.com/Mavic-png/rvc-ui-), [SukiSU-Nova](https://github.com/SukiSU-Nova/SukiSU-Nova) (GPL-3.0), [AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass) (Apache-2.0); component library Miuix (Apache-2.0).
- Whale DSP reverb uses [Airwindows Galactic](https://github.com/airwindows/airwindows) only as a topology reference; no upstream code was ported.

See [`CHANGELOG.md`](CHANGELOG.md) for the full version history.
