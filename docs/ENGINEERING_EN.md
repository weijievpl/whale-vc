# WhaleVC — Engineering Notes

For developers: feature status, implementation details, architecture, known limits and how to build. If you only want to use the app, read the [README](../README_EN.md).
On-device measurements come from a **Xiaomi 15 Pro (Snapdragon 8 Elite) on Android 17** and are not a cross-device guarantee. The `main` branch is the reference; the current test count is the floor in [`tools/ci-assert-tests.py`](../tools/ci-assert-tests.py).

---

## Status

| Capability | Status | Notes |
|---|:---:|---|
| 48 kHz local real-time RVC | ✅ | Fully on-device; zero cloud audio uploads, zero account |
| Injection: Shizuku → Root | ✅ | Rootless injection keeps WeChat's concurrent mic working (`sysA11yUids` / `a11yBoost`) |
| Can others hear it (green / amber / red) | 🧪 pending device check | Ready, only you, or broken: the 变声 tab, the island and the notification all say the same thing. A broken channel names the cause and offers a fix instead of quietly falling back to local monitoring |
| Root-backed Shizuku (`su 2000` privilege drop) | ✅ v0.9.5 | Injector captures the physical mic concurrently as shell; injection black box for diagnostics |
| Injection generation guards + event-driven arbitration | ✅ v0.9.5 | `genLock` / `armGen` stop stale operations; arbitration runs only when recording state changes |
| Acoustic de-robotization (A1–D3) | ✅ v0.9.5 | Knee limiter, F0 post-processing, phase-locked splicing, per-frame retrieval and protection, breath / transient preservation |
| Two-stage rack, de-esser, scene presets | ✅ v0.9.5 | EQ / compressor / reverb now act after conversion; 9 one-tap scene presets |
| Personal voiceprint and auto pitch on model switch | ✅ v0.9.5 | 5-second quick or 25-second fine calibration in an immersive recorder sheet |
| Starter voices | 🧪 pending device check | One female and one male Chinese voice under MIT; download details and preview clips ship in the APK, so they can be heard and downloaded even when the catalog cannot be reached |
| Your own picture for a voice, and batch import | 🧪 pending device check | Pick an image from the system gallery (center-cropped square, saved as WebP, removable); several `.pth` / `.zip` files are queued and converted one by one, and `.index` files picked with them go to the `.pth` they are named after |
| Custom model-repository subscriptions | 🧪 pending device check | Only the official source by default; add your own public HTTPS `catalog.json` (same SHA-256-verified download flow); custom sources are their maintainers' responsibility |
| Multi-core parallel inference and 120 Hz UI | ✅ v0.9.5 | HuBERT and pitch run in parallel; no full-screen offscreen blur |
| Reproducible RNNoise v0.2 build | ✅ v0.9.5 | Official Xiph source compiled via CMake; prebuilt binary removed |
| Accessibility-free volume-key control | ✅ | Shizuku dual engine / Root; every `AccessibilityService` removed |
| Formant slider (vocal-tract size) | 🧪 pending device check | Per voice, −2.0 to +2.0 semitones, 0 by default (audio left untouched); independent of pitch, takes effect while you drag, and also applies to file conversion |
| High-quality tier (400 ms) | 🧪 pending device check | Offered only on Snapdragon 8 Elite, Dimensity 9400 and newer flagship chips. Each block is decoded with an extra 50 ms at both ends that is thrown away, and HuBERT hears an extra half second of the past, so the joins are cleaner. Costs about 0.3 s more delay than the standard tier (estimate) and more battery; if the phone cannot keep up, the extra half second is dropped |
| Hear yourself | 🧪 pending device check | The first thing a new user sees, and always available on the 变声 tab: hold to record 3–8 seconds once, then tap a voice or move a slider and hear the same take again, with no need to speak each time; original and converted are one tap apart, and recently rendered takes play at once. Pick a result and its whole set of parameters is stored with that voice. The recording stays in memory and is gone when you close the sheet |
| 3-second tuning advice | 🧪 pending device check | First option in voice calibration: it listens to the room for a second and to you for 3 seconds, then suggests pitch shift, formant and noise gate in three flavours you can apply, or undo, in one tap. Formant and flavours are rules of thumb, not measurements |
| Offline audio-file conversion | 🧪 pending device check | Whole-file conversion on the native engine with the current voice, parameters and rack; original / converted A/B; 48 kHz WAV export; up to 5 minutes |

