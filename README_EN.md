# WhaleVC

[中文](README.md) · [Changelog (Chinese)](CHANGELOG.md) · [Engineering notes](docs/ENGINEERING_EN.md)

**A free, open-source real-time voice changer for Android.** You talk, and the people in your WeChat, QQ, Discord or game voice chat hear someone else.

- Everything runs on the phone: no audio uploads and no account.
- Comes with two starter voices, one female and one male, that you can preview before downloading. For more, search ModelScope and HuggingFace together inside the app, or import your own RVC voices (`.pth` or `.zip`).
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

1. **Install** `app-release.apk` (about 16 MB) from [Releases](https://github.com/weijievpl/whale-vc/releases/latest).
2. **Get the required files**: open the app and follow the one-tap download.
3. **Pick a voice** on the 音色 (Voices) tab; preview, then download.
4. **Tap 一键变声 (Start)** and listen to yourself on headphones first.
5. **Let others hear it**: set up Shizuku, allow WhaleVC in it, tap 一键变声 again, then talk in your chat app or game.

> The app's interface is in Chinese. The version you can download now is v0.9.6, where 一键变声 is on the 总线 tab. In the next version that tab is called 变声, and it opens by letting you hold a button, speak for 5 seconds and hear yourself.

## Can they hear the changed voice?

The next version always shows one of three states on the 变声 tab, in the floating island and in the notification:

- 🟢 **Ready**: permission and channel are in place, waiting for an app to open the microphone.
- 🟡 **Only you can hear it**: nothing reaches other apps, so they still hear your real voice.
- 🔴 **Others can't hear it**: says what broke and gives you a button to fix it, such as reconnecting Shizuku, checking the Bluetooth mic or reloading the model.

v0.9.6 is less clear about this, so send yourself a voice message first and check.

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
