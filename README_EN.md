# WhaleVC

[中文](README.md) · [Changelog (Chinese)](CHANGELOG.md) · [Engineering notes](docs/ENGINEERING_EN.md)

**A free, open-source real-time voice changer for Android.** You talk, and the people in your WeChat, QQ, Discord or game voice chat hear someone else.

- Everything runs on the phone: no audio uploads and no account.
- Comes with two starter voices, one female and one male, that you can preview before downloading. For more, search ModelScope, HuggingFace and VoiceModels together inside the app, or import your own RVC voices (`.pth` or `.zip`).
- Say a few words and compare your own voice with the converted one before you use it.

## Will it work on my phone?

| You want to | You need |
|---|---|
| Hear yourself with another voice | A 64-bit phone on Android 10 or later. The first run downloads about 212 MB of required files; after that it works offline |
| Have other apps hear that voice | Also [Shizuku](https://shizuku.rikka.app/), a free tool that works without root. Rooted phones don't need it |

- **Android 11 and later**: turn on Wireless debugging and start Shizuku on the phone itself, no computer needed.
- **Android 10**: there is no Wireless debugging, so Shizuku has to be started from a computer over USB, or you use root.
- On any version, Shizuku **must be started again after every reboot**. Root does not have this limit.
- Voice conversion is heavy, and older phones may not keep up. Others hear you roughly half a second late (estimated from the time each stage takes on a Xiaomi 15 Pro).
- Testing is done mainly on a Xiaomi 15 Pro. Other phones and apps have not been checked one by one.

## Getting started

1. **Install** `app-release.apk` (v1.0.1, about 17 MB) from [Releases](https://github.com/weijievpl/whale-vc/releases/latest).
2. **Get the required files**: open the app and follow the one-tap download.
3. **Pick a voice** on the 音色 (Voices) tab; preview, then download.
4. **Tap 一键变声 (Start)** and listen to yourself on headphones first.
5. **Let others hear it**: set up Shizuku, allow WhaleVC in it, tap 一键变声 again, then talk in your chat app or game.

> The app's interface is in Chinese. On first launch it lets you hold a button, speak for 5 seconds and, once the required files are downloaded, compare your own voice with the converted one. Up to that point it only asks for the microphone.

## Fixed in v1.0.1

- **Root channel**: it could not open on Android 17. The system paths used at launch now come from your own phone instead of a hard-coded old list.
- **Stopping**: the sound stops first and the channel closes afterwards, so there is no more wait of ten seconds or so.
- **Developer options**: 20 settled switches are gone, and the rest are sorted into three groups.

This release build was not run on a phone before publishing, so reports from Root users are welcome.

## New in v1.0.0

- **Streaming ear** (trial, off by default): our own model for recognising what you say. It only processes the newly heard audio in each step. Download and turn it on under 设置 → 引擎与资源 (Settings → Engine and resources); the original model takes over whenever it can't be used.
- **No more forced voice**: record your own pitch once, pick one of two presets, and the app amplifies the rises and falls already in your speech. A flat voice stays flat.
- **Owner gate**: record 7 seconds so the app knows you, and other people's speech is turned down. Your voiceprint is stored encrypted on the phone and never uploaded. Off by default.
- **Reference pitch and recipe codes**: measures how high a voice usually speaks and suggests a shift; a full set of tuning values can be shared as one short text code.
- **A lighter interface**: the rack has three sections, and everything is one size smaller.

These features have not been fully checked on phones yet, so reports are welcome. The [changelog](CHANGELOG.md) has the full list.

## Can they hear the changed voice?

While voice changing is on, the 变声 tab, the floating island and the notification always say which of these applies:

- 🟢 **Reaching the app**: it is recording right now and the converted voice was just delivered to it. This is the only green state.
- 🟡 **Not there yet**: the channel is not connected, no app is recording, or an app is picking up your real voice. Wait for green before you speak. Listening on this phone only is also yellow.
- ⚪ **Checking**: you just started, or the channel is still opening.
- 🔴 **Others can't hear it**: says what broke and gives you a button to fix it, such as reconnecting Shizuku, checking the Bluetooth mic or reloading the model.

Before you use it for the first time, send yourself a voice message and check.

Please do not use it to impersonate people or for fraud.

---

Implementation details, measurements, known limits and build instructions are in the [engineering notes](docs/ENGINEERING_EN.md).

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