---

## Core Capabilities

### 1. On-device real-time RVC at 48 kHz

- **No cloud dependency for audio.** HuBERT/ContentVec features, RMVPE/FCPE pitch, FAISS `.index` retrieval, and the `stream-qdq` generator all run locally through ONNX Runtime 1.22.0 (CPU by default). The Qualcomm QNN NPU component is off by default and is downloaded from the official source only after you accept its license; the APK bundles no proprietary libraries.
- **Multi-core parallel inference.** HuBERT and pitch extraction run truly in parallel, the inference thread runs at a sane priority, and synthesis can optionally avoid the prime core. At baseline `c42c97f`, a Xiaomi 15 Pro measured per-block work at **p50 154 ms / p95 202 ms**, **2.1%** over budget, and zero AudioTrack hardware underruns.
- **Model import on device.** Stock RVC `.pth` files at 32 / 40 / 48 kHz, v1/v2, with or without pitch guidance and with an optional `.index`, are converted and registered locally for the latency tier in use; if you switch tiers later, the graph the other tier needs is derived on the phone in seconds, with no re-import. A `.zip` is searched through every folder and nested ZIP (Chinese file names included): all voices in it are installed, each with its own index. If an index is empty, belongs to the other RVC version, or cannot be matched to a voice, only the model is installed and the reason is shown. Single-speaker exports from Applio work too, including its MRF HiFi-GAN vocoder; models trained with another vocoder (RefineGAN, RingFormer, …) or another feature extractor are refused up front with the reason. After an import you get a check-up report (version, sample rate, pitch guidance, vocoder, speakers, index size), and sliders that have no effect on that voice are marked as not applicable.

### 2. Injection: rootless Shizuku / Root / local monitor

- **Two routes.** Shizuku rootless injection (shell-identity `AudioPolicy` loopback), then Root injection. If neither works only local monitoring is left, and the 变声 tab, the island and the notification say that others still hear the original voice (`MicCheck`). New configurations cover all 6 recording sources by default, including plain MIC.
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

### 4. Voice library: My voices | Community

