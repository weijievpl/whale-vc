# WhaleVC — Real-Time AI Voice Changer for Android

[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)
[![Platform: Android 10+](https://img.shields.io/badge/Platform-Android%2010%2B-green.svg)](https://developer.android.com)
[![Release: v0.9.5](https://img.shields.io/badge/Release-v0.9.5-brightgreen.svg)](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.5)
[![Tests: 1,556 passing](https://img.shields.io/badge/Tests-1%2C556%20passing-green.svg)](tools/ci-assert-tests.py)
[![16 KB ELF: 16/16](https://img.shields.io/badge/16%20KB%20ELF-16%2F16%20PASS-purple.svg)](tools/check-16kb-elf.py)
[![APK: ~54.9 MB](https://img.shields.io/badge/APK-~54.9%20MB-blue.svg)](.github/workflows/verify.yml)

**A local, real-time AI voice changer for Android, free and open source under GPL-3.0.**

WhaleVC converts your voice into any RVC voice model as you speak — entirely on the phone, with **no audio uploads and no account**. Through **rootless Shizuku** or **Root** virtual-microphone injection, the converted voice is routed directly into apps such as WeChat, QQ, games, voice chat, and live streaming. When neither injection path is available, it falls back to local monitoring.

---

## Project Status

> **Preview note**
> `main` is at **version 0.9.5**; **v1.0.0** has not been released yet. The latest tagged release is [v0.9.5](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.5). Features merged after that tag are available only through the `design-preview-apk` artifact produced by the [verify workflow](https://github.com/weijievpl/whale-vc/actions/workflows/verify.yml) (package `com.whalevc.design`; it can be installed alongside the official package and is retained for 7 days).

Current `main` baseline (`c42c97f`):

| Metric | Value |
|---|---|
| Unit tests | **1,556 / 1,556 passing** |
| 16 KB ELF page alignment | **16 / 16 PASS** |
| Preview APK size | **~54.9 MB** |
| License | **GPL-3.0** (100% of app source) |
| Current `main` version | **0.9.5** (released as v0.9.5; no v1.0.0 release yet) |

---

## Quick Start

1. **Install**
   - Try `main`: open a successful [verify workflow run](https://github.com/weijievpl/whale-vc/actions/workflows/verify.yml) and download the `design-preview-apk` artifact (`com.whalevc.design`).
   - Or install the latest tagged release [v0.9.5](https://github.com/weijievpl/whale-vc/releases/tag/v0.9.5) (`com.whalevc.app`).
2. **Grant permissions** following the first-run guide: microphone, notifications, and unrestricted background battery. Rootless injection also requires [Shizuku](https://github.com/RikkaApps/Shizuku).
3. **Install base models** in *Settings → Native engine*: `HuBERT` and `RMVPE` can be downloaded or imported locally. Network access happens only when you initiate it.
4. **Pick a voice** in *Models*: choose from **My models | Built-in | ModelScope**, or tap **Import model** to load a stock RVC `.pth` (optionally with `.index`) or a `.zip` pack.
5. **Start voice changing** from the *Bus* tab with one tap. WhaleVC tries Shizuku first, then Root; if neither works, local monitoring remains available. Monitor playback can be toggled independently from Home or the Dynamic Island.

---

## Highlights

| Capability | Status | Notes |
|---|:---:|---|
| 48 kHz local real-time RVC streaming | ✅ | Fully on-device; zero cloud audio uploads, zero account |
| 4-core parallel inference | ✅ | Snapdragon 8 Elite (Xiaomi 15 Pro, Android 17): work p50 **154 ms** / p95 **202 ms**, monoLag p50 **271 ms**, over-budget **2.1%** |
| Rootless injection via Shizuku | ✅ | `su 2000` privilege drop; concurrent microphone access (e.g. WeChat) via `sysA11yUids` / `a11yBoost` |
| Root fallback and local monitor fallback | ✅ | Automatic route selection; failed injection does not discard local listening |
| Event-driven injection arbitration (P8) | ✅ | On-demand arbitration triggered by recording-state events; low-frequency fallback replaces per-second polling |
| Official Xiph RNNoise v0.2 | ✅ | Built from source via CMake; reproducible build replaces the prebuilt binary |
| RCU lock-free audio-thread isolation | ✅ | Quiescent handle slots for the native rack and audio pipeline; no locks on the capture path |
| Whale DSP rack (C++17) | ✅ | High-pass, 5-band EQ, compressor, noise gate, optional FDN reverb (reverb off by default) |
| Three-source model library | ✅ | Local models, official catalog, and ModelScope; two-column cover grid |
| Three skins and 120 Hz UI | ✅ | Engineering / Liquid Glass / Matte; 96 px baked colorful matte background; zero full-screen offscreen blur |
| True cut-out floating bottom bar | ✅ | Page content passes beneath and around the floating capsule |
| Symmetric punch-hole Dynamic Island | ✅ | Rebuilds the overlay window on expand/collapse; anchored to the display cutout |
| HTTPS cover loading | ✅ | Validated public HTTPS URLs, manual redirect handling, memory + disk LRU cache |
| 1,556 passing unit tests; 16 KB ELF 16/16 | ✅ | CI ratchet gate; dual-variant builds |

---

## Core Capabilities

### 1. On-device real-time RVC at 48 kHz

- **No cloud dependency for audio.** HuBERT/ContentVec features, RMVPE pitch extraction, FAISS `.index` retrieval, and the `stream-qdq` generator all run locally through ONNX Runtime 1.22.0. ORT CPU is the default; the Qualcomm QNN NPU component is optional, disabled by default, and downloaded only after you accept its license.
- **Four-core parallel inference.** On a Snapdragon 8 Elite (Xiaomi 15 Pro, Android 17), measured single-block work is **p50 154 ms / p95 202 ms**; **monoLag p50 is 271 ms**; **2.1%** of blocks exceed the configured budget. These figures come from one device and are not a cross-device guarantee.
- **Model import on device.** Stock RVC `.pth` files at 32 kHz / 40 kHz / 48 kHz, v1/v2, with an optional `.index`, are quantized and registered locally.

### 2. Rootless injection and arbitration

- **Shizuku rootless path.** The injection service runs with shell identity (`su 2000`) and uses Android's `AudioPolicy` loopback injection. Concurrent microphone access is preserved for apps such as WeChat through `sysA11yUids` / `a11yBoost`.
- **Root path and local fallback.** If Shizuku is unavailable, WhaleVC tries Root; if neither injection route is usable, local monitoring continues to work.
- **Event-driven on-demand arbitration (P8).** Recording activity is observed through system recording-state events instead of per-second polling, with a low-frequency fallback. Injection sessions are guarded by generation tokens (`armGen` / `genLock`) so stale operations cannot tear down a newer session.
- **Single-writer output.** Local playback and virtual-mic injection each have a single writer; the steady-state output ring is about 50 ms.

### 3. Audio pipeline

- **RNNoise v0.2 from official source.** The `librnnoise.so` library is compiled from the official Xiph RNNoise v0.2 release through CMake (BSD-3-Clause; source commit, upstream fix, and SHA-256 are recorded in `THIRD_PARTY_NOTICES.md`). The previous prebuilt binary is no longer used.
- **RCU lock-free audio-thread isolation.** Native rack and pipeline handles are published through quiescent RCU-style slots (`QuiescentSlot`); the capture thread borrows handles without locks, while configuration swaps happen outside the real-time path.
- **Whale DSP rack.** C++17, built as `libwhale_dsp.so`: noise gate, 5-band EQ (120 / 400 / 1000 / 3000 / 8000 Hz, Q 0.9), high-pass filter (80 Hz default), compressor (threshold −24 dB, ratio 3.0), and an optional 16-line FDN reverb (off by default). Processing is sample-by-sample and allocation-free on the hot path.
- **Denoising is pick-one.** Choose exactly one of RNNoise (default), GTCRN (on-demand, signature-verified download; not bundled in the APK), or DPDFNet (Debug experiment). They are never stacked.
- **Experimental:** Oboe AAudio output is off by default and falls back to AudioTrack on failure. CpuPin / ADPF / automatic tiering are wired but await broader device calibration.

### 4. Model library

- **Three sources:** *My models*, *Built-in* (official [`weijievpl/whale-vc-models`](https://github.com/weijievpl/whale-vc-models) catalog, `schema=2`), and *ModelScope*.
- **Two-column cover grid** with square rounded covers, selection outline, checkmark, “In use” state, and an inline **Import model** card.
- **HTTPS cover loading** with strict URL validation (public HTTPS, manual redirects, 2 MiB limit, PNG/JPEG/WebP sniffing), memory and disk LRU caching, and graceful fallback to gradient placeholders.
- **Live voice controls:** pitch, RMS envelope mix, retrieval rate (`indexRate`), and consonant protection (`protect`) adjust while running.
- **Library filters:** All / Male / Female / Character / Recent, plus name search; tags and recent-use times are stored locally.

### 5. Interface

- **Three skins:** Engineering (`eng`), Liquid Glass (`frost`), and Matte (`clay`), each with light and dark variants. Accent colors have a single source of truth.
- **120 Hz without full-screen blur.** The Liquid Glass skin uses a **96 px** baked colorful matte bitmap, upscaled with bilinear filtering and cached per size/theme; there are no full-screen offscreen blur passes. On a Xiaomi 15 Pro at 120 Hz, the latest measurement reports a **2.8% deadline miss rate**.
- **True cut-out floating bottom bar.** Page content scrolls through the space beneath and around the floating capsule; the capsule’s shadow is drawn outside the clip.
- **Symmetric punch-hole Dynamic Island.** The collapsed capsule is anchored to the display cutout; expanding or collapsing rebuilds the overlay window to avoid clipping.

### 6. Engineering and compliance

- **1,556 / 1,556 unit tests passing**, with a CI ratchet that can only increase the floor.
- **16 KB ELF page alignment: 16 / 16 PASS** across both build variants.
- **Preview APK ~54.9 MB.**
- CI runs secret scanning, guard-script self-tests, unit tests, dual-variant builds, and 16 KB ELF checks.
- **GPL-3.0** for all application source. Third-party components retain their own licenses (`THIRD_PARTY_NOTICES.md`, `NOTICE`).

---

## Architecture

```mermaid
flowchart LR
    subgraph Capture["Capture (48 kHz)"]
        MIC["AudioRecord / Shizuku concurrent mic"]
        RN["RNNoise v0.2 (or GTCRN / DPDFNet, pick one)"]
        RACK["Whale DSP rack<br/>HPF / 5-band EQ / compressor / gate"]
    end
    subgraph Engine["On-device streaming engine (Kotlin + ORT)"]
        CV["HuBERT / ContentVec"]
        F0["RMVPE / FCPE"]
        IDX["FAISS .index retrieval"]
        GEN["stream-qdq generator<br/>4-core parallel inference"]
    end
    subgraph Output["Single-writer output"]
        AT["Local monitor / AudioTrack"]
        INJ["Virtual-mic injection<br/>Shizuku (genLock) / Root"]
    end
    COORD["WhaleCommandCoordinator<br/>single EngineMode source"]
    RCU["RCU quiescent slots<br/>lock-free audio handles"]
    MIC --> RN --> RACK --> CV
    RACK --> F0
    CV --> IDX --> GEN
    F0 --> GEN
    GEN --> AT
    GEN --> INJ
    RCU -. handle isolation .-> RACK
    RCU -. handle isolation .-> Engine
    COORD -. start/stop/state .-> Engine
    COORD -. start/stop/state .-> Output
```

- All inference and model conversion happen on the phone; audio is never uploaded.
- Real-time audio threads borrow native handles through RCU-style slots instead of taking locks.
- Output has a single writer per destination; injection threads are bound to a generation token.

---

## Build and Verify

| Dependency | Version |
|---|---|
| JDK | 17 |
| Android SDK | compileSdk 37 · minSdk 29 (Android 10) · targetSdk 35 |
| Kotlin | 2.4.20 |
| Gradle / AGP | 8.14.4 / 8.13 |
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

Pushing a PR to `main` triggers `.github/workflows/verify.yml`, which runs secret scanning, guard self-tests, all unit tests, dual-variant builds, and the 16 KB ELF check, then uploads the `design-preview-apk` artifact.

---

## Current Boundaries

- **No v1.0.0 release yet.** The latest release is v0.9.5; features merged after it are only in CI preview artifacts until the next release is cut.
- **Device coverage.** The measured performance and UI numbers in this document come from a **Xiaomi 15 Pro (Snapdragon 8 Elite) on Android 17**. Other devices, ROMs, and cutout geometries need separate validation; reports are welcome in Issues.
- **Experimental features.** Oboe AAudio output, DPDFNet, CpuPin / ADPF / automatic tiering, and QNN tiers other than V75 remain experimental or pending broader verification.
- **Injection requirements.** Rootless injection requires the official Shizuku app; without Shizuku or Root, real-time local monitoring and offline conversion still work.
- **Model licensing is your responsibility.** WhaleVC does not bundle unauthorized voice models or training audio. Only import models you have the right to use; the built-in catalog accepts only permissively licensed entries.

---

## License and Red Lines

- Application source is licensed under **GPL-3.0** (see [`LICENSE`](LICENSE)). Third-party components keep their own licenses; see [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) and [`NOTICE`](NOTICE).
- The project does not collect or distribute unauthorized training audio or voice models.
- It does not modify system partitions, the kernel, or Boot, and it does not embed third-party account sign-in.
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