- **One card for every voice on the phone.** Starter, community and local voices look the same: a play key, the name, one line of labels, and a voiceprint line. At rest the line is computed from the voice name, only to tell voices apart; it is not a recording. During a preview it follows the real progress, and during live conversion it shows the real output level. One card per row on phones, two on wide screens; the `⋯` menu shows the check-up report, sets a picture, renames, edits tags, or deletes.
- **Starter voices live in a sheet.** One row in My voices opens it, and so does the first card when there are no voices yet. It lists only `yinlai_female_gentle` and `yinlai_male_deep`, to get a first conversion working; both previews ship with the app and play offline. Voices from sources the user added are listed there too. The nine other voices in the official [`weijievpl/whale-vc-models`](https://github.com/weijievpl/whale-vc-models) catalog (`catalog.json`, `schema = 2`) are only listed by older versions; copies already on a phone keep working. See `StarterVoices`.
- **Community.** Searches public models on ModelScope and HuggingFace together, or on one of them; downloaded `.pth` / `.index` / `.zip` files are converted on device into local voices, and conversion can be cancelled. A card shows the author, introduction, source, licence, downloads, likes and update date, and leaves out whatever the repository does not state. Author pictures come only from the two sites' own avatar hosts (`AuthorFacePolicy`) and take at most 4 MB on the phone; authors without one get a low-saturation initial.
- **Searching both sites** (`CommunityResults`). All questions go out at once and the answers are interleaved in the current sort order. If one site has not answered after 2.5 seconds, the other's results are shown first and late ones are appended, so nothing already on screen moves. A site that failed is named, and Load more asks only that one again. Download counts differ in meaning (ModelScope: all time; HuggingFace: last 30 days), so the tags say which.
- **HuggingFace** (`HuggingFaceCatalog`). Asks huggingface.co first and falls back to hf-mirror.com, remembering which one worked. Only those two hosts are accepted for the API, plus their own subdomains for files; everything is HTTPS and every redirect is checked. The list carries no introduction, so the card says how many `.pth` / `.zip` / index files the repository holds; repositories with nothing to import are counted, not listed. Size and SHA-256 must match what the repository records, and gated repositories are marked as not downloadable.
- **Direct links and indexes.** A pasted model page link from either site opens directly; a bare `owner/repo` is looked up on the selected sources. An index is ticked automatically only when its folder holds exactly one model and one index, or when it has the same name as the model (`ModelScopeSelectionPolicy`); otherwise the choice is left to the user.
- **Keyword pills.** All RVC / Female / Male / Anime / Games / Singing: neutral categories that name no author, character or repository. Searching the Chinese word for "female voice" alone returns almost only text-to-speech models, so each pill asks several RVC phrases at once (`CommunityTopic`) and merges them in the current sort order without duplicates. One phrase failing does not hold up the rest; Load more asks it again.
- **No covers.** The app ships no artwork and downloads none. Pictures inside a voice pack are neither shown nor deleted; a picture the user chooses sits behind the play key.
- **Filters and search.** My voices can be filtered by All / Male / Female / Character / Recent; each tab keeps its own search term; downloads show progress and a cancellable task bar.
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
- **Update check at launch.** A few seconds after launch the app asks GitHub once whether there is a newer version, at most once every 24 hours; never on the first launch after install, and silently ignored when offline or failing. Only a higher `versionCode` counts and skipped versions stay quiet; the APK's SHA-256, signature, and version are checked before it is handed to the system installer.
- **`WhaleCommandCoordinator`.** A process-wide command coordinator with `EngineMode` as the single source of truth, shared by Home, the Dynamic Island, the Quick Settings tile, and the notification.

### 7. Engineering and compliance guards

- **Test ratchet**: a CI floor (`DEFAULT_MIN_TESTS` in `tools/ci-assert-tests.py`) that only goes up and checks that executed JUnit tests equal the source `@Test` count.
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

- **Offline audio-file conversion was just ported to the native engine.** It lives in the workshop page (separate engine instance, mutually exclusive with live voice changing, up to 5 minutes); speed and sound quality still need on-device checks. Offline conversion skips the capture-side RNNoise / GTCRN denoisers.
- **Device coverage.** On-device validation was done mainly on a Xiaomi 15 Pro / Android 17. Other devices, ROMs, root setups, and cutout geometries have not been covered one by one; reports are welcome in Issues.
- **Off by default or experimental.** Automatic formant compensation (30% of the pitch shift, on top of each voice's own slider), real consonants and breaths (the high band of unvoiced consonants and breaths comes from your own voice; vowels stay untouched), Oboe AAudio low-latency output (falls back to AudioTrack), DPDFNet denoising, and the Root volume-key path. CpuPin / ADPF auto-tiering and QNN NPU tiers other than V75 still need device calibration.
- **Third-party app compatibility.** Apps may change their recording behavior between versions; injection compatibility depends on the actual app.
- **Performance numbers.** The inference timings above are the `c42c97f` baseline (before the acoustics work); frame timing and miss rate are the latest single-device measurements, not cross-device guarantees.
- **Model licensing is your responsibility.** WhaleVC does not bundle unauthorized voice models or training audio. Only import models you have the right to use; the built-in catalog accepts only permissively licensed entries.

---

## Repository Layout

```text
android/app/src/main/java/com/rvc/app/
  Glass*.kt / GlassPalette.kt   Compose Liquid Glass UI (变声, 音色 and 设置 tabs; rack and workshop are sub-pages) and design tokens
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
